package com.cxcc012.pepwordcards.download

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.concurrent.TimeUnit

class FileDownloader(
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()
) {

    // 当前正在进行的请求，用于外部取消时立刻中断阻塞的读取。
    @Volatile
    private var currentCall: Call? = null

    /** 取消正在进行的下载：OkHttp 会中断 execute() 并抛出 IOException("Canceled")。 */
    fun cancel() {
        currentCall?.cancel()
    }

    /**
     * @param onProgress 每次节流回调（约 300ms 或 64KB 变化一次），在 IO 线程回调，
     *                   调用方需自行切回主线程更新 UI。
     * @param resume     是否断点续传
     */
    suspend fun download(
        url: String,
        targetFile: File,
        resume: Boolean = true,
        onProgress: (DownloadProgress) -> Unit
    ): Result<File> = withContext(Dispatchers.IO) {

        var existing = if (resume && targetFile.exists()) targetFile.length() else 0L
        if (!resume && targetFile.exists()) targetFile.delete()

        val request = Request.Builder().url(url).apply {
            if (existing > 0L) header("Range", "bytes=$existing-")
        }.build()

        val call = client.newCall(request)
        currentCall = call
        try {
            call.execute().use { response ->
                if (!response.isSuccessful) {
                    return@withContext Result.failure(IOException("HTTP ${response.code}"))
                }
                val body = response.body
                    ?: return@withContext Result.failure(IOException("Empty body"))

                val isPartial = response.code == 206
                val contentLength = body.contentLength()

                if (!isPartial && existing > 0L) {   // 服务器不支持 Range
                    targetFile.delete()
                    existing = 0L
                }

                val totalBytes = when {
                    isPartial && contentLength > 0 -> existing + contentLength
                    contentLength > 0 -> contentLength
                    else -> -1L
                }

                val speedCalc = SpeedCalculator().apply { seed(existing) }
                val emitter = Throttle()
                val startTime = System.currentTimeMillis()
                var downloaded = existing

                RandomAccessFile(targetFile, "rw").use { out ->
                    out.seek(existing)
                    body.byteStream().use { ins ->
                        val buf = ByteArray(64 * 1024)
                        var read: Int
                        while (ins.read(buf).also { read = it } != -1) {
                            out.write(buf, 0, read)
                            downloaded += read

                            if (emitter.shouldEmit(downloaded)) {
                                val now = System.currentTimeMillis()
                                val speed = speedCalc.update(downloaded, now)
                                onProgress(
                                    DownloadProgress(
                                        downloadedBytes = downloaded,
                                        totalBytes = totalBytes,
                                        speedBytesPerSec = speed,
                                        instantSpeedBytesPerSec = speedCalc.lastInstant,
                                        percent = if (totalBytes > 0)
                                            downloaded.toFloat() / totalBytes else -1f,
                                        elapsedMs = now - startTime,
                                        remainingMs = if (speed > 0 && totalBytes > 0)
                                            (totalBytes - downloaded) * 1000L / speed else null
                                    )
                                )
                                emitter.markEmitted(downloaded)
                            }
                        }
                    }
                }

                // 收尾：强制发一次 100%
                val now = System.currentTimeMillis()
                val finalSpeed = speedCalc.update(downloaded, now)
                onProgress(
                    DownloadProgress(
                        downloadedBytes = downloaded,
                        totalBytes = totalBytes,
                        speedBytesPerSec = finalSpeed,
                        instantSpeedBytesPerSec = speedCalc.lastInstant,
                        percent = if (totalBytes > 0) 1f else -1f,
                        elapsedMs = now - startTime,
                        remainingMs = 0L
                    )
                )
                Result.success(targetFile)
            }
        } catch (e: Exception) {
            Result.failure(e)
        } finally {
            currentCall = null
        }
    }
}

/** 滑动平均算速度，避免数值抖动 */
private class SpeedCalculator(windowSize: Int = 8) {
    private val samples = ArrayDeque<Long>(windowSize)
    private val window = windowSize
    private var lastBytes = 0L
    private var lastTime = 0L

    var lastInstant: Long = 0L
        private set

    fun seed(bytes: Long) {
        lastBytes = bytes
        lastTime = System.currentTimeMillis()
    }

    fun update(totalBytes: Long, now: Long): Long {
        if (lastTime == 0L) {
            lastBytes = totalBytes; lastTime = now; return 0L
        }
        val dt = now - lastTime
        if (dt <= 0L) return samples.lastOrNull() ?: 0L

        val instant = (totalBytes - lastBytes) * 1000L / dt
        lastInstant = instant
        samples.addLast(instant)
        if (samples.size > window) samples.removeFirst()

        lastBytes = totalBytes
        lastTime = now
        return samples.sum() / samples.size
    }
}

/** 节流：时间间隔或字节增量任一达标才回调 */
private class Throttle(
    private val intervalMs: Long = 300L,
    private val minBytes: Long = 64 * 1024L
) {
    private var lastTime = 0L
    private var lastBytes = 0L

    fun shouldEmit(bytes: Long): Boolean {
        val now = System.currentTimeMillis()
        return now - lastTime >= intervalMs || bytes - lastBytes >= minBytes
    }

    fun markEmitted(bytes: Long) {
        lastTime = System.currentTimeMillis()
        lastBytes = bytes
    }
}

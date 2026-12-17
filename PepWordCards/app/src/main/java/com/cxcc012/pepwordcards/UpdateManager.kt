package com.cxcc012.pepwordcards

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.DialogInterface
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast

import androidx.core.content.FileProvider

import com.cxcc012.pepwordcards.download.DownloadProgress
import com.cxcc012.pepwordcards.download.FileDownloader

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

import org.json.JSONObject

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

class UpdateManager(private val activity: Activity) {

    private val preferences: SharedPreferences =
        activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    // 检查更新与下载分离：检查走单线程池，下载走协程 + OkHttp，互不阻塞。
    private val checkExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val uiHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val downloader = FileDownloader()
    private var downloadJob: Job? = null

    private var checking = false
    private var updateDialog: AlertDialog? = null

    // 下载状态：主线程与下载回调共享，用 @Volatile 保证可见性。
    @Volatile private var downloading = false
    @Volatile private var cancelRequested = false
    private var activeVersionCode = 0

    private var progressDialog: AlertDialog? = null
    private var progressBar: ProgressBar? = null
    private var progressText: TextView? = null

    fun start() {
        if (isAutoCheckEnabled()) check(false)
    }

    fun isAutoCheckEnabled(): Boolean = preferences.getBoolean(KEY_AUTO_CHECK, true)

    fun setAutoCheckEnabled(enabled: Boolean) {
        preferences.edit().putBoolean(KEY_AUTO_CHECK, enabled).apply()
    }

    fun checkManually() {
        if (downloading) {
            // 下载进行中再点检查更新：明确提示，绝不崩溃、绝不重复发起。
            toast("正在下载更新中，请稍候…")
            return
        }
        if (checking) {
            toast("正在检查更新，请稍候")
            return
        }
        toast("正在检查更新…")
        check(true)
    }

    fun openInstallPermissionSettings() {
        try {
            val intent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:" + activity.packageName))
            activity.startActivity(intent)
            return
        } catch (ignored: Exception) {
        }
        try {
            val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:" + activity.packageName))
            activity.startActivity(intent)
            return
        } catch (ignored: Exception) {
        }
        try {
            activity.startActivity(Intent(Settings.ACTION_SECURITY_SETTINGS))
        } catch (ignored: Exception) {
        }
    }

    fun onResume() {
        // 下载在应用内进行，完成后直接拉起安装，无需在此恢复。
    }

    fun destroy() {
        cancelDownloadInternal()
        scope.cancel()
        uiHandler.removeCallbacksAndMessages(null)
        dismissProgressDialog()
        dismissUpdateDialog()
        checkExecutor.shutdownNow()
    }

    private fun dismissUpdateDialog() {
        updateDialog?.let {
            try { it.dismiss() } catch (ignored: Exception) {}
        }
        updateDialog = null
    }

    private fun check(userInitiated: Boolean) {
        if (checking) return
        checking = true
        checkExecutor.execute {
            val release = fetchReleaseInfo()
            activity.runOnUiThread {
                checking = false
                if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                if (release == null) {
                    if (userInitiated) {
                        showMessage("检查失败", "无法连接更新服务器，请检查网络后重试。")
                    }
                    return@runOnUiThread
                }
                if (release.versionCode > BuildConfig.VERSION_CODE) {
                    showUpdateDialog(release)
                } else if (userInitiated) {
                    showMessage("已是最新版本",
                            "当前版本 " + BuildConfig.VERSION_NAME + " 已是最新版本。")
                }
            }
        }
    }

    private fun showMessage(title: String, message: String) {
        if (activity.isFinishing || activity.isDestroyed) return
        val dialog = AlertDialog.Builder(activity)
                .setTitle(title)
                .setMessage(message)
                .setPositiveButton("知道了", null)
                .show()
        applyRoundedWindow(dialog)
    }

    private fun fetchReleaseInfo(): ReleaseInfo? {
        var connection: HttpURLConnection? = null
        try {
            connection = URL(UPDATE_URL).openConnection() as HttpURLConnection
            connection.connectTimeout = 8000
            connection.readTimeout = 10000
            connection.useCaches = false
            connection.setRequestProperty("User-Agent", "PepWordCards-Android-Updater")
            connection.setRequestProperty("Accept", "application/json")
            if (connection.responseCode != HttpURLConnection.HTTP_OK) return null

            val input: InputStream = connection.inputStream
            val json: String
            try {
                val output = ByteArrayOutputStream()
                val buffer = ByteArray(4096)
                var count: Int
                while (input.read(buffer).also { count = it } != -1) {
                    output.write(buffer, 0, count)
                }
                json = output.toString("UTF-8")
            } finally {
                input.close()
            }

            val `object` = JSONObject(json)
            val urls = ArrayList<String>()
            val domestic = `object`.optString("apkUrlCn", "")
            if (isTrustedApkUrl(domestic)) urls.add(domestic)
            val apkUrl = `object`.optString("apkUrl", "")
            if (isTrustedApkUrl(apkUrl) && !urls.contains(apkUrl)) urls.add(apkUrl)
            if (urls.isEmpty()) return null
            return ReleaseInfo(
                    `object`.getInt("versionCode"),
                    `object`.getString("versionName"),
                    urls,
                    `object`.optString("notes", "修复问题并改进使用体验。"))
        } catch (ignored: Exception) {
            return null
        } finally {
            connection?.disconnect()
        }
    }

    private fun showUpdateDialog(release: ReleaseInfo) {
        if (activity.isFinishing || activity.isDestroyed || updateDialog != null) return
        val message = "当前版本：" + BuildConfig.VERSION_NAME +
                "\n最新版本：" + release.versionName +
                "\n\n" + release.notes +
                "\n\n点击“立即更新”开始下载，下载完成后会自动打开安装界面。"
        updateDialog = AlertDialog.Builder(activity)
                .setTitle("发现新版本")
                .setMessage(message)
                .setPositiveButton("立即更新") { _, _ -> startDownload(release) }
                .setNegativeButton("稍后再说", null)
                .setOnDismissListener { updateDialog = null }
                .show()
        applyRoundedWindow(updateDialog!!)
    }

    private fun startDownload(release: ReleaseInfo) {
        if (downloading) {
            toast("正在下载更新中，请稍候…")
            return
        }

        activeVersionCode = release.versionCode
        val target = getApkFile(release.versionCode)
        if (target.isFile && target.length() > 0) {
            // 安装包已经完整下载过，直接进入安装，不再展示“下载中”的进度条。
            showInstallingDialog()
            uiHandler.postDelayed({
                dismissProgressDialog()
                installApk(getApkFile(release.versionCode))
            }, 300)
            return
        }

        // 清理可能残留的不完整文件，确保这次是全新下载。
        deleteQuietly(target)

        downloading = true
        cancelRequested = false

        showProgressDialog()

        downloadJob = scope.launch {
            val ok = downloadAllMirrors(release)
            withContext(Dispatchers.Main) { onDownloadFinished(release, ok) }
        }
    }

    private fun onDownloadFinished(release: ReleaseInfo, success: Boolean) {
        downloading = false
        downloadJob = null

        if (cancelRequested) {
            // 用户取消：文件已删掉，这里只收尾，不弹失败提示。
            resetState()
            return
        }
        if (success) {
            setProgressSafely(100)
            setProgressTextSafely("100%  下载完成，正在打开安装界面…")
            val apk = getApkFile(release.versionCode)
            uiHandler.postDelayed({
                dismissProgressDialog()
                installApk(apk)
            }, 250)
        } else {
            dismissProgressDialog()
            resetState()
            toast("更新包下载失败，请检查网络后重试", long = true)
        }
    }

    private fun resetState() {
        cancelRequested = false
        activeVersionCode = 0
    }

    /**
     * 用户点击“取消”：立刻中断下载（取消 OkHttp 请求）、删掉已下载的残留文件、
     * 重置状态，之后再点“立即更新”会从头重新下载。
     */
    private fun cancelDownload() {
        if (!downloading) {
            dismissProgressDialog()
            return
        }
        cancelDownloadInternal()
        toast("已取消下载，残留文件已删除")
    }

    private fun cancelDownloadInternal() {
        cancelRequested = true
        downloading = false
        // 取消协程与正在阻塞的 OkHttp 请求，让下载立刻结束。
        downloadJob?.cancel()
        downloader.cancel()
        dismissProgressDialog()
        // 删除已下载的残留文件（若有）。
        if (activeVersionCode > 0) {
            deleteQuietly(getApkFile(activeVersionCode))
        }
        resetState()
    }

    /**
     * 按顺序尝试国内源与 GitHub 源，任一成功即完成。
     * onProgress 在 IO 线程回调，这里切回主线程更新 UI。
     */
    private suspend fun downloadAllMirrors(release: ReleaseInfo): Boolean {
        for (url in release.apkUrls) {
            if (cancelRequested || !downloading) return false
            val target = getApkFile(release.versionCode)
            val result = downloader.download(url, target, resume = false) { p ->
                activity.runOnUiThread {
                    if (downloading && !cancelRequested) renderProgress(p)
                }
            }
            if (result.isSuccess) return true
            if (cancelRequested || !downloading) return false
            deleteQuietly(target) // 该源失败：清掉半截文件，换下一个源
        }
        return false
    }

    private fun renderProgress(p: DownloadProgress) {
        if (progressBar == null && progressText == null) return

        val indeterminate = p.totalBytes <= 0
        setIndeterminateSafely(indeterminate)
        val percentInt = if (p.totalBytes > 0)
            (p.percent * 100).toInt().coerceIn(0, 99) else 0
        setProgressSafely(percentInt)

        val downloadedMb = String.format(Locale.US, "%.2f", p.downloadedBytes / 1048576.0)
        val totalMb = if (p.totalBytes > 0)
            String.format(Locale.US, "%.2f MB", p.totalBytes / 1048576.0) else "获取中"
        val speed = if (p.speedBytesPerSec > 0)
            String.format(Locale.US, "%.1f KB/s", p.speedBytesPerSec / 1024.0) else "--"
        val tail = when {
            indeterminate -> "正在下载…"
            p.remainingMs != null && p.remainingMs > 0 ->
                "剩余 " + formatDuration(p.remainingMs / 1000)
            else -> "计算中…"
        }
        setProgressTextSafely(
                "$percentInt%  ·  已下载 $downloadedMb MB / $totalMb\n速度 $speed  ·  $tail")
    }

    private fun formatDuration(sec: Long): String {
        var s = sec
        if (s < 0) s = 0
        if (s < 60) return s.toString() + " 秒"
        val m = s / 60
        s %= 60
        if (m < 60) return m.toString() + " 分 " + s + " 秒"
        val h = m / 60
        val mm = m % 60
        return h.toString() + " 时 " + mm + " 分"
    }

    private fun setProgressSafely(value: Int) {
        val bar = progressBar ?: return
        try { bar.progress = value } catch (ignored: Exception) {}
    }

    private fun setIndeterminateSafely(indeterminate: Boolean) {
        val bar = progressBar ?: return
        try {
            if (bar.isIndeterminate != indeterminate) bar.isIndeterminate = indeterminate
        } catch (ignored: Exception) {}
    }

    private fun setProgressTextSafely(text: String) {
        val view = progressText ?: return
        try { view.text = text } catch (ignored: Exception) {}
    }

    private fun showProgressDialog() {
        if (activity.isFinishing || activity.isDestroyed) return
        // 先清掉上一次的弹窗与旧引用，避免稍后新建的控件引用被一并清空。
        dismissProgressDialog()

        val layout = LinearLayout(activity)
        layout.orientation = LinearLayout.VERTICAL
        val pad = dp2(22)
        layout.setPadding(pad, pad, pad, pad)

        val text = TextView(activity)
        text.text = "正在下载…"
        layout.addView(text, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT))

        val bar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal)
        // 拿到总大小之前先走不确定动画，避免看起来“卡在 0%”。
        bar.isIndeterminate = true
        bar.max = 100
        bar.progress = 0
        val barLp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT)
        barLp.topMargin = dp2(14)
        layout.addView(bar, barLp)

        progressText = text
        progressBar = bar

        progressDialog = AlertDialog.Builder(activity)
                .setTitle("正在下载")
                .setView(layout)
                .setCancelable(false)
                .setNegativeButton("取消") { _, _ -> cancelDownload() }
                .show()
        applyRoundedWindow(progressDialog!!)
    }

    /**
     * 安装包已存在时的提示：明确告诉用户“正在打开安装界面”，不展示下载进度条，
     * 避免被误解为“还在准备下载”。
     */
    private fun showInstallingDialog() {
        if (activity.isFinishing || activity.isDestroyed) return
        dismissProgressDialog()
        progressDialog = AlertDialog.Builder(activity)
                .setTitle("正在安装")
                .setMessage("安装包已下载完成，正在打开安装界面…")
                .setCancelable(false)
                .show()
        applyRoundedWindow(progressDialog!!)
        progressBar = null
        progressText = null
    }

    private fun applyRoundedWindow(dialog: AlertDialog?) {
        dialog?.window?.setBackgroundDrawableResource(R.drawable.bg_dialog)
    }

    private fun dismissProgressDialog() {
        progressDialog?.let {
            try { it.dismiss() } catch (ignored: Exception) {}
        }
        progressDialog = null
        progressBar = null
        progressText = null
    }

    private fun dp2(value: Int): Int =
            Math.round(value * activity.resources.displayMetrics.density)

    /** 下载完成后直接拉起系统安装器。 */
    private fun installApk(apkFile: File?) {
        if (activity.isFinishing || activity.isDestroyed) return
        if (apkFile == null || !apkFile.isFile || apkFile.length() == 0L) {
            toast("安装包不存在，请重新下载", long = true)
            return
        }
        try {
            val apkUri = FileProvider.getUriForFile(
                    activity, activity.packageName + ".updates", apkFile)
            val intent = Intent(Intent.ACTION_VIEW)
            intent.setDataAndType(apkUri, APK_MIME)
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            activity.startActivity(intent)
        } catch (e: Exception) {
            toast("无法打开安装界面，请在设置中允许安装应用后重试", long = true)
        }
    }

    private fun toast(message: String, long: Boolean = false) {
        Toast.makeText(activity, message,
                if (long) Toast.LENGTH_LONG else Toast.LENGTH_SHORT).show()
    }

    private fun getApkFile(versionCode: Int): File =
            File(activity.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS),
                    apkFileName(versionCode))

    private class ReleaseInfo(
            val versionCode: Int,
            val versionName: String,
            val apkUrls: List<String>,
            val notes: String
    )

    companion object {
        private const val UPDATE_URL = "https://37p7p8zqcrvgy7lqiis.traesite.cn/update-v2.json"
        private const val DOWNLOAD_URL_PREFIX =
                "https://github.com/cxcc012/pep-word-cards-html/releases/download/"
        private const val DOMESTIC_URL_PREFIX = "https://37p7p8zqcrvgy7lqiis.traesite.cn/"
        private const val PREFS = "app_update"
        private const val KEY_AUTO_CHECK = "auto_check"
        private const val APK_MIME = "application/vnd.android.package-archive"

        private fun isTrustedApkUrl(url: String?): Boolean {
            if (url == null) return false
            return url.startsWith(DOWNLOAD_URL_PREFIX) || url.startsWith(DOMESTIC_URL_PREFIX)
        }

        private fun apkFileName(versionCode: Int): String =
                "PepWordCards-update-v$versionCode.apk"

        private fun deleteQuietly(file: File?) {
            try {
                if (file != null && file.exists()) file.delete()
            } catch (ignored: Exception) {
            }
        }
    }
}

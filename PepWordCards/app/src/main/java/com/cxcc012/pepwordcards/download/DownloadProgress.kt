package com.cxcc012.pepwordcards.download

data class DownloadProgress(
    val downloadedBytes: Long,          // 已下载
    val totalBytes: Long,               // 总大小，-1 表示服务器没给
    val speedBytesPerSec: Long,         // 平滑速度（字节/秒）
    val instantSpeedBytesPerSec: Long,  // 瞬时速度，用于判断抖动
    val percent: Float,                 // 0~1，total 未知时为 -1f
    val elapsedMs: Long,                // 已耗时
    val remainingMs: Long?              // 预计剩余，速度>0 且 total 已知才有
)

package com.example.linearphonesync

import android.os.SystemClock

/**
 * 进程内的前台状态。
 *
 * Android 10+ 只有当前有焦点的 App 才能读剪贴板，而且 Android 12+ 连
 * 「剪贴板变化」回调都只发给有焦点的 App。主界面在前台时直接读即可；
 * 主界面退到后台后，SyncService 需要定期用 1px 悬浮窗抢一次焦点再读。
 * 这里用一个进程内变量告诉 Service 现在要不要开始轮询。
 */
object AppVisibility {
    @Volatile
    var uiVisible: Boolean = false

    @Volatile
    private var pollingSuppressedUntil: Long = 0L

    /**
     * 从本 App 跳到系统文件选择器、权限设置等界面时短暂关闭轮询，
     * 否则每隔几秒抢一次焦点会让选择器/设置页很难操作。
     */
    fun suppressPolling(durationMs: Long) {
        pollingSuppressedUntil = SystemClock.elapsedRealtime() + durationMs
    }

    fun clearPollingSuppression() {
        pollingSuppressedUntil = 0L
    }

    fun isPollingSuppressed(): Boolean =
        SystemClock.elapsedRealtime() < pollingSuppressedUntil
}

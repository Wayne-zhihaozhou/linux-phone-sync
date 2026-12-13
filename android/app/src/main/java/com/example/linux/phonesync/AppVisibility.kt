package com.linux.phonesync

import android.os.SystemClock

/**
 * 进程内的前台状态。
 *
 * Android 10+ 只有当前有焦点的 App 才能读剪贴板，而且连「剪贴板变化」回调都只发给
 * 有焦点的 App（AOSP `ClipboardService.sendClipChangedBroadcast` 用同一套判定过滤监听者）。
 * 主界面在前台时直接读即可；退到后台后由 [BackgroundClipboardReader] 在合适的时机
 * 短暂持有焦点去读。这里用一个进程内变量告诉它「现在没必要读」。
 */
object AppVisibility {
    @Volatile
    var uiVisible: Boolean = false

    @Volatile
    private var pollingSuppressedUntil: Long = 0L

    /**
     * 从本 App 跳到系统文件选择器、权限设置等界面时短暂关闭后台读取，
     * 否则抢焦点会让选择器/设置页很难操作。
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

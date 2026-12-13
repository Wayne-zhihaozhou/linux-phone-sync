package com.linux.phonesync

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 实验期用的进程内环形日志，供 App 内「查看事件日志」直接展示，免去 adb logcat。
 * 无障碍服务与剪贴板读取器都会往里写，便于在真机上核对事件与读取结果。
 */
object DebugLog {
    private const val MAX = 300
    private val lines = ArrayDeque<String>()
    private val fmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    @Synchronized
    fun add(tag: String, msg: String) {
        if (lines.size >= MAX) lines.removeFirst()
        lines.addLast("${fmt.format(Date())} [$tag] $msg")
    }

    @Synchronized
    fun dump(): String = if (lines.isEmpty()) "（暂无日志）" else lines.joinToString("\n")

    @Synchronized
    fun clear() {
        lines.clear()
    }
}

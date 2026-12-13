package com.linux.phonesync

import android.accessibilityservice.AccessibilityService
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * 实验性：用无障碍识别「用户点了复制」，命中后立刻触发一次极短暂的抢焦点读取，
 * 从而把后台的「定时轮询」变成「按复制事件触发」。
 *
 * 设计要点：
 * - 只监听 [AccessibilityEvent.TYPE_VIEW_CLICKED]；
 * - 匹配时同时看：事件自带文案、被点节点的文案/描述/资源 id、以及向上最多 3 层父节点，
 *   覆盖「复制按钮是浮层工具条/图标无文字」的情况（AOSP 文本选择菜单的复制项 id 常为
 *   `android:id/copy`）；
 * - 不申请无障碍按钮（config 里用 flagReportViewIds 而非 flagRequestAccessibilityButton）；
 * - 命中后不做任何读操作，只通知 [SyncService.requestBackgroundClipboardPoke] 去抢一次焦点，
 *   真正的读取/去重/发送仍复用原有链路。
 *
 * 为了便于在真机上核对，本服务会把**每一次点击**的 包名/类名/文案/描述/资源 id 打到日志里。
 * 真机排查：`adb logcat -s ClipWatcher`。
 */
class ClipboardWatcherService : AccessibilityService() {

    companion object {
        private const val TAG = "ClipWatcher"
        /** 同一次复制可能触发多次点击事件，去抖。 */
        private const val MIN_INTERVAL_MS = 400L
        /** 复制相关的文案关键字（大小写不敏感）。 */
        private val COPY_KEYWORDS = arrayOf("复制", "拷贝", "copy")
        /** 向上查找父节点的最大层数（浮层工具条里文案常在父节点上）。 */
        private const val MAX_PARENT_DEPTH = 3
        /** 实验期：把每次点击都打日志，便于真机核对系统菜单发了什么。 */
        private const val LOGCAT_CLICKS = true
    }

    @Volatile
    private var lastTriggerAt = 0L

    override fun onServiceConnected() {
        super.onServiceConnected()
        Log.i(TAG, "复制检测无障碍服务已连接")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        if (event.eventType != AccessibilityEvent.TYPE_VIEW_CLICKED) return

        val source = event.source
        if (LOGCAT_CLICKS) logClick(event, source)

        if (looksLikeCopy(source, event)) trigger()
    }

    private fun logClick(event: AccessibilityEvent, source: AccessibilityNodeInfo?) {
        val nodeText = source?.text
        val nodeDesc = source?.contentDescription
        val viewId = source?.viewIdResourceName
        val cls = source?.className ?: event.className
        Log.d(
            TAG,
            "click pkg=${event.packageName} cls=$cls " +
                "nodeText=[$nodeText] nodeDesc=[$nodeDesc] nodeId=$viewId " +
                "evText=${event.text} evDesc=[${event.contentDescription}]"
        )
    }

    /** 判断这次点击是不是「复制」，尽量覆盖各种控件结构。 */
    private fun looksLikeCopy(source: AccessibilityNodeInfo?, event: AccessibilityEvent): Boolean {
        if (matchesId(source)) return true
        if (matchesText(event.text)) return true
        if (matchesText(listOf(event.contentDescription))) return true
        if (source == null) return false

        if (matchesText(listOfNotNull(source.text, source.contentDescription))) return true

        // 向上找几层父节点：浮层工具条/图标按钮的文案常挂在父节点上。
        var parent = source.parent
        var depth = 0
        while (parent != null && depth < MAX_PARENT_DEPTH) {
            if (matchesId(parent)) return true
            if (matchesText(listOfNotNull(parent.text, parent.contentDescription))) return true
            parent = parent.parent
            depth++
        }
        return false
    }

    /** 资源 id 含 copy 也算命中（如 android:id/copy、*.id/copy）。 */
    private fun matchesId(node: AccessibilityNodeInfo?): Boolean {
        val id = node?.viewIdResourceName ?: return false
        return id.endsWith("/copy") || id.contains("/copy") || id.contains(":id/copy")
    }

    private fun matchesText(candidates: Iterable<CharSequence?>?): Boolean {
        if (candidates == null) return false
        return candidates.any { cs ->
            val text = cs?.toString() ?: return@any false
            COPY_KEYWORDS.any { text.contains(it, ignoreCase = true) }
        }
    }

    private fun trigger() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastTriggerAt < MIN_INTERVAL_MS) return
        lastTriggerAt = now
        Log.d(TAG, "检测到复制点击，触发一次抢焦点读取")
        SyncService.requestBackgroundClipboardPoke()
    }

    override fun onInterrupt() {
        // 无障碍服务被中断（用户关闭/系统回收），无需处理。
    }
}

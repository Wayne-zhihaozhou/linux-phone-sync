package com.linux.phonesync

import android.accessibilityservice.AccessibilityService
import android.content.ClipboardManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * 实验性：用无障碍识别「复制」并触发一次极短暂的抢焦点读取。
 *
 * 触发有两条路，命中任意一条即读：
 * 1. **文案/id 匹配**：点击事件或节点/父节点文案含「复制/拷贝/copy」，或资源 id 以 `/copy`
 *    结尾。适合应用自带的复制按钮（已实测豆包可用）。
 * 2. **选择菜单窗口**：监听 `TYPE_VIEW_TEXT_SELECTION_CHANGED`，用户一长按选词就进入
 *    [SELECTION_WINDOW_MS] 的窗口期；此后紧接着的**任何一次点击**都当作可能点了系统选择菜单
 *    （复制/全选/翻译…）。因为这类浮层按钮往往没有可读文案，靠这一条兜住。
 *
 * 命中后不做读操作，只通知 [SyncService.requestBackgroundClipboardPoke] 抢一次焦点；
 * 读取/去重/发送仍复用原链路（重复内容会被去重，所以窗口期误触不会重复发送）。
 *
 * 真机排查：`adb logcat -s ClipWatcher BgClipboard`。
 */
class ClipboardWatcherService : AccessibilityService() {

    companion object {
        private const val TAG = "ClipWatcher"
        /** 同一次复制可能触发多次点击事件，去抖。 */
        private const val MIN_INTERVAL_MS = 400L
        /** 复制/剪切相关的文案关键字（大小写不敏感）。 */
        private val COPY_KEYWORDS = arrayOf("复制", "拷贝", "copy", "剪切", "cut")
        /** 向上查找父节点的最大层数（浮层工具条里文案常在父节点上）。 */
        private const val MAX_PARENT_DEPTH = 3
        /** 选中文字后，把随后这段时间内的一次点击视作「可能点了选择菜单」。 */
        private const val SELECTION_WINDOW_MS = 4_000L
        /** 首次抢焦点后，隔多久再补读一次（等选择工具条/输入法让出焦点）。 */
        private const val RETRY_AFTER_MS = 450L
        /** 选中后至少过这么久，才把「窗口消失」当成点了复制（过滤输入法收起）。 */
        private const val SELECTION_MIN_AGE_MS = 500L
        /** 实验期：把每次点击都打日志，便于真机核对系统菜单发了什么。 */
        private const val LOGCAT_CLICKS = true
    }

    @Volatile
    private var lastTriggerAt = 0L

    private val handler = Handler(Looper.getMainLooper())

    /** 选词后开启的「选择菜单窗口」截止时刻；0 表示未激活。 */
    @Volatile
    private var selectionActiveUntil = 0L

    /** 最近一次选中变化的时间；用于滤掉一选中就消失的输入法窗口，避免过早抢焦点顶掉工具条。 */
    @Volatile
    private var selectionStartedAt = 0L

    /** 是否刚有过一段真实选区（from≠to），用于判定随后的「塌缩」是点了复制。 */
    @Volatile
    private var hadRealSelection = false

    /** 最近一段真实选区的文字（从节点文本按 from..to 截取），作为读剪贴板失败时的兜底。 */
    @Volatile
    private var lastRealSelectionText: String? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        Log.i(TAG, "复制检测无障碍服务已连接")
        DebugLog.add("A11y", "服务已连接")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        when (event.eventType) {
            AccessibilityEvent.TYPE_VIEW_TEXT_SELECTION_CHANGED -> onSelectionChanged(event)
            AccessibilityEvent.TYPE_VIEW_CLICKED -> onViewClicked(event)
            AccessibilityEvent.TYPE_WINDOWS_CHANGED -> onWindowsChanged(event)
            AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED -> onNotificationStateChanged(event)
        }
    }

    /**
     * 全平台通用的「刚复制」信号：Android 12+ 每次复制都会弹一个「软件图标 + 已复制」的
     * Toast，Toast 会以 `TYPE_NOTIFICATION_STATE_CHANGED` 无障碍事件发出，文本里带「已复制」。
     * 微信、豆包这类自绘菜单点复制时点击/选区都拿不到，但**这个 Toast 一定会有**。
     * 命中后抢焦点读一次剪贴板（此刻 Toast 刚弹，剪贴板已写入、通常没有键盘占焦点）。
     */
    private fun onNotificationStateChanged(event: AccessibilityEvent) {
        val joined = event.text?.joinToString(" ") { it?.toString() ?: "" } ?: ""
        Log.i(TAG, "通知/吐司 pkg=${event.packageName} text=[$joined]")
        val hit = joined.contains("已复制") || joined.contains("复制成功") ||
            joined.contains("已拷贝") || joined.contains("已剪切") ||
            joined.contains("Copied", ignoreCase = true) || joined.contains("Cut", ignoreCase = true)
        if (hit) {
            hadRealSelection = false
            selectionActiveUntil = 0L
            trigger("复制吐司「已复制」")
        }
    }

    /**
     * 真实机（vivo/微信…）点「复制」不发 click，但**会把选区塌缩成光标**，表现为一条
     * `from == to` 的选中变化。所以：
     *  - `from != to`：真实选区 → 记下选区文字、开窗口；
     *  - `from == to` 且刚有过真实选区：判定为「点了复制/取消选择」→ 触发读取（去重兜底误判）。
     * 选区文字直接从节点文本按 from..to 截取，作为剪贴板读失败时的兜底。
     */
    private fun onSelectionChanged(event: AccessibilityEvent) {
        val now = SystemClock.elapsedRealtime()
        val from = event.fromIndex
        val to = event.toIndex
        val realSelection = from >= 0 && to >= 0 && from != to

        if (realSelection) {
            val selected = extractSelectedText(event, from, to)
            if (selected != null) lastRealSelectionText = selected
            hadRealSelection = true
            selectionActiveUntil = now + SELECTION_WINDOW_MS
            selectionStartedAt = now
            Log.i(
                TAG,
                "真实选区 pkg=${event.packageName} from=$from to=$to " +
                    "选中=${selected?.length ?: -1}字"
            )
            DebugLog.add("A11y", "选区 ${from}..${to}（${selected?.length ?: -1}字）")
            return
        }

        val wasReal = hadRealSelection && now < selectionActiveUntil
        Log.i(
            TAG,
            "选区塌缩 pkg=${event.packageName} from=$from to=$to 判定复制=$wasReal " +
                "兜底文字=${lastRealSelectionText?.length ?: -1}字"
        )
        if (wasReal) {
            hadRealSelection = false
            selectionActiveUntil = 0L
            val captured = lastRealSelectionText
            if (!captured.isNullOrEmpty()) {
                // 已经拿到确切选区文字：直接发送，绕开抢焦点读剪贴板（输入法占焦点时读不到）。
                Log.i(TAG, "选区塌缩＝点了复制，直接发送选中文字（${captured.length} 字）")
                SyncService.submitAccessibilityClipboardText(captured)
            } else {
                // 没截到文字时退回老路：抢焦点读剪贴板。
                trigger("选区塌缩（点复制）")
            }
        }
    }

    /** 从被选中节点的完整文本里，按 from..to 截出选中的那段文字。 */
    private fun extractSelectedText(event: AccessibilityEvent, from: Int, to: Int): String? {
        val nodeText = event.source?.text?.toString()
        if (!nodeText.isNullOrEmpty() && to <= nodeText.length && from in 0..to) {
            val sub = nodeText.substring(from, to)
            if (sub.isNotEmpty()) return sub
        }
        // 兜底：部分控件把选中文字直接放进 event.text。
        val evText = event.text?.joinToString("") { it?.toString() ?: "" }
        return evText?.takeIf { it.isNotEmpty() }
    }

    /**
     * 关键兜底：vivo/微信的文本选择工具条点「复制」既不发 click，也只发一次选中变化，
     * 唯一可靠的信号是**工具条消失**（窗口被移除）。此刻焦点已释放、剪贴板也已写入，
     * 正是抢焦点读取的最佳时机。
     */
    private fun onWindowsChanged(event: AccessibilityEvent) {
        val changes = event.windowChanges
        val now = SystemClock.elapsedRealtime()
        val removed = (changes and AccessibilityEvent.WINDOWS_CHANGE_REMOVED) != 0
        val inWindow = now < selectionActiveUntil
        // 选中后 500ms 内的窗口消失多半是输入法收起，此时工具条还在，抢焦点会把工具条顶掉；
        // 真正的「点复制」通常发生在选完字一小会儿之后，用它来过滤。
        val oldEnough = now - selectionStartedAt >= SELECTION_MIN_AGE_MS
        if (LOGCAT_CLICKS && (removed || inWindow)) {
            Log.i(
                TAG,
                "窗口变化 pkg=${event.packageName} changes=$changes removed=$removed " +
                    "选择窗口内=$inWindow 够久=$oldEnough"
            )
        }
        if (removed && inWindow && oldEnough) {
            selectionActiveUntil = 0L
            trigger("选择工具条消失")
        }
    }

    private fun onViewClicked(event: AccessibilityEvent) {
        val source = event.source
        if (LOGCAT_CLICKS) logClick(event, source)

        if (looksLikeCopy(source, event)) {
            trigger("文案/id 匹配")
            return
        }
        if (SystemClock.elapsedRealtime() < selectionActiveUntil) {
            // 刚选完文字，这次点击很可能落在系统选择菜单上；按钮无文案也能兜住。
            selectionActiveUntil = 0L
            trigger("选择菜单窗口内点击")
        }
    }

    private fun logClick(event: AccessibilityEvent, source: AccessibilityNodeInfo?) {
        val nodeText = source?.text
        val nodeDesc = source?.contentDescription
        val viewId = source?.viewIdResourceName
        val cls = source?.className ?: event.className
        Log.i(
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

    /** 诊断用：无障碍服务能否在后台直接读到剪贴板（不经抢焦点）。 */
    private fun readClipDirect(): String? {
        return try {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clip = cm.primaryClip ?: return null
            clip.getItemAt(0)?.coerceToText(this)?.toString()?.takeIf { it.isNotEmpty() }
        } catch (_: Exception) {
            null
        }
    }

    private fun trigger(reason: String) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastTriggerAt < MIN_INTERVAL_MS) return
        lastTriggerAt = now
        Log.i(TAG, "检测到复制（$reason），触发抢焦点读取")
        // 立刻读一次；再晚一点补读一次——系统选择工具条/输入法常在点击后还要占一小会儿焦点，
        // 第一次容易读空，第二次等它让出焦点后通常能读到。内容没变会被去重，不会重复发送。
        SyncService.requestBackgroundClipboardPoke()
        handler.postDelayed({ SyncService.requestBackgroundClipboardPoke() }, RETRY_AFTER_MS)
    }

    override fun onInterrupt() {
        // 无障碍服务被中断（用户关闭/系统回收），无需处理。
    }
}

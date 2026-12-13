package com.linux.phonesync

import android.app.KeyguardManager
import android.content.Context
import android.graphics.PixelFormat
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager

/**
 * 后台读剪贴板引擎（Android 10+ 专用 workaround）。
 *
 * ## 为什么非要焦点
 * AOSP `ClipboardService.clipboardAccessAllowed()` 对 `OP_READ_CLIPBOARD` 的判定是：
 * 默认输入法 / 当前拥有窗口焦点 / 持有签名权限 `READ_CLIPBOARD_IN_BACKGROUND`，三者之一。
 * 而且 `sendClipChangedBroadcast()` 用的**同一个判定**去过滤监听者——所以后台 App 连
 * `OnPrimaryClipChangedListener` 回调都收不到，「用户复制了」这件事系统根本不告诉后台 App。
 *
 * 结论：免 root 的后台同步只能是「周期性去看一眼」，而看的那一瞬间必须持有焦点。
 * 本类全部代码都是为了让这一眼尽量看不见——不抢不该抢的时刻、不挡触摸、不长时间占用。
 *
 * ## 具体做了四件事
 * 1. **窗口永不参与触摸**：常驻窗口是屏幕正中的 1x1，`FLAG_NOT_TOUCHABLE` 从不清除
 *    （AOSP `WindowState.canReceiveKeys()` 不检查 NOT_TOUCHABLE，所以保留它也能拿到焦点），
 *    读取时只翻转 `FLAG_NOT_FOCUSABLE`。位置在正中，既不碰状态栏下拉，也不碰侧滑返回的手势边。
 *    万一某机型确实要靠「可触摸」才肯给焦点，连续失败 3 次后自动降级为可触摸模式并记住。
 * 2. **只在值得的时刻读**：灭屏、锁屏、正在放音/通话（视频、音乐、游戏、语音）
 *    或我们自己的界面在前台时，一次都不抢。
 * 3. **按复制行为调频**：读到新内容说明用户正在复制 → 保持灵敏（[SMART_INTERVAL_MS]）；
 *    连续读到同样的内容说明用户没在复制 → 指数退避到 [MAX_INTERVAL_MS]；
 *    读取失败（厂商限制）→ 退避更狠，连续失败若干次后冷静一分钟，避免反复弹系统提示。
 * 4. **占用极短**：拿到内容立刻交还焦点，单次占用上限 [FOCUS_TIMEOUT_MS]；[IDLE_DETACH_MS]
 *    内没有读到过新内容就把窗口整个摘掉，避免长期挂着「正在其他应用上方显示」。
 */
class BackgroundClipboardReader(
    private val context: Context,
    /** 真正读剪贴板（由 SyncService 提供，失败返回 null）。 */
    private val readClipboard: () -> String?,
    /** 外部门控：是否值得现在读（有连接、App 不在前台、未被抑制）。 */
    private val gate: () -> Boolean,
    /** 基准间隔（毫秒）；返回 0 表示当前模式不允许后台读取。 */
    private val baseIntervalMs: () -> Long,
    /** 读到非空文本时回调（去重与发送由调用方负责）。 */
    private val onText: (String) -> Unit
) {

    companion object {
        private const val TAG = "BgClipboard"

        // ---- 模式（存在 settings SharedPreferences 里，MainActivity 提供 UI 切换） ----
        /** 后台不读，只在 App 前台同步 / 用户手动同步。 */
        const val MODE_OFF = "off"
        /**
         * 默认：只在「复制事件」（无障碍检测/手动同步）触发时读一次，不做定时轮询。
         * 抢焦点仅发生在那一瞬间，平时完全不打扰；配合 [ClipboardWatcherService] 使用。
         */
        const val MODE_EVENT = "event"
        /** 老行为：按复制行为自适应间隔轮询，没在复制时几乎不打扰。 */
        const val MODE_SMART = "smart"
        /** 老行为：固定 1s 读一次。 */
        const val MODE_FAST = "fast"

        const val PREF_MODE = "bg_clip_mode"
        /** 降级开关：true 表示焦点态窗口临时允许触摸（少数机型必须如此）。 */
        const val PREF_TOUCHABLE_FOCUS = "bg_clip_touchable_focus"

        /** smart 模式的基准间隔：用户正在复制时的最小间隔。 */
        const val SMART_INTERVAL_MS = 900L
        /** fast 模式固定间隔（老行为）。 */
        const val FAST_INTERVAL_MS = 1_000L

        /** 抢到焦点后到真正可读之间的系统延迟。 */
        private const val FOCUS_SETTLE_MS = 24L
        private const val READ_RETRY_MS = 16L
        private const val READ_TRIES = 10
        /** 单次抢焦点的时间上限：超过就必须还回去，下次再说。 */
        private const val FOCUS_TIMEOUT_MS = 240L
        private const val GATE_IDLE_RETRY_MS = 800L
        /** poke 触发后延迟多久再抢焦点（让选择工具条/输入法先让出焦点）。 */
        private const val POKE_SETTLE_MS = 250L
        /** 灭屏/放音/缺权限时的重试间隔。 */
        private const val IDLE_RETRY_MS = 3_000L
        /** 长时间没有读取请求就把窗口整个摘掉。 */
        private const val IDLE_DETACH_MS = 90_000L
        /** 读到旧内容时的退避倍数与上限。 */
        private const val IDLE_SLOWDOWN = 1.7
        private const val MAX_INTERVAL_MS = 4_000L
        /** 读取失败时的退避倍数与上限。 */
        private const val FAIL_SLOWDOWN = 2.0
        private const val MAX_FAIL_INTERVAL_MS = 20_000L
        private const val FAIL_LIMIT = 5
        private const val FAIL_COOLDOWN_MS = 60_000L
        /** 读到新内容后维持「灵敏期」的时长（连续复制时保持灵敏）。 */
        private const val ACTIVE_MS = 6_000L
        /** 连续失败多少次后改成可触摸焦点模式。 */
        private const val TOUCH_FALLBACK_FAILS = 3

        fun modeOf(context: Context): String =
            context.getSharedPreferences("settings", Context.MODE_PRIVATE)
                .getString(PREF_MODE, MODE_EVENT) ?: MODE_EVENT

        fun intervalOf(context: Context): Long = when (modeOf(context)) {
            MODE_OFF -> 0L
            // 仅事件触发：不设轮询间隔，只有 poke() 时才读。
            MODE_EVENT -> 0L
            MODE_FAST -> FAST_INTERVAL_MS
            else -> SMART_INTERVAL_MS
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    private var armed = false
    private var scheduled = false
    private var busy = false
    private var generation = 0

    private var view: View? = null
    private var params: WindowManager.LayoutParams? = null
    private var focused = false
    /** 当前这次读取的「拿到焦点」回调；窗口只注册一次 ViewTreeObserver 监听。 */
    private var focusCallback: (() -> Unit)? = null

    private var nextIntervalMs = 0L
    private var activeUntilMs = 0L
    /** 最近一次读到「新内容」的时间；窗口空闲多久后摘掉以它为基准。 */
    private var lastChangeAtMs = 0L
    private var lastTextHash = 0
    private var lastTextLength = -1
    private var failStreak = 0
    private var failTotal = 0
    private var cooldownUntilMs = 0L

    private val loopRunnable = Runnable { tick() }

    // ------------------------------------------------------------------ 对外接口

    /** 开始后台读取循环（重复调用无害）。事件模式不排轮询，只等 poke()。 */
    fun arm() = runOnMain {
        if (armed) return@runOnMain
        armed = true
        nextIntervalMs = 0L
        lastChangeAtMs = SystemClock.elapsedRealtime()
        if (!eventOnlyMode()) schedule(0L)
        Log.i(TAG, "后台剪贴板读取已启动，模式=${modeOf(context)}")
    }

    /** 停止后台读取循环，并交还焦点、摘掉窗口。 */
    fun disarm() = runOnMain {
        armed = false
        handler.removeCallbacks(loopRunnable)
        scheduled = false
        cancelCurrentRead()
        detachWindow()
    }

    /** 立即读一次（用户从通知栏点「同步剪贴板」等手动场景）。 */
    fun poke() = runOnMain {
        if (!armed) return@runOnMain
        cooldownUntilMs = 0L
        failStreak = 0
        nextIntervalMs = 0L
        handler.removeCallbacks(loopRunnable)
        scheduled = false
        // 稍微等一小会儿再抢焦点：刚点完「复制」时，选择工具条/输入法可能还占着焦点，
        // 立刻抢容易读空；延迟这一下能让系统先把焦点让出来、剪贴板也肯定已写入。
        schedule(POKE_SETTLE_MS)
    }

    /** Service 销毁时调用：彻底释放。 */
    fun release() = runOnMain {
        armed = false
        handler.removeCallbacks(loopRunnable)
        scheduled = false
        cancelCurrentRead()
        removeWindow()
    }

    /** 当前是否处于「窗口已挂上」状态，便于 Service 打日志。 */
    val hasWindow: Boolean
        get() = view != null

    // ------------------------------------------------------------------ 调度

    private fun schedule(delayMs: Long) {
        if (scheduled) return
        scheduled = true
        handler.postDelayed(loopRunnable, delayMs.coerceAtLeast(0L))
    }

    private fun tick() {
        scheduled = false
        if (!armed) return
        val eventOnly = eventOnlyMode()
        if (!eventOnly && baseIntervalMs() <= 0L) {
            // 模式已关闭：别再挂窗口，但保留循环以便用户改回后立即恢复。
            cancelCurrentRead()
            detachWindow()
            schedule(GATE_IDLE_RETRY_MS)
            return
        }
        if (busy) {
            if (!eventOnly) schedule(GATE_IDLE_RETRY_MS)
            return
        }
        if (SystemClock.elapsedRealtime() < cooldownUntilMs) {
            // 冷静期：厂商限制导致一直读不到，别继续招惹系统，等一会儿再说。
            if (!eventOnly) schedule(IDLE_RETRY_MS)
            return
        }
        if (!gate()) {
            if (!eventOnly) schedule(GATE_IDLE_RETRY_MS)
            return
        }
        if (!deviceReady()) {
            // 灭屏/放音/无悬浮窗权限：不是「马上就会好」的状态，慢点再看，别空转耗电。
            if (!eventOnly) schedule(IDLE_RETRY_MS)
            return
        }
        beginRead()
    }

    /**
     * 用户此刻是否处于「可以悄悄抢一下焦点」的状态。
     *
     * 灭屏/锁屏：读不到，也没意义。
     * 有音频在放（视频、音乐、游戏、通话）：抢焦点会打断对方，坚决不抢。
     */
    private fun deviceReady(): Boolean {
        if (view == null && !Settings.canDrawOverlays(context)) {
            // 没有悬浮窗权限：连窗口都建不了，直接退避，别空转。
            return false
        }
        return try {
            val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
            if (!pm.isInteractive) return false
            val km = context.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
            if (km.isKeyguardLocked) return false
            val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            if (am.isMusicActive) return false
            if (am.mode != AudioManager.MODE_NORMAL) return false
            true
        } catch (_: Exception) {
            true
        }
    }

    /** 当前应该等多久再读下一次。 */
    private fun currentInterval(base: Long): Long {
        if (nextIntervalMs <= 0L) nextIntervalMs = base
        // 灵敏期：用户正在连续复制，保持基准间隔。
        if (SystemClock.elapsedRealtime() < activeUntilMs) nextIntervalMs = base
        return nextIntervalMs.coerceIn(base, MAX_FAIL_INTERVAL_MS)
    }

    private fun scheduleNext() {
        if (!armed) return
        attachDetachTimer()
        if (eventOnlyMode()) return   // 事件模式：读完即止，等下一次 poke()，不做定时轮询。
        val base = baseIntervalMs()
        if (base <= 0L) {
            schedule(GATE_IDLE_RETRY_MS)
            return
        }
        schedule(currentInterval(base))
    }

    /** 仅由复制事件/手动触发读取，不做定时轮询。 */
    private fun eventOnlyMode(): Boolean = modeOf(context) == MODE_EVENT

    // ------------------------------------------------------------------ 单次读取

    private fun beginRead() {
        if (ensureWindow() == null) {
            noteFailure()
            scheduleNext()
            return
        }
        busy = true
        val gen = ++generation
        Log.i(TAG, "开始读取（抢焦点）")
        var finished = false
        var attempts = 0
        var gotFocus = false
        val deadline = SystemClock.elapsedRealtime() + FOCUS_TIMEOUT_MS

        fun finish(text: String?) {
            if (finished || gen != generation) return
            finished = true
            busy = false
            focusCallback = null
            setFocused(false)
            Log.i(TAG, "读取结束 text=${text?.length ?: -1} gotFocus=$gotFocus")
            when {
                !text.isNullOrEmpty() -> noteSuccess(text)
                // 拿到焦点说明机制本身是通的，只是剪贴板当前为空：不算失败。
                gotFocus -> noteEmpty()
                else -> noteFailure()
            }
            scheduleNext()
        }

        fun attemptRead() {
            if (finished || gen != generation) return
            if (view?.hasWindowFocus() == true) gotFocus = true
            val text = readClipboard()
            if (!text.isNullOrEmpty()) {
                finish(text)
                return
            }
            if (attempts >= READ_TRIES || SystemClock.elapsedRealtime() >= deadline) {
                finish(null)
                return
            }
            attempts++
            handler.postDelayed({ attemptRead() }, READ_RETRY_MS)
        }

        // 拿到焦点就立刻读，不必等定时器；监听器在创建窗口时只注册一次。
        focusCallback = {
            if (gen == generation) {
                gotFocus = true
                attemptRead()
            }
        }
        setFocused(true)
        handler.postDelayed({ attemptRead() }, FOCUS_SETTLE_MS)
        // 兜底：无论有没有拿到焦点，都不可能占用超过这个时间。
        handler.postDelayed({ finish(null) }, FOCUS_TIMEOUT_MS + 40L)
    }

    private fun cancelCurrentRead() {
        generation++
        busy = false
        focusCallback = null
        setFocused(false)
    }

    private fun noteSuccess(text: String) {
        failStreak = 0
        failTotal = 0
        val hash = text.hashCode()
        val changed = hash != lastTextHash || text.length != lastTextLength
        lastTextHash = hash
        lastTextLength = text.length
        if (changed) {
            // 用户刚复制过：接下来一段时间保持灵敏，复制动作往往是连着的。
            val now = SystemClock.elapsedRealtime()
            activeUntilMs = now + ACTIVE_MS
            lastChangeAtMs = now
            nextIntervalMs = 0L
        } else if (fixedIntervalMode()) {
            nextIntervalMs = baseIntervalMs().coerceAtLeast(1L)
        } else {
            // 内容没变，说明用户没在复制：退避，减少无谓的焦点抢占。
            val base = baseIntervalMs().coerceAtLeast(1L)
            nextIntervalMs = (nextIntervalMs.coerceAtLeast(base) * IDLE_SLOWDOWN)
                .toLong()
                .coerceAtMost(MAX_INTERVAL_MS)
        }
        onText(text)
    }

    /** 抢到了焦点但剪贴板是空的：机制正常，按「没人复制」处理，不计失败。 */
    private fun noteEmpty() {
        failStreak = 0
        failTotal = 0
        val base = baseIntervalMs().coerceAtLeast(1L)
        if (fixedIntervalMode()) {
            nextIntervalMs = base
            return
        }
        if (nextIntervalMs <= 0L) nextIntervalMs = base
        nextIntervalMs = (nextIntervalMs * IDLE_SLOWDOWN)
            .toLong()
            .coerceAtMost(MAX_INTERVAL_MS)
    }

    private fun noteFailure() {
        val base = baseIntervalMs().coerceAtLeast(1L)
        failStreak++
        failTotal++
        nextIntervalMs = if (fixedIntervalMode()) {
            base
        } else {
            (nextIntervalMs.coerceAtLeast(base) * FAIL_SLOWDOWN)
                .toLong()
                .coerceAtMost(MAX_FAIL_INTERVAL_MS)
        }

        if (!touchableFocusMode() && failTotal >= TOUCH_FALLBACK_FAILS) {
            // 少数机型只有「可触摸」的窗口才肯给焦点，降级换功能可用性。
            prefs.edit().putBoolean(PREF_TOUCHABLE_FOCUS, true).apply()
            Log.w(TAG, "连续 $failTotal 次未能在不可触摸窗口上读到剪贴板，改为可触摸焦点模式")
        }
        if (failStreak >= FAIL_LIMIT) {
            failStreak = 0
            cooldownUntilMs = SystemClock.elapsedRealtime() + FAIL_COOLDOWN_MS
            Log.w(TAG, "后台读取连续失败，暂停 ${FAIL_COOLDOWN_MS / 1000}s 后再试")
        }
    }

    private fun touchableFocusMode(): Boolean = prefs.getBoolean(PREF_TOUCHABLE_FOCUS, false)

    /** 「极速」模式保持固定的 1s 间隔，不做退避（用户明确要灵敏）。 */
    private fun fixedIntervalMode(): Boolean = modeOf(context) == MODE_FAST

    // ------------------------------------------------------------------ 窗口

    private fun ensureWindow(): View? {
        view?.let { return it }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        if (!Settings.canDrawOverlays(context)) {
            Log.w(TAG, "缺少悬浮窗权限，无法在后台读取剪贴板")
            return null
        }
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }
        // 常驻态：不可获焦、不可触摸、不接管触摸模态，屏幕正中 1x1，
        // 因此既挡不到状态栏/手势边，也吃不到任何一次点击。
        val flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
        val lp = WindowManager.LayoutParams(1, 1, type, flags, PixelFormat.TRANSLUCENT).apply {
            gravity = Gravity.CENTER
            x = 0
            y = 0
            alpha = 0.01f
            // 焦点切换时不要动输入法的显隐状态（尽力而为，部分 ROM 仍会收键盘）。
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_STATE_UNCHANGED or
                WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
        }
        val v = View(context).apply {
            isFocusable = true
            isFocusableInTouchMode = true
        }
        return try {
            windowManager.addView(v, lp)
            view = v
            params = lp
            focused = false
            // 视图 attach 之后的 ViewTreeObserver 才是窗口真正使用的那个，这里注册一次即可。
            v.viewTreeObserver.addOnWindowFocusChangeListener { hasFocus ->
                if (hasFocus) focusCallback?.invoke()
            }
            Log.i(TAG, "剪贴板读取窗口已挂上")
            v
        } catch (e: Exception) {
            Log.w(TAG, "添加剪贴板读取窗口失败: ${e.message}")
            removeWindow()
            null
        }
    }

    /**
     * 只翻转 `FLAG_NOT_FOCUSABLE`：`FLAG_NOT_TOUCHABLE` 始终保持，
     * 窗口因此永远不参与触摸分发。降级模式下才会临时允许触摸。
     */
    private fun setFocused(on: Boolean) {
        val v = view ?: return
        val cur = params ?: return
        if (focused == on) return
        val lp = WindowManager.LayoutParams(
            cur.width, cur.height, cur.type, cur.flags, cur.format
        ).apply {
            gravity = cur.gravity
            x = cur.x
            y = cur.y
            alpha = cur.alpha
            softInputMode = cur.softInputMode
        }
        lp.flags = if (on) {
            var f = lp.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
            if (touchableFocusMode()) {
                f = f and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
            }
            f
        } else {
            lp.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        }
        try {
            windowManager.updateViewLayout(v, lp)
            params = lp
            focused = on
            if (on) v.requestFocus()
        } catch (e: Exception) {
            Log.w(TAG, "切换剪贴板读取窗口焦点失败: ${e.message}")
            removeWindow()
        }
    }

    /**
     * 长时间没有读到「新内容」就把窗口整个摘掉：此时用户显然没在复制，
     * 没必要让系统一直认为我们在「显示在其他应用上层」。下次要读时再按需挂回来。
     */
    private fun attachDetachTimer() {
        handler.removeCallbacks(detachRunnable)
        handler.postDelayed(detachRunnable, IDLE_DETACH_MS)
    }

    private val detachRunnable: Runnable = object : Runnable {
        override fun run() {
            if (busy) {
                handler.postDelayed(this, 5_000L)
                return
            }
            val idle = SystemClock.elapsedRealtime() - lastChangeAtMs
            if (idle >= IDLE_DETACH_MS) {
                if (view != null) {
                    removeWindow()
                    Log.d(TAG, "空闲 ${IDLE_DETACH_MS / 1000}s 没有新的复制，摘下剪贴板读取窗口")
                }
            } else {
                handler.postDelayed(this, (IDLE_DETACH_MS - idle).coerceAtLeast(1_000L))
            }
        }
    }

    private fun detachWindow() {
        handler.removeCallbacks(detachRunnable)
        if (busy) return
        removeWindow()
    }

    private fun removeWindow() {
        handler.removeCallbacks(detachRunnable)
        cancelFocusSilently()
        val v = view ?: return
        view = null
        params = null
        focused = false
        focusCallback = null
        try {
            windowManager.removeViewImmediate(v)
        } catch (_: Exception) {
        }
    }

    private fun cancelFocusSilently() {
        val v = view ?: return
        val cur = params ?: return
        if (!focused) return
        val lp = WindowManager.LayoutParams(
            cur.width, cur.height, cur.type, cur.flags, cur.format
        ).apply {
            gravity = cur.gravity
            x = cur.x
            y = cur.y
            alpha = cur.alpha
            softInputMode = cur.softInputMode
        }
        lp.flags = lp.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        try {
            windowManager.updateViewLayout(v, lp)
            params = lp
        } catch (_: Exception) {
        }
        focused = false
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else handler.post(block)
    }
}

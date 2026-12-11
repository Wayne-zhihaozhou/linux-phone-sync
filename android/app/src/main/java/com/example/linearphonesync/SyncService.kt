package com.example.linearphonesync

import android.Manifest
import android.annotation.SuppressLint
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.OpenableColumns
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewTreeObserver
import android.view.WindowManager
import android.webkit.MimeTypeMap
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 前台服务：维持与主机的长连接，负责
 *
 *   - 主机剪贴板 -> 本机剪贴板（后台直接写）；
 *   - 本机剪贴板 -> 主机（Android 10+ 后台读受限，用 1px 悬浮窗短暂取得焦点来读）；
 *   - 手机文件 -> 主机（流式上传）；
 *   - 主机文件 -> 手机（保存到 Download/LinuxPhoneSync，Android 10+ 用 MediaStore）。
 */
class SyncService : Service() {

    companion object {
        const val TAG = "SyncService"

        /** 「最近收到的文件」历史列表 key（与 MainActivity 保持一致：JSON 数组，最新在前）。 */
        private const val KEY_RECENT_HISTORY = "recent_files_history"

        /** 「最近收到的文件」历史缓存上限，避免 prefs 无限增长。 */
        private const val MAX_RECENT_FILES = 100

        private const val OP_CONTROL = 1      // 与 host/daemon.py 完全一致
        private const val OP_FILEDATA = 2
        private const val DEFAULT_PORT = 5342
        private const val CONNECT_TIMEOUT_MS = 8000
        private const val RECONNECT_MS = 3000L
        /** 连续无有效连接超过该毫秒数（默认 10 分钟）即自动退出应用。 */
        private const val IDLE_TIMEOUT_MS = 600_000L
        private const val CHUNK = 64 * 1024
        private const val MAX_FRAME_BYTES = 16 * 1024 * 1024
        private const val MAX_CLIPBOARD_CHARS = 1_000_000
        private const val PROTOCOL_VERSION = 2

        /**
         * App 退到后台后，系统既不给剪贴板回调也不允许读。这里定时用 1px 悬浮窗
         * 抢一次焦点再读，是 Android 10+ 免 root 的唯一通用方案。
         */
        /** 后台剪贴板轮询间隔（毫秒）：固定 1 秒。 */
        const val BG_POLL_FIXED_MS = 1_000L
        private const val OVERLAY_FOCUS_SETTLE_MS = 30L
        private const val OVERLAY_READ_RETRY_MS = 50L
        private const val OVERLAY_READ_TRIES = 10
        private const val OVERLAY_TIMEOUT_MS = 1_000L
        private const val HOST_WRITE_GRACE_MS = 1_200L

        private const val CHANNEL_FG = "lp_sync_foreground"
        private const val CHANNEL_EVENTS = "lp_sync_events"
        private const val NOTIF_FG_ID = 1001
        private const val NOTIF_EVENT_ID = 1003
        private const val NOTIF_FILE_ID_BASE = 2000

        // 启动/停止/发送文件/立即同步剪贴板指令（Activity -> Service）
        const val ACTION_CONNECT = "com.example.linearphonesync.ACTION_CONNECT"
        const val ACTION_DISCONNECT = "com.example.linearphonesync.ACTION_DISCONNECT"
        const val ACTION_SEND_FILE = "com.example.linearphonesync.ACTION_SEND_FILE"
        const val ACTION_SYNC_CLIPBOARD = "com.example.linearphonesync.ACTION_SYNC_CLIPBOARD"

        // Service -> Activity 的应用内广播
        const val ACTION_CLIPBOARD_UPDATE = "com.example.linearphonesync.ACTION_CLIPBOARD_UPDATE"
        const val ACTION_STATUS = "com.example.linearphonesync.ACTION_STATUS"
        const val ACTION_FILE_RECEIVED = "com.example.linearphonesync.ACTION_FILE_RECEIVED"
        const val ACTION_EXIT = "com.example.linearphonesync.ACTION_EXIT"
        const val EXTRA_TEXT = "text"
        const val EXTRA_CONNECTED = "connected"
        const val EXTRA_STATUS_TEXT = "status_text"
    }

    // ---- 发送队列里的一条控制帧 ----
    private class OutFrame(val body: ByteArray)
    private object Quit

    /** 一条 TCP 长连接：独立的发送队列、写锁和 writer 线程。 */
    private class Connection(val socket: Socket) {
        val out = BufferedOutputStream(socket.getOutputStream())
        val outQueue = LinkedBlockingQueue<Any>()
        val writeLock = Any()
        val tornDown = AtomicBoolean(false)
        @Volatile var writerThread: Thread? = null
    }

    private class IncomingFile(
        val id: String,
        val name: String,
        val size: Long,
        val opened: OpenedFile
    ) {
        var received: Long = 0
    }

    private lateinit var prefs: SharedPreferences
    private lateinit var notificationManager: NotificationManagerCompat
    private lateinit var clipboardManager: ClipboardManager
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile private var running = false
    @Volatile private var conn: Connection? = null
    // 空闲超时：连续无有效连接超过 IDLE_TIMEOUT_MS 即自动退出应用。
    @Volatile private var supervisorStartAtMs = 0L
    @Volatile private var hadConnection = false
    @Volatile private var lastActiveAtMs = 0L
    private val socketLock = Any()
    @Volatile private var supervisorThread: Thread? = null
    private val uploadLock = Any()

    @Volatile private var foregroundStarted = false

    // 剪贴板状态
    private var overlayView: View? = null
    private var overlayParams: WindowManager.LayoutParams? = null
    private var overlayBusy = false
    private var overlayOnFocus: (() -> Unit)? = null
    private var overlayGeneration = 0
    @Volatile private var lastAppliedHostHash: String? = null
    @Volatile private var lastSentLocalHash: String? = null
    @Volatile private var pendingClipboard: String? = null
    @Volatile private var lastHostWriteAt = 0L
    private var bgPollScheduled = false
    private var fileNotifSeq = NOTIF_FILE_ID_BASE

    // 主机 -> 手机 的接收文件状态
    private var incoming: IncomingFile? = null
    private val incomingLock = Any()

    private val clipListener = ClipboardManager.OnPrimaryClipChangedListener {
        mainHandler.post { onLocalClipboardChanged() }
    }

    // ------------------------------------------------------------------ 生命周期
    override fun onCreate() {
        super.onCreate()
        prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        notificationManager = NotificationManagerCompat.from(this)
        ensureChannels()
        clipboardManager = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
        try {
            clipboardManager.addPrimaryClipChangedListener(clipListener)
        } catch (e: Exception) {
            Log.w(TAG, "注册剪贴板监听失败: ${e.message}")
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CONNECT -> {
                prefs.edit().putBoolean("want_connected", true).apply()
                ensureForeground()
                startSupervisor()
            }
            ACTION_DISCONNECT -> {
                prefs.edit().putBoolean("want_connected", false).apply()
                shutdownEverything()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_SEND_FILE -> {
                ensureForeground()
                if (!running) startSupervisor()
                val uri = intent.data
                if (uri != null) {
                    enqueueUpload(uri)
                } else {
                    Log.w(TAG, "ACTION_SEND_FILE 没有携带 URI")
                }
            }
            ACTION_SYNC_CLIPBOARD -> {
                if (prefs.getBoolean("want_connected", false)) {
                    ensureForeground()
                    if (!running) startSupervisor()
                    mainHandler.post { syncClipboardNow() }
                }
            }
            else -> {
                // 系统重启服务（intent 为 null）或未知 action
                if (intent == null && !prefs.getBoolean("want_connected", false)) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                ensureForeground()
                if (prefs.getBoolean("want_connected", false)) {
                    startSupervisor()
                } else {
                    stopSelf()
                    return START_NOT_STICKY
                }
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        shutdownEverything()
        try {
            if (::clipboardManager.isInitialized) {
                clipboardManager.removePrimaryClipChangedListener(clipListener)
            }
        } catch (_: Exception) {
        }
        mainHandler.removeCallbacksAndMessages(null)
        removeOverlay()
        try {
            stopForeground(Service.STOP_FOREGROUND_REMOVE)
        } catch (_: Exception) {
        }
        super.onDestroy()
    }

    // ------------------------------------------------------------------ 连接管理
    @Synchronized
    private fun startSupervisor() {
        ensureForeground()
        if (running) return
        if (hostConfig() == null) {
            updateStatus(false, getString(R.string.status_no_host))
            return
        }
        running = true
        supervisorStartAtMs = SystemClock.elapsedRealtime()
        val t = Thread {
            while (running) {
                // 连续空闲超过阈值：退出应用（停止服务 + 结束 Activity）。
                if (shouldExitOnIdle()) {
                    exitDueToIdle()
                    break
                }
                try {
                    val c = ensureConnected()
                    noteLive()
                    receiveLoop(c)
                } catch (e: Exception) {
                    if (running) Log.w(TAG, "连接中断: ${e.message}")
                }
                if (!running) break
                updateStatus(false, getString(R.string.status_reconnecting))
                try {
                    TimeUnit.MILLISECONDS.sleep(RECONNECT_MS)
                } catch (_: InterruptedException) {
                    break
                }
            }
            Log.i(TAG, "同步线程结束")
        }
        supervisorThread = t
        t.start()
        startBackgroundClipboardPolling()
    }

    private fun shutdownEverything() {
        running = false
        stopBackgroundClipboardPolling()
        removeOverlay()
        synchronized(socketLock) {
            val c = conn
            conn = null
            if (c != null) teardown(c)
        }
        supervisorThread?.interrupt()
        supervisorThread = null
        abortIncoming()
        updateStatus(false, getString(R.string.status_offline))
    }

    private fun ensureConnected(): Connection {
        synchronized(socketLock) {
            val existing = conn
            if (existing != null && existing.socket.isConnected && !existing.socket.isClosed) {
                return existing
            }
            if (existing != null) {
                teardown(existing)
            }
            val cfg = hostConfig() ?: throw IOException("未配置主机地址")
            val (host, port) = cfg
            val s = Socket()
            try {
                s.tcpNoDelay = true
                s.keepAlive = true
                s.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
            } catch (e: Exception) {
                try {
                    s.close()
                } catch (_: Exception) {
                }
                throw e
            }

            val c = try {
                Connection(s)
            } catch (e: Exception) {
                try {
                    s.close()
                } catch (_: Exception) {
                }
                throw e
            }

            val hello = JSONObject()
                .put("type", "hello")
                .put("device", "${Build.MODEL ?: "Android"}/${appVersion()}")
                .put(
                    "features",
                    JSONArray()
                        .put("clipboard")
                        .put("file_upload")
                        .put("file_download")
                )
            // hello 必须排在队列最前面
            c.outQueue.offer(OutFrame(hello.toString().toByteArray(Charsets.UTF_8)))
            conn = c
            startWriter(c)
            updateStatus(true, getString(R.string.status_connected, "$host:$port"))
            Log.i(TAG, "已连接主机 $host:$port")

            pendingClipboard?.let { text ->
                pendingClipboard = null
                c.outQueue.offer(OutFrame(clipboardJson(text).toString().toByteArray(Charsets.UTF_8)))
                Log.i(TAG, "补发断线期间积压的剪贴板")
            }
            return c
        }
    }

    /** 标记连接仍活跃：刷新「最近活跃」时间戳，取消本次空闲计时。 */
    private fun noteLive() {
        hadConnection = true
        lastActiveAtMs = SystemClock.elapsedRealtime()
    }

    /** 当前无有效连接且自上次活跃（或启动）起超过 IDLE_TIMEOUT_MS 时返回 true。 */
    private fun shouldExitOnIdle(): Boolean {
        val c = conn
        if (c != null && c.socket.isConnected && !c.socket.isClosed) {
            noteLive()
            return false
        }
        return idleExceeded()
    }

    private fun idleExceeded(): Boolean {
        val ref = if (hadConnection) lastActiveAtMs else supervisorStartAtMs
        return SystemClock.elapsedRealtime() - ref >= IDLE_TIMEOUT_MS
    }

    /** 因连续未建立有效连接而主动退出：停止前台服务并结束应用。 */
    private fun exitDueToIdle() {
        Log.i(TAG, "连续 ${IDLE_TIMEOUT_MS / 60_000L} 分钟未建立有效连接，退出应用")
        running = false
        supervisorThread?.interrupt()
        supervisorThread = null
        stopBackgroundClipboardPolling()
        removeOverlay()
        synchronized(socketLock) {
            val c = conn
            conn = null
            if (c != null) teardown(c)
        }
        abortIncoming()
        // 主动退出：标记 want_connected=false，防止 START_STICKY 又把服务重新拉起。
        prefs.edit().putBoolean("want_connected", false).apply()
        try {
            stopForeground(Service.STOP_FOREGROUND_REMOVE)
        } catch (_: Exception) {}
        try {
            sendBroadcast(Intent(ACTION_EXIT).setPackage(packageName))
        } catch (_: Exception) {}
        stopSelf()
    }

    private fun startWriter(c: Connection) {
        val t = Thread {
            try {
                while (true) {
                    val item = c.outQueue.take()
                    if (item === Quit) break
                    if (item is OutFrame) {
                        synchronized(c.writeLock) {
                            writeFrame(c.out, OP_CONTROL, item.body)
                        }
                    }
                }
            } catch (_: InterruptedException) {
                // 服务停止
            } catch (e: Exception) {
                Log.w(TAG, "发送线程结束: ${e.message}")
            } finally {
                teardown(c)
            }
        }
        c.writerThread = t
        t.start()
    }

    private fun teardown(c: Connection) {
        if (!c.tornDown.compareAndSet(false, true)) return
        synchronized(socketLock) {
            if (conn === c) conn = null
        }
        c.outQueue.clear()
        c.outQueue.offer(Quit)
        try {
            c.socket.close()
        } catch (_: Exception) {
        }
        if (running) {
            updateStatus(false, getString(R.string.status_reconnecting))
        }
        Log.i(TAG, "连接已断开")
    }

    private fun receiveLoop(c: Connection) {
        val ins = BufferedInputStream(c.socket.getInputStream())
        try {
            while (running && !c.socket.isClosed) {
                noteLive()
                val frame = readFrame(ins) ?: break
                when (frame.first) {
                    OP_CONTROL -> handleControl(frame.second)
                    OP_FILEDATA -> handleFileData(frame.second)
                    else -> Log.w(TAG, "未知帧类型 ${frame.first}，丢弃")
                }
            }
        } catch (e: Exception) {
            if (running) Log.w(TAG, "接收循环结束: ${e.message}")
        } finally {
            abortIncoming()
            teardown(c)
        }
    }

    private fun hostConfig(): Pair<String, Int>? {
        val raw = prefs.getString("host", "")?.trim().orEmpty()
        if (raw.isEmpty()) return null
        // [IPv6]:port
        if (raw.startsWith("[")) {
            val end = raw.indexOf(']')
            if (end > 0) {
                val host = raw.substring(1, end)
                val rest = raw.substring(end + 1)
                val port = if (rest.startsWith(":")) {
                    rest.substring(1).toIntOrNull() ?: DEFAULT_PORT
                } else {
                    DEFAULT_PORT
                }
                return if (host.isEmpty()) null else host to port
            }
        }
        // 裸 IPv6（没有端口）直接当主机名
        if (raw.count { it == ':' } > 1) return raw to DEFAULT_PORT
        val idx = raw.lastIndexOf(':')
        if (idx > 0 && idx < raw.length - 1) {
            val tail = raw.substring(idx + 1)
            if (tail.all { it.isDigit() }) {
                return raw.substring(0, idx).trim() to (tail.toIntOrNull() ?: DEFAULT_PORT)
            }
        }
        return raw to DEFAULT_PORT
    }

    // ------------------------------------------------------------------ 后台剪贴板轮询
    //
    // Android 12+ 的 ClipboardService 在发送「剪贴板变化」回调前会检查调用方是否
    // 有焦点，后台 App 根本收不到 OnPrimaryClipChangedListener。所以不能只靠监听：
    // App 退到后台后改为定时轮询，每次短暂加一个可获焦的 1px 悬浮窗，读到内容后
    // 立刻移除。前台时仍然由监听器即时触发，不需要轮询。

    private val bgPollRunnable = Runnable { backgroundClipboardPollTick() }

    private fun startBackgroundClipboardPolling() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        if (bgPollScheduled) return
        bgPollScheduled = true
        mainHandler.postDelayed(bgPollRunnable, pollIntervalMs())
        Log.i(TAG, "后台剪贴板轮询已启动，间隔 ${pollIntervalMs()}ms")
    }

    private fun stopBackgroundClipboardPolling() {
        bgPollScheduled = false
        mainHandler.removeCallbacks(bgPollRunnable)
    }

    private fun pollIntervalMs(): Long = BG_POLL_FIXED_MS

    private fun scheduleNextBackgroundPoll() {
        if (!running || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            bgPollScheduled = false
            return
        }
        bgPollScheduled = true
        mainHandler.postDelayed(bgPollRunnable, pollIntervalMs())
    }

    private fun backgroundClipboardPollTick() {
        bgPollScheduled = false
        try {
            if (!running || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
            // 没连上主机、App 在前台、刚从 App 跳到系统界面、屏幕关着/锁屏、
            // 上一次悬浮窗还没结束时都跳过。
            if (conn == null || AppVisibility.uiVisible ||
                AppVisibility.isPollingSuppressed()
            ) {
                return
            }
            if (overlayBusy) return
            if (!isScreenOnAndUnlocked()) return
            // 主机刚写进来的内容不要马上当成用户复制再发回去。
            if (SystemClock.elapsedRealtime() - lastHostWriteAt < HOST_WRITE_GRACE_MS) {
                return
            }

            // 某些机型/场景后台仍可直接读；能读到就不用悬浮窗了。
            val text = readClipboardText()
            if (!text.isNullOrEmpty()) {
                handleLocalClipboardText(text)
            } else {
                readClipboardViaOverlay()
            }
        } catch (e: Exception) {
            // 轮询里任何异常都不能让整个 Service 崩掉（崩了 TCP 连接也会断）。
            Log.w(TAG, "后台剪贴板轮询异常: ${e.message}")
        } finally {
            scheduleNextBackgroundPoll()
        }
    }

    private fun isScreenOnAndUnlocked(): Boolean {
        return try {
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            val km = getSystemService(KEYGUARD_SERVICE) as KeyguardManager
            pm.isInteractive && !km.isKeyguardLocked
        } catch (_: Exception) {
            true
        }
    }

    /** App 回到前台时调用：直接读一次，补上后台期间被系统吞掉的复制回调。 */
    private fun syncClipboardNow() {
        if (!running) return
        try {
            if (SystemClock.elapsedRealtime() - lastHostWriteAt < 300) return
            val text = readClipboardText()
            if (!text.isNullOrEmpty()) {
                handleLocalClipboardText(text)
            }
        } catch (e: Exception) {
            Log.w(TAG, "前台剪贴板同步异常: ${e.message}")
        }
    }

    // ------------------------------------------------------------------ 控制消息
    private fun handleControl(body: ByteArray) {
        val obj = try {
            JSONObject(String(body, Charsets.UTF_8))
        } catch (e: Exception) {
            Log.w(TAG, "控制消息解析失败: ${e.message}")
            return
        }
        when (obj.optString("type")) {
            "ok" -> Log.i(TAG, "主机握手成功 (v${obj.optInt("version", 1)})")
            "clipboard" -> applyRemoteClipboard(obj.optString("text", ""))
            "download_start" -> beginIncoming(obj)
            "download_done" -> finishIncoming()
            "download_error" -> Log.w(
                TAG, "主机发送文件失败: ${obj.optString("filename")} ${obj.optString("error")}"
            )
            "download_ack" -> Log.d(TAG, "主机已收到 download_ack")
            "upload_ack" -> Log.i(TAG, "主机确认上传: ${obj.optString("path")}")
            "upload_result" -> {
                if (obj.optBoolean("ok", false)) {
                    Log.i(TAG, "主机已保存文件: ${obj.optString("path")}")
                } else {
                    Log.w(TAG, "主机保存文件失败: ${obj.optString("error")}")
                }
            }
            "pong" -> Unit
            "error" -> Log.w(TAG, "主机报告错误: ${obj.optString("message")}")
            else -> Log.d(TAG, "忽略控制消息: $obj")
        }
    }

    // ------------------------------------------------------------------ 剪贴板
    private fun applyRemoteClipboard(text: String) {
        if (text.isEmpty()) return
        if (text.length > MAX_CLIPBOARD_CHARS) {
            Log.w(TAG, "主机剪贴板过大，已忽略")
            return
        }
        val hash = sha256(text)
        lastAppliedHostHash = hash
        // 主机刚同步过来的内容视为「主机已知」，轮询/监听都不应再把它发回去。
        lastSentLocalHash = hash
        lastHostWriteAt = SystemClock.elapsedRealtime()
        prefs.edit().putString("last_clipboard", text).apply()
        try {
            clipboardManager.setPrimaryClip(ClipData.newPlainText("lp-sync", text))
        } catch (e: Exception) {
            Log.w(TAG, "写入本机剪贴板失败: ${e.message}")
        }
        sendBroadcast(
            Intent(ACTION_CLIPBOARD_UPDATE)
                .setPackage(packageName)
                .putExtra(EXTRA_TEXT, text)
        )
        // 剪贴板同步是后台静默功能，不再弹「已同步剪贴板」通知。
        Log.i(TAG, "主机剪贴板 -> 手机（${text.length} 字符）")
    }

    private fun onLocalClipboardChanged() {
        // 主机刚写入剪贴板时，系统会回调一次；忽略这次回声，避免悬浮窗闪一下
        if (SystemClock.elapsedRealtime() - lastHostWriteAt < 800) return

        val text = readClipboardText()
        if (!text.isNullOrEmpty()) {
            handleLocalClipboardText(text)
            return
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            readClipboardViaOverlay()
        }
    }

    private fun readClipboardText(): String? {
        return try {
            val clip = clipboardManager.primaryClip ?: return null
            if (clip.itemCount <= 0) return null
            val item = clip.getItemAt(0)
            item.text?.toString() ?: item.htmlText?.toString()
        } catch (e: Exception) {
            Log.d(TAG, "读取剪贴板失败: ${e.message}")
            null
        }
    }

    private fun handleLocalClipboardText(text: String) {
        if (text.isEmpty()) return
        if (text.length > MAX_CLIPBOARD_CHARS) {
            Log.w(TAG, "手机剪贴板过大，已忽略")
            return
        }
        val hash = sha256(text)
        if (hash == lastAppliedHostHash) {
            Log.d(TAG, "忽略主机写入的回声")
            return
        }
        // 后台轮询会重复读到同一段剪贴板；已经发过的内容不再重复发送。
        if (hash == lastSentLocalHash) {
            Log.d(TAG, "剪贴板内容未变化，跳过")
            return
        }
        lastSentLocalHash = hash
        sendClipboard(text)
        Log.i(TAG, "手机剪贴板 -> 主机（${text.length} 字符）")
    }

    private fun clipboardJson(text: String): JSONObject =
        JSONObject().put("type", "clipboard").put("text", text)

    private fun sendClipboard(text: String) {
        val c = conn
        if (c == null || c.socket.isClosed) {
            pendingClipboard = text
            return
        }
        c.outQueue.offer(
            OutFrame(clipboardJson(text).toString().toByteArray(Charsets.UTF_8))
        )
    }

    /**
     * 悬浮窗只创建一次，之后一直以「不可获焦、不可触摸」的状态挂着。
     *
     * 之前每次轮询都 addView/removeView，OriginOS 会认为 App 在反复“显示在其他
     * 应用上层”，于是每秒弹一次系统提醒。现在窗口常驻，只通过 updateViewLayout
     * 临时切换焦点，系统的提醒最多只在创建时出现一次。
     */
    private fun ensureOverlayAdded(): Boolean {
        if (overlayView != null) return true
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false

        val view = View(this).apply {
            isFocusable = true
            isFocusableInTouchMode = true
        }
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }
        // 平时不可获焦/不可触摸，不打扰当前 App。
        val flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        val lp = WindowManager.LayoutParams(1, 1, type, flags, PixelFormat.TRANSLUCENT).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = 0
            alpha = 0.01f
        }
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        return try {
            wm.addView(view, lp)
            overlayView = view
            overlayParams = lp
            // 视图已经 attach，此时的 ViewTreeObserver 才是窗口真正使用的那一个。
            view.viewTreeObserver.addOnWindowFocusChangeListener { hasFocus ->
                if (hasFocus && overlayBusy) {
                    overlayOnFocus?.invoke()
                }
            }
            true
        } catch (e: Exception) {
            Log.w(TAG, "添加剪贴板悬浮窗失败: ${e.message}")
            removeOverlay()
            false
        }
    }

    private fun setOverlayFocusable(focusable: Boolean) {
        val view = overlayView ?: return
        val current = overlayParams ?: return
        val lp = WindowManager.LayoutParams(
            current.width, current.height, current.type, current.flags, current.format
        ).apply {
            gravity = current.gravity
            x = current.x
            y = current.y
            alpha = current.alpha
        }
        lp.flags = if (focusable) {
            // 只有去掉 NOT_FOCUSABLE 后系统才会把焦点给这个 UID，剪贴板才可读。
            lp.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv() and
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
        } else {
            lp.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        }
        try {
            (getSystemService(WINDOW_SERVICE) as WindowManager).updateViewLayout(view, lp)
            overlayParams = lp
            if (focusable) view.requestFocus()
        } catch (e: Exception) {
            Log.w(TAG, "更新剪贴板悬浮窗失败: ${e.message}")
            removeOverlay()
        }
    }

    private fun removeOverlay() {
        overlayBusy = false
        overlayOnFocus = null
        overlayGeneration++
        val view = overlayView ?: return
        overlayView = null
        overlayParams = null
        try {
            (getSystemService(WINDOW_SERVICE) as WindowManager).removeViewImmediate(view)
        } catch (_: Exception) {
        }
    }

    /**
     * Android 10+ 后台读剪贴板的 workaround：把常驻的 1x1 悬浮窗临时变成可获焦，
     * 等系统把焦点切过来后读剪贴板，读完立刻恢复成不可获焦。
     */
    private fun readClipboardViaOverlay() {
        if (overlayBusy) return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        if (!ensureOverlayAdded()) return

        overlayBusy = true
        val generation = ++overlayGeneration
        var finished = false
        var readAttempts = 0

        fun finish(text: String?) {
            if (finished) return
            finished = true
            overlayBusy = false
            overlayOnFocus = null
            setOverlayFocusable(false)
            if (!text.isNullOrEmpty()) {
                handleLocalClipboardText(text)
            } else {
                Log.w(TAG, "悬浮窗已获得焦点但剪贴板仍不可读（可能被系统/厂商限制）")
            }
        }

        // 拿到焦点后，系统侧的 uid 焦点状态可能还有几十毫秒延迟，所以重试几次。
        fun attemptRead() {
            if (finished || generation != overlayGeneration) return
            val text = readClipboardText()
            if (!text.isNullOrEmpty()) {
                finish(text)
                return
            }
            readAttempts++
            if (readAttempts < OVERLAY_READ_TRIES && generation == overlayGeneration) {
                mainHandler.postDelayed({ attemptRead() }, OVERLAY_READ_RETRY_MS)
            }
        }

        overlayOnFocus = {
            if (!finished && generation == overlayGeneration) {
                readAttempts = 0
                mainHandler.postDelayed({ attemptRead() }, OVERLAY_FOCUS_SETTLE_MS)
            }
        }

        setOverlayFocusable(true)
        // App 本来就在前台时直接就能读，不必等焦点回调。
        mainHandler.postDelayed({ attemptRead() }, OVERLAY_FOCUS_SETTLE_MS)

        // 厂商限制导致始终拿不到焦点时，最多占用 1 秒就恢复，下次轮询再试。
        mainHandler.postDelayed({
            if (!finished && generation == overlayGeneration) {
                finished = true
                overlayBusy = false
                overlayOnFocus = null
                setOverlayFocusable(false)
                Log.w(TAG, "悬浮窗未能获得焦点，本次后台剪贴板读取失败")
            }
        }, OVERLAY_TIMEOUT_MS)
    }

    // ------------------------------------------------------------------ 手机 -> 主机 文件
    private fun enqueueUpload(uri: Uri) {
        val name = displayName(uri)
        Thread {
            try {
                val c = ensureConnected()
                synchronized(uploadLock) {
                    streamUpload(c, uri, name)
                }
            } catch (e: Exception) {
                Log.w(TAG, "发送文件失败: ${e.message}")
                notifyEvent(
                    getString(R.string.send_failed_title),
                    "$name: ${e.message ?: "未知错误"}"
                )
            }
        }.start()
    }

    private fun streamUpload(c: Connection, uri: Uri, name: String) {
        val size = try {
            contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1L
        } catch (_: Exception) {
            -1L
        }
        val start = JSONObject()
            .put("type", "upload_start")
            .put("filename", name)
            .put("size", size)
        writeControlDirect(c, start)

        var sent = 0L
        try {
            val ins: InputStream = contentResolver.openInputStream(uri)
                ?: throw IOException("无法打开文件流")
            ins.use { input ->
                val buf = ByteArray(CHUNK)
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    val chunk = if (n == buf.size) buf else buf.copyOf(n)
                    synchronized(c.writeLock) {
                        writeFrame(c.out, OP_FILEDATA, chunk)
                    }
                    sent += n
                }
            }
            writeControlDirect(
                c,
                JSONObject()
                    .put("type", "upload_done")
                    .put("filename", name)
                    .put("size", sent)
            )
            Log.i(TAG, "文件已上传到主机: $name ($sent 字节)")
        } catch (e: Exception) {
            // 不要发 upload_done：否则主机可能把半截文件当成完整文件。
            // 关闭连接，主机端会删除临时文件并等待重连。
            Log.w(TAG, "上传 $name 失败，关闭连接: ${e.message}")
            teardown(c)
            throw e
        }
    }

    private fun writeControlDirect(c: Connection, obj: JSONObject) {
        val body = obj.toString().toByteArray(Charsets.UTF_8)
        synchronized(c.writeLock) {
            writeFrame(c.out, OP_CONTROL, body)
        }
    }

    private fun displayName(uri: Uri): String {
        try {
            contentResolver.query(
                uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) {
                        val n = cursor.getString(idx)
                        if (!n.isNullOrBlank()) return safeName(n)
                    }
                }
            }
        } catch (_: Exception) {
        }
        return safeName(uri.lastPathSegment ?: "download")
    }

    // ------------------------------------------------------------------ 主机 -> 手机 文件
    private fun beginIncoming(obj: JSONObject) {
        val id = obj.optString("id", "")
        val name = safeName(obj.optString("filename", "download"))
        val size = obj.optLong("size", -1L)
        val mime = mimeType(name)
        val opened = try {
            StorageHelper.openIncoming(
                this, name, mime, legacyPublicWrite = hasLegacyWritePermission()
            )
        } catch (e: Exception) {
            Log.w(TAG, "无法创建接收文件 $name: ${e.message}")
            sendControl(
                JSONObject()
                    .put("type", "download_ack")
                    .put("id", id)
                    .put("ok", false)
                    .put("error", "open_failed")
            )
            return
        }
        synchronized(incomingLock) {
            abortIncomingLocked()
            incoming = IncomingFile(id, name, size, opened)
        }
        sendControl(
            JSONObject()
                .put("type", "download_ack")
                .put("id", id)
                .put("ok", true)
                .put("path", opened.displayPath)
        )
        Log.i(TAG, "开始接收文件: $name -> ${opened.displayPath}")
    }

    private fun handleFileData(body: ByteArray) {
        val inc = synchronized(incomingLock) { incoming }
        if (inc == null) {
            Log.w(TAG, "收到 FILEDATA 但没有进行中的接收，丢弃 ${body.size} 字节")
            return
        }
        try {
            inc.opened.stream.write(body)
            inc.received += body.size
        } catch (e: Exception) {
            Log.w(TAG, "写接收文件失败: ${e.message}")
            synchronized(incomingLock) {
                if (incoming === inc) incoming = null
            }
            try {
                inc.opened.stream.close()
            } catch (_: Exception) {
            }
            StorageHelper.delete(this, inc.opened)
            sendControl(
                JSONObject()
                    .put("type", "download_result")
                    .put("id", inc.id)
                    .put("ok", false)
                    .put("error", "write_failed")
            )
        }
    }

    /** 将收到的文件追加到「最近收到的文件」历史（最新在前，超过 MAX_RECENT_FILES 丢弃最旧）。 */
    private fun appendRecentFileHistory(
        name: String,
        mime: String,
        uriStr: String?,
        filepath: String?
    ) {
        try {
            val existing = prefs.getString(KEY_RECENT_HISTORY, null)
            // 解析旧历史（最新在前）；无或损坏时从头开始。
            val items = mutableListOf<JSONObject>()
            if (existing != null && existing.isNotEmpty()) {
                val arr = JSONArray(existing)
                var i = 0
                while (i < arr.length()) {
                    arr.get(i)?.let { items.add(it as JSONObject) }
                    i++
                }
            }
            // 新一条插到最前，超过上限丢弃最旧。
            items.add(
                0,
                JSONObject()
                    .put("name", name)
                    .put("mime", mime)
                    .put("uri", uriStr ?: "")
                    .put("filepath", filepath ?: "")
                    .put("ts", System.currentTimeMillis())
            )
            while (items.size > MAX_RECENT_FILES) items.removeAt(items.size - 1)
            // 写回（android.org.json 无 insert，用 put 重建数组）。
            val out = JSONArray()
            for (o in items) out.put(o)
            prefs.edit().putString(KEY_RECENT_HISTORY, out.toString()).commit()
        } catch (e: Exception) {
            Log.w(TAG, "追加最近文件历史失败: ${e.message}")
        }
    }

    private fun finishIncoming() {
        val inc = synchronized(incomingLock) {
            val cur = incoming
            incoming = null
            cur
        } ?: return
        try {
            inc.opened.stream.flush()
            inc.opened.stream.close()
            if (inc.size >= 0 && inc.received != inc.size) {
                throw IOException("文件不完整：收到 ${inc.received} 字节，预期 ${inc.size} 字节")
            }
            StorageHelper.finish(this, inc.opened)
            // 用 commit() 同步落盘：部分厂商 ROM 会在后台立刻杀进程，apply() 的异步
            // 磁盘写入可能来不及完成，导致下次打开 App 时「最近收到的文件」是空的。
            // 这里运行在接收线程（非主线程），同步写一个很小的 XML 不会卡 UI。
            prefs.edit()
                .putString("last_file_name", inc.name)
                .putString("last_file_path", inc.opened.displayPath)
                .putString("last_file_mime", mimeType(inc.name))
                .putString("last_file_uri", inc.opened.uri?.toString())
                .putString("last_file_filepath", inc.opened.file?.absolutePath)
                .commit()
            // 追加到「最近收到的文件」历史（最新在前，超过上限丢弃最旧）；
            // MainActivity 前台时靠 prefs 监听器会自动刷新列表。
            appendRecentFileHistory(
                inc.name,
                mimeType(inc.name),
                inc.opened.uri?.toString(),
                inc.opened.file?.absolutePath
            )
            notifyFileReceived(inc.name, inc.opened)
            // 通知 App（MainActivity）刷新「最近收到的文件」：Service 在后台写 prefs，
            // 若 App 正前台显示，必须靠这条广播才能实时更新 tvLastFile，否则不会变。
            notifyActivityFileReceived(inc.name, inc.opened)
            sendControl(
                JSONObject()
                    .put("type", "download_result")
                    .put("id", inc.id)
                    .put("ok", true)
                    .put("path", inc.opened.displayPath)
            )
            Log.i(TAG, "已接收文件: ${inc.opened.displayPath} (${inc.received} 字节)")
        } catch (e: Exception) {
            Log.w(TAG, "保存接收文件失败: ${e.message}")
            try {
                inc.opened.stream.close()
            } catch (_: Exception) {
            }
            StorageHelper.delete(this, inc.opened)
            sendControl(
                JSONObject()
                    .put("type", "download_result")
                    .put("id", inc.id)
                    .put("ok", false)
                    .put("error", "save_failed")
            )
        }
    }

    private fun abortIncoming() {
        synchronized(incomingLock) {
            abortIncomingLocked()
        }
    }

    private fun abortIncomingLocked() {
        val inc = incoming
        incoming = null
        if (inc != null) {
            try {
                inc.opened.stream.close()
            } catch (_: Exception) {
            }
            StorageHelper.delete(this, inc.opened)
        }
    }

    // ------------------------------------------------------------------ 帧协议
    private fun sendControl(obj: JSONObject): Boolean {
        val c = conn ?: return false
        if (c.socket.isClosed || !c.socket.isConnected) return false
        return c.outQueue.offer(
            OutFrame(obj.toString().toByteArray(Charsets.UTF_8))
        )
    }

    private fun readFrame(ins: InputStream): Pair<Int, ByteArray>? {
        val header = readExactly(ins, 5) ?: return null
        val len = ((header[0].toInt() and 0xff) shl 24) or
            ((header[1].toInt() and 0xff) shl 16) or
            ((header[2].toInt() and 0xff) shl 8) or
            (header[3].toInt() and 0xff)
        val op = header[4].toInt() and 0xff
        if (len < 0 || len > MAX_FRAME_BYTES) {
            throw IOException("帧长度异常: $len")
        }
        val body = if (len == 0) ByteArray(0) else readExactly(ins, len) ?: return null
        return op to body
    }

    private fun readExactly(ins: InputStream, n: Int): ByteArray? {
        val buf = ByteArray(n)
        var off = 0
        while (off < n) {
            val r = ins.read(buf, off, n - off)
            if (r < 0) return null
            off += r
        }
        return buf
    }

    private fun writeFrame(out: OutputStream, op: Int, body: ByteArray) {
        val len = body.size
        val header = ByteArray(5)
        header[0] = ((len ushr 24) and 0xff).toByte()
        header[1] = ((len ushr 16) and 0xff).toByte()
        header[2] = ((len ushr 8) and 0xff).toByte()
        header[3] = (len and 0xff).toByte()
        header[4] = op.toByte()
        out.write(header)
        out.write(body)
        out.flush()
    }

    // ------------------------------------------------------------------ 通知
    private fun ensureChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val fg = NotificationChannel(
                CHANNEL_FG,
                getString(R.string.channel_background),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.channel_background)
                setShowBadge(false)
            }
            val ev = NotificationChannel(
                CHANNEL_EVENTS,
                getString(R.string.channel_events),
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = getString(R.string.channel_events)
            }
            notificationManager.createNotificationChannel(fg)
            notificationManager.createNotificationChannel(ev)
        }
    }

    private fun ensureForeground() {
        if (foregroundStarted) return
        val text = prefs.getString("status_text", getString(R.string.status_connecting))
            ?: getString(R.string.status_connecting)
        val nf = buildForegroundNotification(text)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIF_FG_ID,
                    nf,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                )
            } else {
                startForeground(NOTIF_FG_ID, nf)
            }
            foregroundStarted = true
        } catch (e: Exception) {
            Log.e(TAG, "startForeground 失败: ${e.message}")
        }
    }

    private fun buildForegroundNotification(text: String): Notification {
        return NotificationCompat.Builder(this, CHANNEL_FG)
            .setSmallIcon(android.R.drawable.ic_menu_save)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setContentIntent(mainPendingIntent())
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun updateStatus(connected: Boolean, text: String) {
        prefs.edit()
            .putBoolean("connected", connected)
            .putString("status_text", text)
            .apply()
        try {
            sendBroadcast(
                Intent(ACTION_STATUS)
                    .setPackage(packageName)
                    .putExtra(EXTRA_CONNECTED, connected)
                    .putExtra(EXTRA_STATUS_TEXT, text)
            )
        } catch (_: Exception) {
        }
        if (foregroundStarted && hasNotificationPermission()) {
            try {
                safeNotify(NOTIF_FG_ID, buildForegroundNotification(text))
            } catch (_: Exception) {
            }
        }
    }

    /**
     * 收到文件的通知：点整个通知或点「打开」都直接用系统查看器打开文件，
     * 不再只是回到 App 首页。
     */
    private fun notifyFileReceived(name: String, opened: OpenedFile) {
        if (!hasNotificationPermission()) return
        val isApk = name.endsWith(".apk", ignoreCase = true)
        val openPi = openFilePendingIntent(opened, name)
        val builder = NotificationCompat.Builder(this, CHANNEL_EVENTS)
            .setSmallIcon(android.R.drawable.ic_menu_save)
            .setContentTitle(getString(R.string.file_received_title))
            .setContentText(
                getString(
                    if (isApk) R.string.file_received_apk_text else R.string.file_received_text,
                    opened.displayPath
                )
            )
            .setStyle(
                NotificationCompat.BigTextStyle()
                    .bigText("$name\n${opened.displayPath}")
            )
            .setAutoCancel(true)
        if (openPi != null) {
            builder.setContentIntent(openPi)
            builder.addAction(
                NotificationCompat.Action(
                    android.R.drawable.ic_menu_view,
                    getString(if (isApk) R.string.install_file else R.string.open_file),
                    openPi
                )
            )
        } else {
            // FileProvider 不可用时至少还能回到 App。
            builder.setContentIntent(mainPendingIntent())
        }
        // APK 在 Android 8+ 要用户允许「安装未知应用」，否则点通知只会被系统拒绝。
        if (isApk && !canRequestPackageInstalls()) {
            unknownSourcesPendingIntent()?.let { settingsPi ->
                builder.addAction(
                    NotificationCompat.Action(
                        android.R.drawable.ic_menu_manage,
                        getString(R.string.allow_install),
                        settingsPi
                    )
                )
            }
        }
        try {
            safeNotify(nextFileNotificationId(), builder.build())
        } catch (_: Exception) {
        }
    }

    /**
     * 通知 MainActivity「刚收到文件」：更新前台的「最近收到的文件」文字。
     * 用应用内广播（同 ACTION_STATUS 一样的方式），只在本 App 的 Activity 间传播。
     */
    private fun notifyActivityFileReceived(name: String, opened: OpenedFile) {
        try {
            val intent = Intent(ACTION_FILE_RECEIVED).setPackage(packageName).apply {
                putExtra("filename", name)
                putExtra("mime", mimeType(name))
                opened.uri?.toString()?.let { putExtra("uri", it) }
                opened.file?.absolutePath?.let { putExtra("filepath", it) }
            }
            sendBroadcast(intent)
        } catch (_: Exception) {}
    }

    private fun canRequestPackageInstalls(): Boolean {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.O ||
            try {
                packageManager.canRequestPackageInstalls()
            } catch (_: Exception) {
                false
            }
    }

    @Suppress("DEPRECATION")
    private fun unknownSourcesPendingIntent(): PendingIntent? {
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:$packageName")
            )
        } else {
            Intent(Settings.ACTION_SECURITY_SETTINGS)
        }
        return try {
            PendingIntent.getActivity(
                this,
                2,
                intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun nextFileNotificationId(): Int {
        fileNotifSeq++
        if (fileNotifSeq > NOTIF_FILE_ID_BASE + 1000) {
            fileNotifSeq = NOTIF_FILE_ID_BASE + 1
        }
        return fileNotifSeq
    }

    private fun openFilePendingIntent(opened: OpenedFile, name: String): PendingIntent? {
        // Android 10+ 用 MediaStore 的 content:// URI；Android 9- 用 FileProvider 把
        // 普通 File 暴露成 content:// URI，避免 FileUriExposedException。
        val uri: Uri = opened.uri ?: opened.file?.let { file ->
            try {
                FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
            } catch (e: Exception) {
                Log.w(TAG, "FileProvider 生成 URI 失败: ${e.message}")
                null
            }
        } ?: return null
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mimeType(name))
            addFlags(
                Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_ACTIVITY_NEW_TASK
            )
        }
        return try {
            PendingIntent.getActivity(
                this,
                uri.hashCode(),
                intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
        } catch (e: Exception) {
            Log.w(TAG, "创建打开文件 PendingIntent 失败: ${e.message}")
            null
        }
    }

    private fun notifyEvent(title: String, text: String) {
        if (!hasNotificationPermission()) return
        val nf = NotificationCompat.Builder(this, CHANNEL_EVENTS)
            .setSmallIcon(android.R.drawable.ic_menu_save)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(mainPendingIntent())
            .setAutoCancel(true)
            .build()
        try {
            safeNotify(NOTIF_EVENT_ID, nf)
        } catch (_: Exception) {
        }
    }

    private fun mainPendingIntent(): PendingIntent {
        return PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }

    @SuppressLint("MissingPermission")
    private fun safeNotify(id: Int, nf: Notification) {
        if (!hasNotificationPermission()) return
        try {
            notificationManager.notify(id, nf)
        } catch (_: Exception) {
        }
    }

    private fun hasNotificationPermission(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(
                this, Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED

    private fun hasLegacyWritePermission(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.Q &&
            ContextCompat.checkSelfPermission(
                this, Manifest.permission.WRITE_EXTERNAL_STORAGE
            ) == PackageManager.PERMISSION_GRANTED

    // ------------------------------------------------------------------ 工具
    /** 当前 APK 版本名：随 hello 上报，便于在主机日志里确认手机装的是哪个包。 */
    private fun appVersion(): String {
        return try {
            @Suppress("DEPRECATION")
            packageManager.getPackageInfo(packageName, 0).versionName ?: ""
        } catch (_: Exception) {
            ""
        }
    }

    private fun mimeType(name: String): String {
        val ext = name.substringAfterLast('.', "").lowercase(Locale.US)
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
            ?: "application/octet-stream"
    }

    private fun safeName(name: String): String {
        val base = name.replace('\\', '/').substringAfterLast('/')
        val cleaned = base
            .filter { it >= ' ' && it != '\u007f' }
            .trim()
            .trim('.')
        val result = if (cleaned.isEmpty() || cleaned == "." || cleaned == "..") {
            "download"
        } else {
            cleaned
        }
        return if (result.length > 200) result.substring(0, 200) else result
    }

    private fun sha256(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) {
            sb.append(String.format(Locale.US, "%02x", b.toInt() and 0xff))
        }
        return sb.toString()
    }
}

package com.example.linearphonesync

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.app.ServiceInfo
import android.content.ClipboardManager
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.NotificationManagerCompat
import android.provider.DocumentsContract
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket

/**
 * 前台服务(Foreground Service)：维持与主机的长连接，负责
 *   - 接收主机推送的剪贴板文本 -> 更新本机剪贴板 + 通知
 *   - 接收手机发来的文件 -> 保存到缓存上传目录
 *   - 收到界面「发送文件」请求后把文件流式上传到主机
 */
class SyncService : Service() {

    companion object {
        private const val OP_CONTROL = 1      // 与 host/daemon.py 完全一致
        private const val OP_FILEDATA = 2
        private const val DEFAULT_PORT = 5342
        private const val CONNECT_TIMEOUT_MS = 8000
        private const val RECONNECT_MS = 3000L
        private const val CHUNK = 64 * 1024
        const val TAG = "SyncService"

        private const val CHANNEL_ID = "lp_sync_foreground"
        private const val NOTIF_FG_ID = 1001
        private const val NOTIF_CLIPBOARD_ID = 1002

        // 启动/停止指令（Activity -> Service）
        const val ACTION_CONNECT = "com.example.linearphonesync.ACTION_CONNECT"
        const val ACTION_DISCONNECT = "com.example.linearphonesync.ACTION_DISCONNECT"

        // 界面请求发送文件 + 剪贴板回传（Activity <-> Service，均为应用内广播）
        const val ACTION_SEND_FILE = "com.example.linearphonesync.ACTION_SEND_FILE"
        private const val EXTRA_GRANT_INTENT = "grant_intent"
        const val ACTION_CLIPBOARD_UPDATE = "com.example.linearphonesync.ACTION_CLIPBOARD_UPDATE"
    }

    private lateinit var prefs: android.content.SharedPreferences
    @Volatile private var socket: Socket? = null
    private val sockLock = Any()
    private val sendLock = Any()
    private var uploadFd: FileOutputStream? = null
    @Volatile private var startedForeground = false
    @Volatile private var running = true

    private lateinit var notificationManager: NotificationManagerCompat
    private lateinit var sendReceiver: android.content.BroadcastReceiver
    private val uploadDir: File get() = File(cacheDir, "uploads").apply { mkdirs() }

    override fun onCreate() {
        super.onCreate()
        prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        ensureChannel()
        notificationManager = NotificationManagerCompat.from(this)

        sendReceiver = object : android.content.BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                val uri: Uri? = intent.data
                val grantIntent: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
                    intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                else intent.getParcelableExtra(Intent.EXTRA_INTENT)
                if (uri == null) return
                Thread { sendFile(uri, grantIntent) }.start()
            }
        }
        registerReceiver(sendReceiver, android.content.IntentFilter(ACTION_SEND_FILE))
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CONNECT -> { startedForeground = false; connectInBackground() }
            ACTION_DISCONNECT -> { running = false; stopSelf() }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        running = false
        try { unregisterReceiver(sendReceiver) } catch (_: Exception) {}
        try { socket?.close() } catch (_: Exception) {}
        super.onDestroy()
    }

    // ---------------- 前台通知 ----------------
    private fun ensureForeground() {
        if (startedForeground) return
        val pi = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val nf = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_save)
            .setTitle("Linux Phone Sync")
            .setText("运行中…")
            .setContentIntent(pi)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_FG_ID, nf, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATASYNC)
        } else {
            startForeground(NOTIF_FG_ID, nf)
        }
        startedForeground = true
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID, "后台同步",
                NotificationManager.IMPORTANCE_LOW
            ).apply { description = "维持与主机的连接" }
            notificationManager.createNotificationChannel(ch)
        }
    }

    // ---------------- 连接管理 ----------------
    private fun connectInBackground() {
        Thread {
            running = true
            ensureForeground()          // 满足 startForegroundService 的 5 秒要求
            while (running) {
                try {
                    val s = ensureConnected()
                    receiveLoop(s)
                } catch (e: Exception) {
                    Log.w(TAG, "连接中断: ${e.message}")
                }
                if (!running) break
                java.util.concurrent.TimeUnit.MILLISECONDS.sleep(RECONNECT_MS)
            }
        }.start()
    }

    private fun ensureConnected(): Socket {
        synchronized(sockLock) {
            val cur = socket
            if (cur != null && !cur.isClosed && cur.isConnected) return cur
            val (host, port) = hostConfig()
            val s = Socket().also {
                it.setTcpNoDelay(true)
                it.soTimeout = 0
            }
            s.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
            socket = s
            ensureForeground()
            Log.i(TAG, "已连接主机 $host:$port")
            return s
        }
    }

    private fun hostConfig(): Pair<String, Int> {
        val raw = prefs.getString("host", "")?.trim().orEmpty()
        if (raw.isEmpty()) return "127.0.0.1" to DEFAULT_PORT
        val idx = indexOfPortSeparator(raw)
        if (idx < 0) return raw to DEFAULT_PORT
        val host = raw.substring(0, idx).trim()
        val portStr = raw.substring(idx + 1).trim()
        return host to (portStr.toIntOrNull() ?: DEFAULT_PORT)
    }

    /** 仅在「冒号之后全是数字」时视为 ip:port，避免误判 IPv6。 */
    private fun indexOfPortSeparator(s: String): Int {
        var i = s.length - 1
        while (i >= 0 && s[i] != ':') i--
        if (i < 0) return -1
        val tail = s.substring(i + 1)
        return if (tail.isNotEmpty() && tail.all { it.isDigit() }) i else -1
    }

    // ---------------- 接收循环 ----------------
    private fun receiveLoop(sock: Socket) {
        val ins = BufferedInputStream(sock.getInputStream())
        try {
            while (running) {
                val parsed = readFrame(ins) ?: break
                when (parsed.first) {
                    OP_CONTROL -> if (!handleControl(parsed.second)) break
                    OP_FILEDATA -> handleFileData(parsed.second)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "接收循环结束: ${e.message}")
        } finally {
            try { sock.close() } catch (_: Exception) {}
            synchronized(sockLock) { socket = null }
        }
    }

    private fun handleControl(body: ByteArray): Boolean {
        return try {
            val obj = JSONObject(String(body, Charsets.UTF_8))
            when (obj.optString("type")) {
                "clipboard" -> {
                    broadcastClipboard(obj.optString("text", ""))
                    true
                }
                "upload_start" -> beginUpload(obj)
                "upload_done" -> finishUpload()
                "upload_ack" -> {
                    Log.i(TAG, "主机确认: ${obj.optString("path", "")}")
                    true
                }
                else -> true
            }
        } catch (e: Exception) {
            Log.w(TAG, "控制消息解析失败")
            false
        }
    }

    private fun beginUpload(obj: JSONObject): Boolean {
        val name = safeName(obj.optString("filename", "download"))
        val f = File(uploadDir, name)
        uploadFd = FileOutputStream(f, false).also { Log.i(TAG, "开始接收 $name -> ${f.path}") }
        sendControl(JSONObject().put("type", "upload_ack").put("path", f.path).toString())
        return true
    }

    private fun finishUpload(): Boolean {
        uploadFd = null
        return true
    }

    private fun handleFileData(body: ByteArray) {
        val fd = uploadFd
        if (fd == null) {
            Log.w(TAG, "收到文件数据但无进行中的上传，丢弃 ${body.size} 字节")
            return
        }
        try {
            fd.write(body)
            fd.flush()
        } catch (e: Exception) {
            Log.w(TAG, "写入文件失败: ${e.message}")
        }
    }

    private fun safeName(name: String): String {
        val base = File(name).name   // 取文件名，防路径穿越
        return if (base.isEmpty() || base == "." || base == "..") "download" else base
    }

    private fun broadcastClipboard(text: String) {
        prefs.edit().putString("last_clipboard", text).apply()
        // 直接写入本机剪贴板，用户即可在任意处粘贴（这是安卓能做到的「粘贴」极限）
        (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager)
            .primaryClip = ClipData.newPlainText("lp-sync", text)

        val intent = Intent(ACTION_CLIPBOARD_UPDATE).putExtra("text", text)
        sendBroadcast(intent)

        if (hasNotificationPermission()) {
            val nf = NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_menu_save)
                .setTitle("已同步剪贴板")
                .setText(if (text.length > 120) text.substring(0, 120) + "…" else text)
                .setAutoCancel(true)
                .build()
            notificationManager.notify(NOTIF_CLIPBOARD_ID, nf)
        }
    }

    // ---------------- 发送文件（手机 -> 主机） ----------------
    private fun sendFile(uri: Uri, grantIntent: Intent?) {
        try {
            if (grantIntent != null) {
                getContentResolver().takeGrantPermission(grantIntent, uri)   // 持久化读权限
            }
        } catch (e: Exception) {
            Log.w(TAG, "获取文件读权限失败: ${e.message}")
        }
        try {
            getContentResolver().openInputStream(uri).use { ins ->
                if (ins == null) throw FileNotFoundException("无法打开文件流")
                val name = safeName(displayName(uri))
                sendControl(
                    JSONObject()
                        .put("type", "upload_start")
                        .put("filename", name)
                        .toString()
                )
                val buf = ByteArray(CHUNK)
                while (true) {
                    val n = ins.read(buf)
                    if (n <= 0) break
                    val chunk = if (n < buf.size) buf.copyOf(n) else buf
                    sendFrameChunk(chunk)
                }
                sendControl(
                    JSONObject().put("type", "upload_done").put("filename", name).toString()
                )
                Log.i(TAG, "文件已上传到主机: $name")
            }
        } catch (e: Exception) {
            Log.w(TAG, "发送文件失败: ${e.message}")
        }
    }

    private fun sendFrameChunk(chunk: ByteArray) {
        synchronized(sendLock) {
            try {
                val sock = ensureConnected()
                writeFrame(sock.outputStream, OP_FILEDATA, chunk)
            } catch (e: Exception) {
                Log.w(TAG, "发送文件数据失败: ${e.message}")
            }
        }
    }

    private fun displayName(uri: Uri): String {
        try {
            val id = DocumentsContract.getDocumentId(uri)
            if (id.contains(":")) return id.substringAfter(":")
        } catch (_: Exception) {}
        var name = uri.lastPathSegment ?: return "download"
        return if (name.length > 100) name.take(100) else name
    }

    // ---------------- 帧协议实现（与 host/daemon.py 一致） ----------------
    private fun sendControl(json: String): Boolean {
        synchronized(sendLock) {
            return try {
                writeFrame(ensureConnected().outputStream, OP_CONTROL, json.toByteArray(Charsets.UTF_8))
                true
            } catch (e: Exception) {
                Log.w(TAG, "发送控制消息失败: ${e.message}")
                false
            }
        }
    }

    private fun writeFrame(out: OutputStream, op: Int, body: ByteArray) {
        val len = body.size
        val header = ByteArray(5).apply {
            this[0] = ((len shr 24) and 0xff).toByte()
            this[1] = ((len shr 16) and 0xff).toByte()
            this[2] = ((len shr 8) and 0xff).toByte()
            this[3] = (len and 0xff).toByte()
            this[4] = op.toByte()
        }
        out.write(header)
        out.write(body)
        out.flush()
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

    private fun readFrame(ins: InputStream): Pair<Int, ByteArray>? {
        val lenBuf = readExactly(ins, 4) ?: return null
        val len = ((lenBuf[0].toInt() and 0xff) shl 24)
            or ((lenBuf[1].toInt() and 0xff) shl 16)
            or ((lenBuf[2].toInt() and 0xff) shl 8)
            or (lenBuf[3].toInt() and 0xff)
        val opBuf = readExactly(ins, 1) ?: return null
        if (opBuf.isEmpty()) return null
        val op = opBuf[0].toInt() and 0xff
        val body = if (len == 0) ByteArray(0) else readExactly(ins, len) ?: return null
        return op to body
    }

    private fun hasNotificationPermission(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(this, android.Manifest.permission.POST_NOTIFICATIONS)
                == PackageManager.PERMISSION_GRANTED
}

package com.example.linearphonesync

import android.Manifest
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat

/**
 * 主界面：填写主机地址、连接/断开、发送文件、查看并复制最近收到的剪贴板。
 */
class MainActivity : Activity() {

    private lateinit var prefs: android.content.SharedPreferences
    private val REQ_FILE = 1001
    private val NOTIF_REQ = 1002

    private lateinit var etHost: EditText
    private lateinit var btnConnect: Button
    private lateinit var btnDisconnect: Button
    private lateinit var tvStatus: TextView
    private lateinit var btnSendFile: Button
    private lateinit var tvClipboard: TextView
    private lateinit var btnCopy: Button

    private var lastClipboard = ""
    private var clipboardReceiver: BroadcastReceiver? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)

        etHost = findViewById(R.id.etHost)
        btnConnect = findViewById(R.id.btnConnect)
        btnDisconnect = findViewById(R.id.btnDisconnect)
        tvStatus = findViewById(R.id.tvStatus)
        btnSendFile = findViewById(R.id.btnSendFile)
        tvClipboard = findViewById(R.id.tvClipboard)
        btnCopy = findViewById(R.id.btnCopy)

        etHost.setText(prefs.getString("host", ""))
        val saved = prefs.getString("last_clipboard", "") ?: ""
        updateClipboard(saved)

        ensureNotificationPermission()

        btnConnect.setOnClickListener { startConnection() }
        btnDisconnect.setOnClickListener { stopConnection() }
        btnSendFile.setOnClickListener { pickFile() }
        btnCopy.setOnClickListener { copyLastClipboard() }
    }

    // ---------------- 连接控制 ----------------
    private fun startConnection() {
        val host = etHost.text.toString().trim()
        if (host.isEmpty()) {
            Toast.makeText(this, "请先填写主机地址", Toast.LENGTH_SHORT).show()
            return
        }
        prefs.edit().putString("host", host).apply()
        tvStatus.text = getString(R.string.status_offline)  // 稍后由通知/连接确认更新
        val intent = Intent(this, SyncService::class.java).action(SyncService.ACTION_CONNECT)
        try {
            startForegroundService(intent)
            Toast.makeText(this, "正在连接…", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Toast.makeText(this, "启动服务失败: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun stopConnection() {
        val intent = Intent(this, SyncService::class.java).action(SyncService.ACTION_DISCONNECT)
        stopService(intent)
        tvStatus.text = getString(R.string.status_offline)
    }

    // ---------------- 发送文件 ----------------
    private fun pickFile() {
        val pick = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            type = "*/*"
            addFlags(
                Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_GRANT_PERSISTABLE_PERMISSION
            )
        }
        try {
            startActivityForResult(pick, REQ_FILE)
        } catch (e: Exception) {
            Toast.makeText(this, "请选择文件", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onActivityForResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityForResult(requestCode, resultCode, data)
        if (requestCode == REQ_FILE && resultCode == RESULT_OK && data != null) {
            val uri = data.data ?: return
            // result intent 带有读取授权，用它持久化读权限并回传给 Service
            try {
                getContentResolver().takeGrantPermission(data, uri)
            } catch (_: Exception) {}
            val b = Intent(SyncService.ACTION_SEND_FILE)
                .data(uri)
                .putExtra(SyncService.EXTRA_GRANT_INTENT, data)
            sendBroadcast(b)
            Toast.makeText(this, "正在发送到电脑…", Toast.LENGTH_SHORT).show()
        }
    }

    // ---------------- 剪贴板展示 / 复制 ----------------
    private fun updateClipboard(text: String) {
        lastClipboard = text
        tvClipboard.text = if (text.isEmpty()) getString(R.string.clipboard_latest) else text
    }

    private fun copyLastClipboard() {
        if (lastClipboard.isEmpty()) {
            Toast.makeText(this, "暂无剪贴板内容", Toast.LENGTH_SHORT).show()
            return
        }
        (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager)
            .primaryClip = android.content.ClipData.newPlainText("lp-sync", lastClipboard)
        Toast.makeText(this, getString(R.string.copied), Toast.LENGTH_SHORT).show()
    }

    // ---------------- 权限 / 广播注册 ----------------
    private fun ensureNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(
                    this, Manifest.permission.POST_NOTIFICATIONS
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                ActivityCompat.requestPermissions(
                    this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), NOTIF_REQ
                )
            } else {
                tvStatus.text = getString(R.string.status_online)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                updateClipboard(intent.getStringExtra("text").orEmpty())
                tvStatus.text = getString(R.string.status_online)
            }
        }
        clipboardReceiver = receiver
        registerReceiver(receiver, android.content.IntentFilter(SyncService.ACTION_CLIPBOARD_UPDATE))
        ensureNotificationPermission()
    }

    override fun onPause() {
        super.onPause()
        clipboardReceiver?.let { unregisterReceiver(it) }
        clipboardReceiver = null
    }
}

package com.example.linearphonesync

import android.Manifest
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import java.io.File

/**
 * 主界面：填写主机地址、连接/断开、发送文件、管理后台剪贴板权限、
 * 查看并复制最近由电脑同步过来的剪贴板。
 */
class MainActivity : AppCompatActivity() {

    companion object {
        private const val REQ_FILE = 1001
        private const val REQ_NOTIFICATION = 1002
        private const val REQ_STORAGE = 1003

        /** 与 strings.xml / arrays.xml 里的选项一一对应。 */
        private val BG_POLL_VALUES = longArrayOf(1_000L, 2_000L, 3_000L, 5_000L, 10_000L)

        /** 打开系统文件选择器时短暂暂停后台轮询，避免每 2 秒抢一次焦点。 */
        private const val EXTERNAL_UI_POLL_SUPPRESS_MS = 60_000L
    }

    private lateinit var prefs: SharedPreferences

    private lateinit var etHost: EditText
    private lateinit var btnConnect: Button
    private lateinit var btnDisconnect: Button
    private lateinit var tvStatus: TextView
    private lateinit var btnSendFile: Button
    private lateinit var tvClipboard: TextView
    private lateinit var btnCopy: Button
    private lateinit var btnOverlay: Button
    private lateinit var tvOverlayStatus: TextView
    private lateinit var btnBattery: Button
    private lateinit var spBgPoll: Spinner
    private lateinit var tvLastFile: TextView
    private lateinit var btnOpenLastFile: Button
    private lateinit var btnInstallUnknown: Button

    private var lastClipboard = ""
    private var syncReceiver: BroadcastReceiver? = null
    private var notificationAsked = false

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
        btnOverlay = findViewById(R.id.btnOverlay)
        tvOverlayStatus = findViewById(R.id.tvOverlayStatus)
        btnBattery = findViewById(R.id.btnBattery)
        spBgPoll = findViewById(R.id.spBgPoll)
        tvLastFile = findViewById(R.id.tvLastFile)
        btnOpenLastFile = findViewById(R.id.btnOpenLastFile)
        btnInstallUnknown = findViewById(R.id.btnInstallUnknown)

        etHost.setText(prefs.getString("host", ""))
        updateClipboard(prefs.getString("last_clipboard", "") ?: "")

        btnConnect.setOnClickListener { startConnection() }
        btnDisconnect.setOnClickListener { stopConnection() }
        btnSendFile.setOnClickListener { pickFile() }
        btnCopy.setOnClickListener { copyLastClipboard() }
        btnOverlay.setOnClickListener { openOverlaySettings() }
        btnOpenLastFile.setOnClickListener { openLastFile() }
        btnInstallUnknown.setOnClickListener { openInstallUnknownSettings() }
        btnBattery.setOnClickListener {
            try {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (e: Exception) {
                Toast.makeText(this, e.message ?: "无法打开设置", Toast.LENGTH_LONG).show()
            }
        }

        setupBgPollSpinner()
        ensureNotificationPermission()
        requestLegacyStorageIfNeeded()
    }

    /** 后台轮询间隔：只在 App 退到后台时生效，改动后 Service 下一次调度就会用新值。 */
    private fun setupBgPollSpinner() {
        val adapter = ArrayAdapter.createFromResource(
            this, R.array.bg_poll_labels, android.R.layout.simple_spinner_item
        )
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        spBgPoll.adapter = adapter

        val saved = prefs.getLong("bg_poll_ms", SyncService.DEFAULT_BG_POLL_MS)
        val index = BG_POLL_VALUES.indexOfFirst { it == saved }
            .let { if (it >= 0) it else BG_POLL_VALUES.indexOf(SyncService.DEFAULT_BG_POLL_MS) }
        spBgPoll.setSelection(if (index >= 0) index else 1, false)

        spBgPoll.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(
                parent: AdapterView<*>?, view: View?, position: Int, id: Long
            ) {
                if (position in BG_POLL_VALUES.indices) {
                    prefs.edit().putLong("bg_poll_ms", BG_POLL_VALUES[position]).apply()
                }
            }

            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
    }

    // ------------------------------------------------------------------ 连接
    private fun startConnection() {
        val host = etHost.text.toString().trim()
        if (host.isEmpty()) {
            Toast.makeText(this, getString(R.string.status_no_host), Toast.LENGTH_SHORT).show()
            return
        }
        prefs.edit().putString("host", host).putBoolean("want_connected", true).apply()
        tvStatus.text = getString(R.string.status_connecting)
        tvStatus.setTextColor(0xFF666666.toInt())
        val intent = Intent(this, SyncService::class.java)
            .setAction(SyncService.ACTION_CONNECT)
        try {
            ContextCompat.startForegroundService(this, intent)
            Toast.makeText(this, "正在连接…", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Toast.makeText(
                this,
                getString(R.string.start_service_failed, e.message ?: ""),
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun stopConnection() {
        prefs.edit().putBoolean("want_connected", false).apply()
        stopService(Intent(this, SyncService::class.java))
        updateStatus(false, getString(R.string.status_offline))
    }

    // ------------------------------------------------------------------ 选文件上传
    private fun pickFile() {
        val pick = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            addFlags(
                Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
            )
        }
        // 文件选择器是另一个界面，轮询会周期性抢焦点，先暂停。
        AppVisibility.suppressPolling(EXTERNAL_UI_POLL_SUPPRESS_MS)
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(pick, REQ_FILE)
        } catch (e: Exception) {
            AppVisibility.clearPollingSuppression()
            Toast.makeText(this, "请选择文件: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_FILE || resultCode != RESULT_OK || data == null) return

        val uris = mutableListOf<Uri>()
        val clip = data.clipData
        if (clip != null) {
            for (i in 0 until clip.itemCount) {
                clip.getItemAt(i)?.uri?.let { uris.add(it) }
            }
        } else {
            data.data?.let { uris.add(it) }
        }
        if (uris.isEmpty()) {
            Toast.makeText(this, getString(R.string.no_file_selected), Toast.LENGTH_SHORT).show()
            return
        }

        for (uri in uris) {
            persistReadPermission(uri, data.flags)
            val send = Intent(this, SyncService::class.java)
                .setAction(SyncService.ACTION_SEND_FILE)
                .setData(uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            try {
                ContextCompat.startForegroundService(this, send)
            } catch (e: Exception) {
                Toast.makeText(
                    this,
                    getString(R.string.start_service_failed, e.message ?: ""),
                    Toast.LENGTH_LONG
                ).show()
                break
            }
        }
        Toast.makeText(
            this,
            getString(R.string.sending_files, uris.size),
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun persistReadPermission(uri: Uri, flags: Int) {
        if (flags and Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION == 0) return
        try {
            contentResolver.takePersistableUriPermission(
                uri, Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        } catch (_: SecurityException) {
            // 不是所有 provider 都支持持久化，忽略；本次进程内仍可读
        }
    }

    // ------------------------------------------------------------------ 剪贴板
    private fun updateClipboard(text: String) {
        lastClipboard = text
        tvClipboard.text = if (text.isEmpty()) {
            getString(R.string.clipboard_latest)
        } else {
            text
        }
    }

    private fun copyLastClipboard() {
        if (lastClipboard.isEmpty()) {
            Toast.makeText(this, getString(R.string.clipboard_empty), Toast.LENGTH_SHORT).show()
            return
        }
        val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("lp-sync", lastClipboard))
        Toast.makeText(this, getString(R.string.copied), Toast.LENGTH_SHORT).show()
    }

    // ------------------------------------------------------------------ 后台剪贴板权限
    private fun updateOverlayUi() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            tvOverlayStatus.text = getString(R.string.overlay_not_needed)
            btnOverlay.visibility = View.GONE
            return
        }
        val granted = Settings.canDrawOverlays(this)
        tvOverlayStatus.text = getString(
            if (granted) R.string.overlay_granted else R.string.overlay_not_granted
        )
        btnOverlay.visibility = View.VISIBLE
        btnOverlay.text = getString(
            if (granted) R.string.open_overlay_settings else R.string.grant_overlay
        )
    }

    private fun openOverlaySettings() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val intent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:$packageName")
        )
        try {
            startActivity(intent)
            Toast.makeText(
                this, getString(R.string.overlay_permission_toast), Toast.LENGTH_LONG
            ).show()
        } catch (e: Exception) {
            try {
                startActivity(
                    Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:$packageName")
                    )
                )
            } catch (_: Exception) {
            }
        }
    }

    // ------------------------------------------------------------------ 最近收到的文件
    private fun updateLastFileUi() {
        val name = prefs.getString("last_file_name", "") ?: ""
        if (name.isEmpty()) {
            tvLastFile.text = getString(R.string.last_file_none)
            btnOpenLastFile.isEnabled = false
        } else {
            val path = prefs.getString("last_file_path", "") ?: ""
            tvLastFile.text = if (path.isEmpty()) name else "$name\n$path"
            btnOpenLastFile.isEnabled = true
        }
        btnInstallUnknown.isEnabled = !canRequestPackageInstalls()
    }

    private fun openLastFile() {
        val name = prefs.getString("last_file_name", "") ?: ""
        if (name.isEmpty()) {
            Toast.makeText(this, getString(R.string.last_file_none), Toast.LENGTH_SHORT).show()
            return
        }
        val uri: Uri? = prefs.getString("last_file_uri", null)?.let { Uri.parse(it) }
            ?: prefs.getString("last_file_filepath", null)?.let { path ->
                try {
                    FileProvider.getUriForFile(
                        this, "$packageName.fileprovider", File(path)
                    )
                } catch (_: Exception) {
                    null
                }
            }
        if (uri == null) {
            Toast.makeText(this, getString(R.string.no_app_for_file), Toast.LENGTH_SHORT).show()
            return
        }
        val isApk = name.endsWith(".apk", ignoreCase = true)
        if (isApk && !canRequestPackageInstalls()) {
            Toast.makeText(
                this, getString(R.string.install_unknown_denied), Toast.LENGTH_LONG
            ).show()
            openInstallUnknownSettings()
            return
        }
        val mime = prefs.getString("last_file_mime", "*/*") ?: "*/*"
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mime)
            addFlags(
                Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_ACTIVITY_NEW_TASK
            )
        }
        try {
            startActivity(intent)
        } catch (_: Exception) {
            Toast.makeText(this, getString(R.string.no_app_for_file), Toast.LENGTH_LONG).show()
        }
    }

    private fun canRequestPackageInstalls(): Boolean {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.O || try {
            packageManager.canRequestPackageInstalls()
        } catch (_: Exception) {
            false
        }
    }

    private fun openInstallUnknownSettings() {
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:$packageName")
            )
        } else {
            Intent(Settings.ACTION_SECURITY_SETTINGS)
        }
        try {
            startActivity(intent)
        } catch (e: Exception) {
            Toast.makeText(this, e.message ?: "无法打开设置", Toast.LENGTH_LONG).show()
        }
    }

    // ------------------------------------------------------------------ 状态 / 广播
    private fun updateStatus(connected: Boolean, text: String) {
        tvStatus.text = text.ifEmpty { getString(R.string.status_offline) }
        tvStatus.setTextColor(if (connected) 0xFF2E7D32.toInt() else 0xFF666666.toInt())
    }

    private fun registerSyncReceiver() {
        if (syncReceiver != null) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                when (intent.action) {
                    SyncService.ACTION_CLIPBOARD_UPDATE -> {
                        updateClipboard(intent.getStringExtra(SyncService.EXTRA_TEXT) ?: "")
                    }
                    SyncService.ACTION_STATUS -> {
                        updateStatus(
                            intent.getBooleanExtra(SyncService.EXTRA_CONNECTED, false),
                            intent.getStringExtra(SyncService.EXTRA_STATUS_TEXT) ?: ""
                        )
                    }
                }
            }
        }
        syncReceiver = receiver
        val filter = IntentFilter().apply {
            addAction(SyncService.ACTION_CLIPBOARD_UPDATE)
            addAction(SyncService.ACTION_STATUS)
        }
        ContextCompat.registerReceiver(
            this, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED
        )
    }

    private fun unregisterSyncReceiver() {
        syncReceiver?.let {
            try {
                unregisterReceiver(it)
            } catch (_: Exception) {
            }
        }
        syncReceiver = null
    }

    // ------------------------------------------------------------------ 权限
    private fun ensureNotificationPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        if (ContextCompat.checkSelfPermission(
                this, Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        if (notificationAsked) return
        notificationAsked = true
        ActivityCompat.requestPermissions(
            this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIFICATION
        )
    }

    private fun requestLegacyStorageIfNeeded() {
        if (Build.VERSION.SDK_INT > Build.VERSION_CODES.P) return
        if (ContextCompat.checkSelfPermission(
                this, Manifest.permission.WRITE_EXTERNAL_STORAGE
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(
                this, arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE), REQ_STORAGE
            )
        }
    }

    // ------------------------------------------------------------------ 生命周期
    override fun onResume() {
        super.onResume()
        AppVisibility.uiVisible = true
        AppVisibility.clearPollingSuppression()
        registerSyncReceiver()
        updateStatus(
            prefs.getBoolean("connected", false),
            prefs.getString("status_text", getString(R.string.status_offline))
                ?: getString(R.string.status_offline)
        )
        updateClipboard(prefs.getString("last_clipboard", "") ?: "")
        updateOverlayUi()
        updateLastFileUi()
        ensureNotificationPermission()
        // App 刚回到前台时直接读一次：用户可能刚在别的 App 里复制完，
        // 而那个复制回调在后台被系统拦截了。
        requestClipboardSync()
    }

    override fun onPause() {
        // 先标记为后台，再注销广播；Service 会从下一次轮询开始接管。
        AppVisibility.uiVisible = false
        super.onPause()
        unregisterSyncReceiver()
    }

    private fun requestClipboardSync() {
        if (!prefs.getBoolean("want_connected", false)) return
        try {
            startService(
                Intent(this, SyncService::class.java)
                    .setAction(SyncService.ACTION_SYNC_CLIPBOARD)
            )
        } catch (_: Exception) {
            // 服务没在运行时忽略即可，用户点「连接」后会重新开始同步。
        }
    }
}

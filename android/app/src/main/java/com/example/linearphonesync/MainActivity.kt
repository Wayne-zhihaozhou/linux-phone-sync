package com.example.linearphonesync

import android.app.AlertDialog
import android.app.PendingIntent
import android.Manifest
import android.content.BroadcastReceiver
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import java.io.File

/**
 * 主界面：填写主机地址、连接/断开、发送文件、管理后台剪贴板权限。
 */
class MainActivity : AppCompatActivity() {

    companion object {
        private const val REQ_FILE = 1001
        private const val REQ_NOTIFICATION = 1002
        private const val REQ_STORAGE = 1003

        /** 打开系统文件选择器时短暂暂停后台轮询，避免每 2 秒抢一次焦点。 */
        private const val EXTERNAL_UI_POLL_SUPPRESS_MS = 60_000L

        /** 前台「最近收到的文件」兜底刷新间隔：即便应用内广播被 ROM 拦截也能及时更新。 */
        private const val LAST_FILE_REFRESH_MS = 1_000L

        /** PackageInstaller 会话安装结果的回调 action（PendingIntent -> MainActivity）。 */
        private const val ACTION_APK_INSTALL_RESULT =
            "com.example.linearphonesync.ACTION_APK_INSTALL_RESULT"

        private const val TAG = "MainActivity"
    }

    private lateinit var prefs: SharedPreferences

    private lateinit var etHost: EditText
    private lateinit var btnConnect: Button
    private lateinit var btnDisconnect: Button
    private lateinit var btnSendFile: Button
    private lateinit var tvLastFile: TextView
    private lateinit var tvVersion: TextView
    private var syncReceiver: BroadcastReceiver? = null
    private var notificationAsked = false
    /** 已显示的「最近收到的文件」名称，避免兜底轮询每秒重复刷新界面。 */
    private var shownLastName: String? = null

    /**
     * 「最近收到的文件」直接跟随 SharedPreferences 里的 last_file_name 变化刷新。
     * 之前只靠广播/onResume：App 在前台时收到文件，界面不会更新（显示「暂无」或旧文件），
     * 看起来就像列表是空的。监听 prefs 在同一进程内一定能收到 Service 写入的变更。
     */
    private val lastFilePrefListener =
        SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key == "last_file_name") {
                updateLastFileUi()
            }
        }

    private val uiRefreshHandler = Handler(Looper.getMainLooper())

    /**
     * 前台兜底轮询：个别厂商 ROM 会拦截/丢弃应用内广播，
     * 仅靠广播仍可能不刷新；这里每秒从 prefs 读一次，保证界面最终一致。
     */
    private val uiRefreshRunnable = object : Runnable {
        override fun run() {
            updateLastFileUi()
            uiRefreshHandler.postDelayed(this, LAST_FILE_REFRESH_MS)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)

        etHost = findViewById(R.id.etHost)
        btnConnect = findViewById(R.id.btnConnect)
        btnDisconnect = findViewById(R.id.btnDisconnect)
        btnSendFile = findViewById(R.id.btnSendFile)
        tvLastFile = findViewById(R.id.tvLastFile)
        tvVersion = findViewById(R.id.tvVersion)
        tvVersion.text = getString(R.string.version_label, getString(R.string.app_name), versionName())
        etHost.setText(prefs.getString("host", ""))

        btnConnect.setOnClickListener { startConnection() }
        btnDisconnect.setOnClickListener { stopConnection() }
        btnSendFile.setOnClickListener { pickFile() }
        tvLastFile.setOnClickListener { openLastFile() }

        // 从安装器返回时 Activity 可能被重建，这里也要处理安装结果。
        handleApkInstallResult(intent)

        ensureNotificationPermission()
        requestLegacyStorageIfNeeded()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleApkInstallResult(intent)
    }

    // ------------------------------------------------------------------ 连接
    private fun startConnection() {
        val host = etHost.text.toString().trim()
        if (host.isEmpty()) {
            Toast.makeText(this, getString(R.string.status_no_host), Toast.LENGTH_SHORT).show()
            return
        }
        prefs.edit().putString("host", host).putBoolean("want_connected", true).apply()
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
        updateConnectButtonText(false)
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

    // ------------------------------------------------------------------ 最近收到的文件
    private fun updateLastFileUi() {
        val name = prefs.getString("last_file_name", "") ?: ""
        if (name == shownLastName) return
        shownLastName = name
        if (name.isEmpty()) {
            tvLastFile.setText(R.string.last_file_none)
            tvLastFile.setTextColor(getColor(android.R.color.black))
            tvLastFile.setTypeface(null, android.graphics.Typeface.NORMAL)
            tvLastFile.setCompoundDrawablesWithIntrinsicBounds(0, 0, 0, 0)
        } else {
            // 只显示文件名，不显示路径；单行省略号截断长文件名。
            tvLastFile.text = name
            tvLastFile.setTextColor(themePrimaryColor())
            tvLastFile.setTypeface(null, android.graphics.Typeface.BOLD)
            tvLastFile.setCompoundDrawablesWithIntrinsicBounds(android.R.drawable.ic_menu_save, 0, 0, 0)
        }
    }

    /** 读取 AppCompat 主题主色，取不到时回落到一个安全的蓝色。 */
    private fun themePrimaryColor(): Int {
        val ta = this.obtainStyledAttributes(intArrayOf(androidx.appcompat.R.attr.colorPrimary))
        try {
            return ta.getColorStateList(0)?.defaultColor ?: android.graphics.Color.parseColor("#1A73E5")
        } finally {
            ta.recycle()
        }
    }

    /** 当前安装包的版本名，用于在界面底部显示，确认装的是哪个 APK。 */
    private fun versionName(): String {
        return try {
            @Suppress("DEPRECATION")
            packageManager.getPackageInfo(packageName, 0).versionName ?: ""
        } catch (_: Exception) {
            ""
        }
    }

    private fun openLastFile() {
        val name = prefs.getString("last_file_name", "") ?: ""
        if (name.isEmpty()) {
            Toast.makeText(this, getString(R.string.last_file_none), Toast.LENGTH_SHORT).show()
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
        val uri = resolveLastFileUri(name)
        if (uri == null) {
            Toast.makeText(this, getString(R.string.no_app_for_file), Toast.LENGTH_SHORT).show()
            return
        }
        if (isApk) {
            // APK 优先用系统 PackageInstaller 会话安装：部分 ROM（vivo/OriginOS 等）
            // 会拒绝普通 App 用 ACTION_VIEW 打开 content:// 的 APK，表现为
            // 「没有可打开此文件的应用」。会话安装由系统安装器接管，不依赖隐式 Intent。
            installApk(uri)
        } else {
            openWithViewer(uri, prefs.getString("last_file_mime", "*/*") ?: "*/*")
        }
    }

    /** 解析「最近收到的文件」的 URI：优先用收到文件时保存的 URI，失败时按文件名回查 MediaStore。 */
    private fun resolveLastFileUri(name: String): Uri? {
        prefs.getString("last_file_uri", null)?.let { stored ->
            runCatching { Uri.parse(stored) }.getOrNull()?.let { return it }
        }
        prefs.getString("last_file_filepath", null)?.let { path ->
            try {
                return FileProvider.getUriForFile(
                    this, "$packageName.fileprovider", File(path)
                )
            } catch (e: Exception) {
                Log.w(TAG, "FileProvider 生成 URI 失败: ${e.message}")
            }
        }
        // 老版本/异常情况下可能没有存 URI，按文件名去 Download/LinuxPhoneSync 里找。
        return findDownloadedFile(name)
    }

    private fun findDownloadedFile(name: String): Uri? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        return try {
            DownloadsLookup.findByName(this, name)
        } catch (e: Exception) {
            Log.w(TAG, "按文件名查找下载文件失败: ${e.message}")
            null
        }
    }

    private fun openWithViewer(uri: Uri, mime: String) {
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mime)
            addFlags(
                Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_ACTIVITY_NEW_TASK
            )
        }
        try {
            startActivity(intent)
        } catch (e: Exception) {
            Log.w(TAG, "打开文件失败: ${e.message}", e)
            Toast.makeText(this, getString(R.string.no_app_for_file), Toast.LENGTH_LONG).show()
        }
    }

    private fun installApk(uri: Uri) {
        Thread {
            val started = try {
                startApkInstallSession(uri)
            } catch (e: Exception) {
                Log.w(TAG, "PackageInstaller 会话安装失败: ${e.message}", e)
                false
            }
            if (!started) {
                // 会话 API 不可用时退回传统 ACTION_VIEW，并显式指定 APK MIME。
                runOnUiThread {
                    openWithViewer(uri, "application/vnd.android.package-archive")
                }
            }
        }.start()
    }

    /**
     * 把 APK 放进 PackageInstaller 的安装会话。未授权的应用提交会话后，
     * 系统会通过回传的 PendingIntent 发 STATUS_PENDING_USER_ACTION，
     * 由 handleApkInstallResult() 拉起系统安装确认界面。
     */
    private fun startApkInstallSession(uri: Uri): Boolean {
        val dir = File(cacheDir, "apk-install").apply { mkdirs() }
        val apk = File(dir, "install.apk")
        contentResolver.openInputStream(uri)?.use { input ->
            apk.outputStream().use { output -> input.copyTo(output) }
        } ?: return false
        if (apk.length() <= 0L) {
            apk.delete()
            return false
        }
        val installer = packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(
            PackageInstaller.SessionParams.MODE_FULL_INSTALL
        )
        val sessionId = installer.createSession(params)
        installer.openSession(sessionId).use { session ->
            session.openWrite("base.apk", 0, apk.length()).use { out ->
                apk.inputStream().use { it.copyTo(out) }
                session.fsync(out)
            }
            val resultIntent = Intent(this, MainActivity::class.java)
                .setAction(ACTION_APK_INSTALL_RESULT)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
            // 必须 MUTABLE：系统安装器要往这个 PendingIntent 里填 STATUS/EXTRA_INTENT，
            // 用 IMMUTABLE 会丢掉所有 extras，导致拿不到安装结果、也无法拉起确认界面。
            val pendingFlags = PendingIntent.FLAG_UPDATE_CURRENT or
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    PendingIntent.FLAG_MUTABLE
                } else {
                    0
                }
            val pending = PendingIntent.getActivity(
                this,
                sessionId,
                resultIntent,
                pendingFlags
            )
            session.commit(pending.intentSender)
        }
        apk.delete()
        return true
    }

    /** 处理 PackageInstaller 回传的安装结果；需要用户确认时拉起系统确认界面。 */
    private fun handleApkInstallResult(intent: Intent?) {
        if (intent == null || intent.action != ACTION_APK_INSTALL_RESULT) return
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, Int.MIN_VALUE)
        val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: ""
        Log.i(
            TAG,
            "APK 安装结果: status=$status, message=$message, " +
                "extras=${intent.extras?.keySet()?.joinToString()}"
        )
        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                if (confirm != null) {
                    try {
                        startActivity(confirm)
                    } catch (e: Exception) {
                        Log.w(TAG, "拉起安装确认界面失败: ${e.message}", e)
                        Toast.makeText(this, getString(R.string.no_app_for_file), Toast.LENGTH_LONG).show()
                    }
                }
            }
            PackageInstaller.STATUS_SUCCESS -> {
                Toast.makeText(this, getString(R.string.install_done), Toast.LENGTH_SHORT).show()
            }
            else -> {
                Log.w(TAG, "APK 安装未完成: status=$status, $message")
                if (status != Int.MIN_VALUE) {
                    Toast.makeText(
                        this,
                        getString(R.string.install_failed, message.ifEmpty { status.toString() }),
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    /**
     * 启动/回到前台时检查「安装未知应用」权限：未授予时用阻塞弹窗引导用户去设置，
     * 授予后才可用；已授予不显示任何 UI。每次回到前台都会复查。
     */
    private fun checkInstallPermission() {
        if (canRequestPackageInstalls()) return
        AlertDialog.Builder(this)
            .setTitle("需要允许安装应用")
            .setMessage("为能打开/安装收到的文件，请在「安装未知应用」中允许本 App。")
            .setCancelable(false)
            .setPositiveButton("去设置") { _, _ -> openInstallUnknownSettings() }
            .show()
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
    private fun updateConnectButtonText(connected: Boolean) {
        btnConnect.text = if (connected) getString(R.string.connect_connected) else getString(R.string.connect)
    }

    private fun registerSyncReceiver() {
        if (syncReceiver != null) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                when (intent.action) {
                    SyncService.ACTION_STATUS -> {
                        updateConnectButtonText(
                            intent.getBooleanExtra(SyncService.EXTRA_CONNECTED, false)
                        )
                    }
                    SyncService.ACTION_FILE_RECEIVED -> {
                        // 前台正在显示时，收到文件后实时更新「最近收到的文件」。
                        updateLastFileUi()
                    }
                    SyncService.ACTION_EXIT -> {
                        // SyncService 因连续未连接主动退出应用。
                        Toast.makeText(this@MainActivity, getString(R.string.status_connect_failed_exit), Toast.LENGTH_SHORT).show()
                        finishAndRemoveTask()
                    }
                }
            }
        }
        syncReceiver = receiver
        val filter = IntentFilter().apply {
            addAction(SyncService.ACTION_STATUS)
            addAction(SyncService.ACTION_FILE_RECEIVED)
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
        // 前台时也监听 prefs：Service 收到文件后写入 last_file_name 会立即反映到界面。
        prefs.registerOnSharedPreferenceChangeListener(lastFilePrefListener)
        updateConnectButtonText(prefs.getBoolean("connected", false))
        updateLastFileUi()
        uiRefreshHandler.removeCallbacks(uiRefreshRunnable)
        uiRefreshHandler.postDelayed(uiRefreshRunnable, LAST_FILE_REFRESH_MS)
        ensureNotificationPermission()
        // App 刚回到前台时直接读一次：用户可能刚在别的 App 里复制完，
        // 而那个复制回调在后台被系统拦截了。
        requestClipboardSync()
        checkAndPromptBatteryOptimization()
        checkInstallPermission()
        checkOverlayPermission()
    }

    override fun onPause() {
        // 先标记为后台，再注销广播；Service 会从下一次轮询开始接管。
        AppVisibility.uiVisible = false
        super.onPause()
        prefs.unregisterOnSharedPreferenceChangeListener(lastFilePrefListener)
        uiRefreshHandler.removeCallbacks(uiRefreshRunnable)
        unregisterSyncReceiver()
    }

    /**
     * 启动/回到前台时检查电池优化白名单：未放行（仍受限制）时用阻塞弹窗引导用户去设置，
     * 允许后再使用；已在后台不受限时不显示任何 UI。每次回到前台都会复查。
     */
    private fun checkAndPromptBatteryOptimization() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        if (isIgnoringBatteryOptimization()) return

        AlertDialog.Builder(this)
            .setTitle("需要允许后台运行")
            .setMessage("为让后台剪贴板稳定同步，请在电池优化设置中允许本 App 不受限制。")
            .setCancelable(false)
            .setPositiveButton("去设置") { _, _ -> openBatteryOptimizationSettings() }
            .show()
    }

    /**
     * 调用 Settings.isIgnoringBatteryOptamination()：android.jar 的 stub 未暴露该静态方法，
     * 用反射保证在各 Android 版本（23+）上都能判断是否已加入电池白名单。
     */
    private fun isIgnoringBatteryOptimization(): Boolean {
        return try {
            val m = Settings::class.java.getMethod(
                "isIgnoringBatteryOptimization",
                String::class.java
            )
            m.invoke(null, packageName) as Boolean
        } catch (_: Exception) {
            true
        }
    }

    private fun openBatteryOptimizationSettings() {
        try {
            startActivity(
                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                    putExtra(Intent.EXTRA_PACKAGE_NAME, packageName)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            )
        } catch (e: ActivityNotFoundException) {
            // 部分机型没有按应用定位的动作，退回到全部应用的电池优化列表。
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
    }

    /**
     * 启动/回到前台时检查「悬浮窗」(SYSTEM_ALERT_WINDOW)权限：未授予时用阻塞弹窗引导用户去设置，
     * 授予后才可用；已授予不显示任何 UI。每次回到前台都会复查。
     */
    private fun checkOverlayPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        if (Settings.canDrawOverlays(this)) return

        AlertDialog.Builder(this)
            .setTitle("需要允许悬浮窗权限")
            .setMessage("为让后台剪贴板稳定同步，请在「在其它应用上层显示」设置中允许本 App。")
            .setCancelable(false)
            .setPositiveButton("去设置") { _, _ -> openOverlaySettings() }
            .show()
    }

    private fun openOverlaySettings() {
        try {
            startActivity(
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION).apply {
                    data = Uri.parse("package:$packageName")
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            )
        } catch (e: ActivityNotFoundException) {
            // 部分机型没有按应用定位的动作，退回到全部应用的悬浮窗列表。
            startActivity(Intent("android.settings.MANAGE_ALL_APPLICATION_OVERLAYS"))
        }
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

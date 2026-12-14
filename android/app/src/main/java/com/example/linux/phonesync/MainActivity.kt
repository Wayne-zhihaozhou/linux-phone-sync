package com.linux.phonesync

import android.Manifest
import android.app.AlertDialog
import android.app.PendingIntent
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.text.format.DateUtils
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.graphics.Typeface
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import java.io.File
import java.util.Calendar
import java.util.Locale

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

        /** PackageInstaller 会话安装结果的回调 action（PendingIntent -> MainActivity）。 */
        private const val ACTION_APK_INSTALL_RESULT =
            "com.linux.phonesync.ACTION_APK_INSTALL_RESULT"

        /**
         * 通知里点「打开/安装」时交给本 Activity 处理。
         * Service 不再自己拼 ACTION_VIEW，这样通知与首页列表共用同一套解析/安装逻辑。
         */
        const val ACTION_OPEN_RECEIVED_FILE =
            "com.linux.phonesync.ACTION_OPEN_RECEIVED_FILE"
        const val EXTRA_FILE_ID = "recent_file_id"

        private const val TAG = "MainActivity"
    }

    private lateinit var prefs: SharedPreferences

    private lateinit var etHost: EditText
    private lateinit var btnConnect: Button
    private lateinit var btnSendFile: Button
    /** 当前连接状态：驱动单一切换按钮显示「连接 / 断开」。 */
    private var connected = false
    private lateinit var rvRecentFiles: RecyclerView
    private lateinit var emptyRecent: View
    private lateinit var tvRecentCount: TextView
    private lateinit var btnRecentMenu: TextView
    private lateinit var recentAdapter: RecentFilesAdapter
    private var syncReceiver: BroadcastReceiver? = null
    private var notificationAsked = false
    /** 当前弹出的权限明细对话框，点击某一项时先关掉它再跳转。 */
    private var permissionDialog: AlertDialog? = null
    /** 权限提醒条：有必需权限未开启时显示。 */
    private lateinit var permissionBanner: View
    private lateinit var permissionBannerText: TextView
    /** 上次自动跳转去开启的权限名；用于防止对同一项反复跳转。 */
    private var lastAutoJumpedTitle: String? = null

    /**
     * 最近文件列表跟随 [RecentFilesStore] 变化：Service 收到文件后写入 store，
     * 监听器在同一进程内回调，不再依赖 SharedPreferences 监听或额外广播。
     */
    private val recentFilesListener = RecentFilesStore.Listener { files ->
        renderRecentFiles(files)
    }

    /** RecyclerView 适配器：数据由 Store 提供，View 只负责展示与点击。 */
    private class RecentFilesAdapter(
        private val onOpen: (RecentFilesStore.Entry) -> Unit,
        private val onActions: (RecentFilesStore.Entry) -> Unit
    ) : ListAdapter<RecentFilesStore.Entry, RecentFilesAdapter.Holder>(DIFF) {

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_recent_file, parent, false)
            return Holder(view)
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            holder.bind(getItem(position), onOpen, onActions)
        }

        class Holder(itemView: View) : RecyclerView.ViewHolder(itemView) {
            private val tvName: TextView = itemView.findViewById(R.id.tvName)
            private val tvMeta: TextView = itemView.findViewById(R.id.tvMeta)
            private val btnMore: View = itemView.findViewById(R.id.btnMore)

            fun bind(
                entry: RecentFilesStore.Entry,
                onOpen: (RecentFilesStore.Entry) -> Unit,
                onActions: (RecentFilesStore.Entry) -> Unit
            ) {
                tvName.text = entry.name
                val meta = recentMetaText(itemView.context, entry)
                tvMeta.text = meta
                tvMeta.visibility = if (meta.isEmpty()) View.GONE else View.VISIBLE
                itemView.setOnClickListener { onOpen(entry) }
                itemView.setOnLongClickListener {
                    onActions(entry)
                    true
                }
                btnMore.setOnClickListener { onActions(entry) }
                btnMore.contentDescription = itemView.context.getString(
                    R.string.recent_actions_desc, entry.name
                )
            }
        }

        companion object {
            private val DIFF = object : DiffUtil.ItemCallback<RecentFilesStore.Entry>() {
                override fun areItemsTheSame(
                    oldItem: RecentFilesStore.Entry,
                    newItem: RecentFilesStore.Entry
                ): Boolean = oldItem.id == newItem.id

                override fun areContentsTheSame(
                    oldItem: RecentFilesStore.Entry,
                    newItem: RecentFilesStore.Entry
                ): Boolean = oldItem == newItem
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 先初始化唯一数据源，下面初始化列表时即可读到磁盘上的历史。
        RecentFilesStore.init(this)
        setContentView(R.layout.activity_main)
        prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)

        etHost = findViewById(R.id.etHost)
        btnConnect = findViewById(R.id.btnConnect)
        btnSendFile = findViewById(R.id.btnSendFile)
        permissionBanner = findViewById(R.id.permissionBanner)
        permissionBannerText = findViewById(R.id.permissionBannerText)
        permissionBanner.setOnClickListener { showPermissionDialog() }
        initRecentFilesList()
        etHost.setText(prefs.getString("host", ""))

        // 单一切换按钮：未连接时显示并点击「连接」，已连接时「断开」。
        connected = prefs.getBoolean("connected", false)
        btnConnect.setOnClickListener {
            if (connected) stopConnection() else startConnection()
        }
        btnSendFile.setOnClickListener { pickFile() }

        // 从安装器返回时 Activity 可能被重建，这里也要处理安装结果。
        handleApkInstallResult(intent)
        // 通知「打开/安装」只在首次创建时处理；旋转屏幕重建时不要重复打开。
        if (savedInstanceState == null) {
            handleOpenFileIntent(intent)
            // 从系统分享面板进来时：把分享内容（文件/图片/APK/文本）直接发送到电脑。
            handleShareIntent(intent)
        }

        ensureNotificationPermission()
        requestLegacyStorageIfNeeded()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleApkInstallResult(intent)
        handleOpenFileIntent(intent)
        // App 仍在前台时，从分享面板再次发来内容也在这里处理。
        handleShareIntent(intent)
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
            // 立即切换按钮到「断开」态，避免依赖广播到达的延迟。
            connected = true
            updateConnectButtonText(true)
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

    // ------------------------------------------------------------------ 从分享面板发送
    /**
     * 处理从其它 App 通过系统分享面板发来的内容（[Intent.ACTION_SEND] / [ACTION_SEND_MULTIPLE]）。
     *
     * 支持的数据源：data URI > clipData 里的 URI > EXTRA_TEXT / clip 文本；纯文本会落盘成临时文件再发。
     * 发送逻辑与 [pickFile] 选中后的流程一致：逐条持久化读权限后交给 SyncService 上传。
     */
    private fun handleShareIntent(intent: Intent?) {
        if (intent == null) return
        val action = intent.action
        if (action != Intent.ACTION_SEND && action != Intent.ACTION_SEND_MULTIPLE) return

        val uris = mutableListOf<Uri>()
        val texts = mutableListOf<String>()

        when (action) {
            Intent.ACTION_SEND -> {
                intent.data?.let { uris.add(it) }
                // data 为空时，尝试从 clipData 取 URI（部分 App 单文件分享也走 clip）。
                if (uris.isEmpty()) {
                    intent.clipData?.let { clip ->
                        for (i in 0 until clip.itemCount) {
                            if (uris.isNotEmpty()) break
                            clip.getItemAt(i)?.uri?.let { uris.add(it) }
                        }
                    }
                }
                // 还没内容就说明是纯文本分享：优先 EXTRA_TEXT，再退到 clip 文本。
                if (uris.isEmpty()) {
                    val text = intent.getStringExtra(Intent.EXTRA_TEXT)
                        ?: firstNonBlankClipText(intent)
                    if (!text.isNullOrBlank()) texts.add(text)
                }
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                intent.clipData?.let { clip ->
                    for (i in 0 until clip.itemCount) {
                        clip.getItemAt(i)?.uri?.let { uris.add(it) }
                    }
                }
                intent.getStringExtra(Intent.EXTRA_TEXT)?.takeIf { it.isNotBlank() }?.let { texts.add(it) }
            }
        }

        // 把收集到的文本逐条落盘成临时文件，再当作 URI 发送。
        for (t in texts) {
            saveSharedTextToTemp(t)?.let { tmp ->
                uris.add(FileProvider.getUriForFile(this, "$packageName.fileprovider", tmp))
            }
        }

        if (uris.isEmpty()) {
            Toast.makeText(this, R.string.share_no_content, Toast.LENGTH_SHORT).show()
            return
        }

        // 分享是另一个界面，轮询会周期性抢焦点，先暂停。
        AppVisibility.suppressPolling(EXTERNAL_UI_POLL_SUPPRESS_MS)
        for (uri in uris) {
            persistReadPermission(uri, intent.flags)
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
            getString(R.string.sending_to_computer, uris.size),
            Toast.LENGTH_SHORT
        ).show()
    }

    /** 从 clip 单条 item.text 取第一条非空文本内容。 */
    private fun firstNonBlankClipText(intent: Intent): String? {
        intent.clipData?.let { clip ->
            for (i in 0 until clip.itemCount) {
                val text = clip.getItemAt(i)?.text?.toString()
                if (!text.isNullOrBlank()) return text
            }
        }
        return null
    }

    /** 把分享来的纯文本写进缓存文件，返回该 File（写入失败返回 null）。 */
    private fun saveSharedTextToTemp(text: String): File? {
        val dir = File(cacheDir, "shared").apply { mkdirs() }
        val file = File(dir, "shared_${System.currentTimeMillis()}.txt")
        return try {
            file.writeText(text)
            file
        } catch (e: Exception) {
            Log.w(TAG, "保存分享文本失败: ${e.message}", e)
            null
        }
    }

    // ------------------------------------------------------------------ 最近收到的文件
    /** 初始化列表视图：RecyclerView + 空态 + 顶部管理入口。 */
    private fun initRecentFilesList() {
        rvRecentFiles = findViewById(R.id.rvRecentFiles)
        emptyRecent = findViewById(R.id.emptyRecent)
        tvRecentCount = findViewById(R.id.tvRecentCount)
        btnRecentMenu = findViewById(R.id.btnRecentMenu)

        recentAdapter = RecentFilesAdapter(
            onOpen = { openRecent(it) },
            onActions = { showRecentActions(it) }
        )
        rvRecentFiles.layoutManager = LinearLayoutManager(this)
        rvRecentFiles.adapter = recentAdapter
        btnRecentMenu.setOnClickListener { showRecentManageMenu() }

        renderRecentFiles(RecentFilesStore.snapshot())
    }

    /** Store 是唯一数据源；这里只负责把最新快照交给 RecyclerView 并切换空态。 */
    private fun renderRecentFiles(files: List<RecentFilesStore.Entry>) {
        if (!::recentAdapter.isInitialized) return
        recentAdapter.submitList(files)
        val empty = files.isEmpty()
        rvRecentFiles.visibility = if (empty) View.GONE else View.VISIBLE
        emptyRecent.visibility = if (empty) View.VISIBLE else View.GONE
        tvRecentCount.text = if (empty) "" else getString(R.string.recent_files_count, files.size)
        // 设置入口挂在「管理」里，所以即使列表为空也要保持可点。
        btnRecentMenu.visibility = View.VISIBLE
    }

    /** 处理通知里「打开/安装」带来的记录 id：解析、检查存在性后打开。 */
    private fun handleOpenFileIntent(intent: Intent?) {
        if (intent == null || intent.action != ACTION_OPEN_RECEIVED_FILE) return
        val id = intent.getStringExtra(EXTRA_FILE_ID)
        // 立刻消费掉 action，避免 Activity 重建/重复 onNewIntent 时再次打开同一个文件。
        intent.removeExtra(EXTRA_FILE_ID)
        intent.action = null
        if (id.isNullOrBlank()) return
        val entry = RecentFilesStore.snapshot().firstOrNull { it.id == id }
        if (entry == null) {
            Toast.makeText(this, getString(R.string.recent_file_not_found), Toast.LENGTH_SHORT).show()
            return
        }
        openRecent(entry)
    }

    /** 点击一条记录：先确认文件还在，再按 APK / 普通文件走对应打开逻辑。 */
    private fun openRecent(entry: RecentFilesStore.Entry) {
        val uri = resolveRecentUri(entry)
        if (uri == null || !fileAvailable(uri)) {
            promptRemoveMissing(entry)
            return
        }
        val isApk = entry.name.endsWith(".apk", ignoreCase = true)
        if (isApk && !canRequestPackageInstalls()) {
            Toast.makeText(
                this, getString(R.string.install_unknown_denied), Toast.LENGTH_LONG
            ).show()
            openInstallUnknownSettings()
            return
        }
        Log.i(TAG, "OPEN name=${entry.name} mime=${entry.mime} resolvedUri=$uri")
        if (isApk) installApk(uri) else openWithViewer(uri, entry.mime.ifBlank { "*/*" })
    }

    /** 解析一条记录的 URI：保存的 URI -> FileProvider -> 按文件名回查。 */
    private fun resolveRecentUri(entry: RecentFilesStore.Entry): Uri? {
        entry.uri?.let { stored ->
            val parsed = runCatching { Uri.parse(stored) }.getOrNull()
            when (parsed?.scheme) {
                "content" -> if (fileAvailable(parsed)) return parsed
                "file" -> {
                    val path = parsed.path
                    if (path != null) {
                        val fileUri = fileProviderUri(File(path))
                        if (fileUri != null) return fileUri
                    }
                }
                else -> Unit
            }
        }
        entry.filepath?.let { path ->
            val file = File(path)
            if (file.exists()) {
                fileProviderUri(file)?.let { return it }
            }
        }
        findDownloadedFile(entry.name)?.let { return it }
        return findLegacyFile(entry.name)
    }

    private fun fileProviderUri(file: File): Uri? {
        return try {
            FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
        } catch (e: Exception) {
            Log.w(TAG, "FileProvider 生成 URI 失败: ${e.message}")
            null
        }
    }

    /** API 24-28 没有 MediaStore.Downloads，按公共/App 专属下载目录查找同名文件。 */
    @Suppress("DEPRECATION")
    private fun findLegacyFile(name: String): Uri? {
        val dirs = mutableListOf<File>()
        Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            ?.let { dirs.add(File(it, "linux-phone-sync")) }
        getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
            ?.let { dirs.add(File(it, "linux-phone-sync")) }
        for (dir in dirs) {
            val file = File(dir, name)
            if (!file.exists()) continue
            fileProviderUri(file)?.let { return it }
        }
        return null
    }

    private fun fileAvailable(uri: Uri): Boolean {
        return try {
            when (uri.scheme) {
                "file" -> File(uri.path ?: return false).exists()
                "content" -> contentResolver.openAssetFileDescriptor(uri, "r")
                    ?.use { true } ?: false
                else -> false
            }
        } catch (e: Exception) {
            Log.w(TAG, "检查文件是否存在失败: ${e.message}")
            false
        }
    }

    /** 文件已被外部删除/移动时，提示并允许只移除这条记录。 */
    private fun promptRemoveMissing(entry: RecentFilesStore.Entry) {
        AlertDialog.Builder(this)
            .setTitle(R.string.recent_missing_title)
            .setMessage(getString(R.string.recent_missing_message, entry.name))
            .setPositiveButton(R.string.recent_remove_record) { _, _ -> removeRecentRecord(entry) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun removeRecentRecord(entry: RecentFilesStore.Entry) {
        if (RecentFilesStore.remove(entry.id)) {
            Toast.makeText(this, getString(R.string.recent_removed), Toast.LENGTH_SHORT).show()
        }
    }

    /** 行内「⋮」/长按菜单：打开、只移除记录、删除文件。 */
    private fun showRecentActions(entry: RecentFilesStore.Entry) {
        val isApk = entry.name.endsWith(".apk", ignoreCase = true)
        val actions = arrayOf(
            getString(if (isApk) R.string.install_file else R.string.open_file),
            getString(R.string.recent_action_remove_record),
            getString(R.string.recent_action_delete_file)
        )
        AlertDialog.Builder(this)
            .setTitle(entry.name)
            .setItems(actions) { _, which ->
                when (which) {
                    0 -> openRecent(entry)
                    1 -> confirmRemoveRecord(entry)
                    2 -> confirmDeleteFile(entry)
                }
            }
            .show()
    }

    private fun confirmRemoveRecord(entry: RecentFilesStore.Entry) {
        AlertDialog.Builder(this)
            .setTitle(R.string.recent_remove_record_title)
            .setMessage(getString(R.string.recent_remove_record_message, entry.name))
            .setPositiveButton(R.string.recent_remove_record) { _, _ -> removeRecentRecord(entry) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun confirmDeleteFile(entry: RecentFilesStore.Entry) {
        AlertDialog.Builder(this)
            .setTitle(R.string.recent_delete_file_title)
            .setMessage(getString(R.string.recent_delete_file_message, entry.name))
            .setPositiveButton(R.string.confirm_delete) { _, _ ->
                Thread {
                    val deleted = deleteEntryFile(entry)
                    if (deleted) {
                        RecentFilesStore.remove(entry.id)
                    }
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        val text = if (deleted) {
                            getString(R.string.recent_deleted_one, entry.name)
                        } else {
                            getString(R.string.recent_delete_file_failed, entry.name)
                        }
                        Toast.makeText(this@MainActivity, text, Toast.LENGTH_SHORT).show()
                    }
                }.start()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** 删除一条记录对应的物理文件；文件已经不存在时也视为成功，便于顺带清理记录。 */
    private fun deleteEntryFile(entry: RecentFilesStore.Entry): Boolean {
        val hasStoredLocation = !entry.uri.isNullOrBlank() || !entry.filepath.isNullOrBlank()
        var deleted = false
        entry.uri?.let { raw ->
            val uri = runCatching { Uri.parse(raw) }.getOrNull()
            if (uri != null && uri.scheme == "content") {
                try {
                    contentResolver.delete(uri, null, null)
                    deleted = true
                } catch (e: Exception) {
                    Log.w(TAG, "删除 MediaStore 文件失败: ${e.message}")
                }
            }
        }
        if (!deleted) {
            entry.filepath?.takeIf { it.isNotBlank() }?.let { path ->
                try {
                    val file = File(path)
                    deleted = !file.exists() || file.delete()
                } catch (e: Exception) {
                    Log.w(TAG, "删除文件失败: ${e.message}")
                }
            }
        }
        // 只有完全不知道保存位置的老记录才按文件名猜；避免误删同名的其他文件。
        if (!deleted && !hasStoredLocation) {
            val fallback = findDownloadedFile(entry.name) ?: findLegacyFile(entry.name)
            if (fallback != null) {
                try {
                    contentResolver.delete(fallback, null, null)
                    deleted = true
                } catch (e: Exception) {
                    Log.w(TAG, "按文件名删除文件失败: ${e.message}")
                }
            }
        }
        if (!deleted) {
            val resolved = resolveRecentUri(entry)
            if (resolved == null || !fileAvailable(resolved)) {
                deleted = true
            }
        }
        return deleted
    }

    private fun startOfTodayMillis(): Long {
        val cal = Calendar.getInstance()
        cal.set(Calendar.HOUR_OF_DAY, 0)
        cal.set(Calendar.MINUTE, 0)
        cal.set(Calendar.SECOND, 0)
        cal.set(Calendar.MILLISECOND, 0)
        return cal.timeInMillis
    }

    /**
     * 删除「今天」之前的旧文件：后台删除物理文件，成功后按 id 从 Store 移除记录。
     * 不再用「读旧列表再写回」的方式，避免与 Service 刚收到的新文件互相覆盖。
     */
    private fun confirmDeleteOldFiles() {
        val cutoff = startOfTodayMillis()
        val old = RecentFilesStore.snapshot().filter { it.receivedAt < cutoff }
        if (old.isEmpty()) {
            Toast.makeText(this, getString(R.string.delete_old_files_none), Toast.LENGTH_SHORT).show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.delete_old_files_title)
            .setMessage(getString(R.string.delete_old_files_message, old.size))
            .setPositiveButton(R.string.confirm_delete) { _, _ ->
                Thread {
                    var deletedCount = 0
                    val removedIds = mutableListOf<String>()
                    for (entry in old) {
                        if (deleteEntryFile(entry)) {
                            deletedCount++
                            removedIds.add(entry.id)
                        }
                    }
                    RecentFilesStore.removeIds(removedIds)
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        Toast.makeText(
                            this@MainActivity,
                            getString(R.string.delete_old_files_done, deletedCount),
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }.start()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** 顶部「管理」入口：后台剪贴板同步设置 / 清理旧文件 / 清空列表。 */
    private fun showRecentManageMenu() {
        val mode = BackgroundClipboardReader.modeOf(this)
        val actions = arrayOf(
            getString(R.string.clipboard_mode_title) + "：" + clipboardModeLabel(mode),
            getString(
                R.string.accessibility_menu_entry,
                getString(
                    if (isAccessibilityServiceEnabled()) R.string.accessibility_state_on
                    else R.string.accessibility_state_off
                )
            ),
            getString(R.string.autostart_menu_entry),
            getString(R.string.delete_old_files_btn),
            getString(R.string.recent_clear_list)
        )
        AlertDialog.Builder(this)
            .setTitle(R.string.recent_manage_title)
            .setItems(actions) { _, which ->
                when (which) {
                    0 -> showClipboardModeDialog()
                    1 -> openAccessibilitySettings()
                    2 -> openAutostartSettings()
                    3 -> confirmDeleteOldFiles()
                    4 -> confirmClearList()
                }
            }
            .show()
    }

    /**
     * 打开厂商「自启动」管理页（vivo 为 [BgStartUpManagerActivity]）。
     * 加入白名单后，App 被划掉时更不容易被系统强停，从而减少无障碍被收回。
     */
    private fun openAutostartSettings() {
        val candidates = listOf(
            Intent().setComponent(
                ComponentName(
                    "com.vivo.permissionmanager",
                    "com.vivo.permissionmanager.activity.BgStartUpManagerActivity"
                )
            ),
            Intent("com.iqoo.secure.BGSTARTUPMANAGER")
        )
        for (intent in candidates) {
            try {
                startActivity(intent)
                return
            } catch (_: Exception) {
                // 尝试下一个。
            }
        }
        Toast.makeText(this, R.string.autostart_open_failed, Toast.LENGTH_LONG).show()
    }

    /** 无障碍「复制检测」服务此刻是否已被用户在系统设置里开启。 */
    private fun isAccessibilityServiceEnabled(): Boolean {
        val expected = ComponentName(this, ClipboardWatcherService::class.java)
        val enabled = Settings.Secure.getString(
            contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        return enabled.split(':').any { ComponentName.unflattenFromString(it) == expected }
    }

    /**
     * 「只授权一次」的核心：若用户已一次性用 adb 授予 WRITE_SECURE_SETTINGS，
     * 则在启动时把被系统收回的无障碍服务自动重新打开，无需用户再次手动授权。
     * 未授予该权限时返回 false，交给后续的自动跳转引导。
     */
    private fun autoRestoreAccessibility(): Boolean {
        if (isAccessibilityServiceEnabled()) return true
        val granted = Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
            ContextCompat.checkSelfPermission(
                this, Manifest.permission.WRITE_SECURE_SETTINGS
            ) == PackageManager.PERMISSION_GRANTED
        if (!granted) return false
        return try {
            val component = ComponentName(this, ClipboardWatcherService::class.java).flattenToString()
            val current = Settings.Secure.getString(
                contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ) ?: ""
            val services = current.split(':')
                .filter { it.isNotBlank() }
                .toMutableSet()
            services.add(component)
            Settings.Secure.putString(
                contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                services.joinToString(":")
            )
            Settings.Secure.putInt(contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
            val ok = isAccessibilityServiceEnabled()
            if (ok) {
                Toast.makeText(this, R.string.accessibility_auto_restored, Toast.LENGTH_SHORT).show()
            }
            ok
        } catch (_: Exception) {
            false
        }
    }

    /**
     * 跳到系统无障碍设置。API 26+ 优先直达「互传 · 复制检测」这个服务的开关页
     * （[Settings.ACTION_ACCESSIBILITY_DETAILS_SETTINGS]），用户不用在长列表里自己找；
     * 打不开时退回无障碍总列表。
     */
    private fun openAccessibilitySettings() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                val component = ComponentName(this, ClipboardWatcherService::class.java)
                startActivity(
                    // 直达该无障碍服务的开关页（部分 ROM 未公开常量，用字面量 action）。
                    Intent("android.settings.ACCESSIBILITY_DETAILS_SETTINGS")
                        .putExtra(Intent.EXTRA_COMPONENT_NAME, component)
                )
                return
            } catch (_: Exception) {
                // 部分 ROM 不支持直达，落到总列表。
            }
        }
        try {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        } catch (e: Exception) {
            Toast.makeText(
                this,
                getString(R.string.accessibility_open_settings_failed, e.message),
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private fun clipboardModeLabel(mode: String): String = when (mode) {
        BackgroundClipboardReader.MODE_OFF -> getString(R.string.clipboard_mode_off_short)
        BackgroundClipboardReader.MODE_EVENT -> getString(R.string.clipboard_mode_event_short)
        BackgroundClipboardReader.MODE_FAST -> getString(R.string.clipboard_mode_fast_short)
        else -> getString(R.string.clipboard_mode_smart_short)
    }

    /**
     * 后台剪贴板同步的策略选择。
     *
     * 后台读剪贴板必须短暂持有焦点，这是 Android 10+ 的硬限制；差别只在于「多久抢一次」。
     * 「智能」按复制行为调频：读到新内容就勤读，内容一直没变就逐步放慢到 4 秒一次，
     * 而且灭屏、锁屏、放音/通话、App 在前台时完全不抢。
     */
    private fun showClipboardModeDialog() {
        val modes = arrayOf(
            BackgroundClipboardReader.MODE_EVENT,
            BackgroundClipboardReader.MODE_SMART,
            BackgroundClipboardReader.MODE_FAST,
            BackgroundClipboardReader.MODE_OFF
        )
        val labels = arrayOf(
            getString(R.string.clipboard_mode_event),
            getString(R.string.clipboard_mode_smart),
            getString(R.string.clipboard_mode_fast),
            getString(R.string.clipboard_mode_off)
        )
        val current = modes.indexOf(BackgroundClipboardReader.modeOf(this)).coerceAtLeast(0)
        AlertDialog.Builder(this)
            .setTitle(R.string.clipboard_mode_title)
            .setMessage(R.string.clipboard_mode_message)
            .setSingleChoiceItems(labels, current) { dialog, which ->
                prefs.edit()
                    .putString(BackgroundClipboardReader.PREF_MODE, modes[which])
                    .apply()
                dialog.dismiss()
                Toast.makeText(
                    this,
                    getString(R.string.clipboard_mode_changed, labels[which]),
                    Toast.LENGTH_SHORT
                ).show()
                // 让正在运行的服务立刻按新模式重新排期。
                requestClipboardSync()
                if (modes[which] != BackgroundClipboardReader.MODE_OFF) {
                    refreshPermissionBanner()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun confirmClearList() {
        AlertDialog.Builder(this)
            .setTitle(R.string.recent_clear_title)
            .setMessage(R.string.recent_clear_message)
            .setPositiveButton(R.string.recent_clear_confirm) { _, _ ->
                RecentFilesStore.clear()
                Toast.makeText(this, getString(R.string.recent_cleared), Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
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
     * 「安装未知应用」是否已授权（打开/安装收到的文件时需要）。
     * 这里只做判断，具体的提醒统一走 [refreshPermissionBanner]。
     */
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
    /**
     * 更新连接 / 断开切换按钮的文字与状态：未连接显示「连接」，已连接显示「断开」。
     * 样式统一为主题默认 Button 外观（见 activity_main.xml），不再用颜色区分状态。
     */
    private fun updateConnectButtonText(connected: Boolean) {
        this.connected = connected
        btnConnect.text = if (connected) getString(R.string.disconnect) else getString(R.string.connect)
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
            addAction(SyncService.ACTION_EXIT)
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
    private fun ensureNotificationPermission(force: Boolean = false) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        if (ContextCompat.checkSelfPermission(
                this, Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        if (notificationAsked && !force) return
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
    override fun onStart() {
        super.onStart()
        // 列表数据直接跟随 Store；Service 收到文件后无需广播/轮询即可实时刷新。
        RecentFilesStore.addListener(recentFilesListener)
    }

    override fun onStop() {
        RecentFilesStore.removeListener(recentFilesListener)
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        AppVisibility.uiVisible = true
        AppVisibility.clearPollingSuppression()
        registerSyncReceiver()
        updateConnectButtonText(prefs.getBoolean("connected", false))
        ensureNotificationPermission()
        // App 刚回到前台时直接读一次：用户可能刚在别的 App 里复制完，
        // 而那个复制回调在后台被系统拦截了。
        requestClipboardSync()
        // 优先尝试自愈（已一次性授权 WRITE_SECURE_SETTINGS 时自动把无障碍重新打开），
        // 其余缺失项照常走横幅 / 自动跳转。
        autoRestoreAccessibility()
        refreshPermissionBanner()
        maybeAutoJumpPermission()
    }

    override fun onPause() {
        // 先标记为后台，再注销广播；Service 会从下一次轮询开始接管。
        AppVisibility.uiVisible = false
        super.onPause()
        unregisterSyncReceiver()
    }

    /** 一条「未开启的权限」：名称 + 为什么需要/怎么开 + 跳转动作。 */
    private class MissingPermission(
        val title: String,
        val desc: String,
        val action: () -> Unit
    )

    /**
     * 汇总当前缺失的权限，每项自带「为什么需要」的说明与跳转动作：
     * - 无障碍「复制检测」：核心功能，关掉则「点复制即同步」失效；
     * - 悬浮窗：后台自动同步需要；
     * - 电池优化白名单：避免后台被限流（建议项）；
     * - 安装未知应用：打开/安装收到的文件；
     * - 通知：服务状态与同步按钮。
     */
    private fun collectMissingPermissions(): List<MissingPermission> {
        val list = ArrayList<MissingPermission>()
        if (!isAccessibilityServiceEnabled()) {
            list.add(
                MissingPermission(
                    getString(R.string.permission_item_accessibility),
                    getString(R.string.permission_item_accessibility_desc)
                ) { openAccessibilitySettings() }
            )
        }
        if (!Settings.canDrawOverlays(this) &&
            BackgroundClipboardReader.modeOf(this) != BackgroundClipboardReader.MODE_OFF
        ) {
            list.add(
                MissingPermission(
                    getString(R.string.permission_item_overlay),
                    getString(R.string.permission_item_overlay_desc)
                ) { openOverlaySettings() }
            )
        }
        if (!isIgnoringBatteryOptimization()) {
            list.add(
                MissingPermission(
                    getString(R.string.permission_item_battery),
                    getString(R.string.permission_item_battery_desc)
                ) { openBatteryOptimizationSettings() }
            )
        }
        if (!canRequestPackageInstalls()) {
            list.add(
                MissingPermission(
                    getString(R.string.permission_item_install),
                    getString(R.string.permission_item_install_desc)
                ) { openInstallUnknownSettings() }
            )
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(
                this, Manifest.permission.POST_NOTIFICATIONS
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            list.add(
                MissingPermission(
                    getString(R.string.permission_item_notification),
                    getString(R.string.permission_item_notification_desc)
                ) { ensureNotificationPermission(force = true) }
            )
        }
        return list
    }

    /**
     * 刷新顶部权限提醒条：有缺失项就显示（带数量），全部开启后隐藏。
     */
    private fun refreshPermissionBanner() {
        val missing = collectMissingPermissions()
        if (missing.isEmpty()) {
            permissionBanner.visibility = View.GONE
            return
        }
        permissionBanner.visibility = View.VISIBLE
        permissionBannerText.text = getString(R.string.permission_banner_count, missing.size)
    }

    /**
     * 自动跳转：回到前台时若仍有权限缺失，直接跳到第一项的设置页（不用用户自己找）。
     * 用 [lastAutoJumpedTitle] 防止死循环——同一项没开好就不重复跳，用户开好返回后
     * 会自动推进到下一项；全部开好后不再跳。
     */
    private fun maybeAutoJumpPermission() {
        val missing = collectMissingPermissions()
        if (missing.isEmpty()) {
            lastAutoJumpedTitle = null
            return
        }
        val first = missing.first()
        if (first.title == lastAutoJumpedTitle) return
        lastAutoJumpedTitle = first.title
        Toast.makeText(
            this,
            getString(R.string.permission_auto_jump, first.title),
            Toast.LENGTH_LONG
        ).show()
        first.action()
    }

    /**
     * 弹出未开启权限明细：每项一行，显示「① 权限名」+「为什么需要 / 在哪里开」，
     * 点击整行直接跳到对应系统设置页；返回后 onResume 会自动复查并刷新横幅。
     * 注意：标准 AlertDialog 的 setMessage 与 setItems 不能共存（列表会被吞掉），
     * 这里改用自建视图承载明细。
     */
    private fun showPermissionDialog() {
        val missing = collectMissingPermissions()
        if (missing.isEmpty()) {
            permissionBanner.visibility = View.GONE
            Toast.makeText(this, R.string.permission_all_granted, Toast.LENGTH_SHORT).show()
            return
        }
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(4), dp(20), dp(4))
        }
        root.addView(
            TextView(this).apply {
                text = getString(R.string.permission_dialog_message)
                textSize = 14f
                setTextColor(0xFF666666.toInt())
                setPadding(0, 0, 0, dp(4))
            }
        )

        val listLayout = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        missing.forEachIndexed { index, item ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, dp(12), 0, dp(12))
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    permissionDialog?.dismiss()
                    item.action()
                }
            }
            row.addView(
                TextView(this).apply {
                    text = getString(R.string.permission_item_numbered, index + 1, item.title)
                    textSize = 16f
                    setTypeface(typeface, Typeface.BOLD)
                }
            )
            row.addView(
                TextView(this).apply {
                    text = item.desc
                    textSize = 13f
                    setTextColor(0xFF888888.toInt())
                }
            )
            listLayout.addView(row)
        }
        root.addView(listLayout)

        permissionDialog = AlertDialog.Builder(this)
            .setTitle(R.string.permission_dialog_title)
            .setView(root)
            .setPositiveButton(R.string.permission_ok, null)
            .create()
        permissionDialog?.show()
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

/** 列表第二行：相对接收时间 + 文件大小。 */
private fun recentMetaText(context: Context, entry: RecentFilesStore.Entry): String {
    val parts = mutableListOf<String>()
    if (entry.receivedAt > 0L) {
        parts.add(
            DateUtils.getRelativeTimeSpanString(
                entry.receivedAt,
                System.currentTimeMillis(),
                DateUtils.MINUTE_IN_MILLIS
            ).toString()
        )
    } else {
        parts.add(context.getString(R.string.recent_time_unknown))
    }
    if (entry.size >= 0L) {
        parts.add(formatFileSize(entry.size))
    }
    return parts.joinToString(" · ")
}

private fun formatFileSize(bytes: Long): String {
    if (bytes < 1024L) return "$bytes B"
    val kb = bytes / 1024.0
    if (kb < 1024.0) return String.format(Locale.getDefault(), "%.1f KB", kb)
    val mb = kb / 1024.0
    if (mb < 1024.0) return String.format(Locale.getDefault(), "%.1f MB", mb)
    return String.format(Locale.getDefault(), "%.1f GB", mb / 1024.0)
}
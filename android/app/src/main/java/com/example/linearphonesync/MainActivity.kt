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
import android.widget.AbsListView
import android.widget.BaseAdapter
import android.widget.ListView
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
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

        /** 「最近收到的文件」懒加载每页渲染的条数；滑到底部再追加下一页。 */
        private const val RECENT_PAGE_SIZE = 10

        /** 「最近收到的文件」历史缓存上限，避免 prefs 无限增长。 */
        private const val MAX_RECENT_FILES = 100

        /** prefs 中「最近收到的文件」历史列表的 key（JSON 数组，最新一条在前）。 */
        private const val KEY_RECENT_HISTORY = "recent_files_history"

        /** PackageInstaller 会话安装结果的回调 action（PendingIntent -> MainActivity）。 */
        private const val ACTION_APK_INSTALL_RESULT =
            "com.example.linearphonesync.ACTION_APK_INSTALL_RESULT"

        private const val TAG = "MainActivity"
    }

    private lateinit var prefs: SharedPreferences

    private lateinit var etHost: EditText
    private lateinit var btnConnect: Button
    private lateinit var btnSendFile: Button
    /** 当前连接状态：驱动单一切换按钮显示「连接 / 断开」。 */
    private var connected = false
    private lateinit var btnDeleteOldFiles: Button
    private lateinit var lvRecentFiles: ListView
    private lateinit var tvEmpty: TextView
    private lateinit var recentAdapter: RecentFilesAdapter
    /** 「最近收到的文件」完整历史（最新在前），懒加载时按需取前 N 条渲染。 */
    private var allFiles = mutableListOf<RecentEntry>()
    /** 当前已渲染的行数（含提示行）。 */
    private var shownCount = 0
    /** true 时正在 flush() 中：notifyDataSetChanged 会同步触发 onScroll，此时应拦截其重入。 */
    private var flushing = false
    /** 单调递增的追加序列号，用于在日志中确定 appendNextPage 的真实调用顺序。 */
    private var appSeq = 0
    private var syncReceiver: BroadcastReceiver? = null
    private var notificationAsked = false
    /** 判断「是否今天」用的日期格式（yyyyMMdd，本地时区）；懒加载复用同一实例。 */
    private var dayFmt: SimpleDateFormat? = null

    /**
     * 「最近收到的文件」历史跟随 SharedPreferences 变更刷新：Service 在后台写入
     * last_file_name / recent_files_history 时，监听器在同一进程内必会收到回调，
     * 因此不再依赖每秒轮询。命中任一相关 key 时重新加载列表即可。
     */
    private val recentFilesPrefListener =
        SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == "last_file_name" || key == KEY_RECENT_HISTORY) {
                refreshRecentHistory()
            }
        }

    /** 「最近收到的文件」一条记录：name 用于显示/打开，uri/filepath 用于解析 URI。 */
    data class RecentEntry(
        val name: String,
        val mime: String,
        val uri: String?,
        val filepath: String?,
        val ts: Long
    )

    /** 懒加载适配器：内部维护已渲染的文件行，外部按需追加下一页（列表保持较短以适配外层 ScrollView）。 */
    private inner class RecentFilesAdapter : BaseAdapter() {
        // 列表行引用了 ?attr/colorPrimary、?attr/selectableItemBackground 等 AppCompat 主题
        // 属性；applicationContext 是无应用主题的 platform 基线主题，解析不到会抛
        // UnsupportedOperationException 导致首个文件行布局时整进程闪退。用已套 AppCompat
        // 主题的主界面上下文 inflate 即可正确解析。
        private val ctx = this@MainActivity
        private val rows = mutableListOf<RecentEntry>()
        private var timeFmt: SimpleDateFormat? = null

        fun clear() {
            rows.clear()
            notifyDataSetChanged()
        }

        /** 追加一条文件行：只改内存数据，不调用 notify（见 flush）。 */
        fun addFile(entry: RecentEntry) {
            rows.add(entry)
        }

        /**
         * 批量改动完成后统一通知一次。
         *
         * 之前每次 `addFile` 都立即 `notifyDataSetChanged()`：列表重排会同步触发滚动监听的
         * `onScroll`，而此时 `shownCount` 还在本页循环里未更新（仍是旧值），于是监听器判定「还有
         * 更多」再次调用追加方法，导致同一页被递归重复渲染。改为攒够一整页再只通知一次，重排前
         * shownCount 已是本页结束值，滚动监听不会被中途触发，从而避免重复行。
         */
        fun flush() {
            notifyDataSetChanged()
        }

        override fun getViewTypeCount(): Int = 1

        override fun getItemViewType(position: Int): Int = 0

        override fun getCount(): Int = rows.size

        override fun getItem(position: Int) = rows[position]

        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val view = LayoutInflater.from(ctx)
                .inflate(R.layout.item_recent_file, parent, false)
            val entry = rows[position]
            view.findViewById<TextView>(R.id.tvName).text = entry.name
            val meta = timeFormatted(entry.ts)
            val tvMeta = view.findViewById<TextView>(R.id.tvMeta)
            if (meta.isNotEmpty()) {
                tvMeta.visibility = View.VISIBLE
                tvMeta.text = meta
            } else {
                tvMeta.visibility = View.GONE
            }
            // 点击行打开文件：ListView 嵌套在外层 ScrollView 中时，ListView.setOnItemClickListener
            // 的点击经常无法触发（触摸被外层 ScrollView / 行本身拦截），因此直接给行视图本身
            // 设监听器来可靠地响应点击。
            view.setOnClickListener { openRecent(entry) }
            return view
        }

        private fun timeFormatted(ts: Long): String {
            if (ts <= 0L) return ""
            val fmt = timeFmt ?: SimpleDateFormat("MM-dd HH:mm").also { timeFmt = it }
            return try {
                fmt.format(java.util.Date(ts))
            } catch (_: Exception) {
                ""
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)

        etHost = findViewById(R.id.etHost)
        btnConnect = findViewById(R.id.btnConnect)
        btnSendFile = findViewById(R.id.btnSendFile)
        initRecentFilesList()
        etHost.setText(prefs.getString("host", ""))

        // 单一切换按钮：未连接时显示并点击「连接」，已连接时「断开」。
        connected = prefs.getBoolean("connected", false)
        btnConnect.setOnClickListener {
            if (connected) stopConnection() else startConnection()
        }
        btnSendFile.setOnClickListener { pickFile() }
        btnDeleteOldFiles = findViewById(R.id.btnDeleteOldFiles)
        btnDeleteOldFiles.setOnClickListener { confirmAndDeleteOldFiles() }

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

    // ------------------------------------------------------------------ 最近收到的文件
    /** 重新加载「最近收到的文件」历史并刷新列表：数据变化时从头重建（最新在前），展示第一页。 */
    private fun refreshRecentHistory() {
        if (!::lvRecentFiles.isInitialized) return
        val next = readRecentHistory()
        // 数据无变化且已非空时直接返回，避免重复刷新（Service 收到文件会连续写多个 key）。
        if (next == allFiles && recentAdapter.getCount() > 0) return
        allFiles = next
        // 临时调试：记录本次重建读取到的历史条数。
        Log.i(TAG, "RECENT reload count=${next.size}")
        // 每次内容变化都从头重建并展示第一页；用户下滑继续懒加载后续条目。
        loadFirstPage()
    }

    /** 清空列表并渲染第一页（最多 RECENT_PAGE_SIZE 条），超出部分下滑懒加载。 */
    private fun loadFirstPage() {
        recentAdapter.clear()
        shownCount = 0
        appendNextPage("LOAD")
    }

    /** 在已渲染内容后追加下一页，直到全部文件展示完毕。 */
    private fun appendNextPage(label: String = "load") {
        // 重入防护：flush() 的 notifyDataSetChanged 会同步触发 onScroll；此时若再次进入，
        // before/shownCount 已被本页逻辑改对，但 rows 还没加入本应追加的条目，导致同一页被重复渲染。
        // 在 flush 期间拦截即可避免行重复。
        if (flushing) return
        val seq = ++appSeq
        Log.i(TAG, "RECENT appendNextPage #$seq ENTRY label=$label getCountBefore=${recentAdapter.getCount()} shownCount=$shownCount")
        val before = shownCount
        val after = minOf(before + RECENT_PAGE_SIZE, allFiles.size)
        // 先把本行文件全部加入内存，最后只 flush 一次。这样每次通知前 shownCount 已是本页
        // 结束时的值，滚动监听不会被中途的 notifyDataSetChanged 重新触发。
        for (i in before until after) recentAdapter.addFile(allFiles[i])
        shownCount = after
        flushing = true
        recentAdapter.flush()
        flushing = false
        Log.i(TAG, "RECENT appendNextPage label=$label before=$before after=$after totalRows=${recentAdapter.getCount()} filesShown=$shownCount allFiles=${allFiles.size}")
    }

    /** 从 prefs 读取「最近收到的文件」历史（最新在前），解析失败时返回空列表。 */
    private fun readRecentHistory(): MutableList<RecentEntry> {
        val out = mutableListOf<RecentEntry>()
        try {
            val raw = prefs.getString(KEY_RECENT_HISTORY, null) ?: return out
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val name = o.optString("name", "")
                if (name.isEmpty()) continue
                out.add(
                    RecentEntry(
                        name = name,
                        mime = o.optString("mime", "*/*"),
                        uri = optStringOrNull(o, "uri"),
                        filepath = optStringOrNull(o, "filepath"),
                        ts = o.optLong("ts", 0L)
                    )
                )
            }
        } catch (_: Exception) {
            Log.w(TAG, "读取最近文件历史失败")
        }
        return out
    }

    private fun optStringOrNull(o: JSONObject, key: String): String? {
        val v = o.optString(key, "")
        return if (v.isEmpty()) null else v
    }

    /** 点击某条「最近收到的文件」时打开/安装该文件。 */
    private fun openRecent(e: RecentEntry) {
        val isApk = e.name.endsWith(".apk", ignoreCase = true)
        if (isApk && !canRequestPackageInstalls()) {
            Toast.makeText(
                this, getString(R.string.install_unknown_denied), Toast.LENGTH_LONG
            ).show()
            openInstallUnknownSettings()
            return
        }
        val uri = resolveRecentUri(e)
        // 临时调试：确认点击能走到「打开/安装」，并记录解析出的 URI（用于验证点击有效性）。
        Log.i(TAG, "OPEN name=${e.name} mime=${e.mime} resolvedUri=$uri")
        if (uri == null) {
            Toast.makeText(this, getString(R.string.no_app_for_file), Toast.LENGTH_SHORT).show()
            return
        }
        if (isApk) installApk(uri) else openWithViewer(uri, e.mime.ifEmpty { "*/*" })
    }

    // ------------------------------------------------------------------ 删除旧文件
    /** 「今天」之外（不同日历日）的文件视为待删除；用本地时区按天比较。ts<=0 视为非今天。 */
    private fun isSameDay(ts: Long): Boolean {
        if (ts <= 0L) return false
        val fmt = dayFmt ?: SimpleDateFormat("yyyyMMdd").also { dayFmt = it }
        val now = try { fmt.format(java.util.Date()) } catch (_: Exception) { "" }
        val then = try { fmt.format(java.util.Date(ts)) } catch (_: Exception) { "" }
        return now.isNotEmpty() && now == then
    }

    /** 删除一条「最近收到的文件」对应的物理文件：Android 10+ 用 MediaStore URI，否则按 filepath。 */
    private fun deleteEntryFile(e: RecentEntry): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val u = e.uri?.let { runCatching { Uri.parse(it) }.getOrNull() }
            if (u != null) {
                try {
                    MediaStoreSaver.delete(this, u)
                    return true
                } catch (_: Exception) {
                }
            }
        }
        val p = e.filepath?.trim()
        if (!p.isNullOrEmpty()) {
            try {
                val f = File(p)
                if (f.exists()) f.delete()
                return true
            } catch (_: Exception) {
            }
        }
        return false
    }

    /** 把「最近收到的文件」历史按当前顺序写回 prefs（最新在前），用于删除后落盘。 */
    private fun writeRecentHistory(entries: List<RecentEntry>) {
        try {
            val out = JSONArray()
            for (e in entries) {
                out.put(
                    JSONObject()
                        .put("name", e.name)
                        .put("mime", e.mime)
                        .put("uri", e.uri ?: "")
                        .put("filepath", e.filepath ?: "")
                        .put("ts", e.ts)
                )
            }
            prefs.edit().putString(KEY_RECENT_HISTORY, out.toString()).commit()
        } catch (e: Exception) {
            Log.w(TAG, "写回最近文件历史失败: ${e.message}")
        }
    }

    /** 弹确认框，删除「今天」之外的旧文件：先删物理文件、再剔除记录（保留今天收到的）。后台删盘不卡 UI。 */
    private fun confirmAndDeleteOldFiles() {
        val history = readRecentHistory()
        val deletable = history.filterNot { isSameDay(it.ts) }
        if (deletable.isEmpty()) {
            Toast.makeText(this, getString(R.string.delete_old_files_none), Toast.LENGTH_SHORT).show()
            return
        }
        val keep = history.filterNot { deletable.contains(it) }
        AlertDialog.Builder(this)
            .setTitle(R.string.delete_old_files_title)
            .setMessage(getString(R.string.delete_old_files_message, deletable.size))
            .setCancelable(true)
            .setPositiveButton(R.string.confirm_delete) { _, _ ->
                val toDelete = deletable.toList()
                Thread {
                    var deletedCount = 0
                    for (e in toDelete) if (deleteEntryFile(e)) deletedCount++
                    writeRecentHistory(keep)
                    runOnUiThread {
                        refreshRecentHistory()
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

    /** 解析「最近收到的文件」的 URI：优先用保存的 URI，再用 filepath 经 FileProvider，最后按文件名回查。 */
    private fun resolveRecentUri(e: RecentEntry): Uri? {
        e.uri?.let { stored ->
            runCatching { Uri.parse(stored) }.getOrNull()?.let { return it }
        }
        e.filepath?.let { path ->
            try {
                return FileProvider.getUriForFile(
                    this, "$packageName.fileprovider", File(path)
                )
            } catch (e: Exception) {
                Log.w(TAG, "FileProvider 生成 URI 失败: ${e.message}")
            }
        }
        // 老版本/异常情况下可能没有存 URI/filepath，按文件名去 Download/LinuxPhoneSync 里找。
        return findDownloadedFile(e.name)
    }

    /** 初始化「最近收到的文件」列表：绑定视图、适配器、空态与懒加载滚动监听。 */
    private fun initRecentFilesList() {
        lvRecentFiles = findViewById(R.id.lvRecentFiles)
        tvEmpty = findViewById(R.id.tvEmpty)
        recentAdapter = RecentFilesAdapter()
        lvRecentFiles.adapter = recentAdapter
        // 列表为空时显示占位提示（emptyView 需与 ListView 同父视图）。
        lvRecentFiles.emptyView = tvEmpty
        lvRecentFiles.setOnScrollListener(object : AbsListView.OnScrollListener {
            override fun onScrollStateChanged(view: AbsListView?, scrollState: Int) {}

            override fun onScroll(
                source: AbsListView?,
                firstVisibleItem: Int,
                visibleItemCount: Int,
                totalItemCount: Int
            ) {
                // 滚动到接近底部时懒加载下一页：每次追加 RECENT_PAGE_SIZE 条。
                if (firstVisibleItem + visibleItemCount >= totalItemCount - 1 && shownCount < allFiles.size) {
                    appendNextPage("SCROLL")
                } else {
                    Log.i(TAG, "RECENT scroll-guard skip firstVis=$firstVisibleItem vis=$visibleItemCount total=$totalItemCount shownCount=$shownCount size=${allFiles.size}")
                }
            }
        })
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
                    SyncService.ACTION_FILE_RECEIVED -> {
                        // 前台正在显示时，收到文件后实时更新「最近收到的文件」列表。
                        refreshRecentHistory()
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
        // 前台时也监听 prefs：Service 收到文件后写入记录会立即反映到列表。
        prefs.registerOnSharedPreferenceChangeListener(recentFilesPrefListener)
        updateConnectButtonText(prefs.getBoolean("connected", false))
        refreshRecentHistory()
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
        prefs.unregisterOnSharedPreferenceChangeListener(recentFilesPrefListener)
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
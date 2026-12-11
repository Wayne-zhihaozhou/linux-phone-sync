package com.example.linearphonesync

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import java.util.concurrent.CopyOnWriteArraySet

/**
 * 「最近收到的文件」的唯一数据源。
 *
 * 之前由 SyncService 与 MainActivity 各自读写 SharedPreferences 里的 JSON 数组：
 *  - 两边都是「读出整份数组 -> 改一条 -> 写回」，Service 收到新文件与用户删除旧记录
 *    并发时会互相覆盖，导致刚收到的文件从历史里消失；
 *  - 数据变化靠 prefs 监听 + 广播两套路径通知 UI，容易重复刷新、把用户正在浏览的
 *    列表重置回第一页；
 *  - SharedPreferences 只适合存简单键值，存整份 JSON 后每次都要全量解析。
 *
 * 现在改为进程内单例 + 独立 JSON 文件：
 *  - 所有增删改都在同一把锁内完成，并原子替换文件，不会丢更新；
 *  - 文件损坏时自动备份，并尝试从旧版 SharedPreferences 迁移；
 *  - 监听器只发一条通知，Activity 在 onStart/onStop 注册/注销；
 *  - 最多保留 [MAX_ENTRIES] 条，避免文件无限增长。
 */
object RecentFilesStore {

    private const val TAG = "RecentFilesStore"

    private const val STORE_FILE = "recent_received_files.json"
    private const val STORE_VERSION = 1
    private const val MAX_ENTRIES = 500

    private const val PREFS_NAME = "settings"
    private const val LEGACY_HISTORY_KEY = "recent_files_history"

    /** 一条已接收文件记录。id 稳定标识列表项，删除/更新都按它来。 */
    data class Entry(
        val id: String,
        val name: String,
        val mime: String,
        /** 文件大小；旧版本记录没有该字段时为 -1。 */
        val size: Long,
        /** Android 10+ 的 MediaStore content:// URI。 */
        val uri: String?,
        /** Android 9- 或回退到 App 目录时的普通文件路径。 */
        val filepath: String?,
        /** 给用户看的保存位置，如 Download/LinuxPhoneSync/photo.jpg。 */
        val displayPath: String,
        val receivedAt: Long
    )

    /** 数据变化回调；始终在主线程触发。 */
    fun interface Listener {
        fun onFilesChanged(files: List<Entry>)
    }

    private val lock = Any()
    private val listeners = CopyOnWriteArraySet<Listener>()
    private val mainHandler: Handler by lazy { Handler(Looper.getMainLooper()) }

    @Volatile private var appContext: Context? = null
    @Volatile private var loaded = false
    private val entries = mutableListOf<Entry>()

    /** 在 Application/Service/Activity 启动时调用；重复调用安全。 */
    fun init(context: Context) {
        val ctx = context.applicationContext
        synchronized(lock) {
            if (appContext == null) appContext = ctx
            if (!loaded) loadLocked(ctx)
        }
    }

    /** 创建一条新记录，自动生成 id 与接收时间。 */
    fun createEntry(
        name: String,
        mime: String,
        size: Long,
        uri: String?,
        filepath: String?,
        displayPath: String
    ): Entry {
        return Entry(
            id = UUID.randomUUID().toString(),
            name = name,
            mime = mime.ifBlank { "*/*" },
            size = size,
            uri = uri?.takeIf { it.isNotBlank() },
            filepath = filepath?.takeIf { it.isNotBlank() },
            displayPath = displayPath,
            receivedAt = System.currentTimeMillis()
        )
    }

    /** 当前完整列表（最新在前）的快照。 */
    fun snapshot(): List<Entry> {
        ensureLoaded()
        synchronized(lock) {
            return entries.toList()
        }
    }

    /** 追加一条记录。相同 URI/路径的旧记录会被替换，避免同一次接收出现两行。 */
    fun add(entry: Entry) {
        ensureLoaded()
        synchronized(lock) {
            val identity = identityOf(entry)
            if (identity != null) {
                entries.removeAll { identityOf(it) == identity }
            }
            entries.removeAll { it.id == entry.id }
            entries.add(0, entry)
            while (entries.size > MAX_ENTRIES) {
                entries.removeAt(entries.size - 1)
            }
            persistLocked()
        }
        notifyListeners()
    }

    /** 按 id 删除一条记录，返回是否真的删除了。 */
    fun remove(id: String): Boolean {
        ensureLoaded()
        val removed = synchronized(lock) {
            val changed = entries.removeAll { it.id == id }
            if (changed) persistLocked()
            changed
        }
        if (removed) notifyListeners()
        return removed
    }

    /** 批量删除记录，返回删除条数。用于「删除旧文件」这类操作。 */
    fun removeIds(ids: Collection<String>): Int {
        if (ids.isEmpty()) return 0
        ensureLoaded()
        val target = ids.toHashSet()
        val removed = synchronized(lock) {
            val before = entries.size
            entries.removeAll { it.id in target }
            val count = before - entries.size
            if (count > 0) persistLocked()
            count
        }
        if (removed > 0) notifyListeners()
        return removed
    }

    /** 清空列表记录（不删除文件）。 */
    fun clear() {
        ensureLoaded()
        val changed = synchronized(lock) {
            if (entries.isEmpty()) {
                false
            } else {
                entries.clear()
                persistLocked()
                true
            }
        }
        if (changed) notifyListeners()
    }

    fun addListener(listener: Listener) {
        ensureLoaded()
        listeners.add(listener)
        if (listeners.contains(listener)) {
            mainHandler.post {
                if (listeners.contains(listener)) {
                    listener.onFilesChanged(snapshot())
                }
            }
        }
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
    }

    // ------------------------------------------------------------------ 持久化

    private fun ensureLoaded() {
        if (loaded) return
        val ctx = appContext
            ?: throw IllegalStateException("RecentFilesStore.init() 尚未调用")
        synchronized(lock) {
            if (!loaded) loadLocked(ctx)
        }
    }

    private fun loadLocked(ctx: Context) {
        if (loaded) return
        val file = storeFile(ctx)
        var fromDisk: List<Entry>? = null

        if (file.exists()) {
            fromDisk = readFile(file)
            if (fromDisk == null) {
                backupCorrupt(file)
            }
        }

        if (fromDisk != null) {
            entries.clear()
            entries.addAll(normalize(fromDisk))
            // 新存储已是权威数据源，旧 key 不再需要。
            clearLegacyPrefs(ctx)
        } else {
            // 首次启动/旧版本升级/文件损坏：尝试从旧 SharedPreferences 迁移。
            val migrated = normalize(migrateLegacy(ctx))
            entries.clear()
            entries.addAll(migrated)
            // 只有成功落盘后才清理旧 key，避免写盘失败时把唯一副本也删掉。
            if (writeLocked(file, migrated)) {
                clearLegacyPrefs(ctx)
            }
        }
        loaded = true
    }

    private fun storeFile(ctx: Context): File = File(ctx.filesDir, STORE_FILE)

    private fun readFile(file: File): List<Entry>? {
        return try {
            val raw = file.readText(Charsets.UTF_8)
            if (raw.isBlank()) return emptyList()
            val root = JSONObject(raw)
            val array = root.optJSONArray("files") ?: return null
            val out = ArrayList<Entry>(array.length())
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                val name = obj.optString("name", "").trim()
                if (name.isEmpty()) continue
                val filepath = obj.optString("filepath", "").takeIf { it.isNotBlank() }
                val uri = obj.optString("uri", "").takeIf { it.isNotBlank() }
                out.add(
                    Entry(
                        id = obj.optString("id", "").ifBlank { UUID.randomUUID().toString() },
                        name = name,
                        mime = obj.optString("mime", "*/*").ifBlank { "*/*" },
                        size = if (obj.has("size")) obj.optLong("size", -1L) else -1L,
                        uri = uri,
                        filepath = filepath,
                        displayPath = obj.optString("displayPath", "").ifBlank {
                            filepath ?: "Download/LinuxPhoneSync/$name"
                        },
                        receivedAt = obj.optLong(
                            "receivedAt",
                            obj.optLong("ts", 0L)
                        )
                    )
                )
            }
            out
        } catch (e: Exception) {
            Log.w(TAG, "读取最近文件记录失败: ${e.message}")
            null
        }
    }

    private fun migrateLegacy(ctx: Context): List<Entry> {
        val prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val out = mutableListOf<Entry>()

        val raw = prefs.getString(LEGACY_HISTORY_KEY, null)
        if (!raw.isNullOrBlank()) {
            try {
                val array = JSONArray(raw)
                for (i in 0 until array.length()) {
                    val obj = array.optJSONObject(i) ?: continue
                    val name = obj.optString("name", "").trim()
                    if (name.isEmpty()) continue
                    val filepath = obj.optString("filepath", "").takeIf { it.isNotBlank() }
                    val uri = obj.optString("uri", "").takeIf { it.isNotBlank() }
                    out.add(
                        Entry(
                            id = UUID.randomUUID().toString(),
                            name = name,
                            mime = obj.optString("mime", "*/*").ifBlank { "*/*" },
                            size = -1L,
                            uri = uri,
                            filepath = filepath,
                            displayPath = filepath ?: "Download/LinuxPhoneSync/$name",
                            receivedAt = obj.optLong("ts", 0L)
                        )
                    )
                }
            } catch (e: Exception) {
                Log.w(TAG, "迁移旧版最近文件历史失败: ${e.message}")
            }
        }

        // 更老版本只保存了单条 last_file_*；历史为空时也迁移它。
        if (out.isEmpty()) {
            val name = prefs.getString("last_file_name", null)?.trim().orEmpty()
            if (name.isNotEmpty()) {
                val filepath = prefs.getString("last_file_filepath", null)?.takeIf { it.isNotBlank() }
                val uri = prefs.getString("last_file_uri", null)?.takeIf { it.isNotBlank() }
                val displayPath = prefs.getString("last_file_path", null)?.takeIf { it.isNotBlank() }
                    ?: filepath
                    ?: "Download/LinuxPhoneSync/$name"
                val fileTime = filepath?.let {
                    runCatching { File(it).lastModified() }.getOrDefault(0L)
                } ?: 0L
                out.add(
                    Entry(
                        id = UUID.randomUUID().toString(),
                        name = name,
                        mime = prefs.getString("last_file_mime", "*/*") ?: "*/*",
                        size = -1L,
                        uri = uri,
                        filepath = filepath,
                        displayPath = displayPath,
                        receivedAt = fileTime
                    )
                )
            }
        }
        return out
    }

    private fun clearLegacyPrefs(ctx: Context) {
        val prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val keys = listOf(
            LEGACY_HISTORY_KEY,
            "last_file_name",
            "last_file_path",
            "last_file_mime",
            "last_file_uri",
            "last_file_filepath"
        )
        if (keys.any { prefs.contains(it) }) {
            prefs.edit().apply {
                keys.forEach { remove(it) }
            }.apply()
        }
    }

    /** 按接收时间倒序，并按 URI/路径去重，限制最大条数。 */
    private fun normalize(input: List<Entry>): List<Entry> {
        val seen = HashSet<String>()
        val out = ArrayList<Entry>(input.size)
        for (entry in input.sortedByDescending { it.receivedAt }) {
            val identity = identityOf(entry)
            if (identity != null && !seen.add(identity)) continue
            out.add(entry)
            if (out.size >= MAX_ENTRIES) break
        }
        return out
    }

    private fun identityOf(entry: Entry): String? {
        entry.uri?.takeIf { it.isNotBlank() }?.let { return "uri:$it" }
        entry.filepath?.takeIf { it.isNotBlank() }?.let { return "path:$it" }
        return null
    }

    private fun persistLocked() {
        val ctx = appContext ?: return
        writeLocked(storeFile(ctx), entries)
    }

    /** 写临时文件后原子替换，避免进程被杀时留下半份 JSON。 */
    private fun writeLocked(file: File, list: List<Entry>): Boolean {
        return try {
            val root = JSONObject()
                .put("version", STORE_VERSION)
                .put(
                    "files",
                    JSONArray().apply {
                        for (entry in list) put(entryToJson(entry))
                    }
                )
            val tmp = File(file.parentFile, "${file.name}.tmp")
            FileOutputStream(tmp).use { out ->
                out.write(root.toString().toByteArray(Charsets.UTF_8))
                out.flush()
                out.fd.sync()
            }
            var renamed = tmp.renameTo(file)
            if (!renamed) {
                // 个别文件系统不允许 rename 覆盖已有文件。
                if (file.exists() && !file.delete()) {
                    Log.w(TAG, "无法删除旧记录文件，尝试直接覆盖")
                }
                renamed = tmp.renameTo(file)
            }
            if (!renamed) {
                tmp.copyTo(file, overwrite = true)
                tmp.delete()
            }
            true
        } catch (e: Exception) {
            Log.w(TAG, "保存最近文件记录失败: ${e.message}")
            false
        }
    }

    private fun entryToJson(entry: Entry): JSONObject {
        return JSONObject()
            .put("id", entry.id)
            .put("name", entry.name)
            .put("mime", entry.mime)
            .put("size", entry.size)
            .put("uri", entry.uri ?: "")
            .put("filepath", entry.filepath ?: "")
            .put("displayPath", entry.displayPath)
            .put("receivedAt", entry.receivedAt)
    }

    private fun backupCorrupt(file: File) {
        try {
            val backup = File(file.parentFile, "${file.name}.corrupt-${System.currentTimeMillis()}")
            if (file.renameTo(backup)) {
                Log.w(TAG, "最近文件记录损坏，已备份为 ${backup.name}")
            } else {
                file.delete()
                Log.w(TAG, "最近文件记录损坏且无法备份，已删除")
            }
        } catch (e: Exception) {
            Log.w(TAG, "备份损坏记录失败: ${e.message}")
        }
    }

    private fun notifyListeners() {
        if (listeners.isEmpty()) return
        val current = synchronized(lock) { entries.toList() }
        mainHandler.post {
            for (listener in listeners) {
                // 监听器可能在 post 之后被 onStop 注销；此时不再回调。
                if (listeners.contains(listener)) {
                    listener.onFilesChanged(current)
                }
            }
        }
    }
}

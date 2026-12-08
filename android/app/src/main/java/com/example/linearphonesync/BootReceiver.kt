package com.example.linearphonesync

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.ContextCompat

/**
 * 开机后如果用户上次主动连接过，就尝试恢复前台服务。
 * 部分厂商系统会限制开机自启；失败时用户手动打开 App 即可。
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
        if (!prefs.getBoolean("want_connected", false)) return
        val host = prefs.getString("host", "").orEmpty()
        if (host.isBlank()) return
        try {
            ContextCompat.startForegroundService(
                context,
                Intent(context, SyncService::class.java)
                    .setAction(SyncService.ACTION_CONNECT)
            )
        } catch (e: Exception) {
            Log.w("BootReceiver", "开机启动同步服务失败: ${e.message}")
        }
    }
}

package com.example.linearphonesync

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
import androidx.appcompat.app.AppCompatActivity

/**
 * 后台读剪贴板的浮层 Activity（镜像 KDE Connect 的 ClipboardFloatingActivity）。
 *
 * 原理：App 退到系统界面之后，只有拿到「前台输入焦点」的进程才能读取系统剪贴板。
 * 这里从 Service 顶起一个透明、不可交互的 Activity，等它冒到最上层、系统把焦点切给
 * 它那一刻（onWindowFocusChanged(hasFocus=true)）立刻读一次剪贴板并交给 SyncService，
 * 然后立即 finish()。全程不挂常驻 overlay 窗口，所以不会触发「正在其他应用上方显示」。
 */
class ClipboardOverlayActivity : AppCompatActivity() {

    private var finished = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 无黑边、不透传模态事件给底层：和底层 App 互不打扰。
        val wlp = window.attributes
        wlp.dimAmount = 0f
        wlp.flags = WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
        window.attributes = wlp
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (finished || !hasFocus) return
        finished = true
        // 此刻能确定：本进程是前台有焦点的 App，系统剪贴板可读。
        val text = readClipboard()
        if (!text.isNullOrEmpty()) {
            SyncService.onOverlayClipboard(text)
        } else {
            com.example.linearphonesync.SyncService.logOverlay("浮层 Activity 拿到焦点但剪贴板仍不可读")
        }
        finish()
    }

    private fun readClipboard(): String? {
        return try {
            val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
            val clip = cm.primaryClip ?: return null
            val item = clip.getItemAt(0) ?: return null
            item.coerceToText(this)?.toString()?.takeIf { it.isNotEmpty() }
        } catch (_: Exception) {
            null
        }
    }

    companion object {
        const val KEY_SHOW_TOAST = "SHOW_TOAST"

        /**
         * 从后台启动浮层 Activity。返回是否成功发起启动（冒不冒头取决于系统/机型）。
         */
        @JvmStatic
        fun launch(context: Context, showToast: Boolean): Boolean {
            return try {
                val intent = Intent(context.applicationContext, ClipboardOverlayActivity::class.java).apply {
                    putExtra(KEY_SHOW_TOAST, showToast)
                    // 从后台把单个新任务顶到最上层。
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
                }
                context.startActivity(intent)
                true
            } catch (e: Exception) {
                SyncService.logOverlay("启动浮层 Activity 失败: ${e.message}")
                false
            }
        }
    }
}

package com.example.linearphonesync

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream

/** 一个正在写入的接收文件：可能是 MediaStore URI，也可能是普通 File。 */
data class OpenedFile(
    val stream: OutputStream,
    val uri: Uri?,
    val file: File?,
    val displayPath: String
)

/**
 * 保存手机收到的文件。
 *  - Android 10+：MediaStore 写入公共 Download/LinuxPhoneSync，无需存储权限；
 *  - Android 9-：有 WRITE_EXTERNAL_STORAGE 时写公共目录，否则退到 App 专属目录。
 */
object StorageHelper {

    fun openIncoming(
        context: Context,
        name: String,
        mime: String,
        legacyPublicWrite: Boolean
    ): OpenedFile {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaStoreSaver.open(context, name, mime)
        } else {
            openLegacy(context, name, legacyPublicWrite)
        }
    }

    fun finish(context: Context, opened: OpenedFile) {
        if (opened.uri != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaStoreSaver.finish(context, opened.uri)
        }
    }

    fun delete(context: Context, opened: OpenedFile) {
        if (opened.uri != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaStoreSaver.delete(context, opened.uri)
        }
        try {
            opened.file?.delete()
        } catch (_: Exception) {
        }
    }

    private fun openLegacy(context: Context, name: String, publicWrite: Boolean): OpenedFile {
        val fallbackBase = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
            ?: context.filesDir
        var base = fallbackBase
        if (publicWrite) {
            val public = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            if (public != null && (public.exists() || public.mkdirs()) && public.canWrite()) {
                base = public
            }
        }
        var dir = File(base, "LinuxPhoneSync")
        if (!dir.exists() && !dir.mkdirs()) {
            dir = File(fallbackBase, "LinuxPhoneSync")
            if (!dir.exists() && !dir.mkdirs()) {
                throw IOException("无法创建下载目录: ${dir.absolutePath}")
            }
        }
        val file = uniqueFile(dir, name)
        return OpenedFile(FileOutputStream(file), null, file, file.absolutePath)
    }

    private fun uniqueFile(dir: File, name: String): File {
        var candidate = File(dir, name)
        if (!candidate.exists()) return candidate
        val dot = name.lastIndexOf('.')
        val base = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        var i = 1
        while (candidate.exists()) {
            candidate = File(dir, "$base ($i)$ext")
            i++
        }
        return candidate
    }
}

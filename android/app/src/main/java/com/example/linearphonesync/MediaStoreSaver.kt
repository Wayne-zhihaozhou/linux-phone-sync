package com.example.linearphonesync

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import androidx.annotation.RequiresApi
import java.io.IOException

/**
 * Android 10+ 的 MediaStore 写入实现。
 *
 * 单独放在一个类里，只有系统版本 >= Q 时才会被调用/加载，
 * 避免低版本设备在类校验阶段去解析 MediaStore.Downloads（API 29 才存在）。
 */
@RequiresApi(29)
object MediaStoreSaver {

    fun open(context: Context, name: String, mime: String): OpenedFile {
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, mime)
            put(
                MediaStore.Downloads.RELATIVE_PATH,
                Environment.DIRECTORY_DOWNLOADS + "/LinuxPhoneSync"
            )
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("MediaStore 插入失败")
        val stream = try {
            resolver.openOutputStream(uri)
        } catch (e: Exception) {
            try {
                resolver.delete(uri, null, null)
            } catch (_: Exception) {
            }
            throw e
        } ?: run {
            try {
                resolver.delete(uri, null, null)
            } catch (_: Exception) {
            }
            throw IOException("无法打开 MediaStore 输出流")
        }
        return OpenedFile(
            stream = stream,
            uri = uri,
            file = null,
            displayPath = "Download/LinuxPhoneSync/$name"
        )
    }

    fun finish(context: Context, uri: Uri) {
        val values = ContentValues().apply {
            put(MediaStore.Downloads.IS_PENDING, 0)
        }
        context.contentResolver.update(uri, values, null, null)
    }

    fun delete(context: Context, uri: Uri) {
        try {
            context.contentResolver.delete(uri, null, null)
        } catch (_: Exception) {
        }
    }
}

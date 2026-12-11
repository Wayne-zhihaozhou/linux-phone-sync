package com.example.linearphonesync

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import androidx.annotation.RequiresApi

/**
 * Android 10+ 才存在的 MediaStore.Downloads 查询。
 *
 * 单独放在一个类里，低版本设备不会在类校验阶段去解析 MediaStore.Downloads。
 */
@RequiresApi(29)
object DownloadsLookup {

    /** 在公共下载目录 Download/LinuxPhoneSync 里按文件名找文件，返回 content:// URI。 */
    fun findByName(context: Context, name: String): Uri? {
        val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
        val projection = arrayOf(MediaStore.Downloads._ID)
        val selection =
            "${MediaStore.Downloads.DISPLAY_NAME} = ? AND " +
                "${MediaStore.Downloads.RELATIVE_PATH} LIKE ?"
        return context.contentResolver.query(
            collection,
            projection,
            selection,
            arrayOf(name, "Download/LinuxPhoneSync%"),
            null
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                ContentUris.withAppendedId(collection, cursor.getLong(0))
            } else {
                null
            }
        }
    }
}

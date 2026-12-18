package com.deniz.edahealthbridge

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.provider.MediaStore
import org.json.JSONObject

class SnapshotExporter(private val context: Context) {
    fun write(snapshot: JSONObject): String {
        require(Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            "Android 10 یا جدیدتر برای ذخیرهٔ امن فایل لازم است."
        }
        val resolver = context.contentResolver
        val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
        val relativePath = "Download/EDA"
        val projection = arrayOf(MediaStore.MediaColumns._ID)
        val selection = "${MediaStore.MediaColumns.DISPLAY_NAME}=? AND ${MediaStore.MediaColumns.RELATIVE_PATH}=?"
        val args = arrayOf("health_snapshot.json", relativePath + "/")
        val existing = resolver.query(collection, projection, selection, args, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getLong(0) else null
        }
        val uri = existing?.let { android.content.ContentUris.withAppendedId(collection, it) } ?: resolver.insert(
            collection,
            ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, "health_snapshot.json")
                put(MediaStore.MediaColumns.MIME_TYPE, "application/json")
                put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
            }
        ) ?: error("ساخت فایل خروجی ناموفق بود")
        resolver.openOutputStream(uri, "wt")?.bufferedWriter(Charsets.UTF_8)?.use {
            it.write(snapshot.toString(2))
            it.newLine()
        } ?: error("نوشتن فایل خروجی ناموفق بود")
        return "/storage/emulated/0/Download/EDA/health_snapshot.json"
    }
}

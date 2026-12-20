package com.example.myai.data

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 把聊天里的图片/视频下载到公共目录 `Download/myai/tpsp`（tpsp=图片视频）。
 * 分区存储（targetSdk 37）：
 *  - API 29+：走 `MediaStore.Downloads`，`RELATIVE_PATH="Download/myai/tpsp"`，免权限、目录自动创建。
 *  - API 26~28：直接写公共 Downloads/myai/tpsp（需 WRITE_EXTERNAL_STORAGE，清单 maxSdkVersion=28）。
 * 命名由调用方给出（约定为时间戳名）；若同名已存在则追加 (1)(2)… 序号，绝不覆盖既有文件。
 */
object DownloadSaver {
    private const val TAG = "MyAI"
    private val REL_BASE = Environment.DIRECTORY_DOWNLOADS + "/myai"   // "Download/myai"

    /** 子目录：图片/视频用默认 tpsp，对话产物导出用 files。 */
    private fun relDir(subDir: String) = "$REL_BASE/${subDir.ifBlank { "tpsp" }}"

    /** 生成时间戳文件名：前缀_yyyyMMdd_HHmmss.ext。 */
    fun timestampName(prefix: String, ext: String): String {
        val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val cleanExt = ext.lowercase().removePrefix(".").ifBlank { "dat" }
        return "${prefix}_$ts.$cleanExt"
    }

    /** 写一份媒体到 Download/myai/<subDir>/<name>（subDir 默认 tpsp）。在 IO 线程或主线程调用均可。成功返回 true。 */
    fun save(context: Context, name: String, mime: String, bytes: ByteArray, subDir: String = "tpsp"): Boolean = try {
        if (bytes.isEmpty()) false
        else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) saveViaMediaStore(context, name, mime, bytes, relDir(subDir))
        else saveLegacyPublic(name, bytes, relDir(subDir))
    } catch (e: Throwable) {
        Log.d(TAG, "download save failed: ${e.message}")
        false
    }

    private fun saveViaMediaStore(context: Context, name: String, mime: String, bytes: ByteArray, rel: String): Boolean {
        val cr = context.contentResolver
        val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
        val nameCol = MediaStore.MediaColumns.DISPLAY_NAME
        val relCol = MediaStore.MediaColumns.RELATIVE_PATH
        val finalName = uniqueName(cr, collection, name, rel)
        val uri = cr.insert(collection, ContentValues().apply {
            put(nameCol, finalName)
            put(relCol, rel)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }) ?: return false
        cr.openOutputStream(uri, "wt")?.use { it.write(bytes) } ?: return false
        cr.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        return true
    }

    /** 检查同目录是否已有同名文件，有则用 name(1).ext、name(2).ext… 直到唯一。 */
    private fun uniqueName(cr: android.content.ContentResolver, collection: Uri, base: String, rel: String): String {
        val nameCol = MediaStore.MediaColumns.DISPLAY_NAME
        val relCol = MediaStore.MediaColumns.RELATIVE_PATH
        var candidate = base
        var i = 1
        while (runCatching {
                cr.query(collection, arrayOf(MediaStore.MediaColumns._ID),
                    "$nameCol = ? AND $relCol = ?", arrayOf(candidate, "$rel/"), null)
                    ?.use { it.count > 0 } ?: false
            }.getOrDefault(false)) {
            candidate = suffix(base, i)
            i++
            if (i > 50) break
        }
        return candidate
    }

    private fun suffix(base: String, n: Int): String {
        val dot = base.lastIndexOf('.')
        return if (dot > 0) "${base.substring(0, dot)}($n)${base.substring(dot)}" else "$base($n)"
    }

    @Suppress("DEPRECATION")
    private fun saveLegacyPublic(base: String, bytes: ByteArray, rel: String): Boolean {
        val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), rel.removePrefix("Download/"))
        if (!dir.exists() && !dir.mkdirs()) return false
        var name = base
        var i = 1
        var target = File(dir, name)
        while (target.exists()) {
            name = suffix(base, i); i++
            target = File(dir, name)
            if (i > 50) break
        }
        target.writeBytes(bytes)
        return true
    }
}

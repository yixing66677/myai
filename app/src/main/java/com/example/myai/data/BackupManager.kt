package com.example.myai.data

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 备份：把应用私有目录里的核心 JSON 打包成 zip。
 *  - 手动导出：调用方拿到 [buildZip] 的字节，经 SAF 写到用户选的位置。
 *  - 自动备份：[writeAutoBackup] → `Download/myai/myai_auto_backup.zip`，只保留一份、每次覆盖。
 *  - 立即备份：[writeManualBackup] → `Download/myai/myai_manual_backup.zip`，只保留一份、每次覆盖。
 *    两个名字不同，互不覆盖。
 *
 * 公共目录写入策略（targetSdk 37，分区存储）：
 *  - API 29+：走 `MediaStore.Downloads`，`RELATIVE_PATH="Download/myai"`，**免权限**、目录自动创建；
 *    同名文件先查后更新（openOutputStream "wt" 截断覆盖），保证只有一份。
 *  - API 26~28：直接写公共 Downloads/myai 文件（需 WRITE_EXTERNAL_STORAGE，清单里 maxSdkVersion=28）。
 */
object BackupManager {

    private const val TAG = "MyAI"
    private val BUCKET = Environment.DIRECTORY_DOWNLOADS + "/myai"   // "Download/myai"
    private const val AUTO_NAME = "myai_auto_backup.zip"
    private const val MANUAL_NAME = "myai_manual_backup.zip"
    private val BACKUP_FILES = listOf("model_list.json", "config.json", "sessions.json", "mcp_servers.json")

    /** 节流窗口：启动/退后台触发时，距上次成功不足此值则跳过。 */
    const val THROTTLE_MS = 10 * 60 * 1000L

    /** 把 filesDir 下的核心 JSON 打成一个 zip 字节（缺失文件跳过）。 */
    fun buildZip(filesDir: File): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zos ->
            for (name in BACKUP_FILES) {
                val f = File(filesDir, name)
                if (f.exists()) {
                    zos.putNextEntry(ZipEntry(name))
                    zos.write(f.readBytes())
                    zos.closeEntry()
                }
            }
        }
        return out.toByteArray()
    }

    /** 写/覆盖自动备份到 Download/myai/<AUTO_NAME>。在 IO 线程调用。成功返回 true。 */
    fun writeAutoBackup(context: Context): Boolean = write(context, AUTO_NAME)

    /** 写/覆盖立即备份到 Download/myai/<MANUAL_NAME>（与自动备份分开一个文件）。在 IO 线程调用。 */
    fun writeManualBackup(context: Context): Boolean = write(context, MANUAL_NAME)

    private fun write(context: Context, fileName: String): Boolean = try {
        val bytes = buildZip(context.filesDir)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) writeViaMediaStore(context, bytes, fileName)
        else writeLegacyPublic(bytes, fileName)
    } catch (e: Throwable) {
        Log.d(TAG, "backup failed ($fileName): ${e.message}")
        false
    }

    private fun findUri(context: Context, fileName: String): Uri? {
        val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
        return try {
            context.contentResolver.query(
                collection,
                arrayOf(MediaStore.MediaColumns._ID),
                "${MediaStore.MediaColumns.DISPLAY_NAME} = ? AND ${MediaStore.MediaColumns.RELATIVE_PATH} = ?",
                arrayOf(fileName, "$BUCKET/"),
                "${MediaStore.MediaColumns.DATE_MODIFIED} DESC"
            )?.use { c -> if (c.moveToFirst()) Uri.withAppendedPath(collection, c.getLong(0).toString()) else null }
        } catch (_: Throwable) {
            null
        }
    }

    private fun writeViaMediaStore(context: Context, bytes: ByteArray, fileName: String): Boolean {
        val cr = context.contentResolver
        val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
        val nameCol = MediaStore.MediaColumns.DISPLAY_NAME
        val relCol = MediaStore.MediaColumns.RELATIVE_PATH
        // 先找同名同目录的已有行（保证只覆盖一份，不产生 (1)(2) 副本）。
        val existing = findUri(context, fileName)

        val uri = existing ?: cr.insert(collection, ContentValues().apply {
            put(nameCol, fileName)
            put(relCol, BUCKET)
            put(MediaStore.MediaColumns.MIME_TYPE, "application/zip")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }) ?: return false

        cr.openOutputStream(uri, "wt")?.use { it.write(bytes) } ?: return false
        if (existing == null) cr.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        return true
    }

    @Suppress("DEPRECATION")
    private fun writeLegacyPublic(bytes: ByteArray, fileName: String): Boolean {
        val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "myai")
        if (!dir.exists() && !dir.mkdirs()) return false
        File(dir, fileName).writeBytes(bytes)
        return true
    }

    private fun prefs(context: Context) =
        context.getSharedPreferences("auto_backup", Context.MODE_PRIVATE)

    /** 上次自动备份成功时间（毫秒）；0=从未。 */
    fun lastAutoAt(context: Context): Long = prefs(context).getLong("lastAt", 0L)

    /** 是否应执行一次自动备份：开关开启 且 距上次成功超过节流窗口。 */
    fun shouldRun(context: Context): Boolean =
        Store.config.autoBackupEnabled &&
            System.currentTimeMillis() - lastAutoAt(context) >= THROTTLE_MS

    /** 节流执行一次自动备份；成功回写时间戳。在 IO 线程调用。 */
    fun maybeAutoBackup(context: Context): Boolean {
        if (!shouldRun(context)) return false
        val ok = writeAutoBackup(context)
        if (ok) prefs(context).edit().putLong("lastAt", System.currentTimeMillis()).apply()
        return ok
    }

    /** 立即备份：写 myai_manual_backup.zip，不影响自动备份那份。成功回写时间戳。在 IO 线程调用。 */
    fun backupNow(context: Context): Boolean {
        val ok = writeManualBackup(context)
        if (ok) prefs(context).edit().putLong("lastAt", System.currentTimeMillis()).apply()
        return ok
    }
}
package com.example.myai.data

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 备份：把应用私有目录里的核心 JSON 打包成 zip。
 *  - 手动导出：调用方拿到 [buildZip] 的字节，经 SAF 写到用户选的位置。
 *  - 自动备份：[writeAutoBackup] → `Download/myai/myai_auto_yyyyMMdd_HHmmss.zip`，每次一份新快照。
 *  - 立即备份：[writeManualBackup] → `Download/myai/myai_manual_yyyyMMdd_HHmmss.zip`，每次一份新快照。
 *  - 轮转：自动备份最多保留最新 [MAX_AUTO_BACKUPS]（=10）份、手动备份最多保留最新 [MAX_MANUAL_BACKUPS]（=3）份，
 *    两类分开计数互不挤占；旧命名 myai_auto_backup*.zip / myai_manual_backup*.zip 归入对应类别一起算。
 *    超出部分由 [pruneBackups] 自动删最旧的；以前遗留的 `.pending-*` 隐藏垃圾文件也一并清掉。
 *
 * 公共目录写入策略（targetSdk 37，分区存储）：
 *  - API 29+：走 `MediaStore.Downloads`，`RELATIVE_PATH="Download/myai"`，**免权限**、目录自动创建；
 *    不用 IS_PENDING（ColorOS 上 pending 转正会失败，留下大量 `.pending-*` 隐藏文件），
 *    插入后直接 openOutputStream 写入，写完立即按类别裁剪。
 *  - API 26~28：直接写公共 Downloads/myai 文件（需 WRITE_EXTERNAL_STORAGE，清单里 maxSdkVersion=28）。
 */
object BackupManager {

    private const val TAG = "MyAI"
    private val BUCKET = Environment.DIRECTORY_DOWNLOADS + "/myai"   // "Download/myai"
    private const val AUTO_PREFIX = "myai_auto_"
    private const val MANUAL_PREFIX = "myai_manual_"
    private const val OLD_AUTO = "myai_auto_backup"
    private const val OLD_MANUAL = "myai_manual_backup"
    // browser_history.json 刻意不在这里：浏览历史不参与应用备份/恢复。
    private val BACKUP_FILES = listOf("model_list.json", "config.json", "sessions.json", "mcp_servers.json")
    private val NEW_NAME_RE = Regex("^myai_(auto|manual)_\\d{8}_\\d{6}(\\(\\d+\\))?\\.zip$")
    private val NEW_NAME_TIME_RE = Regex("^myai_(?:auto|manual)_(\\d{8})_(\\d{6})")

    private const val KIND_AUTO = 1
    private const val KIND_MANUAL = 2

    /** 自动备份最多保留的份数（独立计数），多出来的删最旧的。 */
    const val MAX_AUTO_BACKUPS = 10

    /** 手动「立即备份」最多保留的份数（独立计数），多出来的删最旧的。 */
    const val MAX_MANUAL_BACKUPS = 3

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

    private fun stamp(): String = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())

    /** 写一份新的自动备份快照到 Download/myai（写完把自动备份裁到最多 10 份）。在 IO 线程调用。成功返回 true。 */
    fun writeAutoBackup(context: Context): Boolean = write(context, AUTO_PREFIX + stamp() + ".zip")

    /** 写一份新的立即备份快照到 Download/myai（写完把手动备份裁到最多 3 份）。在 IO 线程调用。成功返回 true。 */
    fun writeManualBackup(context: Context): Boolean = write(context, MANUAL_PREFIX + stamp() + ".zip")

    private fun write(context: Context, fileName: String): Boolean = try {
        val bytes = buildZip(context.filesDir)
        val ok = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) writeViaMediaStore(context, bytes, fileName)
        else writeLegacyPublic(bytes, fileName)
        if (ok) pruneBackups(context)
        ok
    } catch (e: Throwable) {
        Log.d(TAG, "backup failed ($fileName): ${e.message}")
        false
    }

    private fun writeViaMediaStore(context: Context, bytes: ByteArray, fileName: String): Boolean {
        val cr = context.contentResolver
        val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
            put(MediaStore.MediaColumns.RELATIVE_PATH, BUCKET)
            put(MediaStore.MediaColumns.MIME_TYPE, "application/zip")
        }
        val uri = cr.insert(collection, values) ?: return false
        val out = cr.openOutputStream(uri, "wt") ?: return false
        out.use { it.write(bytes) }
        return true
    }

    @Suppress("DEPRECATION")
    private fun writeLegacyPublic(bytes: ByteArray, fileName: String): Boolean {
        val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "myai")
        if (!dir.exists() && !dir.mkdirs()) return false
        File(dir, fileName).writeBytes(bytes)
        return true
    }

    /**
     * 判断备份类别：KIND_AUTO=自动（新命名 myai_auto_时间.zip、旧命名 myai_auto_backup*.zip），
     * KIND_MANUAL=手动（myai_manual_时间.zip、myai_manual_backup*.zip），0=不是备份文件。
     */
    private fun kindOf(name: String): Int {
        val n = name.lowercase(Locale.ROOT)
        if (!n.contains("myai") || !n.contains(".zip")) return 0
        if (n.contains(OLD_AUTO) || n.startsWith(AUTO_PREFIX)) return KIND_AUTO
        if (n.contains(OLD_MANUAL) || n.startsWith(MANUAL_PREFIX)) return KIND_MANUAL
        return if (NEW_NAME_RE.matches(n)) {
            if (n.startsWith(AUTO_PREFIX)) KIND_AUTO else KIND_MANUAL
        } else 0
    }

    private fun isBackupName(name: String): Boolean = kindOf(name) != 0

    /**
     * 排序用时间戳（毫秒）：新命名直接解析文件名里自带的 yyyyMMdd_HHmmss——MediaStore 刚插入的行
     * DATE_MODIFIED 可能还是 0，只靠它排序会把刚备份好的新文件当成最旧的删掉；旧命名没有时间信息才用 DATE_MODIFIED。
     */
    private fun sortKeyMs(name: String, modifiedSec: Long): Long {
        val m = NEW_NAME_TIME_RE.find(name.lowercase(Locale.ROOT))
        if (m != null) {
            try {
                val d = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).parse(m.groupValues[1] + "_" + m.groupValues[2])
                if (d != null) return d.time
            } catch (_: Throwable) {
            }
        }
        return modifiedSec * 1000L
    }

    /**
     * 清理 Download/myai：
     *  1. 删掉以前遗留的 `.pending-*` 隐藏备份（ColorOS 上 IS_PENDING 没转正的垃圾文件）；
     *  2. 自动备份只保留最新 [MAX_AUTO_BACKUPS]（=10）份，手动备份只保留最新 [MAX_MANUAL_BACKUPS]（=3）份，
     *     两类分开计数、互不挤占；旧命名归入对应类别一起算，更旧的删除。
     * 返回删掉的文件数（查询失败返回 -1）。在 IO 线程调用。
     */
    fun pruneBackups(context: Context): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) pruneViaMediaStore(context) else pruneLegacy()

    private class Row(val id: Long, val name: String, val kind: Int, val pending: Boolean, val key: Long)

    private fun pruneViaMediaStore(context: Context): Int {
        val cr = context.contentResolver
        val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
        // 带上 pending 行：老的 .pending-* 隐藏文件也要能被查到并删掉
        val queryUri: Uri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) MediaStore.setIncludePending(collection) else collection
        val rows = ArrayList<Row>()
        try {
            val cols = arrayOf(
                MediaStore.MediaColumns._ID,
                MediaStore.MediaColumns.DISPLAY_NAME,
                MediaStore.MediaColumns.DATE_MODIFIED,
                MediaStore.MediaColumns.IS_PENDING
            )
            val sel = "${MediaStore.MediaColumns.RELATIVE_PATH} = ? OR ${MediaStore.MediaColumns.RELATIVE_PATH} = ?"
            cr.query(queryUri, cols, sel, arrayOf("$BUCKET/", BUCKET), null)?.use { c ->
                while (c.moveToNext()) {
                    val id = c.getLong(0)
                    val name = c.getString(1) ?: continue
                    val kind = kindOf(name)
                    if (kind == 0) continue
                    val mod = c.getLong(2)
                    rows.add(Row(id, name, kind, c.getInt(3) == 1, sortKeyMs(name, mod)))
                }
            }
        } catch (e: Throwable) {
            Log.d(TAG, "prune query failed: ${e.message}")
            return -1
        }
        var deleted = 0
        val autoRows = ArrayList<Row>()
        val manualRows = ArrayList<Row>()
        for (r in rows) {
            if (r.pending) {
                // 以前失败留下的 pending 临时文件，全部删掉
                if (deleteRow(context, r.id)) deleted++
            } else if (r.kind == KIND_AUTO) autoRows.add(r)
            else manualRows.add(r)
        }
        deleted += pruneRows(context, autoRows, MAX_AUTO_BACKUPS)
        deleted += pruneRows(context, manualRows, MAX_MANUAL_BACKUPS)
        return deleted
    }

    /** 某一类备份按时间从新到旧排序，只保留最新 keep 份，其余删掉；返回实际删除数。 */
    private fun pruneRows(context: Context, rows: MutableList<Row>, keep: Int): Int {
        if (rows.size <= keep) return 0
        rows.sortWith(compareByDescending<Row> { it.key }.thenByDescending { it.id })
        var deleted = 0
        for (i in keep until rows.size) if (deleteRow(context, rows[i].id)) deleted++
        return deleted
    }

    private fun deleteRow(context: Context, id: Long): Boolean = try {
        val uri = ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, id)
        context.contentResolver.delete(uri, null, null) > 0
    } catch (e: Throwable) {
        Log.d(TAG, "delete backup row $id failed: ${e.message}")
        false
    }

    private fun pruneLegacy(): Int {
        @Suppress("DEPRECATION")
        val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "myai")
        val files = dir.listFiles()?.filter { it.isFile && isBackupName(it.name) } ?: return 0
        var deleted = 0
        val autoFiles = files.filter { kindOf(it.name) == KIND_AUTO }
            .sortedWith(compareByDescending<File> { it.lastModified() }.thenByDescending { it.name })
        val manualFiles = files.filter { kindOf(it.name) == KIND_MANUAL }
            .sortedWith(compareByDescending<File> { it.lastModified() }.thenByDescending { it.name })
        for (i in MAX_AUTO_BACKUPS until autoFiles.size) if (autoFiles[i].delete()) deleted++
        for (i in MAX_MANUAL_BACKUPS until manualFiles.size) if (manualFiles[i].delete()) deleted++
        return deleted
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

    /** 立即备份：写一份 myai_manual_日期_时间.zip 快照，不影响自动备份。成功回写时间戳。在 IO 线程调用。 */
    fun backupNow(context: Context): Boolean {
        val ok = writeManualBackup(context)
        if (ok) prefs(context).edit().putLong("lastAt", System.currentTimeMillis()).apply()
        return ok
    }
}
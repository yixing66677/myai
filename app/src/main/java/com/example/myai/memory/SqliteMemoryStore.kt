package com.example.myai.memory

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sqrt

/**
 * 本地向量记忆存储（SQLite + 纯 Kotlin 暴力余弦，无任何 native 依赖）。
 *
 * - 所有会话共用一个库文件，session_id 列隔离，created_at 时间戳列用于同分时“优先最新”。
 * - 向量以 BLOB（float 小端）存储；检索时取回该会话全部行，在 Kotlin 内计算余弦相似度，
 *   阈值过滤、排序（score 降序，同分按时间新→旧）、截取 topK 全部在锁内完成。
 * - 所有读写经内部锁串行化，防止并发读写导致 SQLiteDatabase 异常。
 * - 任何失败都不抛出（返回空结果/false/0），由调用方决定降级行为。
 */
class SqliteMemoryStore(context: Context) :
    SQLiteOpenHelper(context.applicationContext, DB_NAME, null, DB_VERSION) {

    /** 单条检索结果：片段原文 + 余弦相似度（0~1，越接近 1 越相关）。 */
    data class Hit(val text: String, val score: Float)

    /** 检索时载入内存的内部行。 */
    private data class Row(val text: String, val vec: FloatArray, val createdAt: Long)

    private val rowLock = Any()

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS $TABLE (" +
                "$COL_ID INTEGER PRIMARY KEY AUTOINCREMENT, " +
                "$COL_SESSION TEXT NOT NULL, " +
                "$COL_TEXT TEXT NOT NULL, " +
                "$COL_VEC BLOB NOT NULL, " +
                "$COL_TIME INTEGER NOT NULL)"
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_${TABLE}_session ON $TABLE($COL_SESSION)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // 首版无从升级；未来改表结构时在此迁移。
    }

    /** 存入一条记忆片段。失败返回 false。 */
    fun insert(sessionId: String, text: String, vec: FloatArray): Boolean =
        synchronized(rowLock) {
            runCatching {
                val cv = ContentValues().apply {
                    put(COL_SESSION, sessionId)
                    put(COL_TEXT, text)
                    put(COL_VEC, vecToBlob(vec))
                    put(COL_TIME, System.currentTimeMillis())
                }
                writableDatabase.insertWithOnConflict(TABLE, null, cv, SQLiteDatabase.CONFLICT_REPLACE) > 0
            }.onFailure { Log.e(TAG, "insert FAILED", it) }
                .getOrDefault(false)
        }

    /**
     * 余弦检索：score = cos(queryVec, row.vec)；低于 [minScore] 的行直接丢弃；
     * 剩余按 score 降序、同分按 created_at 新→旧排序，取前 [topK] 条。全程在锁内完成。
     */
    fun search(sessionId: String, queryVec: FloatArray, topK: Int, minScore: Float): List<Hit> =
        synchronized(rowLock) {
            runCatching {
                readableDatabase.query(
                    TABLE, arrayOf(COL_TEXT, COL_VEC, COL_TIME),
                    "$COL_SESSION = ?", arrayOf(sessionId), null, null, null
                ).use { c ->
                    val scored = ArrayList<Pair<Row, Float>>(c.count)
                    while (c.moveToNext()) {
                        val row = Row(
                            text = c.getString(0),
                            vec = blobToVec(c.getBlob(1)),
                            createdAt = c.getLong(2)
                        )
                        val score = cosine(queryVec, row.vec)
                        if (score >= minScore) scored.add(row to score)
                    }
                    scored.sortWith(
                        compareByDescending<Pair<Row, Float>> { it.second }
                            .thenByDescending { it.first.createdAt }
                    )
                    scored.take(topK).map { Hit(it.first.text, it.second) }
                }
            }.onFailure { Log.e(TAG, "search FAILED", it) }
                .getOrDefault(emptyList())
        }

    /** 删除某会话全部记忆，返回删除的行数。 */
    fun deleteSession(sessionId: String): Int =
        synchronized(rowLock) {
            runCatching { writableDatabase.delete(TABLE, "$COL_SESSION = ?", arrayOf(sessionId)) }
                .onFailure { Log.e(TAG, "deleteSession FAILED", it) }
                .getOrDefault(0)
        }

    /** 删除所有会话的全部记忆，返回删除的行数。 */
    fun deleteAll(): Int =
        synchronized(rowLock) {
            runCatching { writableDatabase.delete(TABLE, null, null) }
                .onFailure { Log.e(TAG, "deleteAll FAILED", it) }
                .getOrDefault(0)
        }

    fun closeStore() = synchronized(rowLock) {
        runCatching { close() }
    }

    /** 余弦相似度：dot/(|a||b|)，零向量或维度不符返回 0。 */
    private fun cosine(a: FloatArray, b: FloatArray): Float {
        if (a.isEmpty() || a.size != b.size) return 0f
        var dot = 0.0; var na = 0.0; var nb = 0.0
        for (i in a.indices) {
            dot += a[i] * b[i].toDouble()
            na += a[i] * a[i].toDouble()
            nb += b[i] * b[i].toDouble()
        }
        if (na == 0.0 || nb == 0.0) return 0f
        return (dot / sqrt(na * nb)).toFloat().coerceIn(-1f, 1f)
    }

    private fun vecToBlob(v: FloatArray): ByteArray {
        val buf = ByteBuffer.allocate(v.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        buf.asFloatBuffer().put(v)
        return buf.array()
    }

    private fun blobToVec(b: ByteArray): FloatArray {
        val fb = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
        val out = FloatArray(fb.remaining())
        fb.get(out)
        return out
    }

    companion object {
        private const val TAG = "MemoryStore"
        private const val DB_NAME = "memory.db"
        private const val DB_VERSION = 1
        private const val TABLE = "memory"
        private const val COL_ID = "id"
        private const val COL_SESSION = "session_id"
        private const val COL_TEXT = "text"
        private const val COL_VEC = "vec"
        private const val COL_TIME = "created_at"
    }
}

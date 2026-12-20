package com.example.myai.memory

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 会话长期记忆管理器（本地 RAG 向量记忆，SQLite + 纯 Kotlin 余弦检索）。
 *
 * 关键设计：
 * - 所有会话共用一个 SQLite 库（SqliteMemoryStore），session_id 列隔离，created_at 列同分时优先最新。
 * - embedding 由项目自带的 OnnxEmbedder（bge-small-zh-v1.5，512 维）完成，两侧对称编码
 *   （查询与入库都不带指令前缀），score 为真实余弦值：原文自匹配 ≈ 1.0。
 * - 检索/过滤/排序全部在存储层锁内串行完成，杜绝并发读写问题。
 * - 任何异常都不外抛：检索失败返回空结果、入库失败仅记日志，保证不崩溃、不影响主对话。
 *
 * 前置条件：需在 app/src/main/assets 放置 model.onnx（bge-small-zh-v1.5）与 vocab.txt。
 * 若模型缺失 embed 返回 null，该片段跳过不入库（不再有 BM25 兜底，存零向量无意义）。
 */
class MemoryManager(context: Context) {

    private val store = SqliteMemoryStore(context)
    private val splitter = RecursiveCharacterTextSplitter()

    // 端侧语义向量：bge-small-zh-v1.5(ONNX)，512 维，懒加载，失败返回 null。
    private val embedder by lazy { OnnxEmbedder(context) }

    /**
     * 发消息自动召回使用的 topK / 阈值。面板「保存配置」按钮可覆盖，重启后回到默认值。
     */
    var recallTopK: Int = DEFAULT_TOP_K
        private set
    var recallMinScore: Float = DEFAULT_MIN_SCORE
        private set

    /** 保存面板传来的自动召回配置（非法值忽略，返回是否生效）。 */
    fun setRecallConfig(topK: Int?, minScore: Float?): Boolean {
        var changed = false
        if (topK != null && topK >= 1) { recallTopK = topK; changed = true }
        if (minScore != null && minScore >= 0f && minScore <= 1f) { recallMinScore = minScore; changed = true }
        return changed
    }

    /** 入库时默认截取的最大字符数（可在 saveChatMemory 覆盖）。 */
    var defaultMaxChars: Int = DEFAULT_MAX_CHARS
        private set

    /**
     * 保存对话文本到该会话记忆：先按 [maxChars] 截取上限，再切片逐块入库。
     * embed 失败的片段跳过不入库（零向量会永远检不出，存了也是垃圾行）。
     * @param chatText 建议按“用户：…\n助手：…\n\n”组织，尽量保证单轮完整。
     */
    suspend fun saveChatMemory(sessionId: String, chatText: String, maxChars: Int = defaultMaxChars) {
        withContext(Dispatchers.IO) {
            Log.i(TAG, "saveChatMemory enter sessionId=$sessionId textLen=${chatText.length}")
            runCatching {
                val bounded = chatText.take(maxChars.coerceAtLeast(1))
                val chunks = splitter.splitText(bounded)
                var saved = 0
                chunks.forEachIndexed { index, chunk ->
                    val vec = embedder.embed(chunk)
                    if (vec == null) {
                        Log.e(TAG, "saveChatMemory chunk=$index embed FAILED, skip")
                        return@forEachIndexed
                    }
                    val norm = kotlin.math.sqrt(vec.map { it * it }.sum().toDouble())
                    Log.i(TAG, "saveChatMemory chunk=$index len=${chunk.length} vecNorm=%.4f".format(norm))
                    if (store.insert(sessionId, chunk, vec)) saved++
                }
                Log.i(TAG, "saveChatMemory OK sessionId=$sessionId chunks=${chunks.size} saved=$saved")
            }.onFailure { Log.e(TAG, "saveChatMemory FAILED sessionId=$sessionId", it) }
        }
    }

    /** 单条召回结果：片段原文 + 与查询的相似度分数（余弦，0~1，越接近 1 越相关）。 */
    data class MemoryHit(val text: String, val score: Float)

    /**
     * 语义检索 + 阈值过滤：返回 score ≥ [minScore] 的片段，score 降序、同分新者优先，至多 [topK] 条。
     * 过滤与排序在存储层锁内完成；无命中返回空列表。
     */
    suspend fun searchMemory(
        sessionId: String,
        queryText: String,
        topK: Int = recallTopK,
        minScore: Float = recallMinScore,
    ): List<MemoryHit> =
        withContext(Dispatchers.IO) {
            Log.i(TAG, "searchMemory enter sessionId=$sessionId q=$queryText topK=$topK minScore=$minScore")
            runCatching {
                val vec = embedder.embed(queryText, isQuery = false)
                    ?: return@runCatching emptyList<MemoryHit>()
                val hits = store.search(sessionId, vec, topK, minScore)
                Log.i(TAG, "searchMemory OK sessionId=$sessionId dims=${vec.size} scores=${hits.joinToString { "%.3f".format(it.score) }}")
                hits.map { MemoryHit(it.text, it.score) }
            }.onFailure { Log.e(TAG, "searchMemory FAILED sessionId=$sessionId", it) }
                .getOrDefault(emptyList())
        }

    /** 清空某会话全部记忆，返回删除的片段数。 */
    suspend fun clearSessionMemory(sessionId: String): Int =
        withContext(Dispatchers.IO) {
            runCatching { store.deleteSession(sessionId) }
                .onSuccess { Log.i(TAG, "clearSessionMemory sessionId=$sessionId deleted=$it") }
                .onFailure { Log.e(TAG, "clearSessionMemory FAILED sessionId=$sessionId", it) }
                .getOrDefault(0)
        }

    /** 关闭存储与 embedder，释放资源。 */
    suspend fun close() {
        withContext(Dispatchers.IO) {
            runCatching { store.closeStore() }
            runCatching { embedder.close() }
        }
    }

    companion object {
        private const val TAG = "MemoryStore"

        /** 删除整个会话的长期记忆；只短开 SQLite 连接，不加载 ONNX 向量模型。 */
        fun deleteSessionMemory(context: Context, sessionId: String): Int {
            val store = SqliteMemoryStore(context.applicationContext)
            return try {
                store.deleteSession(sessionId)
            } finally {
                store.closeStore()
            }
        }

        /**
         * 默认检索相关性阈值（真实余弦相似度）。
         * 两侧对称编码后：原文自匹配 ≈1.0，无关查询通常 <0.5，0.6 可干净区分。
         * 可在面板阈值框里临时覆盖，或经 setRecallConfig 改自动召回默认值。
         */
        const val DEFAULT_MIN_SCORE = 0.6f
        /** 默认入库字符上限。 */
        const val DEFAULT_MAX_CHARS = 500
        /** 发消息自动召回默认条数。 */
        const val DEFAULT_TOP_K = 3
    }
}

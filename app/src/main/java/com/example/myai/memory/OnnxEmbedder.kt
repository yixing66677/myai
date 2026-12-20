package com.example.myai.memory

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.util.Log
import kotlin.math.sqrt

/**
 * 端侧 ONNX 语义向量引擎（BAAI/bge-small-zh-v1.5 的 ONNX 版，经项目已自带的
 * com.microsoft.onnxruntime:onnxruntime-android 直接推理，零新增依赖）。
 *
 * 设计要点：
 * - 模型与词表来自 assets：model.onnx（Xenova/bge-small-zh-v1.5 onnx/model_quantized.onnx）、
 *   vocab.txt（中文 BERT WordPiece）。
 * - 分词：标准 BERT WordPiece（do_lower_case、CJK 逐字切分、标点分隔、贪心最长匹配子词）。
 * - 输入：input_ids / attention_mask / token_type_ids（int64，[1, seq]）。
 * - 池化：bge 用 [CLS] 向量（last_hidden_state[0][0]），再做 L2 归一化。
 * - 检索查询加 bge 中文指令前缀 [bgeQueryPrefix]，写入文档不加，符合官方最佳实践。
 * - 维度 = 512（bge-small）。
 * - 懒加载 session（首次调用时在 IO 线程加载，可能耗时数百 ms~秒）；线程安全用 [lock] 串行化推理。
 * - 任何加载/推理异常都吞掉并返回 null，由上层降级为零向量 BM25，绝不崩溃。
 */
class OnnxEmbedder(private val context: Context) {

    private val lock = Any()
    private var env: OrtEnvironment? = null
    private var session: OrtSession? = null
    private var vocab: Map<String, Int>? = null
    @Volatile private var initialized = false
    @Volatile private var failed = false

    /** 推理输出维度；成功加载首个 batch 后按实际输出回填（默认 512）。 */
    var dims: Int = DEFAULT_DIMS
        private set

    /** 懒加载：读 vocab.txt + 创建 ORT session。失败置 failed 并返回 false。 */
    private fun ensureInit(): Boolean = synchronized(lock) {
        if (initialized) return !failed
        initialized = true
        runCatching {
            vocab = loadVocab()
            val modelBytes = context.assets.open(MODEL_ASSET).use { it.readBytes() }
            val e = OrtEnvironment.getEnvironment()
            env = e
            val opts = OrtSession.SessionOptions()
            opts.setIntraOpNumThreads(4)
            session = e.createSession(modelBytes, opts)
            Log.i(TAG, "ORT session created: inputs=${session?.inputNames} outputs=${session?.outputNames}")
        }.onFailure {
            failed = true
            Log.e(TAG, "OnnxEmbedder init FAILED (check assets/$MODEL_ASSET & $VOCAB_ASSET)", it)
        }
        !failed
    }

    /** 把一段文本编码为归一化后的语义向量；失败返回 null。isQuery=true 时加 bge 检索指令前缀。 */
    fun embed(text: String, isQuery: Boolean = false): FloatArray? {
        if (text.isBlank()) return null
        if (!ensureInit()) return null
        return synchronized(lock) {
            runCatching {
                val e = env ?: return@runCatching null
                val s = session ?: return@runCatching null
                val v = vocab ?: return@runCatching null
                val raw = if (isQuery) bgeQueryPrefix + text else text
                val ids = WordPieceTokenizer.encode(raw, v, MAX_LEN)

                val len = ids.size
                val idLongs = LongArray(len) { ids[it].toLong() }
                val attn = LongArray(len) { 1L }
                val type = LongArray(len) { 0L }

                val inputNameSet = s.inputNames
                val inputs = HashMap<String, OnnxTensor>()
                // 用 createTensor(env, Object)：传 Java 二维数组 long[1][len]，shape 由数组自动推断。
                if (inputNameSet.contains("input_ids"))
                    inputs["input_ids"] = OnnxTensor.createTensor(e, arrayOf(idLongs))
                if (inputNameSet.contains("attention_mask"))
                    inputs["attention_mask"] = OnnxTensor.createTensor(e, arrayOf(attn))
                if (inputNameSet.contains("token_type_ids"))
                    inputs["token_type_ids"] = OnnxTensor.createTensor(e, arrayOf(type))

                val result = s.run(inputs)
                // 取第一个输出（通常是 last_hidden_state），形状 [1, seq, hidden]
                val outValue = result[0].value
                val hidden = extractCls(outValue)
                result.close()
                inputs.values.forEach { it.close() }

                val vec = normalize(hidden)
                dims = vec.size
                vec
            }.onFailure {
                Log.e(TAG, "embed FAILED", it)
            }.getOrNull()
        }
    }

    /** last_hidden_state[0][0] = [CLS] 向量。Java float[][][] 在 Kotlin 为 Array<Array<FloatArray>>。 */
    @Suppress("UNCHECKED_CAST")
    private fun extractCls(value: Any?): FloatArray {
        val t = value as Array<Array<FloatArray>>   // [1][seq][hidden]
        return t[0][0].copyOf()                     // [CLS]
    }

    private fun normalize(src: FloatArray): FloatArray {
        var sum = 0f
        for (x in src) sum += x * x
        val norm = if (sum > 0f) sqrt(sum) else 1f
        return FloatArray(src.size) { src[it] / norm }
    }

    private fun loadVocab(): Map<String, Int> {
        val map = HashMap<String, Int>(32768)
        context.assets.open(VOCAB_ASSET).bufferedReader().useLines { lines ->
            var idx = 0
            for (line in lines) {
                val token = if (line.endsWith("\r")) line.dropLast(1) else line
                if (!map.containsKey(token)) map[token] = idx
                idx++
            }
        }
        Log.i(TAG, "vocab loaded: ${map.size} tokens")
        return map
    }

    /** 释放 ORT 资源。 */
    fun close() = synchronized(lock) {
        runCatching { session?.close() }
        runCatching { env?.close() }
        session = null
        env = null
        initialized = false
        failed = false
    }

    companion object {
        private const val TAG = "EdgeVDBMemory"
        private const val MODEL_ASSET = "model.onnx"
        private const val VOCAB_ASSET = "vocab.txt"
        const val DEFAULT_DIMS = 512
        private const val MAX_LEN = 256
        // bge-zh 检索指令前缀：查询侧加、文档侧不加。
        private const val bgeQueryPrefix = "为这个句子生成表示以用于检索相关文章："
    }
}

/**
 * 标准 BERT 中文 WordPiece 分词器（无外部依赖，纯 vocab.txt 查表）。
 * 规则对齐 HuggingFace BertTokenizer(do_lower_case=true)：
 * clean → CJK 逐字隔离 + 空白/标点切分 → 小写 → 贪心最长子词匹配（## 续接）→ [CLS]/[SEP]/截断/pad。
 */
object WordPieceTokenizer {

    private const val CLS = "[CLS]"
    private const val SEP = "[SEP]"
    private const val UNK = "[UNK]"
    private const val PAD = "[PAD]"

    fun encode(text: String, vocab: Map<String, Int>, maxLen: Int): List<Int> {
        val words = tokenize(text)
        val pieces = ArrayList<String>()
        for (w in words) {
            if (w.length > MAX_WORD_LEN) {
                pieces.add(UNK); continue
            }
            var start = 0
            var bad = false
            val sub = ArrayList<String>()
            while (start < w.length) {
                var end = w.length
                var cur: String? = null
                while (start < end) {
                    val chunk = w.substring(start, end)
                    val piece = if (start > 0) "##$chunk" else chunk
                    if (vocab.containsKey(piece)) { cur = piece; break }
                    end--
                }
                if (cur == null) { bad = true; break }
                sub.add(cur)
                start = end
            }
            if (bad) pieces.add(UNK) else pieces.addAll(sub)
        }

        // [CLS] ... [SEP] 截断
        val max = maxLen - 2
        val body = if (pieces.size > max) pieces.subList(0, max) else pieces
        val ids = ArrayList<Int>(body.size + 2)
        ids.add(vocab[CLS] ?: 101)
        for (p in body) ids.add(vocab[p] ?: vocab[UNK] ?: 100)
        ids.add(vocab[SEP] ?: 102)
        return ids
    }

    private fun tokenize(text: String): List<String> {
        val cleaned = buildString(text.length) {
            for (ch in text) {
                when {
                    ch == '\u0000' -> {}
                    isWhitespace(ch) -> append(' ')
                    isControl(ch) -> {}
                    else -> append(ch)
                }
            }
        }
        val spaced = buildString(cleaned.length + 16) {
            for (ch in cleaned) {
                if (isCjk(ch) || isPunctuation(ch)) append(' ').append(ch).append(' ') else append(ch)
            }
        }
        return spaced.split(' ').filter { it.isNotEmpty() }.map { it.lowercase() }
    }

    private fun isWhitespace(ch: Char) =
        ch == ' ' || ch == '\t' || ch == '\n' || ch == '\r' || ch == '　'

    private fun isControl(ch: Char) =
        ch.code < 32 || (ch.code in 127..160) || ch.code == 0x2022 ||
            Character.getType(ch) == Character.FORMAT.toInt() ||
            Character.getType(ch) == Character.CONTROL.toInt()

    private fun isPunctuation(ch: Char): Boolean {
        val t = Character.getType(ch).toByte()
        return t == Character.CONNECTOR_PUNCTUATION || t == Character.DASH_PUNCTUATION ||
            t == Character.END_PUNCTUATION || t == Character.FINAL_QUOTE_PUNCTUATION ||
            t == Character.INITIAL_QUOTE_PUNCTUATION || t == Character.OTHER_PUNCTUATION ||
            t == Character.START_PUNCTUATION
    }

    private fun isCjk(code: Int): Boolean {
        return (code in 0x4E00..0x9FFF || code in 0x3400..0x4DBF || code in 0x20000..0x2A6DF ||
            code in 0x2A700..0x2B73F || code in 0x2B740..0x2B81F || code in 0x2B820..0x2CEAF ||
            code in 0xF900..0xFAFF || code in 0x2F800..0x2FA1F || code in 0x3040..0x30FF)
    }

    private fun isCjk(ch: Char) = isCjk(ch.code)

    private const val MAX_WORD_LEN = 100
}

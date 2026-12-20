package com.example.myai.memory

/**
 * 递归字符切片器（纯 Kotlin，无任何第三方依赖）。
 *
 * 设计目标：把长文本（尤其是聊天对话）切成适合入库检索的片段。
 * - 按分隔符优先级递归切分：\n\n → \n → 句末(。！？；) → 读点(，、) → 空格 → 单字符硬切
 * - 合并碎片到不超过 [chunkSize]（按“字符数”估算：中文约 1 字≈1 token，
 *   300 token ≈ 540 汉字，故默认 chunkSize=540、chunkOverlap=72）
 * - 相邻块保留 [chunkOverlap] 个字符的重叠，保证跨块语义连续
 * - 对话场景提供 [splitConversation]：尽量保证“一轮 user+assistant”不被切开
 *
 * 注意：EdgeVDB 本身不负责切片，切片由本类完成后再逐块交给 EdgeVDB 入库。
 */
class RecursiveCharacterTextSplitter(
    val chunkSize: Int = 540,
    val chunkOverlap: Int = 72,
    val separators: List<String> = listOf("\n\n", "\n", "。", "！", "？", "；", "，", "、", " ", "")
) {

    init {
        require(chunkSize > 0) { "chunkSize 必须大于 0" }
        require(chunkOverlap in 0 until chunkSize) { "chunkOverlap 必须小于 chunkSize" }
    }

    /** 切分普通长文本，返回非空片段列表。 */
    fun splitText(text: String): List<String> {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return emptyList()
        if (trimmed.length <= chunkSize) return listOf(trimmed)
        return splitRecursively(trimmed, separators).filter { it.isNotBlank() }
    }

    /**
     * 对话切片：输入若干轮对话（每轮 = 用户句 + 助手句），
     * 优先保证单轮完整；某轮确实超长时，只对该轮内部再递归切分（内部切分带重叠）。
     * 相邻“轮块”之间不重叠，避免把不同轮的内容混在一起。
     */
    fun splitConversation(turns: List<ConversationTurn>): List<String> {
        val result = mutableListOf<String>()
        for (turn in turns) {
            val block = turn.render()
            if (block.length <= chunkSize) {
                result.add(block)
            } else {
                result.addAll(splitText(block))
            }
        }
        return result.filter { it.isNotBlank() }
    }

    /** 单轮对话数据；渲染成入库文本（保留角色前缀，利于 BM25 关键词命中）。 */
    data class ConversationTurn(val user: String, val assistant: String) {
        fun render(): String = "用户：${user.trim()}\n助手：${assistant.trim()}"
    }

    /**
     * 核心递归：用当前分隔符切分，仍超长的片段用下一级分隔符继续切，
     * 最后把细碎片段按 [chunkSize] 合并并施加 [chunkOverlap] 重叠。
     */
    private fun splitRecursively(text: String, seps: List<String>): List<String> {
        if (text.length <= chunkSize) return listOf(text)

        // 选取第一个“真正能切开”的分隔符；空串表示按字符硬切
        val sep = seps.firstOrNull { it.isNotEmpty() && text.contains(it) }
            ?: ""
        val remaining = seps.dropWhile { it != sep }.drop(1)

        val pieces = if (sep.isEmpty()) hardSplit(text, chunkSize) else text.split(sep)
        return mergeSplits(pieces, sep, remaining)
    }

    /** 把（可能仍超长的）片段合并成块，超长块递归再切。 */
    private fun mergeSplits(pieces: List<String>, sep: String, remaining: List<String>): List<String> {
        val docs = mutableListOf<String>()
        val current = StringBuilder()
        for (piece in pieces) {
            val candidate = if (current.isEmpty()) piece else current.toString() + sep + piece
            if (candidate.length <= chunkSize) {
                current.setLength(0)
                current.append(candidate)
            } else {
                if (current.isNotEmpty()) docs.add(current.toString())
                if (piece.length > chunkSize && remaining.isNotEmpty()) {
                    // 单片仍超长：用下一级分隔符递归切
                    docs.addAll(splitRecursively(piece, remaining))
                    current.setLength(0)
                } else {
                    current.setLength(0)
                    current.append(piece)
                }
            }
        }
        if (current.isNotEmpty()) docs.add(current.toString())
        return applyOverlap(docs)
    }

    /**
     * 对已切好的块施加重叠：把前一块尾部 [chunkOverlap] 字符接到下一块开头，
     * 保证跨块语义连续；若加重叠后超过 [chunkSize] 则截断以守住上限。
     */
    private fun applyOverlap(docs: List<String>): List<String> {
        if (chunkOverlap <= 0 || docs.size <= 1) return docs
        val out = mutableListOf<String>()
        for (i in docs.indices) {
            if (i == 0) {
                out.add(docs[i])
            } else {
                val prevTail = docs[i - 1].takeLast(chunkOverlap)
                val joined = prevTail + docs[i]
                out.add(if (joined.length > chunkSize) joined.take(chunkSize) else joined)
            }
        }
        return out
    }

    /** 无任何分隔符可用时按固定长度硬切。 */
    private fun hardSplit(text: String, size: Int): List<String> {
        val out = mutableListOf<String>()
        var i = 0
        while (i < text.length) {
            out.add(text.substring(i, minOf(i + size, text.length)))
            i += size
        }
        return out
    }
}

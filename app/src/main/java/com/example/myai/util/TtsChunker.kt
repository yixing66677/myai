package com.example.myai.util

/**
 * 流式朗读的切句逻辑。抽成纯函数（不碰 Android 类），便于单元测试。
 *
 * 断句口径：
 *  - 硬断点：中文 。！？；、换行、英文 ! ? ;  —— 出现即切
 *  - 软断点：中文 ，、英文逗号、顿号 —— 要求当前句已攒够 minLen 字才切
 *  - 英文句点只在后面是空白或文末时才断，避免把 3.14、a.b 切开
 */
object TtsChunker {

    private val FENCE = Regex("```[\\s\\S]*?```")
    private val LINK = Regex("\\[([^\\]]*)]\\([^)]*\\)")
    private val MARK = Regex("[`#*_>|~]")
    private val BULLET = Regex("^\\s*[-+•]\\s+", RegexOption.MULTILINE)

    /**
     * 在 [text] 里从 [from] 起找第一个断点，返回断点之后的下标；找不到返回 -1。
     * [segStart] 是当前句子起点，只用来算软断点长度（[from] 可能因空扫优化而大于它）。
     */
    fun findBreak(text: String, from: Int, segStart: Int, minLen: Int): Int {
        var i = from.coerceAtLeast(0)
        while (i < text.length) {
            val c = text[i]
            when (c) {
                '。', '！', '？', '；', '\n', '!', '?', ';' -> return i + 1
                '，', '、', ',' -> if (i - segStart >= minLen) return i + 1
                '.' -> {
                    val n = if (i + 1 < text.length) text[i + 1] else ' '
                    if (n == ' ' || n == '\n' || n == '\r') return i + 1
                }
            }
            i++
        }
        return -1
    }

    /** [idx] 之前的 ``` 是否为奇数个，是则说明这个位置落在代码块内部。 */
    fun inCodeBlock(text: String, idx: Int): Boolean {
        var fence = 0
        var i = 0
        val end = idx.coerceIn(0, text.length)
        while (i + 2 < end) {
            if (text[i] == '`' && text[i + 1] == '`' && text[i + 2] == '`') {
                fence++
                i += 3
            } else {
                i++
            }
        }
        return fence % 2 == 1
    }

    /** 单句清洗：去掉 markdown 修饰符，链接只留文字，列表符号剥掉。 */
    fun clean(seg: String): String =
        seg.replace(FENCE, "，代码省略。")
            .replace(LINK, "$1")
            .replace(MARK, "")
            .replace(BULLET, "")
            .trim()
}
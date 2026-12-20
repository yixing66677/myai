package com.example.myai.ui

import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.text.style.DynamicDrawableSpan
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan
import android.text.style.URLSpan

/**
 * 一个渲染段：普通文本、代码块，或表格（对应 PC 版 CodeSegment）。
 * 公式一律作为行内 ImageSpan 留在文本段里（不单独成段），以保证整段可跨行连续选择文本——
 * 原生 TextView 无法把“内嵌横向滚动图片”和“连续选择”同时放进同一段。
 */
data class Segment(
    val isCode: Boolean,
    val text: String,
    val lang: String = "",
    val table: Table? = null,
)

/** Markdown 表格：表头单元格、各列对齐(l/c/r/空)、数据行。 */
data class Table(val header: List<String>, val aligns: List<String>, val rows: List<List<String>>)

/** 把一个 LaTeX 片段渲染成内联 Drawable；返回 null 表示无法排版，调用方按原样回退。 */
typealias MathResolver = (latex: String, block: Boolean) -> Drawable?

/**
 * 代码块识别 + 轻量 Markdown 渲染（对应 PC 版 CodeParser / RichTextBox 排版）。
 * 按 ``` 围栏拆成“文本段 / 代码段”；文本段渲染标题、粗体、斜体、行内代码、
 * 列表、引用、链接等常见 Markdown 语法；传入 [MathResolver] 时把 $…$/$$…$$/\(…\)/\[…\] 排版成图片。
 */
object Markdown {

    /**
     * 按 ``` 围栏拆分文本。未闭合的最后一个围栏（流式过程中）按代码段处理。
     * 另外把正文里裸写的 SVG 也识别成代码段（lang=svg）：
     *  - 标准形态：一行以 `<svg …>` 开头，到 `</svg>` 收尾；
     *  - Unlimited-SVG 这类模型的形态：只有内部元素（`<defs>`/`<g …>`/`<path …>`…），
     *    没有根标签，但整段以 `</svg>` 结束——不切出来就会当成普通段落铺一屏 XML。
     */
    fun parseSegments(text: String): List<Segment> {
        val list = ArrayList<Segment>()
        if (text.isEmpty()) return list

        val lines = text.replace("\r\n", "\n").replace('\r', '\n').split('\n')
        val buf = StringBuilder()
        var inCode = false
        var lang = ""
        var i = 0

        fun flushText() {
            if (buf.isEmpty()) return
            list.addAll(toSegments(buf.toString().trimEnd('\n')))
            buf.clear()
        }

        while (i < lines.size) {
            val line = lines[i]
            if (line.trimStart().startsWith("```")) {
                if (!inCode) {
                    flushText()
                    lang = line.trim().substring(3).trim()
                    inCode = true
                } else {
                    list.add(Segment(true, buf.toString().trimEnd('\n'), lang))
                    buf.clear()
                    inCode = false
                    lang = ""
                }
                i++
                continue
            }
            if (!inCode) {
                val end = svgBlockEnd(lines, i)
                if (end >= 0) {
                    flushText()
                    val body = StringBuilder()
                    for (j in i..end) {
                        if (body.isNotEmpty()) body.append('\n')
                        body.append(lines[j])
                    }
                    list.add(Segment(true, body.toString().trim(), "svg"))
                    i = end + 1
                    continue
                }
            }
            buf.append(line).append('\n')
            i++
        }
        if (buf.isNotEmpty()) {
            if (inCode) list.add(Segment(true, buf.toString().trimEnd('\n'), lang))
            else list.addAll(toSegments(buf.toString().trimEnd('\n')))
        }
        return list
    }

    /**
     * 从 [start] 起是否是一段裸写 SVG，返回收尾（含 `</svg>`）的行号；不是则返回 -1。
     * 只认「行首是 SVG 元素」的写法；中途遇到 ``` 一律放弃，交给围栏逻辑，避免把代码块里的 XML 拆散。
     */
    private fun svgBlockEnd(lines: List<String>, start: Int): Int {
        val first = lines[start]
        if (!com.example.myai.util.SvgChat.startsWithSvgElement(first)) return -1
        if (first.contains("</svg>", ignoreCase = true)) return start
        var j = start + 1
        val limit = minOf(lines.size, start + 4000)
        while (j < limit) {
            val l = lines[j]
            if (l.trimStart().startsWith("```")) return -1
            if (l.contains("</svg>", ignoreCase = true)) return j
            j++
        }
        return -1
    }

    /**
     * 把一个非代码段进一步拆成「普通文本段」与「表格段」交替序列。
     * 表格识别：表头行含 |，下一行是分隔行（单元格形如 :?-+:?，列数与表头一致），随后连续含 | 且非空的行为数据行。
     */
    private fun splitTables(text: String): List<Segment> {
        if (!text.contains('|') && !text.contains('｜')) return listOf(Segment(false, text))
        val lines = text.split('\n')
        val out = ArrayList<Segment>()
        val buf = StringBuilder()
        fun flush() {
            if (buf.isNotBlank()) out.add(Segment(false, buf.toString().trimEnd('\n')))
            buf.setLength(0)
        }
        fun plain(line: String) {
            if (buf.isNotEmpty()) buf.append('\n')
            buf.append(line)
        }

        var i = 0
        while (i < lines.size) {
            val header = rowCells(lines[i])
            if (header == null) { plain(lines[i]); i++; continue }

            // 标准形态：表头行 + 分隔行；模型有时会在两行之间插一个空行，也认
            var sepIdx = -1
            if (i + 1 < lines.size && parseAligns(lines[i + 1]) != null) sepIdx = i + 1
            else if (i + 2 < lines.size && lines[i + 1].isBlank() && parseAligns(lines[i + 2]) != null) sepIdx = i + 2

            if (sepIdx >= 0) {
                val aligns = parseAligns(lines[sepIdx]).orEmpty()
                flush()
                val rawRows = ArrayList<List<String>>()
                var j = sepIdx + 1
                while (j < lines.size && lines[j].isNotBlank()) {
                    val cells = rowCells(lines[j]) ?: break
                    rawRows.add(cells)
                    j++
                }
                // 列数按整段里最宽的一行算：模型偶尔把多个字段挤在同一行（会多出几列），
                // 宁可变宽让人横向滑动看全，也不要按表头截断把内容丢掉。
                var cols = maxOf(header.size, aligns.size)
                for (r in rawRows) cols = maxOf(cols, r.size)
                out.add(
                    Segment(
                        false, "",
                        table = Table(
                            padRow(header, cols),
                            padRow(aligns, cols),
                            rawRows.map { padRow(it, cols) }
                        )
                    )
                )
                i = j
                continue
            }

            // 兜底：模型经常漏写分隔行，连续几行列数一致的竖线块也当表格（第一行做表头）
            var j = i + 1
            var sameWidth = true
            while (j < lines.size && lines[j].isNotBlank()) {
                val cells = rowCells(lines[j])
                if (cells == null || cells.size != header.size) { sameWidth = false; break }
                j++
            }
            if (sameWidth && j > i + 1 && header.count { it.isNotBlank() } >= 2) {
                flush()
                val rows = ArrayList<List<String>>()
                for (k in i + 1 until j) rows.add(rowCells(lines[k]).orEmpty())
                out.add(Segment(false, "", table = Table(header, List(header.size) { "" }, rows)))
                i = j
                continue
            }

            plain(lines[i])
            i++
        }
        flush()
        return out
    }

    /** 单元格补齐到 [cols] 列，缺的补空，多的丢掉，避免一列写歪就整表报废。 */
    private fun padRow(cells: List<String>, cols: Int): List<String> {
        val row = ArrayList<String>(cols)
        for (k in 0 until cols) row.add(cells.getOrElse(k) { "" })
        return row
    }

    /** 表格段保持原样；纯文本段不再按公式切段——公式作为行内 ImageSpan 留在文本里，保证整段可连续选择。 */
    private fun toSegments(text: String): List<Segment> = splitTables(text)

    /** 解析分隔行 → 各列对齐(l/c/r/空)；非分隔行返回 null。全角破折号/连字符一律按 - 处理。 */
    private fun parseAligns(line: String): List<String>? {
        val t = stripTablePrefix(line)
        if (t.isEmpty() || !t.contains('|')) return null
        val cells = splitCells(t)
        if (cells.size < 2) return null
        val aligns = ArrayList<String>(cells.size)
        for (c in cells) {
            val s = c.trim()
                .replace('—', '-').replace('－', '-').replace('–', '-')
                .replace('─', '-').replace('━', '-').replace('﹣', '-')
            if (!Regex("^:?-+:?$").matches(s)) return null
            val left = s.startsWith(":")
            val right = s.endsWith(":")
            aligns.add(if (left && right) "c" else if (right) "r" else if (left) "l" else "")
        }
        return aligns
    }

    /** 一行够不够格当表格行：至少两列。正文里顺手一个竖线不会被当成表格。 */
    private fun rowCells(line: String): List<String>? {
        val s = stripTablePrefix(line)
        if (!s.contains('|')) return null
        val cells = splitCells(s)
        return if (cells.size >= 2) cells else null
    }

    /** 去掉引用符、列表符号这些前缀，别让它们变成第一列内容；顺带把全角竖线统一成半角。 */
    private fun stripTablePrefix(line: String): String {
        var s = line.replace('｜', '|').trim()
        while (s.startsWith(">")) s = s.substring(1).trim()
        if ((s.startsWith("- ") || s.startsWith("* ") || s.startsWith("+ ")) &&
            s.substring(2).trimStart().startsWith("|")
        ) {
            s = s.substring(2).trim()
        }
        return s
    }

    /** 拆分表格行的单元格（去首尾竖线，支持 \| 转义）。 */
    private fun splitCells(line: String): List<String> {
        var t = line.trim()
        if (t.startsWith("|")) t = t.substring(1)
        if (t.endsWith("|") && !t.endsWith("\\|")) t = t.substring(0, t.length - 1)
        return splitPipes(t).map { it.trim().replace("\\|", "|") }
    }

    /** 按未转义的 | 拆分。 */
    private fun splitPipes(s: String): List<String> {
        val parts = ArrayList<String>()
        val sb = StringBuilder()
        var i = 0
        while (i < s.length) {
            val ch = s[i]
            if (ch == '\\' && i + 1 < s.length && s[i + 1] == '|') {
                sb.append("\\|"); i += 2; continue
            }
            if (ch == '|') { parts.add(sb.toString()); sb.setLength(0) } else sb.append(ch)
            i++
        }
        parts.add(sb.toString())
        return parts
    }

    /** 把一段普通 Markdown 文本渲染为富文本。[math] 非空时排版 LaTeX 公式为图片。 */
    fun render(text: String, math: MathResolver? = null): Spanned {
        val out = SpannableStringBuilder()
        val lines = text.replace("\r\n", "\n").split('\n')
        var first = true
        var i = 0
        while (i < lines.size) {
            if (!first) out.append('\n')
            first = false

            // 独立公式块：$$…$$ / \[…\]（可跨行）优先整段排版，命中则跳过这些行。
            if (math != null) {
                val consumed = tryDisplayMath(lines, i, out, math)
                if (consumed > 0) { i += consumed; continue }
            }

            val line = lines[i]

            // 标题 # ~ ######
            val heading = Regex("^(#{1,6})\\s+(.*)$").find(line)
            if (heading != null) {
                val level = heading.groupValues[1].length
                val start = out.length
                appendInline(out, heading.groupValues[2], math)
                val size = when (level) {
                    1 -> 1.5f; 2 -> 1.35f; 3 -> 1.2f; else -> 1.1f
                }
                out.setSpan(RelativeSizeSpan(size), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                out.setSpan(StyleSpan(Typeface.BOLD), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                i++; continue
            }

            // 分隔线
            if (line.trim().matches(Regex("^([-*_])\\1{2,}$"))) {
                val start = out.length
                out.append("────────────────────")
                out.setSpan(ForegroundColorSpan(Color.parseColor("#D4D6DB")), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                i++; continue
            }

            // 引用 >
            val quote = Regex("^>\\s?(.*)$").find(line)
            if (quote != null) {
                val start = out.length
                out.append("▎ ")
                appendInline(out, quote.groupValues[1], math)
                out.setSpan(ForegroundColorSpan(Color.parseColor("#6E727A")), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                i++; continue
            }

            // 无序列表 - * +
            val bullet = Regex("^(\\s*)[-*+]\\s+(.*)$").find(line)
            if (bullet != null) {
                out.append(bullet.groupValues[1]).append("•  ")
                appendInline(out, bullet.groupValues[2], math)
                i++; continue
            }

            // 有序列表 1.
            val ordered = Regex("^(\\s*)(\\d+)[.)]\\s+(.*)$").find(line)
            if (ordered != null) {
                out.append(ordered.groupValues[1]).append(ordered.groupValues[2]).append(". ")
                appendInline(out, ordered.groupValues[3], math)
                i++; continue
            }

            appendInline(out, line, math)
            i++
        }
        return out
    }

    /**
     * 尝试从 lines[start] 起识别一段独立公式（$$ 或 \[ 开头），命中则排版并返回消费的行数；否则返回 0。
     * 同行 `$$x$$` 直接吃下；跨行则收集到闭合标记，未闭合（流式进行中）返回 0 交回逐行原样显示。
     */
    private fun tryDisplayMath(lines: List<String>, start: Int, out: SpannableStringBuilder, math: MathResolver): Int {
        val t = lines[start].trim()
        val open = when {
            t.startsWith("$$") -> "$$"
            t.startsWith("\\[") -> "\\["
            else -> return 0
        }
        val close = if (open == "$$") "$$" else "\\]"
        val rest = t.substring(open.length)
        if (rest.length >= close.length && rest.endsWith(close)) {
            appendMath(out, t, rest.substring(0, rest.length - close.length), true, math)
            return 1
        }
        val sb = StringBuilder(rest)
        val orig = StringBuilder(t)
        var j = start + 1
        while (j < lines.size) {
            val l = lines[j].trim()
            if (l.length >= close.length && l.endsWith(close)) {
                sb.append('\n').append(l.substring(0, l.length - close.length))
                orig.append('\n').append(l)
                appendMath(out, orig.toString(), sb.toString(), true, math)
                return j - start + 1
            }
            sb.append('\n').append(lines[j])
            orig.append('\n').append(lines[j])
            j++
        }
        return 0
    }

    /**
     * 追加一个公式：把图片 span 覆盖在**原始 LaTeX 源码**（含定界符）上，而非占位符——
     * 这样显示是排版图片，复制/选中拿到的仍是 `$…$` 源码。无法渲染时仅原样回退文本。
     */
    private fun appendMath(out: SpannableStringBuilder, original: String, latex: String, block: Boolean, math: MathResolver) {
        val st = out.length
        out.append(original)
        val d = math(latex.trim(), block)
        if (d != null) out.setSpan(VImageSpan(d), st, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }

    /** 行内语法：`code`、**bold**、*italic*、[text](url)、![alt](url)，以及 $…$ / \(…\) / 同行 $$…$$ / \[…\]。 */
    private fun appendInline(out: SpannableStringBuilder, text: String, math: MathResolver?) {
        var i = 0
        val n = text.length
        while (i < n) {
            val ch = text[i]
            when {
                // 行内公式 $…$ / 同行 $$…$$（转义的 \$ 不触发，按字面显示）
                ch == '$' && math != null && !(i > 0 && text[i - 1] == '\\') -> {
                    if (i + 1 < n && text[i + 1] == '$') {
                        val end = text.indexOf("$$", i + 2)
                        if (end > 0) { appendMath(out, text.substring(i, end + 2), text.substring(i + 2, end), true, math); i = end + 2; continue }
                        out.append(ch); i++
                    } else {
                        val end = text.indexOf('$', i + 1)
                        val inner = if (end > i + 1) text.substring(i + 1, end) else ""
                        val t = inner.trim()
                        // 允许定界符内侧空格（豆包/模型常用 "$ x^2 $"）。仅当内容“像公式”才排版：含字母/反斜杠命令/^_{}[] 等；
                        // 纯数字（如 "$100"、"$ 100 $"）按货币/普通文本不排版，避免误判。渲染失败仍会回退原文。
                        val looksMath = t.isNotEmpty() && !t.contains('\n') &&
                            (t.any { it.isLetter() } || t.contains('\\') || t.any { it in "^_{}[]" })
                        if (end > i + 1 && looksMath) {
                            appendMath(out, text.substring(i, end + 1), inner, false, math); i = end + 1; continue
                        }
                        out.append(ch); i++
                    }
                }
                // 行内公式 \(…\) / 同行块级 \[…\]
                ch == '\\' && math != null && i + 1 < n && (text[i + 1] == '(' || text[i + 1] == '[') -> {
                    val block = text[i + 1] == '['
                    val close = if (block) "\\]" else "\\)"
                    val end = text.indexOf(close, i + 2)
                    if (end > i + 1) { appendMath(out, text.substring(i, end + close.length), text.substring(i + 2, end), block, math); i = end + close.length; continue }
                    out.append(ch); i++
                }
                ch == '`' -> {
                    val end = text.indexOf('`', i + 1)
                    if (end > i) {
                        val start = out.length
                        out.append(text, i + 1, end)
                        out.setSpan(TypefaceSpan("monospace"), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        out.setSpan(ForegroundColorSpan(Color.parseColor("#C7254E")), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        out.setSpan(BackgroundColorSpan(Color.parseColor("#F4F0F4")), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        i = end + 1
                    } else {
                        out.append(ch); i++
                    }
                }
                ch == '*' && i + 1 < n && text[i + 1] == '*' -> {
                    val end = text.indexOf("**", i + 2)
                    if (end > i + 1) {
                        val start = out.length
                        appendInline(out, text.substring(i + 2, end), math)
                        out.setSpan(StyleSpan(Typeface.BOLD), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        i = end + 2
                    } else {
                        out.append(ch); i++
                    }
                }
                ch == '*' || ch == '_' -> {
                    val end = text.indexOf(ch, i + 1)
                    if (end > i) {
                        val start = out.length
                        appendInline(out, text.substring(i + 1, end), math)
                        out.setSpan(StyleSpan(Typeface.ITALIC), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        i = end + 1
                    } else {
                        out.append(ch); i++
                    }
                }
                ch == '!' && i + 1 < n && text[i + 1] == '[' -> {
                    val m = Regex("^!\\[([^\\]]*)\\]\\(([^)]*)\\)").find(text.substring(i))
                    if (m != null) {
                        val start = out.length
                        out.append("[图：").append(m.groupValues[1].ifEmpty { "图片" }).append("]")
                        out.setSpan(ForegroundColorSpan(Color.parseColor("#007AFF")), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        i += m.value.length
                    } else {
                        out.append(ch); i++
                    }
                }
                ch == '[' -> {
                    val m = Regex("^\\[([^\\]]*)\\]\\(([^)]*)\\)").find(text.substring(i))
                    if (m != null) {
                        val start = out.length
                        out.append(m.groupValues[1])
                        out.setSpan(URLSpan(m.groupValues[2]), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        out.setSpan(ForegroundColorSpan(Color.parseColor("#007AFF")), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        i += m.value.length
                    } else {
                        out.append(ch); i++
                    }
                }
                else -> {
                    out.append(ch); i++
                }
            }
        }
    }

    /** 行内图片：按基线附近垂直居中，使公式与正文行高协调（不像 ALIGN_BOTTOM 那样整体上浮）。 */
    private class VImageSpan(private val d: Drawable) : DynamicDrawableSpan() {
        init { d.setBounds(0, 0, d.intrinsicWidth, d.intrinsicHeight) }
        override fun getDrawable(): Drawable = d
        override fun getSize(paint: Paint, text: CharSequence, start: Int, end: Int, fm: Paint.FontMetricsInt?): Int {
            val h = d.bounds.height()
            if (fm != null) {
                val a = -(h * 0.72f).toInt()
                fm.ascent = a; fm.descent = h + a
                fm.top = fm.ascent; fm.bottom = fm.descent
            }
            return d.bounds.width()
        }
    }
}

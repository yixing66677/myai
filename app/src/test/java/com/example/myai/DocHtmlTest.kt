package com.example.myai

import com.example.myai.util.CompoundFile
import com.example.myai.util.DocBinary
import com.example.myai.util.DocHtml
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * .doc（Word 97-2003）解析回归：样本走完整链路 CompoundFile → 片表 → PAPX/CHPX → HTML。
 *
 * 断的是**通用规则**：压缩片按 cp1252 解出弯引号、未压缩片解出俄文、
 * 表格单元格线性排成一行、图片必须变成 `<img>` 而不是空框，正文里不许混进控制字符。
 * 这些换一份同格式的 .doc 也成立，不是某份文件的特判。
 */
class DocHtmlTest {

    private val dir = File("E:/AndroidProject/myai/.scratch/samples")

    private fun open(name: String): DocBinary {
        val f = File(dir, name)
        assertTrue("样本不存在：$name", f.isFile)
        val doc = DocBinary.open(CompoundFile.open(f.readBytes()))
        assertNotNull("$name 应能打开", doc)
        return doc!!
    }

    @Test
    fun 所有样本都能打开且正文非空() {
        val docs = dir.listFiles()?.filter { it.extension == "doc" } ?: emptyList()
        assertTrue("样本目录里没有 .doc", docs.isNotEmpty())
        for (f in docs) {
            val d = DocBinary.open(CompoundFile.open(f.readBytes()))
            assertNotNull("${f.name} 应能打开", d)
            assertTrue("${f.name} 正文不该为空", d!!.text.isNotEmpty())
            val out = d.html(200)
            // 纯图片稿（只有 0x01 占位、没有正文文字）允许 0 页，但必须如实说明图没画出来。
            val hasText = d.text.any { it.isLetterOrDigit() }
            if (hasText) assertTrue("${f.name} 至少排出一页", out.pages >= 1)
            if (!hasText) assertTrue("${f.name} 没有正文时要点明图没画", d.warnings.any { it.contains("图") })
            assertEquals("${f.name} 的 .slide 个数要和页数一致", out.pages,
                Regex("<div class=\"slide\"").findAll(out.html).count())
        }
    }

    @Test
    fun 压缩片按cp1252解出弯引号() {
        val d = open("47304.doc")
        assertTrue("正文应含 \"a “test”\"（原稿里就是双空格，不裁）", d.text.contains("a “test”"))
        // 0x91..0x94 是 cp1252 的弯引号，按 Latin-1 解会变成控制字符。
        assertTrue("弯引号应按 cp1252 解成 ’/“/”", d.text.any { it in '‘'..'”' })
    }

    @Test
    fun 未压缩片解出俄文() {
        val d = open("52420.doc")
        assertTrue("正文应含西里尔字母", d.text.any { it in '\u0400'..'\u04FF' })
    }

    @Test
    fun 大文档正文与图片交代清楚() {
        val d = open("53379.doc")
        assertTrue("正文应有几万字（实际 ${d.text.length}）", d.text.length > 30_000)
        val out = d.html(400)
        assertTrue("应排出页", out.pages > 1)
        // 内嵌图能解就出 <img>；解不出（浮动/OLE 图）必须在 warnings 里点名，不许闷声丢。
        assertTrue("图要么画出来要么点名", out.html.contains("<img") || out.html.contains("<svg") || d.warnings.any { it.contains("张图没画出来") })
        assertTrue("HTML 必须声明 UTF-8", out.html.startsWith("<meta charset=\"utf-8\">"))
    }

    @Test
    fun 表格按单元格还原成真表格() {
        val d = open("innertable.doc")
        val out = d.html(50)
        assertTrue("表格应排成 <table>", out.html.contains("<table class=\"dtb\""))
        assertTrue("应有单元格 <td>", out.html.contains("<td"))
        assertTrue("表格文字不能丢", listOf("A", "B", "C", "F", "J").all { out.html.contains(">$it<") || out.html.contains("$it") })
        assertTrue("表格外的正文照样排", out.html.contains("<p class=\"p\""))
    }

    @Test
    fun 列表与缩进进得去() {
        val d = open("lists-margins.doc")
        val out = d.html(50)
        assertTrue("列表项应带圆点", out.html.contains("&#8226;"))
        assertTrue("列表项文字不能丢", out.html.contains("Tab stops at"))
    }

    @Test
    fun 正文里不留控制字符() {
        for (name in listOf("47304.doc", "52420.doc", "53379.doc", "lists-margins.doc", "saved-by-table.doc")) {
            val out = open(name).html(400)
            val body = out.html.substringAfter("</style>")
            for (ch in body) {
                assertTrue("$name 漏了控制字符 U+%04X".format(ch.code),
                    ch == '\n' || ch == '\r' || ch == '\t' || ch.code >= 0x20)
            }
        }
    }
}
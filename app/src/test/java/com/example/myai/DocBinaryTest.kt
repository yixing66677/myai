package com.example.myai

import com.example.myai.util.CompoundFile
import com.example.myai.util.DocBinary
import com.example.myai.util.MetaText
import com.example.myai.util.PptBinary
import com.example.myai.util.SvgSanitizer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

class DocBinaryTest {

    private fun shape(
        geom: Int,
        props: Map<Int, Int> = emptyMap(),
        complex: Map<Int, ByteArray> = emptyMap(),
        rect: Boolean = true
    ): PptBinary.EscherShape = PptBinary.EscherShape(
        rec = PptBinary.Rec(0, 0, 0, 0, 0, emptyList()),
        id = 1, flags = 0,
        left = 0, top = 0, right = if (rect) 800 else 0, bottom = if (rect) 800 else 0,
        hasRect = rect, props = props + (0x380 to geom), blips = emptyMap(), complex = complex,
        phType = -1, phIdx = 0, exObjRef = 0
    )

    @Test
    fun 符号字体码位翻成图标而不是字母() {
        assertEquals("●✓✗", DocBinary.normalizeSymbolText("Wingdings", "l\u00A8\u00F8"))
        assertEquals("αβ", DocBinary.normalizeSymbolText("Symbol", "ab"))
        assertEquals("□", DocBinary.normalizeSymbolText("Webdings", "x"))
        assertEquals("normal", DocBinary.normalizeSymbolText("Arial", "normal"))
    }

    @Test
    fun 圆柱用顶椭圆和侧壁路径且不依赖渐变id() {
        val svg = DocBinary.vectorShapeSvg(shape(12, mapOf(
            PptBinary.P_FILL_COLOR to 0xD59B5B,
            PptBinary.P_LINE_COLOR to 0x00365D9E
        )))!!
        assertTrue(svg.contains("<path"))
        assertTrue(svg.contains("<ellipse"))
        assertTrue(svg.contains("#5B9BD5"))
        // 圆柱允许自带明暗渐变（WPS/Word 的圆柱就是立体的），但必须自包含：
        // 引用的每个 url(#id) 都得在同一份 SVG 里定义，不能指向外部/上一次的 id。
        val refs = Regex("url\\(#([A-Za-z0-9_.-]+)\\)").findAll(svg).map { it.groupValues[1] }.toList()
        assertTrue(refs.isNotEmpty())
        for (r in refs) assertTrue("渐变 $r 没有自带定义", svg.contains("id=\"$r\""))
        assertFalse(svg.contains("id=\"cyl\""))
    }

    @Test
    fun 自定义几何画成路径而不是矩形() {
        val vb = ByteBuffer.allocate(6 + 4 * 4).order(ByteOrder.LITTLE_ENDIAN)
        vb.position(6)
        listOf(0 to 0, 100 to 0, 100 to 100, 0 to 100).forEach { (x, y) ->
            vb.putShort(x.toShort()); vb.putShort(y.toShort())
        }
        val sg = ByteBuffer.allocate(6 + 5 * 2).order(ByteOrder.LITTLE_ENDIAN)
        sg.position(6)
        listOf(0x4000, 0x0001, 0x0001, 0x0001, 0x8000).forEach { sg.putShort(it.toShort()) }
        val svg = DocBinary.vectorShapeSvg(shape(99, mapOf(
            PptBinary.P_GEOM_RIGHT to 100,
            PptBinary.P_GEOM_BOTTOM to 100,
            PptBinary.P_FILL_COLOR to 0xD59B5B,
            PptBinary.P_LINE_COLOR to 0x00365D9E
        ), mapOf(
            PptBinary.P_GEOM_VERTICES to vb.array(),
            PptBinary.P_GEOM_SEGMENTS to sg.array()
        )))!!
        assertTrue(svg.contains("<path"))
        assertTrue(svg.contains("M0.00 0.00L"))
        assertTrue(svg.contains("Z"))
        assertFalse(svg.contains("<rect"))
    }

    @Test
    fun 指定文档能解析并保留矢量或图片内容() {
        val f = File("../.scratch/new-doc-sample.doc")
        assertTrue("指定样本不存在：${f.absolutePath}", f.isFile)
        val doc = DocBinary.open(CompoundFile.open(f.readBytes()))
        assertNotNull(doc)
        val out = doc!!.html(50)
        assertTrue("指定样本应排出至少一页", out.pages > 0)
        assertTrue("指定样本应保留 SVG/图片，不能只剩文字说明",
            doc.paragraphs.any { p -> p.spans.any { it.image != null } })
    }

    /** 真机 p01 糊字的根因：文字记录的位置取错了格子，整张图表的标签全叠在同一点。 */
    @Test
    fun 图表emf的文字各回各自位置() {
        val f = File("../.scratch/new-doc-sample.doc")
        assertTrue(f.isFile)
        val doc = DocBinary.open(CompoundFile.open(f.readBytes()))!!
        val uri = doc.paragraphs.flatMap { it.spans }.mapNotNull { it.image }
            .firstOrNull { it.startsWith("data:image/emf") }
        assertNotNull("样本里应有一张 EMF", uri)
        val data = MetaText.unpack(java.util.Base64.getDecoder().decode(uri!!.substringAfter(",")))!!
        val snips = MetaText.emf(data).filter { it.text.isNotBlank() }
        println("== emf texts (${snips.size}) ==")
        snips.forEach { println("   [${it.x},${it.y} ${it.bw}x${it.bh}] ${it.text.replace("\n", "\\n")}") }
        assertTrue("应抠出至少 10 条标签，实际 ${snips.size}", snips.size >= 10)
        val distinct = snips.map { "${it.x},${it.y}" }.distinct().size
        assertTrue("标签不能叠在同一点（distinct=$distinct/${snips.size}）", distinct >= snips.size * 3 / 4)
        assertTrue("记录应带出自己的文字框（字号按框高）：${snips.count { it.bw > 0 && it.bh > 0 }}/${snips.size}",
            snips.count { it.bw > 0 && it.bh > 0 } >= snips.size / 2)
    }

    @Test
    fun 字体表能从真实doc读出字体名() {
        val f = File("../.scratch/samples/53379.doc")
        assertTrue(f.isFile)
        val cf = CompoundFile.open(f.readBytes())
        val fonts = DocBinary.fontNames(cf.read("WordDocument")!!, cf.read("1Table")!!)
        assertTrue("字体表应至少解出 Times New Roman/Arial：$fonts", fonts.any { it.contains("Times") || it.contains("Arial") })
        val doc = DocBinary.open(cf)!!
        assertTrue("CHPX 应带出字体名：${doc.paragraphs.flatMap { it.spans }.mapNotNull { it.fontName }.distinct()}",
            doc.paragraphs.flatMap { it.spans }.any { !it.fontName.isNullOrBlank() })
    }

    @Test
    fun svg尺寸和负矩形统一到viewbox坐标系() {
        val clean = SvgSanitizer.sanitize(
            """<svg xmlns="http://www.w3.org/2000/svg" width="100%" height="100%" viewBox="0 0 120 80">""" +
                """<rect x="0" y="0" width="-5" height="10"/></svg>"""
        )
        assertTrue(clean.contains("width=\"120.0\""))
        assertTrue(clean.contains("height=\"80.0\""))
        assertTrue(clean.contains("x=\"-5.0\""))
        assertTrue(clean.contains("width=\"5.0\""))
    }
}

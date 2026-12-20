package com.example.myai

import com.example.myai.util.PptxCanvasRenderer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import com.example.myai.util.parseOoxmlXml

/**
 * ECMA-376 颜色变换（lumMod/lumOff/tint/shade/alpha）。
 *
 * 起因：shapes.pptx 表头写的是 `accent1 + lumMod 20000 + lumOff 80000`（Office 的「Accent 1，20% 变亮」），
 * 原实现一个变换子元素都不认，直接画成正蓝底配黑字。判据用 Office 自己的浅色调色板值（DCE6F2 一档）当参照，
 * 允许每通道 ±6 的误差（HSL 折算和它的差异）。
 */
class PptxColorModTest {

    // 用生产同一个解析入口（namespaceAware=true），否则 localName 拿不到、测的就不是同一条代码路径。
    private fun colorOf(xml: String) = parseOoxmlXml(xml.toByteArray()).documentElement

    private fun assertClose(expected: Int, actual: Int, msg: String) {
        for (shift in intArrayOf(16, 8, 0)) {
            val e = expected shr shift and 0xFF; val a = actual shr shift and 0xFF
            assertTrue("$msg 通道 $shift 差太大：期望 $e 实得 $a", kotlin.math.abs(e - a) <= 6)
        }
    }

    @Test
    fun 明度调制按Office浅色调色板() {
        val c = colorOf("<a:schemeClr xmlns:a=\"http://schemas.openxmlformats.org/drawingml/2006/main\" val=\"accent1\">" +
            "<a:lumMod val=\"20000\"/><a:lumOff val=\"80000\"/></a:schemeClr>")
        val got = PptxCanvasRenderer.applyMods(0xFF4F81BD.toInt(), c)
        assertClose(0xFFDCE6F2.toInt(), got, "accent1 20% 变亮")
        assertEquals("不该动透明通道", 0xFF, got shr 24 and 0xFF)
    }

    @Test
    fun 没有任何变换子元素时原样返回() {
        val c = colorOf("<a:srgbClr xmlns:a=\"http://schemas.openxmlformats.org/drawingml/2006/main\" val=\"FF0000\"/>")
        assertEquals(0xFFFF0000.toInt(), PptxCanvasRenderer.applyMods(0xFFFF0000.toInt(), c))
    }

    @Test
    fun tint混白shade混黑() {
        val t = colorOf("<a:srgbClr xmlns:a=\"http://schemas.openxmlformats.org/drawingml/2006/main\" val=\"000000\">" +
            "<a:tint val=\"50000\"/></a:srgbClr>")
        assertClose(0xFF7F7F7F.toInt(), PptxCanvasRenderer.applyMods(0xFF000000.toInt(), t), "黑加 50% tint")
        val s = colorOf("<a:srgbClr xmlns:a=\"http://schemas.openxmlformats.org/drawingml/2006/main\" val=\"FFFFFF\">" +
            "<a:shade val=\"50000\"/></a:srgbClr>")
        assertClose(0xFF7F7F7F.toInt(), PptxCanvasRenderer.applyMods(0xFFFFFFFF.toInt(), s), "白加 50% shade")
    }

    @Test
    fun tint百分之四十保留原色四成() {
        val c = colorOf("<a:srgbClr xmlns:a=\"http://schemas.openxmlformats.org/drawingml/2006/main\" val=\"4F81BD\"><a:tint val=\"40000\"/></a:srgbClr>")
        assertClose(0xFFB9CDE5.toInt(), PptxCanvasRenderer.applyMods(0xFF4F81BD.toInt(), c), "tint 40000")
    }

    @Test
    fun alpha改透明通道() {
        val a = colorOf("<a:srgbClr xmlns:a=\"http://schemas.openxmlformats.org/drawingml/2006/main\" val=\"4F81BD\">" +
            "<a:alpha val=\"40000\"/></a:srgbClr>")
        val got = PptxCanvasRenderer.applyMods(0xFF4F81BD.toInt(), a)
        assertEquals("40% 不透明 ≈ 102", 102, got shr 24 and 0xFF)
        assertEquals("底色不该变", 0x4F81BD, got and 0xFFFFFF)
    }
}

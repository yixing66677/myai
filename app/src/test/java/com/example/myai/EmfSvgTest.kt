package com.example.myai

import com.example.myai.util.EmfSvg
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EmfSvgTest {

    private fun le16(b: ByteArray, at: Int, v: Int) {
        b[at] = v.toByte(); b[at + 1] = (v shr 8).toByte()
    }

    private fun le32(b: ByteArray, at: Int, v: Int) {
        b[at] = v.toByte(); b[at + 1] = (v shr 8).toByte()
        b[at + 2] = (v shr 16).toByte(); b[at + 3] = (v shr 24).toByte()
    }

    @Test
    fun 纯文字emf也生成非零viewBox() {
        val header = ByteArray(88)
        le32(header, 0, 1); le32(header, 4, 88)
        le32(header, 16, 100); le32(header, 20, 100)
        le32(header, 32, 100); le32(header, 36, 100)
        le32(header, 40, 0x464D4520.toInt())

        val text = ByteArray(64)
        le32(text, 0, 108); le32(text, 4, text.size)
        le32(text, 8, 1)                 // EMR_SMALLTEXTOUT：UTF-16
        le32(text, 24, 5); le32(text, 28, 7)
        le32(text, 40, 1); le32(text, 44, 48)
        le16(text, 48, 'A'.code)

        val eof = ByteArray(20)
        le32(eof, 0, 14); le32(eof, 4, eof.size)
        val out = EmfSvg.svg(header + text + eof)
        assertNotNull(out)
        out!!
        assertEquals("A", out.texts.single().text)
        val vb = Regex("viewBox=\"([^\"]+)\"").find(out.svg)!!.groupValues[1]
            .split(Regex("\\s+")).map { it.toDouble() }
        assertEquals(4, vb.size)
        assertTrue("纯文字 EMF 不能生成 0 宽/0 高画幅", vb[2] > 0.0 && vb[3] > 0.0)
    }

    private fun emfHeader(w: Int, h: Int): ByteArray {
        val header = ByteArray(88)
        le32(header, 0, 1); le32(header, 4, 88)
        le32(header, 16, w); le32(header, 20, h)
        le32(header, 32, w); le32(header, 36, h)
        le32(header, 40, 0x464D4520.toInt())
        return header
    }

    private val eofRec: ByteArray
        get() = ByteArray(20).also { le32(it, 0, 14); le32(it, 4, it.size) }

    /**
     * Word/PowerPoint 97 图表 EMF 的**实测**摆法（从 new-doc-sample.doc 的图表记录头 100 字节抄下来）：
     * 记录头后多塞 32 字节，外框在 +8..+23、nCount 在 +44、串偏移在 +48（＝76）、Dx 偏移在 +72。
     */
    private fun extTextRec(left: Int, top: Int, right: Int, bottom: Int, text: String): ByteArray {
        val n = text.length
        var size = 76 + n * 2 + n * 4
        if (size % 4 != 0) size += 4 - size % 4
        val b = ByteArray(size)
        le32(b, 0, 84); le32(b, 4, size)
        le32(b, 8, left); le32(b, 12, top); le32(b, 16, right); le32(b, 20, bottom)
        le32(b, 24, 2); le32(b, 40, 264); le32(b, 44, n); le32(b, 48, 76)
        for (i in 64 until 72) b[i] = -1
        le32(b, 72, 76 + n * 2)
        text.forEachIndexed { i, ch -> le16(b, 76 + i * 2, ch.code) }
        for (i in 0 until n) le32(b, 76 + n * 2 + i * 4, 180)
        return b
    }

    /** [MS-EMF] 2.3.2.36 字面摆法：ptlRef(+8) eFormat(+16) nCount(+20) offDx(+24) rclFrame(+28) 串(+44) Dx。 */
    private fun specTextRec(x: Int, y: Int, text: String): ByteArray {
        val n = text.length
        val size = 52 + n * 4
        val b = ByteArray(size)
        le32(b, 0, 84); le32(b, 4, size)
        le32(b, 8, x); le32(b, 12, y); le32(b, 16, 0); le32(b, 20, n); le32(b, 24, 44)
        le32(b, 28, x - 10); le32(b, 32, y - 12); le32(b, 36, x + 60); le32(b, 40, y)
        text.forEachIndexed { i, ch -> le16(b, 44 + i * 2, ch.code) }
        for (i in 0 until n) le32(b, 52 + i * 4, 180)
        return b
    }

    /**
     * 图表标签必须各回各的外框：早先位置取 +36/+40（实测那两格是 0 和一个字体号），
     * 一份图表 15 条标签全叠在同一点，真机 p01 就糊成一块黑。
     */
    @Test
    fun 实测摆法的文字按各自外框落位且字号随框高() {
        val out = EmfSvg.svg(emfHeader(500, 300) +
            extTextRec(207, 16, 281, 34, "图表标题") +
            extTextRec(82, 239, 105, 250, "一月") +
            extTextRec(189, 239, 212, 250, "二月") + eofRec)
        assertNotNull(out)
        val ts = out!!.texts
        assertEquals(3, ts.size)
        assertEquals("图表标题", ts[0].text)
        assertEquals("一月", ts[1].text)
        assertEquals(3, ts.map { "${it.x}|${it.y}" }.distinct().size)
        assertEquals(207.0, ts[0].x, 0.01)
        assertTrue("基线得落在自己的外框里", ts[0].y in 16.0..34.0)
        assertTrue("基线得落在自己的外框里", ts[1].y in 239.0..250.0)
        assertEquals("标题 18、刻度 11：字号该随各自框高", 18.0, ts[0].size, 0.01)
        assertEquals(11.0, ts[1].size, 0.01)
    }

    @Test
    fun 规范摆法的文字取ptlRef() {
        val out = EmfSvg.svg(emfHeader(500, 300) + specTextRec(120, 200, "ABC") + eofRec)
        assertNotNull(out)
        val t = out!!.texts.single()
        assertEquals("ABC", t.text)
        assertEquals(120.0, t.x, 0.01)
        // 没给外框 → 沿用整张图的统一字号（300/24），行为与改动前一致。
        assertEquals(200.0 + 300.0 / 24.0, t.y, 0.01)
    }
}

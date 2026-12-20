package com.example.myai.util

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

class XlsRichTest {

    private val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte()) + ByteArray(3000) { (it % 251).toByte() } +
        byteArrayOf(0xFF.toByte(), 0xD9.toByte())

    /** OfficeArt：DggContainer 里包一个 JPEG Blip（UID16 + tag + 数据）。 */
    private fun officeArtWithBlip(data: ByteArray, recType: Int = 0xF01C): ByteArray {
        val blipBody = ByteArray(16) + byteArrayOf(0xFF.toByte()) + data
        val blip = rec(0x0000, recType, blipBody)
        return rec(0x000F, 0xF000, blip)
    }

    private fun rec(ver: Int, type: Int, body: ByteArray): ByteArray {
        val o = ByteArrayOutputStream()
        o.write(ver and 0xFF); o.write((ver ushr 8) and 0xFF)
        o.write(type and 0xFF); o.write((type ushr 8) and 0xFF)
        val n = body.size
        o.write(n and 0xFF); o.write((n ushr 8) and 0xFF); o.write((n ushr 16) and 0xFF); o.write((n ushr 24) and 0xFF)
        o.write(body)
        return o.toByteArray()
    }

    /** 把 OfficeArt 流按 BIFF8 的 8224 字节分节写成 MSODRAWINGGROUP + CONTINUE。 */
    private fun workbookWith(art: ByteArray, charts: Int = 0): ByteArray {
        val o = ByteArrayOutputStream()
        repeat(charts) {
            val bof = byteArrayOf(0x00, 0x06, 0x20, 0x00, 0x00, 0x00, 0x00, 0x00)
            o.write(byteArrayOf(0x09, 0x08, bof.size.toByte(), 0x00)); o.write(bof)
        }
        var at = 0
        var first = true
        while (at < art.size) {
            val n = minOf(8224, art.size - at)
            val type = if (first) 0x00EB else 0x003C
            o.write(type and 0xFF); o.write((type ushr 8) and 0xFF)
            o.write(n and 0xFF); o.write((n ushr 8) and 0xFF)
            o.write(art, at, n)
            at += n
            first = false
        }
        return o.toByteArray()
    }

    @Test
    fun `CONTINUE 分节拼回后 JPEG 字节完全一致`() {
        val art = officeArtWithBlip(jpeg)
        val r = XlsRich.analyze(workbookWith(art), "表.xls")
        assertEquals(1, r.images.size)
        assertEquals("image/jpeg", r.images[0].mediaType)
        val got = java.util.Base64.getDecoder().decode(r.images[0].base64)
        assertArrayEquals("图片字节应和原 JPEG 一致（拼接不能带进记录头）", jpeg, got)
        assertTrue("没有图表时不应标记图表快照", !XlsRich.isChartSnapshot(r.images[0]))
    }

    @Test
    fun `有图表 BOF 时快照被标记为图表`() {
        val art = officeArtWithBlip(jpeg)
        val r = XlsRich.analyze(workbookWith(art, charts = 2), "表.xls")
        assertEquals(1, r.images.size)
        assertTrue(XlsRich.isChartSnapshot(r.images[0]))
        assertTrue(r.notes.any { it.contains("图表") })
    }

    @Test
    fun `矢量 Blip 只计数不出图`() {
        val wmf = byteArrayOf(0xD7.toByte(), 0xCD.toByte(), 0xC6.toByte(), 0x9A.toByte()) + ByteArray(3000)
        val r = XlsRich.analyze(workbookWith(officeArtWithBlip(wmf, 0xF01A)), "表.xls")
        assertEquals(0, r.images.size)
        assertTrue(r.notes.any { it.contains("矢量图") })
    }
}
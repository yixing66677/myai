package com.example.myai

import com.example.myai.util.DibPng
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.util.Base64
import javax.imageio.ImageIO

/**
 * 内嵌 DIB → PNG：用合成的 24 位/8 位图验「像素位置、上下方向、调色板」，
 * 再用 ImageIO 把 PNG 解回来逐点比色（编码器自己写的，不能只信自己）。
 */
class DibPngTest {

    private fun le16(b: ByteArray, at: Int, v: Int) {
        b[at] = v.toByte(); b[at + 1] = (v shr 8).toByte()
    }
    private fun le32(b: ByteArray, at: Int, v: Int) {
        b[at] = v.toByte(); b[at + 1] = (v shr 8).toByte()
        b[at + 2] = (v shr 16).toByte(); b[at + 3] = (v shr 24).toByte()
    }

    /** 24 位、底朝上、行 4 字节对齐。 */
    private fun dib24(w: Int, h: Int, rows: Array<IntArray>): ByteArray {
        val stride = (w * 3 + 3) / 4 * 4
        val out = ByteArray(40 + stride * h)
        le32(out, 0, 40); le32(out, 4, w); le32(out, 8, h)
        le16(out, 12, 1); le16(out, 14, 24); le32(out, 16, 0)
        le32(out, 20, stride * h)
        for (r in 0 until h) {
            // DIB 的 y=0 是最后一行
            val src = rows[h - 1 - r]
            val at = 40 + r * stride
            for (c in 0 until w) {
                val px = src[c]
                out[at + c * 3] = (px and 0xFF).toByte()             // B
                out[at + c * 3 + 1] = ((px shr 8) and 0xFF).toByte() // G
                out[at + c * 3 + 2] = ((px shr 16) and 0xFF).toByte()// R
            }
        }
        return out
    }

    private fun decode(uri: String): java.awt.image.BufferedImage {
        val b64 = uri.substringAfter("base64,")
        return ImageIO.read(ByteArrayInputStream(Base64.getDecoder().decode(b64)))
    }

    @Test
    fun 二十四位位图像素位置与方向正确() {
        val red = 0xFF0000; val green = 0x00FF00; val blue = 0x0000FF; val white = 0xFFFFFF
        val dib = dib24(3, 2, arrayOf(intArrayOf(red, green, blue), intArrayOf(white, 0, 0)))
        val o = DibPng.png(dib, 0, dib.size)
        assertNotNull("24 位 DIB 应能解码", o)
        assertEquals(3, o!!.width); assertEquals(2, o.height)
        val img = decode(o.uri)
        assertEquals(3, img.width); assertEquals(2, img.height)
        assertEquals(red, img.getRGB(0, 0) and 0xFFFFFF)
        assertEquals(green, img.getRGB(1, 0) and 0xFFFFFF)
        assertEquals(blue, img.getRGB(2, 0) and 0xFFFFFF)
        assertEquals(white, img.getRGB(0, 1) and 0xFFFFFF)
    }

    @Test
    fun 八位调色板位图查对颜色() {
        val w = 2; val h = 1
        val stride = 4
        val out = ByteArray(40 + 256 * 4 + stride * h)
        le32(out, 0, 40); le32(out, 4, w); le32(out, 8, h)
        le16(out, 12, 1); le16(out, 14, 8); le32(out, 16, 0)
        le32(out, 32, 256)
        // 调色板 0 = 红，1 = 绿（BGRA 顺序）
        out[40 + 2] = 0xFF.toByte()
        out[40 + 4 + 1] = 0xFF.toByte()
        val at = 40 + 256 * 4
        out[at] = 0; out[at + 1] = 1
        val o = DibPng.png(out, 0, out.size)
        assertNotNull(o)
        val img = decode(o!!.uri)
        assertEquals(0xFF0000, img.getRGB(0, 0) and 0xFFFFFF)
        assertEquals(0x00FF00, img.getRGB(1, 0) and 0xFFFFFF)
    }

    @Test
    fun 头和像素分开存放也能拼上() {
        val w = 2; val h = 1
        val stride = 8
        val head = ByteArray(40)
        le32(head, 0, 40); le32(head, 4, w); le32(head, 8, h)
        le16(head, 12, 1); le16(head, 14, 24)
        val bits = ByteArray(stride)
        // 蓝、白（底朝上，只有一行）
        bits[0] = 0xFF.toByte()
        bits[3] = 0xFF.toByte(); bits[4] = 0xFF.toByte(); bits[5] = 0xFF.toByte()
        val buf = head + ByteArray(10) + bits
        val o = DibPng.png(buf, 0, 40, 50, bits.size)
        assertNotNull(o)
        val img = decode(o!!.uri)
        assertEquals(0x0000FF, img.getRGB(0, 0) and 0xFFFFFF)
        assertEquals(0xFFFFFF, img.getRGB(1, 0) and 0xFFFFFF)
    }

    @Test
    fun 认不出的就明说认不出() {
        assertNull("RLE 压缩不解", DibPng.png(ByteArray(200).also {
            le32(it, 0, 40); le32(it, 4, 4); le32(it, 8, 4); le16(it, 12, 1); le16(it, 14, 8); le32(it, 16, 1)
        }, 0, 200))
        assertNull("头不完整", DibPng.png(ByteArray(20), 0, 20))
        assertTrue(true)
    }
}
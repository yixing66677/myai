package com.example.myai

import com.example.myai.util.EmfSvg
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * EMF 贝塞尔/折线续画：自己拼一份最小 EMF（只放一条 POLYBEZIER16 或 POLYLINETO16），
 * 断言重放结果里出现 C（三阶曲线）/从当前点起的 L，而不是被当成「跳过」。
 */
class EmfBezierTest {

    private fun le16(b: ByteArray, at: Int, v: Int) {
        b[at] = v.toByte(); b[at + 1] = (v shr 8).toByte()
    }
    private fun le32(b: ByteArray, at: Int, v: Int) {
        b[at] = v.toByte(); b[at + 1] = (v shr 8).toByte()
        b[at + 2] = (v shr 16).toByte(); b[at + 3] = (v shr 24).toByte()
    }

    private fun header(): ByteArray {
        val d = ByteArray(88)
        le32(d, 0, 1); le32(d, 4, 88)
        le32(d, 8, 0); le32(d, 12, 0); le32(d, 16, 100); le32(d, 20, 100)
        le32(d, 24, 0); le32(d, 28, 0); le32(d, 32, 100); le32(d, 36, 100)
        le32(d, 40, 0x464D4520)
        return d
    }

    /** 路径记录：type + size + Bounds(16) + nCount + 点（各 4 字节宽的 16 位点）。 */
    private fun pathRec(type: Int, pts: IntArray): ByteArray {
        val n = pts.size / 2
        val rec = ByteArray(28 + n * 4)
        le32(rec, 0, type); le32(rec, 4, rec.size)
        le32(rec, 24, n)                      // count 在 a+16（a=pos+8）
        for (i in 0 until n) {
            le16(rec, 28 + i * 4, pts[i * 2])
            le16(rec, 30 + i * 4, pts[i * 2 + 1])
        }
        return rec
    }

    private fun eofRec(): ByteArray {
        val r = ByteArray(20)
        le32(r, 0, 14); le32(r, 4, 20)
        return r
    }

    @Test
    fun 三阶贝塞尔按控制点画成曲线() {
        val e = header() + pathRec(85, intArrayOf(0, 0, 10, 0, 20, 10, 30, 10)) + eofRec()
        val out = EmfSvg.svg(e)
        assertNotNull(out)
        val svg = out!!.svg
        assertTrue("应该是 path 曲线: $svg", svg.contains("<path"))
        assertTrue("应有三阶曲线 C 段: $svg", svg.contains("C"))
        assertTrue("终点应落在 30,10: $svg", svg.contains("30.0 10.0"))
        assertTrue("点数不成 3n+1 之外不应被跳过", out.skipped == 0)
    }

    @Test
    fun 贝塞尔到从当前点起画() {
        // 先 MOVETOEX 到 (5,5)，再 POLYBEZIERTO16
        val mv = ByteArray(16)
        le32(mv, 0, 27); le32(mv, 4, 16); le32(mv, 8, 5); le32(mv, 12, 5)
        val e = header() + mv + pathRec(88, intArrayOf(0, 0, 10, 0, 30, 10)) + eofRec()
        val out = EmfSvg.svg(e)
        assertNotNull(out)
        val svg = out!!.svg
        assertTrue("应从当前点 5,5 起: $svg", svg.contains("M5.0 5.0C"))
    }

    @Test
    fun 折线续画从当前点起() {
        val mv = ByteArray(16)
        le32(mv, 0, 27); le32(mv, 4, 16); le32(mv, 8, 2); le32(mv, 12, 3)
        val e = header() + mv + pathRec(89, intArrayOf(10, 10, 20, 20)) + eofRec()
        val out = EmfSvg.svg(e)
        assertNotNull(out)
        val svg = out!!.svg
        assertTrue("应从当前点 2,3 起: $svg", svg.contains("M2.0 3.0L10.0 10.0L20.0 20.0"))
    }
}
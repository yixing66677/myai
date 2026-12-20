package com.example.myai

import com.example.myai.util.CompoundFile
import com.example.myai.util.PptBinary
import com.example.myai.util.PptCanvasRenderer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import kotlin.math.abs

/**
 * 标注气泡（wedge callout）的尖角数学，判据照 ECMA-376 `presetShapeDefinitions.xml` 的
 * wedgeRectCallout / wedgeRoundRectCallout 原式（POI 的 `GuideIf` 给了那几个三目/乘除运算符的准确语义）。
 *
 * 尖端来自 Escher 的 adj1/adj2（0x0147/0x0148）。customGeo.ppt 实测：形状类型不在 PPT 层 ShapeAtom
 * （整份只有一个且是垃圾值），也不在 0x0144（那是 MS-ODRAW 的「路径种类」，只有 0..4），
 * 所以主体形状只能靠形状内部名，尖端只能靠这两个 adj。
 */
class PptCalloutTest {

    private val samples = listOf(
        "E:/AndroidProject/myai/.scratch/complex-samples/customGeo.ppt",
        "E:/AndroidProject/myai/.scratch/customGeo.ppt"
    )

    @Test
    fun 尖端在框内不画尖角() {
        // p6 的 18435：w=1200 h=912，adj=19708/30725 → 尖端相对中心 (0.3007w, 0.4688h)，还在框里。
        assertNull(PptCanvasRenderer.calloutTail(1200.0, 912.0, 19708 / 65536.0, 30725 / 65536.0))
    }

    @Test
    fun 楔形底边落在尖端那一侧的下边() {
        // p36 的 76803：w=1200 h=336，adj=4572/33609 → 越过下边。
        val t = PptCanvasRenderer.calloutTail(1200.0, 336.0, 4572 / 65536.0, 33609 / 65536.0)
        assertTrue("这个尖端该在框外", t != null)
        assertEquals("底边要贴在下边上", 336.0, t!![1], 1e-9)
        assertEquals("底边两端同高", t[1], t[3], 1e-9)
        assertEquals("底边宽 = 3/12 边长", 1200.0 * 3 / 12, t[2] - t[0], 1e-9)
        assertTrue("底边在框内", t[0] >= 0 && t[2] <= 1200.0)
        assertTrue("尖端要越过下边", t[5] > 336.0)
        assertEquals("尖端 x = 中心 + adj1·w", 600.0 + 1200.0 * 4572 / 65536.0, t[4], 1e-9)
    }

    @Test
    fun 尖端偏左时底边换到左边() {
        // dxPos 折算到纵向后压过 dyPos（OOXML 的 dz<=0）→ 走竖边，底边贴在 x=0。
        val t = PptCanvasRenderer.calloutTail(1000.0, 200.0, -0.6, 0.05)
        assertTrue(t != null)
        assertEquals(0.0, t!![0], 1e-9)
        assertEquals(0.0, t[2], 1e-9)
        assertEquals("底边宽 = 3/12 高", 200.0 * 3 / 12, abs(t[3] - t[1]), 1e-9)
        assertTrue("尖端在左边外", t[4] < 0.0)
    }

    @Test
    fun adj不可信时退回默认尖端() {
        // p6 的 18435：adj 折算的尖端在框内（这份 adj 与 WPS 画的方向连符号都对不上），
        // 这时按 OOXML wedgeRoundRectCallout 的默认尖端（左下）画，保证气泡有尖头。
        val t = PptCanvasRenderer.calloutTail(768.0, 384.0, PptCanvasRenderer.DEFAULT_CALLOUT_ADJ1, PptCanvasRenderer.DEFAULT_CALLOUT_ADJ2)
        assertTrue("默认尖端该在框外", t != null)
        assertEquals("底边贴下边", 384.0, t!![1], 1e-9)
        assertTrue("尖端在下方", t[5] > 384.0)
        assertTrue("尖端偏左", t[4] < 768.0 / 2)
    }

    @Test
    fun 连接线按吸附推方向与箭头端() {
        // customGeo p17（单位 1/8 磅）：三条 Straight Arrow Connector 只带外接框，没有翻转位也没有 CnxAtom。
        val ph = PptCanvasRenderer.Peer(1, 288f, 1968f, 5472f, 2784f, false)   // 正文占位符（RL.1.2 在这里）
        val r12 = PptCanvasRenderer.Peer(2, 576f, 1152f, 2160f, 1785f, true)
        val r13 = PptCanvasRenderer.Peer(3, 3600f, 1152f, 5184f, 1785f, true)
        val r14 = PptCanvasRenderer.Peer(4, 2088f, 3014f, 3672f, 3648f, true)
        // 16：左上→右下，箭头落在右下（RL.1.2 那端）
        var e = PptCanvasRenderer.connectorEnds(9, 1368f, 1776f, 2208f, 2150f, listOf(ph, r12))
        assertEquals("16 起点 x", 1368f, e[0], 1f)
        assertEquals("16 箭头端 x", 2208f, e[2], 1f)
        assertEquals("16 箭头端 y", 2150f, e[3], 1f)
        // 17：右上→左下，箭头落在左下
        e = PptCanvasRenderer.connectorEnds(10, 3552f, 1776f, 4392f, 2150f, listOf(ph, r13))
        assertEquals("17 起点是右上", 4392f, e[0], 1f)
        assertEquals("17 箭头端是左下", 3552f, e[2], 1f)
        // 18：竖直，箭头朝上指向 RL.1.2
        e = PptCanvasRenderer.connectorEnds(11, 2880f, 2544f, 2976f, 3014f, listOf(ph, r14))
        assertEquals("18 箭头端 y 在上", 2544f, e[3], 1f)
    }

    @Test
    fun 尖角太浅时判为退化并退回默认尖端() {
        // p36 的 76803：adj 折算的尖端只越界 4/336（约 1%），画出来是一条看不见的缝，必须判退化。
        val t = PptCanvasRenderer.calloutTail(1200.0, 336.0, 4572 / 65536.0, 33609 / 65536.0)
        assertTrue("尖端确实在框外", t != null)
        assertTrue("这么浅的尖角要退回默认尖端", PptCanvasRenderer.tailDepth(t!!, 1200.0, 336.0) < 336.0 * 0.2)
        val d = PptCanvasRenderer.calloutTail(1200.0, 336.0, PptCanvasRenderer.DEFAULT_CALLOUT_ADJ1, PptCanvasRenderer.DEFAULT_CALLOUT_ADJ2)
        assertTrue("默认尖角够长", PptCanvasRenderer.tailDepth(d!!, 1200.0, 336.0) >= 336.0 * 0.2)
    }

    @Test
    fun 真文件里的气泡能认出尖端且方向朝图心() {
        val f = samples.map(::File).firstOrNull { it.isFile }
        assumeTrue("样本不在，跳过", f != null)
        val cf = CompoundFile.open(f!!.readBytes())
        val ppt = PptBinary.open(cf)!!
        val cp = PptBinary.codepageOf(cf)
        val callouts = ppt.pages(cp).flatMap { pg ->
            ppt.escherShapes(pg.container).filter { it.name().contains("Callout", true) }
        }
        assumeTrue("样本里没有气泡形状", callouts.isNotEmpty())
        var outside = 0
        for (sp in callouts) {
            val a1 = sp.prop(PptBinary.P_GEOM_ADJUST)
            val a2 = sp.prop(PptBinary.P_GEOM_ADJUST2)
            assertTrue("${sp.name()} 缺 adj1/adj2，无法定位尖端", a1 != null && a2 != null)
            val b = sp.boundsUnits()
            val w = (b[2] - b[0]).toDouble(); val h = (b[3] - b[1]).toDouble()
            if (w <= 0 || h <= 0) continue
            val t = PptCanvasRenderer.calloutTail(w, h, a1!! / 65536.0, a2!! / 65536.0) ?: continue
            outside++
            // 尖角必须接在框边上：底边两端都在 [0,w]×[0,h] 的边界上。
            assertTrue("底边得贴在框边上",
                (t[0] == 0.0 || t[0] == w) == (t[2] == 0.0 || t[2] == w))
            assertTrue("底边不能跑到框外", t[0] in 0.0..w && t[2] in 0.0..w && t[1] in 0.0..h && t[3] in 0.0..h)
        }
        assertTrue("实测 p36/p15 至少该有几个带尖角的气泡，一个都没认出来说明口径错了", outside >= 3)
    }
}

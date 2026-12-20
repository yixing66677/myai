package com.example.myai

import com.example.myai.util.CompoundFile
import com.example.myai.util.PptBinary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 锁定第 25 页图表图例框的判据（对应 PptCanvasRenderer.isPictureLabel / PptHtml.lineOf）。
 *
 * 现象：用户报「第 25 页多了一个 Baseline 以及另外一个」——图上多出两个空的黑色矩形框。
 * 证据：这两个框是本页两个**独立形状**（id=99334 "Baseline"、id=99335 "Reduction scenario"），
 * 文件给它们写了线色（0x01C0=0x08000001，主题 tx1＝黑），但没有 LineStyle(0x01C4)、
 * 也没有 LineWidth(0x01CB)，自己没有图元，位置完全落在图表形状（id=99339，带 fillBlip#13
 * 的 WMF 预览）矩形内部。WPS 对这类图表内部标注只画字、不画框。
 *
 * 判据：形状自己没有图元 + 完全落在「带图元预览且明显小于整页」的容器矩形内 ⇒ 不描边。
 * 这个测试锁两面：必须命中这两个图例标签，且**不能**误伤表格单元格与真连线。
 */
class PptLegendBoxTest {
    private data class Geo(val id: Int, val l: Double, val t: Double, val r: Double, val b: Double, val pic: Boolean)

    private fun load(): Triple<PptBinary, Int, List<List<PptBinary.EscherShape>>> {
        val bytes = File("E:/AndroidProject/myai/.scratch/fix1203/user/t.ppt").readBytes()
        val cf = CompoundFile.open(bytes)
        val ppt = PptBinary.open(cf)!!
        val cp = PptBinary.codepageOf(cf)
        val shapes = ppt.pages(cp).map { runCatching { ppt.escherShapes(it.container) }.getOrDefault(emptyList()) }
        return Triple(ppt, cp, shapes)
    }

    private fun geo(ppt: PptBinary, shapes: List<PptBinary.EscherShape>, wPt: Double, hPt: Double): List<Geo> =
        shapes.filter { !it.isDeleted && !it.isGroup }.map { sp ->
            val bb = sp.boundsUnits()
            val l = PptBinary.toPoints(bb[0]); val t = PptBinary.toPoints(bb[1])
            val r = PptBinary.toPoints(bb[2]); val b = PptBinary.toPoints(bb[3])
            val pic = (r - l) * (b - t) < 0.7 * wPt * hPt &&
                sp.fillBlipIndexes().any { i -> runCatching { ppt.pictureOf(i) }.getOrNull() != null }
            Geo(sp.id, l, t, r, b, pic)
        }

    /** 与渲染器同一条判据（渲染器那边在 Android 类里，JVM 侧只能按同样规则复算）。 */
    private fun suppressed(sp: PptBinary.EscherShape, all: List<Geo>): Boolean {
        if (sp.fillBlipIndexes().isNotEmpty()) return false
        val bb = sp.boundsUnits()
        val l = PptBinary.toPoints(bb[0]); val t = PptBinary.toPoints(bb[1])
        val r = PptBinary.toPoints(bb[2]); val b = PptBinary.toPoints(bb[3])
        return all.any { it.pic && it.id != sp.id && it.l <= l && it.t <= t && it.r >= r && it.b >= b }
    }

    @Test
    fun page25LegendLabelsAreStrippedButRealTablesAndLinesAreNot() {
        val (ppt, _, allShapes) = load()
        val size = ppt.pageSize()
        val wPt = PptBinary.toPoints(size[0]); val hPt = PptBinary.toPoints(size[1])

        val p25 = allShapes[24]
        val geo25 = geo(ppt, p25, wPt, hPt)
        val box = p25.firstOrNull { it.id == 99334 }
        val box2 = p25.firstOrNull { it.id == 99335 }
        assertTrue("第 25 页两个图例标签应不再描边", box != null && suppressed(box, geo25))
        assertTrue(box2 != null && suppressed(box2, geo25))
        // 它们确实写了线色（否则问题不成立），但没写 LineStyle/LineWidth。
        assertEquals("8000001", Integer.toHexString(box!!.props[PptBinary.P_LINE_COLOR]!!))
        assertFalse(box.hasProp(PptBinary.P_LINE_TYPE))
        assertFalse(box.hasProp(PptBinary.P_LINE_WIDTH))
        // 图表本体带图元预览，必须仍然是「容器」，不能被自己的判据吃掉。
        assertFalse(p25.first { it.id == 99339 }.let { suppressed(it, geo25) })

        // 反面对照：第 10 页的表格单元格有黑线色但没有 LineStyle，绝不能被这条判据抑制。
        val p10 = allShapes[9]
        val cell = p10.firstOrNull { it.id == 207884 }
        assertTrue("表格单元格必须保留描边", cell != null && cell.props[PptBinary.P_LINE_COLOR] != null)
        assertFalse(cell == null || suppressed(cell, geo(ppt, p10, wPt, hPt)))
        // 第 10 页那条真实横线（有 LineWidth）也不该被抑制。
        val line = p10.firstOrNull { it.id == 207891 }
        assertFalse(line == null || suppressed(line, geo(ppt, p10, wPt, hPt)))
    }
}

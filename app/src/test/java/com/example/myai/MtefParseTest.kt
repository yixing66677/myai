package com.example.myai

import com.example.myai.util.MetaText
import com.example.myai.util.MtefEq
import com.example.myai.util.WmfSvg
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * t.ppt 第 24 页两个公式（MathType OLE 的 WMF 预览）：必须排成标准的「(内容) · (内容)」。
 * 依据是用户给的标准截图（WPS 第 24 页），以及文件自己写进 WMF 私有记录的 MTEF 分组。
 */
class MtefParseTest {
    private val root = "E:/AndroidProject/myai/.scratch/fix1203/"

    private fun texts(k: String): List<Pair<Double, Pair<String, Double>>> {
        val d = MetaText.unpack(File(root + "wmf/wmf_$k.bin").readBytes())!!
        val o = WmfSvg.svg(d)!!
        return o.texts.map { it.x to (it.text to it.y) }
    }

    @Test
    fun f1ReadsAsParenGroupDotParenFraction() {
        val ts = texts("f1")
        val seq = ts.sortedBy { it.first }.joinToString("") { it.second.first }
        assertEquals("(Vehicle_kms)·(Emissionskm)", seq)
        // 点号必须在两组括号之间，不能落在括号里面（左组按词成条，「(」是词首字符）。
        val dot = ts.first { it.second.first == "·" }.first
        val open = ts.filter { it.second.first.startsWith("(") }.map { it.first }.sorted()
        assertTrue("点号要在小括号之后：dot=$dot open=$open", dot > open[0] && dot < open[1])
        // 分子在上、分母在下（y 越大越靠下）。
        val num = ts.first { it.second.first == "Emissions" }.second.second
        val den = ts.first { it.second.first == "km" }.second.second
        val base = ts.first { it.second.first == "·" }.second.second
        assertTrue("分子应在基线上方：num=$num base=$base", num < base)
        assertTrue("分母应在基线下方：den=$den base=$base", den > base)
        // 下划线（MathType 的下角标占位）要比基线低。
        val under = ts.first { it.second.first == "_" }.second.second
        assertTrue("下划线要沉到基线下方：u=$under base=$base", under > base)
    }

    @Test
    fun f2ReadsAsTwoParenGroups() {
        val ts = texts("f2")
        val seq = ts.sortedBy { it.first }.joinToString("") { it.second.first }
        assertEquals("(Vehicles)·(Utilisation)", seq)
        val dot = ts.first { it.second.first == "·" }.first
        val opens = ts.filter { it.second.first.startsWith("(") }.map { it.first }.sorted()
        assertEquals(2, opens.size)
        assertTrue("点号必须在两个左括号之间：dot=$dot opens=$opens", dot > opens[0] && dot < opens[1])
    }

    @Test
    fun mtefPartsSplitAtDot() {
        for ((k, expect) in mapOf("f1" to ("(Vehicle_kms)" to "Emissionskm"), "f2" to ("(Vehicles)" to "Utilisation"))) {
            val d = MetaText.unpack(File(root + "wmf/wmf_$k.bin").readBytes())!!
            val pl = MtefEq.payloads(d).firstOrNull()
            assertTrue("$k 没有 MTEF 载荷", pl != null)
            val p = MtefEq.parts(pl!!)!!
            assertEquals("$k left", expect.first, p.left)
            assertEquals("$k right", expect.second, p.right)
        }
        File(root + "mtefdump.txt").writeText("assertions passed\n")
    }
}

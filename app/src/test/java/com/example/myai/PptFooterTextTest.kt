package com.example.myai

import com.example.myai.util.CompoundFile
import com.example.myai.util.PptBinary
import com.example.myai.util.PptCanvasRenderer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 页脚文字取证：t.ppt 的日期与页脚要能从文档流里取出来，且不能把 MathType/图表的对象名
 * （`Equation`、`MSGraph.Chart.8` 之类）当成页脚——这些名字和页脚同处一类原子里。
 */
class PptFooterTextTest {
    @Test
    fun picksDateAndFooterNotOleNames() {
        val path = """E:\AndroidProject\myai\.scratch\fix1203\user\t.ppt"""
        if (!File(path).exists()) return
        val cf = CompoundFile.open(File(path).readBytes())
        val ppt = PptBinary.open(cf)!!
        val (date, foot) = PptCanvasRenderer.footerPair(ppt, PptBinary.codepageOf(cf))
        assertEquals("26 August 2004", date)
        assertEquals("Transport CDM Workshop", foot)
        assertTrue(date, !date.contains("Equation"))
        assertTrue(foot, !foot.contains("Chart"))
    }
}

package com.example.myai.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File

class PptTableLayoutTest {
    @Test fun detectsRealTableOnly() {
        val bytes = File("E:/AndroidProject/myai/.scratch/user/t.ppt").readBytes()
        val cf = CompoundFile.open(bytes)
        val ppt = PptBinary.open(cf)!!
        val cp = PptBinary.codepageOf(cf)
        val fonts = ppt.fonts()
        val detected = ArrayList<Int>()
        for (pg in ppt.pages(cp)) {
            val master = ppt.masterOf(pg)
            val table = PptTableLayout.detect(ppt, ppt.escherShapes(pg.container), cp, master, fonts)
            if (table != null) detected.add(pg.no)
        }
        assertEquals(listOf(5), detected)
        val pg = ppt.pages(cp).first { it.no == 5 }
        val table = PptTableLayout.detect(ppt, ppt.escherShapes(pg.container), cp, ppt.masterOf(pg), fonts)!!
        assertEquals(6, table.rows.size)
        assertEquals(3, table.rows.maxOf { it.size })
        assertEquals(4, table.xLines.size)
        assertEquals(7, table.yLines.size)
        assertNotNull(table.rows.flatten().firstOrNull { it.text.contains("London") })
    }
}

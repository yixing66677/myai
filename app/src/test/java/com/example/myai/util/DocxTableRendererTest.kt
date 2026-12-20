package com.example.myai.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.ZipOutputStream

class DocxTableRendererTest {

    @Test
    fun columnGroupsCoverWideTablesAndMayKeepSmallMergedSpanTogether() {
        assertEquals(
            listOf(0 to 2, 2 to 4),
            DocxTableRenderer.columnGroups(floatArrayOf(200f, 200f, 200f, 200f), emptyList(), 450f)
        )
        assertEquals(
            listOf(0 to 2, 2 to 3),
            DocxTableRenderer.columnGroups(floatArrayOf(200f, 200f, 200f), listOf(0 to 2), 350f)
        )
        assertEquals(
            listOf(0 to 1),
            DocxTableRenderer.columnGroups(floatArrayOf(500f), emptyList(), 400f)
        )
    }

    @Test
    fun verticalChunksSplitLongTablesWithoutDroppingRows() {
        assertEquals(
            listOf(0 to 1, 1 to 3),
            DocxTableRenderer.verticalChunks(floatArrayOf(100f, 120f, 80f), 200f)
        )
        assertEquals(
            listOf(0 to 1, 1 to 2, 2 to 3),
            DocxTableRenderer.verticalChunks(floatArrayOf(150f, 150f, 150f), 200f)
        )
        assertTrue(DocxTableRenderer.verticalChunks(floatArrayOf(), 200f).isEmpty())
    }

    @Test
    fun rowHeightRulesDistinguishExactAndAtLeast() {
        val exact = DocxTableRenderer.resolveRowHeight(100f, 180f, DocxTableRenderer.RowHeightRule.EXACT)
        val atLeast = DocxTableRenderer.resolveRowHeight(100f, 180f, DocxTableRenderer.RowHeightRule.AT_LEAST)
        assertEquals(100f, exact, 0.01f)
        assertEquals(180f, atLeast, 0.01f)
    }

    @Test
    fun prepareReadsPercentWidthMergesRowHeightAndCellMargins() {
        val xml = """
            <w:tbl xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
              <w:tblPr>
                <w:tblW w:w="5000" w:type="pct"/>
                <w:tblCellMar>
                  <w:left w:w="200" w:type="dxa"/><w:right w:w="100" w:type="dxa"/>
                  <w:top w:w="40" w:type="dxa"/><w:bottom w:w="60" w:type="dxa"/>
                </w:tblCellMar>
              </w:tblPr>
              <w:tblGrid><w:gridCol w:w="1000"/><w:gridCol w:w="1000"/></w:tblGrid>
              <w:tr>
                <w:trPr><w:trHeight w:val="400" w:hRule="exact"/></w:trPr>
                <w:tc>
                  <w:tcPr><w:gridSpan w:val="2"/><w:vMerge w:val="restart"/><w:tcMar><w:left w:w="50" w:type="dxa"/></w:tcMar></w:tcPr>
                  <w:p><w:r><w:t>Merged</w:t></w:r></w:p>
                </w:tc>
              </w:tr>
              <w:tr><w:tc><w:tcPr><w:vMerge/></w:tcPr><w:p/></w:tc></w:tr>
            </w:tbl>
        """.trimIndent()
        val pkg = OoxmlPackage.open(ByteArrayOutputStream().also { ZipOutputStream(it).use { } }.toByteArray())
        val numbering = DocxCanvasRenderer.Numbering(pkg)
        val table = DocxTableRenderer.prepare(
            parseOoxmlXml(xml.toByteArray()).documentElement,
            emptyMap(), pkg, numbering, HashMap(), ArrayList(), 400f
        )

        assertEquals(2, table.rows.size)
        assertEquals(200f, table.columnWidthsPt[0], 0.01f)
        assertEquals(200f, table.columnWidthsPt[1], 0.01f)
        val merged = table.rows[0].cells.single()
        assertEquals(2, merged.span)
        assertEquals(1, merged.vMerge)
        assertEquals(2.5f, merged.marginLeftPt, 0.01f)
        assertEquals(5f, merged.marginRightPt, 0.01f)
        assertEquals(2f, merged.marginTopPt, 0.01f)
        assertEquals(3f, merged.marginBottomPt, 0.01f)
        assertEquals(20f, table.rows[0].minHeightPt, 0.01f)
        assertEquals(DocxTableRenderer.RowHeightRule.EXACT, table.rows[0].heightRule)
        assertEquals(2, table.rows[1].cells.single().vMerge)
    }
}

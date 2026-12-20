package com.example.myai.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class XlsxRichTest {

    private fun zip(files: Map<String, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { z ->
            for ((n, b) in files) {
                z.putNextEntry(ZipEntry(n))
                z.write(b)
                z.closeEntry()
            }
        }
        return out.toByteArray()
    }

    private fun png(): ByteArray =
        byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 1, 2, 3, 4, 5)

    @Test
    fun `单元格文字 图片锚点 图表数据都能读出来`() {
        val shared = """
            <sst><si><t>姓名</t></si><si><t>年龄</t></si><si><t>张三</t></si></sst>
        """.trimIndent()
        val sheet = """
            <worksheet><sheetData>
              <row r="1"><c r="A1" t="s"><v>0</v></c><c r="B1" t="s"><v>1</v></c></row>
              <row r="2"><c r="A2" t="s"><v>2</v></c><c r="B2"><v>18</v></c></row>
            </sheetData><drawing r:id="rId2"/></worksheet>
        """.trimIndent()
        val drawing = """
            <xdr:wsDr>
              <xdr:twoCellAnchor>
                <xdr:from><xdr:col>1</xdr:col><xdr:colOff>0</xdr:colOff><xdr:row>1</xdr:row><xdr:rowOff>0</xdr:rowOff></xdr:from>
                <xdr:pic><xdr:blipFill><a:blip r:embed="rId1"/></xdr:blipFill></xdr:pic>
              </xdr:twoCellAnchor>
              <xdr:twoCellAnchor>
                <xdr:from><xdr:col>4</xdr:col><xdr:row>1</xdr:row></xdr:from>
                <xdr:graphicFrame><a:graphic><a:graphicData><c:chart r:id="rId2"/></a:graphicData></a:graphic></xdr:graphicFrame>
              </xdr:twoCellAnchor>
            </xdr:wsDr>
        """.trimIndent()
        val chart = """
            <c:chartSpace><c:chart>
              <c:title><c:tx><c:rich><a:p><a:r><a:t>月销量</a:t></a:r></a:p></c:rich></c:tx></c:title>
              <c:plotArea><c:barChart><c:ser>
                <c:tx><c:strRef><c:strCache><c:pt idx="0"><c:v>销量A</c:v></c:pt></c:strCache></c:strRef></c:tx>
                <c:cat><c:strRef><c:strCache>
                  <c:pt idx="0"><c:v>一月</c:v></c:pt><c:pt idx="1"><c:v>二月</c:v></c:pt>
                </c:strCache></c:strRef></c:cat>
                <c:val><c:numRef><c:numCache>
                  <c:pt idx="0"><c:v>10</c:v></c:pt><c:pt idx="1"><c:v>20</c:v></c:pt>
                </c:numCache></c:numRef></c:val>
              </c:ser></c:barChart></c:plotArea>
            </c:chart></c:chartSpace>
        """.trimIndent()
        val files = mapOf(
            "xl/workbook.xml" to """<workbook><sheets><sheet name="数据" sheetId="1" r:id="rId1"/></sheets></workbook>""".toByteArray(),
            "xl/_rels/workbook.xml.rels" to """
                <Relationships><Relationship Id="rId1" Type="http://x/worksheet" Target="worksheets/sheet1.xml"/></Relationships>
            """.trimIndent().toByteArray(),
            "xl/sharedStrings.xml" to shared.toByteArray(),
            "xl/worksheets/sheet1.xml" to sheet.toByteArray(),
            "xl/worksheets/_rels/sheet1.xml.rels" to """
                <Relationships><Relationship Id="rId2" Type="http://x/drawing" Target="../drawings/drawing1.xml"/></Relationships>
            """.trimIndent().toByteArray(),
            "xl/drawings/drawing1.xml" to drawing.toByteArray(),
            "xl/drawings/_rels/drawing1.xml.rels" to """
                <Relationships>
                  <Relationship Id="rId1" Type="http://x/image" Target="../media/image1.png"/>
                  <Relationship Id="rId2" Type="http://x/chart" Target="../charts/chart1.xml"/>
                </Relationships>
            """.trimIndent().toByteArray(),
            "xl/media/image1.png" to png(),
            "xl/charts/chart1.xml" to chart.toByteArray()
        )
        val r = XlsxRich.analyze(zip(files), "测试表")
        assertTrue("工作表文字缺失：${r.sheetText}", r.sheetText.contains("姓名") && r.sheetText.contains("张三"))
        assertEquals("图片张数", 1, r.images.size)
        assertEquals("图片 MIME", "image/png", r.images[0].mediaType)
        assertTrue("锚点单元格：${r.images[0].fileName}", r.images[0].fileName.contains("B2"))
        assertTrue("图表类型：${r.chartText}", r.chartText.contains("柱状图"))
        assertTrue("图表标题：${r.chartText}", r.chartText.contains("月销量"))
        assertTrue("系列名：${r.chartText}", r.chartText.contains("销量A"))
        assertTrue("类别与数值：${r.chartText}", r.chartText.contains("一月") && r.chartText.contains("20"))
        assertTrue("应有图片说明", r.notes.any { it.contains("图片") })
    }

    @Test
    fun `没有 drawing 时媒体目录里的图片也不丢`() {
        val files = mapOf(
            "xl/worksheets/sheet1.xml" to "<worksheet><sheetData/></worksheet>".toByteArray(),
            "xl/media/image1.jpeg" to byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 1, 2, 3)
        )
        val r = XlsxRich.analyze(zip(files), "表")
        assertEquals(1, r.images.size)
        assertEquals("image/jpeg", r.images[0].mediaType)
    }

    @Test
    fun `矢量图跳过并记数量`() {
        val files = mapOf(
            "xl/worksheets/sheet1.xml" to "<worksheet><sheetData/></worksheet>".toByteArray(),
            "xl/media/image1.emf" to byteArrayOf(1, 0, 0, 0, 2, 3)
        )
        val r = XlsxRich.analyze(zip(files), "表")
        assertEquals(0, r.images.size)
        assertTrue(r.notes.any { it.contains("矢量图") })
    }
}
package com.example.myai

import com.example.myai.util.DocxCanvasRenderer
import org.junit.Ignore
import org.junit.Test

/**
 * 量 TestTableColumns.docx 原生渲染 0 页断在哪一层：
 * parseDocument → sections/blocks → 每张表 prepare 后的行数。
 *
 * 一次性探针：最后一步 [DocxCanvasRenderer.parse] 要真的画图（android.graphics.Bitmap），
 * JVM 单测里没有图形实现，只能在真机/Robolectric 上跑，所以挂 Ignore，别让它挡住回归。
 */
@Ignore("探针脚本：parse 需要 android.graphics，JVM 单测跑不了")
class DocxTtcProbeTest {

    @Test
    fun probe() {
        val bytes = javaClass.getResourceAsStream("/ttc/TestTableColumns.docx")?.readBytes()
            ?: error("样本没放进 test resources")
        val model = DocxCanvasRenderer.parseDocument(bytes)
        println("sections=${model.sections.size}")
        for ((si, s) in model.sections.withIndex()) {
            println("section $si blocks=${s.blocks.size} page=${s.page.width}x${s.page.height}")
            for ((bi, b) in s.blocks.withIndex()) {
                when (val blk = b) {
                    is DocxCanvasRenderer.DocumentBlock.Paragraph ->
                        println("  block $bi Paragraph spans=${blk.para.spans.size} text=${blk.para.spans.take(2).joinToString { it.text }}")
                    is DocxCanvasRenderer.DocumentBlock.Table -> {
                        val t = blk.table
                        println("  block $bi Table rows=${t.rows.size} cols=${t.columnWidthsPt.size} widths=${t.columnWidthsPt.toList()}")
                        t.rows.forEachIndexed { ri, r ->
                            println("    row $ri cells=${r.cells.size} spans=${r.cells.joinToString { it.span.toString() }}")
                            r.cells.forEachIndexed { ci, c ->
                                val texts = c.paras.flatMap { p -> p.spans.map { it.text } }
                                println("      cell $ci hasContent=${c.hasContent} texts=$texts")
                            }
                        }
                    }
                }
            }
        }
        val parsed = DocxCanvasRenderer.parse(bytes)
        println("parse paragraphs=${parsed.paragraphs.size}")
    }
}

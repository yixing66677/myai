package com.example.myai

import com.example.myai.util.DocxCanvasRenderer
import java.io.File
import org.junit.Test

/** 探针：创业计划书.docx 解析结果（图片 span / notes / 表格列宽）。 */
class DocxQyProbeTest {

    @Test
    fun probe() {
        val f = File("E:/AndroidProject/myai/.scratch/fix1203/user/qycgh.docx")
        if (!f.isFile) {
            println("MISSING " + f.absolutePath)
            return
        }
        val model = DocxCanvasRenderer.parseDocument(f.readBytes())
        val sb = StringBuilder()
        sb.append("sections=" + model.sections.size + "\n")
        model.sections.forEachIndexed { si, sec ->
            sb.append("section$si page=" + sec.page.width + "x" + sec.page.height +
                " margins L" + sec.page.left + " R" + sec.page.right +
                " contentWidth=" + sec.page.contentWidth + " blocks=" + sec.blocks.size + "\n")
            sec.blocks.forEachIndexed { bi, b ->
                when (b) {
                    is DocxCanvasRenderer.DocumentBlock.Paragraph -> {
                        val p = b.para
                        p.spans.forEachIndexed { spi, s ->
                            val uri = s.image
                            val tag = when {
                                uri != null -> "IMAGE uri.len=" + uri.length + " w=" + s.imageWidth + " h=" + s.imageMaxHeight
                                s.imageBitmap != null -> "BITMAP " + s.imageBitmap!!.width + "x" + s.imageBitmap!!.height + " w=" + s.imageWidth
                                else -> "text[" + s.text.length + "]"
                            }
                            sb.append("  b$bi p$spi " + tag + "\n")
                        }
                    }
                    is DocxCanvasRenderer.DocumentBlock.Table -> {
                        val t = b.table
                        sb.append("  b$bi TABLE cols=" + t.columnWidthsPt.size +
                            " widths=" + t.columnWidthsPt.joinToString(",") +
                            " sum=" + t.columnWidthsPt.sum() +
                            " contentWidthPt=" + t.contentWidthPt +
                            " rows=" + t.rows.size +
                            " cellsPerRow=" + t.rows.joinToString("/") { it.cells.size.toString() } + "\n")
                    }
                }
            }
        }
        sb.append("notes(" + model.notes.size + "):\n")
        model.notes.distinct().forEach { sb.append("  - " + it + "\n") }
        File("E:/AndroidProject/myai/.scratch/fix1203/qyprobe.txt").writeText(sb.toString())
        println(sb)
    }
}

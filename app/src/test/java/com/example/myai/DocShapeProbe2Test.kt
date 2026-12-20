package com.example.myai

import com.example.myai.util.CompoundFile
import com.example.myai.util.DocBinary
import com.example.myai.util.MetaText
import org.junit.Test
import java.io.File
import java.util.Base64

/** 临时探针：看新建 DOC 里各矢量图形生成的 SVG 与 EMF 文字坐标。 */
class DocShapeProbe2Test {

    @Test
    fun probe() {
        val f = File("E:/AndroidProject/myai/.scratch/lo/doc-pages-compare-20261203.doc")
        val doc = DocBinary.open(CompoundFile.open(f.readBytes())) ?: error("no doc")
        println("warnings=${doc.warnings}")
        var i = 0
        for (p in doc.paragraphs) for (s in p.spans) {
            val img = s.image ?: continue
            i++
            val kind = img.substringBefore(',').removePrefix("data:")
            println("#$i $kind w=${s.imageWidth} maxH=${s.imageMaxHeight} len=${img.length}")
            when {
                img.startsWith("data:image/svg") -> {
                    val svg = String(Base64.getDecoder().decode(img.substringAfter(',')), Charsets.UTF_8)
                    println("  svg head: ${svg.take(400)}")
                    Regex("<polygon[^>]*points=\"([^\"]+)\"").find(svg)?.let { m ->
                        println("  polygon points=${m.groupValues[1].trim().split(Regex("\\s+")).size}")
                    }
                    Regex("<path d=\"([^\"]{0,160})").findAll(svg).take(3).forEach { println("  path ${it.groupValues[1]}") }
                }
                img.startsWith("data:image/emf") -> {
                    val bytes = Base64.getDecoder().decode(img.substringAfter(','))
                    val texts = MetaText.emf(bytes)
                    println("  emf texts=${texts.size}")
                    texts.take(20).forEach { t -> println("    (${t.x},${t.y}) bw=${t.bw} bh=${t.bh} '${t.text.take(24)}'") }
                    val out = com.example.myai.util.EmfSvg.svg(bytes)
                    println("  emf svg size=${out?.svg?.length} elements=${out?.elements} texts=${out?.texts?.size}")
                    Regex("<text[^>]*>[^<]*</text>").findAll(out?.svg.orEmpty()).take(20).forEach { println("    ${it.value}") }
                }
            }
        }
    }
}

package com.example.myai

import com.example.myai.util.CompoundFile
import com.example.myai.util.DocBinary
import com.example.myai.util.PptBinary
import org.junit.Test
import java.io.File

/**
 * 临时量测：这份 doc 里到底有哪些 OfficeArt 形状、几何编号是多少、能不能出图。
 * 样本不在就跳过（`assumeTrue`），别把整套单测染红；跑的时候 `--tests "*DocShapeProbeTest*" -i` 看 stdout。
 */
class DocShapeProbeTest {

    @Test
    fun dump() {
        val f = File("../.scratch/new-doc-sample.doc")
        org.junit.Assume.assumeTrue("样本文件不在，跳过量测", f.isFile)
        val cf = CompoundFile.open(f.readBytes())
        val wd = cf.read("WordDocument")!!
        val flags = u16(wd, 0x0A)
        val table = cf.read(if (((flags shr 9) and 1) == 1) "1Table" else "0Table")!!
        val data = cf.read("Data")

        val doc = DocBinary.open(cf)!!
        println("== spans ==")
        doc.paragraphs.forEachIndexed { pi, p ->
            p.spans.forEachIndexed { si, s ->
                val img = s.image
                if (img != null) {
                    val body = img.substringAfter(",", "")
                    val raw = java.util.Base64.getDecoder().decode(body)
                    println("p=$pi s=$si inTable=${p.inTable} uri=${img.take(24)} len=${raw.size} ${sizeOf(img, raw)} " +
                        "w=${s.imageWidth} h=${s.imageMaxHeight}")
                } else if (s.text.isNotBlank()) {
                    println("p=$pi s=$si text=${s.text.take(40).replace("\n", "\\n")}")
                }
            }
        }

        println("== officeart shapes ==")
        for ((name, b) in listOf("0Table" to table, "Data" to data)) {
            if (b == null) continue
            var i = 0
            var found = 0
            while (i + 8 <= b.size && found < 40) {
                val vi = u16(b, i); val type = u16(b, i + 2); val len = i32(b, i + 4)
                if ((vi and 0xF) == 0xF && type == 0xF004 && len in 8..4_000_000 && i + 8L + len <= b.size) {
                    found++
                    val shapes = runCatching { PptBinary.officeArtShapes(b.copyOfRange(i, i + 8 + len)) }
                        .getOrDefault(emptyList())
                    println("[$name @$i] container len=$len shapes=${shapes.size}")
                    dump(b, i, i + 8 + len, name)
                    for (s in shapes) {
                        val geom = s.prop(0x380)
                        val svg = runCatching { DocBinary.vectorShapeSvg(s) }.getOrNull()
                        val wh = svg?.let { Regex("width=\"([0-9.]+)\" height=\"([0-9.]+)\"").find(it)?.groupValues?.drop(1) }
                        println("   id=${s.id} group=${s.isGroup} geom=$geom rect=[${s.left},${s.top},${s.right},${s.bottom}] " +
                            "hasRect=${s.hasRect} fill=${s.hasProp(PptBinary.P_FILL_COLOR)} line=${s.hasProp(PptBinary.P_LINE_COLOR)} " +
                            "svg=${wh?.joinToString("x")} customGeom=${s.complex[PptBinary.P_GEOM_VERTICES] != null}")
                    }
                    i += 8 + len
                } else i += 2
            }
        }
        println("== warnings =="); doc.warnings.forEach { println("  $it") }
        dumpEmfTexts(doc)
    }

    /** 把 EMF 里的文字记录逐条摊开：类型、长度、头 10 个 u32、按规范偏移解出的 nCount/offDx 和字符串。 */
    private fun dumpEmfTexts(doc: DocBinary) {
        val uri = doc.paragraphs.flatMap { it.spans }.mapNotNull { it.image }
            .firstOrNull { it.startsWith("data:image/emf") } ?: return
        val data = com.example.myai.util.MetaText.unpack(java.util.Base64.getDecoder().decode(uri.substringAfter(",")))
            ?: run { println("emf unpack fail"); return }
        var pos = 0
        var n = 0
        while (pos + 8 <= data.size && n++ < 100_000) {
            val type = u32(data, pos); val size = u32(data, pos + 4)
            if (size < 8 || pos + size > data.size) break
            if (type == 84 || type == 83 || type == 108 || type == 8) {
                val wide = type == 84 || (type == 108 && u32(data, pos + 8) and 1 != 0)
                val vals = (8 until minOf(8 + 40, size) step 4).joinToString(" ") { u32(data, pos + it).toString() }
                val cnt = u32(data, pos + 20)
                val dx = u32(data, pos + 24)
                val txtOff = if (dx > 0) 8 + dx else 44
                val s = if (cnt in 1..4096 && pos + txtOff + cnt * (if (wide) 2 else 1) <= pos + size)
                    String(data, pos + txtOff, cnt * (if (wide) 2 else 1), if (wide) Charsets.UTF_16LE else Charsets.ISO_8859_1)
                else "?"
                println("EMF t=$type size=$size vals=[$vals] cnt=$cnt dx=$dx ref=(${u32(data, pos + 8)},${u32(data, pos + 12)}) text=[$s]")
                println("   hex=" + (pos until pos + size).joinToString(" ") { "%02X".format(data[it]) })
            }
            pos += size
        }
    }

    private fun u32(b: ByteArray, at: Int) = if (at < 0 || at + 4 > b.size) 0 else (b[at].toInt() and 0xFF) or
        ((b[at + 1].toInt() and 0xFF) shl 8) or ((b[at + 2].toInt() and 0xFF) shl 16) or ((b[at + 3].toInt() and 0xFF) shl 24)

    private fun u16(b: ByteArray, at: Int) = if (at + 2 > b.size) 0 else (b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8)

    /** 递归打印 Escher 记录头，重点看 F010 锚点的长度和原始字节（Word 的锚点结构跟 PPT 不一样）。 */
    private fun dump(b: ByteArray, from: Int, to: Int, tag: String) {
        var i = from
        while (i + 8 <= to) {
            val vi = u16(b, i); val type = u16(b, i + 2); val len = i32(b, i + 4)
            if (len < 0 || i + 8L + len > to) { println("  $tag stop @$i len=$len to=$to"); return }
            val body = (i + 8 until minOf(i + 8 + len, i + 8 + 32)).joinToString(" ") { "%02X".format(b[it]) }
            println("  $tag rec=%04X inst=%X ver=%X len=$len body=$body".format(type, vi shr 4, vi and 0xF))
            if ((vi and 0xF) == 0xF && len > 0) dump(b, i + 8, i + 8 + len, "  $tag")
            i += 8 + len
        }
    }
    private fun i32(b: ByteArray, at: Int) = if (at + 4 > b.size) 0 else (b[at].toInt() and 0xFF) or
        ((b[at + 1].toInt() and 0xFF) shl 8) or ((b[at + 2].toInt() and 0xFF) shl 16) or ((b[at + 3].toInt() and 0xFF) shl 24)

    /** 复刻 DocCanvasRenderer 的定尺寸算法，看每张图最终会被画成多大（单位 pt）。 */
    private fun sizeOf(uri: String, raw: ByteArray): String {
        val contentW = 499f
        val maxH = 255f
        return try {
            when {
                uri.startsWith("data:image/svg") -> {
                    val xml = String(raw, Charsets.UTF_8)
                    val root = Regex("<svg[^>]*>").find(xml)?.value ?: return "no-root"
                    fun a(n: String) = Regex("\\b$n=\"([0-9.]+)\"").find(root)?.groupValues?.get(1)?.toFloatOrNull() ?: 0f
                    val (iw, ih) = a("width") to a("height")
                    val s = minOf(contentW / iw.coerceAtLeast(1f), maxH / ih.coerceAtLeast(1f))
                    "svg ${iw}x${ih}px -> ${(iw * s).toInt()}x${(ih * s).toInt()}pt"
                }
                uri.startsWith("data:image/emf") -> {
                    val e = com.example.myai.util.EmfSvg.svg(raw, includeText = false) ?: return "emf-fail"
                    val clean = com.example.myai.util.SvgSanitizer.sanitize(e.svg)
                    val vb = Regex("viewBox=\"([-0-9.]+) ([-0-9.]+) ([-0-9.]+) ([-0-9.]+)\"").find(clean)
                        ?.groupValues?.drop(1)?.map { it.toDouble() }?.toDoubleArray()
                    val box = vb ?: doubleArrayOf(0.0, 0.0, 640.0, 480.0)
                    val sc = minOf(1600.0 / box[2].coerceAtLeast(1.0), 1600.0 / box[3].coerceAtLeast(1.0))
                    val boxStr = box.joinToString(" ")
                    val t0 = e.texts.firstOrNull()?.let { it.x.toString() + " " + it.y + " " + it.size }
                    "emf box=[$boxStr] -> bmp ${(box[2] * sc).toInt()}x${(box[3] * sc).toInt()}px texts=${e.texts.size} t0=$t0"
                }
                uri.startsWith("data:image/wmf") -> {
                    val w = com.example.myai.util.WmfSvg.svg(raw) ?: return "wmf-fail"
                    "wmf box=[" + w.box.joinToString(" ") + "] texts=" + w.texts.size
                }
                else -> {
                    val img = javax.imageio.ImageIO.read(java.io.ByteArrayInputStream(raw))
                        ?: return "bitmap-fail ${raw.size}B"
                    val s = minOf(contentW / img.width, maxH / img.height)
                    "bmp ${img.width}x${img.height}px -> ${(img.width * s).toInt()}x${(img.height * s).toInt()}pt"
                }
            }
        } catch (ex: Exception) {
            "err ${ex.message}"
        }
    }
}

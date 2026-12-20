package com.example.myai

import com.example.myai.util.CompoundFile
import com.example.myai.util.PptBinary
import org.junit.Test
import java.io.File

/** 临时量测：customGeo.ppt 里形状文字颜色到底存在哪、饼图那几片是什么几何。 */
class PptColorProbeTest {

    /** 表格判据量测：真表格（t.ppt 第5页）和示意图（customGeo 第6页）的候选格子差异。 */
    @Test
    fun dumpTables() {
        for ((name, path, pageNo) in listOf(
            Triple("真表格", "../.scratch/user/t.ppt", 5),
            Triple("示意图", "../.scratch/complex-samples/customGeo.ppt", 6)
        )) {
            val f = File(path)
            org.junit.Assume.assumeTrue("$path 不在", f.isFile)
            val cf = CompoundFile.open(f.readBytes())
            val ppt = PptBinary.open(cf)!!
            val cp = PptBinary.codepageOf(cf)
            val fonts = ppt.fonts()
            val pg = ppt.pages(cp).firstOrNull { it.no == pageNo } ?: continue
            val master = ppt.masterOf(pg)
            val shapes = ppt.escherShapes(pg.container)
            val rects = ArrayList<DoubleArray>()
            for (sp in shapes) {
                if (sp.isDeleted || sp.isGroup || sp.phType >= 0 || sp.fillBlipIndexes().isNotEmpty()) continue
                val blocks = runCatching { ppt.styledShape(sp.rec, cp, master, fonts) }.getOrDefault(emptyList())
                val text = blocks.joinToString(" ") { it.text }.trim()
                if (text.isEmpty()) continue
                val b = sp.boundsUnits()
                rects.add(doubleArrayOf(
                    PptBinary.toPoints(b[0]), PptBinary.toPoints(b[1]),
                    PptBinary.toPoints(b[2]), PptBinary.toPoints(b[3])
                ))
                println("[$name p$pageNo] ${rects.last().joinToString(","){"%.1f".format(it)}} «${text.take(18)}»")
            }
            if (rects.isEmpty()) continue
            val l = rects.minOf { it[0] }; val t = rects.minOf { it[1] }
            val r = rects.maxOf { it[2] }; val bo = rects.maxOf { it[3] }
            val cov = rects.sumOf { (it[2] - it[0]) * (it[3] - it[1]) } / ((r - l) * (bo - t))
            // 同一行相邻格子的水平空隙（按 top 分桶）
            val rows = rects.sortedWith(compareBy({ it[1] }, { it[0] })).groupBy { Math.round(it[1] / 6.0) }
            var maxGapRatio = 0.0
            for (row in rows.values) {
                val s = row.sortedBy { it[0] }
                for (i in 0 until s.size - 1) {
                    val gap = s[i + 1][0] - s[i][2]
                    val w = (s[i][2] - s[i][0] + s[i + 1][2] - s[i + 1][0]) / 2
                    if (w > 0) maxGapRatio = maxOf(maxGapRatio, gap / w)
                }
            }
            println("[$name p$pageNo] cells=${rects.size} coverage=%.2f maxRowGap%%=%.2f".format(cov, maxGapRatio))
        }
    }

    /** 样本堆里所有带 adj1/adj2 的形状：量 0x0147/0x0148 的取值范围，判 1/65536 还是 1/100000。 */
    @Test
    fun dumpShapeAtoms() {
        val files = File("../.scratch/samples").listFiles { f -> f.name.endsWith(".ppt") }?.toList().orEmpty() +
            listOf(File("../.scratch/complex-samples/customGeo.ppt"), File("../.scratch/user/t.ppt"))
        for (f in files) {
            if (!f.isFile) continue
            runCatching {
                val cf = CompoundFile.open(f.readBytes())
                val ppt = PptBinary.open(cf) ?: return@runCatching
                val cp = PptBinary.codepageOf(cf)
                for (pg in ppt.pages(cp)) for (sp in ppt.escherShapes(pg.container)) {
                    val a1 = sp.prop(PptBinary.P_GEOM_ADJUST) ?: continue
                    val a2 = sp.prop(PptBinary.P_GEOM_ADJUST2) ?: continue
                    val b = sp.boundsUnits()
                    println("%s p%d %s w=%d h=%d adj=%d/%d  /65536=(%.3f,%.3f) /100000=(%.3f,%.3f)"
                        .format(f.name.take(18), pg.no, sp.name().take(30), b[2] - b[0], b[3] - b[1], a1, a2,
                            a1 / 65536.0, a2 / 65536.0, a1 / 100000.0, a2 / 100000.0))
                }
            }
        }
    }

    @Test
    fun dumpCalloutProps() {
        val f = File("../.scratch/complex-samples/customGeo.ppt")
        org.junit.Assume.assumeTrue(f.isFile)
        val cf = CompoundFile.open(f.readBytes())
        val pd = cf.read("PowerPoint Document") ?: ByteArray(0)
        val ppt = PptBinary.open(cf)!!
        val cp = PptBinary.codepageOf(cf)
        for (no in intArrayOf(17, 36)) {
            val pg = ppt.pages(cp).firstOrNull { it.no == no } ?: continue
            println("---- page $no")
            for (sp in ppt.escherShapes(pg.container)) {
                if (sp.isDeleted) continue
                val nm = sp.name()
                println("   id=${sp.id} name=$nm")
                println("      props=" + sp.props.entries.sortedBy { it.key }
                    .joinToString(" ") { "%04X=%d".format(it.key, it.value) })
                println("      complex=" + sp.complex.keys.joinToString(" ") { "%04X(%dB)".format(it, sp.complex[it]!!.size) })
                if (nm.contains("Callout") || nm.contains("Rectangle") || nm.contains("Sample")) {
                    fun walk(r: PptBinary.Rec, depth: String) {
                        for (c in r.children) {
                            val raw = runCatching { c.payload(pd) }.getOrDefault(ByteArray(0))
                            val p = if (c.type and 0x1000 != 0 && raw.size >= 8) raw.copyOfRange(8, raw.size) else raw
                            println("         $depth${c.type.toString(16)} len=${p.size} u16=" +
                                (0 until minOf(p.size / 2, 12)).joinToString(" ") { k ->
                                    "%d".format(((p[k * 2].toInt() and 0xFF) or ((p[k * 2 + 1].toInt() and 0xFF) shl 8)))
                                } + " txt=" + String(p, Charsets.UTF_16LE).take(28).replace("\u0000", "|"))
                            walk(c, "$depth  ")
                        }
                    }
                    walk(sp.rec, "")
                }
            }
        }
    }

    @Test
    fun dumpPiePoints() {
        val f = File("../.scratch/complex-samples/customGeo.ppt")
        org.junit.Assume.assumeTrue(f.isFile)
        val cf = CompoundFile.open(f.readBytes())
        val ppt = PptBinary.open(cf)!!
        val cp = PptBinary.codepageOf(cf)
        for (pg in ppt.pages(cp)) {
            val shapes = ppt.escherShapes(pg.container).filter { it.name().startsWith("Pie") }
            if (shapes.isEmpty()) continue
            println("== page no=${pg.no}")
            for (sp in shapes) {
                val vb = sp.complex[PptBinary.P_GEOM_VERTICES] ?: continue
                val vw = (sp.prop(PptBinary.P_GEOM_RIGHT) ?: 1).toDouble()
                val vh = (sp.prop(PptBinary.P_GEOM_BOTTOM) ?: 1).toDouble()
                fun i32(b: ByteArray, k: Int) = (b[k].toInt() and 0xFF) or ((b[k + 1].toInt() and 0xFF) shl 8) or
                    ((b[k + 2].toInt() and 0xFF) shl 16) or ((b[k + 3].toInt() and 0xFF) shl 24)
                val pts = ArrayList<Pair<Double, Double>>()
                var k = 6
                while (k + 7 < vb.size) { pts.add(i32(vb, k) / vw to i32(vb, k + 4) / vh); k += 8 }
                println("   ${sp.name()} n=${pts.size} " + pts.joinToString(" ") { "(%.3f,%.3f)".format(it.first, it.second) })
            }
        }
    }

    @Test
    fun dumpPage4Shapes() {
        val f = File("../.scratch/complex-samples/customGeo.ppt")
        org.junit.Assume.assumeTrue(f.isFile)
        val cf = CompoundFile.open(f.readBytes())
        val ppt = PptBinary.open(cf)!!
        val cp = PptBinary.codepageOf(cf)
        for (pg in ppt.pages(cp).take(6)) {
            println("== no=${pg.no} idxShapes=${ppt.escherShapes(pg.container).size}")
            for (sp in ppt.escherShapes(pg.container)) {
                if (sp.isDeleted) continue
                val b = sp.boundsUnits()
                println("   id=${sp.id} flags=${sp.flags} geom=${sp.prop(0x380)} path=${sp.prop(PptBinary.P_GEOM_PATH)} " +
                    "verts=${sp.complex[PptBinary.P_GEOM_VERTICES]?.size} blips=${sp.fillBlipIndexes()} " +
                    "rect=[${b[0]},${b[1]},${b[2]},${b[3]}] name=${sp.name().take(24)}")
            }
        }
    }

    @Test
    fun dumpPath32() {
        val f = File("../.scratch/complex-samples/customGeo.ppt")
        org.junit.Assume.assumeTrue(f.isFile)
        val cf = CompoundFile.open(f.readBytes())
        val ppt = PptBinary.open(cf)!!
        val cp = PptBinary.codepageOf(cf)
        for (pageNo in intArrayOf(4, 33)) {
        val pg = ppt.pages(cp).firstOrNull { it.no == pageNo } ?: continue
        println("---- page $pageNo")
        for (sp in ppt.escherShapes(pg.container)) {
            val vb = sp.complex[PptBinary.P_GEOM_VERTICES] ?: continue
            val vw = (sp.prop(PptBinary.P_GEOM_RIGHT) ?: 0).toDouble()
            val vh = (sp.prop(PptBinary.P_GEOM_BOTTOM) ?: 0).toDouble()
            fun i32(b: ByteArray, k: Int) = (b[k].toInt() and 0xFF) or ((b[k + 1].toInt() and 0xFF) shl 8) or
                ((b[k + 2].toInt() and 0xFF) shl 16) or ((b[k + 3].toInt() and 0xFF) shl 24)
            val pts = ArrayList<Pair<Double, Double>>()
            var k = 6
            while (k + 7 < vb.size) { pts.add(i32(vb, k) / vw to i32(vb, k + 4) / vh); k += 8 }
            println("== id=${sp.id} n=${pts.size} " + pts.joinToString(" ") { "(%.3f,%.3f)".format(it.first, it.second) })
            val last = pts.last()
            println("   首尾差=%.6f".format(kotlin.math.hypot(pts.first().first - last.first, pts.first().second - last.second)))
            val body = pts.subList(0, pts.size - 1)
            for (c in body.indices) {
                val others = body.filterIndexed { i, _ -> i != c }
                if (others.size < 4) continue
                val d = others.map { kotlin.math.hypot(it.first - body[c].first, it.second - body[c].second) }
                val mean = d.average()
                println("   候选圆心 c=$c 极差/均值=%.3f".format((d.max() - d.min()) / mean))
            }
        }
        }
    }

    @Test
    fun dump() {
        val f = File("../.scratch/complex-samples/customGeo.ppt")
        org.junit.Assume.assumeTrue("样本不在，跳过量测", f.isFile)
        val cf = CompoundFile.open(f.readBytes())
        val ppt = PptBinary.open(cf)!!
        val cp = PptBinary.codepageOf(cf)
        val pages = ppt.pages(cp)
        val fonts = ppt.fonts()
        println("pages=${pages.size}")
        for (idx in intArrayOf(5, 16, 32, 35)) {
            if (idx >= pages.size) continue
            val pg = pages[idx]
            val master = ppt.masterOf(pg)
            val pal = runCatching { ppt.paletteFor(pg, master) }.getOrDefault(ppt.palette())
            println("=== page ${idx + 1} pal=" + pal.joinToString(",") { "%06X".format(it and 0xFFFFFF) })
            val md = ppt.masterDefaults(master)
            for (r in 0..8) {
                val d = md[r] ?: continue
                println("  master role $r levels=" + d.size + " " + d.mapIndexed { i, p ->
                    "L$i/mask=%08X/color=%s".format(p.second.mask, p.second.vals[PptBinary.C_FONT_COLOR]?.let { "%08X".format(it) } ?: "-")
                }.joinToString(" "))
            }
            for (sp in ppt.escherShapes(pg.container)) {
                if (sp.isDeleted) { println("  DELETED id=${sp.id} group=${sp.isGroup}"); continue }
                val b = sp.boundsUnits()
                println("  shape id=${sp.id} ph=${sp.phType} flags=${sp.flags} geom=${sp.prop(0x380)} " +
                    "pathProp=${sp.prop(PptBinary.P_GEOM_PATH)} blips=${sp.fillBlipIndexes()} " +
                    "v16=" + (sp.complex[PptBinary.P_GEOM_VERTICES]?.let { b ->
                        (0 until b.size / 2).joinToString(" ") { k ->
                            "%d".format(((b[k * 2].toInt() and 0xFF) or ((b[k * 2 + 1].toInt() and 0xFF) shl 8)).toShort())
                        }
                    }) +
                    " s16=" + (sp.complex[PptBinary.P_GEOM_SEGMENTS]?.let { b ->
                        (0 until b.size / 2).joinToString(" ") { k ->
                            "%d".format(((b[k * 2].toInt() and 0xFF) or ((b[k * 2 + 1].toInt() and 0xFF) shl 8)).toShort())
                        }
                    }) +
                    " segs=${sp.complex[PptBinary.P_GEOM_SEGMENTS]?.size} " +
                    "gR=${sp.prop(PptBinary.P_GEOM_RIGHT)} gB=${sp.prop(PptBinary.P_GEOM_BOTTOM)} " +
                    "vertHex=${sp.complex[PptBinary.P_GEOM_VERTICES]?.take(24)?.joinToString("") { "%02X".format(it) }} " +
                    "segsHex=${sp.complex[PptBinary.P_GEOM_SEGMENTS]?.take(24)?.joinToString("") { "%02X".format(it) }} " +
                    "verts=${sp.complex[PptBinary.P_GEOM_VERTICES]?.size} rect=[${b[0]},${b[1]},${b[2]},${b[3]}] " +
                    "fillRaw=${sp.colorOf(PptBinary.P_FILL_COLOR)?.let { "f%d/i%d/%06X".format(it.flag, it.index, it.rgb) }}")
                val blocks = runCatching { ppt.styledShape(sp.rec, cp, master, fonts) }.getOrDefault(emptyList())
                for (blk in blocks) for (pa in blk.paras) for (pc in pa.pieces) {
                    if (pc.text.isNotBlank())
                        println("      role=${blk.role} color=${pc.color?.let { "f%d/i%d/%06X->%06X".format(it.flag, it.index, it.rgb, (ppt.colorOf(it, pal) ?: 0) and 0xFFFFFF) }} size=${pc.sizePt} " +
                            "bold=${pc.bold} «${pc.text.take(40).replace("\n", "\\n")}»")
                }
            }
        }
    }
}

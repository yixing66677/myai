package com.example.myai

import com.example.myai.util.CompoundFile
import com.example.myai.util.PptBinary
import com.example.myai.util.PptTableLayout
import com.example.myai.util.WmfSvg
import org.junit.Test
import java.io.File

/**
 * 探针（不打印，只写文件）：把第 21/24/25 页每个形状的属性（填充/线条色、LineStyle）、
 * 形状文字、以及「实际挑中的那张预览图元」和 richTwin 用的文字指纹全打出来。
 * 用来查 p25 图表为什么多出 Baseline 方框——嫌疑是描边判定改动让图例标签形状多画了线。
 * 母版里那批「方格纸」横线一并 dump 当对照（它们是有线色的真线）。
 */
class PptS25ProbeTest {
    private val L = ArrayList<String>()
    private lateinit var bin: File

    @Test
    fun dump() {
        val out = File("E:/AndroidProject/myai/.scratch/fix1203/s25probe.txt")
        bin = File("E:/AndroidProject/myai/.scratch/fix1203/s25")
        bin.mkdirs()
        val bytes = File("E:/AndroidProject/myai/.scratch/fix1203/user/t.ppt").readBytes()
        val cf = CompoundFile.open(bytes)
        val ppt = PptBinary.open(cf)
        if (ppt == null) { L.add("not a ppt"); out.writeText(L.joinToString("\n")); return }
        val cp = PptBinary.codepageOf(cf)
        val pgs = ppt.pages(cp)
        L.add("pages=${pgs.size}")
        census(ppt, cp, pgs)
        // 新判据的影响面：全 29 页里哪些形状会被判成「图表/图片内部的纯文字标注」而不再描边。
        // 期望只命中第 25 页那两个图例标签；表格单元格、连线、气泡都不该被卷进来。
        val size = ppt.pageSize()
        val wPt = PptBinary.toPoints(size[0]); val hPt = PptBinary.toPoints(size[1])
        var n = 0
        pgs.forEachIndexed { i, pg ->
            val shapes = runCatching { ppt.escherShapes(pg.container) }.getOrDefault(emptyList())
                .filter { !it.isDeleted && !it.isGroup }
            val boxes = shapes.map { sp ->
                val bb = sp.boundsUnits()
                val l = PptBinary.toPoints(bb[0]); val t = PptBinary.toPoints(bb[1])
                val r = PptBinary.toPoints(bb[2]); val b = PptBinary.toPoints(bb[3])
                val pic = (r - l) * (b - t) < 0.7 * wPt * hPt &&
                    sp.fillBlipIndexes().any { j -> runCatching { ppt.pictureOf(j) }.getOrNull() != null }
                doubleArrayOf(l, t, r, b, sp.id.toDouble(), if (pic) 1.0 else 0.0)
            }
            for (sp in shapes) {
                val bb = sp.boundsUnits()
                val l = PptBinary.toPoints(bb[0]); val t = PptBinary.toPoints(bb[1])
                val r = PptBinary.toPoints(bb[2]); val b = PptBinary.toPoints(bb[3])
                // 与 PptCanvasRenderer.isPictureLabel 同一判据（探针跑在 JVM，不复用 Android 类）。
                if (sp.fillBlipIndexes().isNotEmpty()) continue
                if (!boxes.any { it[5] > 0.5 && it[4].toInt() != sp.id &&
                        it[0] <= l && it[1] <= t && it[2] >= r && it[3] >= b }) continue
                if (sp.props[PptBinary.P_LINE_COLOR] == null) continue  // 本来就没线色，谈不上被抑制
                n++
                val master = runCatching { ppt.masterOf(pg) }.getOrNull()
                val txt = runCatching { ppt.styledShape(sp.rec, cp, master, ppt.fonts()) }
                    .getOrDefault(emptyList()).joinToString("") { it.text.trim() }.take(30)
                L.add("suppress pg${i + 1} id=${sp.id} rect=[${sp.left},${sp.top},${sp.right},${sp.bottom}] txt=\"$txt\"")
            }
        }
        L.add("suppressed total=$n")
        // 病根嫌疑：PptTableLayout 把第 25 页那两个图表图例标签当成表格，于是 drawTable
        // 按形状边框补出网格线——截图里那两个框的边正好和形状 rect 严丝合缝。
        for (sn in intArrayOf(6, 10, 24, 25)) {
            val pg = pgs[sn - 1]
            val master = runCatching { ppt.masterOf(pg) }.getOrNull()
            val shapes = runCatching { ppt.escherShapes(pg.container) }.getOrDefault(emptyList())
            val t = runCatching { PptTableLayout.detect(ppt, shapes, cp, master, ppt.fonts()) }.getOrNull()
            if (t == null) { L.add("table pg$sn = none"); continue }
            val filled = t.rows.flatten().count { sp ->
                sp.shape.props[PptBinary.P_FILL_COLOR] != null || sp.shape.blips.isNotEmpty()
            }
            L.add("table pg$sn rows=${t.rows.size}x${t.rows[0].size} cells=${t.rows.flatten().size} " +
                "filled=$filled xLines=${t.xLines.toList()} yLines=${t.yLines.toList()}")
            t.rows.forEachIndexed { r, row ->
                L.add("  row$r " + row.joinToString(" | ") {
                    "id=${it.shape.id}[${it.left},${it.top},${it.right},${it.bottom}]\"" +
                        runCatching { ppt.styledShape(it.shape.rec, cp, master, ppt.fonts()) }
                            .getOrDefault(emptyList()).joinToString("") { b -> b.text.trim() }.take(22) + "\""
                })
            }
        }
        // 判别样本：pg10 的表格单元格（WPS 里有框，必须保留描边）vs pg25 的两个图例标签
        //（WPS 里是纯文字、没有框）。把两边完整属性摊开对比，找出能分开它们的那一位。
        L.add("==== compare")
        for ((sn, ids) in listOf(10 to intArrayOf(207884, 207890, 207891), 25 to intArrayOf(99334, 99335, 99339),
                                 6 to intArrayOf(200707))) {
            val pg = pgs[sn - 1]
            val master = runCatching { ppt.masterOf(pg) }.getOrNull()
            val shapes = runCatching { ppt.escherShapes(pg.container) }.getOrDefault(emptyList())
            for (sp in shapes.filter { it.id in ids }) {
                L.add("pg$sn id=${sp.id} flags=0x" + Integer.toHexString(sp.flags) +
                    " rect=[${sp.left},${sp.top},${sp.right},${sp.bottom}]")
                L.add("   ALL props " + sp.props.entries.sortedBy { it.key }.joinToString(",") {
                    "0x" + Integer.toHexString(it.key) + "=0x" + Integer.toHexString(it.value)
                })
                L.add("   ALL blips " + sp.blips.entries.sortedBy { it.key }.joinToString(",") {
                    "0x" + Integer.toHexString(it.key) + "=" + it.value
                })
            }
        }
        for (sn in intArrayOf(21, 24, 25)) {
            val pg = pgs[sn - 1]
            val master = runCatching { ppt.masterOf(pg) }.getOrNull()
            val slide = runCatching { ppt.escherShapes(pg.container) }.getOrDefault(emptyList())
            L.add("==== slide=$sn shapes=${slide.size}")
            dumpShapes(ppt, sn, "slide", slide, master, cp)
            // 只取母版里 3 条「纯线段」当对照样本（方格纸横线）。
            val lines = runCatching { ppt.escherShapes(master) }.getOrDefault(emptyList())
                .filter { !it.isGroup && it.phType < 0 && (it.widthUnits <= 0 || it.heightUnits <= 0) }
                .take(3)
            dumpShapes(ppt, sn, "masterline", lines, master, cp)
        }
        for (f in bin.listFiles().orEmpty().filter { it.name.endsWith(".wmf") || it.name.endsWith(".emf") }) {
            val r = runCatching { WmfSvg.svg(f.readBytes()) }.getOrNull() ?: continue
            L.add("WMF ${f.name} box=${r.box.toList()} elements=${r.elements} skipped=${r.skipped}")
            L.add("   texts=" + r.texts.joinToString(" / ") { "[${it.text}]@${it.x},${it.y} fs=${it.size}" }.take(500))
            File(f.parentFile, f.name + ".svg").writeText(r.svg)
        }
        out.writeText(L.joinToString("\n"))
    }

    /**
     * 全量点题：统计「有线色但没有 LineStyle(0x1c4)」的形状有多少、都是些什么。
     * 新判据（线型+线色都有才描边）只会影响这批形状，先量化再改，别误伤表格框线。
     */
    private fun census(ppt: PptBinary, cp: Int, pgs: List<PptBinary.PageInfo>) {
        val a = PptBinary.P_LINE_COLOR
        val b = PptBinary.P_LINE_TYPE
        val noStyle = ArrayList<String>()
        var withStyle = 0
        var colored = 0
        for (pg in pgs) {
            val master = runCatching { ppt.masterOf(pg) }.getOrNull()
            for (sp in runCatching { ppt.escherShapes(pg.container) }.getOrDefault(emptyList())) {
                if (sp.isDeleted || sp.isGroup) continue
                val hasColor = sp.props[a] != null
                val hasStyle = sp.props[b] != null
                if (!hasColor) continue
                colored++
                if (hasStyle) { withStyle++; continue }
                val t = runCatching { ppt.styledShape(sp.rec, cp, master, ppt.fonts()) }
                    .getOrDefault(emptyList()).joinToString("|") { it.text.trim() }.take(50)
                val filled = sp.props[PptBinary.P_FILL_COLOR] != null || sp.blips.isNotEmpty()
                noStyle.add("pg${pgs.indexOf(pg) + 1} id=${sp.id} rect=[${sp.left},${sp.top},${sp.right},${sp.bottom}]" +
                    " line=0x" + Integer.toHexString(sp.props[a]!!) + " fill=$filled txt=\"$t\"")
            }
        }
        L.add("==== census colored=$colored withStyle=$withStyle withoutStyle=${noStyle.size}")
        noStyle.take(60).forEach { L.add("  " + it) }
    }

    private fun dumpShapes(
        ppt: PptBinary, sn: Int, tag: String, shapes: List<PptBinary.EscherShape>,
        master: PptBinary.Rec?, cp: Int
    ) {
        for (sp in shapes) {
            if (sp.isDeleted || sp.isGroup) continue
            val texts = runCatching { ppt.styledShape(sp.rec, cp, master, ppt.fonts()) }
                .getOrDefault(emptyList()).joinToString("|") { it.text.trim() }.take(120)
            val idx = sp.fillBlipIndexes()
            L.add("$tag sp id=${sp.id} flags=0x" + Integer.toHexString(sp.flags) +
                " ph=${sp.phType} rect=[${sp.left},${sp.top},${sp.right},${sp.bottom}]" +
                " name=" + sp.name())
            L.add("   props " + sp.props.entries.joinToString(",") {
                "0x" + Integer.toHexString(it.key) + "=" + it.value + "(0x" + Integer.toHexString(it.value) + ")"
            })
            L.add("   blips " + sp.blips.entries.joinToString(",") {
                "0x" + Integer.toHexString(it.key) + "=" + it.value
            })
            if (texts.isNotBlank()) L.add("   shapeText=\"$texts\"")
            for (i in idx) {
                val p = runCatching { ppt.pictureOf(i) }.getOrNull()
                if (p == null) { L.add("   fillBlip#$i -> null"); continue }
                val labs = runCatching { ppt.labelsOf(p) }.getOrDefault(emptySet())
                L.add("   fillBlip#$i -> type=0x" + Integer.toHexString(p.type) +
                    " bytes=${p.bytes.size} uid=${p.uid} labels=${labs.size}")
                L.add("     labels=" + labs.sorted().joinToString(" / ").take(400))
                val ext = when (p.type) { 0xF01B -> "wmf"; 0xF01D -> "emf"; else -> "raw" }
                val f = File(bin, "s${sn}_b${i}_${p.bytes.size}.$ext")
                if (!f.exists()) f.writeBytes(p.bytes)
            }
        }
    }
}

package com.example.myai

import com.example.myai.util.CompoundFile
import com.example.myai.util.EmfSvg
import com.example.myai.util.PptBinary
import com.example.myai.util.WmfSvg
import org.junit.Test
import java.io.File

/** 探针：第 25 页图表上的三个标签（'1000 tons / Baseline / Reduction scenario）各自从哪来、多大。 */
class PptChartLabelProbeTest {

    @Test
    fun probe() {
        val cf = CompoundFile.open(File("E:/AndroidProject/myai/.scratch/fix1203/user/t.ppt").readBytes())
        val cp = PptBinary.codepageOf(cf)
        val ppt = PptBinary.open(cf)!!
        val pg = ppt.pages(cp)[24]
        val sb = StringBuilder()
        val shapes = runCatching { ppt.escherShapes(pg.container) }.getOrDefault(emptyList())
        val texts = runCatching { ppt.shapeTexts(pg.container, cp) }.getOrDefault(emptyList())
        sb.append("slide25 shapes=${shapes.size} shapeTexts=${texts.size}\n")
        for (st in texts) {
            sb.append("  TXT role=${st.role} recStart=${st.shape?.start} text=[${st.text.replace("\n", "\\n")}]\n")
        }
        for (sp in shapes) {
            if (sp.isDeleted) continue
            val w = PptBinary.toPoints(sp.right - sp.left)
            val h = PptBinary.toPoints(sp.bottom - sp.top)
            sb.append("sp id=${sp.id} ph=${sp.phType}/${sp.phIdx} grp=${sp.groupId} rec=${sp.rec?.start} " +
                "rectPt=[$w x $h] name=${runCatching { sp.name() }.getOrDefault("?")} " +
                "fill=${sp.fillBlipIndexes().joinToString(",")}\n")
            for (idx in sp.fillBlipIndexes()) {
                val pic = runCatching { ppt.pictureOf(idx) }.getOrNull() ?: continue
                if (pic.bytes.size < 64) continue
                sb.append("   pic type=0x" + Integer.toHexString(pic.type) + " ext=" + pic.ext + " bytes=" + pic.bytes.size + "\n")
                val wmf = if (pic.type == PptBinary.BLIP_WMF) runCatching { WmfSvg.svg(pic.bytes) }.getOrNull() else null
                val emf = if (pic.type == PptBinary.BLIP_EMF) runCatching { EmfSvg.svg(pic.bytes, true) }.getOrNull() else null
                val box = wmf?.box ?: emf?.let { Regex("viewBox=\"([-0-9.]+) ([-0-9.]+) ([-0-9.]+) ([-0-9.]+)\"").find(it.svg)?.groupValues?.drop(1)?.map { s -> s.toDouble() }?.toDoubleArray() }
                val list: List<Triple<String, Double, Double>> = when {
                    wmf != null -> wmf.texts.map { Triple(it.text, it.size, it.y) }
                    emf != null -> emf.texts.map { Triple(it.text, it.size, it.y) }
                    else -> emptyList()
                }
                if (box != null && list.isNotEmpty()) {
                    val sx = w / box[2]
                    val sy = h / box[3]
                    sb.append("   box=" + box.joinToString(",") + " rectPt=${w}x${h} sx=" +
                        "%.5f".format(sx) + " sy=" + "%.5f".format(sy) + "\n")
                    for (t in list) {
                        sb.append("     txt[" + t.first + "] size=" + "%.1f".format(t.second) +
                            " -> pt(min*0.9)=" + "%.2f".format(t.second * minOf(sx, sy) * 0.9) +
                            " pt(sy)=" + "%.2f".format(t.second * sy) + "\n")
                    }
                } else if (list.isNotEmpty()) {
                    list.forEach { sb.append("     txt[" + it.first + "] size=" + it.second + " (no box)\n") }
                }
            }
        }
        File("E:/AndroidProject/myai/.scratch/fix1203/chartlabel.txt").writeText(sb.toString())
        println(sb)
    }
}

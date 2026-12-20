package com.example.myai

import com.example.myai.util.CompoundFile
import com.example.myai.util.PptBinary
import org.junit.Test
import java.io.File

/** 探针：t.ppt 母版/幻灯片里的日期、页脚、页码占位符存了什么文字、落在哪个矩形。 */
class PptFooterProbeTest {

    @Test
    fun probe() {
        val pptFile = File("E:/AndroidProject/myai/.scratch/fix1203/user/t.ppt")
        val bytes = pptFile.readBytes()
        val cf = CompoundFile.open(bytes)
        val cp = PptBinary.codepageOf(cf)
        val ppt = PptBinary.open(cf)!!
        val sb = StringBuilder()
        for (sn in listOf(1, 2, 24, 25)) {
            val pg = ppt.pages(cp)[sn - 1]
            val master = runCatching { ppt.masterOf(pg) }.getOrNull()
            val mShapes = runCatching { ppt.escherShapes(master) }.getOrDefault(emptyList())
            val sShapes = runCatching { ppt.escherShapes(pg.container) }.getOrDefault(emptyList())
            sb.append("== slide $sn masterShapes=${mShapes.size} slideShapes=${sShapes.size}\n")
            pg.textBlocks.forEachIndexed { i, blk ->
                sb.append("  BLK[$i] role=${blk.role} ${PptBinary.textRole(blk.role)} style=${blk.style} " +
                    "text=[" + ppt.textOf(blk.text, cp).replace("\n", "\\n").take(100) + "]\n")
            }
            for ((tag, list) in listOf("MASTER" to mShapes, "SLIDE" to sShapes)) {
                for (sp in list) {
                    if (sp.isDeleted) continue
                    if (sp.phType < 0) continue
                    val txt = runCatching { ppt.textOf(sp.rec, cp) }.getOrDefault("<err>")
                    sb.append("  $tag ph=${sp.phType}/${sp.phIdx} grp=${sp.groupId} id=${sp.id} " +
                        "rect=[${sp.left},${sp.top},${sp.right},${sp.bottom}] " +
                        "w=${PptBinary.toPoints(sp.right - sp.left)} h=${PptBinary.toPoints(sp.bottom - sp.top)} " +
                        "flags=0x" + Integer.toHexString(sp.flags) +
                        " text=[" + txt.replace("\n", "\\n") + "]\n")
                }
            }
        }
        File("E:/AndroidProject/myai/.scratch/fix1203/footerprobe.txt").writeText(sb.toString())
        println(sb)
    }
}

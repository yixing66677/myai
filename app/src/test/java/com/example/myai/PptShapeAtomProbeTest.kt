package com.example.myai

import com.example.myai.util.CompoundFile
import com.example.myai.util.PptBinary
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/** 临时量测：这份 .ppt 里到底有没有 PPT 层的 AutoShapeObject(0x0400)/ShapeAtom(0x0401)，以及第36页形状的名字。 */
class PptShapeAtomProbeTest {

    private val f = File("../.scratch/complex-samples/customGeo.ppt")

    @Test
    fun scanRawHeaders() {
        assumeTrue(f.isFile)
        val pd = CompoundFile.open(f.readBytes()).read("PowerPoint Document") ?: ByteArray(0)
        val hist = HashMap<Int, Int>()
        var pos = 0
        while (pos + 8 <= pd.size) {
            val head = (pd[pos].toInt() and 0xFF) or ((pd[pos + 1].toInt() and 0xFF) shl 8) or
                ((pd[pos + 2].toInt() and 0xFF) shl 16) or ((pd[pos + 3].toInt() and 0xFF) shl 24)
            val ver = head and 0xF
            val type = (head ushr 16) and 0xFFFF
            val len = (pd[pos + 4].toInt() and 0xFF) or ((pd[pos + 5].toInt() and 0xFF) shl 8) or
                ((pd[pos + 6].toInt() and 0xFF) shl 16) or ((pd[pos + 7].toInt() and 0xFF) shl 24)
            if (type == 0x0400 || type == 0x0401 || type == 0x0405 || type == 0x0406) hist.merge(type, 1, Int::plus)
            if (ver == 0xF) { pos += 8; continue }
            if (len < 0 || pos + 8 + len > pd.size) { pos += 4; continue }
            pos += 8 + len
        }
        println("RAW 0400/0401/0405/0406 = " + hist.entries.sortedBy { it.key }.joinToString(" ") { "%04X:%d".format(it.key, it.value) })
    }

    @Test
    fun dumpNames() {
        assumeTrue(f.isFile)
        val cf = CompoundFile.open(f.readBytes())
        val ppt = PptBinary.open(cf)!!
        val cp = PptBinary.codepageOf(cf)
        for (no in intArrayOf(36, 17)) {
            val pg = ppt.pages(cp).firstOrNull { it.no == no } ?: continue
            println("---- no=$no")
            for (sp in ppt.escherShapes(pg.container)) {
                if (sp.isDeleted) continue
                val b = sp.boundsUnits()
                println("   id=%d name=«%s» ph=%d rect=%s adj=%s/%s"
                    .format(sp.id, sp.name(), sp.phType, b.joinToString(","),
                        sp.prop(PptBinary.P_GEOM_ADJUST), sp.prop(PptBinary.P_GEOM_ADJUST2)))
            }
        }
    }

    /** 连接线两端挂在谁身上：MS-PPT 的连接图表 CnxAtom(0x040C)/CnxEvenAtom(0x040E)/CnxEfnAtom(0x040F)。 */
    @Test
    fun dumpCnx() {
        assumeTrue(f.isFile)
        val cf = CompoundFile.open(f.readBytes())
        val pd = cf.read("PowerPoint Document") ?: ByteArray(0)
        val ppt = PptBinary.open(cf)!!
        val cp = PptBinary.codepageOf(cf)
        val pg = ppt.pages(cp).firstOrNull { it.no == 17 } ?: return
        fun walk(r: PptBinary.Rec) {
            for (c in r.children) {
                if (c.type == 0x040C || c.type == 0x040D || c.type == 0x040E || c.type == 0x040F) {
                    val raw = runCatching { c.payload(pd) }.getOrDefault(ByteArray(0))
                    fun u16(k: Int) = if (raw.size >= k + 2) (raw[k].toInt() and 0xFF) or ((raw[k + 1].toInt() and 0xFF) shl 8) else -1
                    println("   %04X len=%d u16=[%s] hex=%s".format(c.type, raw.size,
                        (0 until minOf(raw.size / 2, 8)).joinToString(",") { u16(it * 2).toString() },
                        raw.take(24).joinToString(" ") { "%02X".format(it) }))
                }
                walk(c)
            }
        }
        println("== p17 cnx records")
        walk(pg.container!!)
    }

    /** p17 的连接线：全部属性 + 形状记录树，找「斜线方向/翻转」到底存在哪。 */
    @Test
    fun dumpConnectors() {
        assumeTrue(f.isFile)
        val cf = CompoundFile.open(f.readBytes())
        val pd = cf.read("PowerPoint Document") ?: ByteArray(0)
        val ppt = PptBinary.open(cf)!!
        val cp = PptBinary.codepageOf(cf)
        val pg = ppt.pages(cp).firstOrNull { it.no == 17 } ?: return
        for (sp in ppt.escherShapes(pg.container)) {
            if (sp.isDeleted || !sp.name().contains("Connector")) continue
            println("== id=${sp.id} ${sp.name()} flags=${sp.flags} rect=${sp.boundsUnits().joinToString(",")}")
            println("   props=" + sp.props.entries.sortedBy { it.key }.joinToString(" ") { "%04X=%d".format(it.key, it.value) })
            println("   complex=" + sp.complex.keys.joinToString(" ") { "%04X".format(it) })
            fun walk(r: PptBinary.Rec, depth: String) {
                for (c in r.children) {
                    val raw = runCatching { c.payload(pd) }.getOrDefault(ByteArray(0))
                    println("   $depth${"%04X".format(c.type)} inst=${"%X".format(c.instance)} len=${raw.size} " +
                        raw.take(40).joinToString(" ") { "%02X".format(it) })
                    walk(c, "$depth  ")
                }
            }
            walk(sp.rec, "")
        }
    }
}

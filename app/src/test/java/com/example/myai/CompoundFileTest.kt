package com.example.myai

import com.example.myai.util.CompoundFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * OLE2 复合文档容器的实测回归：样本是 apache/poi 的 test-data 里真实存盘的 .ppt/.doc
 * （用 `.scratch/fetch-samples.mjs` 拉的）。没有样本目录时整组跳过，免得别的机器误报失败。
 */
class CompoundFileTest {

    private val dir = System.getenv("MYAI_CFB_SAMPLES")?.takeIf { it.isNotBlank() }
        ?: "E:/AndroidProject/myai/.scratch/samples"

    /** 取匹配样本；目录缺失或一个都没有就跳过。 */
    private fun samples(pat: Regex): List<File> {
        val d = File(dir)
        assumeTrue("没有样本目录 $dir，跳过", d.isDirectory)
        val files = d.listFiles { f -> pat.matches(f.name) }?.sortedBy { it.name } ?: emptyList()
        assumeTrue("样本目录里没有可测文件，跳过", files.isNotEmpty())
        return files
    }

    @Test
    fun everySampleOpensAndListsStreams() {
        val problems = ArrayList<String>()
        for (f in samples(Regex(".*\\.(ppt|doc)"))) {
            try {
                val cf = CompoundFile.open(f.readBytes())
                assertTrue("${f.name} 一个流都没有", cf.streams.isNotEmpty())
            } catch (t: Throwable) {
                problems.add("${f.name}: ${t.message}")
            }
        }
        assertEquals("有文件打不开：\n" + problems.joinToString("\n"), 0, problems.size)
    }

    @Test
    fun pptHasDocumentStreamStartingWithARecord() {
        for (f in samples(Regex(".*\\.ppt"))) {
            val cf = CompoundFile.open(f.readBytes())
            val doc = cf.read("PowerPoint Document")
            assertNotNull("${f.name} 没有 PowerPoint Document 流", doc)
            assertTrue("${f.name} 的 PowerPoint Document 太小", doc!!.size > 8)
            // 8 字节记录头：偏移 0-1 是 verInstance，高 4 位是 ver（0xF=容器、0x0=原子）。
            val ver = doc[1].toInt() and 0xF0
            assertTrue("${f.name} 首记录 ver=$ver 不是容器/原子", ver == 0xF0 || ver == 0x00)
        }
    }

    @Test
    fun docHasWordDocumentStreamWithFibMagic() {
        for (f in samples(Regex(".*\\.doc"))) {
            val cf = CompoundFile.open(f.readBytes())
            val word = cf.read("WordDocument")
            assertNotNull("${f.name} 没有 WordDocument 流", word)
            // FIB 开头 wIdent 必须是 0xA5EC（Word 6/95 的老变体是 0x5457）。
            val wIdent = (word!![0].toInt() and 0xFF) or ((word[1].toInt() and 0xFF) shl 8)
            assertTrue("${f.name} wIdent=$wIdent 不是 Word FIB", wIdent == 0xA5EC || wIdent == 0x5457)
            assertNotNull("${f.name} 既没有 0Table 也没有 1Table", cf.findAny("0Table", "1Table"))
        }
    }

    @Test
    fun smallStreamsComeOutOfTheMiniStream() {
        val files = samples(Regex(".*\\.(ppt|doc)"))
        var mini = 0
        var regular = 0
        for (f in files) {
            val cf = CompoundFile.open(f.readBytes())
            for (e in cf.streams.filter { it.size in 1..4095 }.take(4)) {
                assertEquals("${f.name}/${e.name} 迷你流读出的长度和目录不符", e.size.toInt(), cf.read(e).size)
                mini++
            }
            for (e in cf.streams.filter { it.size >= 4096 }.take(2)) {
                assertEquals("${f.name}/${e.name} 常规流读出的长度和目录不符", e.size.toInt(), cf.read(e).size)
                regular++
            }
        }
        assertTrue("样本里没有小于 cutoff 的流可验", mini > 0)
        assertTrue("样本里没有不小于 cutoff 的流可验", regular > 0)
    }

    /**
     * 容器读得对不对的硬证据：属性集流（[MS-PROPSET]，名字带一个 0x05 前缀 + SummaryInformation /
     * DocumentSummaryInformation）自带一堆「相对偏移」，只要读出的字节错一格，这些偏移就会掉到流外。
     * 断言分两层——
     *  · 头：字节序 FE FF + 版本 0 + 属性集个数 1..8；
     *  · 第 0 段：段大小、属性个数、每条 (ID, 偏移) 全部落在段内（段宽能到 1120 字节、跨 19 个迷你扇区，
     *    足以验到迷你链的接续，而不只是起点）。
     * 第 1 段（自定义属性）走的是 OLE 1.0 的「CodePage + ID 数组 + 偏移数组」平行布局，
     * 不按成对 (ID,偏移) 排，所以只验它的大小是否恰好落在流尾，不去套属性口径。
     */
    @Test
    fun propsetStreamsAreInternallyConsistent() {
        var miniChecked = 0
        var wideChecked = 0
        for (f in samples(Regex(".*\\.(ppt|doc)"))) {
            val cf = CompoundFile.open(f.readBytes())
            for (e in cf.streams.filter { it.name.length > 1 && it.name[0].code == 5 && it.name.endsWith("SummaryInformation") }) {
                val b = cf.read(e)
                val via = if (e.size < cf.miniCutoff) "迷你链" else "常规链"
                val tag = "${f.name}/${e.name} ${b.size}B $via"
                assertEquals("$tag 长度和目录不符", e.size.toInt(), b.size)
                if (b.size < 64) continue
                assertEquals("$tag 字节序不是 FE FF", 0xFFFE, le16(b, 0))
                assertEquals("$tag version 不是 0", 0, le16(b, 2))
                val nsets = le32(b, 24)
                assertTrue("$tag 属性集个数 $nsets 不合理", nsets in 1..8)
                val off0 = le32(b, 28 + 16)
                assertTrue("$tag 第 0 段偏移 $off0 超出流长", off0 in 8 until b.size)
                val size0 = le32(b, off0)
                assertTrue("$tag 第 0 段 $size0 字节自 $off0 起放不下", size0 >= 8 && off0 + size0 <= b.size)
                val np = le32(b, off0 + 4)
                assertTrue("$tag 第 0 段属性个数 $np 不合理", np in 1..128)
                for (j in 0 until np) {
                    val at = off0 + 8 + j * 8
                    assertTrue("$tag 第 0 段第 $j 条属性越界", at + 8 <= off0 + size0)
                    val pid = le32(b, at)
                    val po = le32(b, at + 4)
                    assertTrue("$tag 第 0 段属性 ID=$pid 不合理", pid in 1..0xFFFF)
                    assertTrue("$tag 第 0 段属性偏移 $po 超出段长 $size0", po in 8..size0)
                }
                for (k in 1 until nsets) {
                    val o = le32(b, 28 + k * 20 + 16)
                    val s = if (o in 8 until b.size) le32(b, o) else -1
                    assertTrue("$tag 第 $k 段 $s 字节自 $o 起放不下", o in 8 until b.size && o + s <= b.size)
                }
                if (e.size < cf.miniCutoff) miniChecked++
                if (size0 > 512) wideChecked++
            }
        }
        assertTrue("样本里没有走迷你链的属性集可验", miniChecked > 0)
        assertTrue("样本里没有跨多个迷你扇区的段可验", wideChecked > 0)
    }

    @Test
    fun directoryListingIncludesRootAndNestedNames() {
        val cf = CompoundFile.open(samples(Regex(".*\\.ppt")).first().readBytes())
        val listing = cf.listing()
        assertTrue("清单里没有根存储：$listing", listing.any { it.contains("根存储") })
        assertTrue("清单里没有 PowerPoint Document：$listing", listing.any { it.contains("PowerPoint Document") })
        // 嵌入对象流的名字带 0x01 前缀，目录展开必须原样留着（后面抠图表/OLE 全靠它）。
        val anyWeird = cf.streams.any { it.name.isNotEmpty() && it.name[0].code <= 0x05 }
        assertTrue("这个样本没有 0x01 前缀的嵌入流，换一个再验", anyWeird || !listing.any { it.contains("Object") })
    }

    private fun le16(b: ByteArray, at: Int): Int =
        (b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8)

    private fun le32(b: ByteArray, at: Int): Int =
        (b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8) or
            ((b[at + 2].toInt() and 0xFF) shl 16) or ((b[at + 3].toInt() and 0xFF) shl 24)
}

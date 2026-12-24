package com.example.myai.util

import android.graphics.Bitmap

/**
 * Word 97-2003（.doc）二进制解析：FIB → 片表（Clx/PlcPcd）→ 正文 → PAPX/CHPX 段落字符属性 → 内嵌图。
 *
 * 口径按 [MS-DOC]：
 *  · 正文是按「片」存的，`WordDocument` 流里不一定连续，要按 PlcPcd 的 CP 顺序拼；
 *  · 片可能压成单字节（fc 最高位 0x40000000），单字节按 cp1252 解，双字节按 UTF-16LE；
 *  · 段落/字符属性分别在 PAPX/CHPX 的 FKP 页里，按**文件偏移 fc** 指路；要先把 fc 折回 CP 才能对上文字；
 *  · 图片是正文里的 0x01 字符 + CHPX 的 sprmCPicLocation（fc 指向 Data 流）。
 *
 * 不做、但会如实计数报出来的：文本框故事（ccpFtn 之后的 CP）、项目符号编号的实际字形（只画层级缩进）、
 * 表格的列宽（按「单元格 | 单元格」线性排，保证内容都在）。
 */
class DocBinary private constructor(
    val text: String,
    val paragraphs: List<Para>,
    val warnings: List<String>
) {

    class Span(
        val text: String,
        val image: String? = null,
        val bold: Boolean = false,
        val italic: Boolean = false,
        val size: Double = 10.5,
        val color: Int? = null,
        val fontName: String? = null,
        val imageMaxHeight: Double? = null,
        val imageBitmap: Bitmap? = null,
        val imageWidth: Float? = null,
        val underline: Boolean = false
    )

    /** 段落制表位。[align] 0=左 1=中 2=右；[leader] 0=无 1=点 2=连字符 3=下划线。 */
    class TabStop(val posTwips: Int, val align: Int, val leader: Int)

    /** DOCX 浮动文本框：相对锚点段落定位，不占正文流高度。单位 pt。 */
    class TextBox(
        val paragraphs: List<Para>,
        val offsetXPt: Float,
        val offsetYPt: Float,
        val widthPt: Float,
        val heightPt: Float,
        val padLeftPt: Float,
        val padRightPt: Float,
        val padTopPt: Float,
        val padBottomPt: Float,
        val anchorTop: Boolean = true,
        val borderW: Float = 0f,
        val borderColor: Int? = null
    )

    /**
     * 一段正文。[jc] 0=左 1=中 2=右 3=两端；缩进单位 twip；[level] 是列表层级（没列表为 0）。
     * [cellEnd] 表示这是表格单元格的结束（和下一段的文字接在同一行里）。
     */
    class Para(
        val spans: List<Span>,
        val jc: Int, val indLeft: Int, val indFirst: Int,
        val before: Int, val after: Int,
        val level: Int, val cellEnd: Boolean, val isRowEnd: Boolean,
        /** 表格列边界（twip，累计 x），来自 PAPX 的 sprmTDefTable；空=没拿到。 */
        val tcCenters: IntArray = IntArray(0),
        val inTable: Boolean = false,
        val pageBreakBefore: Boolean = false,
        /** 行距倍数（auto）；0 表示沿用旧版默认。 */
        val lineSpacingMult: Float = 0f,
        /** 固定行高（pt）；>0 时优先于倍数（exact 或已对齐文档网格）。 */
        val lineHeightPt: Float = 0f,
        /** 段落标记字号（pt）；空段落靠它撑高度。 */
        val defaultSize: Double = 0.0,
        val tabs: List<TabStop> = emptyList(),
        /** 页眉页脚下边框（来自 pBdr/bottom）。 */
        val borderBottomPt: Float = 0f,
        val borderBottomColor: Int? = null,
        /** 本段锚定的浮动文本框（绘制完本段首行后叠加，不影响流式高度）。 */
        val textBoxes: List<TextBox> = emptyList()
    )

    fun html(maxPages: Int = 200, leadingText: String? = null): DocHtml.Out {
        val list = paragraphs.toMutableList()
        if (!leadingText.isNullOrBlank()) {
            val block = leadingText.lineSequence().take(40).mapIndexed { i, line ->
                Para(listOf(Span(line, bold = i == 0)), 0, 0, 0, 0, if (i == 0) 60 else 0, 0, false, false)
            }.toList()
            list.addAll(0, block)
        }
        return DocHtml.build(list, maxPages)
    }

    companion object {

        fun open(cf: CompoundFile): DocBinary? {
            val wd = cf.read("WordDocument") ?: return null
            if (wd.size < 0x200 || u16(wd, 0) != 0xA5EC) return null
            val flags = u16(wd, 0x0A)
            if (flags and 0x100 != 0) throw IllegalStateException("这份 .doc 加了密码，解不开")
            val which = (flags shr 9) and 1
            val table = cf.read(if (which == 1) "1Table" else "0Table") ?: ByteArray(0)
            if (table.isEmpty()) return null
            val data = cf.read("Data")
            picDebugLog.clear()
            val ccpText = i32(wd, 0x4C).coerceAtLeast(0)
            val pieces = pieces(wd, table)
            if (pieces.isEmpty()) return null
            val (docText, warnings) = mainText(wd, pieces, ccpText)
            val fonts = fontNames(wd, table)
            val chps = chpRuns(wd, table, pieces, fonts)
            val paps = papRuns(wd, table, pieces, data)
            val pics = HashMap<Int, String>()
            val floats = scanBlips(wd, data, table)
            var spaList = ArrayList<Spa>()
            for (idx in 0..60) {
                val (sfc, slcb) = fcLcb(wd, idx)
                val c = parseSpa(wd, table, sfc, slcb)
                if (c.size > spaList.size) spaList = ArrayList(c)
            }
            val allSpaUris = spaList.mapTo(HashSet()) { it.uri }
            val allSpaKeys = spaList.flatMapTo(HashSet()) { it.keys }
            val paraCps = ArrayList<IntRange>()
            val paras = buildParagraphs(docText, chps, paps, data, pics, floats, spaList, warnings, paraCps).toMutableList()
            val consumedSpaUris = allSpaUris - spaList.mapTo(HashSet()) { it.uri }
            val consumedSpaKeys = allSpaKeys - spaList.flatMapTo(HashSet()) { it.keys }
            // WPS/Word 把矢量图形放在 OfficeArt（绘图表）里，正文只留 Plcfspa 锚点：
            // 锚点给「形状 id + 显示尺寸 + 锚在哪一段」，三样齐了才排得像 Word/WPS。
            val shapes = shapesById(listOf(table, data))
            val fspas = parseFspaTable(wd, table, ccpText, shapes.keys)
            if (fspas.isNotEmpty()) {
                placeAnchoredShapes(paras, paraCps, fspas, shapes, warnings)
            } else {
                // 另一种存法（OfficeArt 紧跟 FSPA）或干脆没有锚点表：退回按文档流补入。
                val (graphics, approx) = scanVectorShapes(listOf(table, data), consumedSpaUris, consumedSpaKeys)
                if (graphics.isNotEmpty()) {
                    // 同一批无锚点图形放一个行内段落：并排显示；插在第一张位图后，接近 Word 的常见图文顺序
                    val spans = ArrayList<Span>()
                    graphics.forEachIndexed { i, g ->
                        if (i > 0) spans.add(Span("    "))
                        spans.add(Span("", g))
                    }
                    val shapePara = Para(spans, 0, 0, 0, 0, 120, 0, false, false)
                    val firstBitmap = paras.indexOfFirst { p -> p.spans.any { it.image != null && !it.image.startsWith("data:image/svg") } }
                    paras.add(if (firstBitmap >= 0) firstBitmap + 1 else paras.size, shapePara)
                    warnings.add("补入 ${graphics.size} 个 OfficeArt 矢量图形（本机没拿到锚点，按图文顺序插入）")
                }
                if (approx > 0) warnings.add("$approx 个图形的预设几何本机按矩形近似")
            }
            // 给模型看的纯文字：段落/单元格标记换行，其余控制符（图片占位 0x01、域标记等）一律剔掉。
            val plain = docText.replace('\r', '\n').replace('\u0007', '\n')
                .filter { it >= ' ' || it == '\n' || it == '\t' }
            return DocBinary(plain, paras, warnings)
        }

        // ---------- FIB / 片表 ----------

        private class Piece(val cp0: Int, val cp1: Int, val fc: Int, val compressed: Boolean)

        private fun pieces(wd: ByteArray, table: ByteArray): List<Piece> {
            val fcClx = i32(wd, 418); val lcbClx = i32(wd, 422)
            if (fcClx < 0 || lcbClx <= 0 || fcClx + lcbClx > table.size) return emptyList()
            var at = fcClx
            val end = fcClx + lcbClx
            // Prc（属性页）直接跳过：clxt=1 后面跟 2 字节长度。
            while (at < end && (table[at].toInt() and 0xFF) == 1) {
                val cb = u16(table, at + 1)
                at += 3 + cb
            }
            if (at + 5 > end || (table[at].toInt() and 0xFF) != 2) return emptyList()
            val lcb = i32(table, at + 1)
            val plc = at + 5
            if (lcb < 16 || plc + lcb > table.size) return emptyList()
            val n = (lcb - 4) / 12
            val out = ArrayList<Piece>(n)
            for (k in 0 until n) {
                val cp0 = i32(table, plc + k * 4)
                val cp1 = i32(table, plc + (k + 1) * 4)
                val pcdAt = plc + (n + 1) * 4 + k * 8
                val fcRaw = i32(table, pcdAt + 2)
                val comp = (fcRaw and 0x40000000) != 0
                var fc = fcRaw and 0x3FFFFFFF
                if (comp) fc /= 2
                if (cp1 <= cp0 || fc < 0 || fc > wd.size) continue
                out.add(Piece(cp0, cp1, fc, comp))
            }
            return out
        }

        /** 正文再拼回来；CP 超过 ccpText 的是脚注/页眉页脚/文本框故事，不进正文，但计数报出来。 */
        private fun mainText(wd: ByteArray, pieces: List<Piece>, ccpText: Int): Pair<String, MutableList<String>> {
            val sb = StringBuilder()
            var extra = 0
            for (p in pieces) {
                if (p.cp0 >= ccpText) { extra += p.cp1 - p.cp0; continue }
                val cch = minOf(p.cp1, ccpText) - p.cp0
                if (p.compressed) {
                    val n = minOf(cch, wd.size - p.fc)
                    if (n > 0) sb.append(String(wd, p.fc, n, cp1252()))
                } else {
                    val n = minOf(cch * 2, wd.size - p.fc)
                    if (n > 0) sb.append(String(wd, p.fc, n / 2 * 2, Charsets.UTF_16LE))
                }
            }
            while (sb.length < ccpText) sb.append('\r')
            if (sb.length > ccpText) sb.setLength(ccpText)
            val w = ArrayList<String>()
            if (extra > 0) w.add("另有 $extra 字在文本框/页脚里，这一版只在正文里排")
            return sb.toString() to w
        }

        /**
         * fc（文件偏移）→ CP。压在单字节里的片按 1 字节 1 字算。
         *
         * FKP 里的 rgfc 和片表 PCD 用的是同一套 FC 口径：压缩片的 fc 带 0x40000000、
         * 数值是字节偏移的两倍（[MS-DOC] 2.9.2），所以先折回真字节偏移再比，
         * 不然压缩片（中文/西文单字节稿）的段落/字符属性一条都对不上。
         */
        private fun cpOfFc(pieces: List<Piece>, raw: Int): Int {
            val fc = if ((raw and 0x40000000) != 0) (raw and 0x3FFFFFFF) / 2 else raw
            for (p in pieces) {
                val bpc = if (p.compressed) 1 else 2
                val start = p.fc
                val end = p.fc + (p.cp1 - p.cp0) * bpc
                if (fc in start until end) return p.cp0 + (fc - start) / bpc
            }
            return -1
        }

        // ---------- 属性运行 ----------

        private class Chp(
            val bold: Boolean = false, val italic: Boolean = false, val size: Double = 10.5,
            val color: Int? = null, val picFc: Int = 0, val fontName: String? = null
        )

        private class Pap(
            val jc: Int = 0, val indLeft: Int = 0, val indFirst: Int = 0,
            val before: Int = 0, val after: Int = 0, val level: Int = -1,
            val inTable: Boolean = false, val rowEnd: Boolean = false,
            val tcCenters: IntArray = IntArray(0)
        )

        private class Run<T>(val cp0: Int, val cp1: Int, val props: T)

        private fun fcLcb(wd: ByteArray, idx: Int): Pair<Int, Int> =
            i32(wd, 154 + idx * 8) to i32(wd, 158 + idx * 8)

        /**
         * FIBRgFcLcb97 的第 15 项是 SttbfFFn。每条 FFN 由 1 字节长度 + cbCFFN 字节组成，
         * 字体名固定在 FFN 数据起点后 39 字节（UTF-16LE）。CHPX 的 sprmRFnt 存的就是这张表的下标。
         */
        internal fun fontNames(wd: ByteArray, table: ByteArray): List<String> {
            val (fc, lcb) = fcLcb(wd, 15)
            if (fc < 4 || lcb < 8 || fc + lcb > table.size) return emptyList()
            val end = fc + lcb
            val out = ArrayList<String>()
            var at = fc + 4                       // STTBF 头（fExtChar + cbMac）
            while (at < end && out.size < 512) {
                val cb = table[at].toInt() and 0xFF
                val dataAt = at + 1
                val next = dataAt + cb
                if (cb < 40 || next > end) break
                val nameAt = dataAt + 39
                val name = StringBuilder()
                var p = nameAt
                while (p + 1 < next && name.length < 64) {
                    val ch = u16(table, p).toChar()
                    if (ch == '\u0000') break
                    name.append(ch)
                    p += 2
                }
                if (name.isNotBlank()) out.add(name.toString().trim())
                at = next
            }
            return out
        }

        /**
         * PlcfBteChpx/Papx 在 Table 流里，但它的页号指向 **WordDocument 流**的 512 字节页
         * （[MS-DOC] 2.9.1：pn 是 WordDocument 里的页号）。
         */
        private fun fkpPages(wd: ByteArray, table: ByteArray, idx: Int): List<Int> {
            val (fc, lcb) = fcLcb(wd, idx)
            if (fc < 0 || lcb < 8 || fc + lcb > table.size) return emptyList()
            val n = (lcb - 4) / 8
            val out = ArrayList<Int>(n)
            for (k in 0 until n) {
                val pn = i32(table, fc + (n + 1) * 4 + k * 4) * 512
                if (pn in 0 until wd.size) out.add(pn)
            }
            return out
        }

        private fun runBounds(page: ByteArray, count: Int): Pair<IntArray, Int> {
            val fc = IntArray(count + 1) { i32(page, it * 4) }
            return fc to (count + 1) * 4
        }

        private fun chpRuns(wd: ByteArray, table: ByteArray, pieces: List<Piece>, fonts: List<String>): List<Run<Chp>> {
            val out = ArrayList<Run<Chp>>()
            for (pn in fkpPages(wd, table, 12)) {
                if (pn < 0 || pn + 512 > wd.size) continue
                val page = wd.copyOfRange(pn, pn + 512)
                val crun = page[511].toInt() and 0xFF
                if (crun <= 0 || crun > 101) continue
                val (rgfc, rgbAt) = runBounds(page, crun)
                for (i in 0 until crun) {
                    val cp0 = cpOfFc(pieces, rgfc[i]); val cp1 = cpOfFc(pieces, rgfc[i + 1])
                    if (cp0 < 0 || cp1 <= cp0) continue
                    val b = page[rgbAt + i].toInt() and 0xFF
                    var chp = Chp()
                    if (b != 0) {
                        val off = b * 2
                        if (off < 511) {
                            val cb = page[off].toInt() and 0xFF
                            if (cb > 0 && off + 1 + cb <= 512)
                                chp = parseChp(page, off + 1, cb, fonts)
                        }
                    }
                    out.add(Run(cp0, cp1, chp))
                }
            }
            out.sortBy { it.cp0 }
            return out
        }

        private fun papRuns(wd: ByteArray, table: ByteArray, pieces: List<Piece>, data: ByteArray?): List<Run<Pap>> {
            val runList = ArrayList<Run<Pap>>()
            for (pn in fkpPages(wd, table, 13)) {
                if (pn < 0 || pn + 512 > wd.size) continue
                val page = wd.copyOfRange(pn, pn + 512)
                val crun = page[511].toInt() and 0xFF
                if (crun <= 0 || crun > 29) continue
                val (rgfc, rgbAt) = runBounds(page, crun)
                for (i in 0 until crun) {
                    val cp0 = cpOfFc(pieces, rgfc[i]); val cp1 = cpOfFc(pieces, rgfc[i + 1])
                    if (cp0 < 0 || cp1 <= cp0) continue
                    val b = page[rgbAt + i].toInt() and 0xFF
                    var pap = Pap()
                    if (b != 0) {
                        val off = b * 2
                        if (off < 511) {
                            val cb = page[off].toInt() and 0xFF
                            var grpAt = 0; var grpLen = 0
                            if (cb != 0) {
                                grpAt = off + 3; grpLen = cb * 2 - 3
                            } else if (off + 4 < 511) {
                                // cb==0 的扩展头实测是 4 字节（cb + 2 字节长度 + 1 字节），
                                // 头后面才是第一个 sprm。按 5 字节跳会整体错一位（实测整段属性全丢）。
                                grpAt = off + 4; grpLen = 511 - grpAt
                            }
                            if (grpLen > 0 && grpAt + grpLen <= 512) pap = parsePap(page, grpAt, grpLen, data)
                        }
                    }
                    runList.add(Run(cp0, cp1, pap))
                }
            }
            runList.sortBy { it.cp0 }
            return runList
        }

        /** sprm 遍历：spra 决定操作数长度（[MS-DOC] 2.2.5）。回调给操作数起点/长度，变长属性要用。 */
        private inline fun sprms(d: ByteArray, at: Int, len: Int, onSprm: (Int, Int, Int, Int) -> Unit) {
            var i = at
            val end = at + len
            while (i + 2 <= end) {
                val op = u16(d, i)
                val spra = (op shr 13) and 7
                i += 2
                val size = when (spra) {
                    0, 1 -> 1
                    2, 4, 5 -> 2
                    3 -> 4
                    7 -> 3
                    else -> {
                        // spra 6 的变长操作数：**2 字节长度**在前（实测 0xD608 的 TDefTable：
                        // `08 D6 | 30 00 | 02 00 ...` → 48 字节、接着 itcMac=2）。
                        // 按「1 字节 cb + 255 转义」读会整体错一位，后面的 sprm 全歪。
                        if (i + 2 > end) break
                        val cb = u16(d, i)
                        i += 2
                        cb
                    }
                }
                if (i + size > end) break
                val v = when {
                    size == 1 -> d[i].toInt() and 0xFF
                    size == 2 -> u16(d, i)
                    size == 3 -> (d[i].toInt() and 0xFF) or ((d[i + 1].toInt() and 0xFF) shl 8) or
                        ((d[i + 2].toInt() and 0xFF) shl 16)
                    size >= 4 -> i32(d, i)
                    else -> 0
                }
                onSprm(op, v, i, size)
                i += size
            }
        }

        private fun parseChp(d: ByteArray, at: Int, len: Int, fonts: List<String>): Chp {
            var bold = false; var italic = false; var size = 10.5; var color: Int? = null; var pic = 0
            var fontIndex = -1
            sprms(d, at, len) { op, v, _, _ ->
                when (op) {
                    0x0835 -> bold = when (v) { 1 -> true; 0 -> false; else -> (v and 1) == 1 }
                    0x0836 -> italic = when (v) { 1 -> true; 0 -> false; else -> (v and 1) == 1 }
                    0x4A43 -> if (v in 2..400) size = v / 2.0
                    0x2A42 -> color = colorOfIco(v)
                    0x4A4F -> fontIndex = v
                    0x6A03 -> pic = v
                }
            }
            return Chp(bold, italic, size, color, pic, fonts.getOrNull(fontIndex))
        }

        private fun parsePap(d: ByteArray, at: Int, len: Int, data: ByteArray? = null, depth: Int = 0): Pap {
            var jc = 0; var il = 0; var fl = 0; var before = 0; var after = 0
            var level = -1; var inTable = false; var rowEnd = false
            var centers = IntArray(0)
            sprms(d, at, len) { op, v, pos, size ->
                when (op) {
                    0x2403 -> jc = v
                    0x840F -> il = s16(v)
                    0x845E -> il = s16(v) / 4      // 同 0x840F，但单位是 1/80 磅
                    0x8410 -> fl = s16(v)
                    0x8460 -> fl = s16(v) / 4
                    0xA413 -> before = v
                    0xA414 -> after = v
                    0x260A -> level = v
                    0x460B -> if (v > 0) level = if (level < 0) 0 else level
                    0x2416 -> inTable = v != 0
                    0x2417 -> rowEnd = v != 0
                    0xD608 -> tcDef(d, pos, size)?.let { centers = it }
                    0x6649 -> {
                        // 超长 PAPX 存在 Data 流里，这里只有个 FC。表格列定义经常躲在这。
                        if (data != null && depth < 2) {
                            val h = hugePapx(data, v, depth)
                            if (h != null) {
                                if (h.inTable) inTable = true
                                if (h.rowEnd) rowEnd = true
                                if (h.tcCenters.size > 1) centers = h.tcCenters
                                if (h.jc != 0) jc = h.jc
                                if (h.indLeft != 0) il = h.indLeft
                                if (h.indFirst != 0) fl = h.indFirst
                                if (h.before != 0) before = h.before
                                if (h.after != 0) after = h.after
                                if (h.level >= 0) level = h.level
                            }
                        }
                    }
                }
            }
            return Pap(jc, il, fl, before, after, level, inTable, rowEnd, centers)
        }

        /** sprmTDefTable 操作数：itcMac(2) + rgdxaCenter((n+1)×2)。列宽就是相邻两个中心线的差。 */
        private fun tcDef(d: ByteArray, pos: Int, size: Int): IntArray? {
            if (size < 4) return null
            val n = u16(d, pos)
            if (n <= 0 || n > 64) return null
            if (size < 2 + 2 * (n + 1)) return null
            return IntArray(n + 1) { s16(u16(d, pos + 2 + it * 2)) }
        }

        /** sprmPHugePapx 指向 Data 流的超长 PAPX：cb 字节在其后 2 字节是 istd；cb==0 时头 4 字节。 */
        private fun hugePapx(data: ByteArray, fc: Int, depth: Int): Pap? {
            if (fc < 0 || fc + 4 > data.size) return null
            val cb = data[fc].toInt() and 0xFF
            val grpAt: Int; val grpLen: Int
            if (cb > 0) {
                grpAt = fc + 3; grpLen = cb * 2 - 3
            } else {
                grpAt = fc + 4; grpLen = minOf(511, data.size - grpAt)
            }
            if (grpLen <= 0 || grpAt + grpLen > data.size) return null
            return parsePap(data, grpAt, grpLen, data, depth + 1)
        }

        /** sprmCIco：0=自动（跟样式），1..16 是配色表前 16 项，0x80 之后是 blue/green 等固定索引。 */
        private fun colorOfIco(v: Int): Int? = when (v) {
            0 -> null
            1 -> 0x000000
            2 -> 0x0000FF
            3 -> 0x00FFFF
            4 -> 0x00FF00
            5 -> 0xFF00FF
            6 -> 0xFF0000
            7 -> 0xFFFF00
            8 -> 0xFFFFFF
            9 -> 0x000080
            10 -> 0x008080
            11 -> 0x008000
            12 -> 0x800080
            13 -> 0x800000
            14 -> 0x808000
            15 -> 0x808080
            16 -> 0xC0C0C0
            else -> null
        }

        // ---------- 组段 ----------

        private fun buildParagraphs(
            text: String, chps: List<Run<Chp>>, paps: List<Run<Pap>>,
            data: ByteArray?, pics: HashMap<Int, String>, floatBlips: List<String>,
            spaList: MutableList<Spa>, warnings: MutableList<String>,
            paraCps: MutableList<IntRange>? = null
        ): List<Para> {
            val out = ArrayList<Para>()
            var field = 0                       // 0=普通 1=域指令 2=域结果
            val spans = ArrayList<Span>()
            val tm = StringBuilder()
            var tBold = false; var tItalic = false; var tSize = 11.0; var tColor: Int? = null
            var tFontName: String? = null
            var picCount = 0; var picFail = 0; var floatPending = 0
            /** FLOAT 占位符按正文出现顺序对应的 PICF 显示尺寸（pt）；补浮动图时照它画，不再一律撑满正文宽。 */
            val floatSizes = ArrayList<Pair<Double, Double>?>()
            var paraStart = 0                   // 当前段落的起始 CP
            var cp = 0                          // endPara 要按它记段落占的 CP 区间
            val usedInline = HashSet<String>()

            fun flushSpan() {
                if (tm.isNotEmpty()) {
                    val text = normalizeSymbolText(tFontName, tm.toString())
                    spans.add(Span(text, null, tBold, tItalic, tSize, tColor,
                        tFontName?.takeUnless { isSymbolFont(it) }))
                    tm.setLength(0)
                }
            }

            fun endPara(cell: Boolean, row: Boolean, pap: Pap) {
                flushSpan()
                if (spans.isNotEmpty() || pap.indLeft > 0 || cell || pap.inTable) {
                    out.add(Para(ArrayList(spans), pap.jc, pap.indLeft, pap.indFirst,
                        pap.before, pap.after, maxOf(pap.level + 1, 0), cell, row,
                        pap.tcCenters, pap.inTable))
                    // 记下这段占用的 CP 区间：浮动图形的锚点 CP 要靠它找回该排到哪一段。
                    paraCps?.add(paraStart..cp)
                }
                paraStart = cp + 1
                spans.clear()
            }

            fun chpAt(cp: Int): Chp? = chps.firstOrNull { cp >= it.cp0 && cp < it.cp1 }?.props
            fun papAt(cp: Int): Pap = paps.firstOrNull { cp >= it.cp0 && cp < it.cp1 }?.props ?: Pap()

            while (cp < text.length) {
                val c = text[cp]
                if (c == '\u0013') { field = 1; cp++; continue }
                if (c == '\u0014') { field = 2; cp++; continue }
                if (c == '\u0015') { field = 0; cp++; continue }
                if (field == 1) { cp++; continue }
                val chp = chpAt(cp)
                if (chp != null && (chp.bold != tBold || chp.italic != tItalic ||
                        kotlin.math.abs(chp.size - tSize) > 0.01 || chp.color != tColor || chp.fontName != tFontName)) {
                    flushSpan()
                    tBold = chp.bold; tItalic = chp.italic; tSize = chp.size; tColor = chp.color; tFontName = chp.fontName
                }
                when {
                    c == '\r' -> { endPara(false, false, papAt(cp)); cp++ }
                    c == '\u0007' -> {
                        val p = papAt(cp)
                        endPara(true, p.rowEnd, p)
                        cp++
                    }
                    c == '\u0001' -> {
                        val fc = chp?.picFc ?: 0
                        // CHPX 给的是 PICF 的起始偏移：图数据的真实位置（fcPic）和显示尺寸都在 PICF 里。
                        val pic = if (fc > 0 && data != null) picf(data, fc) else null
                        var src = if (fc > 0 && data != null) pics.getOrPut(fc) { decodePic(data, fc, pic) ?: "" } else ""
                        picDebugLog.add("pic cp=$cp picFc=$fc w=${pic?.wPt} h=${pic?.hPt} fcPic=${pic?.fcPic} src=${src.take(28)}")
                        var spaHit: Spa? = null
                        if (src.isEmpty()) {
                            // 浮动图片：按 PlcSpa 的锚点 CP 精确配对（锚点通常就在这个 0x01 上，允许 ±8）。
                            spaHit = spaList.filter { kotlin.math.abs(it.cp - cp) <= 8 && it.uri !in usedInline }
                                .minByOrNull { kotlin.math.abs(it.cp - cp) }
                            spaHit?.let { src = it.uri }
                        }
                        if (src.isNotEmpty()) {
                            spaHit?.let { sp -> spaList.remove(sp) }
                            usedInline.add(src)
                            // 尺寸优先用锚点表给的，其次 PICF 的 rcCorner——都没有才会走「撑满正文宽」。
                            val hPt = spaHit?.hTw?.takeIf { it > 0 }?.div(20.0) ?: pic?.hPt
                            val wPt = spaHit?.wTw?.takeIf { it > 0 }?.div(20f) ?: pic?.wPt?.toFloat()
                            flushSpan(); spans.add(Span("", src, tBold, tItalic, tSize, tColor,
                                imageMaxHeight = hPt, imageWidth = wPt)); picCount++
                        } else {
                            flushSpan(); spans.add(Span("", FLOAT, tBold, tItalic, tSize, tColor)); floatPending++
                            // 图数据要稍后才从扫描到的 blip 里补，但 PICF 的尺寸此刻就知道了，先按顺序记下来。
                            floatSizes.add(
                                if (pic != null && pic.wPt > 0 && pic.hPt > 0) pic.wPt to pic.hPt else null
                            )
                        }
                        cp++
                    }
                    c == '\u0002' || c == '\u0008' || c == '\u001E' || c == '\u001F' -> cp++
                    c == '\u000C' -> {
                        endPara(false, false, papAt(cp))
                        out.add(Para(emptyList(), 0, 0, 0, 0, 0, 0, false, false))
                        cp++
                    }
                    c == '\u000B' -> { tm.append('\n'); cp++ }
                    c < ' ' && c != '\t' -> cp++
                    else -> { tm.append(c); cp++ }
                }
            }
            flushSpan()
            endPara(false, false, Pap())
            // 浮动图片：正文里只有 0x01 锚点、没有可直接解的图块；按锚点出现顺序把扫描到的图嵌进去。
            var floatUsed = 0
            if (floatPending > 0) {
                // 浮动图的大小在 FSPA 里写着（wTw/hTw，单位 twip）。不按它画就会一律撑到正文宽，
                // 一页本来塞得下的图文被拆成好几页（实测同一份 doc：2 页排成 5 页，照片占满整宽）。
                val spaSize = HashMap<String, Pair<Int, Int>>()
                for (sp in spaList) if (sp.wTw > 0 && sp.hTw > 0) spaSize.putIfAbsent(sp.uri, sp.wTw to sp.hTw)
                val pool = ArrayList<String>(floatBlips.size)
                for (u in floatBlips) if (u !in usedInline) pool.add(u)
                var at = 0
                var sizeAt = 0
                for (i in out.indices) {
                    val p0 = out[i]
                    if (p0.spans.none { it.image == FLOAT }) continue
                    val ns = ArrayList<Span>(p0.spans.size)
                    var changed = false
                    for (sp in p0.spans) {
                        if (sp.image == FLOAT) {
                            // PICF 给的尺寸（pt），FSPA 锚点尺寸优先
                            val ps = floatSizes.getOrNull(sizeAt)
                            sizeAt++
                            if (at < pool.size) {
                                val u = pool[at++]
                                val sz = spaSize[u]
                                ns.add(Span("", u, sp.bold, sp.italic, sp.size, sp.color,
                                    imageMaxHeight = sz?.second?.div(20.0) ?: ps?.second,
                                    imageWidth = sz?.first?.div(20f) ?: ps?.first?.toFloat()))
                                floatUsed++; changed = true
                            } else changed = true
                        } else ns.add(sp)
                    }
                    if (changed) out[i] = Para(ns, p0.jc, p0.indLeft, p0.indFirst,
                        p0.before, p0.after, p0.level, p0.cellEnd, p0.isRowEnd, p0.tcCenters, p0.inTable)
                }
            }
            if (picCount > 0) warnings.add("排入 $picCount 张图")
            if (floatUsed > 0) warnings.add("补入 $floatUsed 张浮动图片（按正文锚点顺序）")
            if (floatPending > floatUsed) warnings.add("另有 " + (floatPending - floatUsed) + " 张浮动图片没找到图数据")
            if (picFail > 0) warnings.add("$picFail 张图没画出来（正文里的图片块解不出）")
            return out
        }

        // ---------- 内嵌图 ----------

        /**
         * Data 流里从 fc 起的图片块：可能是 PICF 头（lcb 前面）、WMF/EMF 元文件、JPEG/PNG、DIB。
         * 不认识就返回 null —— 调用方按「读不出来」计数，不画空框。
         */
        /** PICF（[MS-DOC] 2.6.3.1）里排版要用的两项：图数据的偏移 fcPic、显示尺寸（磅）。 */
        private class Picf(val fcPic: Int, val wPt: Double, val hPt: Double)

        /** 临时诊断：每个图片字符的 picFc / PICF 解析结果（debug 链路读，正式版不参与排版）。 */
        internal val picDebugLog = ArrayList<String>()

        /**
         * 正文 0x01 的 CHPX 存的是 **PICF 的起始偏移**，不是图数据本身。
         *  Word 97-2003 实测（本文件 4 条 PICF 全对上 LibreOffice/WPS 真值）：
         *    i32@0 = fcPic；u16@4 = cbMac(68 = PICFBase40+PICF97)；
         *    i16@28/@30 = 自然尺寸（twip）；i16@32/@34 = 缩放千分比。
         *  照片 = 21007x15413 twip（就是 1400x1027 像素按 96dpi 折算的 1050x770pt）缩 281/1000
         *  → 295.1x216.5pt，和 WPS 一模一样；流程图 533.25x95.25 缩 778/1000 → 414.9x74.1pt。
         *  以前只认 cbMac=40/16，这条 68 的分支一条都没进来，照片只能撑满正文宽，
         *  于是圆柱刚好能挤在它右边，版面顺序也跟著错。
         */
        private fun picf(d: ByteArray, fc: Int): Picf? {
            if (fc < 0 || fc + 44 > d.size) return null
            if (u16(d, fc + 4) == 68) {
                val wTw = s16(u16(d, fc + 28)); val hTw = s16(u16(d, fc + 30))
                var zx = s16(u16(d, fc + 32)); var zy = s16(u16(d, fc + 34))
                if (zx !in 1..4000) zx = 1000
                if (zy !in 1..4000) zy = 1000
                if (wTw in 20..400_000 && hTw in 20..400_000) {
                    val at = i32(d, fc)
                    return Picf(
                        if (at in 1 until d.size) at else -1,
                        wTw * zx / 1000.0 / 20.0, hTw * zy / 1000.0 / 20.0
                    )
                }
            }
            val cb = u16(d, fc)
            val base = when (cb) {
                40 -> fc + 40          // PICFBase(40) + PICF97
                16 -> fc + 16          // PICFBase(16) + PICF95
                else -> return null
            }
            if (base + 40 > d.size) return null
            val fcPicAt = if (cb == 40) base + 14 else base
            val cornerAt = if (cb == 40) base + 26 else base + 12
            val size = rectTwip(d, cornerAt) ?: rectTwip(d, cornerAt + 8)
            val at = i32(d, fcPicAt)
            return Picf(if (at in 1 until d.size) at else -1, size?.first ?: 0.0, size?.second ?: 0.0)
        }

        /** CornerRectangle / ImpactRectangle：4×i16（twip），长宽取两边差；数值不合理就当没写。 */
        private fun rectTwip(d: ByteArray, at: Int): Pair<Double, Double>? {
            if (at < 0 || at + 8 > d.size) return null
            fun sh(o: Int): Int = s16(u16(d, at + o))
            val w = kotlin.math.abs(sh(4) - sh(0))
            val h = kotlin.math.abs(sh(6) - sh(2))
            if (w !in 20..200_000 || h !in 20..200_000) return null
            return (w / 20.0) to (h / 20.0)
        }

        private fun decodePic(data: ByteArray, fc: Int, p: Picf? = null, depth: Int = 0): String? {
            if (fc < 0 || fc + 8 > data.size || depth > 3) return null
            // 1) PICF 写明图数据在哪，按它取最准（EMF/WMF/JPEG/PNG/DIB 都由 sniff 认）。
            p?.fcPic?.takeIf { it > 0 }?.let { at ->
                sniff(data, at, minOf(data.size, at + 8_000_000))?.let { return it }
            }
            // 2) 没有可用 PICF：把 fc 当成图数据/BLIP 起点扫魔数，窗口限死，不再退化成整条流。
            val limit = minOf(data.size, fc + if (p == null) 1_000_000 else 4_096)
            var i = fc
            while (i + 8 < limit) {
                val src = sniff(data, i, limit)
                if (src != null) return src
                i += 4
            }
            // OfficeArt 的 BLIP：记录头 u16 类型在 0xF018..0xF117，fbse 的 uid 里找出内嵌的 WMF/EMF/JPEG/PNG。
            i = fc
            while (i + 8 < limit) {
                val t = u16(data, i)
                if (t in 0xF018..0xF117) {
                    val cb = i32(data, i + 4)
                    if (cb > 0 && i + 8 + cb <= data.size) {
                        val inner = sniff(data, i + 8, minOf(i + 8 + cb, data.size))
                        if (inner != null) return inner
                    }
                }
                i += 4
            }
            return null
        }

        /**
         * 浮动图片的锚点表 PlcSpa：`(n+1) 个 CP + n 项 FSPA(26B) + 紧随其后的 OfficeArt 形状`。
         * 形状是 OfficeArt 记录（头 8B：ver/instance u16、type u16、len u32，容器 type 0xF004），
         * 长度就在头里，按它跨过去才能对上下一条 FSPA（定长 26 会错位——实测踩过）。
         * 每条给「锚点 CP + 图元宽高(twip) + 图（从形状字节里扫 BLIP）」，供正文 0x01 按 CP 精确配对。
         */
        private class Spa(val cp: Int, val wTw: Int, val hTw: Int, val uri: String, val keys: Set<String> = emptySet())

        private fun parseSpa(wd: ByteArray, table: ByteArray, fc: Int, lcb: Int): List<Spa> {
            if (fc <= 0 || lcb < 34 || fc + lcb > table.size) return emptyList()
            val end = fc + lcb
            // PlcSpa = (n+1) 个 CP + n 项 [ FSPA(26B) + OfficeArt 形状 ]。n 不在头部写着，
            // 只能按「CP 升序、按 OfficeArt 长度步进、最后正好走到表尾」自洽推出 n。
            for (n in 1..256) {
                val at0 = fc + (n + 1) * 4
                if (at0 + 26 > end) break
                var at = at0
                var ok = true
                var prev = -1
                for (i in 0..n) {
                    val cp = i32(table, fc + i * 4)
                    if (i > 0 && cp < prev) { ok = false; break }
                    prev = cp
                }
                if (!ok || prev < 0) continue
                for (i in 0 until n) {
                    if (at + 34 > end) { ok = false; break }
                    val vi = u16(table, at + 26)
                    val type = u16(table, at + 28)
                    val len = i32(table, at + 30)
                    if ((vi and 0xF) != 0xF || type != 0xF004 || len < 8) { ok = false; break }
                    at += 26 + len
                    if (at > end) { ok = false; break }
                }
                if (!ok || at != end) continue
                val out = ArrayList<Spa>()
                at = at0
                for (i in 0 until n) {
                    val l = i32(table, at + 4); val t = i32(table, at + 8)
                    val r = i32(table, at + 12); val btm = i32(table, at + 16)
                    val len = i32(table, at + 30)
                    val shapeAt = at + 26
                    val shapeEnd = minOf(end, shapeAt + len)
                    val uri = sniffSlice(table, shapeAt, shapeEnd)
                        ?: vectorUriFromBytes(table, shapeAt, shapeEnd) ?: ""
                    if (uri.isNotEmpty()) {
                        val keys = runCatching { PptBinary.officeArtShapes(table.copyOfRange(shapeAt, shapeEnd)) }
                            .getOrDefault(emptyList()).filter { !it.isGroup && it.prop(0x380) != 10 }
                            .mapTo(HashSet()) { shapeKey(it) }
                        out.add(Spa(i32(table, fc + i * 4), r - l, btm - t, uri, keys))
                    }
                    at += 26 + len
                }
                return out
            }
            return emptyList()
        }

        /** Plcfspa 的一条锚点：形状 id、锚点 CP、左上角（twip）、显示尺寸（twip）。 */
        private class Fspa(val spId: Int, val cp: Int, val xLeft: Int, val yTop: Int, val wTw: Int, val hTw: Int) {
            val wPt: Double get() = wTw / 20.0
            val hPt: Double get() = hTw / 20.0
        }

        /**
         * [MS-ODRAW] 2.2.4 Plcfspa：`(n+1) 个 CP + n 个定长 26 字节的 FSPA`，
         * FSPA = spid(i32) + rcRect(4×i32，twip) + 6 字节杂项。
         *
         * Word/WPS 存浮动图形时，这里只留 id 和矩形，图形数据在绘图表（OfficeArt）里；
         * [parseSpa] 那套「FSPA 后面紧跟 0xF004 容器」是另一种存法。以前只认后者，
         * 这份文件的锚点表整张被判无效，圆柱/剪角矩形只能拿假的默认尺寸排版，还多画了一个
         * 根本没有锚点的星形。这里再上一道锁：锚点里的 spid 必须在绘图表里找得到同号形状。
         */
        private fun parseFspaTable(wd: ByteArray, table: ByteArray, ccpText: Int, shapeIds: Set<Int>): List<Fspa> {
            if (shapeIds.isEmpty()) return emptyList()
            var best: List<Fspa> = emptyList()
            for (idx in 0..60) {
                val (fc, lcb) = fcLcb(wd, idx)
                if (fc <= 0 || lcb < 34 || fc + lcb > table.size) continue
                val n = (lcb - 4) / 30
                if (n <= 0 || n > 128 || (n + 1) * 4 + n * 26 != lcb) continue
                val cps = ArrayList<Int>(n + 1)
                var prev = -1
                var ok = true
                for (i in 0..n) {
                    val c = i32(table, fc + i * 4)
                    if (c < prev || c > ccpText + 1) { ok = false; break }
                    cps.add(c); prev = c
                }
                if (!ok) continue
                val out = ArrayList<Fspa>(n)
                for (i in 0 until n) {
                    val at = fc + (n + 1) * 4 + i * 26
                    val spid = i32(table, at)
                    val l = i32(table, at + 4); val t = i32(table, at + 8)
                    val r = i32(table, at + 12); val b = i32(table, at + 16)
                    if (spid <= 0 || r - l !in 20..200_000 || b - t !in 20..200_000) { ok = false; break }
                    out.add(Fspa(spid, cps[i], l, t, r - l, b - t))
                }
                if (!ok || out.count { it.spId in shapeIds } == 0) continue
                if (out.size > best.size) best = out
            }
            return best
        }

        /** 两条流里所有 OfficeArt 形状按 spid 建索引（同一个 id 取先出现的那份）。 */
        private fun shapesById(streams: List<ByteArray?>): Map<Int, PptBinary.EscherShape> {
            val out = LinkedHashMap<Int, PptBinary.EscherShape>()
            for (b in streams) {
                if (b == null) continue
                var i = 0
                while (i + 8 <= b.size && out.size < 4096) {
                    val vi = u16(b, i); val type = u16(b, i + 2); val len = i32(b, i + 4)
                    if ((vi and 0xF) == 0xF && type == 0xF004 && len in 8..4_000_000 && i + 8L + len <= b.size) {
                        for (s in runCatching { PptBinary.officeArtShapes(b.copyOfRange(i, i + 8 + len)) }
                            .getOrDefault(emptyList())) if (!s.isGroup && s.id > 0) out.putIfAbsent(s.id, s)
                        i += 8 + len
                    } else i++
                }
            }
            return out
        }

        /**
         * 把有锚点的矢量图形排进它锚定那一段的末尾，同一批按 x 从左到右。
         *
         * Word 其实是按绝对位置「浮排」的，这里走行内近似：尺寸、左右顺序、和上下文先后可控，
         * 而且没有锚点的图形（比如这份文件里那个星形）不再被凭空画出来。
         */
        private fun placeAnchoredShapes(
            paras: MutableList<Para>, paraCps: List<IntRange>,
            fspas: List<Fspa>, shapes: Map<Int, PptBinary.EscherShape>,
            warnings: MutableList<String>
        ) {
            val byPara = LinkedHashMap<Int, ArrayList<Pair<Fspa, String>>>()
            var placed = 0
            var skipped = 0
            for (f in fspas) {
                val s = shapes[f.spId] ?: continue
                if (s.prop(0x380) == 10) continue            // 图片形状走 PICF/BLIP 那条链
                val uri = runCatching { vectorShapeSvg(s, f.wPt to f.hPt) }.getOrNull()?.let { svgUri(it) }
                if (uri == null) { skipped++; continue }
                val pi = paraCps.indexOfFirst { f.cp in it }
                if (pi < 0 || paras.isEmpty()) continue
                byPara.getOrPut(pi) { ArrayList() }.add(f to uri)
                placed++
            }
            for ((pi, list) in byPara) {
                if (pi !in paras.indices) continue
                val p = paras[pi]
                val spans = ArrayList(p.spans)
                list.sortBy { it.first.xLeft }
                for ((f, uri) in list) {
                    if (spans.isNotEmpty()) spans.add(Span("  "))
                    spans.add(Span("", uri, imageWidth = f.wPt.toFloat(), imageMaxHeight = f.hPt))
                }
                paras[pi] = Para(spans, p.jc, p.indLeft, p.indFirst, p.before, p.after, p.level,
                    p.cellEnd, p.isRowEnd, p.tcCenters, p.inTable, p.pageBreakBefore)
            }
            if (placed > 0) warnings.add("按锚点排入 $placed 个浮动矢量图形")
            if (skipped > 0) warnings.add("$skipped 个矢量图形的几何本机画不出")
        }

        /**
         * JPEG 的真实结束位置：按段结构走（APPn 里常嵌缩略图，它的 FFD9 不是本图的结束）。
         * 走到 SOS 后做熵数据扫描，跳过 FF00 填充和 RSTn，遇到其它标记或 FFD9 即止。
         * 找不到就返回 lim，调用方会补一个 EOI 让浏览器尽力解码。
         */
        private fun jpegEnd(b: ByteArray, from: Int, lim: Int): Int {
            var p = from + 2
            while (p + 1 < lim) {
                if ((b[p].toInt() and 0xFF) != 0xFF) { p++; continue }
                val m = b[p + 1].toInt() and 0xFF
                if (m == 0xD9) return p + 2
                if (m == 0xD8 || m == 0x00 || (m in 0xD0..0xD7)) { p += 2; continue }
                if (p + 4 > lim) break
                val len = ((b[p + 2].toInt() and 0xFF) shl 8) or (b[p + 3].toInt() and 0xFF)
                if (len < 2) { p += 2; continue }
                p += 2 + len
                if (m == 0xDA) {
                    while (p + 1 < lim) {
                        if ((b[p].toInt() and 0xFF) == 0xFF) {
                            val m2 = b[p + 1].toInt() and 0xFF
                            if (m2 != 0x00 && m2 !in 0xD0..0xD7) break
                        }
                        p++
                    }
                }
            }
            return lim
        }

        /** 在给定切片里找第一张内嵌图（同 scanBlips 的魔数表，JPEG 补 EOI）。 */
        private fun sniffSlice(b: ByteArray, from: Int, to: Int): String? {
            var i = from
            val lim = minOf(to, b.size)
            while (i + 16 < lim) {
                val b0 = b[i].toInt() and 0xFF
                if (b0 == 0xFF && (b[i + 1].toInt() and 0xFF) == 0xD8) {
                    val e = jpegEnd(b, i, lim)
                    val eoi = e < lim && (b[e - 2].toInt() and 0xFF) == 0xFF && (b[e - 1].toInt() and 0xFF) == 0xD9
                    if (e - i > 2048)
                        return "data:image/jpeg;base64," + (if (eoi) b64(b, i, e) else
                            java.util.Base64.getEncoder().encodeToString(b.copyOfRange(i, e) + byteArrayOf(0xFF.toByte(), 0xD9.toByte())))
                } else if (b0 == 0x89 && i + 8 < lim && (b[i + 1].toInt() and 0xFF) == 0x50 &&
                    b[i + 2] == 0x4E.toByte() && b[i + 3] == 0x47.toByte() && b[i + 4] == 0x0D.toByte() &&
                    b[i + 5] == 0x0A.toByte() && b[i + 6] == 0x1A.toByte() && b[i + 7] == 0x0A.toByte()) {
                    var e = i + 8
                    while (e + 8 <= lim) {
                        if (b[e] == 0x49.toByte() && b[e + 1] == 0x45.toByte() && b[e + 2] == 0x4E.toByte() && b[e + 3] == 0x44.toByte()) { e += 8; break }
                        e++
                    }
                    return "data:image/png;base64," + b64(b, i, e)
                } else if (b0 == 0x00 && (b[i + 1].toInt() and 0xFF) == 0xFE && (b[i + 2].toInt() and 0xFF) == 0x78) {
                    val from2 = maxOf(0, i - 32)
                    val u = MetaText.unpack(b.copyOfRange(from2, lim))
                    if (u != null) {
                        val w2 = u32(u, 0)
                        if (w2 == 0x9AC6CDD7.toInt() || (w2 and 0xFFFF in 1..2 && (w2 ushr 16) == 0x0009))
                            WmfSvg.svg(u)?.let { metaUri("wmf", u) }?.let { return it }
                        if (w2 == 1 && u.size > 44 && i32(u, 40) == 0x464D4520)
                            EmfSvg.svg(u)?.let { metaUri("emf", u) }?.let { return it }
                    }
                }
                i += 4
            }
            return null
        }

        /**
         * 浮动图片（绘图里的图）不挂在正文图片块上，只能从流里找内嵌的图元/位图。
         * 按出现顺序收集（WordDocument + Data），去重；正文里的 0x01 锚点按顺序各领一张。
         * 只认 JPEG/PNG/WMF/EMF/DIB 的魔数，扫到后跳过一段，避免在图片内部重复命中。
         */
        /** 扫 OfficeArt 里的矢量图形（图片/组壳不算），转成 SVG data URI 供原生 Canvas 行内绘制。 */
        private fun scanVectorShapes(
            streams: List<ByteArray?>, consumed: Set<String>, consumedKeys: Set<String>
        ): Pair<List<String>, Int> {
            val out = ArrayList<String>()
            val seenUris = HashSet(consumed)
            val seenKeys = HashSet<String>()
            var approx = 0
            for (b in streams) {
                if (b == null) continue
                var i = 0
                while (i + 8 <= b.size) {
                    val vi = u16(b, i); val type = u16(b, i + 2); val len = i32(b, i + 4)
                    if ((vi and 0xF) == 0xF && type == 0xF004 && len >= 8 && i + 8 + len <= b.size) {
                        val shapes = runCatching { PptBinary.officeArtShapes(b.copyOfRange(i, i + 8 + len)) }.getOrDefault(emptyList())
                        for (s in shapes) {
                            if (s.isGroup) continue
                            val geom = s.prop(0x380) ?: continue
                            if (geom == 10) continue // picture：走 BLIP 链路
                            if (geom == 0 && !s.hasProp(PptBinary.P_FILL_COLOR) && !s.hasProp(PptBinary.P_LINE_COLOR)) continue
                            val key = shapeKey(s)
                            if (key in consumedKeys || !seenKeys.add(key)) continue
                            val uri = vectorShapeSvg(s)?.let(::svgUri)
                            if (uri == null) { approx++; continue }
                            if (!seenUris.add(uri)) continue
                            out.add(uri)
                            if (out.size >= 50) return out to approx
                        }
                        i += 8 + len
                    } else i++
                }
            }
            return out to approx
        }

        /** 一个 PlcSpa 锚点可能对应一组形状；按 OfficeArt 坐标合成一张 SVG，保持相对位置。 */
        private fun vectorUriFromBytes(b: ByteArray, from: Int, to: Int): String? {
            if (from < 0 || to <= from || to > b.size) return null
            val shapes = runCatching { PptBinary.officeArtShapes(b.copyOfRange(from, to)) }.getOrDefault(emptyList())
                .filter { !it.isGroup && it.prop(0x380) != 10 }
            val parts = shapes.mapNotNull { s -> vectorShapeSvg(s)?.let { s to it } }
            if (parts.isEmpty()) return null
            if (parts.size == 1) return svgUri(parts[0].second)

            data class Part(val shape: PptBinary.EscherShape, val svg: String, val w: Double, val h: Double)
            val ps = parts.map { (s, svg) ->
                val root = Regex("<svg[^>]*>").find(svg)?.value ?: return null
                fun attr(name: String): Double = Regex("\\b$name=\"([0-9.]+)\"").find(root)?.groupValues?.get(1)?.toDoubleOrNull() ?: 1.0
                Part(s, svg, attr("width"), attr("height"))
            }
            val unit = 96.0 / 72.0 / 8.0       // Escher 1/8 磅 → px
            val anchored = ps.all { it.shape.hasRect && it.shape.right > it.shape.left && it.shape.bottom > it.shape.top }
            val minL = if (anchored) ps.minOf { it.shape.left } else 0
            val minT = if (anchored) ps.minOf { it.shape.top } else 0
            val maxR = if (anchored) ps.maxOf { it.shape.right } else 0
            val maxB = if (anchored) ps.maxOf { it.shape.bottom } else 0
            val width = if (anchored) (maxR - minL) * unit else ps.sumOf { it.w }
            val height = if (anchored) (maxB - minT) * unit else ps.maxOf { it.h }
            if (width <= 0.0 || height <= 0.0) return null
            val body = StringBuilder()
            var sequentialX = 0.0
            for (p in ps) {
                val inner = Regex("<svg[^>]*>([\\s\\S]*)</svg>").find(p.svg)?.groupValues?.get(1) ?: continue
                if (anchored) {
                    val x = (p.shape.left - minL) * unit
                    val y = (p.shape.top - minT) * unit
                    val sx = (p.shape.right - p.shape.left) * unit / p.w.coerceAtLeast(1.0)
                    val sy = (p.shape.bottom - p.shape.top) * unit / p.h.coerceAtLeast(1.0)
                    body.append("<g transform=\"translate(").append(svgNum(x)).append(' ').append(svgNum(y))
                        .append(") scale(").append(svgNum(sx)).append(' ').append(svgNum(sy)).append(")\">")
                        .append(inner).append("</g>")
                } else {
                    body.append("<g transform=\"translate(").append(svgNum(sequentialX)).append(" 0)\">")
                        .append(inner).append("</g>")
                    sequentialX += p.w
                }
            }
            return svgUri("<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"${svgNum(width)}\" height=\"${svgNum(height)}\" " +
                "viewBox=\"0 0 ${svgNum(width)} ${svgNum(height)}\">$body</svg>")
        }

        /**
         * MS-ODRAW 2.2.3：OfficeArtSp 的 4 个坐标是 i16，0x8000(-32768) 表示「文档没给」。
         * Word 存盘时常把整段留 0（尺寸在 PlcSpa 的 FSPA 锚点里，本机还没接），
         * 所以「全 0 或带 0x8000」都按没给处理——以前当成直线，圆柱/剪角矩形就成了 1×1 看不见的点。
         */
        private fun rectSpecified(s: PptBinary.EscherShape): Boolean =
            s.hasRect && s.left != -32768 && s.top != -32768 && s.right != -32768 && s.bottom != -32768 &&
                (s.left != 0 || s.top != 0 || s.right != 0 || s.bottom != 0)

        /**
         * OfficeArt 预设几何/自定义顶点 → 原生 SVG；不再把不认识的复杂图形近似成蓝矩形。
         * [sizePt] 是 Plcfspa 锚点给的显示尺寸（磅）：Word/WPS 存盘时形状自己的 rect 常留空
         * （0 或 -32768），尺寸只在锚点里，不传进来就只能拿假的默认尺寸排版。
         */
        internal fun vectorShapeSvg(s: PptBinary.EscherShape, sizePt: Pair<Double, Double>? = null): String? {
            if (s.isGroup) return null
            val geom = s.prop(0x380) ?: return null
            if (geom == 10) return null
            val ru = if (rectSpecified(s)) s.widthUnits else 0
            val hu = if (rectSpecified(s)) s.heightUnits else 0
            val fromAnchor = sizePt != null && sizePt.first >= 1.0 && sizePt.second >= 1.0
            val anchored = fromAnchor || (ru in 8..999_999 && hu in 8..999_999)
            val line = !anchored && (ru >= 8 || hu >= 8)
            val wPt = when {
                fromAnchor -> sizePt!!.first
                anchored -> ru / 8.0
                else -> when (geom) { 12, 13 -> 120.0; 2 -> 120.0; else -> 180.0 }
            }
            val hPt = when {
                fromAnchor -> sizePt!!.second
                anchored -> hu / 8.0
                else -> when (geom) { 12 -> 110.0; 2 -> 120.0; else -> 100.0 }
            }
            val fill = shapeColor(s.colorOf(PptBinary.P_FILL_COLOR), "#D9E2F3")
            val stroke = shapeColor(s.colorOf(PptBinary.P_LINE_COLOR), "#7F8C8D")
            val lw = ((s.prop(PptBinary.P_LINE_WIDTH)?.toDouble() ?: 12700.0) / 12700.0)
                .coerceIn(0.75, 6.0) * 96.0 / 72.0
            val common = "fill=\"$fill\" stroke=\"$stroke\" stroke-width=\"${svgNum(lw)}\" stroke-linejoin=\"round\""

            if (line) {
                val w = maxOf(1.0, kotlin.math.abs(ru) / 8.0 * 96.0 / 72.0).coerceAtMost(600.0)
                val h = maxOf(1.0, kotlin.math.abs(hu) / 8.0 * 96.0 / 72.0).coerceAtMost(600.0)
                val x2 = if (ru <= 0) w / 2 else w
                val y2 = if (hu <= 0) h / 2 else h
                return "<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"${svgNum(w)}\" height=\"${svgNum(h)}\" " +
                    "viewBox=\"0 0 ${svgNum(w)} ${svgNum(h)}\"><line x1=\"0\" y1=\"0\" x2=\"${svgNum(x2)}\" " +
                    "y2=\"${svgNum(y2)}\" fill=\"none\" stroke=\"$stroke\" stroke-width=\"${svgNum(lw)}\"/></svg>"
            }

            val w = maxOf(8.0, wPt * 96.0 / 72.0)
            val h = maxOf(8.0, hPt * 96.0 / 72.0)
            val custom = customGeometryPath(s, w, h)
            val body = if (custom != null) "<path d=\"$custom\" $common/>"
                else presetBody(geom, w, h, lw, fill, stroke) ?: return null
            return "<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"${svgNum(w)}\" height=\"${svgNum(h)}\" " +
                "viewBox=\"0 0 ${svgNum(w)} ${svgNum(h)}\">$body</svg>"
        }

        private fun presetBody(geom: Int, w: Double, h: Double, lw: Double, fill: String, stroke: String): String? {
            val c = "fill=\"$fill\" stroke=\"$stroke\" stroke-width=\"${svgNum(lw)}\" stroke-linejoin=\"round\""
            fun poly(points: List<Pair<Double, Double>>): String =
                "<polygon points=\"${points.joinToString(" ") { "${svgNum(it.first)},${svgNum(it.second)}" }}\" $c/>"
            return when (geom) {
                0 -> "<rect x=\"${svgNum(lw / 2)}\" y=\"${svgNum(lw / 2)}\" width=\"${svgNum(w - lw)}\" height=\"${svgNum(h - lw)}\" $c/>"
                1 -> {
                    val r = minOf(w, h) * 0.16
                    "<rect x=\"${svgNum(lw / 2)}\" y=\"${svgNum(lw / 2)}\" width=\"${svgNum(w - lw)}\" height=\"${svgNum(h - lw)}\" rx=\"${svgNum(r)}\" ry=\"${svgNum(r)}\" $c/>"
                }
                2 -> "<ellipse cx=\"${svgNum(w / 2)}\" cy=\"${svgNum(h / 2)}\" rx=\"${svgNum((w - lw) / 2)}\" ry=\"${svgNum((h - lw) / 2)}\" $c/>"
                3 -> poly(listOf(w / 2 to 0.0, w to h / 2, w / 2 to h, 0.0 to h / 2))
                4 -> poly(listOf(w / 2 to 0.0, w to h, 0.0 to h))
                5 -> poly(listOf(0.0 to h, w to h, 0.0 to 0.0))
                6 -> poly(listOf(w * 0.18 to 0.0, w to 0.0, w * 0.82 to h, 0.0 to h))
                7 -> poly(listOf(w * 0.2 to 0.0, w * 0.8 to 0.0, w to h, 0.0 to h))
                8 -> poly(listOf(w * 0.25 to 0.0, w * 0.75 to 0.0, w to h / 2, w * 0.75 to h, w * 0.25 to h, 0.0 to h / 2))
                9 -> poly(listOf(w * 0.3 to 0.0, w * 0.7 to 0.0, w to h * 0.3, w to h * 0.7, w * 0.7 to h, w * 0.3 to h, 0.0 to h * 0.7, 0.0 to h * 0.3))
                11 -> poly(listOf(w * 0.34 to 0.0, w * 0.66 to 0.0, w * 0.66 to h * 0.34, w to h * 0.34,
                    w to h * 0.66, w * 0.66 to h * 0.66, w * 0.66 to h, w * 0.34 to h, w * 0.34 to h * 0.66,
                    0.0 to h * 0.66, 0.0 to h * 0.34, w * 0.34 to h * 0.34))
                12, 13 -> {
                    // 圆柱（OOXML 预设 can）：顶/底椭圆的高度按形状高的 20.9%（LibreOffice 从这份
                    // doc 读出的 adj=20912），不是按短边——按短边算会把顶面画得偏扁。
                    val rx = w / 2; val ry = minOf(h * 0.1046, w / 2); val top = ry; val bottom = h - ry
                    val side = "M0 ${svgNum(top)} L0 ${svgNum(bottom)} A${svgNum(rx)} ${svgNum(ry)} 0 0 0 ${svgNum(w)} ${svgNum(bottom)} L${svgNum(w)} ${svgNum(top)} Z"
                    // 侧壁明暗渐变（WPS/Word 的圆柱是这个效果）；只铺纯色会看成平板。
                    val shade = "<defs><linearGradient id=\"doccyl\" x1=\"0\" y1=\"0\" x2=\"1\" y2=\"0\">" +
                        "<stop offset=\"0\" stop-color=\"#ffffff\" stop-opacity=\"0.38\"/>" +
                        "<stop offset=\"0.45\" stop-color=\"#ffffff\" stop-opacity=\"0\"/>" +
                        "<stop offset=\"1\" stop-color=\"#000000\" stop-opacity=\"0.20\"/></linearGradient></defs>"
                    shade + "<path d=\"$side\" $c/>" +
                        "<path d=\"$side\" fill=\"url(#doccyl)\" stroke=\"none\"/>" +
                        "<ellipse cx=\"${svgNum(w / 2)}\" cy=\"${svgNum(top)}\" rx=\"${svgNum(rx)}\" ry=\"${svgNum(ry)}\" $c/>"
                }
                14 -> poly(listOf(w * 0.25 to 0.0, w * 0.75 to 0.0, w to h * 0.25, w to h * 0.75,
                    w * 0.75 to h, w * 0.25 to h, 0.0 to h * 0.75, 0.0 to h * 0.25)) +
                    "<path d=\"M${svgNum(w * 0.25)} 0 L${svgNum(w * 0.25)} ${svgNum(h * 0.25)} L${svgNum(w * 0.75)} ${svgNum(h * 0.25)} L${svgNum(w * 0.75)} 0 M${svgNum(w * 0.25)} ${svgNum(h * 0.25)} L0 ${svgNum(h * 0.5)} L0 ${svgNum(h * 0.75)} L${svgNum(w * 0.25)} ${svgNum(h)} M${svgNum(w * 0.75)} ${svgNum(h * 0.25)} L${svgNum(w)} ${svgNum(h * 0.5)} L${svgNum(w)} ${svgNum(h * 0.75)} L${svgNum(w * 0.75)} ${svgNum(h)}\" fill=\"none\" stroke=\"$stroke\" stroke-width=\"${svgNum(lw)}\"/>"
                15 -> poly(listOf(0.0 to 0.0, w * 0.72 to 0.0, w to h * 0.28, w to h, 0.0 to h)) +
                    "<path d=\"M${svgNum(w * 0.72)} 0 L${svgNum(w * 0.72)} ${svgNum(h * 0.28)} L${svgNum(w)} ${svgNum(h * 0.28)}\" fill=\"none\" stroke=\"$stroke\" stroke-width=\"${svgNum(lw)}\"/>"
                16 -> star(w, h, 5)
                17 -> star(w, h, 6)
                18 -> star(w, h, 7)
                19 -> star(w, h, 10)
                20 -> star(w, h, 12)
                21 -> "<rect x=\"${svgNum(lw / 2)}\" y=\"${svgNum(lw / 2)}\" width=\"${svgNum(w - lw)}\" height=\"${svgNum(h - lw)}\" $c/>"
                22 -> {
                    // 剪角矩形：WPS/Word 切的是上面两个角（左上、右上），下面两角保持直角。
                    val cut = minOf(w, h) * 0.22
                    poly(listOf(lw / 2 + cut to lw / 2, w - lw / 2 - cut to lw / 2, w - lw / 2 to lw / 2 + cut,
                        w - lw / 2 to h - lw / 2, lw / 2 to h - lw / 2, lw / 2 to lw / 2 + cut))
                }
                else -> null
            }
        }

        private fun star(w: Double, h: Double, points: Int): String {
            val pts = ArrayList<Pair<Double, Double>>(points * 2)
            for (i in 0 until points * 2) {
                val a = -Math.PI / 2 + i * Math.PI / points
                val r = if (i % 2 == 0) 0.5 else 0.22
                pts.add((w / 2 + Math.cos(a) * w * r) to (h / 2 + Math.sin(a) * h * r))
            }
            return "<polygon points=\"${pts.joinToString(" ") { "${svgNum(it.first)},${svgNum(it.second)}" }}\" " +
                "fill=\"#D9E2F3\" stroke=\"#7F8C8D\" stroke-width=\"1\" stroke-linejoin=\"round\"/>"
        }

        /** Escher 自定义几何：顶点 + 段码 → SVG path（直线/三阶/二次曲线）。 */
        private fun customGeometryPath(s: PptBinary.EscherShape, wPx: Double = 0.0, hPx: Double = 0.0): String? {
            val vb = s.complex[PptBinary.P_GEOM_VERTICES] ?: return null
            val sg = s.complex[PptBinary.P_GEOM_SEGMENTS]
            val pts = ArrayList<Pair<Double, Double>>()
            var i = if (vb.size >= 6) 6 else 0
            while (i + 3 < vb.size) { pts.add(byteShort(vb, i).toDouble() to byteShort(vb, i + 2).toDouble()); i += 4 }
            if (pts.size < 2) return null
            // 顶点解析出来全挤在原点附近（跨度 < 2）而形状本身有真实尺寸：这是没解开的自定义几何，
            // 不能拿它画（实测这份 DOC 的右侧剪角矩形被画成散架的多边形），退回预设几何。
            val spanX = pts.maxOf { it.first } - pts.minOf { it.first }
            val spanY = pts.maxOf { it.second } - pts.minOf { it.second }
            if (spanX < 2.0 && spanY < 2.0 && kotlin.math.abs(s.widthUnits) > 8 && kotlin.math.abs(s.heightUnits) > 8) return null
            val vw = (s.prop(PptBinary.P_GEOM_RIGHT)?.toDouble() ?: pts.maxOf { it.first }).coerceAtLeast(1.0)
            val vh = (s.prop(PptBinary.P_GEOM_BOTTOM)?.toDouble() ?: pts.maxOf { it.second }).coerceAtLeast(1.0)
            // 顶点跨度相对几何画框也被压成近 0：同样说明这份自定义几何没解开。
            if (spanX / vw * 200.0 < 2.0 && spanY / vh * 120.0 < 2.0) return null
            val ops = ArrayList<Int>()
            if (sg != null) {
                var j = if (sg.size >= 6) 6 else 0
                while (j + 1 < sg.size) { ops.add(u16(sg, j)); j += 2 }
            }
            val anchored = rectSpecified(s) && s.widthUnits >= 8 && s.heightUnits >= 8
            val given = wPx >= 8.0 && hPx >= 8.0
            val w = when {
                given -> wPx
                anchored -> s.widthUnits / 8.0 * 96.0 / 72.0
                else -> 180.0
            }
            val h = when {
                given -> hPx
                anchored -> s.heightUnits / 8.0 * 96.0 / 72.0
                else -> 100.0
            }
            fun x(v: Double) = svgNum(v / vw * w)
            fun y(v: Double) = svgNum(v / vh * h)
            val out = StringBuilder()
            var at = 0
            var started = false
            if (ops.isEmpty()) {
                out.append('M').append(x(pts[0].first)).append(' ').append(y(pts[0].second))
                for (k in 1 until pts.size) out.append('L').append(x(pts[k].first)).append(' ').append(y(pts[k].second))
                return out.append('Z').toString()
            }
            for (op in ops) {
                if (op == 0x8000) break
                val take = when {
                    op == 0x4000 -> 1
                    (op and 0xFF00) == 0 && (op and 0xFF) == 1 -> 1
                    (op and 0xFF00) == 0 && (op and 0xFF) in 2..4 -> 3
                    (op and 0xFF00) == 0 && (op and 0xFF) in 5..6 -> 2
                    else -> 0
                }
                if (take == 0 || at + take > pts.size) continue
                val p0 = pts[at]
                if (!started || op == 0x4000) { out.append('M').append(x(p0.first)).append(' ').append(y(p0.second)); started = true }
                else out.append('L').append(x(p0.first)).append(' ').append(y(p0.second))
                if (take == 3) {
                    out.append('C')
                    for (k in 1..2) out.append(x(pts[at + k].first)).append(' ').append(y(pts[at + k].second)).append(' ')
                    out.append(x(pts[at + 3].first)).append(' ').append(y(pts[at + 3].second))
                } else if (take == 2) {
                    out.append('Q')
                    for (k in 1..2) out.append(x(pts[at + k].first)).append(' ').append(y(pts[at + k].second)).append(' ')
                }
                at += take
            }
            if (at < pts.size) for (k in at until pts.size) out.append('L').append(x(pts[k].first)).append(' ').append(y(pts[k].second))
            return if (started) out.append('Z').toString() else null
        }

        private fun byteShort(b: ByteArray, at: Int): Int {
            val v = u16(b, at)
            return if (v > 0x7FFF) v - 0x10000 else v
        }

        private fun shapeKey(s: PptBinary.EscherShape): String =
            "${s.id}:${s.prop(0x380)}:${s.left}:${s.top}:${s.right}:${s.bottom}"

        private fun shapeColor(ref: PptBinary.ColorRef?, fallback: String): String =
            ref?.toString()?.takeIf { it.startsWith("#") && it.length == 7 } ?: fallback

        private fun svgNum(v: Double): String = String.format(java.util.Locale.US, "%.2f", v)

        private fun scanBlips(wd: ByteArray, data: ByteArray?, table: ByteArray): List<String> {
            val out = ArrayList<String>(); val seen = HashSet<String>()
            fun take(u: String?) { if (!u.isNullOrEmpty() && seen.add(u)) out.add(u) }
            fun scan(b: ByteArray) {
                var i = 0
                while (i + 16 < b.size) {
                    var hit: String? = null
                    var jump = -1
                    val b0 = b[i].toInt() and 0xFF
                    if (b0 == 0xFF && (b[i + 1].toInt() and 0xFF) == 0xD8) {
                        val lim = minOf(b.size, i + 4_000_000)
                        val e = jpegEnd(b, i, lim)
                        val eoi = e < lim && (b[e - 2].toInt() and 0xFF) == 0xFF && (b[e - 1].toInt() and 0xFF) == 0xD9
                        // 有些文档里嵌的 JPEG 数据被截断（流尾没有 EOI）；补一个 EOI，让它至少能解出可见部分。
                        if (e - i > 2048) jump = e
                        hit = if (e - i > 2048) "data:image/jpeg;base64," +
                            (if (eoi) b64(b, i, e) else java.util.Base64.getEncoder().encodeToString(
                                b.copyOfRange(i, e) + byteArrayOf(0xFF.toByte(), 0xD9.toByte()))) else null
                    } else if (b0 == 0x89 && i + 8 < b.size && (b[i + 1].toInt() and 0xFF) == 0x50 &&
                        b[i + 2] == 0x4E.toByte() && b[i + 3] == 0x47.toByte() &&
                        b[i + 4] == 0x0D.toByte() && b[i + 5] == 0x0A.toByte() &&
                        b[i + 6] == 0x1A.toByte() && b[i + 7] == 0x0A.toByte()) {
                        var e = i + 8; val lim = minOf(b.size, i + 4_000_000)
                        while (e + 8 <= lim) {
                            if (b[e] == 0x49.toByte() && b[e + 1] == 0x45.toByte() &&
                                b[e + 2] == 0x4E.toByte() && b[e + 3] == 0x44.toByte()) { e += 8; break }
                            e++
                        }
                        jump = e
                        hit = "data:image/png;base64," + b64(b, i, e)
                    } else if (b0 == 0x00 && (b[i + 1].toInt() and 0xFF) == 0xFE &&
                        (b[i + 2].toInt() and 0xFF) == 0x78) {
                        // OfficeArt 压缩图元：34 字节头 + zlib。头从 i-32 起（cbSize 在头 0..3）。
                        val from = maxOf(0, i - 32)
                        val u = MetaText.unpack(b.copyOfRange(from, minOf(b.size, i + 2_000_000)))
                        if (u != null) {
                            val w2 = u32(u, 0)
                            hit = if (w2 == 0x9AC6CDD7.toInt() ||
                                (w2 and 0xFFFF in 1..2 && (w2 ushr 16) == 0x0009))
                                WmfSvg.svg(u)?.let { metaUri("wmf", u) }
                            else if (w2 == 1 && u.size > 44 && i32(u, 40) == 0x464D4520)
                                EmfSvg.svg(u)?.let { metaUri("emf", u) }
                            else null
                        }
                    } else {
                        val w = u32(b, i)
                        if (w == 0x9AC6CDD7.toInt() || (w and 0xFFFF in 1..2 && (w ushr 16) == 0x0009))
                            hit = WmfSvg.svg(b.copyOfRange(i, minOf(b.size, i + 2_000_000)))?.let {
                                metaUri("wmf", b.copyOfRange(i, minOf(b.size, i + 2_000_000)))
                            }
                        else if (w == 1 && i + 44 <= b.size && i32(b, i + 40) == 0x464D4520)
                            hit = EmfSvg.svg(b.copyOfRange(i, minOf(b.size, i + 2_000_000)))?.let {
                                metaUri("emf", b.copyOfRange(i, minOf(b.size, i + 2_000_000)))
                            }
                        else if (i32(b, i) == 40 && i32(b, i + 4) in 1..20000 &&
                            kotlin.math.abs(i32(b, i + 8)) in 1..20000)
                            hit = DibPng.png(b, i, minOf(b.size - i, 8_000_000))?.uri
                    }
                    if (hit != null) take(hit)
                    i = if (jump > i) jump else i + 1  // 命中后直接跳过整张图，避免在图像内部重复命中：图片起点不对齐 4 字节，跳步会错过（实测漏掉 5 张里的 4 张）
                }
            }
            // 只扫 Data/Table：正文图片都在这里；WordDocument 里常是页眉/页脚的横幅、缩略图，
            // 混进来会顶掉正常的锚点（实测页眉横幅被排到页 2 开头）。
            data?.let { scan(it) }; scan(table)
            return out
        }

        private fun sniff(d: ByteArray, i: Int, limit: Int): String? {
            if (i + 8 > limit) return null
            val w = u32(d, i)
            return when {
                w == 0x9AC6CDD7.toInt() -> WmfSvg.svg(d.copyOfRange(i, limit))?.let { metaUri("wmf", d.copyOfRange(i, limit)) }
                w and 0xFFFF in 1..2 && (w ushr 16) == 0x0009 -> WmfSvg.svg(d.copyOfRange(i, limit))?.let { metaUri("wmf", d.copyOfRange(i, limit)) }
                w == 1 && i + 44 <= limit && i32(d, i + 40) == 0x464D4520 -> EmfSvg.svg(d.copyOfRange(i, limit))?.let { metaUri("emf", d.copyOfRange(i, limit)) }
                (d[i].toInt() and 0xFF) == 0xFF && (d[i + 1].toInt() and 0xFF) == 0xD8 ->
                    "data:image/jpeg;base64," + b64(d, i, limit)
                (d[i].toInt() and 0xFF) == 0x89 && d[i + 1].toInt() == 0x50 && d[i + 2].toInt() == 0x4E ->
                    "data:image/png;base64," + b64(d, i, limit)
                i32(d, i) == 40 && i32(d, i + 4) in 1..20000 && kotlin.math.abs(i32(d, i + 8)) in 1..20000 ->
                    DibPng.png(d, i, limit - i)?.uri
                else -> null
            }
        }

        private fun metaUri(kind: String, bytes: ByteArray): String =
            "data:image/$kind;base64," + b64(bytes)

        private fun svgUri(svg: String?): String? =
            if (svg.isNullOrEmpty()) null
            else "data:image/svg+xml;base64," + b64(svg.toByteArray(Charsets.UTF_8))

        private fun b64(d: ByteArray, at: Int, end: Int): String =
            java.util.Base64.getEncoder().encodeToString(d.copyOfRange(at, end))

        private fun b64(d: ByteArray): String = java.util.Base64.getEncoder().encodeToString(d)

        // ---------- 符号字体 ----------

        internal fun isSymbolFont(name: String?): Boolean {
            val n = name?.trim()?.lowercase() ?: return false
            return n.contains("wingdings") || n.contains("webdings") || n == "symbol" ||
                n == "marlett" || n.startsWith("symbol ")
        }

        /**
         * Wingdings/Webdings/Symbol 的码位不是 Unicode：不翻译就会把图标画成 l、w、a 这些字母。
         * 只处理整段同字体文本；认不出的图标码位退成方框，绝不把任意字母冒充图标。
         */
        internal fun normalizeSymbolText(name: String?, text: String): String {
            if (!isSymbolFont(name) || text.isEmpty()) return text
            val n = name!!.trim().lowercase()
            val table = when {
                n == "symbol" -> SYMBOL_GLYPHS
                n.contains("webdings") -> WEBDINGS_GLYPHS
                n == "marlett" -> MARLETT_GLYPHS
                else -> WINGDINGS_GLYPHS
            }
            val out = StringBuilder(text.length)
            for (ch in text) {
                if (ch == '\n' || ch == '\r' || ch == '\t') { out.append(ch); continue }
                if (ch == ' ') { out.append(ch); continue }
                out.append(table[ch.code] ?: "□")
            }
            return out.toString()
        }

        private val WINGDINGS_GLYPHS = mapOf(
            0x6C to "●", 0x6D to "●", 0x6E to "■", 0x6F to "□", 0x70 to "□", 0x71 to "❑",
            0x72 to "❒", 0x73 to "⬧", 0x74 to "⧫", 0x75 to "◆", 0x76 to "❖", 0x77 to "⬥",
            0xA0 to "▪", 0xA1 to "⚪", 0xA8 to "✓", 0xF8 to "✗", 0xFB to "☒", 0xFC to "✗",
            0xFD to "☐", 0xFE to "☑"
        )
        private val WEBDINGS_GLYPHS = mapOf(
            0x6E to "▶", 0x6F to "▶", 0x70 to "▶", 0x71 to "▶", 0x74 to "♦", 0xA0 to "•"
        )
        private val SYMBOL_GLYPHS = mapOf(
            0xB7 to "•", 0xD6 to "×", 0xD7 to "÷", 0xB1 to "±", 0xB5 to "µ", 0xA9 to "©",
            0xAE to "®", 0xB0 to "°", 0xB2 to "²", 0xB3 to "³", 0xB9 to "¹", 0xBF to "¿",
            0x41 to "Α", 0x42 to "Β", 0x43 to "Ξ", 0x44 to "Δ", 0x45 to "Ε", 0x46 to "Φ",
            0x47 to "Γ", 0x48 to "Η", 0x49 to "Ι", 0x4A to "ϑ", 0x4B to "Κ", 0x4C to "Λ",
            0x4D to "Μ", 0x4E to "Ν", 0x4F to "Ο", 0x50 to "Π", 0x51 to "Θ", 0x52 to "Ρ",
            0x53 to "Σ", 0x54 to "Τ", 0x55 to "Υ", 0x56 to "ϖ", 0x57 to "Ω", 0x58 to "Χ",
            0x59 to "Ψ", 0x5A to "Ζ",
            0x61 to "α", 0x62 to "β", 0x63 to "ξ", 0x64 to "δ", 0x65 to "ε", 0x66 to "φ",
            0x67 to "γ", 0x68 to "η", 0x69 to "ι", 0x6A to "ϕ", 0x6B to "κ", 0x6C to "λ",
            0x6D to "μ", 0x6E to "ν", 0x6F to "ο", 0x70 to "π", 0x71 to "θ", 0x72 to "ρ",
            0x73 to "σ", 0x74 to "τ", 0x75 to "υ", 0x76 to "ϖ", 0x77 to "ω", 0x78 to "χ",
            0x79 to "ψ", 0x7A to "ζ"
        )
        private val MARLETT_GLYPHS = mapOf(
            0x72 to "×", 0x73 to "□", 0x74 to "_", 0x75 to "□"
        )

        // ---------- 小工具 ----------

        private fun s16(v: Int): Int = if (v > 0x7FFF) v - 0x10000 else v

        /** 压缩片按 cp1252 解；个别 JDK/Android 变体没这名字就退回 Latin-1（只有 0x80..0x9F 段有差）。 */
        private const val FLOAT = "__MYAI_FLOAT__"

        private val CP1252: java.nio.charset.Charset =
            runCatching { java.nio.charset.Charset.forName("windows-1252") }.getOrDefault(Charsets.ISO_8859_1)

        private fun cp1252(): java.nio.charset.Charset = CP1252

        private fun u16(b: ByteArray, at: Int): Int =
            if (at < 0 || at + 2 > b.size) 0 else (b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8)

        private fun i32(b: ByteArray, at: Int): Int =
            if (at < 0 || at + 4 > b.size) 0
            else (b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8) or
                ((b[at + 2].toInt() and 0xFF) shl 16) or ((b[at + 3].toInt() and 0xFF) shl 24)

        private fun u32(b: ByteArray, at: Int): Int = i32(b, at)
    }
}
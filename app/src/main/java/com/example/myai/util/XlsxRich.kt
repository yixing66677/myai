package com.example.myai.util

import com.example.myai.data.Attachment
import java.io.ByteArrayInputStream
import java.util.Base64
import java.util.zip.ZipInputStream

/**
 * xlsx 里「单元格文字之外」的内容：
 *  - 内嵌图片（xl/media + drawing 锚点）→ 抽成图片附件，随消息发给视觉模型；
 *  - 图表（xl/charts）→ 解析缓存的数据（类别/系列/数值）变成文字摘要，模型直接读文字；
 * 预览（浏览附件）用同一份结果：图片显示成图、图表显示成文字。
 */
object XlsxRich {

    data class Result(
        val sheetText: String,
        val images: List<Attachment>,
        val chartText: String,
        val notes: List<String>
    )

    private const val MAX_ENTRY = 40 * 1024 * 1024
    private const val CHART_POINTS = 60

    fun analyze(bytes: ByteArray, docName: String, sheetLimit: Int = 40, chartPoints: Int = 60, chartTextChars: Int = 8000): Result {
        val entries = unzip(bytes)
        val shared = parseShared(entries["xl/sharedStrings.xml"])
        val allSheets = sheetOrder(entries)
        val cap = sheetLimit.coerceIn(1, 200)
        val sheets = allSheets.take(cap)
        val droppedSheets = allSheets.size - sheets.size
        val styles = parseStyles(entries["xl/styles.xml"])
        val date1904 = workbookDate1904(entries["xl/workbook.xml"])
        val sb = StringBuilder()
        for ((i, s) in sheets.withIndex()) {
            if (i > 0) sb.append("\n")
            sb.append("【工作表 ${i + 1}】").append(if (s.name.isNotBlank()) " ${s.name}" else "").append('\n')
            val sheetXml = entries[s.path]?.toString(Charsets.UTF_8) ?: ""
            sb.append(sheetText(entries[s.path], shared, styles, date1904))
            // 表格结构附注：合并、公式、批注、隐藏行列，都列在表后，不占表格列
            val foot = StringBuilder()
            mergeRanges(sheetXml).takeIf { it.isNotEmpty() }?.let {
                foot.append("\n〔合并单元格〕").append(it.joinToString("、"))
            }
            formulaCells(sheetXml).takeIf { it.isNotEmpty() }?.let {
                foot.append("\n〔公式〕").append(it.take(50).joinToString("、"))
                if (it.size > 50) foot.append(" …共 ${it.size} 条")
            }
            commentCells(entries, s.path).takeIf { it.isNotEmpty() }?.let {
                foot.append("\n〔批注〕").append(it.take(50).joinToString("、"))
                if (it.size > 50) foot.append(" …共 ${it.size} 条")
            }
            val hidden = hiddenCounts(sheetXml)
            if (hidden.first + hidden.second > 0) {
                foot.append("\n〔隐藏〕${hidden.first} 行、${hidden.second} 列（数据已保留，未在界面展开）")
            }
            sb.append(foot)
        }
        val notes = ArrayList<String>()
        if (droppedSheets > 0) notes.add("只解析了前 ${sheets.size} 个工作表，其余 $droppedSheets 个未展开")
        val images = ArrayList<Attachment>()
        val chartBlocks = ArrayList<String>()
        var vectorSkipped = 0
        var chartCount = 0
        var picCount = 0

        val mediaAll = entries.keys.filter { it.startsWith("xl/media/") }.sorted()
        val usedMedia = HashSet<String>()
        for ((sheetIdx, sheet) in sheets.withIndex()) {
            val drawing = drawingOf(entries, sheet.path) ?: continue
            val drels = chartAndImageTargets(entries, drawing)
            val anchors = anchors(entries[drawing], drels)
            for (a in anchors) {
                when {
                    a.media != null -> {
                        val target = a.media
                        val mediaPath = resolve(drawing, target)
                        usedMedia.add(mediaPath)
                        val data = entries[mediaPath] ?: continue
                        val mt = imageMime(data)
                        if (mt == null) {
                            vectorSkipped++
                            continue
                        }
                        picCount++
                        images.add(
                            Attachment(
                                fileName = "$docName 图片$picCount（工作表${sheet.name.ifBlank { sheetIdx + 1 }} ${a.cell}）",
                                size = data.size.toLong(),
                                isImage = true,
                                mediaType = mt,
                                base64 = Base64.getEncoder().encodeToString(data)
                            )
                        )
                    }
                    a.chart != null -> {
                        val chartPath = resolve(drawing, a.chart)
                        val xml = entries[chartPath]?.toString(Charsets.UTF_8) ?: continue
                        chartCount++
                        chartBlocks.add(summarizeChart(xml, sheet.name.ifBlank { (sheetIdx + 1).toString() }, a.cell, chartCount, chartPoints))
                    }
                }
            }
        }
        // 没被 drawing 引用的图片也别丢（有的文件只塞了图没有锚点）
        for (m in mediaAll) {
            if (m in usedMedia) continue
            val data = entries[m] ?: continue
            val mt = imageMime(data) ?: run { vectorSkipped++; null } ?: continue
            picCount++
            images.add(
                Attachment(
                    fileName = "$docName 图片$picCount（未定位）",
                    size = data.size.toLong(),
                    isImage = true,
                    mediaType = mt,
                    base64 = Base64.getEncoder().encodeToString(data)
                )
            )
        }
        if (picCount > 0) notes.add("表格内图片 $picCount 张，已作为图片一起发给模型")
        if (vectorSkipped > 0) notes.add("另有 $vectorSkipped 张矢量图（WMF/EMF 等），本机没带")
        if (images.size > 6) {
            // 模型单条消息图片数量/体积有限，留个明确说明而不是悄悄少带
            notes.add("内嵌图片较多（${images.size} 张），可能与分页图片一起受单条消息体积限制")
        }
        var chartText = ""
        if (chartBlocks.isNotEmpty()) {
            val b = StringBuilder("【表格内图表（文字数据，本机未画成图）】\n")
            for (c in chartBlocks) {
                if (b.length + c.length > chartTextChars) {
                    b.append("…（图表太多，后面的没展开）")
                    break
                }
                b.append(c).append('\n')
            }
            chartText = b.toString().trimEnd()
        }
        return Result(sb.toString().trimEnd(), images, chartText, notes)
    }

    // ---- zip ----

    private fun unzip(bytes: ByteArray): Map<String, ByteArray> {
        val map = HashMap<String, ByteArray>()
        var total = 0L
        ZipInputStream(ByteArrayInputStream(bytes)).use { z ->
            while (true) {
                val e = z.nextEntry ?: break
                if (e.isDirectory) continue
                val data = z.readBytes()
                total += data.size
                if (total > MAX_ENTRY) break
                map[e.name] = data
            }
        }
        return map
    }

    // ---- 单元格文字（与原 parseOoxml 同口径：t=s 查共享串，inlineStr 取 <t>，否则取 <v>） ----

    private fun parseShared(xml: ByteArray?): List<String> {
        val out = ArrayList<String>()
        val text = xml?.toString(Charsets.UTF_8) ?: return out
        val si = Regex("<si>(.*?)</si>", RegexOption.DOT_MATCHES_ALL)
        for (m in si.findAll(text)) out.add(tagText(m.groupValues[1], "t"))
        return out
    }

    private fun sheetText(
        xml: ByteArray?,
        shared: List<String>,
        styles: Styles,
        date1904: Boolean
    ): String {
        val text = xml?.toString(Charsets.UTF_8) ?: return ""
        val rowRe = Regex("<row[^>]*>(.*?)</row>", RegexOption.DOT_MATCHES_ALL)
        val cellRe = Regex("<c([^>]*)>(.*?)</c>", RegexOption.DOT_MATCHES_ALL)
        val out = StringBuilder()
        for (row in rowRe.findAll(text)) {
            val cells = ArrayList<Pair<Int, String>>()
            var seq = 0
            var hasRef = true
            var maxCol = -1
            for (cell in cellRe.findAll(row.groupValues[1])) {
                val attrs = cell.groupValues[1]
                val inner = cell.groupValues[2]
                val ref = attr(attrs, "r")
                val col = ref?.let { colIndex(it) }
                if (col == null) hasRef = false
                val ci = col ?: seq
                cells.add(ci to cellValue(attrs, inner, shared, styles, date1904))
                maxCol = maxOf(maxCol, ci)
                seq++
            }
            if (cells.isEmpty()) continue
            // 读得到列地址就按列补空单元格；读不到（老文件/导出器不写 r）就退回原来的到达顺序，保持旧口径
            val line = if (hasRef && maxCol >= 0) {
                val arr = Array(maxCol + 1) { "" }
                for ((ci, v) in cells) if (ci in arr.indices) arr[ci] = v
                arr.joinToString("\t")
            } else {
                cells.joinToString("\t") { it.second }
            }
            if (line.isNotEmpty()) out.append(line.trimEnd()).append('\n')
        }
        return out.toString().trimEnd('\n')
    }

    /** 单元格值：共享串/内联串/布尔/公式字符串原样；数值按样式判断要不要转日期或百分比，转不动就退回原样。 */
    private fun cellValue(
        attrs: String,
        inner: String,
        shared: List<String>,
        styles: Styles,
        date1904: Boolean
    ): String {
        val t = attr(attrs, "t")
        val raw = unescape(Regex("<v>(.*?)</v>", RegexOption.DOT_MATCHES_ALL).find(inner)?.groupValues?.get(1) ?: "")
        when (t) {
            "s" -> {
                val idx = raw.toIntOrNull() ?: -1
                return shared.getOrElse(idx) { "" }
            }
            "inlineStr" -> return tagText(inner, "t")
            "b" -> return if (raw == "1") "TRUE" else "FALSE"
            "str" -> return raw // 公式计算结果是字符串，原样
        }
        val styleIdx = attr(attrs, "s")?.toIntOrNull() ?: -1
        when (styles.kind(styleIdx)) {
            "pct" -> raw.toDoubleOrNull()?.let { return formatPercent(it) }
            "time" -> raw.toDoubleOrNull()?.let {
                runCatching { return formatTime(it, styles.hasSeconds(styleIdx)) }
            }
            "date" -> raw.toDoubleOrNull()?.let {
                runCatching { return formatDate(it, date1904) }
            }
            "currency" -> return formatCurrency(raw, styles.codeOf(styleIdx))
        }
        return raw
    }

    private fun formatPercent(v: Double): String {
        val s = String.format(java.util.Locale.US, "%.2f", v * 100).trimEnd('0').trimEnd('.')
        return "$s%"
    }

    private fun formatDate(serial: Double, date1904: Boolean): String {
        val epoch = if (date1904) java.util.GregorianCalendar(1904, 0, 1).timeInMillis
        else java.util.GregorianCalendar(1899, 11, 30).timeInMillis
        val days = Math.floor(serial).toLong()
        val frac = serial - days
        val millis = epoch + days * 86400000L + Math.round(frac * 86400000.0)
        val cal = java.util.Calendar.getInstance()
        cal.timeInMillis = millis
        val hasTime = frac > 1e-6
        val fmt = if (hasTime) java.text.SimpleDateFormat("yyyy/M/d HH:mm", java.util.Locale.US)
        else java.text.SimpleDateFormat("yyyy/M/d", java.util.Locale.US)
        return fmt.format(cal.time)
    }

    /** 列地址 A→0、Z→25、AA→26；读不出来返回 -1，交给上层退回顺序口径。 */
    private fun colIndex(ref: String): Int {
        val letters = ref.takeWhile { it.isLetter() }
        if (letters.isEmpty()) return -1
        var n = 0
        for (ch in letters) n = n * 26 + (ch.uppercaseChar() - 'A' + 1)
        return n - 1
    }

    private class Styles(val xfFmt: List<Int>, val customCode: Map<Int, String>) {
        /** 数值分类：pct 百分比 / time 纯时间 / date 日期 / currency 货币 / num 普通数。 */
        fun kind(xf: Int): String {
            val id = xfFmt.getOrElse(xf) { -1 }
            if (id < 0) return "num"
            val code = customCode[id]
            if (code != null) {
                if (code.contains('%')) return "pct"
                if (hasCurrencySymbol(code)) return "currency"
                // 日期格式码含年或日；纯时间只含时/分/秒；单独的 m 是月份还是分钟有歧义，不单独认
                if (code.contains(Regex("[yYdD]"))) return "date"
                if (code.contains(Regex("[hH]"))) return "time"
            }
            return when (id) {
                9, 10 -> "pct"
                5, 6 -> "currency"
                18, 19, 20, 21, 45, 46, 47 -> "time"
                14, 15, 16, 17, 22 -> "date"
                else -> "num"
            }
        }

        fun codeOf(xf: Int): String? = customCode[xfFmt.getOrElse(xf) { -1 }]

        fun hasSeconds(xf: Int): Boolean = codeOf(xf)?.contains(Regex("[sS]")) == true

        private fun hasCurrencySymbol(code: String): Boolean =
            code.contains('$') || code.contains('¥') || code.contains('￥') ||
                code.contains('€') || code.contains('£') || code.contains("元")
    }

    private fun formatTime(serial: Double, withSeconds: Boolean): String {
        val frac = serial - Math.floor(serial)
        val totalSec = Math.round(frac * 86400.0).toInt().coerceIn(0, 86399)
        val h = totalSec / 3600
        val m = (totalSec % 3600) / 60
        val sec = totalSec % 60
        return if (withSeconds) String.format(java.util.Locale.US, "%02d:%02d:%02d", h, m, sec)
        else String.format(java.util.Locale.US, "%02d:%02d", h, m)
    }

    private fun formatCurrency(raw: String, code: String?): String {
        val c = code ?: ""
        return when {
            c.contains('$') || c.isEmpty() -> "$" + raw
            c.contains('¥') || c.contains('￥') -> "¥$raw"
            c.contains('€') -> "€$raw"
            c.contains('£') -> "£$raw"
            c.contains("元") -> "${raw}元"
            else -> raw
        }
    }

    /** 公式格：`单元格=公式`；共享公式的从属格没有公式文本，跳过。 */
    private fun formulaCells(xml: String): List<String> {
        val out = ArrayList<String>()
        val cellRe = Regex("<c[^>]*>.*?</c>", RegexOption.DOT_MATCHES_ALL)
        val fRe = Regex("<f[^>]*>(.*?)</f>", RegexOption.DOT_MATCHES_ALL)
        val refRe = Regex("""r="([^"]+)"""")
        for (cell in cellRe.findAll(xml)) {
            val ftext = unescape(fRe.find(cell.value)?.groupValues?.get(1) ?: "").trim()
            if (ftext.isEmpty()) continue
            val ref = refRe.find(cell.value)?.groupValues?.get(1) ?: "?"
            out.add("$ref=${ftext.take(120)}")
        }
        return out
    }

    /** 批注：从工作表 rels 找到 comments XML，按单元格摘出文字。 */
    private fun commentCells(entries: Map<String, ByteArray>, sheetPath: String): List<String> {
        val f = sheetPath.substringAfterLast('/')
        val relsPath = sheetPath.substringBeforeLast('/') + "/_rels/" + f + ".rels"
        val rels = entries[relsPath]?.toString(Charsets.UTF_8) ?: return emptyList()
        val target = Regex("<Relationship[^>]*>").findAll(rels).firstOrNull {
            attr(it.value, "Type")?.endsWith("/comments") == true
        }?.let { attr(it.value, "Target") } ?: return emptyList()
        val xml = entries[resolve(sheetPath, target)]?.toString(Charsets.UTF_8) ?: return emptyList()
        val out = ArrayList<String>()
        for (cm in Regex("<comment\\b[^>]*>(.*?)</comment>", RegexOption.DOT_MATCHES_ALL).findAll(xml)) {
            val ref = Regex("""ref="([^"]+)"""").find(cm.value)?.groupValues?.get(1) ?: "?"
            val text = tagText(cm.groupValues[1], "t").trim()
            if (text.isNotEmpty()) out.add("$ref: $text".take(160))
        }
        return out
    }

    /** 隐藏行、隐藏列的数量；数据本身保留在表格里，这里只报数量。 */
    private fun hiddenCounts(xml: String): Pair<Int, Int> {
        val rows = Regex("<row\\b[^>]*hidden=\"1\"").findAll(xml).count()
        val cols = Regex("<col\\b[^>]*hidden=\"1\"").findAll(xml).count()
        return rows to cols
    }

    private fun parseStyles(xml: ByteArray?): Styles {
        val x = xml?.toString(Charsets.UTF_8) ?: return Styles(emptyList(), emptyMap())
        val custom = HashMap<Int, String>()
        Regex("<numFmt\\s+numFmtId=\"(\\d+)\"\\s+formatCode=\"([^\"]*)\"").findAll(x).forEach {
            custom[it.groupValues[1].toInt()] = unescape(it.groupValues[2])
        }
        val xfFmt = ArrayList<Int>()
        val cellXfs = Regex("<cellXfs[^>]*>(.*?)</cellXfs>", RegexOption.DOT_MATCHES_ALL).find(x)?.groupValues?.get(1)
        if (cellXfs != null) {
            for (xf in Regex("<xf\\b[^>]*>").findAll(cellXfs)) {
                xfFmt.add(attr(xf.value, "numFmtId")?.toIntOrNull() ?: 0)
            }
        }
        return Styles(xfFmt, custom)
    }

    private fun workbookDate1904(xml: ByteArray?): Boolean {
        val x = xml?.toString(Charsets.UTF_8) ?: return false
        return Regex("<workbookPr[^>]*date1904=\"1\"").containsMatchIn(x)
    }

    private fun mergeRanges(xml: String): List<String> =
        Regex("<mergeCell\\s+ref=\"([^\"]+)\"").findAll(xml).map { it.groupValues[1] }.toList()

    // ---- 工作表顺序 / drawing 定位 ----

    private class Sheet(val name: String, val path: String)

    private fun sheetOrder(entries: Map<String, ByteArray>): List<Sheet> {
        val rels = HashMap<String, String>()
        entries["xl/_rels/workbook.xml.rels"]?.toString(Charsets.UTF_8)?.let { x ->
            for (r in regex("<Relationship[^>]*>").findAll(x)) {
                val id = attr(r.value, "Id") ?: continue
                val t = attr(r.value, "Target") ?: continue
                rels[id] = t
            }
        }
        val ordered = ArrayList<Sheet>()
        entries["xl/workbook.xml"]?.toString(Charsets.UTF_8)?.let { x ->
            for (m in regex("<sheet\\b[^>]*>").findAll(x)) {
                val name = attr(m.value, "name").orEmpty()
                val rid = attr(m.value, "r:id") ?: attr(m.value, "id") ?: continue
                val target = rels[rid] ?: continue
                val p = if (target.startsWith("/")) target.removePrefix("/") else "xl/" + target.removePrefix("./")
                if (entries.containsKey(p)) ordered.add(Sheet(unescape(name), p))
            }
        }
        if (ordered.isEmpty()) {
            entries.keys.filter { regex("xl/worksheets/sheet\\d+\\.xml").matches(it) }
                .sortedBy { it.removePrefix("xl/worksheets/sheet").removeSuffix(".xml").toIntOrNull() ?: 0 }
                .forEachIndexed { i, p -> ordered.add(Sheet((i + 1).toString(), p)) }
        }
        return ordered
    }

    private fun drawingOf(entries: Map<String, ByteArray>, sheetPath: String): String? {
        val f = sheetPath.substringAfterLast('/')
        val relsPath = sheetPath.substringBeforeLast('/') + "/_rels/" + f + ".rels"
        val xml = entries[relsPath]?.toString(Charsets.UTF_8) ?: return null
        for (r in regex("<Relationship[^>]*>").findAll(xml)) {
            if (attr(r.value, "Type")?.endsWith("/drawing") != true) continue
            val t = attr(r.value, "Target") ?: continue
            return resolve(sheetPath, t)
        }
        return null
    }

    private class Anchor(val cell: String, val media: String?, val chart: String?)

    private fun anchors(drawing: ByteArray?, drels: Map<String, String>): List<Anchor> {
        val xml = drawing?.toString(Charsets.UTF_8) ?: return emptyList()
        val out = ArrayList<Anchor>()
        val blocks = Regex("<xdr:(?:twoCellAnchor|oneCellAnchor|absoluteAnchor)[^>]*>(.*?)</xdr:(?:twoCellAnchor|oneCellAnchor|absoluteAnchor)>", RegexOption.DOT_MATCHES_ALL)
        for (b in blocks.findAll(xml)) {
            val body = b.groupValues[1]
            val from = Regex("<xdr:from>(.*?)</xdr:from>", RegexOption.DOT_MATCHES_ALL).find(body)?.groupValues?.get(1)
            val col = from?.let { Regex("<xdr:col>(\\d+)</xdr:col>").find(it)?.groupValues?.get(1)?.toIntOrNull() } ?: -1
            val row = from?.let { Regex("<xdr:row>(\\d+)</xdr:row>").find(it)?.groupValues?.get(1)?.toIntOrNull() } ?: -1
            val cell = if (col >= 0 && row >= 0) colName(col) + (row + 1) else "?"
            val blip = Regex("<a:blip[^>]*r:embed=\"([^\"]+)\"").find(body)?.groupValues?.get(1)
            val chart = Regex("<c:chart[^>]*(?:r:id|id)=\"([^\"]+)\"").find(body)?.groupValues?.get(1)
            out.add(Anchor(cell, blip?.let { drels[it] }, chart?.let { drels[it] }))
        }
        return out
    }

    /** drawing 的 rels：rId → 原始 Target（../media/image1.png、../charts/chart1.xml…）。 */
    private fun chartAndImageTargets(entries: Map<String, ByteArray>, drawingPath: String): Map<String, String> {
        val f = drawingPath.substringAfterLast('/')
        val relsPath = drawingPath.substringBeforeLast('/') + "/_rels/" + f + ".rels"
        val xml = entries[relsPath]?.toString(Charsets.UTF_8) ?: return emptyMap()
        val m = HashMap<String, String>()
        for (r in regex("<Relationship[^>]*>").findAll(xml)) {
            val id = attr(r.value, "Id") ?: continue
            val t = attr(r.value, "Target") ?: continue
            m[id] = t
        }
        return m
    }

    /** 把相对 Target（../media/x.png）解析成包内绝对路径。 */
    private fun resolve(fromPath: String, target: String): String {
        if (target.startsWith("/")) return target.removePrefix("/")
        val base = fromPath.substringBeforeLast('/', "")
        val parts = ArrayList<String>()
        parts.addAll(base.split('/').filter { it.isNotEmpty() })
        for (p in target.split('/')) {
            when (p) {
                ".." -> if (parts.isNotEmpty()) parts.removeAt(parts.lastIndex)
                ".", "" -> {}
                else -> parts.add(p)
            }
        }
        return parts.joinToString("/")
    }

    // ---- 图表摘要 ----

    /** 供 docx 等其它 OOXML 复用：把一份 DrawingML 图表 XML 变成可读的数据摘要。 */
    fun summarizeChartXml(xml: String, where: String, cell: String, no: Int, points: Int = CHART_POINTS): String =
        summarizeChart(xml, where, cell, no, points)

    private fun summarizeChart(xml: String, sheet: String, cell: String, no: Int, points: Int = CHART_POINTS): String {
        val type = when {
            xml.contains("<c:bar3DChart") || xml.contains("<c:barChart") -> "柱状图"
            xml.contains("<c:pie3DChart") || xml.contains("<c:pieChart") -> "饼图"
            xml.contains("<c:doughnutChart") -> "圆环图"
            xml.contains("<c:line3DChart") || xml.contains("<c:lineChart") -> "折线图"
            xml.contains("<c:areaChart") -> "面积图"
            xml.contains("<c:scatterChart") -> "散点图"
            xml.contains("<c:radarChart") -> "雷达图"
            else -> "图表"
        }
        val title = Regex("<c:title>(.*?)</c:title>", RegexOption.DOT_MATCHES_ALL)
            .find(xml)?.groupValues?.get(1)?.let { tagText(it, "a:t") }.orEmpty()
        val sb = StringBuilder()
        if (sheet.isBlank()) sb.append("$no. 文档内图表")
        else sb.append("$no. 工作表「$sheet」$cell · ")
        sb.append(type)
        if (title.isNotBlank()) sb.append("「").append(title).append("」")
        sb.append('\n')
        val serRe = Regex("<c:ser>(.*?)</c:ser>", RegexOption.DOT_MATCHES_ALL)
        var seriesCount = 0
        for (s in serRe.findAll(xml)) {
            if (seriesCount >= 8) { sb.append("   …（系列太多，没全部展开）\n"); break }
            val body = s.groupValues[1]
            val name = seriesName(body)
            val cats = pointsOf(body, "cat")
            val vals = pointsOf(body, "val")
            if (vals.isEmpty()) continue
            seriesCount++
            val n = minOf(vals.size, points)
            val catPart = if (cats.isEmpty()) "第1..${n}项"
            else cats.take(n).joinToString("、")
            sb.append("   系列").append(if (name.isBlank()) "" else "「$name」").append("：")
            sb.append(catPart).append(" → ")
            sb.append(vals.take(n).joinToString("、"))
            if (vals.size > n) sb.append("…（共 ${vals.size} 个点）")
            sb.append('\n')
        }
        if (seriesCount == 0) sb.append("   （图表里没有缓存的数据点）\n")
        return sb.toString()
    }

    private fun seriesName(ser: String): String {
        val tx = Regex("<c:tx>(.*?)</c:tx>", RegexOption.DOT_MATCHES_ALL).find(ser)?.groupValues?.get(1) ?: return ""
        return firstPointValue(tx)
    }

    private fun pointsOf(ser: String, tag: String): List<String> {
        val blk = Regex("<c:$tag>(.*?)</c:$tag>", RegexOption.DOT_MATCHES_ALL).find(ser)?.groupValues?.get(1) ?: return emptyList()
        // 优先 strCache（文本类别），没有再 numCache
        val cacheTag = if (blk.contains("<c:strCache")) "strCache" else "numCache"
        val cache = Regex("<c:$cacheTag>(.*?)</c:$cacheTag>", RegexOption.DOT_MATCHES_ALL).find(blk)?.groupValues?.get(1) ?: return emptyList()
        val out = ArrayList<String>()
        for (pt in regex("<c:pt\\b[^>]*>(.*?)</c:pt>").findAll(cache)) {
            val v = Regex("<c:v>(.*?)</c:v>", RegexOption.DOT_MATCHES_ALL).find(pt.groupValues[1])?.groupValues?.get(1)
            out.add(unescape(v.orEmpty()))
        }
        return out
    }

    private fun firstPointValue(xml: String): String {
        val cache = Regex("<c:(?:strCache|numCache)>(.*?)</c:(?:strCache|numCache)>", RegexOption.DOT_MATCHES_ALL).find(xml)?.groupValues?.get(1)
        val v = cache?.let { Regex("<c:v>(.*?)</c:v>", RegexOption.DOT_MATCHES_ALL).find(it)?.groupValues?.get(1) }
            ?: Regex("<a:t>(.*?)</a:t>", RegexOption.DOT_MATCHES_ALL).find(xml)?.groupValues?.get(1)
        return unescape(v.orEmpty())
    }

    // ---- 工具 ----

    private fun regex(pattern: String) = Regex(pattern, RegexOption.DOT_MATCHES_ALL)

    private fun attr(tag: String, name: String): String? =
        Regex("$name=\"([^\"]*)\"").find(tag)?.groupValues?.get(1)

    private fun tagText(xml: String, tag: String): String {
        val sb = StringBuilder()
        for (m in Regex("<$tag(?:\\s[^>]*)?>(.*?)</$tag>", RegexOption.DOT_MATCHES_ALL).findAll(xml)) {
            sb.append(unescape(m.groupValues[1]))
        }
        return sb.toString()
    }

    private fun unescape(s: String): String = s
        .replace("&lt;", "<").replace("&gt;", ">")
        .replace("&quot;", "\"").replace("&apos;", "'")
        .replace(Regex("&#x([0-9a-fA-F]+);")) { it.groupValues[1].toInt(16).toChar().toString() }
        .replace(Regex("&#([0-9]+);")) { it.groupValues[1].toInt().toChar().toString() }
        .replace("&amp;", "&")

    private fun colName(col: Int): String {
        var c = col
        val sb = StringBuilder()
        while (true) {
            sb.insert(0, ('A' + c % 26))
            c = c / 26 - 1
            if (c < 0) break
        }
        return sb.toString()
    }

    /** 只认位图（JPEG/PNG/GIF/BMP/WebP）；EMF/WMF 这类矢量图不在此链路处理。 */
    private fun imageMime(d: ByteArray): String? {
        fun at(i: Int) = if (d.size > i) d[i].toInt() and 0xFF else -1
        return when {
            at(0) == 0xFF && at(1) == 0xD8 -> "image/jpeg"
            at(0) == 0x89 && at(1) == 0x50 && at(2) == 0x4E && at(3) == 0x47 -> "image/png"
            at(0) == 0x47 && at(1) == 0x49 && at(2) == 0x46 -> "image/gif"
            at(0) == 0x42 && at(1) == 0x4D -> "image/bmp"
            at(0) == 0x52 && at(1) == 0x49 && at(2) == 0x46 && at(3) == 0x46 -> "image/webp"
            else -> null
        }
    }
}
package com.example.myai

import android.app.Activity
import android.net.Uri
import android.os.Bundle
import android.util.Log
import com.example.myai.util.DocHtml
import com.example.myai.util.DocRenderLog
import com.example.myai.util.PptHtml
import java.io.File

/**
 * 仅 Debug 构建：`am start -n com.example.myai/.DebugRenderActivity --eu docUri file:///…ppt`
 * 按扩展名走自研排版，把每页 JPEG 和日志写到 App 外部目录，供 adb 拉回真机实测。
 */
class DebugRenderActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val uri: Uri? = intent.getParcelableExtra("docUri")
        val kind = intent.getStringExtra("kind").orEmpty()
        val maxPages = intent.getIntExtra("pages", 40)
        if (uri == null) { finish(); return }
        if (kind == "web") {
            val wv = android.webkit.WebView(this)
            wv.settings.javaScriptEnabled = true
            wv.settings.allowFileAccess = true
            setContentView(wv)
            wv.loadUrl(uri.toString())
            return
        }
        Thread {
            val out = File(getExternalFilesDir(null), "debugrender-" + System.currentTimeMillis())
            out.mkdirs()
            val log = DocRenderLog()
            val logs = ArrayList<String>()
            log.onStage = { logs.add("stage $it") }
            try {
                val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: ByteArray(0)
                logs.add("bytes=${bytes.size} ext=${uri.lastPathSegment}")
                val k = kind.ifEmpty { uri.lastPathSegment.orEmpty().substringAfterLast('.', "").lowercase() }
                if (k == "lorremote") {
                    // 电脑 LibreOffice 排版链路真机量测：--es addr 192.168.1.55:8765
                    val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: ByteArray(0)
                    val addr = intent.getStringExtra("addr").orEmpty()
                    com.example.myai.data.Store.config.loRemoteAddr = addr
                    com.example.myai.data.Store.config.loRemoteOn = true
                    logs.add("loremote bytes=${bytes.size} addr=$addr")
                    val t0 = System.currentTimeMillis()
                    val (pdf, err) = com.example.myai.util.LoRemote.convert(bytes, uri.lastPathSegment.orEmpty())
                    logs.add("convert pdf=${pdf?.size} err=$err ${System.currentTimeMillis() - t0}ms")
                    if (pdf != null) {
                        val t1 = System.currentTimeMillis()
                        val (pages, note) = com.example.myai.util.LoRemote.pages(this, pdf, maxPages)
                        logs.add("pages=${pages?.size} note=$note ${System.currentTimeMillis() - t1}ms")
                        pages?.forEach { (i, jpg) -> File(out, "p%02d.jpg".format(i + 1)).writeBytes(jpg) }
                    }
                    File(out, "log.txt").writeText(logs.joinToString("\n"))
                    Log.i("MyAI", "debugrender lorremote -> $out")
                    runOnUiThread { finish() }
                    return@Thread
                }
                if (k == "pdfbox") {
                    // 量「电脑 LibreOffice 排出来的 PDF，本机 PDFBox 画成什么样」：直接吃现成 PDF，不再联网转换。
                    val t0 = System.currentTimeMillis()
                    val (pages, note) = com.example.myai.util.LoRemote.pages(this, bytes, maxPages)
                    logs.add("pdfbox pdf=${bytes.size} pages=${pages?.size} note=$note ${System.currentTimeMillis() - t0}ms")
                    pages?.forEach { (i, jpg) -> File(out, "p%02d.jpg".format(i + 1)).writeBytes(jpg) }
                    File(out, "log.txt").writeText(logs.joinToString("\n"))
                    Log.i("MyAI", "debugrender pdfbox -> $out")
                    runOnUiThread { finish() }
                    return@Thread
                }
                if (k == "embed") {
                    val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: ByteArray(0)
                    val (txt, n) = com.example.myai.util.AttachmentParser.embeddedSheetText(this, bytes)
                    logs.add("embed tables=$n")
                    File(out, "embed.txt").writeText(txt ?: "(null)")
                    File(out, "log.txt").writeText(logs.joinToString("\n"))
                    Log.i("MyAI", "debugrender embed -> $out")
                    runOnUiThread { finish() }
                    return@Thread
                }
                if (k == "pptnative") {
                    val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: ByteArray(0)
                    val t0 = System.currentTimeMillis()
                    val cf = com.example.myai.util.CompoundFile.open(bytes)
                    val ppt = com.example.myai.util.PptBinary.open(cf)
                    if (ppt == null) {
                        logs.add("not a ppt")
                    } else {
                        val t1 = System.currentTimeMillis()
                        val pgs = ppt.pages(com.example.myai.util.PptBinary.codepageOf(cf))
                        logs.add("pageSize=${ppt.pageSize().toList()} pages=${pgs.size}")
                        val r = com.example.myai.util.PptCanvasRenderer.render(ppt, com.example.myai.util.PptBinary.codepageOf(cf), maxPages, 1802)
                        val t2 = System.currentTimeMillis()
                        logs.add("native open=${t1 - t0}ms render=${t2 - t1}ms pages=${r.pages.size} unsupported=${r.unsupported.size}")
                        r.unsupported.forEach { (i, why) -> logs.add("unsupported page ${i + 1}: $why") }
                        r.pages.forEach { (i, bytes) ->
                            File(out, "p%02d.jpg".format(i + 1)).writeBytes(bytes)
                        }
                    }
                    File(out, "log.txt").writeText(logs.joinToString("\n"))
                    Log.i("MyAI", "debugrender pptnative -> $out")
                    runOnUiThread { finish() }
                    return@Thread
                }
                if (k == "pptdump") {
                    val sn = intent.getIntExtra("slide", 24)
                    val cf = com.example.myai.util.CompoundFile.open(bytes)
                    val ppt = com.example.myai.util.PptBinary.open(cf)
                    if (ppt == null) {
                        logs.add("not a ppt")
                        File(out, "log.txt").writeText(logs.joinToString("\n"))
                        runOnUiThread { finish() }
                        return@Thread
                    }
                    val cp = com.example.myai.util.PptBinary.codepageOf(cf)
                    val pgs = ppt.pages(cp)
                    val pg = pgs[sn - 1]
                    val size = ppt.pageSize()
                    logs.add("slide=$sn of=${pgs.size} pageSize=${size.toList()} pt=${com.example.myai.util.PptBinary.toPoints(size[0])}x${com.example.myai.util.PptBinary.toPoints(size[1])}")
                    val master = runCatching { ppt.masterOf(pg) }.getOrNull()
                        ?: ppt.all(com.example.myai.util.PptBinary.MAIN_MASTER).firstOrNull()
                    fun dump(tag: String, box: com.example.myai.util.PptBinary.Rec?) {
                        val shapes = runCatching { ppt.escherShapes(box) }.getOrDefault(emptyList())
                        logs.add("---- $tag shapes=${shapes.size}")
                        for (sp in shapes) {
                            val ps = sp.props.entries.filter { it.value != 0 }
                                .joinToString(",") { "0x" + Integer.toHexString(it.key) + "=" + it.value }
                            val bl = sp.blips.entries.joinToString(",") { "0x" + Integer.toHexString(it.key) + "=" + it.value }
                            logs.add("sp id=${sp.id} grp=${sp.groupId} del=${sp.isDeleted} flags=0x" +
                                Integer.toHexString(sp.flags) + " ph=${sp.phType}/${sp.phIdx}" +
                                " rect=[${sp.left},${sp.top},${sp.right},${sp.bottom}]" +
                                " w=${com.example.myai.util.PptBinary.toPoints(sp.right - sp.left)}" +
                                " h=${com.example.myai.util.PptBinary.toPoints(sp.bottom - sp.top)}")
                            logs.add("   props $ps")
                            logs.add("   blips $bl  fill=" + sp.fillBlipIndexes().joinToString(",") + " name=" + sp.name())
                            for (i in sp.fillBlipIndexes()) {
                                val p = runCatching { ppt.pictureOf(i) }.getOrNull()
                                if (p != null) logs.add("   pic#$i type=0x" + Integer.toHexString(p.type) +
                                    " bytes=${p.bytes.size} uid=${p.uid} head=" +
                                    p.bytes.take(40).joinToString(" ") { "%02X".format(it.toInt() and 0xFF) })
                            }
                        }
                    }
                    dump("slideBox", pg.container)
                    dump("master", master)
                    dump("rootMaster", ppt.all(com.example.myai.util.PptBinary.MAIN_MASTER).firstOrNull())
                    for (t in intArrayOf(0x0502, 0x0503, 0x0F03, 0x0FC9, 0x0F00, 0x03F3, 0x03F8, 0xF007, 0xF001)) {
                        val rs = runCatching { ppt.all(t) }.getOrDefault(emptyList())
                        if (rs.isEmpty()) continue
                        logs.add("rec 0x" + Integer.toHexString(t) + " count=${rs.size}")
                        rs.take(if (t == 0xF007 || t == 0xF001) 40 else 6).forEach { r ->
                            val hex = ppt.payloadOf(r).take(40).joinToString(" ") {
                                String.format("%02X", it.toInt() and 0xFF)
                            }
                            logs.add("   len=${r.len} ver=0x" + Integer.toHexString(r.ver) +
                                " inst=0x" + Integer.toHexString(r.instance) + " bytes=" + hex)
                        }
                    }
                    logs.add("texts:")
                    pg.textBlocks.forEachIndexed { i, b -> logs.add("  block$i role=${b.role}") }
                    pg.title.lines().forEach { logs.add("  title: $it") }
                    pg.body.lines().take(40).forEach { logs.add("  body: $it") }
                    File(out, "log.txt").writeText(logs.joinToString("\n"))
                    Log.i("MyAI", "debugrender pptdump -> $out")
                    runOnUiThread { finish() }
                    return@Thread
                }
                if (k == "docattach") {
                    // 量“发给模型”这条附件解析链路的真实页图；临时按本机模式跑，不改用户设置。
                    val old = com.example.myai.data.Store.config.loRemoteOn
                    com.example.myai.data.Store.config.loRemoteOn = false
                    try {
                        val r = com.example.myai.util.AttachmentParser.parse(this, uri, visionSupported = true)
                        val imgs = r.attachment?.pageImages.orEmpty()
                        logs.add("docattach pages=${imgs.size} warning=${r.warning}")
                        imgs.forEachIndexed { i, att ->
                            val f = java.io.File(att.sourcePath.orEmpty())
                            if (f.isFile) f.copyTo(File(out, "p%02d.jpg".format(i + 1)), overwrite = true)
                        }
                    } finally {
                        com.example.myai.data.Store.config.loRemoteOn = old
                    }
                    File(out, "log.txt").writeText(logs.joinToString("\n"))
                    Log.i("MyAI", "debugrender docattach -> $out")
                    runOnUiThread { finish() }
                    return@Thread
                }
                if (k == "docnative") {
                    val t0 = System.currentTimeMillis()
                    val cf = com.example.myai.util.CompoundFile.open(bytes)
                    val doc = com.example.myai.util.DocBinary.open(cf)
                    if (doc == null) {
                        logs.add("not a doc")
                    } else {
                        val t1 = System.currentTimeMillis()
                        // --es chart off：不带「图表背后数据」抬头，用来看纯原生版面和 WPS 的差距
                        val chart = if (intent.getStringExtra("chart") == "off") null else runCatching {
                            com.example.myai.util.AttachmentParser.embeddedSheetText(this, bytes).first
                        }.getOrNull()
                        val r = com.example.myai.util.DocCanvasRenderer.render(doc, maxPages, 1802, chart)
                        val t2 = System.currentTimeMillis()
                        logs.add("native open=${t1 - t0}ms render=${t2 - t1}ms pages=${r.pages.size} unsupported=${r.unsupported.size}")
                        r.unsupported.forEach { (i, why) -> logs.add("unsupported page ${i + 1}: $why") }
                        r.notes.forEach { logs.add("note $it") }
                        com.example.myai.util.DocCanvasRenderer.vectorDebugLog.forEach { logs.add("veclog $it") }
                        r.pages.forEach { (i, bytes) ->
                            File(out, "p%02d.jpg".format(i + 1)).writeBytes(bytes)
                        }
                    }
                    File(out, "log.txt").writeText(logs.joinToString("\n"))
                    Log.i("MyAI", "debugrender docnative -> $out")
                    runOnUiThread { finish() }
                    return@Thread
                }
                if (k == "docximages") {
                    val parsed = com.example.myai.util.DocxCanvasRenderer.parse(bytes)
                    val bitmaps = ArrayList<android.graphics.Bitmap>()
                    var n = 0
                    for (p in parsed.paragraphs) for (s in p.spans) {
                        val uri = s.image ?: continue
                        val bmp = com.example.myai.util.DocCanvasRenderer.decodeImage(uri, 800, 600, bitmaps)
                        File(out, "image%02d.png".format(++n)).writeBytes(
                            android.graphics.Bitmap.CompressFormat.PNG.let { format ->
                                java.io.ByteArrayOutputStream().also { bmp.compress(format, 100, it) }.toByteArray()
                            }
                        )
                        logs.add("image=$n ${bmp.width}x${bmp.height} ${uri.substringBefore(',')}")
                    }
                    bitmaps.forEach { it.recycle() }
                    File(out, "log.txt").writeText(logs.joinToString("\n"))
                    Log.i("MyAI", "debugrender docximages -> $out")
                    runOnUiThread { finish() }
                    return@Thread
                }
                if (k == "docxtables") {
                    val parsed = com.example.myai.util.DocxCanvasRenderer.parse(bytes)
                    var n = 0
                    for (p in parsed.paragraphs) for (s in p.spans) {
                        val bmp = s.imageBitmap ?: continue
                        File(out, "table%03d.png".format(++n)).writeBytes(
                            java.io.ByteArrayOutputStream().also { bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
                        )
                        logs.add("table=$n ${bmp.width}x${bmp.height} widthPt=${s.imageWidth}")
                    }
                    File(out, "log.txt").writeText(logs.joinToString("\n"))
                    Log.i("MyAI", "debugrender docxtables -> $out")
                    runOnUiThread { finish() }
                    return@Thread
                }
                if (k == "docxnative") {
                    val t0 = System.currentTimeMillis()
                    val r = com.example.myai.util.DocxCanvasRenderer.render(bytes, maxPages, 1802)
                    val t1 = System.currentTimeMillis()
                    logs.add("native render=${t1 - t0}ms pages=${r.pages.size} unsupported=${r.unsupported.size}")
                    r.unsupported.forEach { (i, why) -> logs.add("unsupported page ${i + 1}: $why") }
                    r.notes.forEach { logs.add("note $it") }
                    r.pages.forEach { (i, bytes) ->
                        File(out, "p%02d.jpg".format(i + 1)).writeBytes(bytes)
                    }
                    File(out, "log.txt").writeText(logs.joinToString("\n"))
                    Log.i("MyAI", "debugrender docxnative -> $out")
                    runOnUiThread { finish() }
                    return@Thread
                }
                if (k == "pptxnative") {
                    val t0 = System.currentTimeMillis()
                    val r = com.example.myai.util.PptxCanvasRenderer.render(bytes, maxPages, 1802)
                    val t1 = System.currentTimeMillis()
                    logs.add("native render=${t1 - t0}ms pages=${r.pages.size} unsupported=${r.unsupported.size}")
                    r.unsupported.forEach { (i, why) -> logs.add("unsupported page ${i + 1}: $why") }
                    r.notes.forEach { logs.add("note $it") }
                    r.pages.forEach { (i, bytes) ->
                        File(out, "p%02d.jpg".format(i + 1)).writeBytes(bytes)
                    }
                    File(out, "log.txt").writeText(logs.joinToString("\n"))
                    Log.i("MyAI", "debugrender pptxnative -> $out")
                    runOnUiThread { finish() }
                    return@Thread
                }
                val ok = when (k) {
                    "ppt" -> PptHtml.render(this, bytes, maxPages, 240_000L, log)
                    "doc" -> DocHtml.render(this, bytes, maxPages, 240_000L, log)
                    "html" -> com.example.myai.util.DocRenderer.render(this, uri, "slides", maxPages, 240_000L, log)
                    "docx", "pptx", "xls", "xlsx" ->
                        com.example.myai.util.DocRenderer.render(this, uri, k, maxPages, 240_000L, log)
                    else -> { logs.add("unknown kind $k"); false }
                }
                logs.add("render ok=$ok fatal=${log.fatal} note=${log.note} pages=${log.pages.size}")
                logs.addAll(log.logs)
                log.pageErrs.forEach { logs.add("err $it") }
                log.pages.forEachIndexed { i, jpg ->
                    File(out, "p%02d.jpg".format(i + 1)).writeBytes(jpg)
                }
            } catch (e: Exception) {
                logs.add("crash ${e.javaClass.simpleName}: ${e.message}")
            }
            File(out, "log.txt").writeText(logs.joinToString("\n"))
            Log.i("MyAI", "debugrender -> $out")
            runOnUiThread { finish() }
        }.start()
    }
}
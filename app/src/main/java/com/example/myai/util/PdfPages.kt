package com.example.myai.util

import android.content.Context
import android.graphics.Bitmap
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * PDF → 逐页 JPEG。先用**安卓系统的 PdfRenderer**（Skia 引擎，认得透明组和软掩膜），
 * 系统画不出来的那几页再用 PDFBox 补，并在说明里点名——不静默换引擎。
 *
 * 为什么要换：LibreOffice 导的 PDF 里，带阴影的形状会连文字一起打进透明组 XObject，
 * 而 pdfbox-android 不支持透明组和 SMask，实测 customGeo.ppt 第 9 页整组内容被跳过
 * （紫色渐变和文字全没了），阴影那张只带 alpha 的图被画成实心黑块（看着像粗黑边框）。
 */
object PdfPages {

    /** 出图口径：最长边不超过这个像素。 */
    const val MAX_EDGE = 1600

    /** 返回 (页号→JPEG, 说明)；说明非空就是引擎降级或页数截断，得让用户看见。 */
    fun render(
        context: Context,
        pdf: ByteArray,
        maxPages: Int,
        onPage: (done: Int, total: Int) -> Unit = { _, _ -> },
    ): Pair<Map<Int, ByteArray>, String?> {
        val out = LinkedHashMap<Int, ByteArray>()
        val notes = ArrayList<String>()
        var expected = 0
        var systemBroken: String? = null
        val tmp = File.createTempFile("pdfpage", ".pdf", context.cacheDir)
        try {
            FileOutputStream(tmp).use { it.write(pdf) }
            var pfd: ParcelFileDescriptor? = null
            var renderer: PdfRenderer? = null
            try {
                pfd = ParcelFileDescriptor.open(tmp, ParcelFileDescriptor.MODE_READ_ONLY)
                renderer = PdfRenderer(pfd)
                val total = renderer.pageCount
                expected = min(total, maxPages)
                for (i in 0 until expected) {
                    try {
                        val page = renderer.openPage(i)
                        try {
                            val scale = MAX_EDGE.toDouble() / max(page.width, page.height)
                            val w = max(1, (page.width * scale).roundToInt())
                            val h = max(1, (page.height * scale).roundToInt())
                            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                            try {
                                // 系统引擎不铺底色：Writer 排的 PDF 页面本身没有白底矩形，
                                // 留空的透明像素存成 JPEG 就是纯黑，黑字压黑底=整页看不见（实测任务单 docx）。
                                android.graphics.Canvas(bmp).drawColor(android.graphics.Color.WHITE)
                                page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                                out[i] = jpegOf(bmp)
                            } finally {
                                bmp.recycle()
                            }
                        } finally {
                            page.close()
                        }
                    } catch (e: Exception) {
                        notes.add("第 ${i + 1} 页系统 PDF 画不出")
                    }
                    onPage(i + 1, total)
                }
                if (total > maxPages) notes.add("共 $total 页，只取前 $maxPages 页")
                if (expected == 0) return emptyMap<Int, ByteArray>() to "这份 PDF 一页都没有"
            } catch (e: Exception) {
                systemBroken = e.message ?: e.javaClass.simpleName
            } finally {
                runCatching { renderer?.close() }
                runCatching { pfd?.close() }
            }
        } catch (e: Exception) {
            systemBroken = e.message ?: e.javaClass.simpleName
        } finally {
            tmp.delete()
        }

        if (systemBroken != null) {
            // 系统引擎连文件都打不开（加密、结构怪），整份交给 PDFBox。
            val (box, why) = pdfboxPages(context, pdf, maxPages)
            return box to ("系统 PDF 引擎不可用（$systemBroken），整份改用 PDFBox 排版" +
                (why?.let { "：$it" } ?: ""))
        }
        val missing: List<Int> = (0 until expected).filter { !out.containsKey(it) }
        if (missing.isEmpty()) return out to notes.joinToString(" · ").ifEmpty { null }

        val (box, why) = pdfboxPages(context, pdf, maxPages)
        val still = ArrayList<Int>()
        for (i in missing) box[i]?.let { out[i] = it } ?: still.add(i + 1)
        notes.add("有 ${missing.size} 页改由 PDFBox 补")
        if (still.isNotEmpty()) notes.add("仍缺第 ${still.take(6).joinToString(",")} 页")
        if (why != null) notes.add(why)
        return out.filterValues { it.isNotEmpty() }.toMap() to notes.joinToString(" · ")
    }

    private fun pdfboxPages(context: Context, pdf: ByteArray, maxPages: Int): Pair<Map<Int, ByteArray>, String?> {
        val out = LinkedHashMap<Int, ByteArray>()
        return try {
            com.tom_roush.pdfbox.android.PDFBoxResourceLoader.init(context.applicationContext)
            com.tom_roush.pdfbox.pdmodel.PDDocument.load(pdf).use { doc ->
                if (doc.isEncrypted) runCatching { doc.setAllSecurityToBeRemoved(true) }
                val total = doc.numberOfPages
                if (total <= 0) return emptyMap<Int, ByteArray>() to "PDFBox 解出来是空文档"
                val r = com.tom_roush.pdfbox.rendering.PDFRenderer(doc)
                for (i in 0 until minOf(total, maxPages)) {
                    val raw = runCatching { r.renderImage(i, 2.0f) }.getOrNull() ?: continue
                    out[i] = jpegOf(raw)
                    raw.recycle()
                }
                out to null
            }
        } catch (e: Exception) {
            out to (if (e is com.tom_roush.pdfbox.pdmodel.encryption.InvalidPasswordException)
                "这份 PDF 设了打开密码，本机打不开"
            else "PDFBox 也解不开：${e.message ?: e.javaClass.simpleName}")
        }
    }

    private fun jpegOf(raw: Bitmap): ByteArray {
        val scale = min(1.0, MAX_EDGE.toDouble() / max(raw.width, raw.height))
        val w = max(1, (raw.width * scale).roundToInt())
        val h = max(1, (raw.height * scale).roundToInt())
        val bmp = if (raw.width != w || raw.height != h) Bitmap.createScaledBitmap(raw, w, h, true) else raw
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 82, out)
        if (bmp != raw) bmp.recycle()
        return out.toByteArray()
    }
}

package com.example.myai.util

import android.content.Context
import com.example.myai.data.Store
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/**
 * 电脑 LibreOffice 排版：把原始 doc/docx/ppt/pptx 字节发给电脑上的服务，
 * 那边用 LibreOffice 排版后**回传 PDF**（PDF 只是传输载体，输入仍是 Office 文件），
 * 手机再用本机把 PDF 逐页出图（引擎见 [PdfPages]：系统 PdfRenderer 优先，PDFBox 兜底）。
 *
 * 只在「设置→高级功能→用电脑 LibreOffice 排版」打开时才走；任何失败都退回本机原生渲染，
 * 并把原因写进提示，不静默降级。
 */
object LoRemote {

    /** 认的格式：这几种才发给电脑，其余（pdf/xls/图片）照旧本机处理。 */
    val SUPPORTED = setOf("doc", "docx", "ppt", "pptx")

    fun enabled(ext: String): Boolean = Store.config.loRemoteOn && ext.lowercase() in SUPPORTED

    /** 「192.168.1.55:8765」「192.168.1.55」「http://ip:端口」都认；不像地址返回 null。 */
    fun base(raw: String): String? {
        var s = raw.trim()
        if (s.isEmpty()) return null
        if (!s.startsWith("http://") && !s.startsWith("https://")) s = "http://$s"
        s = s.trimEnd('/')
        val host = s.substringAfter("://", "")
        if (host.isBlank() || host.contains(' ')) return null
        // 没写端口就补默认端口 8765（服务默认值）
        return if (host.contains(':')) s else "$s:8765"
    }

    private fun client(timeoutMs: Long): OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
        .writeTimeout(timeoutMs, TimeUnit.MILLISECONDS)
        .callTimeout(timeoutMs + 15_000, TimeUnit.MILLISECONDS)
        .build()

    /** 探一下电脑在不在：返回 null 表示通，否则返回错误说明。 */
    fun health(timeoutMs: Long = 5_000): String? {
        val b = base(Store.config.loRemoteAddr) ?: return "没填电脑地址"
        return runCatching {
            val resp = client(timeoutMs).newCall(Request.Builder().url("$b/health").get().build()).execute()
            resp.use { r ->
                if (!r.isSuccessful) return "电脑端返回 ${r.code}"
                val body = r.body?.string().orEmpty()
                if (body.contains("\"ok\":true")) null else "电脑端没准备好 LibreOffice：${body.take(80)}"
            }
        }.getOrElse { "连不上 $b：${it.message ?: it.javaClass.simpleName}" }
    }

    /** 原始文档字节 → PDF 字节。返回 (pdf, 错误说明)，二者只有一个非空。 */
    fun convert(bytes: ByteArray, name: String, timeoutMs: Long = 190_000): Pair<ByteArray?, String?> {
        val b = base(Store.config.loRemoteAddr) ?: return null to "没填电脑地址"
        return runCatching {
            val ext = name.substringAfterLast('.', "docx").lowercase()
                .filter { it in 'a'..'z' || it in '0'..'9' }
                .take(8)
                .ifBlank { "docx" }
            val req = Request.Builder()
                .url("$b/convert")
                .header("X-Name", "document.$ext")
                .header("X-Token", Store.config.loRemoteToken)
                .post(bytes.toRequestBody("application/octet-stream".toMediaType()))
                .build()
            client(timeoutMs).newCall(req).execute().use { r ->
                if (!r.isSuccessful) return null to "电脑端返回 ${r.code}：${r.body?.string()?.take(120).orEmpty()}"
                val out = r.body?.bytes() ?: ByteArray(0)
                if (out.size < 1024) return null to "电脑端返回的 PDF 是空的"
                out to null
            }
        }.getOrElse { null to "连电脑 LibreOffice 失败：${it.message ?: it.javaClass.simpleName}" }
    }

    /**
     * PDF 字节 → 逐页 JPEG。引擎在 [PdfPages]：先用安卓系统的 PdfRenderer，
     * 系统画不出的那几页才用 PDFBox 补（PDFBox 不认透明组和 SMask，LibreOffice 的页会被画成白框黑块）。
     */
    fun pages(context: Context, pdf: ByteArray, maxPages: Int): Pair<Map<Int, ByteArray>?, String?> {
        val (pages, note) = PdfPages.render(context, pdf, maxPages)
        return if (pages.isEmpty()) null to (note ?: "PDF 一页都没画出来") else pages to note
    }
}

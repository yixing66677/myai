package com.example.myai.term

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/** 流式输出通道：HTTP 边收边给界面，不等收完（和聊天页一样不用干等第一个字）。 */
interface Live {
    /** 原样一行（--all 用）。 */
    fun raw(text: String)

    /** 正文增量（--text 用），界面并进同一行。 */
    fun chunk(text: String)

    /** 用户点了「停止」：读循环要自己收尾。 */
    fun stopped(): Boolean
}

/**
 * 终端里的 HTTP：一次原始请求，不套 App 的模型方言，照着 curl 的写法就能手调接口。
 * --all = 状态行 + 响应头 + 响应体逐行原样；--text = 只把 OpenAI 形状的 content 拼成正文。
 */
object HttpTerm {

    private const val MAX_EMIT_CHARS = 400_000
    private const val MAX_LINES = 800

    private val base by lazy {
        OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    fun exec(
        method: String,
        url: String,
        headers: List<Pair<String, String>>,
        body: String?,
        timeoutSec: Int,
        mode: String,
        live: Live?
    ): List<Line> {
        val client = base.newBuilder()
            .readTimeout(timeoutSec.toLong(), TimeUnit.SECONDS)
            .callTimeout((timeoutSec + 15).toLong(), TimeUnit.SECONDS)
            .build()
        val rb = body?.toRequestBody("application/json; charset=utf-8".toMediaType())
        val builder = Request.Builder().url(url)
        headers.forEach { builder.addHeader(it.first, it.second) }
        if (headers.none { it.first.equals("Accept", true) }) builder.addHeader("Accept", "text/event-stream, */*")
        when (method) {
            "GET" -> builder.get()
            "HEAD" -> builder.head()
            "DELETE" -> if (rb == null) builder.delete() else builder.delete(rb)
            else -> builder.method(
                method,
                rb ?: "".toRequestBody("application/json; charset=utf-8".toMediaType())
            )
        }
        val t0 = System.currentTimeMillis()
        val out = ArrayList<Line>()
        return try {
            client.newCall(builder.build()).execute().use { r ->
                val text = mode == "text"
                if (!text) {
                    live?.raw("HTTP ${r.code} ${r.message}".trim())
                    for (i in 0 until r.headers.size) live?.raw("${r.headers.name(i)}: ${r.headers.value(i)}")
                    live?.raw("")
                } else if (!r.isSuccessful) {
                    live?.raw("HTTP ${r.code} ${r.message}".trim())
                }
                val src = r.body!!.source()
                var chars = 0
                var bytes = 0L
                var rows = 0
                while (true) {
                    if (live?.stopped() == true) {
                        out.add(Line("（已中断）", Line.TIP))
                        break
                    }
                    val l = src.readUtf8Line() ?: break
                    bytes += l.toByteArray().size + 1L
                    if (text) {
                        if (l.startsWith("data:") && l.substring(5).trim() == "[DONE]") break
                        val piece = contentOf(l)
                        if (piece != null && piece.isNotEmpty()) {
                            if (chars + piece.length > MAX_EMIT_CHARS) {
                                out.add(Line("…正文超过 ${MAX_EMIT_CHARS / 1000}K 字，后面不再显示", Line.TIP))
                                break
                            }
                            live?.chunk(piece)
                            chars += piece.length
                        } else if (!r.isSuccessful && l.isNotBlank()) {
                            // 报错响应最该看到原文，别兜圈子
                            live?.raw(clip(l))
                        }
                    } else {
                        live?.raw(clip(l))
                        if (++rows >= MAX_LINES) {
                            out.add(Line("…超过 $MAX_LINES 行，后面不再显示（用 -d 收起或 > 文件 存下来看）", Line.TIP))
                            break
                        }
                    }
                }
                if (text && chars == 0 && r.isSuccessful) live?.raw("（响应里没有可当正文的内容，加 --all 看原始输出）")
                out.add(
                    Line(
                        "← ${r.code} ${r.message} · ${fmtBytes(bytes)}"
                            .trim() + " · 用时 %.1fs".format((System.currentTimeMillis() - t0) / 1000.0) +
                            if (text) " · 正文 ${chars} 字" else "",
                        if (r.isSuccessful) Line.TIP else Line.ERR
                    )
                )
            }
            out
        } catch (e: Exception) {
            out.add(
                Line(
                    "请求失败：${e.message ?: e.javaClass.simpleName}（检查地址是否通、-m 秒数是否太小）",
                    Line.ERR
                )
            )
            out
        }
    }

    /** 从一行里抠出正文：支持 SSE 的 data:、整段 JSON、纯文本之外一律返回 null 交回原样打印。 */
    internal fun contentOf(line: String): String? {
        val s = if (line.startsWith("data:")) line.substring(5).trim() else line.trim()
        if (s.isEmpty() || !s.startsWith("{")) return null
        val o = runCatching { JSONObject(s) }.getOrNull() ?: return null
        if (o.has("error")) return "⚠ " + o.optJSONObject("error")?.optString("message").orEmpty()
        val ch = o.optJSONArray("choices")?.optJSONObject(0)
        val delta = ch?.optJSONObject("delta")?.optString("content").orEmpty()
        val full = ch?.optJSONObject("message")?.optString("content").orEmpty()
        val flat = o.optString("content")
        return when {
            delta.isNotEmpty() -> delta
            full.isNotEmpty() -> full
            flat.isNotEmpty() -> flat
            else -> null
        }
    }

    private fun clip(l: String): String = if (l.length > 500) l.take(500) + " …（整行截断）" else l

    private fun fmtBytes(n: Long): String = when {
        n >= 1048576 -> "%.1fMB".format(n / 1048576.0)
        n >= 1024 -> "%dKB".format(n / 1024)
        else -> "${n}B"
    }
}

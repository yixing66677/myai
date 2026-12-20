package com.example.myai.net

import android.content.Context
import android.util.Log
import com.example.myai.data.ModelConfig
import com.example.myai.data.Store
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger

/**
 * 局域网 API 网关：把手机里保存的模型统一暴露成一个 OpenAI 兼容接口。
 *
 * 和 [LocalServer] 的分工：
 *  - LocalServer 是 llama-server 子进程，只认一个本地模型，绑回环；
 *  - 本对象是"总闸"，绑 0.0.0.0 的固定端口，带 API Key，对外只暴露这一个口子。
 *
 * 路由（都是 OpenAI 格式）：
 *  - GET  /v1/models            列出全部模型（云端 + 本地，本地没启动也照样列出）
 *  - POST /v1/chat/completions  按请求里的 model 字段分发；stream=true 时原样透传 SSE
 *  - GET  /health               不带密钥的连通性探测
 *
 * 本地模型没启动时直接返回 503，绝不在这里拉起进程——拉起要 4~8 秒且吃内存，
 * 不能因为外人发了个请求就把用户手机点着。
 */
object ApiGateway {

    private const val TAG = "ApiGateway"

    /** 并发上限：手机扛不住太多连接，超了直接拒绝，别让线程堆起来 */
    private const val MAX_CONN = 12

    @Volatile private var server: ServerSocket? = null
    @Volatile private var acceptThread: Thread? = null
    @Volatile private var boundPort: Int = 0
    @Volatile private var boundKey: String = ""

    /** 当前是否在监听 */
    val isRunning: Boolean get() = server?.isClosed == false && acceptThread?.isAlive == true

    /** 启动失败原因；空 = 一切正常 */
    @Volatile var lastError: String = ""
        private set

    val port: Int get() = boundPort

    /** 对外可用的完整地址；没在跑或没拿到局域网 IP 时返回 null */
    fun url(): String? {
        if (!isRunning) return null
        val ip = LocalServer.lanIpv4() ?: return null
        return "http://$ip:$port"
    }

    /**
     * 按当前配置确保网关在跑。开关关着就什么都不做（返回 null 表示"没开"）。
     * 端口或密钥变了会重启监听。
     */
    @Synchronized
    fun ensureStarted(ctx: Context): String? {
        val cfg = Store.config
        if (!cfg.lanApiEnabled) {
            stop()
            return null
        }
        val port = cfg.lanApiPort.coerceIn(1024, 65535)
        val key = cfg.lanApiKey.ifBlank { newKey().also { cfg.lanApiKey = it; Store.saveConfig() } }
        if (isRunning && boundPort == port && boundKey == key) return null
        stop()
        lastError = ""
        return try {
            val ss = ServerSocket()
            ss.reuseAddress = true
            ss.bind(InetSocketAddress("0.0.0.0", port), 16)
            server = ss
            boundPort = port
            boundKey = key
            val t = Thread({ acceptLoop(ss) }, "myai-api-gateway")
            t.isDaemon = true
            acceptThread = t
            t.start()
            Log.i(TAG, "网关已启动 port=$port")
            null
        } catch (e: Exception) {
            lastError = when {
                e is java.net.BindException -> "端口 $port 被占用或不可用，换一个端口试试"
                else -> "启动失败：${e.message}"
            }
            Log.w(TAG, "网关启动失败", e)
            server = null
            boundPort = 0
            lastError
        }
    }

    @Synchronized
    fun stop() {
        runCatching { server?.close() }
        server = null
        acceptThread = null
        boundPort = 0
        boundKey = ""
    }

    /** 生成 32 位十六进制密钥 */
    fun newKey(): String {
        val bytes = ByteArray(16)
        java.security.SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    // ---------------------------------------------------------------- 监听与分发

    private fun acceptLoop(ss: ServerSocket) {
        val live = AtomicInteger(0)
        while (!ss.isClosed) {
            val socket = try {
                ss.accept()
            } catch (e: Exception) {
                break
            }
            if (live.get() >= MAX_CONN) {
                runCatching {
                    socket.getOutputStream().write(
                        "HTTP/1.1 503 Service Unavailable\r\nConnection: close\r\n\r\n".toByteArray()
                    )
                    socket.close()
                }
                continue
            }
            live.incrementAndGet()
            Thread({
                try {
                    socket.use { handle(it) }
                } catch (t: Throwable) {
                    Log.d(TAG, "连接处理异常：${t.message}")
                } finally {
                    live.decrementAndGet()
                }
            }, "myai-api-conn").apply { isDaemon = true }.start()
        }
    }

    private fun handle(socket: Socket) {
        socket.soTimeout = 30_000
        val input = socket.getInputStream().buffered()
        val out = socket.getOutputStream().buffered()

        val requestLine = readLine(input) ?: return
        val parts = requestLine.split(' ')
        if (parts.size < 2) return respondJson(out, 400, err("请求行格式不对"))
        val method = parts[0].uppercase()
        val target = parts[1]
        val rawPath = target.substringBefore('?')
        val query = target.substringAfter('?', "")
        // BaseURL 漏写 /v1 时，客户端会把 /chat/completions 直接拼到根地址，网关就会 404。
        // 这里把 OpenAI 风格路径统一补齐 /v1，少填一个层级也能用。
        val path = when {
            rawPath == "/" || rawPath == "/health" -> rawPath
            rawPath.startsWith("/v1/") || rawPath == "/v1" -> rawPath
            rawPath.startsWith("/") -> "/v1$rawPath"
            rawPath.isEmpty() -> "/"
            else -> "/v1/$rawPath"
        }

        val headers = HashMap<String, String>()
        while (true) {
            val line = readLine(input) ?: break
            if (line.isEmpty()) break
            val idx = line.indexOf(':')
            if (idx > 0) headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
        }

        if (method == "OPTIONS") return respondEmpty(out, 204)

        if (rawPath == "/health") {
            return respondJson(out, 200, JSONObject().put("status", "ok").put("models", chatModels().size))
        }
        if (rawPath == "/" || rawPath == "") {
            return respondHtml(out, 200, homePage())
        }

        // 除 /health 和首页外都要密钥
        if (!authOk(headers, query)) {
            return respondJson(out, 401, err("API Key 不正确。请在请求头带上 Authorization: Bearer <密钥>"))
        }

        when {
            method == "GET" && path == "/v1/models" -> respondJson(out, 200, modelsJson())
            method == "GET" && path.startsWith("/v1/models/") -> {
                val id = path.removePrefix("/v1/models/").trim()
                val m = findModel(id) ?: return respondJson(out, 404, err("模型不存在：$id"))
                respondJson(out, 200, modelJson(modelIdOf(m), m))
            }
            method == "POST" && path == "/v1/chat/completions" -> chatCompletions(input, headers, out)
            method == "POST" && (path == "/v1/completions" || path == "/v1/embeddings") ->
                respondJson(out, 501, err("暂不支持 $path，只提供 /v1/models 和 /v1/chat/completions"))
            else -> respondJson(out, 404, err("没有这个接口：$rawPath"))
        }
    }

    // ---------------------------------------------------------------- 模型清单

    /** 可对话的模型：云端全部 + 本地主模型（排除只作视觉投影的 mmproj 条目） */
    private fun chatModels(): List<ModelConfig> =
        Store.models.filter { m -> !(m.isLocal && m.localVision) }

    private fun modelIdOf(m: ModelConfig): String {
        val raw = m.modelId.ifBlank { m.displayName }.ifBlank { "model" }
        // 重名时加上序号，保证 id 在清单里唯一
        val same = chatModels().takeWhile { it !== m }.count { it.modelId.ifBlank { it.displayName } == raw }
        return if (same == 0) raw else "$raw#$same"
    }

    private fun findModel(id: String): ModelConfig? {
        val needle = id.trim()
        if (needle.isEmpty()) return null
        return chatModels().firstOrNull { modelIdOf(it) == needle }
            ?: chatModels().firstOrNull { it.modelId.equals(needle, true) }
            ?: chatModels().firstOrNull { it.displayName.equals(needle, true) }
    }

    private fun modelJson(id: String, m: ModelConfig): JSONObject = JSONObject()
        .put("id", id)
        .put("object", "model")
        .put("created", 0)
        .put("owned_by", if (m.isLocal) "myai-local" else "myai-cloud")

    private fun modelsJson(): JSONObject {
        val arr = JSONArray()
        chatModels().forEach { arr.put(modelJson(modelIdOf(it), it)) }
        return JSONObject().put("object", "list").put("data", arr)
    }

    // ---------------------------------------------------------------- 对话转发

    private fun chatCompletions(input: InputStream, headers: Map<String, String>, out: OutputStream) {
        val raw = try {
            String(readBody(input, headers), Charsets.UTF_8)
        } catch (e: Exception) {
            return respondJson(out, 400, err("请求体读取失败：${e.message}"))
        }
        val req = try {
            JSONObject(raw)
        } catch (e: Exception) {
            return respondJson(out, 400, err("请求体不是合法 JSON"))
        }

        val asked = req.optString("model")
        val cfg = findModel(asked)
            ?: return respondJson(
                out, 404,
                err("没有这个模型：$asked。可用：${chatModels().joinToString("、") { modelIdOf(it) }}")
            )

        val stream = req.optBoolean("stream", false)
        // 用真实的 ModelId 发出去，客户端传的显示名只在本机做匹配
        req.put("model", cfg.modelId.ifBlank { cfg.displayName })

        val base: String
        val key: String
        if (cfg.isLocalChat) {
            // 本地模型必须已经在跑：不替外人拉起进程
            if (!LocalServer.isRunning || LocalServer.runningModelPath != cfg.localPath) {
                return respondJson(
                    out, 503,
                    err(
                        "本地模型「${cfg.label()}」没有在手机上启动。请让机主先在 MyAI 里打开它，再重试。",
                        code = "local_model_not_running"
                    )
                )
            }
            base = LocalServer.baseUrl()
            key = ""
        } else {
            if (cfg.baseUrl.isBlank() || cfg.baseUrl.startsWith("local://")) {
                return respondJson(out, 500, err("模型「${cfg.label()}」没有配置 BaseURL"))
            }
            base = cfg.baseUrl
            key = cfg.apiKey
        }

        val url = base.trimEnd('/') + "/chat/completions"
        // 用 App 自己的 OkHttp 客户端：和正常聊天走同一条链路（代理、TLS、HTTP/2 都一致）。
        // 之前用 HttpURLConnection 直连中转站会被 Connection reset。
        val client = ChatApi.buildClient(Store.config.proxy)
        val request = okhttp3.Request.Builder()
            .url(url)
            .header("Accept", if (stream) "text/event-stream" else "application/json")
            .apply { if (key.isNotBlank()) header("Authorization", "Bearer $key") }
            .post(req.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()

        val call = client.newCall(request)
        val resp = try {
            call.execute()
        } catch (e: Exception) {
            return respondJson(out, 502, err("连不上上游接口：${e.message}", code = "upstream_error"))
        }

        if (!resp.isSuccessful) {
            val text = runCatching { resp.body?.string() }.getOrNull().orEmpty()
            val code = resp.code
            resp.close()
            val msg = runCatching { JSONObject(text).optJSONObject("error")?.optString("message") }.getOrNull()
            return respondJson(
                out, code,
                err((msg ?: text).ifBlank { "上游返回 HTTP $code" }, code = "upstream_error")
            )
        }

        val contentType = resp.header("Content-Type").orEmpty()
        val upstreamIsSse = stream || contentType.contains("text/event-stream", true)

        if (upstreamIsSse) {
            // 上游 SSE 原样透传；客户端断开就顺势收尾，不把上游读干
            writeHead(
                out, 200, "OK",
                listOf(
                    "Content-Type" to "text/event-stream; charset=utf-8",
                    "Cache-Control" to "no-cache",
                    "Connection" to "close",
                    "Transfer-Encoding" to "chunked",
                    "X-Accel-Buffering" to "no"
                )
            )
            try {
                val source = resp.body?.source() ?: return
                while (true) {
                    val line = source.readUtf8Line() ?: break
                    writeChunk(out, (line + "\n").toByteArray(Charsets.UTF_8))
                    if (line.startsWith("data:") && line.contains("[DONE]")) break
                }
            } catch (e: Exception) {
                Log.d(TAG, "流式转发中断：${e.message}")
            } finally {
                runCatching { endChunks(out) }
                resp.close()
            }
            return
        }

        val text = try {
            resp.body?.string().orEmpty()
        } catch (e: Exception) {
            resp.close()
            return respondJson(out, 502, err("读取上游响应失败：${e.message}", code = "upstream_error"))
        }
        resp.close()
        respondRaw(out, 200, "application/json; charset=utf-8", text.toByteArray(Charsets.UTF_8))
    }

    // ---------------------------------------------------------------- 鉴权

    private fun authOk(headers: Map<String, String>, query: String): Boolean {
        val expected = Store.config.lanApiKey
        if (expected.isBlank()) return false
        val bearer = headers["authorization"]?.removePrefix("Bearer ")?.trim().orEmpty()
        val headerKey = headers["x-api-key"].orEmpty()
        val queryKey = query.split('&')
            .firstOrNull { it.startsWith("key=") }
            ?.removePrefix("key=")
            .orEmpty()
        return constantTimeEquals(bearer, expected) ||
            constantTimeEquals(headerKey, expected) ||
            constantTimeEquals(queryKey, expected)
    }

    private fun constantTimeEquals(a: String, b: String): Boolean {
        if (a.isEmpty() || b.isEmpty()) return false
        return MessageDigest.isEqual(a.toByteArray(), b.toByteArray())
    }

    // ---------------------------------------------------------------- HTTP 细节

    private fun readLine(input: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val c = input.read()
            if (c == -1) return if (sb.isEmpty()) null else sb.toString()
            if (c == '\n'.code) return sb.toString()
            if (c != '\r'.code) sb.append(c.toChar())
            if (sb.length > 16_384) return null
        }
    }

    private fun readBody(input: InputStream, headers: Map<String, String>): ByteArray {
        val te = headers["transfer-encoding"].orEmpty()
        if (te.contains("chunked", true)) return readChunked(input)
        val len = headers["content-length"]?.toIntOrNull() ?: return ByteArray(0)
        if (len <= 0) return ByteArray(0)
        val buf = ByteArray(len)
        var off = 0
        while (off < len) {
            val n = input.read(buf, off, len - off)
            if (n <= 0) break
            off += n
        }
        return if (off == len) buf else buf.copyOf(off)
    }

    private fun readChunked(input: InputStream): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        while (true) {
            val sizeLine = readLine(input) ?: break
            val size = sizeLine.trim().substringBefore(' ').toIntOrNull(16) ?: break
            if (size == 0) {
                readLine(input)
                break
            }
            val buf = ByteArray(size)
            var off = 0
            while (off < size) {
                val n = input.read(buf, off, size - off)
                if (n <= 0) break
                off += n
            }
            out.write(buf, 0, off)
            readLine(input) // 每个块后面的空行
        }
        return out.toByteArray()
    }

    private fun writeHead(out: OutputStream, code: Int, reason: String, headers: List<Pair<String, String>>) {
        val sb = StringBuilder("HTTP/1.1 $code $reason\r\n")
        headers.forEach { (k, v) -> sb.append(k).append(": ").append(v).append("\r\n") }
        sb.append("Access-Control-Allow-Origin: *\r\n")
        sb.append("Access-Control-Allow-Headers: authorization, content-type, x-api-key\r\n")
        sb.append("Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n")
        sb.append("\r\n")
        out.write(sb.toString().toByteArray(Charsets.UTF_8))
        out.flush()
    }

    private fun writeChunk(out: OutputStream, bytes: ByteArray) {
        if (bytes.isEmpty()) return
        out.write("${Integer.toHexString(bytes.size)}\r\n".toByteArray(Charsets.US_ASCII))
        out.write(bytes)
        out.write("\r\n".toByteArray(Charsets.US_ASCII))
        out.flush()
    }

    private fun endChunks(out: OutputStream) {
        out.write("0\r\n\r\n".toByteArray(Charsets.US_ASCII))
        out.flush()
    }

    private fun respondRaw(out: OutputStream, code: Int, type: String, body: ByteArray) {
        writeHead(
            out, code, if (code == 200) "OK" else "Error",
            listOf(
                "Content-Type" to type,
                "Content-Length" to body.size.toString(),
                "Connection" to "close"
            )
        )
        out.write(body)
        out.flush()
    }

    private fun respondJson(out: OutputStream, code: Int, body: JSONObject) =
        respondRaw(out, code, "application/json; charset=utf-8", body.toString().toByteArray(Charsets.UTF_8))

    private fun respondHtml(out: OutputStream, code: Int, html: String) =
        respondRaw(out, code, "text/html; charset=utf-8", html.toByteArray(Charsets.UTF_8))

    private fun respondEmpty(out: OutputStream, code: Int) {
        writeHead(out, code, "No Content", listOf("Content-Length" to "0", "Connection" to "close"))
        out.flush()
    }

    private fun err(message: String, code: String = "invalid_request_error"): JSONObject = JSONObject()
        .put(
            "error", JSONObject()
                .put("message", message)
                .put("type", if (code == "invalid_request_error") "invalid_request_error" else "api_error")
                .put("code", code)
        )

    /** 手机浏览器直接打开首页时给一份说明，省得还要去翻设置 */
    private fun homePage(): String {
        val ip = LocalServer.lanIpv4().orEmpty()
        val p = if (boundPort > 0) boundPort.toString() else Store.config.lanApiPort.toString()
        val n = Store.models.count { m -> !(m.isLocal && m.localVision) }
        return """
            <!doctype html><meta name="viewport" content="width=device-width,initial-scale=1">
            <body style="font-family:system-ui;padding:24px;line-height:1.7">
            <h2>MyAI 局域网接口</h2>
            <p>当前共 ${n} 个模型。地址：<b>http://${ip.ifBlank { "手机IP" }}:$p/v1</b></p>
            <p>请求需带密钥：<code>Authorization: Bearer &lt;密钥&gt;</code>（密钥在 App 高级设置里查看）</p>
            <pre style="background:#f4f4f4;padding:12px;overflow:auto">curl http://${ip.ifBlank { "手机IP" }}:$p/v1/models \
  -H "Authorization: Bearer 你的密钥"</pre>
            <p>模型清单里 id 以 <b>myai-local</b> 结尾的，需要先在手机上打开该本地模型，否则返回 503。</p>
            </body>
        """.trimIndent()
    }
}
package com.example.myai.net

import android.content.Context
import android.util.Base64
import android.util.Log
import com.example.myai.data.McpServer
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * MCP 客户端（Streamable HTTP 传输，JSON-RPC 2.0）。
 *
 * 相比最初版本补齐了这些必须项，否则连正规服务器会直接 406 或解析失败：
 * 1. Accept 必须同时声明 application/json 与 text/event-stream；
 * 2. 服务器常以 SSE（event: message / data: {...}）返回，需要从 data 行里取 JSON；
 * 3. 记住 initialize 返回的 Mcp-Session-Id，后续请求带上；
 * 4. initialize 后补发 notifications/initialized；
 * 5. 后续请求带 MCP-Protocol-Version 头，值为协商后的版本。
 *
 * 另外支持：tools/list 游标分页、tools/call 的文本/图片/音频/资源内容、
 * resources/list、resources/read、resources/templates/list、prompts/list、prompts/get、
 * 会话过期（404/400 session）自动重建并重试一次、工具列表短时缓存、多个服务器并发握手。
 */
object McpClient {
    private const val TAG = "McpClient"
    private val JSON = "application/json".toMediaType()
    private const val ACCEPT = "application/json, text/event-stream"
    private const val PREFERRED_PROTOCOL = "2025-06-18"
    private const val CACHE_TTL_MS = 120_000L
    private const val MAX_IMAGE_BYTES = 8 * 1024 * 1024

    data class ToolDef(
        val name: String,
        val title: String,
        val description: String,
        val inputSchema: JSONObject
    )

    enum class Kind { TOOL, SERVER_INFO, LIST_RESOURCES, READ_RESOURCE, LIST_PROMPTS, GET_PROMPT }

    /** 路由：模型看到的工具名 → 真实服务器 + 真实工具名 + 调用方式。 */
    data class Route(val server: McpServer, val toolName: String, val kind: Kind)

    data class ServerError(val serverId: String, val serverName: String, val message: String)

    /** 一轮对话要用的全部 MCP 工具。 */
    data class Bundle(
        val tools: JSONArray,
        val routing: Map<String, Route>,
        val errors: List<ServerError>
    )

    /** 一次工具调用的结果：给模型的 JSON 文本 + 需要聊天里展示的图片/音频文件。 */
    data class CallResult(
        val json: String,
        val imageFiles: List<File>,
        val audioFiles: List<File> = emptyList()
    )

    /** 单次连接测试的结果，给设置页展示用。 */
    data class TestResult(
        val ok: Boolean,
        val message: String,
        val protocolVersion: String = "",
        val serverName: String = "",
        val serverVersion: String = "",
        val instructions: String = "",
        val capabilities: List<String> = emptyList(),
        val tools: List<ToolDef> = emptyList(),
        val elapsedMs: Long = 0
    )

    /**
     * elicitation/create 的一个待填字段。服务器用 JSON Schema 描述它想收集什么，
     * 这里只保留 App 能画出来的部分（文本/数字/布尔/枚举），其余的按字符串处理。
     */
    data class ElicitField(
        val name: String,
        val type: String,
        val title: String,
        val description: String,
        val required: Boolean,
        val enumValues: List<String>,
        val default: String
    )

    data class ElicitRequest(
        val serverName: String,
        val message: String,
        val fields: List<ElicitField>
    )

    /** 三种结果与规范一致：accept（带 content）/ decline / cancel。 */
    data class ElicitOutcome(val action: String, val content: JSONObject?)

    /**
     * 界面层接管 elicitation 的钩子：拿到请求就弹表单，用户操作完同步返回结果。
     * 没接管（App 在后台、没有可见界面）时按「用户拒绝」回给服务器，服务器会自己走降级。
     */
    @Volatile
    var elicitationHandler: ((ElicitRequest) -> ElicitOutcome)? = null

    private class State {
        var sessionId: String? = null
        var protocolVersion: String = PREFERRED_PROTOCOL
        var serverName: String = ""
        var serverVersion: String = ""
        var instructions: String = ""
        var capabilities: JSONObject = JSONObject()
        var ready = false
        fun reset() { sessionId = null; ready = false }
    }

    private class Resp(val code: Int, val contentType: String, val body: String)

    private class CacheEntry(val at: Long, val tools: List<ToolDef>, val error: String?)

    private val states = ConcurrentHashMap<String, State>()
    private val locks = ConcurrentHashMap<String, Any>()
    private val httpClients = ConcurrentHashMap<String, OkHttpClient>()
    private val cache = ConcurrentHashMap<String, CacheEntry>()
    private val idGen = AtomicLong(0)

    /** 配置变了要清缓存并通知服务器结束会话，否则改了 URL / 请求头还在用老结果。 */
    fun invalidate(serverId: String) {
        cache.remove(serverId)
        states.remove(serverId)
    }

    fun invalidateAll() {
        cache.clear()
        states.clear()
    }

    /** 主动结束远程会话（DELETE + 清本地状态）；DELETE 放后台线程，失败不影响主流程。 */
    fun close(server: McpServer) {
        val st = states.remove(server.id)
        cache.remove(server.id)
        val sid = st?.sessionId
        if (!sid.isNullOrBlank()) {
            Thread {
                runCatching {
                    val req = Request.Builder()
                        .url(server.url)
                        .header("Mcp-Session-Id", sid)
                        .delete()
                        .build()
                    http(server.timeoutSec).newCall(req).execute().use { }
                }
            }.apply { isDaemon = true }
        }
    }

    // ---------------- 传输层 ----------------

    private fun lockOf(id: String): Any = locks.getOrPut(id) { Any() }

    /** 复用应用的代理设置；空则直连。代理按 主机:端口 或 http://主机:端口 识别。 */
    private fun appProxy(): java.net.Proxy? {
        val p = runCatching { com.example.myai.data.Store.config.proxy.trim() }.getOrDefault("")
        if (p.isBlank()) return null
        return runCatching {
            val hp = p.replace("http://", "").replace("https://", "").trim().substringBefore('/')
            val host = hp.substringBefore(':')
            val port = hp.substringAfter(':', "8080").toIntOrNull() ?: 8080
            java.net.Proxy(java.net.Proxy.Type.HTTP, java.net.InetSocketAddress(host, port))
        }.getOrNull()
    }

    private fun http(timeoutSec: Int): OkHttpClient {
        val t = timeoutSec.coerceIn(5, 180)
        val proxy = appProxy()
        val key = "$t|${proxy != null}"
        return httpClients.getOrPut(key) {
            val builder = OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(t.toLong(), TimeUnit.SECONDS)
                .writeTimeout(t.toLong(), TimeUnit.SECONDS)
                .callTimeout((t + 20).toLong(), TimeUnit.SECONDS)
                .retryOnConnectionFailure(true)
            proxy?.let { builder.proxy(it) }
            builder.build()
        }
    }

    /** 请求头字段按 JSON 对象解析；解析失败就当没填，不阻塞连接。 */
    fun parseHeaders(raw: String): Map<String, String> {
        if (raw.isBlank()) return emptyMap()
        return runCatching {
            val obj = JSONObject(raw)
            val map = LinkedHashMap<String, String>()
            obj.keys().forEach { k ->
                val v = obj.opt(k)?.toString() ?: return@forEach
                if (k.isNotBlank()) map[k] = v
            }
            map
        }.getOrDefault(emptyMap())
    }

    class McpHttpException(val code: Int, val body: String) :
        Exception("HTTP $code：${body.replace(Regex("\\s+"), " ").take(240)}")

    private fun post(server: McpServer, st: State, payload: JSONObject): Resp {
        val builder = Request.Builder()
            .url(server.url)
            .header("Accept", ACCEPT)
            .header("Content-Type", "application/json; charset=utf-8")
        parseHeaders(server.headers).forEach { (k, v) -> builder.header(k, v) }
        st.sessionId?.let { builder.header("Mcp-Session-Id", it) }
        if (st.ready) builder.header("MCP-Protocol-Version", st.protocolVersion)
        builder.post(payload.toString().toRequestBody(JSON))
        http(server.timeoutSec).newCall(builder.build()).execute().use { r ->
            val text = r.body?.string() ?: ""
            r.header("Mcp-Session-Id")?.takeIf { it.isNotBlank() }?.let { st.sessionId = it }
            if (!r.isSuccessful) throw McpHttpException(r.code, text)
            return Resp(r.code, r.header("Content-Type") ?: "", text)
        }
    }

    /**
     * 流式请求专用客户端：读超时必须取消。服务器在工具执行中途等 elicitation 回包时，
     * 这条连接会一直挂着不动，普通客户端的读超时会把整次调用判成失败。
     */
    private fun httpStreaming(timeoutSec: Int): OkHttpClient {
        val t = timeoutSec.coerceIn(5, 180)
        val proxy = appProxy()
        val key = "stream|$t|${proxy != null}"
        return httpClients.getOrPut(key) {
            val builder = OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(0, TimeUnit.SECONDS)
                .writeTimeout(t.toLong(), TimeUnit.SECONDS)
                // 读不设超时（要等 elicitation 回包），但整通调用封顶 10 分钟，防止服务器既不回包也不断流
                .callTimeout(10, TimeUnit.MINUTES)
                .retryOnConnectionFailure(true)
            proxy?.let { builder.proxy(it) }
            builder.build()
        }
    }

    /**
     * 边读响应边处理服务器主动发来的请求（ping / elicitation/create 等）。
     * 普通 post() 是一次性读完，服务器卡在「等你回答 elicitation」时整条请求就死了，所以工具调用必须走这里。
     * 认不出的方法一律按 JSON-RPC 规范回 -32601，服务器会自己降级，不会一直挂住。
     */
    private fun postStreaming(server: McpServer, st: State, payload: JSONObject, wantId: Long): JSONObject? {
        val builder = Request.Builder()
            .url(server.url)
            .header("Accept", ACCEPT)
            .header("Content-Type", "application/json; charset=utf-8")
        parseHeaders(server.headers).forEach { (k, v) -> builder.header(k, v) }
        st.sessionId?.let { builder.header("Mcp-Session-Id", it) }
        if (st.ready) builder.header("MCP-Protocol-Version", st.protocolVersion)
        builder.post(payload.toString().toRequestBody(JSON))
        httpStreaming(server.timeoutSec).newCall(builder.build()).execute().use { r ->
            r.header("Mcp-Session-Id")?.takeIf { it.isNotBlank() }?.let { st.sessionId = it }
            val ct = r.header("Content-Type") ?: ""
            val body = r.body
            if (!r.isSuccessful) throw McpHttpException(r.code, body?.string() ?: "")
            if (body == null) return null
            // 服务器只回一个 JSON 时不用逐行读
            if (!ct.contains("text/event-stream", ignoreCase = true)) {
                val msg = decode(Resp(r.code, ct, body.string()), wantId)
                if (msg != null && msg.has("error")) throw Exception(errorMessage(msg))
                return msg
            }
            val want = wantId.toString()
            val src = body.source()
            val buf = StringBuilder()
            while (true) {
                val line = src.readUtf8Line() ?: break
                if (line.startsWith("data:")) {
                    if (buf.isNotEmpty()) buf.append('\n')
                    buf.append(line.removePrefix("data:").trimStart())
                } else if (line.isBlank()) {
                    val raw = buf.toString().trim()
                    buf.setLength(0)
                    if (raw.isEmpty()) continue
                    val msg = runCatching { JSONObject(raw) }.getOrNull() ?: continue
                    if (idText(msg) == want) {
                        if (msg.has("error")) throw Exception(errorMessage(msg))
                        return msg
                    }
                    handleInbound(server, st, msg)
                }
            }
            return null
        }
    }

    /** 服务器发来的消息：请求就回一条响应，通知就按类型处理（工具清单变了顺手清缓存）。 */
    private fun handleInbound(server: McpServer, st: State, msg: JSONObject) {
        val method = msg.optString("method")
        if (method.isBlank()) return
        if (method.startsWith("notifications/")) {
            // 服务器换了工具清单：打掉缓存，下一轮自动重拉，不用干等 2 分钟
            if (method == "notifications/tools/list_changed") cache.remove(server.id)
            return
        }
        val id = msg.opt("id") ?: return
        val reply = JSONObject().put("jsonrpc", "2.0").put("id", id)
        when (method) {
            "ping" -> reply.put("result", JSONObject())
            // 握手时没有声明 roots 能力，正常不会来；真来了给空列表，别让它挂着
            "roots/list" -> reply.put("result", JSONObject().put("roots", JSONArray()))
            "elicitation/create" -> {
                val out = runCatching { elicit(server, msg.optJSONObject("params")) }
                    .getOrElse { ElicitOutcome("decline", null) }
                val res = JSONObject().put("action", out.action)
                if (out.action == "accept" && out.content != null) res.put("content", out.content)
                reply.put("result", res)
            }
            // sampling 是已废弃能力，App 不冒充 LLM 服务端；明确回「方法不存在」比沉默好排查
            else -> reply.put(
                "error",
                JSONObject().put("code", -32601).put("message", "客户端不支持 $method")
            )
        }
        runCatching { post(server, st, reply) }
            .onFailure { Log.w(TAG, "回复服务器请求失败 $method：${it.message}") }
    }

    /** 解析 requestedSchema 并交给界面层；解析不出来或没人接管就按拒绝处理。 */
    private fun elicit(server: McpServer, params: JSONObject?): ElicitOutcome {
        if (params == null) return ElicitOutcome("decline", null)
        // url 模式要跳外部网页让用户操作，App 内没有这条链路，直接拒绝让服务器换问法
        if (params.optString("mode", "form") == "url") return ElicitOutcome("decline", null)
        val message = params.optString("message").ifBlank { "服务器需要你补充信息" }
        val schema = params.optJSONObject("requestedSchema")
        val props = schema?.optJSONObject("properties") ?: JSONObject()
        val required = HashSet<String>()
        schema?.optJSONArray("required")?.let { arr ->
            for (i in 0 until arr.length()) required.add(arr.optString(i))
        }
        val fields = ArrayList<ElicitField>()
        props.keys().forEach { k ->
            val p = props.optJSONObject(k) ?: return@forEach
            val enums = ArrayList<String>()
            p.optJSONArray("enum")?.let { a -> for (i in 0 until a.length()) enums.add(a.optString(i)) }
            fields.add(
                ElicitField(
                    name = k,
                    type = p.optString("type", "string"),
                    title = p.optString("title").ifBlank { k },
                    description = p.optString("description"),
                    required = k in required,
                    enumValues = enums,
                    default = p.opt("default")?.toString().orEmpty()
                )
            )
        }
        val handler = elicitationHandler
            ?: return ElicitOutcome("decline", null).also { Log.d(TAG, "elicitation 没有界面接管，按拒绝回：$message") }
        return runCatching { handler(ElicitRequest(server.displayName(), message, fields)) }
            .getOrElse { ElicitOutcome("decline", null) }
    }

    /** 从 SSE 文本里取出所有 data 段并尝试解析成 JSON 对象。 */
    private fun parseSse(text: String): List<JSONObject> {
        val out = mutableListOf<JSONObject>()
        val buf = StringBuilder()
        fun flush() {
            val s = buf.toString().trim()
            buf.setLength(0)
            if (s.isNotEmpty()) runCatching { out.add(JSONObject(s)) }
        }
        for (line in text.lineSequence()) {
            if (line.startsWith("data:")) {
                if (buf.isNotEmpty()) buf.append('\n')
                buf.append(line.removePrefix("data:").trimStart())
            } else if (line.isBlank()) {
                flush()
            }
        }
        flush()
        return out
    }

    private fun idText(o: JSONObject): String? = o.opt("id")?.toString()

    /** 服务器可能返回纯 JSON，也可能返回 SSE；两种都吃。 */
    private fun decode(resp: Resp, wantId: Long): JSONObject? {
        val text = resp.body.trim()
        if (text.isEmpty()) return null
        try { return JSONObject(text) } catch (_: Exception) { }
        val msgs = parseSse(text)
        if (msgs.isEmpty()) return null
        val want = wantId.toString()
        msgs.firstOrNull { idText(it) == want }?.let { return it }
        return msgs.lastOrNull { it.has("result") || it.has("error") } ?: msgs.last()
    }

    private fun errorMessage(msg: JSONObject): String {
        val e = msg.optJSONObject("error") ?: return "MCP 返回错误"
        val m = e.optString("message").takeIf { it.isNotBlank() } ?: "MCP 返回错误"
        val data = e.opt("data")?.toString()?.takeIf { it.isNotBlank() && it != "null" }
        return if (data != null) "$m（${data.take(240)}）" else m
    }

    private fun exchange(server: McpServer, st: State, payload: JSONObject, id: Long): JSONObject? {
        val resp = post(server, st, payload)
        val msg = decode(resp, id)
        if (msg != null && msg.has("error")) throw Exception(errorMessage(msg))
        return msg
    }

    /** 建立（或复用）会话。synchronized 保证同一服务器不会并发握手；协议版本逐级降级重试。 */
    private fun ensureReady(server: McpServer, force: Boolean = false): State {
        synchronized(lockOf(server.id)) {
            val st = states.getOrPut(server.id) { State() }
            if (st.ready && !force) return st
            if (force) st.reset()
            var lastErr: Exception? = null
            // 新规范服务器认 2025-06-18；老服务器只认 2024-11-05，逐级降级。
            for (proto in listOf("2025-06-18", "2025-03-26", "2024-11-05")) {
                val params = JSONObject()
                    .put("protocolVersion", proto)
                    .put("capabilities", JSONObject())
                    .put("clientInfo", JSONObject().put("name", "MyAI-Android").put("version", "2.0"))
                val id = idGen.incrementAndGet()
                val payload = JSONObject()
                    .put("jsonrpc", "2.0").put("id", id)
                    .put("method", "initialize").put("params", params)
                try {
                    val msg = exchange(server, st, payload, id)
                    val res = msg?.optJSONObject("result") ?: throw Exception("initialize 没有返回结果")
                    st.protocolVersion = res.optString("protocolVersion", proto).ifBlank { proto }
                    val info = res.optJSONObject("serverInfo")
                    st.serverName = info?.optString("name").orEmpty()
                    st.serverVersion = info?.optString("version").orEmpty()
                    st.instructions = res.optString("instructions", "")
                    st.capabilities = res.optJSONObject("capabilities") ?: JSONObject()
                    st.ready = true
                    // 规范要求握手后必须发这条通知，部分服务器不发就一直处于未就绪态。
                    runCatching {
                        post(server, st, JSONObject().put("jsonrpc", "2.0").put("method", "notifications/initialized"))
                    }
                    Log.d(TAG, "initialize ok: ${server.url} protocol=${st.protocolVersion} server=${st.serverName}")
                    return st
                } catch (e: Exception) {
                    st.reset()
                    lastErr = e
                    Log.w(TAG, "initialize $proto failed: ${server.url} ${e.message}")
                }
            }
            throw lastErr ?: Exception("initialize 失败")
        }
    }

    /** 发一个带 id 的请求；会话过期（404 / 400 session）自动重建会话并重试一次。
     *  [stream]=true 时走流式读取，能在服务器发来 elicitation/create 时及时回包（工具调用必须用）。 */
    private fun rpc(server: McpServer, method: String, params: JSONObject?, stream: Boolean = false): JSONObject? {
        val id = idGen.incrementAndGet()
        val payload = JSONObject().put("jsonrpc", "2.0").put("id", id).put("method", method)
        if (params != null) payload.put("params", params)
        val st = ensureReady(server)
        return try {
            if (stream) postStreaming(server, st, payload, id) else exchange(server, st, payload, id)
        } catch (e: McpHttpException) {
            val expired = e.code == 404 || (e.code == 400 && e.body.contains("session", true))
            if (!expired) throw e
            Log.d(TAG, "session expired, re-initialize: ${server.url}")
            val fresh = ensureReady(server, force = true)
            if (stream) postStreaming(server, fresh, payload, id) else exchange(server, fresh, payload, id)
        }
    }

    /** 游标分页拉取一个列表型方法（resources / prompts / templates 通用），跨多页合并。 */
    private fun listPaged(server: McpServer, method: String, arrayKey: String): JSONArray {
        val out = JSONArray()
        var cursor: String? = null
        var guard = 0
        do {
            val p = JSONObject()
            if (cursor != null) p.put("cursor", cursor)
            val msg = rpc(server, method, p) ?: break
            val res = msg.optJSONObject("result") ?: break
            res.optJSONArray(arrayKey)?.let { arr ->
                for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { out.put(it) }
            }
            cursor = res.optString("nextCursor", "").takeIf { it.isNotBlank() }
        } while (cursor != null && ++guard < 20)
        return out
    }

    private fun maxOutputChars(): Int =
        runCatching { com.example.myai.data.Store.config.mcpOutputLimitChars.coerceIn(1000, 64000) }.getOrDefault(24000)

    // ---------------- 能力查询 ----------------

    fun listTools(server: McpServer, force: Boolean = false): List<ToolDef> {
        if (!force) {
            val c = cache[server.id]
            if (c != null && System.currentTimeMillis() - c.at < CACHE_TTL_MS) {
                c.error?.let { throw Exception(it) }
                return c.tools
            }
        }
        return try {
            val tools = ArrayList<ToolDef>()
            var cursor: String? = null
            var guard = 0
            do {
                val params = JSONObject()
                if (cursor != null) params.put("cursor", cursor)
                val msg = rpc(server, "tools/list", params) ?: break
                val res = msg.optJSONObject("result") ?: break
                val arr = res.optJSONArray("tools")
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val t = arr.optJSONObject(i) ?: continue
                        val n = t.optString("name")
                        if (n.isBlank()) continue
                        tools.add(
                            ToolDef(
                                name = n,
                                title = t.optString("title"),
                                description = t.optString("description", ""),
                                inputSchema = t.optJSONObject("inputSchema")
                                    ?: JSONObject().put("type", "object").put("properties", JSONObject())
                            )
                        )
                    }
                }
                cursor = res.optString("nextCursor", "").takeIf { it.isNotBlank() }
            } while (cursor != null && ++guard < 20)
            cache[server.id] = CacheEntry(System.currentTimeMillis(), tools, null)
            tools
        } catch (e: Exception) {
            cache[server.id] = CacheEntry(System.currentTimeMillis(), emptyList(), e.message ?: "连接失败")
            throw e
        }
    }

    /** 设置页“测试连接”用：强制重新握手 + 重新拉工具，并把过程信息带回来。 */
    fun testConnection(server: McpServer): TestResult {
        val start = System.currentTimeMillis()
        return try {
            cache.remove(server.id)
            val st = ensureReady(server, force = true)
            val tools = listTools(server, force = true)
            val caps = ArrayList<String>()
            if (st.capabilities.has("tools")) caps.add("tools")
            if (st.capabilities.has("resources")) caps.add("resources")
            if (st.capabilities.has("prompts")) caps.add("prompts")
            if (st.capabilities.has("logging")) caps.add("logging")
            if (st.capabilities.has("completions")) caps.add("completions")
            TestResult(
                ok = true,
                message = "连接成功，共 ${tools.size} 个工具",
                protocolVersion = st.protocolVersion,
                serverName = st.serverName,
                serverVersion = st.serverVersion,
                instructions = st.instructions,
                capabilities = caps,
                tools = tools,
                elapsedMs = System.currentTimeMillis() - start
            )
        } catch (e: Exception) {
            TestResult(
                ok = false,
                message = e.message ?: "连接失败",
                elapsedMs = System.currentTimeMillis() - start
            )
        }
    }

    // ---------------- 工具调用 ----------------

    fun callTool(server: McpServer, toolName: String, arguments: JSONObject, ctx: Context?): CallResult {
        // 工具调用走流式：服务器可能在执行中途用 elicitation/create 反问用户
        val msg = rpc(server, "tools/call", JSONObject().put("name", toolName).put("arguments", arguments), stream = true)
        val res = msg?.optJSONObject("result")
            ?: return CallResult(JSONObject().put("error", "MCP 工具没有返回结果").toString(), emptyList())
        return renderCallResult(server, toolName, res, ctx)
    }

    private fun renderCallResult(server: McpServer, tool: String, res: JSONObject, ctx: Context?): CallResult {
        val sb = StringBuilder()
        val images = ArrayList<File>()
        val audios = ArrayList<File>()
        val content = res.optJSONArray("content")
        if (content != null) {
            for (i in 0 until content.length()) {
                val item = content.optJSONObject(i) ?: continue
                when (item.optString("type")) {
                    "text" -> sb.append(item.optString("text"))
                    "image" -> {
                        val f = saveBase64(ctx, item.optString("data"), item.optString("mimeType", "image/png"))
                        if (f != null) {
                            images.add(f)
                            sb.append("[图片已返回，App 已在聊天中显示，文件名 ${f.name}]")
                        } else {
                            sb.append("[服务器返回了图片，但保存失败]")
                        }
                    }
                    "audio" -> {
                        val f = saveBase64(ctx, item.optString("data"), item.optString("mimeType", "audio/wav"))
                        if (f != null) {
                            audios.add(f)
                            sb.append("[音频已返回，App 已在聊天中显示音频卡片，文件名 ${f.name}]")
                        } else {
                            sb.append("[服务器返回了音频，但保存失败]")
                        }
                    }
                    "resource" -> {
                        val r = item.optJSONObject("resource")
                        when {
                            r == null -> sb.append("[资源内容为空]")
                            r.has("text") -> sb.append(r.optString("text"))
                            r.has("blob") -> sb.append("[二进制资源 ${r.optString("uri")}（${r.optString("mimeType")}）未展开]")
                            else -> sb.append(r.toString().take(2000))
                        }
                    }
                    "resource_link" -> sb.append("[资源链接：${item.optString("name")} ${item.optString("uri")}]")
                    else -> sb.append(item.optString("text"))
                }
                sb.append('\n')
            }
        }
        val sc = res.optJSONObject("structuredContent")
        if (sc != null && sc.length() > 0) {
            if (sb.isNotEmpty()) sb.append('\n')
            sb.append("结构化结果：").append(sc.toString().take(4000))
        }
        var text = sb.toString().trim()
        if (text.isEmpty()) text = res.toString().take(4000)
        var truncated = false
        if (text.length > maxOutputChars()) {
            text = text.take(maxOutputChars())
            truncated = true
        }
        val isErr = res.optBoolean("isError", false)
        val out = JSONObject()
            .put("status", if (isErr) "failed" else "completed")
            .put("server", server.name)
            .put("tool", tool)
            .put("output", text)
        if (truncated) out.put("truncated", true)
        if (images.isNotEmpty()) {
            val ids = JSONArray()
            images.forEach { ids.put(it.name) }
            out.put("images", ids)
            out.put("note", "图片已由 App 在聊天中直接展示，不要编造图片链接。")
        }
        if (audios.isNotEmpty()) {
            val aids = JSONArray()
            audios.forEach { aids.put(it.name) }
            out.put("audios", aids)
            out.put("note", "音频已由 App 在聊天中以音频卡片展示，不要编造音频链接。")
        }
        if (isErr) out.put("error", "工具执行失败，详情见 output")
        return CallResult(out.toString(), images, audios)
    }

    private fun saveBase64(ctx: Context?, data: String, mime: String): File? {
        if (ctx == null || data.isBlank()) return null
        return runCatching {
            val bytes = Base64.decode(data, Base64.DEFAULT)
            if (bytes.isEmpty() || bytes.size > MAX_IMAGE_BYTES) return null
            val dir = File(ctx.filesDir, "mcp").apply { if (!exists()) mkdirs() }
            val ext = when {
                mime.contains("png", true) -> "png"
                mime.contains("jpeg", true) || mime.contains("jpg", true) -> "jpg"
                mime.contains("webp", true) -> "webp"
                mime.contains("gif", true) -> "gif"
                mime.contains("wav", true) -> "wav"
                mime.contains("mpeg", true) || mime.contains("mp3", true) -> "mp3"
                else -> "bin"
            }
            val f = File(dir, "mcp_${UUID.randomUUID().toString().replace("-", "").take(12)}.$ext")
            f.writeBytes(bytes)
            f
        }.getOrNull()
    }

    // ---------------- 组装给模型的工具列表 ----------------

    private fun sanitize(s: String): String =
        s.replace(Regex("[^A-Za-z0-9_]"), "_").lowercase()

    private fun uniqueName(used: MutableSet<String>, base: String): String {
        var name = base.take(64)
        var i = 2
        while (!used.add(name)) {
            name = base.take(58) + "_" + i
            i++
            if (i > 50) break
        }
        return name
    }

    private fun emptySchema(): JSONObject =
        JSONObject().put("type", "object").put("properties", JSONObject())

    /**
     * 拉取所有启用服务器的工具，转成 OpenAI function-calling 格式。
     * 多服务器并行握手，避免串行把等待时间叠加。
     * 出错不抛异常，而是记进 errors，让上层决定怎么提示；单个服务器挂掉不影响其它服务器。
     */
    fun buildToolsBundle(servers: List<McpServer>, ctx: Context? = null): Bundle {
        val list = servers.filter { it.enabled && it.url.isNotBlank() }
        val tools = JSONArray()
        val routing = LinkedHashMap<String, Route>()
        val errors = ArrayList<ServerError>()
        if (list.isEmpty()) return Bundle(tools, routing, errors)

        val pool = Executors.newFixedThreadPool(minOf(4, list.size))
        val futures = list.map { s ->
            s to pool.submit(Callable<Pair<List<ToolDef>, String?>> {
                try {
                    listTools(s) to null
                } catch (e: Exception) {
                    emptyList<ToolDef>() to (e.message ?: "连接失败")
                }
            })
        }
        val used = HashSet<String>()
        try {
            for ((server, future) in futures) {
                val pair = try {
                    future.get((server.timeoutSec + 25).toLong(), TimeUnit.SECONDS)
                } catch (e: Exception) {
                    emptyList<ToolDef>() to "请求超时或被中断"
                }
                val defs = pair.first
                val err = pair.second
                if (err != null) {
                    errors.add(ServerError(server.id, server.displayName(), err))
                    continue
                }
                if (defs.isEmpty()) {
                    errors.add(ServerError(server.id, server.displayName(), "服务器没有提供任何工具"))
                    continue
                }
                val disabled = server.disabledSet()
                var added = 0
                for (d in defs) {
                    if (d.name in disabled) continue
                    val fn = uniqueName(used, "mcp_${sanitize(server.displayName()).take(16).ifBlank { "srv" }}_${sanitize(d.name).take(30)}")
                    val desc = buildString {
                        append('[').append(server.displayName()).append("] ")
                        if (d.title.isNotBlank() && d.title != d.name) append(d.title).append("。")
                        append(d.description)
                    }.trim().take(2000)
                    tools.put(
                        JSONObject().put("type", "function").put(
                            "function", JSONObject()
                                .put("name", fn)
                                .put("description", desc.ifBlank { "[${server.displayName()}] ${d.name}" })
                                .put("parameters", d.inputSchema)
                        )
                    )
                    routing[fn] = Route(server, d.name, Kind.TOOL)
                    added++
                }
                val caps = states[server.id]?.capabilities

                // 资源能力：列表 + 读取
                if (caps?.has("resources") == true) {
                    val fnList = uniqueName(used, "mcp_${sanitize(server.displayName()).take(16)}_list_resources")
                    tools.put(
                        JSONObject().put("type", "function").put(
                            "function", JSONObject()
                                .put("name", fnList)
                                .put("description", "[${server.displayName()}] 列出该服务器可读取的资源（文件、文档、数据），返回 uri 列表；先用它找 uri，再用 read_resource 读内容。")
                                .put("parameters", emptySchema())
                        )
                    )
                    routing[fnList] = Route(server, "resources/list", Kind.LIST_RESOURCES)
                    val fnRead = uniqueName(used, "mcp_${sanitize(server.displayName()).take(16)}_read_resource")
                    tools.put(
                        JSONObject().put("type", "function").put(
                            "function", JSONObject()
                                .put("name", fnRead)
                                .put("description", "[${server.displayName()}] 按 uri 读取一个资源的内容。uri 必须来自 list_resources 的返回。")
                                .put("parameters", JSONObject().put("type", "object")
                                    .put("properties", JSONObject().put("uri", JSONObject()
                                        .put("type", "string").put("description", "资源的 uri")))
                                    .put("required", JSONArray().put("uri")))
                        )
                    )
                    routing[fnRead] = Route(server, "resources/read", Kind.READ_RESOURCE)
                    added += 2
                }

                // 提示模板能力
                if (caps?.has("prompts") == true) {
                    val fnList = uniqueName(used, "mcp_${sanitize(server.displayName()).take(16)}_list_prompts")
                    tools.put(
                        JSONObject().put("type", "function").put(
                            "function", JSONObject()
                                .put("name", fnList)
                                .put("description", "[${server.displayName()}] 列出该服务器预置的提示模板，返回名称、说明和参数。")
                                .put("parameters", emptySchema())
                        )
                    )
                    routing[fnList] = Route(server, "prompts/list", Kind.LIST_PROMPTS)
                    val fnGet = uniqueName(used, "mcp_${sanitize(server.displayName()).take(16)}_get_prompt")
                    tools.put(
                        JSONObject().put("type", "function").put(
                            "function", JSONObject()
                                .put("name", fnGet)
                                .put("description", "[${server.displayName()}] 取一个预置提示模板展开后的内容，作为回答或执行的依据。")
                                .put("parameters", JSONObject().put("type", "object")
                                    .put("properties", JSONObject()
                                        .put("name", JSONObject().put("type", "string").put("description", "模板名称"))
                                        .put("arguments", JSONObject().put("type", "object").put("description", "模板参数，键值对")))
                                    .put("required", JSONArray().put("name")))
                        )
                    )
                    routing[fnGet] = Route(server, "prompts/get", Kind.GET_PROMPT)
                    added += 2
                }

                // 自检工具：任何服务器都有，便于模型/用户确认这个连接到底通不通
                val fnInfo = uniqueName(used, "mcp_${sanitize(server.displayName()).take(16)}_server_info")
                tools.put(
                    JSONObject().put("type", "function").put(
                        "function", JSONObject()
                            .put("name", fnInfo)
                            .put("description", "[${server.displayName()}] 查看这个 MCP 服务器的协议版本、能力、说明和全部工具名。不确定它能做什么时先调它。")
                            .put("parameters", emptySchema())
                    )
                )
                routing[fnInfo] = Route(server, "server_info", Kind.SERVER_INFO)
                Log.d(TAG, "server ${server.displayName()} -> $added tools")
            }
        } finally {
            pool.shutdownNow()
        }
        return Bundle(tools, routing, errors)
    }

    // ---------------- 统一分发 ----------------

    fun callRoute(ctx: Context?, route: Route, argsJson: String): CallResult {
        val args = runCatching {
            if (argsJson.isBlank()) JSONObject() else JSONObject(argsJson)
        }.getOrElse { JSONObject() }
        val server = route.server
        return when (route.kind) {
            Kind.TOOL -> callTool(server, route.toolName, args, ctx)

            Kind.SERVER_INFO -> {
                val st = runCatching { ensureReady(server) }.getOrNull()
                val tools = runCatching { listTools(server).map { it.name } }.getOrDefault(emptyList())
                val caps = ArrayList<String>()
                st?.capabilities?.let { c ->
                    c.keys().forEach { caps.add(it) }
                }
                val out = JSONObject()
                    .put("status", "completed")
                    .put("server", server.displayName())
                    .put("url", server.url)
                    .put("protocol_version", st?.protocolVersion ?: "")
                    .put("server_name", st?.serverName ?: "")
                    .put("server_version", st?.serverVersion ?: "")
                    .put("capabilities", JSONArray(caps))
                    .put("instructions", st?.instructions ?: "")
                    .put("tools", JSONArray(tools))
                CallResult(out.toString(), emptyList())
            }

            Kind.LIST_RESOURCES -> {
                val arr = listPaged(server, "resources/list", "resources")
                val out = JSONArray()
                for (i in 0 until arr.length()) {
                    val r = arr.optJSONObject(i) ?: continue
                    out.put(
                        JSONObject()
                            .put("uri", r.optString("uri"))
                            .put("name", r.optString("name"))
                            .put("description", r.optString("description"))
                            .put("mimeType", r.optString("mimeType"))
                    )
                }
                val tpl = listPaged(server, "resources/templates/list", "resourceTemplates")
                val tplOut = JSONArray()
                for (i in 0 until tpl.length()) {
                    val t = tpl.optJSONObject(i) ?: continue
                    tplOut.put(JSONObject().put("uriTemplate", t.optString("uriTemplate")).put("name", t.optString("name")))
                }
                CallResult(
                    JSONObject().put("status", "completed")
                        .put("count", out.length()).put("resources", out)
                        .put("templates", tplOut).toString(),
                    emptyList()
                )
            }

            Kind.READ_RESOURCE -> {
                val uri = args.optString("uri").trim()
                if (uri.isBlank()) {
                    CallResult(JSONObject().put("error", "需要 uri 参数；先调用 list_resources 拿到 uri").toString(), emptyList())
                } else {
                    val msg = rpc(server, "resources/read", JSONObject().put("uri", uri))
                    val res = msg?.optJSONObject("result")
                    var text = ""
                    val contents = res?.optJSONArray("contents")
                    if (contents != null) {
                        val sb = StringBuilder()
                        for (i in 0 until contents.length()) {
                            val c = contents.optJSONObject(i) ?: continue
                            if (c.has("text")) sb.append(c.optString("text"))
                            else if (c.has("blob")) sb.append("[二进制内容 ${c.optString("uri")}（${c.optString("mimeType")}），未展开]")
                            sb.append('\n')
                        }
                        text = sb.toString().trim()
                    }
                    if (text.length > maxOutputChars()) text = text.take(maxOutputChars())
                    if (text.isBlank()) text = res?.toString()?.take(4000) ?: "资源内容为空"
                    CallResult(JSONObject().put("status", "completed").put("uri", uri).put("output", text).toString(), emptyList())
                }
            }

            Kind.LIST_PROMPTS -> {
                val arr = listPaged(server, "prompts/list", "prompts")
                val out = JSONArray()
                for (i in 0 until arr.length()) {
                    val p = arr.optJSONObject(i) ?: continue
                    val o = JSONObject()
                        .put("name", p.optString("name"))
                        .put("description", p.optString("description"))
                    p.optJSONArray("arguments")?.let { a -> o.put("arguments", a) }
                    out.put(o)
                }
                CallResult(JSONObject().put("status", "completed").put("count", out.length()).put("prompts", out).toString(), emptyList())
            }

            Kind.GET_PROMPT -> {
                val name = args.optString("name").trim()
                if (name.isBlank()) {
                    CallResult(JSONObject().put("error", "需要 name 参数；先调用 list_prompts").toString(), emptyList())
                } else {
                    val params = JSONObject().put("name", name)
                    args.optJSONObject("arguments")?.let { params.put("arguments", it) }
                    val msg = rpc(server, "prompts/get", params)
                    val res = msg?.optJSONObject("result")
                    val sb = StringBuilder()
                    res?.optString("description")?.takeIf { it.isNotBlank() }?.let { sb.append(it).append("\n\n") }
                    val msgs = res?.optJSONArray("messages")
                    if (msgs != null) {
                        for (i in 0 until msgs.length()) {
                            val m = msgs.optJSONObject(i) ?: continue
                            val c = m.optJSONObject("content")
                            val t = c?.optString("text").orEmpty()
                            if (t.isNotBlank()) sb.append(m.optString("role", "user")).append(": ").append(t).append('\n')
                        }
                    }
                    var text = sb.toString().trim()
                    if (text.length > maxOutputChars()) text = text.take(maxOutputChars())
                    CallResult(JSONObject().put("status", "completed").put("prompt", name).put("output", text).toString(), emptyList())
                }
            }
        }
    }

    /** 兼容旧调用点。 */
    fun executeToolCall(routing: Map<String, Route>, name: String, arguments: String, ctx: Context? = null): String {
        val route = routing[name] ?: return JSONObject().put("error", "MCP 工具路由丢失").toString()
        return try {
            callRoute(ctx, route, arguments).json
        } catch (e: Exception) {
            JSONObject().put("error", "MCP 调用失败：${e.message}").toString()
        }
    }
}
package com.example.myai.net

import android.util.Base64
import android.util.Log
import com.example.myai.data.MsgRole
import com.example.myai.data.SessionMessage
import com.example.myai.data.Store
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.net.Proxy
import java.net.URI
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext

/** 接口返回非 2xx 时抛出，携带 HTTP 状态码与响应体。 */
class ApiException(val code: Int, val body: String) : Exception("HTTP $code")

/** 最近一次接口返回的真实 token 用量。 */
data class Usage(val input: Int, val output: Int, val total: Int)

/** ChatML 控制符（服务端把思考以正文吐回时会混入这些特殊 token，注入前需探测/剥离）。 */
private val ChatMlLeakRegex = Regex("<\\|[^|>\\n]{1,32}\\|>|</?think>")

/**
 * OpenAI 兼容接口客户端（对应 PC 版 StreamChatAsync / BuildRequestJson / ApplyReasoningParams）。
 * 原生 SSE 流式读取，解析 delta.content（正文）与 delta.reasoning_content（深度思考），
 * 记录 usage；非 2xx 抛 ApiException；部分模型不接受思考参数时自动去掉重试一次。
 */
object ChatApi {
    private const val TAG = "MyAI"
    private const val SUBAGENT_TIMEOUT_MS = 60_000L

    /** 上一次真实下发用的工具清单（内置 + MCP + 子代理）。统计面板直接读它，避免重拉 MCP 导致对不上。 */
    @Volatile var lastToolsJson: String = ""
        private set
    @Volatile var lastToolsCount: Int = 0
        private set

    private fun subagentResult(
        instruction: String,
        status: String,
        errorType: String,
        errorMessage: String,
        resultText: String
    ): JSONObject {
        val fallback = when (status) {
            "error" -> "（子助手执行失败：$errorMessage）"
            "empty" -> "（子助手未返回有效内容）"
            else -> ""
        }
        return JSONObject()
            .put("instruction", instruction.take(120))
            .put("status", status)
            .put("success", status == "success")
            .put("error_type", errorType)
            .put("error", errorMessage)
            .put("result", if (resultText.isNotBlank()) resultText else fallback)
    }

    private fun classifySubagentError(e: Throwable): Pair<String, String> = when (e) {
        is ApiException -> when (e.code) {
            401, 403 -> "auth_error" to "模型鉴权失败：API Key 或权限有误"
            404 -> "model_not_found" to "模型不存在或接口地址不可用"
            429 -> "rate_limit" to "模型请求过于频繁"
            500, 502, 503, 504 -> "service_unavailable" to "模型服务暂时不可用"
            0 -> "local_model_error" to e.body.ifBlank { "本地模型启动失败" }
            else -> "api_error" to "模型请求失败（HTTP ${e.code}）"
        }
        is SocketTimeoutException -> "timeout" to "子助手请求超时"
        is UnknownHostException -> "network_unreachable" to "网络地址无法解析，请检查网络或代理"
        is IOException -> "network_error" to "网络连接失败，请检查网络"
        else -> "unknown_error" to (e.message ?: e.javaClass.simpleName)
    }

    private fun transientSubagentError(errorType: String): Boolean =
        errorType in setOf("timeout", "service_unavailable", "rate_limit", "network_error", "network_unreachable")

    /** 单轮流式里执行工具所需的共享状态/回调；作为参数传给成员函数，避免把 20+ 局部捕获成超大合成方法（会触发 D8 崩溃）。 */
    private class ToolExecCtx(
        val onStatus: (String) -> Unit,
        val onToolEvent: (com.example.myai.data.ResponseBlock) -> Unit,
        val toolEventLock: java.util.concurrent.locks.ReentrantLock,
        val primaryMediaModel: com.example.myai.data.ModelConfig?,
        val mediaModel: com.example.myai.data.ModelConfig?,
        val mediaContext: android.content.Context?,
        val mediaCalls: java.util.concurrent.ConcurrentHashMap<String, Int>,
        val proxyUrl: String,
        val registerCall: (Call) -> Unit,
        val mcpRouting: Map<String, com.example.myai.net.McpClient.Route>,
        val browserResults: HashMap<String, String>,
        val runSubagents: suspend (String) -> String,
        val runAskModel2: suspend (String) -> String,
        /** 本轮用户消息里带的图片附件（已落盘），供图片混淆还原这类本地技能取图。 */
        val turnImages: List<com.example.myai.data.Attachment>,
        /** 历史消息里已经生成的图片，供图生图/图生视频按 media_id 引用。 */
        val generatedImages: List<com.example.myai.data.Attachment> = emptyList()
    ) {
        var lastGeneratedImageFile: java.io.File? = null
    }

    private fun emitToolLocked(st: ToolExecCtx, b: com.example.myai.data.ResponseBlock) {
        st.toolEventLock.lock(); try { st.onToolEvent(b) } finally { st.toolEventLock.unlock() }
    }

    /** 是否可与其它工具并行执行：设备/屏幕类、以及引用 image 的图生视频（依赖本轮刚生成的图）保持串行。 */
    private fun isParallelSafe(call: JSONObject): Boolean {
        val fn = call.getJSONObject("function")
        val n = fn.getString("name")
        if (n == "browser" || n == "browser_click" || n == "browser_fill" || n == "browser_scroll" ||
            n == "open_app" || n == "adb_shell") return false
        // MCP 工具共用一个会话，串行执行避免并发握手/请求互相踩
        if (n.startsWith("mcp_")) return false
        // 图片混淆是本地重活，串行执行，避免多张同时跑把内存顶爆。
        if (n == "image_scramble") return false
        // 问用户要弹窗且阻塞等操作，永远串行，避免一次弹好几个卡片
        if (n == "ask_user") return false
        // 问模型2是额外一次完整模型请求，串行执行避免同时刷多次模型2、也防止限流。
        if (n == "ask_model2") return false
        // 调起地图 App 会切到前台界面，串行执行，避免一次跳好几个
        if (n == "map_navigate" || n == "map_pro_navigate") return false
        // 对话产物读写同一份 JSON 文件，且「先读后改」有先后依赖，必须串行。
        if (n.startsWith("artifact_")) return false
        if (n == "generate_video" || n == "image_to_video") {
            val img = runCatching { JSONObject(fn.getString("arguments")).optString("image", "") }.getOrDefault("")
            if (img.isNotBlank()) return false
        }
        return true
    }

    /** 从思考/正文里捞回被写进文本的 <tool_call>{...}</tool_call>；只认本轮真实下发的工具名。 */
    private fun leakedToolCalls(text: String, toolsJson: String): JSONObject? {
        val m = Regex("""<tool_call>\s*(\{[\s\S]*?\})\s*</tool_call>""").find(text) ?: return null
        val obj = runCatching { JSONObject(m.groupValues[1]) }.getOrNull() ?: return null
        val name = obj.optString("name", "").ifBlank { obj.optString("tool", "") }.trim()
        if (name.isEmpty()) return null
        val known = runCatching {
            val arr = JSONArray(toolsJson)
            (0 until arr.length()).map {
                arr.getJSONObject(it).getJSONObject("function").getString("name")
            }.toSet()
        }.getOrDefault(emptySet())
        if (known.isNotEmpty() && name !in known) return null
        val args = when (val a = obj.opt("arguments")) {
            is JSONObject -> a.toString()
            is String -> a.ifBlank { "{}" }
            else -> "{}"
        }
        if (runCatching { JSONObject(args) }.isFailure) return null
        return JSONObject()
            .put("id", "rescued-" + java.util.UUID.randomUUID().toString().take(8))
            .put("type", "function")
            .put("function", JSONObject().put("name", name).put("arguments", args))
    }

    /** 工具已执行但模型没给正文时的兜底说明：只陈述事实，不编造结果细节。 */
    private fun fallbackReplyForTools(names: List<String>): String {
        val hasImage = names.any {
            it == "text_to_image" || it == "image_to_image" || it == "generate_image"
        }
        val hasVideo = names.any {
            it == "text_to_video" || it == "image_to_video" || it == "generate_video"
        }
        return when {
            hasImage && hasVideo -> "图片和视频已生成，直接看上面的结果即可。要修改其中某一张，直接说“图2改成……”并说明要求。"
            hasImage -> "图片已生成并展示在上方。要修改其中某一张，直接说“图2改成……”并说明要求；要拿它生成视频，说“用图1生成视频”即可。"
            hasVideo -> "视频已生成并展示在上方，可直接播放。"
            else -> "工具已执行完成，结果在上方记录中。"
        }
    }

    private fun resolveReferenceImage(st: ToolExecCtx, reference: String): java.io.File? {
        val ref = reference.trim()
        if (ref.isEmpty()) return null
        // 只认两种写法：完整 media_id（生成图文件名）和本轮上传图的 upload:N。
        // 不再按“图3”这种编号去猜——编号跨批次一定对错号，宁可让模型去抄文件名。
        st.generatedImages.firstOrNull { it.fileName == ref }?.let { att ->
            return att.sourcePath?.let { java.io.File(it).takeIf { f -> f.isFile } }
        }
        st.turnImages.firstOrNull { it.fileName == ref }?.let { att ->
            return att.sourcePath?.let { java.io.File(it).takeIf { f -> f.isFile } }
        }
        val isUploadReference = ref.startsWith("upload", ignoreCase = true) ||
            ref.startsWith("user", ignoreCase = true) || ref.contains("上传")
        if (!isUploadReference) return null
        val number = Regex("""(\d+)""").find(ref)?.value?.toIntOrNull() ?: return null
        if (number < 1) return null
        return st.turnImages.getOrNull(number - 1)?.sourcePath
            ?.let { java.io.File(it).takeIf { f -> f.isFile } }
    }

    private suspend fun generateImageBatch(
        mc: android.content.Context,
        selected: com.example.myai.data.ModelConfig,
        prompt: String,
        proxy: String,
        registerCall: (Call) -> Unit,
        statusCallback: (String) -> Unit,
        enabled: () -> Boolean,
        referenceImages: List<java.io.File>,
        wanted: Int
    ): Pair<List<com.example.myai.data.Attachment>, String?> {
        val out = mutableListOf<com.example.myai.data.Attachment>()
        // 首次按目标数量请求；后端可能直接返回全部，也可能只返回一张。
        out += MediaApi.generate(mc, selected, "image", prompt, proxy, registerCall,
            statusCallback, enabled, referenceImages = referenceImages, count = wanted)
        var note: String? = null
        var supplementRound = 0
        while (out.size < wanted && supplementRound < 6) {
            supplementRound++
            var ok = false
            var lastError: String? = null
            // 生图接口有“每分钟图片数”配额，连着发请求会被 429 拒掉。
            // 这里只负责排队节奏：普通失败等 3 秒，遇到限流等 25 秒再试，最多试 3 次。
            kotlinx.coroutines.delay(2500L)
            repeat(3) { attempt ->
                if (ok) return@repeat
                try {
                    checkEnabledForBatch(enabled)
                    out += MediaApi.generate(mc, selected, "image", prompt, proxy, registerCall,
                        statusCallback, enabled, referenceImages = referenceImages, count = 1)
                    ok = true
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    lastError = e.message ?: e.javaClass.simpleName
                    if (attempt < 2) {
                        kotlinx.coroutines.delay(if (isRateLimited(lastError!!)) 25000L else 3000L)
                    }
                }
            }
            if (!ok) {
                note = "只成功生成 ${out.size} 张（要求 $wanted 张），第 ${out.size + 1} 张补生成失败：${lastError ?: "未知原因"}"
                break
            }
        }
        if (note == null && out.size < wanted) note = "只成功生成 ${out.size} 张（要求 $wanted 张）"
        return out to note
    }

    private fun isRateLimited(message: String): Boolean =
        message.contains("429") || message.contains("rate limit", ignoreCase = true) ||
            message.contains("IPM", ignoreCase = true)

    private suspend fun checkEnabledForBatch(enabled: () -> Boolean) {
        kotlinx.coroutines.currentCoroutineContext().ensureActive()
        if (!enabled()) throw kotlinx.coroutines.CancellationException("媒体生成已停用")
    }

    private suspend fun execTool(st: ToolExecCtx, call: JSONObject, round: Int): String {
        val fn = call.getJSONObject("function")
        val name = fn.getString("name")
        val argsJson = fn.getString("arguments")
        st.onStatus("正在处理技能：$name")
        Log.d(TAG, "tool-call: name=$name args=${argsJson.take(200)}")
        val event = com.example.myai.data.ResponseBlock(
            id = "$round:${call.getString("id")}", kind = "tool", name = name, arguments = argsJson
        )
        emitToolLocked(st, event.copy())
        coroutineContext.ensureActive()
        var media: com.example.myai.data.Attachment? = null
        val extras = mutableListOf<com.example.myai.data.Attachment>()
        val result = try {
            when {
                name == "text_to_image" || name == "image_to_image" ||
                name == "text_to_video" || name == "image_to_video" ||
                name == "generate_image" || name == "generate_video" -> {
                    val legacyTool = when (name) {
                        "generate_image" -> "text_to_image"
                        "generate_video" -> "text_to_video"
                        else -> name
                    }
                    val args = JSONObject(argsJson)
                    require(args.opt("prompt") is String && (args.getString("prompt")).isNotBlank()) { "需要字符串参数 prompt" }
                    val mediaTool = if (name == "generate_video" && args.optString("image", "").isNotBlank()) {
                        "image_to_video"
                    } else legacyTool
                    val isVideo = mediaTool.contains("video")
                    val legacySkill = if (isVideo) "generate_video" else "generate_image"
                    require(Skills.isEnabled(legacySkill)) { "技能 ${if (isVideo) "生成视频" else "生成图片"} 当前已禁用，无法调用，请不要尝试使用该工具。" }
                    val mc = st.mediaContext
                    require(mc != null) { "模型1和模型2均未配置对应媒体生成能力" }
                    val selected = Skills.mediaModel(mediaTool, st.primaryMediaModel, st.mediaModel)
                    require(selected != null) { "当前没有勾选该能力的媒体生成模型" }
                    // 允许模型多次调用：只出 1 张时可以再来一次，最多同一工具 6 次，防止死循环刷屏。
                    val used = st.mediaCalls.merge(mediaTool, 1, Int::plus) ?: 1
                    require(used <= 6) { "本轮已调用该生成工具 $used 次，达到上限。请用已有结果回答，把还缺几张如实告诉用户。" }
                    val count = args.optInt("count", 1).coerceIn(1, 4)
                    val prompt = args.getString("prompt")
                    val statusCallback: (String) -> Unit = { status ->
                        st.onStatus(status)
                        emitToolLocked(st, event.copy(result = status))
                    }
                    val generated = mutableListOf<com.example.myai.data.Attachment>()
                    val batchNotes = mutableListOf<String>()
                    var inputImage: java.io.File? = null

                    when (mediaTool) {
                        "text_to_image" -> {
                            val (imgs, note) = generateImageBatch(mc, selected, prompt, st.proxyUrl,
                                st.registerCall, statusCallback, { Skills.isEnabled("generate_image") },
                                referenceImages = emptyList(), wanted = count)
                            generated += imgs
                            note?.let { batchNotes += it }
                        }
                        "image_to_image" -> {
                            val refs = args.optJSONArray("references")?.let { arr ->
                                (0 until arr.length()).map { arr.optString(it) }.filter { it.isNotBlank() }
                            } ?: listOf(args.optString("reference", "").trim()).filter { it.isNotBlank() }
                            require(refs.isNotEmpty()) {
                                "图生图需要 references 指定参考图：完整 media_id（从 media_ids 原样复制）或本轮上传图的 upload:N"
                            }
                            require(refs.size <= 4) { "references 一次最多 4 张，收到 ${refs.size} 张；要改更多张就分几次调用" }
                            // 先把所有参考图都解析出来：任何一张失效就整体报错，绝不允许悄悄少带一张
                            val refFiles = refs.map { ref ->
                                resolveReferenceImage(st, ref)
                                    ?: throw IllegalStateException(
                                        "参考图片不存在或已过期：$ref；references 只能用完整 media_id" +
                                            "（形如 ${st.generatedImages.lastOrNull()?.fileName ?: "20662855-ed71-4a87-b095-6e67316d3184.png"}，" +
                                            "从之前工具结果的 media_ids 里原样复制），或本轮上传图的 upload:N。不要用“图1/图2”这种编号。"
                                    )
                            }
                            if (refFiles.size == 1) {
                                val (imgs, note) = generateImageBatch(mc, selected, prompt, st.proxyUrl,
                                    st.registerCall, statusCallback, { Skills.isEnabled("generate_image") },
                                    referenceImages = refFiles, wanted = count)
                                generated += imgs
                                note?.let { batchNotes += "$refs[0]：$it" }
                            } else {
                                // 多张＝一次请求做融合。没勾「支持多参考图」时不要偷偷拆成多次单图请求，
                                // 否则用户会收到“各改各的”却以为是融合结果。
                                if (!selected.multiReference) throw IllegalStateException(
                                    "当前媒体模型没勾「支持一次多张参考图」，不能把 ${refFiles.size} 张图放进同一次请求。" +
                                        "要分别修改好几张：拆成多次调用，每次 references 只放一张，各写各的 prompt；" +
                                        "要融合（A 的脸＋B 的衣服）：如实告诉用户这个模型做不到，需要换成支持多参考图的百炼原生模型。不要一次传多张。"
                                )
                                val mapping = refFiles.indices.joinToString("、") { "第 ${it + 1} 张=参考图${it + 1}" }
                                // 给生图模型补一行顺序说明：提示词里的“参考图N”和第 N 张图严格对应，避免张冠李戴
                                val multiPrompt = "本次请求按顺序带了 ${refFiles.size} 张参考图（$mapping），" +
                                    "下面提示词里的“参考图N”都按这个顺序对应。\n$prompt"
                                val (imgs, note) = generateImageBatch(mc, selected, multiPrompt, st.proxyUrl,
                                    st.registerCall, statusCallback, { Skills.isEnabled("generate_image") },
                                    referenceImages = refFiles, wanted = count)
                                generated += imgs
                                batchNotes += "一次请求带 ${refFiles.size} 张参考图做融合"
                                note?.let { batchNotes += it }
                            }
                        }
                        "image_to_video" -> {
                            val ref = args.optString("image", "").trim()
                            inputImage = resolveReferenceImage(st, ref)
                                ?: throw IllegalStateException("图生视频引用的图片不存在或已过期：$ref；历史生成图用 media_id 或图N，本轮上传图用 upload:N")
                        }
                    }

                    if (isVideo) {
                        generated += MediaApi.generate(mc, selected, "video", prompt, st.proxyUrl,
                            st.registerCall, statusCallback, { Skills.isEnabled("generate_video") },
                            inputImage = inputImage)
                    }
                    require(generated.isNotEmpty()) { "媒体生成成功但没有返回可展示的附件" }
                    // 同一批结果归到一个分组，编号从 1 连续递增；否则补生成出来的图各自成组，
                    // 用户说“图2/图3”会解析不到对应文件。
                    val groupId = java.util.UUID.randomUUID().toString().replace("-", "")
                    generated.forEachIndexed { i, att -> att.mediaGroupId = groupId; att.mediaIndex = i + 1 }
                    media = generated.first()
                    extras += generated.drop(1)
                    if (!isVideo) {
                        st.lastGeneratedImageFile = java.io.File(media.sourcePath!!)
                    }
                    val mediaIds = (listOf(media) + extras).map { it.fileName }
                    val countNote = buildString {
                        if (batchNotes.isNotEmpty()) append("注意：${batchNotes.joinToString("；")}。")
                        if (!isVideo) append("本次实际生成 ${generated.size} 张图片（按用户要求的张数 count=$count）。")
                    }
                    val shortHint = if (!isVideo && generated.size < count) {
                        "还差 ${count - generated.size} 张：可以直接再调用一次 ${mediaTool}（count 填剩余张数）把它补齐，补满或确实补不出时再回答用户。"
                    } else ""
                    val idHint = if (!isVideo) {
                        // 只用 media_id 引用，不再用“图N”编号：编号跨批次必然对错号，宁可让模型抄文件名。
                        "media_ids 数组顺序＝聊天里的展示顺序（第 1 个就是第 1 张）。引用/修改任何一张时，把该张完整 media_id（例如 ${mediaIds.first()}）原样作为 references 或 image 传入；不要用“图1/图2”这种编号，也不要自己编造 ID。"
                    } else ""
                    JSONObject().put("status", "completed").put("media_id", media.fileName)
                        .put("media_ids", JSONArray(mediaIds))
                        .put("count", count)
                        .put("prompt_used", prompt)
                        .put("message", "App已在聊天中展示生成媒体。$countNote$shortHint$idHint${if (!isVideo) "如需图生视频，可将 media_ids 中任一张作为 image_to_video 的 image 参数传入。" else ""}已经有图就不要再重复生成；不要编造媒体URL或声称看到了画面。").toString()
                }
                name == "image_scramble" -> {
                    require(Skills.isEnabled(name)) { "技能 图片混淆还原 当前已禁用，无法调用，请不要尝试使用该工具。" }
                    val mc = st.mediaContext ?: throw IllegalStateException("应用未就绪，无法处理图片")
                    val args = JSONObject(argsJson)
                    val action = args.optString("action", "cut").trim().lowercase()
                        .let { if (it == "restore" || it == "还原" || it == "revert") "restore" else "cut" }
                    val block = parseScrambleBlock(args.opt("block"))
                    val seedIn = parseScrambleSeed(args.opt("seed"))
                    val keepEdge = parseScrambleEdge(args.opt("edge"))
                    val autoSeed = seedIn == null
                    val seed = seedIn ?: (1..999999).random().toLong()
                    val src = resolveScrambleImage(mc, st.turnImages, args.optString("image", ""))
                        ?: throw IllegalStateException("没有找到可处理的图片：请让用户在本条消息里发一张图片，或用 image 参数指定之前返回的文件名。")
                    val r = withContext(Dispatchers.Default) {
                        ImageScramble.run(mc, src, action, block, seed, keepEdge, { s -> st.onStatus(s) })
                    }
                    media = com.example.myai.data.Attachment(
                        fileName = r.file.name, size = r.file.length(), isImage = true,
                        mediaType = "image/png", sourcePath = r.file.absolutePath
                    )
                    val modeName = if (r.keepEdge) "保留边缘" else "裁边"
                    val modeNote = if (r.keepEdge) {
                        if (r.hasPartialEdge)
                            "原图 ${r.sourceWidth}×${r.sourceHeight} 不是 ${r.block} 的整数倍，走的是「保留边缘」：输出尺寸和原图完全一样（${r.width}×${r.height}），边缘不满一格的部分块也参与打乱，像素一个不丢；代价是还原后边缘或图内可能出现少量透明小点，要如实告诉用户，不要说成被裁掉了。"
                        else ""
                    } else {
                        "走的是「裁边」：只切整数倍区域，输出 ${r.width}×${r.height}，比原图少了右侧/底部共 ${r.croppedPixels} 个像素，换来还原逐像素一致。要如实告诉用户少了这一点边。"
                    }
                    val tip = if (action == "restore")
                        "已按 ${r.block}×${r.block}、种子 ${r.seed}、模式「$modeName」还原并在聊天中展示。请直接告诉用户还原完成，不要声称看到了画面细节，也不要重复调用。"
                    else "已把图片按 ${r.block}×${r.block} 切成 ${r.totalBlocks} 块（${r.width}×${r.height}），种子 ${r.seed}，模式「$modeName」，并在聊天中展示。" +
                        modeNote +
                        "请把「格数 ${r.block}×${r.block}、种子 ${r.seed}、模式 $modeName」明确告诉用户，" +
                        (if (autoSeed) "种子是这次自动生成的，" else "") +
                        "还原时必须一字不差地用同样的三个值（模式也要一样，否则块数不同会还原成乱码）；并提醒用户不要把这张打乱图转成 JPG、也不要经聊天软件二次压缩后再拿来还原。不要重复调用。"
                    JSONObject().put("status", "completed")
                        .put("action", action).put("block", r.block).put("seed", r.seed)
                        .put("edge", if (r.keepEdge) "keep" else "crop")
                        .put("size", "${r.width}x${r.height}").put("blocks", r.totalBlocks)
                        .put("media_id", r.file.name).put("message", tip).toString()
                }
                name.startsWith("mcp_") && st.mcpRouting.containsKey(name) -> {
                    val route = st.mcpRouting.getValue(name)
                    val r = McpClient.callRoute(st.mediaContext, route, argsJson)
                    fun imageAtt(f: java.io.File) = com.example.myai.data.Attachment(
                        fileName = f.name, size = f.length(), isImage = true,
                        mediaType = if (f.extension.lowercase() == "jpg" || f.extension.lowercase() == "jpeg") "image/jpeg" else "image/png",
                        sourcePath = f.absolutePath
                    )
                    fun audioAtt(f: java.io.File) = com.example.myai.data.Attachment(
                        fileName = f.name, size = f.length(), isAudio = true,
                        mediaType = if (f.extension.lowercase() == "mp3") "audio/mpeg" else "audio/wav",
                        sourcePath = f.absolutePath
                    )
                    r.imageFiles.firstOrNull()?.let { media = imageAtt(it) }
                    r.imageFiles.drop(1).forEach { extras.add(imageAtt(it)) }
                    r.audioFiles.forEach { extras.add(audioAtt(it)) }
                    r.json
                }
                name == "synthesize_speech" -> {
                    if (!Skills.isEnabled("synthesize_speech")) {
                        JSONObject().put("error", "技能 语音合成 当前已禁用，无法调用，请不要尝试使用该工具。").toString()
                    } else {
                        val mc = st.mediaContext ?: throw IllegalStateException("应用未就绪，无法合成语音")
                        val args = JSONObject(argsJson)
                        val text = args.optString("text").trim()
                        require(text.isNotBlank()) { "需要字符串参数 text" }
                        val f = withContext(Dispatchers.Default) { ttsToFile(mc, text) }
                        media = com.example.myai.data.Attachment(
                            fileName = f.name, size = f.length(), isAudio = true,
                            mediaType = "audio/wav", sourcePath = f.absolutePath
                        )
                        JSONObject().put("status", "completed").put("media_id", f.name)
                            .put("message", "语音已合成并在聊天中显示为音频卡片，点击可打开播放器。请直接告诉用户，不要重复合成。").toString()
                    }
                }
                name == "browser" -> {
                    val key = browserCallKey(argsJson)
                    val prior = key?.let { st.browserResults[it] }
                    if (prior != null) {
                        JSONObject().put("note", "你已抓取过完全相同的页面，内容已在之前的工具结果里；请勿再重复搜相同的内容，直接基于该内容回答用户。").toString()
                    } else {
                        val r = Skills.execute(name, argsJson)
                        val ok = runCatching { !JSONObject(r).has("error") }.getOrDefault(false)
                        if (key != null && ok) st.browserResults[key] = r
                        r
                    }
                }
                name == "subagent" -> st.runSubagents(argsJson)
                name == "ask_model2" -> {
                    if (!Skills.isEnabled("ask_model2")) {
                        JSONObject().put("error", "技能 问模型2问题 当前已禁用，无法调用，请不要尝试使用该工具。").toString()
                    } else {
                        st.runAskModel2(argsJson)
                    }
                }
                name == "map_pro_static" -> {
                    // 静态图工具会把图片下载到 filesDir/generated 并返回 image_file；挂成 media 附件在聊天里直接显示。
                    val r = Skills.execute(name, argsJson)
                    runCatching {
                        val o = JSONObject(r)
                        val p = o.optString("image_file", "")
                        if (p.isNotBlank()) {
                            val f = java.io.File(p)
                            if (f.isFile) media = com.example.myai.data.Attachment(
                                fileName = f.name, size = f.length(), isImage = true,
                                mediaType = if (f.extension.equals("jpg", true) || f.extension.equals("jpeg", true)) "image/jpeg" else "image/png",
                                sourcePath = f.absolutePath
                            )
                        }
                    }
                    r
                }
                else -> Skills.execute(name, argsJson)
            }
        } catch (ce: kotlinx.coroutines.CancellationException) {
            // 用户停止=Job 已取消，ensureActive 会再抛→取消整批；否则视为可恢复(禁用/超时)，返回错误让模型据已有结果作答、继续别的工具。
            coroutineContext.ensureActive()
            JSONObject().put("error", if (!Skills.isEnabled(name)) "技能当前已禁用，已停止本地等待；远端生成可能仍继续。请不要再次调用。" else "本地等待已结束或超时；远端生成可能仍继续，不要重复提交。").toString()
        } catch (e: Exception) {
            JSONObject().put("error", e.message ?: "技能执行失败").toString()
        }
        val error = runCatching { JSONObject(result).optString("error") }.getOrDefault("")
        emitToolLocked(st, event.copy(result = result, media = media, mediaExtras = extras, status = when {
            error.contains("当前已禁用") -> "disabled"
            error.isNotEmpty() -> "failed"
            else -> "completed"
        }))
        return result
    }

    /**
     * 问模型2问题：用当前配置的模型2跑一次纯文本问答，只把正文交给模型1。
     * 不关闭模型2的思考能力（按模型2自己的思考配置请求），但 complete 只收集 delta.content，
     * onReasoning 不接收，因此思考通道的内容不会进入结果；正文 content 原样返回，不再额外剥离标签。
     */
    private suspend fun askModel2(
        arguments: String,
        model2: com.example.myai.data.ModelConfig?,
        proxyUrl: String,
        registerCall: (Call) -> Unit,
        onStatus: (String) -> Unit
    ): String {
        coroutineContext.ensureActive()
        return try {
            val args = JSONObject(arguments)
            val question = args.optString("question").trim()
            require(question.isNotEmpty()) { "需要非空的 question 参数" }
            if (model2 == null) {
                JSONObject().put("error", "尚未选择模型2：请先在聊天页顶部把「模型2」设为要提问的模型。").toString()
            } else if (model2.modelId.isBlank() || (!model2.isLocal && (model2.baseUrl.isBlank() || model2.apiKey.isBlank()))) {
                JSONObject().put("error", "模型2「${model2.label()}」配置不完整，请先到设置补全 BaseURL / ApiKey / ModelId，或改选模型2。").toString()
            } else {
                onStatus("正在询问模型2「${model2.label()}」…")
                val raw = complete(
                    baseUrl = model2.baseUrl.trim(),
                    apiKey = model2.apiKey.trim(),
                    modelId = model2.modelId.trim(),
                    window = listOf(SessionMessage(MsgRole.User, question)),
                    systemPrompt = "你是模型2，正在回答模型1转来的问题。你看不到主对话历史，也没有工具，请仅根据问题中给出的信息作答；信息不足时直接说明，或给出基于合理假设的回答并注明。只输出最终回答正文，不要复述问题。",
                    maxTokens = model2.outputLimit,
                    proxyUrl = proxyUrl,
                    reasoningWire = model2.reasoningEffort,
                    reasoningStyle = model2.reasoningStyle,
                    onReasoning = {}, // 丢弃思考，不交给模型1
                    temperature = effectiveTemperature(model2.temperature),
                    presencePenalty = model2.presencePenalty,
                    frequencyPenalty = model2.frequencyPenalty,
                    registerCall = registerCall
                )
                val text = raw.trim()
                if (text.isEmpty()) {
                    JSONObject().put("error", "模型2没有返回正文内容（可能只输出了思考或回答为空），请换一种问法或检查模型2配置。").toString()
                } else {
                    JSONObject()
                        .put("status", "completed")
                        .put("model", model2.label())
                        .put("result", text)
                        .toString()
                }
            }
        } catch (ce: kotlinx.coroutines.CancellationException) {
            coroutineContext.ensureActive()
            throw ce
        } catch (e: ApiException) {
            JSONObject().put("error", "问模型2失败：" + friendlyError(e.code, e.body)).toString()
        } catch (e: Exception) {
            JSONObject().put("error", "问模型2失败：" + (e.message ?: e.javaClass.simpleName)).toString()
        }
    }

    /** 400 且报文特征像”参数不被支持/未知字段“（stream 与 complete 共用的降级判定）。 */
    private fun isParamErr(c: Int, b: String) = c == 400 && (
        b.contains("does not support parameter", ignoreCase = true) ||
            b.contains("stream_options", ignoreCase = true) ||
            b.contains("include_usage", ignoreCase = true) ||
            b.contains("unrecognized", ignoreCase = true) ||
            b.contains("unknown field", ignoreCase = true) ||
            b.contains("extra", ignoreCase = true)
        )

    fun buildClient(proxyUrl: String): OkHttpClient {
        val builder = OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.MINUTES)
            .writeTimeout(60, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
        val p = proxyUrl.trim()
        if (p.isNotEmpty()) {
            runCatching {
                val uri = URI(p)
                if (uri.host != null && uri.port > 0) {
                    builder.proxy(Proxy(Proxy.Type.HTTP, InetSocketAddress(uri.host, uri.port)))
                }
            }
        }
        return builder.build()
    }

    /**
     * 连通性 + 鉴权探测（严格）：
     * 1) 先 GET /models —— 2xx 视为正常；401/403 视为鉴权失败；其余（404/5xx/网络异常）进入兑底。
     * 2) 兑底 POST /chat/completions 极小请求（max_tokens=1）——适配未实现 /models 的本地服务（llama.cpp/ollama）。
     * 返回 null=正常；非空=失败原因。
     */
    suspend fun checkConnection(baseUrl: String, apiKey: String, modelId: String, proxyUrl: String): String? = withContext(Dispatchers.IO) {
        val base = baseUrl.trim()
        if (base.isEmpty()) return@withContext "未配置 BaseURL"
        Log.d(TAG, "checkConnection: url=$base model=$modelId")
        val client = buildClient(proxyUrl).newBuilder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .build()
        // 1) GET /models
        val modelsCode: Int? = try {
            val req = Request.Builder()
                .url(base.trimEnd('/') + "/models")
                .header("Authorization", "Bearer $apiKey")
                .get()
                .build()
            client.newCall(req).execute().use { it.code }
        } catch (e: Exception) {
            null
        }
        when {
            modelsCode != null && modelsCode in 200..299 -> return@withContext null
            modelsCode == 401 || modelsCode == 403 -> return@withContext "鉴权失败（ApiKey 无效）"
            else -> {} // 404/5xx/不可用：转兑底
        }
        // 2) 兑底：极小 chat/completions
        val body = JSONObject()
            .put("model", modelId)
            .put("stream", false)
            .put("max_tokens", 1)
            .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", "ping")))
            .toString()
        val req = Request.Builder()
            .url(base.trimEnd('/') + "/chat/completions")
            .header("Authorization", "Bearer $apiKey")
            .post(body.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
        try {
            client.newCall(req).execute().use { resp ->
                val result = when {
                    resp.isSuccessful -> null
                    resp.code == 401 || resp.code == 403 -> "鉴权失败（ApiKey 无效）"
                    resp.code == 404 -> "接口不可用（BaseURL 是否需以 /v1 结尾）"
                    else -> "服务可达，返回 HTTP ${resp.code}"
                }
                Log.d(TAG, "checkConnection: result=${result ?: "OK"}")
                result
            }
        } catch (e: Exception) {
            "无法连接：${e.message ?: e.javaClass.simpleName}"
        }
    }

    /**
     * 流式请求。回调在 IO 线程触发，调用方负责切回主线程刷新界面。
     * [registerCall] 用于把底层 Call 交给界面层，供“停止”按钮取消。
     */
    suspend fun stream(
        baseUrl: String,
        apiKey: String,
        modelId: String,
        window: List<SessionMessage>,
        systemPrompt: String,
        reasoningWire: String,
        reasoningStyle: String = "auto",
        maxTokens: Int,
        proxyUrl: String,
        registerCall: (Call) -> Unit,
        onStatus: (String) -> Unit,
        onReasoning: (String) -> Unit,
        onContent: (String) -> Unit,
        onUsage: (Usage) -> Unit,
        temperature: Double = 0.7,
        /** 出现惩罚：0＝不发，交给模型默认。 */
        presencePenalty: Double = 0.0,
        /** 频率惩罚：0＝不发，交给模型默认。 */
        frequencyPenalty: Double = 0.0,
        onToolEvent: (com.example.myai.data.ResponseBlock) -> Unit = {},
        onReset: () -> Unit = {},
        mediaContext: android.content.Context? = null,
        mediaModel: com.example.myai.data.ModelConfig? = null,
        primaryMediaModel: com.example.myai.data.ModelConfig? = null,
        drainSteer: () -> List<String> = { emptyList() },
        allowSteer: Boolean = true,
        allowSubagent: Boolean = true,
        subagentDepth: Int = 0,
        /** 每发出一次请求（首轮和每次工具后的重发）回调一次本次请求体的估算 token 数，供界面累加「预估输入」。 */
        onPromptTokens: (Int) -> Unit = {},
        /** 模型流出的工具调用增量（函数名 + 参数 JSON）。这部分同样是真实输出 token，要计入速度与预估输出。 */
        onToolArgs: (String) -> Unit = {},
        /** 每一轮（首轮 + 每次工具后重发）开始时回调，给界面打「断流回退」的锚点。 */
        onRoundStart: () -> Unit = {},
        /** false 时不发送任何 tools，用于明确不支持 Function Call 的模型；缺省保持旧行为。 */
        supportsTools: Boolean = true
    ): Unit = withContext(Dispatchers.IO) {
        // 本地模型：不再在进程内跑推理，而是拉起内置的 llama-server 走标准 HTTP。
        // 这样模板渲染、思考开关、思考预算全由 server 管，和电脑上一条路。
        var effectiveBase = baseUrl
        var effectiveWire = reasoningWire
        var effectiveStyle = reasoningStyle
        if (baseUrl.startsWith("local://")) {
            val cfg = LocalChat.findLocalModel(modelId)
                ?: throw ApiException(0, "本地模型不存在或已被删除")
            val effort = if (forceNoThinkingByTemp()) "" else effortOverride(reasoningWire)
            onStatus("正在启动本地模型服务…")
            effectiveBase = LocalServer.ensure(cfg, effort)
            effectiveWire = effort
            // 自建 llama-server 只认 chat_template_kwargs.enable_thinking，单独给一档写法
            effectiveStyle = "llama_server"
        }

        val client = buildClient(proxyUrl)
        // 「临时设置」的思考强度优先于模型配置（子代理与自动操作走同一个 stream，一并生效）
        val wire = if (effectiveStyle == "llama_server") llamaServerWire(effectiveWire) else effortOverride(effectiveWire)
        val forceNoThink = forceNoThinkingByTemp()
        // 温度同理：本轮所有请求（含工具轮、子代理）都用同一个覆盖值
        val temp = effectiveTemperature(temperature)
        val style = effectiveStyle
        val url = effectiveBase.trimEnd('/') + "/chat/completions"
        Log.d(TAG, "stream: url=$url model=$modelId round-start")
        val ctx = mediaContext
        /** 本轮真正执行过的工具名；用于模型工具跑完后正文为空时给一句兜底说明。 */
        val turnToolNames = mutableListOf<String>()
        try {
        if (ctx != null) runCatching { NetworkKeepAliveService.start(ctx) }

        fun post(json: String): okhttp3.Response {
            val request = Request.Builder()
                .url(url)
                .header("Authorization", "Bearer $apiKey")
                .header("Accept", "text/event-stream")
                .post(json.toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()
            val call = client.newCall(request)
            registerCall(call)
            return call.execute()
        }

        val toolHistory = JSONArray()
        // 模型直接返回的原声音频（各协议字段不同：message.audio.data、delta.audio、content 里的 audio 片段）， best-effort 汇总。
        val audioBuf = StringBuilder()
        val audioMeta = JSONObject()
        // 本轮各媒体工具已被调用几次。工具始终留在清单里，允许模型在“只出 1 张”时继续补调，
        // 只用次数上限兜住失控循环，不会一次调用后就把工具藏起来。
        val mediaCalls = java.util.concurrent.ConcurrentHashMap<String, Int>()
        // 浏览器去重：记录本轮已抓过的“目标→结果”，模型对完全相同的 url/query 再次调用时不再重复抓取，
        // 直接回同一结果并要求它据已有内容作答——打断 8B 小模型“思考雷同→反复调用浏览器”的死循环。
        val browserResults = HashMap<String, String>()
        var lastGeneratedImageFile: java.io.File? = null
        var totalInput = 0
        var totalOutput = 0
        var totalTokens = 0

        // MCP: 每次发消息前拉一次工具列表（客户端内有 2 分钟缓存，多轮对话不会重复握手）
        val mcpServers = com.example.myai.data.Store.mcpServers.filter { it.enabled && it.url.isNotBlank() }
        val mcpBundle = if (mcpServers.isNotEmpty()) {
            onStatus("正在获取 MCP 工具列表…")
            McpClient.buildToolsBundle(mcpServers, mediaContext)
        } else null
        val mcpTools = mcpBundle?.tools ?: JSONArray()
        val mcpRouting: Map<String, McpClient.Route> =
            mcpBundle?.routing ?: emptyMap<String, McpClient.Route>()
        if (mcpBundle != null && mcpBundle.errors.isNotEmpty()) {
            // 失败必须让用户看见：以前是静默跳过，用户以为填错了地址也查不出来。
            onStatus("MCP 连接失败：" + mcpBundle.errors.joinToString("；") { "${it.serverName} ${it.message}" })
        }

        val subSystemPrompt = "你是主助手派出的子助手，独立、聚焦地完成交给你的单个任务。你看不到原始对话，请仅依据提供的背景与指令工作。可用工具以本轮工具清单为准：需要联网或实时信息用浏览器，需要数学计算用计算器；清单里 mcp_ 开头的是已配置的 MCP 服务器工具，需要时也可调用。子助手没有图片、视频、音频生成能力，不要尝试调用生成类工具。完成后用简洁、自包含的中文给出结果（只给结论与关键依据，不要复述任务，也不要加无关前言）。不要反问用户——若信息不足，给出基于可得信息的最合理结果并简要说明假设。"

        // 子助手：在主对话的工具循环里嵌套独立子对话。深度/并发/任务数/是否可选模型均由配置驱动；
        // 默认（深度1、并发1、不允许选模型）保持原顺序、单层行为。媒体工具对子助手关闭避免意外计费。
        suspend fun runSubagents(arguments: String): String = try {
            coroutineContext.ensureActive()
            require(arguments.length <= Store.config.toolArgsMaxChars.coerceIn(8_192, 20_000_000)) { "参数过长" }
            val maxTasks = Store.config.subagentMaxTasks.coerceIn(1, 16)
            val concurrency = Store.config.subagentConcurrency.coerceIn(1, 8)
            val maxDepth = Store.config.subagentMaxDepth.coerceIn(1, 3)
            val allowModelChoice = Store.config.subagentAllowModelChoice
            val childAllowSubagent = (subagentDepth + 1) < maxDepth
            val tasks = JSONObject(arguments).optJSONArray("tasks") ?: JSONArray()
            require(tasks.length() in 1..maxTasks) { "tasks 需为 1~$maxTasks 个子任务" }

            suspend fun runOne(i: Int): JSONObject {
                val tOpt = runCatching { tasks.getJSONObject(i) }.getOrNull()
                if (tOpt == null) {
                    return subagentResult("", "error", "invalid_task", "子任务参数不是对象", "")
                }
                val instruction = tOpt.optString("instruction").trim()
                if (instruction.isBlank()) {
                    return subagentResult("", "error", "invalid_instruction", "每个子任务需要 instruction", "")
                }
                val context = tOpt.optString("context").trim()
                val body = if (context.isNotEmpty()) "$context\n\n$instruction" else instruction
                var cBase = baseUrl; var cKey = apiKey; var cModel = modelId
                var cReason = wire; var cMaxTok = maxTokens; var cTemp = temp; var cStyle = style
                var cPres = presencePenalty; var cFreq = frequencyPenalty
                // 子助手也必须尊重目标模型的「支持工具调用」开关：指定了别的模型就用它的，
                // 没指定或没匹配到则沿用当前主模型本轮的值。
                var cSupportsTools = supportsTools
                if (allowModelChoice) {
                    val want = tOpt.optString("model").trim()
                    if (want.isNotEmpty()) {
                        Store.models.firstOrNull {
                            it.displayName.equals(want, true) || it.modelId.equals(want, true)
                        }?.let { m ->
                            cBase = m.baseUrl; cKey = m.apiKey; cModel = m.modelId
                            cReason = effortOverride(m.reasoningEffort); cMaxTok = m.outputLimit; cTemp = effectiveTemperature(m.temperature)
                            cStyle = m.reasoningStyle
                            cPres = m.presencePenalty; cFreq = m.frequencyPenalty
                            cSupportsTools = m.supportsTools
                        }
                    }
                }

                val sb = StringBuilder()
                var status = "success"
                var errorType = ""
                var errorMessage = ""
                var resultText = ""
                var finished = false

                repeat(2) { attempt ->
                    if (finished) return@repeat
                    sb.setLength(0)
                    try {
                        val completed = withTimeoutOrNull(SUBAGENT_TIMEOUT_MS) {
                            stream(
                                baseUrl = cBase, apiKey = cKey, modelId = cModel,
                                window = listOf(SessionMessage(MsgRole.User, body)),
                                systemPrompt = subSystemPrompt, reasoningWire = cReason, reasoningStyle = cStyle,
                                maxTokens = cMaxTok, proxyUrl = proxyUrl, registerCall = registerCall,
                                onStatus = { onStatus("子助手 ${i + 1}/${tasks.length()}：$it") },
                                onReasoning = {}, onContent = { synchronized(sb) { sb.append(it) } },
                                onUsage = {}, temperature = cTemp,
                                presencePenalty = cPres, frequencyPenalty = cFreq,
                                mediaContext = null, mediaModel = mediaModel, allowSteer = false,
                                allowSubagent = childAllowSubagent, subagentDepth = subagentDepth + 1,
                                supportsTools = cSupportsTools
                            )
                        }
                        if (completed == null) throw IllegalStateException("子任务执行超时")
                        resultText = synchronized(sb) { sb.toString().trim() }
                        if (resultText.isBlank()) {
                            status = "empty"
                            errorType = "empty_result"
                            errorMessage = "子助手未返回有效内容"
                        } else {
                            status = "success"
                            errorType = ""
                            errorMessage = ""
                        }
                        finished = true
                    } catch (ce: kotlinx.coroutines.CancellationException) {
                        coroutineContext.ensureActive()
                        throw ce
                    } catch (e: Exception) {
                        val classified = classifySubagentError(e)
                        status = "error"
                        errorType = classified.first
                        errorMessage = classified.second
                        if (!transientSubagentError(errorType) || attempt == 1) {
                            finished = true
                        } else {
                            delay(800L * (attempt + 1))
                        }
                    }
                }
                return subagentResult(instruction, status, errorType, errorMessage, resultText)
            }

            val results = arrayOfNulls<JSONObject>(tasks.length())
            if (concurrency <= 1) {
                for (i in 0 until tasks.length()) {
                    coroutineContext.ensureActive()
                    results[i] = runOne(i)
                }
            } else {
                val sem = Semaphore(concurrency)
                coroutineScope {
                    val jobs = (0 until tasks.length()).map { i ->
                        launch {
                            sem.withPermit {
                                coroutineContext.ensureActive()
                                results[i] = runOne(i)
                            }
                        }
                    }
                    jobs.forEach { it.join() }
                }
            }
            val out = JSONArray()
            for (i in 0 until tasks.length())
                out.put(results[i] ?: JSONObject().put("instruction", "").put("result", "（无结果）"))
            JSONObject().put("subagents", out).toString()
        } catch (e: Exception) {
            JSONObject()
                .put("status", "error")
                .put("error_type", "batch_error")
                .put("error", e.message ?: "子任务执行失败")
                .toString()
        }

        for (round in 0..8) {
        coroutineContext.ensureActive()
        // 新一轮开始：前一阶段的产出到此为止，重连时最多回退到这里，不误删已完成的轮次
        runCatching { onRoundStart() }
        // 插话（下一步注入）：本轮已有工具结果时，把排队的「插话」文本作为 user 消息追加到对话末尾，
        // 让模型在下一步读到。纯文回复（round 0 即结束）不触发此处，未注入的插话由界面层在本轮结束后按队列发送。
        if (allowSteer && round >= 1) {
            runCatching { drainSteer() }.getOrDefault(emptyList()).forEach { txt ->
                if (txt.isNotBlank()) toolHistory.put(JSONObject().put("role", "user").put("content", txt))
            }
        }
        var lastBodyTokens = 0
        fun tryPost(rw: String, inc: Boolean, nt: Boolean = forceNoThink, strip: Boolean = false): okhttp3.Response {
            coroutineContext.ensureActive()
            val root = JSONObject(buildRequestJson(modelId, window, systemPrompt, rw, maxTokens, temp, nt, inc, style,
                presencePenalty = presencePenalty, frequencyPenalty = frequencyPenalty, stripAll = strip))
            // 主模型标记为可输出音频时，按 OpenAI 兼容写法请求音频模态；格式/音色由模型配置控制。
            primaryMediaModel?.let { m ->
                if (m.audioOutput) {
                    root.put("modalities", JSONArray().put("text").put("audio"))
                    root.put("audio", JSONObject()
                        .put("voice", m.audioVoice.ifBlank { "alloy" })
                        .put("format", m.audioFormat.ifBlank { "wav" }))
                }
            }
            val messages = root.getJSONArray("messages")
            for (i in 0 until toolHistory.length()) messages.put(toolHistory.getJSONObject(i))
            val tools = JSONArray()
            if (supportsTools) {
                val builtinTools = Skills.tools()
                for (i in 0 until builtinTools.length()) tools.put(builtinTools.getJSONObject(i))
                if (mediaContext != null) {
                    val mediaTools = Skills.mediaTools(primaryMediaModel, mediaModel)
                    for (i in 0 until mediaTools.length()) tools.put(mediaTools.getJSONObject(i))
                }
                for (i in 0 until mcpTools.length()) tools.put(mcpTools.getJSONObject(i))
                if (ctx != null && Skills.isEnabled("synthesize_speech")) tools.put(ttsToolDef())
                if (allowSubagent && Skills.isEnabled("subagent")) tools.put(
                    Skills.subagentTool(Store.config.subagentAllowModelChoice, Store.config.subagentMaxTasks.coerceIn(1, 16))
                )
            }
            if (tools.length() > 0) {
                root.put("tools", tools)
                if (round == 8) root.put("tool_choice", "none")
            }
            // 把这次真正下发的工具清单存档：统计面板直接用它，不再自己重拉一遍 MCP
            lastToolsJson = if (tools.length() > 0) tools.toString() else ""
            lastToolsCount = tools.length()
            // 请求体就是真正发出去的字节，直接按它估 token：工具结果、工具定义、系统提示全在里头。
            // 图片是 base64 内联的，要单独折算，不能当文本数。
            val body = root.toString()
            lastBodyTokens = com.example.myai.util.Tokens.estimateRequestBody(body)
            return post(body)
        }
        val calls = sortedMapOf<Int, JSONObject>()
        val reply = StringBuilder()
        val thoughts = StringBuilder()
        var roundUsage: Usage? = null
        var finishReason = ""
        var completed = false
        var streamAttempt = 0
        while (true) {
        streamAttempt++
        var resp = tryPost(wire, true)
        if (!resp.isSuccessful) {
            var code = resp.code
            var body = runCatching { resp.body?.string() ?: "" }.getOrDefault("")
            resp.close()
            Log.w(TAG, "stream: HTTP $code url=$url body=${body.take(500)}")
            if (isParamErr(code, body)) {
                val fallbacks = buildList {
                    if (wire.isNotEmpty()) { add(Triple("", true, forceNoThink)); add(Triple("", false, forceNoThink)) }
                    add(Triple(wire, false, forceNoThink))
                    // 选了「关闭思考」时端点可能反而不认 enable_thinking=false，退一步不带该参数再试
                    if (forceNoThink) add(Triple("", true, false))
                }.distinct()
                var ok = false
                for ((rw, inc, nt) in fallbacks) {
                    if (rw.isEmpty() && wire.isNotEmpty()) onStatus("当前模型不支持思考参数，已自动去掉后重试…")
                    resp = tryPost(rw, inc, nt)
                    if (resp.isSuccessful) { ok = true; break }
                    code = resp.code
                    body = runCatching { resp.body?.string() ?: "" }.getOrDefault("")
                    resp.close()
                }
                // 最后一招：连 enable_thinking=false 都不发，等于临时退到「一个都不发（严格中转站用）」那一档
                if (!ok) {
                    onStatus("当前模型连思考开关都不认，已改成一个思考参数都不发…")
                    resp = tryPost("", false, forceNoThink, strip = true)
                    if (resp.isSuccessful) ok = true
                    else {
                        code = resp.code
                        body = runCatching { resp.body?.string() ?: "" }.getOrDefault("")
                        resp.close()
                    }
                }
                if (!ok) throw ApiException(code, body)
            } else {
                throw ApiException(code, body)
            }
        }
        // 请求已被接受：把这一轮请求体的估算报给界面（每轮一次，重试不重复报）
        runCatching { onPromptTokens(lastBodyTokens) }

        try {
        resp.use { response ->
            val source = response.body?.source() ?: return@use
            while (true) {
                coroutineContext.ensureActive()
                val line = source.readUtf8Line() ?: break
                if (!line.startsWith("data:")) continue
                val payload = line.substring(5).trim()
                if (payload.isEmpty()) continue
                if (payload == "[DONE]") { completed = true; break }

                val node = runCatching { JSONObject(payload) }.getOrNull() ?: continue

                node.optJSONObject("usage")?.let { usage ->
                    roundUsage = Usage(usage.optInt("prompt_tokens"), usage.optInt("completion_tokens"), usage.optInt("total_tokens"))
                }

                val choices = node.optJSONArray("choices") ?: continue
                if (choices.length() == 0) continue
                val choice = choices.optJSONObject(0) ?: continue
                if (!choice.isNull("finish_reason")) finishReason = choice.optString("finish_reason")
                collectAudio(node, audioBuf, audioMeta)
                val delta = choice.optJSONObject("delta") ?: continue
                delta.optJSONArray("tool_calls")?.let { fragments ->
                    for (i in 0 until fragments.length()) {
                        val fragment = fragments.getJSONObject(i)
                        val index = fragment.getInt("index")
                        require(index in 0 until Store.config.agentToolCallsPerStep.coerceIn(1, 64)) { "工具调用数量过多（已达每步上限）" }
                        val call = calls.getOrPut(index) {
                            JSONObject().put("id", "").put("type", "function")
                                .put("function", JSONObject().put("name", "").put("arguments", ""))
                        }
                        if (!fragment.isNull("id")) call.put("id", call.getString("id") + fragment.getString("id"))
                        fragment.optJSONObject("function")?.let { fn ->
                            val target = call.getJSONObject("function")
                            for (key in listOf("name", "arguments")) {
                                if (!fn.isNull(key)) {
                                    val piece = fn.getString(key)
                                    val value = target.getString(key) + piece
                                    val cap = Store.config.toolArgsMaxChars.coerceIn(8_192, 20_000_000)
                                    require(value.length <= cap) {
                                        "工具调用参数过长（${value.length} 字符，上限 $cap）。改大文件请用 artifact_edit 按行改，或把内容拆成几次；要放宽可在设置→高级设置里调「工具参数上限」。"
                                    }
                                    target.put(key, value)
                                    // 工具名与参数 JSON 都是模型实打实生成的 token，漏了它预估输出会偏低
                                    if (piece.isNotEmpty()) runCatching { onToolArgs(piece) }
                                }
                            }
                        }
                    }
                }

                // 注意：本地/部分服务端首个 chunk 常为 {"role":"assistant","content":null}，
                // org.json 的 optString 会把 JSON null 读成字符串 "null"，须先用 isNull 判掉，
                // 否则正文/思考开头会被拼进多余的 "null"。
                val rc = if (delta.isNull("reasoning_content")) "" else delta.optString("reasoning_content")
                if (rc.isNotEmpty()) { thoughts.append(rc); onReasoning(rc) }

                val c = if (delta.isNull("content")) "" else delta.optString("content")
                if (c.isNotEmpty()) { reply.append(c); onContent(c) }
            }
        }
        } catch (e: java.io.IOException) {
            if (!coroutineContext.isActive) throw e
            Log.w(TAG, "stream: IOException, will retry: ${e.message}")
        }

        // 模型直接输出的原声音频：落盘后以音频卡片交给界面，进同一个播放器。
        if (audioBuf.isNotBlank() && mediaContext != null) {
            val f = saveAudioBase64(mediaContext, audioBuf.toString(), audioMeta)
            if (f != null) {
                val ext = f.extension.lowercase()
                val att = com.example.myai.data.Attachment(
                    fileName = f.name, size = f.length(), isAudio = true,
                    mediaType = if (ext == "mp3") "audio/mpeg" else "audio/wav",
                    sourcePath = f.absolutePath
                )
                onToolEvent(com.example.myai.data.ResponseBlock(
                    kind = "media", name = "模型音频", status = "completed", media = att
                ))
            }
            audioBuf.setLength(0)
        }

        if (completed || finishReason.isNotEmpty() || streamAttempt > 2) {
            if (!completed && finishReason.isEmpty() && streamAttempt > 2) {
                throw java.io.IOException("连接多次中断，请检查网络后重试")
            }
            break
        }
        Log.w(TAG, "stream: disconnected prematurely, retry $streamAttempt/2")
        onStatus("连接中断，正在重连 (${streamAttempt}/2)…")
        onReset()
        reply.clear()
        thoughts.clear()
        calls.clear()
        kotlinx.coroutines.delay(2000L * streamAttempt)
        }
        roundUsage?.let {
            totalInput += it.input
            totalOutput += it.output
            totalTokens += it.total
            onUsage(Usage(totalInput, totalOutput, totalTokens))
        }
        if (calls.isEmpty()) {
            // 有些小模型不发 tool_calls 字段，而是把整段调用写进思考/正文里，形如
            // <tool_call>{"name":"text_to_image","arguments":{...}}</tool_call>。
            // 这种“文字模拟的工具调用”一律不执行（执行了容易和下一轮正常调用重复，白扣配额、多出图），
            // 而是回一条纠正提示，让模型改走工具调用通道重新发起。
            val leaked = leakedToolCalls(thoughts.toString().ifBlank { reply.toString() }, lastToolsJson)
            if (leaked != null && round < 8) {
                val leakedName = leaked.getJSONObject("function").getString("name")
                Log.w(TAG, "stream: 工具调用被写进思考/正文（$leakedName），不执行，提示模型改用工具调用通道")
                // 界面上的那段假 JSON 不该留给用户看，清掉后重新生成。
                runCatching { onReset() }
                reply.clear()
                thoughts.clear()
                toolHistory.put(JSONObject().put("role", "user").put("content",
                    "别把工具调用写在思考或正文里。你刚才写的 <tool_call> 属于文字模拟，不会被系统执行。" +
                        "请直接通过工具调用通道发起调用（tool_calls），参数按工具定义填写；不要在思考里贴 JSON。"))
                continue
            }
            // 工具已跑完但正文为空时补一句真实说明，避免界面出现空气泡。
            if (reply.isBlank() && turnToolNames.isNotEmpty()) {
                val text = fallbackReplyForTools(turnToolNames)
                reply.append(text)
                onContent(text)
            }
            return@withContext
        }
        require(completed || finishReason == "tool_calls") { "工具调用流未完成，未执行" }
        require(finishReason != "length") { "工具调用被截断，未执行" }
        require(round < 8) { "技能调用次数已达上限，请重新提问" }
        val ids = calls.values.map { it.getString("id") }
        require(ids.all { it.isNotBlank() } && ids.distinct().size == ids.size) { "工具调用标识无效" }
        // 个别模型会把参数漏在正文的 <parameter=...> 标签里、arguments JSON 反而不全；这里兜底补回去。
        calls.values.forEach { repairLeakedArgs(it, reply.toString()) }
        val cleanedReply = cleanLeakedToolTags(reply.toString())
        val assistant = JSONObject().put("role", "assistant")
            .put("content", cleanedReply.ifEmpty { null } ?: JSONObject.NULL)
            .put("tool_calls", JSONArray(calls.values.toList()))
        if (thoughts.isNotEmpty()) assistant.put("reasoning_content", thoughts.toString())
        toolHistory.put(assistant)
        val toolCtx = ToolExecCtx(
            onStatus = onStatus, onToolEvent = onToolEvent,
            toolEventLock = java.util.concurrent.locks.ReentrantLock(),
            primaryMediaModel = primaryMediaModel, mediaModel = mediaModel,
            mediaContext = mediaContext, mediaCalls = mediaCalls,
            proxyUrl = proxyUrl, registerCall = registerCall,
            mcpRouting = mcpRouting, browserResults = browserResults,
            runSubagents = { s -> runSubagents(s) },
            runAskModel2 = { s -> askModel2(s, mediaModel, proxyUrl, registerCall, onStatus) },
            turnImages = (window.lastOrNull { it.role == MsgRole.User }?.attachments ?: emptyList())
                .filter { it.isImage && it.sourcePath != null }
                .toList(),
            generatedImages = window.flatMap { msg ->
                msg.blocks.flatMap { listOfNotNull(it.media) + it.mediaExtras }
            }.filter { it.isImage && !it.sourcePath.isNullOrBlank() }
        )
        // 安全子集并行：仅互不干扰的工具并发；设备/屏幕类与依赖本轮刚生成图的图生视频保持串行。

        val callList = calls.values.toList()
        val results = arrayOfNulls<String>(callList.size)
        val maxConc = Store.config.agentToolConcurrency.coerceIn(1, 8)
        val parIdx = callList.indices.filter { isParallelSafe(callList[it]) }
        val serIdx = callList.indices.filter { !isParallelSafe(callList[it]) }
        if (parIdx.isNotEmpty()) {
            val sem = Semaphore(maxConc)
            coroutineScope {
                for (i in parIdx) launch { sem.withPermit { results[i] = execTool(toolCtx, callList[i], round) } }
            }
        }
        for (i in serIdx) {
            coroutineContext.ensureActive()
            results[i] = execTool(toolCtx, callList[i], round)
        }
        for (i in callList.indices) {
            runCatching { turnToolNames += callList[i].getJSONObject("function").getString("name") }
        }
        for (i in callList.indices) {
            val result = results[i] ?: ""
            // 路线A（承载位=工具结果）：开关开启且有上一步思考时，把思考附在首条工具结果前，
            // 让只认正文的接口读到并接着想；放 tool 消息而非 assistant 正文，避免模型把它当自己的话复述出来。
            val content = if (i == 0 && Store.config.agentPreserveThinking && thoughts.isNotEmpty()) {
                val raw = thoughts.toString()
                val leaked = ChatMlLeakRegex.containsMatchIn(raw)
                Log.d(TAG, "preserveThinking: 注入${raw.length}字 含ChatML控制符=$leaked 预览=${raw.take(240).replace(Regex("[\r\n]+"), "\\n")}")
                // 控制符原样注入会诱导模型在正文里文本模式续写
                val clean = raw.replace(ChatMlLeakRegex, "⊘")
                "【此前思考，仅供你延续推理，请勿在回复里复述】\n$clean\n【工具结果】\n$result"
            } else result
            toolHistory.put(JSONObject().put("role", "tool")
                .put("tool_call_id", callList[i].getString("id")).put("content", content))
        }
        onStatus("技能处理完成，模型继续回答…")
        }
        } finally {
        if (ctx != null) NetworkKeepAliveService.stop(ctx)
        }
    }

    /**
     * 聚合式请求：内部仍走 SSE 流式读取，把 delta.content 累积成完整文本一次性返回
     * （用于模型2接力看图）。相比 stream=false 的非流式，与主对话走同一条已验证的流式路径，
     * 兼容性更好——避免部分服务端不接受非流式、或推理模型在非流式下 content 为空。
     */
    suspend fun complete(
        baseUrl: String,
        apiKey: String,
        modelId: String,
        window: List<SessionMessage>,
        systemPrompt: String,
        maxTokens: Int,
        proxyUrl: String,
        reasoningWire: String = "",
        reasoningStyle: String = "auto",
        onReasoning: (String) -> Unit = {},
        onContent: (String) -> Unit = {},
        temperature: Double = 0.7,
        noThinking: Boolean = false,
        presencePenalty: Double = 0.0,
        frequencyPenalty: Double = 0.0,
        registerCall: (Call) -> Unit
    ): String = withContext(Dispatchers.IO) {
        // 与 stream() 保持一致：本地模型先拉起内置 llama-server，避免 complete 直接请求 local:// 失败。
        var effectiveBase = baseUrl.trim()
        var effectiveWire = reasoningWire
        var effectiveStyle = reasoningStyle
        if (effectiveBase.startsWith("local://")) {
            val cfg = LocalChat.findLocalModel(modelId)
                ?: throw ApiException(0, "本地模型不存在或已被删除")
            val effort = if (noThinking || forceNoThinkingByTemp()) "" else effortOverride(reasoningWire)
            effectiveBase = LocalServer.ensure(cfg, effort)
            effectiveWire = effort
            effectiveStyle = "llama_server"
        }

        val client = buildClient(proxyUrl)
        val url = effectiveBase.trimEnd('/') + "/chat/completions"
        Log.d(TAG, "complete: url=$url model=$modelId")

        fun post(json: String): okhttp3.Response {
            val request = Request.Builder()
                .url(url)
                .header("Authorization", "Bearer $apiKey")
                .header("Accept", "text/event-stream")
                .post(json.toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()
            val call = client.newCall(request)
            registerCall(call)
            return call.execute()
        }

        // 与 stream() 一致：部分模型不支持思考参数，报“参数不支持/未知字段”等 400 时去掉后重试一次。
        // 「临时设置」的思考档位在这里同样生效，但只覆盖调用方主动要了档位的场景（传空串的内部调用不动）。
        // 调用方明确要求“不思考”（如不思考 AI 搜题）时，档位一律置空，避免被临时设置又顶回思考模式。
        val hardOff = forceNoThinkingByTemp()
        // 调用方要求“不思考”和「临时设置→关闭思考」走同一条路：档位置空，再由写法决定关闭字段。
        val ntC = hardOff || noThinking
        val wireC = when {
            ntC -> ""
            effectiveStyle == "llama_server" -> llamaServerWire(effectiveWire)   // 本地只分开关：临时设置双向优先，见 llamaServerWire
            else -> effortOverride(effectiveWire)
        }
        var resp = post(
            buildRequestJson(
                modelId, window, systemPrompt, wireC, maxTokens, temperature, ntC,
                reasoningStyle = effectiveStyle,
                presencePenalty = presencePenalty, frequencyPenalty = frequencyPenalty
            )
        )
        if (!resp.isSuccessful) {
            var code = resp.code
            var body = runCatching { resp.body?.string() ?: "" }.getOrDefault("")
            resp.close()
            if (code == 400 && (wireC.isNotEmpty() || ntC) && isParamErr(code, body)
            ) {
                // 兜底：档位、强制关思考、历史里的 reasoning_content 全部剥掉（reasoningStyle="silent"），
                // 给严格校验的中转站最大通过率。注意不能用 "none"——那是旧值，现在等于「兼容写法 + 回传草稿」。
                resp = post(buildRequestJson(modelId, window, systemPrompt, "", maxTokens, temperature, false,
                    reasoningStyle = "silent", presencePenalty = presencePenalty, frequencyPenalty = frequencyPenalty))
                if (!resp.isSuccessful) {
                    code = resp.code
                    body = runCatching { resp.body?.string() ?: "" }.getOrDefault("")
                    resp.close()
                    throw ApiException(code, body)
                }
            } else {
                throw ApiException(code, body)
            }
        }

        val sb = StringBuilder()
        resp.use { response ->
            val source = response.body?.source() ?: return@use
            while (true) {
                coroutineContext.ensureActive()
                val line = source.readUtf8Line() ?: break
                if (!line.startsWith("data:")) continue
                val payload = line.substring(5).trim()
                if (payload.isEmpty()) continue
                if (payload == "[DONE]") break
                val node = runCatching { JSONObject(payload) }.getOrNull() ?: continue
                val delta = node.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("delta") ?: continue
                val rc = if (delta.isNull("reasoning_content")) "" else delta.optString("reasoning_content")
                if (rc.isNotEmpty()) onReasoning(rc)
                val c = if (delta.isNull("content")) "" else delta.optString("content")
                if (c.isNotEmpty()) {
                    sb.append(c)
                    onContent(c)
                }
            }
        }
        sb.toString().trim()
    }

    // 个别模型把参数漏在正文标签里；把缺失的参数补进工具 arguments。
    private fun repairLeakedArgs(call: JSONObject, reply: String) {
        val fn = call.optJSONObject("function") ?: return
        val raw = fn.optString("arguments", "")
        val args = runCatching { if (raw.isBlank()) JSONObject() else JSONObject(raw) }
            .getOrElse { JSONObject() }
        val paramClose = "<" + "/parameter" + ">"
        val pattern = Regex("<parameter=([^>]+)>\\s*(.*?)\\s*" + Regex.escape(paramClose),
            setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
        for (m in pattern.findAll(reply)) {
            val key = m.groupValues[1].trim()
            val value = m.groupValues[2].trim()
            if (key.isNotBlank() && value.isNotBlank() && !args.has(key)) args.put(key, value)
        }
        fn.put("arguments", args.toString())
    }

    private fun cleanLeakedToolTags(s: String): String {
        val paramClose = "<" + "/parameter" + ">"
        var out = Regex("<parameter=[^>]+>.*?" + Regex.escape(paramClose), RegexOption.DOT_MATCHES_ALL)
            .replace(s, "")
        val slash = "<" + "/"
        val tagPattern = slash + "function[^>]*>|" + slash + "tool[^>]*>|" + slash + "tool_call[^>]*>|" +
            slash + "end_code>|" + slash + "end_function>"
        out = Regex(tagPattern, RegexOption.IGNORE_CASE).replace(out, "")
        return out.trim()
    }

    private fun parseScrambleBlock(v: Any?): Int {
        if (v == null || v == JSONObject.NULL) return 8
        val n = when (v) {
            is Number -> v.toDouble().toInt()
            is String -> Regex("\\d+").find(v)?.value?.toIntOrNull() ?: 0
            else -> 0
        }
        if (n == 0) return 8
        require(n in 1..ImageScramble.MAX_BLOCK) { "分块边长只能是 1~${ImageScramble.MAX_BLOCK} 之间的整数" }
        return n
    }

    /** 种子：缺省返回 null（由调用方随机生成并在结果里告知用户）；负数按 HTML 语义会取到不存在的色值，直接拒绝。 */
    private fun parseScrambleSeed(v: Any?): Long? {
        if (v == null || v == JSONObject.NULL) return null
        val raw = when (v) {
            is Number -> v.toLong()
            is String -> v.trim().toLongOrNull()
            else -> null
        } ?: throw IllegalArgumentException("种子必须是整数")
        require(raw >= 0) { "种子必须是非负整数（负数会让颜色表索引落到不存在的色值上）" }
        return raw % 1_000_000_000L
    }

    /** 边缘策略：keep=保留边缘（缺省，输出尺寸=原图，还原可能有透明小点）；crop=裁掉不整的边缘（还原逐像素一致）。 */
    private fun parseScrambleEdge(v: Any?): Boolean {
        val s = when (v) {
            null, JSONObject.NULL -> return true
            is String -> v.trim().lowercase()
            else -> v.toString().trim().lowercase()
        }
        return when (s) {
            "", "keep", "保留", "保留边缘", "true", "1" -> true
            "crop", "crop_edge", "裁边", "去掉边缘", "裁剪", "false", "0" -> false
            else -> throw IllegalArgumentException("edge 只能填 keep（保留边缘）或 crop（去掉边缘）")
        }
    }

    /** 取本轮要处理的那张图：默认第一张；也接受「第几张」序号、附件文件名、或之前返回的文件名。 */
    private fun resolveScrambleImage(
        ctx: android.content.Context,
        turn: List<com.example.myai.data.Attachment>,
        ref: String
    ): java.io.File? {
        fun of(att: com.example.myai.data.Attachment?): java.io.File? =
            att?.sourcePath?.let { java.io.File(it) }?.takeIf { it.isFile && it.canRead() }

        val r = ref.trim()
        if (r.isEmpty()) return turn.asSequence().mapNotNull { of(it) }.firstOrNull()
        r.toIntOrNull()?.let { idx -> return of(turn.getOrNull(idx - 1)) }
        turn.firstOrNull { it.fileName == r }?.let { att -> of(att)?.let { return it } }
        return ImageScramble.findFile(ctx, r)?.takeIf { it.isFile && it.canRead() }
    }

    /** 浏览器调用去重键：url 优先于 query，附带 engine 与 need_user；目标为空或解析失败返回 null（不去重）。 */
    /** 内置 TTS 工具定义：把文本合成为音频文件，在聊天里以音频卡片返回。 */
    private fun ttsToolDef(): JSONObject = JSONObject().put("type", "function").put(
        "function", JSONObject()
            .put("name", "synthesize_speech")
            .put("description", "把给定文本用手机系统 TTS 合成一段语音，在聊天中以音频卡片返回；用户点击可进入播放器，支持暂停、倍速、进度拖动和下载。只有当用户明确要求朗读、配音、播报、念出来、生成语音时才调用；写代码、做网页或页面、修改文件、解释方案、普通问答、内容总结等场景一律不要调用，也不要因为内容听起来适合朗读就主动合成。")
            .put("parameters", JSONObject().put("type", "object")
                .put("properties", JSONObject()
                    .put("text", JSONObject().put("type", "string").put("description", "要合成语音的口语文本；优先自然语言，不要包含代码、URL、Markdown 符号。")))
                .put("required", JSONArray().put("text")))
    )

    /** 同步等待系统 TTS 把文本写成本地音频文件；引擎不可用或超时则抛异常。 */
    private fun ttsToFile(context: android.content.Context, text: String): java.io.File {
        val dir = java.io.File(context.filesDir, "audio").apply { mkdirs() }
        val out = java.io.File(dir, "tts_${System.currentTimeMillis()}.wav")
        val latch = java.util.concurrent.CountDownLatch(1)
        var error: String? = null
        var engine: android.speech.tts.TextToSpeech? = null
        engine = android.speech.tts.TextToSpeech(context.applicationContext) { status ->
            if (status != android.speech.tts.TextToSpeech.SUCCESS) {
                error = "TTS 引擎初始化失败（可在系统设置里检查文字转语音）"
                latch.countDown()
                return@TextToSpeech
            }
            runCatching { engine?.setLanguage(java.util.Locale.SIMPLIFIED_CHINESE) }
            engine?.setOnUtteranceProgressListener(object : android.speech.tts.UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) = Unit
                override fun onDone(utteranceId: String?) = latch.countDown()
                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    error = "TTS 写入音频失败"
                    latch.countDown()
                }
            })
            val res = engine?.synthesizeToFile(text, null, out, "tts")
            if (res != android.speech.tts.TextToSpeech.SUCCESS) {
                error = "当前 TTS 引擎不支持合成音频文件"
                latch.countDown()
            }
        }
        latch.await(30, java.util.concurrent.TimeUnit.SECONDS)
        runCatching { engine?.shutdown() }
        if (error != null) throw Exception(error)
        if (!out.exists() || out.length() == 0L) throw Exception("音频文件未生成")
        return out
    }

    /** 从流式分块里 best-effort 收集模型直接返回的音频 base64（兼容 message.audio / delta.audio / content audio 片段）。 */
    private fun collectAudio(node: JSONObject, buf: StringBuilder, meta: JSONObject) {
        val choice = node.optJSONArray("choices")?.optJSONObject(0) ?: return
        listOfNotNull(choice.optJSONObject("delta"), choice.optJSONObject("message")).forEach { msg ->
            val audioObj = msg.optJSONObject("audio")
            when {
                audioObj != null -> {
                    val data = audioObj.optString("data").ifBlank { audioObj.optString("audio") }
                    if (data.isNotBlank()) buf.append(data)
                    audioObj.optString("format").takeIf { it.isNotBlank() }?.let { meta.put("format", it) }
                    audioObj.optString("transcript").takeIf { it.isNotBlank() }?.let { meta.put("transcript", it) }
                }
                !msg.isNull("audio") && msg.opt("audio") is String -> buf.append(msg.optString("audio"))
            }
            val content = msg.opt("content")
            if (content is JSONArray) {
                for (i in 0 until content.length()) {
                    val part = content.optJSONObject(i) ?: continue
                    val type = part.optString("type").lowercase()
                    if (type.startsWith("audio")) {
                        val data = part.optString("data").ifBlank { part.optString("audio") }
                        if (data.isNotBlank()) {
                            buf.append(data)
                            val mime = part.optString("mimeType").ifBlank { part.optString("format") }
                            if (mime.isNotBlank()) meta.put("mime", mime)
                        }
                    }
                }
            }
        }
    }

    /** 把模型返回的音频 base64 落到 files/audio；失败返回 null，不阻塞主对话。 */
    private fun saveAudioBase64(ctx: android.content.Context, base64: String, meta: JSONObject): java.io.File? = runCatching {
        val clean = base64.trim().replace("\n", "").replace(" ", "")
        val bytes = Base64.decode(clean, Base64.DEFAULT)
        if (bytes.isEmpty() || bytes.size > 16 * 1024 * 1024) return@runCatching null
        val dir = java.io.File(ctx.filesDir, "audio").apply { mkdirs() }
        val mime = meta.optString("mime").lowercase()
        val fmt = meta.optString("format").lowercase()
        val ext = when {
            mime.contains("mpeg") || fmt == "mp3" -> "mp3"
            mime.contains("mp4") || fmt == "m4a" || fmt == "aac" -> "m4a"
            mime.contains("ogg") || fmt == "ogg" -> "ogg"
            else -> "wav"
        }
        java.io.File(dir, "model_audio_${System.currentTimeMillis()}.$ext").apply { writeBytes(bytes) }
    }.getOrNull()

    private fun browserCallKey(arguments: String): String? = runCatching {
        val a = JSONObject(arguments)
        val t = a.optString("url").ifBlank { a.optString("query") }
        if (t.isBlank()) null else "${t.trim()}|${a.optString("engine")}|${a.optBoolean("need_user")}|${a.optString("links", "keep")}"
    }.getOrNull()

    /** 把上下文窗口序列化为 OpenAI 兼容请求体（含思考开关）。 */
    fun buildRequestJson(
        modelId: String,
        window: List<SessionMessage>,
        systemPrompt: String,
        reasoningWire: String,
        maxTokens: Int = 0,
        temperature: Double = 0.7,
        noThinking: Boolean = false,
        includeUsage: Boolean = false,
        reasoningStyle: String = "auto",
        presencePenalty: Double = 0.0,
        frequencyPenalty: Double = 0.0,
        /** 400 兜底：一个思考参数都不发（见 applyReasoningParams）。 */
        stripAll: Boolean = false
    ): String {
        val root = JSONObject()
            .put("model", modelId)
            .put("stream", true)
        // Kimi K3 的 temperature 固定 1.0，官方明确「请勿显式传入」，带了可能被严格端点拒绝。
        if (reasoningStyle != "kimi") root.put("temperature", temperature)
        // 惩罚类：0＝不干预，直接不发，让模型走自己的默认，免得严格端点不认这两个字段
        if (presencePenalty != 0.0) root.put("presence_penalty", presencePenalty)
        if (frequencyPenalty != 0.0) root.put("frequency_penalty", frequencyPenalty)
        if (maxTokens > 0) root.put("max_tokens", maxTokens)
        if (includeUsage) root.put("stream_options", JSONObject().put("include_usage", true))

        val msgs = JSONArray()
        if (systemPrompt.isNotBlank()) {
            msgs.put(JSONObject().put("role", "system").put("content", systemPrompt))
        }

        // 仅“最新一条用户消息”携带图片：历史图片不再每轮重发（避免 base64 反复计费）
        var lastUserIdx = -1
        for (i in window.indices) if (window[i].role == MsgRole.User) lastUserIdx = i
        val style = resolveStyle(reasoningStyle)

        for (i in window.indices) {
            val e = window[i]
            if (e.role == MsgRole.User) {
                msgs.put(JSONObject().put("role", "user").put("content", buildUserContent(e, i == lastUserIdx, style)))
            } else {
                val node = JSONObject().put("role", "assistant").put("content", e.text)
                // 这些家族（尤其 DeepSeek 带 tools、Kimi 的保留式思考）要求把历史轮的思考一起回传，
                // 否则报 400 或明显变笨；不回传时服务端会自行忽略该字段，所以这里不区分本轮是否开了技能。
                if (echoesReasoning(style) && e.reasoning.isNotBlank()) node.put("reasoning_content", e.reasoning)
                msgs.put(node)
            }
        }
        root.put("messages", msgs)

        applyReasoningParams(root, reasoningWire, noThinking, reasoningStyle, stripAll)
        return root.toString()
    }

    /** 用户消息内容：纯文本用字符串；含图片/视频用多模态数组。DashScope 视频用 {"type":"video","video":[帧URL]} 格式。
     *  终端 ask 带附件也走这里，免得两边组出来的 body 不一致。 */
    internal fun buildUserContent(e: SessionMessage, includeImages: Boolean, videoStyle: String = "auto"): Any {
        val images = if (includeImages) {
            e.attachments.filter { it.isImage }.filter { !it.base64.isNullOrEmpty() } +
                e.attachments.filter { !it.isImage && it.mediaType?.startsWith("video/") != true }
                    .flatMap { it.pageImages + it.inlineImages }.filter { !it.base64.isNullOrEmpty() }
        } else emptyList()
        val videoAttachments = if (includeImages) {
            e.attachments.filter { it.mediaType?.startsWith("video/") == true }
        } else emptyList()
        // 音频同样只在最新一条用户消息里发一次：base64 很占体积，历史轮重发既慢又贵
        val audioAttachments = if (includeImages) {
            e.attachments.filter { it.isAudio && (!it.base64.isNullOrEmpty() || it.sourcePath != null) }
        } else emptyList()
        if (images.isEmpty() && videoAttachments.isEmpty() && audioAttachments.isEmpty()) return e.text

        val arr = JSONArray()
        if (e.text.isNotEmpty()) {
            arr.put(JSONObject().put("type", "text").put("text", e.text))
        }
        for (video in videoAttachments) {
            arr.put(JSONObject().put("type", "text").put("text", "视频：${video.fileName}"))
            if (video.pageImages.isEmpty()) {
                arr.put(nativeVideoPart(video, videoStyle))
            } else if (videoStyle == "qwen" || videoStyle == "minimax") {
                val frameUrls = JSONArray()
                for (frame in video.pageImages) {
                    if (!frame.base64.isNullOrEmpty()) {
                        frameUrls.put("data:${frame.mediaType ?: "image/jpeg"};base64,${frame.base64}")
                    }
                }
                arr.put(JSONObject().put("type", "video").put("video", frameUrls))
            } else {
                for (frame in video.pageImages) {
                    if (!frame.base64.isNullOrEmpty()) {
                        arr.put(
                            JSONObject()
                                .put("type", "image_url")
                                .put(
                                    "image_url",
                                    JSONObject().put("url", "data:${frame.mediaType ?: "image/jpeg"};base64,${frame.base64}")
                                )
                        )
                    }
                }
            }
        }
        for (a in images) {
            arr.put(JSONObject().put("type", "text").put("text", "图片：${a.fileName}"))
            arr.put(
                JSONObject()
                    .put("type", "image_url")
                    .put(
                        "image_url",
                        JSONObject().put("url", "data:${a.mediaType ?: "image/jpeg"};base64,${a.base64}")
                    )
            )
        }
        // 音频输入：OpenAI 兼容写法是 {"type":"input_audio","input_audio":{"data":base64,"format":"wav|mp3"}}
        for (a in audioAttachments) {
            val data = audioBase64(a) ?: continue
            arr.put(JSONObject().put("type", "text").put("text", "音频：${a.fileName}"))
            arr.put(
                JSONObject()
                    .put("type", "input_audio")
                    .put(
                        "input_audio",
                        JSONObject()
                            .put("data", data)
                            .put("format", if (a.mediaType?.contains("mpeg") == true) "mp3" else "wav")
                    )
            )
        }
        return arr
    }

    /** 音频 base64：会话里只存路径，这里按需从文件重新编码，避免会话 JSON 被几 MB 的 base64 撑大。 */
    private fun audioBase64(a: com.example.myai.data.Attachment): String? {
        a.base64?.takeIf { it.isNotEmpty() }?.let { return it }
        val path = a.sourcePath ?: return null
        return runCatching {
            android.util.Base64.encodeToString(
                java.io.File(path).readBytes(), android.util.Base64.NO_WRAP
            )
        }.getOrNull()
    }

    /**
     * 原生视频内容块：视频字段跟随模型配置里的厂商写法。OpenAI 兼容端点统一用 video_url；
     * Qwen 系默认 2fps，MiniMax 走 DashScope 兼容协议时默认 1fps；其它写法先不带 fps。
     */
    private fun nativeVideoPart(video: com.example.myai.data.Attachment, videoStyle: String): JSONObject {
        val path = video.sourcePath ?: throw IllegalStateException("原生视频缺少本地文件路径")
        val bytes = java.io.File(path).readBytes()
        val mime = video.mediaType?.takeIf { it.isNotBlank() } ?: "video/mp4"
        val dataUrl = "data:$mime;base64,${android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)}"
        val node = JSONObject()
            .put("type", "video_url")
            .put("video_url", JSONObject().put("url", dataUrl))
        when (videoStyle) {
            "qwen" -> node.put("fps", 2.0)
            "minimax" -> node.put("fps", 1.0)
            else -> Unit
        }
        return node
    }

    /**
     * 「临时设置」页的思考强度优先于模型配置：空=沿用调用方给的档位；`off`=强制关思考；
     * 其它值（含用户手输的自定义档）直接作为下发档位。
     * 作用于 stream（对话主链路，含子代理与自动操作），以及 complete 中**主动传了档位**的调用
     * （联网检索词提炼、压缩摘要）；内部刻意传空串关思考的轻量调用（标题、压缩网页、看图）不受影响。
     */
    private fun effortOverride(wire: String): String {
        val o = com.example.myai.data.Store.config.tempReasoning
        return when {
            o.isEmpty() -> wire
            o == "off" -> ""
            else -> o
        }
    }

    /** 强制关思考时 Qwen 系要显式下发 enable_thinking=false；只传空串等于不表态，会退回服务端默认（多为开）。 */
    private fun forceNoThinkingByTemp(): Boolean = com.example.myai.data.Store.config.tempReasoning == "off"

    /**
     * 自建 llama-server 专用：它的模板只认开/关（`enable_thinking` 未定义时按开），不吃档位名。
     * 「临时设置」在这条线路上同样优先、而且双向生效：关 → 明确 false；给了任何档位 → 明确 true；
     * 没设置 → 听模型自己的档位。返回值只用来判断"要不要思考"，非空即开。
     */
    private fun llamaServerWire(modelWire: String): String {
        val o = com.example.myai.data.Store.config.tempReasoning
        return when {
            o == "off" -> ""
            o.isNotEmpty() -> "on"
            else -> modelWire
        }
    }

    /**
     * 「临时设置」的温度优先于模型配置：`tempTemperature < 0` 表示不改、沿用调用方给的值。
     * 只用于「按用户模型设置发出去」的调用（对话主链路、子代理、历史压缩、网页压缩、看图接力）；
     * App 内部为固定任务写死的温度（检索词提炼 0.2）不走这里，否则一填高温度那些程序化小调用就会开始跑偏。
     */
    fun effectiveTemperature(modelTemp: Double): Double {
        val t = com.example.myai.data.Store.config.tempTemperature
        return if (t < 0) modelTemp else t
    }

    /**
     * 按「思考参数写法」发送思考参数。各家字段名不同（都仍走 OpenAI 兼容的 chat/completions，接口地址不用换官方原生），
     * 且各家支持的档位集合也不同，所以档位要先折算成那一家认识的取值再发。
     * 默认（`auto`）不猜模型名：照「思考强度」里选的档位原样发 `reasoning_effort`——用户的模型名是随手取的，按名猜等于永远不发。
     */
    private fun applyReasoningParams(
        root: JSONObject,
        reasoningWire: String,
        noThinking: Boolean = false,
        style: String = "auto",
        /** 400 兜底的最后一招：一个思考参数都不发（也含 enable_thinking=false），等于临时退到「一个都不发」那一档。 */
        stripAll: Boolean = false
    ) {
        if (stripAll) return
        val wire = if (style == "thinking_type") "minimax" else style   // 旧值兼容：笼统的 thinking 开关写法按 MiniMax 处理
        val wantThink = reasoningWire.isNotEmpty()
        // 云端写法的关闭字段：OpenAI 兼容与千问都只认顶层 enable_thinking=false。
        // chat_template_kwargs 是自建 llama-server 专用，那条写法在自己的分支里单独发，不在这里蹭。
        fun putNoThinkingSwitch(root: JSONObject) {
            root.put("enable_thinking", false)
        }
        when (resolveStyle(wire)) {
            // 自建 llama-server：模板里的 enable_thinking 变量只从 chat_template_kwargs 里取，
            // 开和关都必须显式下发，否则退回模型默认（Qwen3.5 默认开，关思考会失效）。
            "llama_server" -> {
                root.put("chat_template_kwargs", JSONObject().put("enable_thinking", wantThink))
                root.put("enable_thinking", wantThink)
            }
            // Qwen3：只有开/关两态（enable_thinking），档位名不会真的下发——Qwen 本身不分档
            "qwen" -> {
                if (wantThink) root.put("enable_thinking", true)
                else if (noThinking) putNoThinkingSwitch(root)
            }
            // 默认（OpenAI 兼容那套）：档位原样发，不看模型名；不表态时什么都不发，交给服务端默认。
            // 只有「临时设置→关闭思考」（noThinking）才显式发 enable_thinking=false——这和千问/DeepSeek 两家口径一致，
            // 少一个多余字段，也就不会在严格端点上凭空撞 400。"openai_echo" 与它发同样的字段，
            // 区别只在历史轮的思考要不要一起回传（见 echoesReasoning）。
            "openai", "openai_echo" -> {
                if (wantThink) {
                    root.put("reasoning_effort", reasoningWire)
                    // 光发 reasoning_effort 有些端点不吃：Qwen3 挂上复杂工具清单（比如 ask_user 那种嵌套 schema）后
                    // 会默认把思考关掉，只有显式的 enable_thinking=true 能把它喊醒。认识的端点当开关用，不认识的按未知字段忽略/报错后走 400 兜底。
                    root.put("enable_thinking", true)
                } else if (noThinking) putNoThinkingSwitch(root)
            }
            // DeepSeek：thinking 开关 + reasoning_effort（官方只认 low/high/max，其余按它的映射表折算）。
            // 不表态时什么都不发，交给服务端默认（思考默认开）。
            "deepseek" -> {
                if (wantThink) {
                    root.put("thinking", JSONObject().put("type", "enabled"))
                    root.put("reasoning_effort", threeLevel(reasoningWire))
                } else if (noThinking) {
                    root.put("thinking", JSONObject().put("type", "disabled"))
                }
            }
            // Kimi K3：不支持 thinking 参数，思考始终开，只用顶层 reasoning_effort 调强弱（low/high/max，默认 max）。
            "kimi" -> if (wantThink) root.put("reasoning_effort", threeLevel(reasoningWire))
            // 智谱 GLM：档位多一档（含 medium），关闭思考走 thinking.type=disabled；传它不认的档位会直接报错。
            "glm" -> {
                if (wantThink) root.put("reasoning_effort", fourLevel(reasoningWire))
                else if (noThinking) root.put("thinking", JSONObject().put("type", "disabled"))
            }
            // MiniMax：thinking.type 控开关，M3.1-Flash 的 reasoning_effort 正好与我们这套档名同名，原样带。
            "minimax" -> {
                if (wantThink) {
                    root.put("thinking", JSONObject().put("type", "enabled"))
                    root.put("reasoning_effort", reasoningWire)
                } else if (noThinking) {
                    root.put("thinking", JSONObject().put("type", "disabled"))
                }
            }
            else -> Unit   // "silent"：一个字节都不发（界面上叫「一个都不发」，也是 400 兜底自动退到的那一档）
        }
    }

    /** `auto`（界面叫「默认」）＝不猜模型名，照你在「思考强度」里选的档位原样发 reasoning_effort（OpenAI 兼容那套）。旧的 `none` 已改成「OpenAI 兼容 + 回传思考草稿」。 */
    private fun resolveStyle(style: String): String = when (style) {
        "auto" -> "openai"
        "none" -> "openai_echo"   // 旧值兼容：原「一个都不发」这一档已换成回传草稿
        else -> style
    }

    /** 只有开关 + 三档（low/high/max）的家族：按官方映射表折算，minimal/low→low，medium/high/xhigh→high，max→max。 */
    private fun threeLevel(wire: String): String = when (wire.lowercase()) {
        "minimal", "low" -> "low"
        "max", "ultra" -> "max"
        else -> "high"
    }

    /** 四档（low/medium/high/max）的家族（智谱）：xhigh 归到 max。 */
    private fun fourLevel(wire: String): String = when (wire.lowercase()) {
        "minimal", "low" -> "low"
        "medium" -> "medium"
        "max", "ultra", "xhigh" -> "max"
        else -> "high"
    }

    /** 这些写法下要把历史轮的思考原样回传：四家官方明确要求（带工具调用时不回传会 400 或明显变笨），`openai_echo` 是用户主动选的「兼容写法 + 回传草稿」。 */
    private fun echoesReasoning(style: String) =
        style == "deepseek" || style == "kimi" || style == "glm" || style == "minimax" || style == "openai_echo"

    /** 给 token 预估用：这个模型的历史思考会不会跟着请求发出去（决定要不要把思考算进输入）。 */
    fun echoesReasoningFor(model: com.example.myai.data.ModelConfig): Boolean =
        echoesReasoning(resolveStyle(model.reasoningStyle))

    /** 异常映射：401/404/429/超时 等 → 友好提示（对应 PC 版 HandleApiError）。 */
    fun friendlyError(code: Int, body: String): String {
        var msg = when {
            code == 400 -> "请求无效（400）：请求体可能有误，或某参数不被接口接受。"
            code == 401 -> "鉴权失败（401）：ApiKey 无效或已过期，请核对模型配置中的密钥。"
            code == 403 -> "无访问权限（403）：当前密钥无权访问该模型。"
            code == 404 -> "模型或地址不存在（404）：请核对 ModelId 与 BaseURL。"
            code == 429 -> "触发限流（429）：请求过于频繁或额度不足，请稍后再试。"
            code >= 500 -> "服务端错误（$code）：接口暂时不可用，请稍后重试。"
            else -> "接口返回错误（$code）。"
        }
        if (body.isNotBlank()) {
            msg += "\n" + if (body.length > 200) body.substring(0, 200) else body
        }
        return msg
    }
}

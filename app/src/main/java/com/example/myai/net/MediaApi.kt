package com.example.myai.net

import android.content.Context
import android.graphics.BitmapFactory
import android.util.Base64
import android.util.Log
import android.webkit.MimeTypeMap
import com.example.myai.data.Attachment
import com.example.myai.data.ModelConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext

object MediaApi {
    private const val TAG = "MyAI"
    private const val IMAGE_LIMIT = 25L * 1024 * 1024
    private const val VIDEO_LIMIT = 200L * 1024 * 1024
    private const val JSON_LIMIT = 40L * 1024 * 1024

    private fun isDashScope(base: HttpUrl): Boolean {
        val host = base.host.lowercase(Locale.ROOT)
        return host.contains("maas.aliyuncs.com") || host.contains("dashscope")
    }

    private fun isSiliconFlow(base: HttpUrl): Boolean {
        return base.host.lowercase(Locale.ROOT).contains("siliconflow.cn")
    }

    /**
     * 媒体接口类型：配置里明确选了就用配置，选 auto 才按域名猜（跟改造前的判断逐字一致）。
     * dashscope=百炼原生（content 数组）；siliconflow=硅基流动（image_size/batch_size）；openai=通用兼容。
     */
    private fun resolveMediaStyle(model: ModelConfig, base: HttpUrl): String =
        when (model.mediaApiStyle.trim().lowercase(Locale.ROOT)) {
            "dashscope" -> "dashscope"
            "siliconflow" -> "siliconflow"
            "openai" -> "openai"
            else -> when {
                isDashScope(base) -> "dashscope"
                isSiliconFlow(base) -> "siliconflow"
                else -> "openai"
            }
        }

    /**
     * 图片比例的像素换算：长边基准 1024，边长全部是 64 的整数倍（主流生图模型都认这一档，
     * 太刁钻的尺寸会被服务端 400 拒掉）。没选比例也不会自动选，交给模型默认。
     */
    private val ratioPixels = mapOf(
        "1:1" to (1024 to 1024),
        "4:3" to (1024 to 768),
        "3:4" to (768 to 1024),
        "16:9" to (1024 to 576),
        "9:16" to (576 to 1024),
        "3:2" to (960 to 640),
        "2:3" to (640 to 960),
        "21:9" to (1344 to 576)
    )

    /** 这次要发的尺寸值（统一 "宽x高"）：手填的优先，其次按比例换算；都没有＝null（不发）。 */
    private fun imageSizeValue(model: ModelConfig): String? {
        val manual = model.imageSize.trim().replace('*', 'x').replace('×', 'x')
        if (manual.isNotEmpty()) return manual
        return ratioPixels[model.imageAspectRatio.trim()]?.let { "${it.first}x${it.second}" }
    }

    /**
     * 非百炼接口实际发哪个尺寸字段。auto＝沿用老行为：硅基流动发 image_size，其它一律不发。
     * aspect_ratio 只在真选了比例时才算数，没选比例就退回 size，避免发个空比例被 400。
     */
    private fun sizeFieldOf(model: ModelConfig, style: String, ratio: String): String {
        val configured = model.imageSizeField.trim().lowercase(Locale.ROOT)
        val field = when (configured) {
            "size" -> "size"
            "image_size" -> "image_size"
            "aspect_ratio" -> if (ratio.isNotEmpty()) "aspect_ratio" else "size"
            "none" -> "none"
            else -> if (style == "siliconflow") "image_size" else "none"
        }
        return field
    }

    /** 尺寸被拒（400/422）说明服务端不认这个字段或这个值：可以安全地去掉尺寸重试，请求本身没成功、不会重复计费。 */
    private fun isSizeRejected(e: IOException): Boolean {
        val msg = e.message ?: return false
        return msg.contains("HTTP 400") || msg.contains("HTTP 422")
    }


    private fun imageDataUrl(file: File): String {
        val mime = when (file.extension.lowercase(Locale.ROOT)) {
            "png" -> "image/png"; "webp" -> "image/webp"; "gif" -> "image/gif"
            else -> "image/jpeg"
        }
        return "data:$mime;base64,${Base64.encodeToString(file.readBytes(), Base64.NO_WRAP)}"
    }

    private suspend fun saveImageItem(
        client: OkHttpClient,
        dir: File,
        item: JSONObject,
        ownedFiles: MutableList<File>,
        registerCall: (Call) -> Unit,
        isEnabled: () -> Boolean,
        groupId: String,
        index: Int,
        referenceFileName: String?
    ): Attachment {
        val temp = File.createTempFile("media-", ".part", dir)
        ownedFiles.add(temp)
        val encoded = item.opt("b64_json") as? String
        if (!encoded.isNullOrBlank()) {
            checkEnabled(isEnabled)
            val bytes = try { Base64.decode(encoded, Base64.DEFAULT) }
            catch (e: IllegalArgumentException) { throw IOException("图片 base64 无效", e) }
            if (bytes.size.toLong() > IMAGE_LIMIT) throw IOException("图片超过 25MB 限制")
            temp.outputStream().use { it.write(bytes) }
        } else {
            val dlUrl = (item.opt("url") as? String)?.toHttpUrlOrNull()
                ?: throw IOException("不支持的图片响应：缺少有效 b64_json 或 url")
            downloadFile(client, dlUrl, temp, registerCall, isEnabled)
        }
        checkEnabled(isEnabled)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(temp.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) throw IOException("返回内容不是可解码的图片")
        val mime = bounds.outMimeType?.lowercase(Locale.ROOT)
            ?: throw IOException("无法识别图片 MIME 类型")
        if (!mime.startsWith("image/")) throw IOException("返回内容不是图片")
        val extension = mimeToExtension(mime)
        val target = File(dir, "${UUID.randomUUID()}.$extension")
        ownedFiles.add(target)
        if (!temp.renameTo(target)) throw IOException("无法保存生成图片文件")
        return Attachment(
            fileName = target.name, size = target.length(), isImage = true,
            mediaType = mime, sourcePath = target.absolutePath,
            mediaGroupId = groupId, mediaIndex = index, referenceFileName = referenceFileName
        )
    }

    suspend fun generate(
        context: Context,
        model: ModelConfig,
        kind: String,
        prompt: String,
        proxy: String,
        registerCall: (Call) -> Unit,
        onStatus: (String) -> Unit,
        isEnabled: () -> Boolean,
        inputImage: File? = null,
        count: Int = 1,
        /** 参考图（图生图）。百炼原生一次可以带多张；OpenAI 兼容只有一个 image 字段，多张会直接报错而不是悄悄丢图。 */
        referenceImages: List<File> = emptyList()
    ): List<Attachment> {
        val ownedFiles = mutableListOf<File>()
        var jobId: String? = null
        try {
            return withContext(Dispatchers.IO) {
                checkEnabled(isEnabled)
                require(kind == "image" || kind == "video") { "不支持的媒体类型：$kind" }
                require(prompt.isNotBlank()) { "生成提示词不能为空" }
                val effectiveUrl = if (model.mediaBaseUrl.isNotBlank()) model.mediaBaseUrl else model.baseUrl
                val base = effectiveUrl.trim().toHttpUrlOrNull()
                    ?: throw IOException("媒体接口地址必须是有效的 HTTP(S) 完整 URL")
                Log.d(TAG, "media.generate: kind=$kind model=${model.modelId} url=$base dashScope=${isDashScope(base)}")
                require(base.username.isEmpty() && base.password.isEmpty() &&
                    base.query == null && base.fragment == null) { "BaseURL 不得含用户信息、查询或片段" }
                val client = ChatApi.buildClient(proxy).newBuilder()
                    .retryOnConnectionFailure(false)
                    .followRedirects(false)
                    .followSslRedirects(false)
                    .callTimeout(10, TimeUnit.MINUTES)
                    .build()
                val dir = File(context.filesDir, "generated")
                if (!dir.isDirectory && !dir.mkdirs()) throw IOException("无法创建生成文件目录")
                val style = resolveMediaStyle(model, base)
                val dashScope = style == "dashscope"
                val imageCount = count.coerceIn(1, 4)
                Log.d(TAG, "media.generate: style=$style model=${model.modelId}")

                if (kind == "image") {
                    val refs = referenceImages.filter { it.isFile }
                    if (refs.size > 1 && !dashScope) throw IOException(
                        "这个接口一次只能带一张参考图（请求体只有一个 image 字段），不能同时传 ${refs.size} 张。" +
                            "请一张一张分别修改；要“A 的脸＋B 的衣服”这种融合，得换用支持多参考图的百炼原生接口。"
                    )
                    onStatus(if (refs.isNotEmpty()) "正在提交参考图片修正" else "正在提交图片生成")
                    // 参考图按传入顺序排列：第1张对应提示词里的“参考图1”，顺序不能乱
                    val referenceDataUrls = refs.map { imageDataUrl(it) }
                    val sizeValue = imageSizeValue(model)
                    val ratio = model.imageAspectRatio.trim()
                    val dashScopeSize = sizeValue?.replace('x', '*')     // 百炼只认 1024*1024 这种星号写法
                    val sizeField = sizeFieldOf(model, style, ratio)
                    val sizeSent = if (dashScope) dashScopeSize != null else when (sizeField) {
                        "aspect_ratio" -> ratio.isNotEmpty()
                        "none" -> false
                        else -> sizeValue != null
                    }
                    Log.d(TAG, "media.image: size=$sizeValue field=$sizeField ratio=$ratio sizeSent=$sizeSent")

                    fun imageBody(withSize: Boolean): RequestBody {
                        if (dashScope) {
                            val params = JSONObject().put("prompt_extend", model.imagePromptExtend)
                            if (withSize && dashScopeSize != null) params.put("size", dashScopeSize)
                            val content = JSONArray().put(
                                JSONObject().put("type", "text").put("text", prompt)
                            )
                            if (referenceDataUrls.isNotEmpty()) {
                                referenceDataUrls.forEach { url ->
                                    content.put(JSONObject().put("type", "image_url")
                                        .put("image_url", JSONObject().put("url", url)))
                                }
                            }
                            return JSONObject()
                                .put("model", model.modelId)
                                .put("input", JSONObject().put("messages", JSONArray().put(
                                    JSONObject().put("role", "user").put("content", content))))
                                .put("parameters", params)
                                .toString().toRequestBody("application/json".toMediaType())
                        }
                        val mediaBody = JSONObject().put("model", model.modelId).put("prompt", prompt)
                            .put("n", imageCount)
                        if (style == "siliconflow") mediaBody.put("batch_size", imageCount)
                        if (withSize) when (sizeField) {
                            "size" -> sizeValue?.let { mediaBody.put("size", it) }
                            "image_size" -> sizeValue?.let { mediaBody.put("image_size", it) }
                            "aspect_ratio" -> mediaBody.put("aspect_ratio", ratio)
                        }
                        if (referenceDataUrls.isNotEmpty()) mediaBody.put("image", referenceDataUrls.first())
                        return mediaBody.toString().toRequestBody("application/json".toMediaType())
                    }

                    /** 先按配置带尺寸发；服务端 400/422 不认尺寸字段/尺寸值时，去掉尺寸再发一次（请求没成功，不会重复扣费）。 */
                    suspend fun submitImage(): JSONObject = try {
                        json(client, request(base, model, imageBody(true)), registerCall, isEnabled)
                    } catch (e: IOException) {
                        if (!sizeSent || !isSizeRejected(e)) throw e
                        onStatus("接口不接受这个尺寸字段，改用模型默认尺寸重试")
                        json(client, request(base, model, imageBody(false)), registerCall, isEnabled)
                    }

                    val groupId = UUID.randomUUID().toString().replace("-", "")
                    val referenceName = refs.takeIf { it.isNotEmpty() }?.joinToString(",") { it.name }
                    val images = mutableListOf<Attachment>()
                    if (dashScope) {
                        // 百炼原生一次只回一张：要几张就依次跑几次，凑齐用户要的张数
                        repeat(imageCount) { index ->
                            if (imageCount > 1) onStatus("正在生成第 ${index + 1}/$imageCount 张")
                            val result = submitImage()
                            Log.d(TAG, "media.image: response=${result.toString().take(300)}")
                            val imageUrl = extractDashScopeImageUrl(result)
                                ?: throw IOException("DashScope 图片响应：无法提取图片 URL")
                            onStatus("正在下载图片 ${index + 1}/$imageCount")
                            val item = JSONObject().put("url", imageUrl)
                            images.add(saveImageItem(client, dir, item, ownedFiles, registerCall, isEnabled,
                                groupId, index + 1, referenceName))
                        }
                    } else {
                        val result = submitImage()
                        Log.d(TAG, "media.image: response=${result.toString().take(300)}")
                        val arr = result.optJSONArray("data") ?: result.optJSONArray("images")
                            ?: throw IOException("不支持的图片响应：缺少 data 或 images 数组")
                        if (arr.length() == 0) throw IOException("图片响应为空")
                        (0 until arr.length()).forEach { index ->
                            images.add(saveImageItem(client, dir, arr.getJSONObject(index), ownedFiles,
                                registerCall, isEnabled, groupId, index + 1, referenceName))
                        }
                    }
                    return@withContext images
                }

                val temp = File.createTempFile("media-", ".part", dir)
                ownedFiles.add(temp)
                val mime: String
                val extension: String
                onStatus(if (inputImage != null) "正在提交图生视频" else "正在提交视频生成")
                    if (dashScope) {
                        val input = JSONObject().put("prompt", prompt)
                        if (inputImage != null && inputImage.isFile) {
                            val imgBytes = inputImage.readBytes()
                            val imgMime = when (inputImage.extension.lowercase(Locale.ROOT)) {
                                "png" -> "image/png"; "webp" -> "image/webp"; else -> "image/jpeg"
                            }
                            input.put("img_url", "data:$imgMime;base64,${Base64.encodeToString(imgBytes, Base64.NO_WRAP)}")
                        }
                        val body = JSONObject()
                            .put("model", model.modelId)
                            .put("input", input)
                            .put("parameters", JSONObject()
                                .put("resolution", model.videoResolution)
                                .put("ratio", model.videoRatio)
                                .put("duration", model.videoDuration))
                            .toString().toRequestBody("application/json".toMediaType())
                        val submitResult = json(client, dashScopeAsyncRequest(base, model, body), registerCall, isEnabled)
                        val taskId = submitResult.optJSONObject("output")?.optString("task_id")
                            ?.takeIf { it.isNotBlank() }
                            ?: throw IOException("DashScope 视频响应：缺少 task_id")
                        jobId = taskId
                        Log.d(TAG, "media.video: submitted task_id=$taskId")
                        val pollUrl = base.newBuilder().encodedPath("/api/v1/tasks/$taskId").build()
                        var pollOutput = submitResult.optJSONObject("output")
                            ?: throw IOException("DashScope 任务 $taskId：响应缺少 output")
                        var videoUrl: String? = null
                        withTimeout(10 * 60 * 1000L) {
                            var interval = 3000L
                            while (true) {
                                checkEnabled(isEnabled)
                                val status = pollOutput.optString("task_status")
                                    .takeIf { it.isNotBlank() }
                                    ?: throw IOException("DashScope 任务 $taskId：缺少 task_status")
                                onStatus("视频任务 $taskId：$status")
                                when (status) {
                                    "SUCCEEDED" -> {
                                        videoUrl = extractDashScopeVideoUrl(JSONObject().put("output", pollOutput))
                                            ?: throw IOException("DashScope 任务 $taskId 成功但无视频 URL")
                                        break
                                    }
                                    "FAILED", "CANCELED", "UNKNOWN" -> throw IOException("视频任务 $taskId：$status")
                                    "PENDING", "RUNNING", "PAUSED" -> Unit
                                    else -> throw IOException("视频任务 $taskId：不支持的状态 $status")
                                }
                                delay(interval)
                                interval = (interval + 1000L).coerceAtMost(10000L)
                                pollOutput = json(client, request(pollUrl, model), registerCall, isEnabled)
                                    .optJSONObject("output")
                                    ?: throw IOException("DashScope 轮询响应缺少 output")
                            }
                        }
                        onStatus("视频任务 $taskId：正在下载")
                        downloadFile(client, (videoUrl ?: throw IOException("无视频 URL")).toHttpUrlOrNull()
                            ?: throw IOException("视频 URL 无效"),
                            temp, registerCall, isEnabled)
                    } else {
                        // OpenAI 兼容视频：POST /videos 提交 → 轮询 job → /content 下载 MP4
                        // size 只发档位（480P/720P/1080P）：绝大多数视频接口只认这三档，随便塞像素会被直接拒。
                        // 画幅比例也只有百炼认 ratio 参数，兼容接口没有对应字段，不去硬塞。
                        val videoSize = model.videoResolution.trim().ifBlank { "480P" }
                        val videoBody = MultipartBody.Builder().setType(MultipartBody.FORM)
                            .addFormDataPart("model", model.modelId).addFormDataPart("prompt", prompt)
                            .addFormDataPart("seconds", model.videoDuration.toString())
                            .addFormDataPart("size", videoSize)
                        if (inputImage != null && inputImage.isFile) {
                            val imgMime = when (inputImage.extension.lowercase(Locale.ROOT)) {
                                "png" -> "image/png"; "webp" -> "image/webp"; else -> "image/jpeg"
                            }
                            videoBody.addFormDataPart("input_reference", inputImage.name,
                                inputImage.readBytes().toRequestBody(imgMime.toMediaType()))
                        }
                        Log.d(TAG, "media.video: size=$videoSize resolution=${model.videoResolution}")
                        var result = json(client, request(base, model, videoBody.build()), registerCall, isEnabled)
                        val id = (result.opt("id") as? String)?.takeIf { it.isNotBlank() }
                            ?: throw IOException("不支持的视频响应：缺少 job id")
                        jobId = id
                        if (id == "." || id == "..") throw IOException("不支持的视频 job id")
                        val jobUrl = base.newBuilder()
                            .encodedPath("${base.encodedPath.trimEnd('/')}/$id").build()
                        withTimeout(10 * 60 * 1000L) {
                            var interval = 2000L
                            while (true) {
                                checkEnabled(isEnabled)
                                val status = (result.opt("status") as? String)?.lowercase(Locale.ROOT)
                                    ?: throw IOException("视频任务 $id：响应缺少 status")
                                onStatus("视频任务 $id：$status")
                                when (status) {
                                    "completed" -> break
                                    "failed", "cancelled", "canceled" -> throw IOException("视频任务 $id：$status")
                                    "queued", "in_progress", "pending", "processing" -> Unit
                                    else -> throw IOException("视频任务 $id：不支持的状态 $status")
                                }
                                delay(interval)
                                interval = (interval + 1000L).coerceAtMost(10000L)
                                result = json(client, request(jobUrl, model), registerCall, isEnabled)
                            }
                        }
                        onStatus("视频任务 $id：正在下载")
                        val contentUrl = jobUrl.newBuilder()
                            .encodedPath("${jobUrl.encodedPath.trimEnd('/')}/content").build()
                        useCall(client, request(contentUrl, model), registerCall, isEnabled) { response ->
                            requireSuccess(response)
                            val responseBody = response.body ?: throw IOException("视频内容为空")
                            val type = responseBody.contentType()?.let { "${it.type}/${it.subtype}" }
                            if (type != null && type != "video/mp4" && type != "application/octet-stream") {
                                throw IOException("不支持的视频内容类型：$type（需要 MP4）")
                            }
                            temp.outputStream().use { copyLimited(responseBody, it, VIDEO_LIMIT, isEnabled) }
                        }
                    }
                    val header = ByteArray(12)
                    val count = temp.inputStream().use { it.read(header) }
                    if (count < 12 || String(header, 4, 4, Charsets.US_ASCII) != "ftyp") {
                        throw IOException("视频返回内容不是 MP4 文件")
                    }
                    mime = "video/mp4"
                    extension = "mp4"
                checkEnabled(isEnabled)
                val target = File(dir, "${UUID.randomUUID()}.$extension")
                ownedFiles.add(target)
                if (!temp.renameTo(target)) throw IOException("无法保存生成文件")
                checkEnabled(isEnabled)
                listOf(Attachment(
                    fileName = target.name, size = target.length(), isImage = kind == "image",
                    mediaType = mime, sourcePath = target.absolutePath,
                    mediaGroupId = UUID.randomUUID().toString().replace("-", ""), mediaIndex = 1
                ))
            }
        } catch (e: Exception) {
            ownedFiles.forEach { it.delete() }
            if (e is CancellationException) {
                runCatching { onStatus("已停止本地等待${jobId?.let { "，任务 $it" } ?: ""}；远端任务可能仍继续") }
            }
            throw e
        }
    }

    // ─── DashScope helpers ─────────────────────────────────────────────

    private fun dashScopeAsyncRequest(url: HttpUrl, model: ModelConfig, body: RequestBody): Request =
        Request.Builder().url(url)
            .header("Authorization", "Bearer ${model.apiKey}")
            .header("X-DashScope-Async", "enable")
            .post(object : RequestBody() {
                override fun contentType() = body.contentType()
                override fun contentLength() = body.contentLength()
                override fun isOneShot() = true
                override fun writeTo(sink: okio.BufferedSink) = body.writeTo(sink)
            }).build()

    private fun extractDashScopeImageUrl(json: JSONObject): String? {
        val output = json.optJSONObject("output") ?: return null
        val choices = output.optJSONArray("choices")
        if (choices != null) {
            val img = choices.optJSONObject(0)?.optJSONObject("message")
                ?.optJSONArray("content")?.optJSONObject(0)?.optString("image")
                ?.takeIf { it.isNotBlank() }
            if (img != null) return img
        }
        val results = output.optJSONArray("results")
        if (results != null) {
            return results.optJSONObject(0)?.optString("url")?.takeIf { it.isNotBlank() }
        }
        return null
    }

    private fun extractDashScopeVideoUrl(taskResult: JSONObject): String? {
        val output = taskResult.optJSONObject("output") ?: return null
        val direct = output.optString("video_url").takeIf { it.isNotBlank() }
        if (direct != null) return direct
        val results = output.optJSONArray("results")
        if (results != null) {
            return results.optJSONObject(0)?.optString("url")?.takeIf { it.isNotBlank() }
        }
        return null
    }

    // ─── Shared helpers ────────────────────────────────────────────────

    private fun mimeToExtension(mime: String): String = when (mime) {
        "image/jpeg" -> "jpg"
        "image/png" -> "png"
        "image/webp" -> "webp"
        "image/gif" -> "gif"
        else -> MimeTypeMap.getSingleton().getExtensionFromMimeType(mime)
            ?.takeIf { it.matches(Regex("[a-zA-Z0-9]+")) }
            ?: throw IOException("不支持的图片 MIME 类型：$mime")
    }

    private fun request(url: HttpUrl, model: ModelConfig, body: RequestBody? = null): Request =
        Request.Builder().url(url).header("Authorization", "Bearer ${model.apiKey}")
            .apply {
                if (body != null) post(object : RequestBody() {
                    override fun contentType() = body.contentType()
                    override fun contentLength() = body.contentLength()
                    override fun isOneShot() = true
                    override fun writeTo(sink: okio.BufferedSink) = body.writeTo(sink)
                })
            }.build()

    private suspend fun checkEnabled(isEnabled: () -> Boolean) {
        coroutineContext.ensureActive()
        if (!isEnabled()) throw CancellationException("媒体生成已停用")
    }

    private suspend fun <T> useCall(
        client: OkHttpClient, request: Request, registerCall: (Call) -> Unit,
        isEnabled: () -> Boolean, consume: suspend (Response) -> T
    ): T = coroutineScope {
        checkEnabled(isEnabled)
        val call = client.newCall(request)
        val watcher = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
            try {
                while (true) {
                    delay(200)
                    if (!isEnabled()) { call.cancel(); break }
                }
            } finally { call.cancel() }
        }
        try {
            registerCall(call)
            checkEnabled(isEnabled)
            call.execute().use { response ->
                checkEnabled(isEnabled)
                consume(response).also { checkEnabled(isEnabled) }
            }
        } catch (e: IOException) {
            checkEnabled(isEnabled)
            if (call.isCanceled()) throw CancellationException("本地媒体请求已停止").apply { initCause(e) }
            throw e
        } finally {
            watcher.cancel()
            call.cancel()
        }
    }

    private fun requireSuccess(response: Response) {
        if (response.code in 300..399) throw IOException("媒体接口重定向被拒绝，避免认证信息泄露")
        if (!response.isSuccessful) {
            val errBody = runCatching { response.body?.string()?.take(500) ?: "" }.getOrDefault("")
            Log.w(TAG, "media.http-error: ${response.code} ${response.request.url} body=$errBody")
            throw IOException("媒体接口 HTTP ${response.code}: $errBody")
        }
    }

    private suspend fun json(
        client: OkHttpClient, request: Request, registerCall: (Call) -> Unit, isEnabled: () -> Boolean
    ): JSONObject = useCall(client, request, registerCall, isEnabled) { response ->
        requireSuccess(response)
        val bytes = ByteArrayOutputStream()
        bytes.use { copyLimited(response.body ?: throw IOException("接口响应为空"), it, JSON_LIMIT, isEnabled) }
        try { JSONObject(bytes.toString("UTF-8")) }
        catch (e: org.json.JSONException) { throw IOException("不支持的媒体接口响应：需要 JSON 对象", e) }
    }

    private suspend fun copyLimited(body: ResponseBody, out: OutputStream, limit: Long, isEnabled: () -> Boolean) {
        if (body.contentLength() > limit) throw IOException("响应超过 ${limit / 1024 / 1024}MB 限制")
        val buffer = ByteArray(8192)
        var total = 0L
        body.byteStream().use { input ->
            while (true) {
                checkEnabled(isEnabled)
                val count = input.read(buffer)
                if (count == -1) break
                total += count
                if (total > limit) throw IOException("响应超过 ${limit / 1024 / 1024}MB 限制")
                out.write(buffer, 0, count)
            }
        }
        if (total == 0L) throw IOException("返回内容为空")
    }

    private suspend fun downloadFile(
        client: OkHttpClient, initialUrl: HttpUrl, file: File,
        registerCall: (Call) -> Unit, isEnabled: () -> Boolean
    ) {
        var url = initialUrl
        repeat(6) {
            if (!url.isHttps || url.username.isNotEmpty() || url.password.isNotEmpty()) {
                throw IOException("文件下载仅接受无用户信息的 HTTPS 地址")
            }
            val next = useCall(client, Request.Builder().url(url).get().build(), registerCall, isEnabled) { response ->
                if (response.code in listOf(301, 302, 303, 307, 308)) {
                    response.header("Location")?.let { url.resolve(it) }
                        ?: throw IOException("下载重定向地址无效")
                } else {
                    requireSuccess(response)
                    file.outputStream().use {
                        copyLimited(response.body ?: throw IOException("内容为空"), it, VIDEO_LIMIT, isEnabled)
                    }
                    null
                }
            }
            if (next == null) return
            url = next
        }
        throw IOException("文件下载重定向次数过多")
    }
}

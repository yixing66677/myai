package com.example.myai.util

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import java.util.Locale
import android.provider.OpenableColumns
import com.example.myai.data.Attachment
import com.example.myai.data.Store
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.rendering.PDFRenderer
import com.tom_roush.pdfbox.text.PDFTextStripper
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream

/**
 * 附件解析（对应 PC 版 IngestPaths / ParseImage / ParseDocument / EncodeImage）：
 *   图片 jpg/jpeg/png/webp → 视觉模型：等比缩放至最长边 ≤1568，PNG(含透明) 或 JPEG(质量82) → base64 走 image_url；
 *   非视觉模型：用内置离线 OCR 提取图片文字（与扫描版 PDF 同一 ML Kit 引擎）；
 *   txt → UTF-8 优先、GB2312 回退；pdf → 视觉模型且页数≤上限时逐页渲染成压缩图走 image_url，
 *   否则提取文字层，扫描图片页自动用内置离线 OCR（ML Kit 中文模型，随 APK 打包）；
 *   docx/pptx → 视觉模型时在本机渲染成逐页图片（保住版面/表格/图示），出不了图才退回 OOXML 抽文字；
 *   xlsx → 解压 OOXML 提取纯文本；老式 .xls → WebView 里的 SheetJS 逐工作表出 CSV 文本；
 *   .ppt → 自研二进制解析器（PptBinary）逐页出文字，视觉模型再走自绘排版（PptHtml）出逐页图；.doc 手机端仍没有可用解析器，提示转换格式。
 */
object AttachmentParser {

    private val imageExt = setOf("jpg", "jpeg", "png", "webp")
    private val videoMimeByExt = mapOf(
        "mp4" to "video/mp4", "m4v" to "video/mp4", "mov" to "video/quicktime",
        "webm" to "video/webm", "mkv" to "video/x-matroska", "3gp" to "video/3gpp",
        "3g2" to "video/3gpp2", "avi" to "video/x-msvideo", "mpeg" to "video/mpeg",
        "mpg" to "video/mpeg", "mts" to "video/mp2t", "m2ts" to "video/mp2t"
    )
    private const val MAX_VIDEO_BYTES = 200L * 1024 * 1024
    private const val MAX_VIDEO_DURATION_MS = 10L * 60 * 1000

    /**
     * 音频附件：OpenAI 兼容的 input_audio 只认 wav / mp3 两种格式（pcm16 另说），
     * 其它容器（m4a/aac/ogg/flac…）发过去会直接 400，所以识别出来就明确提示先转码，不硬发。
     * 大小按 base64 膨胀 1.33 倍算，控制在 12MB 以内，避免一次请求body过大。
     */
    private val audioExtNative = setOf("wav", "mp3")
    private val audioExtOther = setOf("m4a", "aac", "ogg", "oga", "opus", "flac", "amr", "wma", "mka", "aiff", "aif")
    private const val MAX_AUDIO_BYTES = 8L * 1024 * 1024

    /**
     * `video_url.url` 有两种：
     *   1) `https://…` 链接：只做业务大小保护（这里不采用，视频都从本地文件走）；
     *   2) `data:video/…;base64,…`：整个字节流被 base64 编码后塞进 `url` 字段，
     *      供应商（例如 Qwen）限制的是 **base64 字符串** 的长度，而不是原文件大小。
     * Qwen 的 base64 串上限 10MiB；base64 每 3 字节展开成 4 字符，因此原文件最大 10MiB/4*3 = 7.5MiB。
     */
    private val officeNewExt = setOf("docx", "pptx", "xlsx")
    /** 老式二进制 Office：.xls 走 SheetJS、.ppt 走自研 [PptBinary]、.doc 走自研 [DocBinary]。 */
    private val skipExt = setOf("exe", "dll", "so", "msi", "zip", "rar", "7z", "tar", "gz", "bz2", "cab", "apk")

    /** 可无损“AI 修改后写回”的纯文本类扩展名（读时记录可写 originUri）。 */
    private val textExt = setOf(
        "txt", "md", "markdown", "json", "csv", "tsv", "log", "xml", "yaml", "yml",
        "ini", "conf", "cfg", "properties", "toml", "env", "html", "htm", "css", "scss", "less",
        "js", "jsx", "ts", "tsx", "java", "kt", "kts", "swift", "c", "h", "cpp", "cc", "cxx", "hpp",
        "cs", "go", "rs", "py", "rb", "php", "lua", "pl", "r", "sh", "bash", "bat", "cmd", "ps1",
        "sql", "gradle"
    )

    data class Result(val attachment: Attachment?, val warning: String?)

    /**
     * 解析单个内容 URI。visionSupported=false 时图片改走内置 OCR 提取文字（不再丢弃）。
     * `onStage` 只有 docx/pptx 本机转图片时会响（别的格式都是几秒内的事），调用方拿它显示进度即可。
     */
    fun parse(
        context: Context, uri: Uri, visionSupported: Boolean, videoSupported: Boolean = false,
        videoStyle: String = "auto", audioSupported: Boolean = false,
        onStage: ((String) -> Unit)? = null
    ): Result {
        return try {
            val (name, size) = queryNameSize(context, uri)
            val ext = name.substringAfterLast('.', "").lowercase()
            val mime = runCatching { context.contentResolver.getType(uri) }.getOrNull()
                ?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT)
            val videoMime = mime?.takeIf { it.startsWith("video/") } ?: videoMimeByExt[ext]
            when {
                videoMime != null -> {
                    // DeepSeek、Kimi 官方公开 Chat Completions 当前未文档化原生视频输入；
                    // 这两种写法继续走抽帧图片降级，不向接口臆造私有视频字段。
                    val nativeVideo = videoSupported && videoStyle != "deepseek" && videoStyle != "kimi"
                    require(nativeVideo || visionSupported) { "模型1或模型2需要支持理解视频，或支持视觉以降级抽帧" }
                    parseVideo(context, uri, name, size, ext, videoMime, nativeVideo)
                }
                ext in audioExtNative || ext in audioExtOther || mime?.startsWith("audio/") == true -> {
                    if (!audioSupported) Result(null, "已跳过音频：$name（模型配置里没有勾选「支持音频输入」）")
                    else parseAudio(context, uri, name, size, ext, mime)
                }
                ext in skipExt -> Result(null, "已跳过不支持的文件：$name")
                ext in imageExt || isImageMime(context, uri) -> {
                    if (visionSupported) Result(parseImage(context, uri, name, size, ext), null)
                    else ocrImage(context, uri, name, size)
                }
                ext in textExt -> Result(parseTxt(context, uri, name, size, uri.toString()), null)
                ext == "pdf" -> parsePdf(context, uri, name, size, visionSupported)
                ext == "xlsx" -> parseXlsxRich(context, uri, name, size)
                // 开了「用电脑 LibreOffice 排版」：Office 四种格式先发往电脑排版，回传 PDF 后本机出图；
                // 电脑不可用/超时/画不出页图时返回 null，接着走原来的本机链路，并把原因并进提示，不静默变空白。
                LoRemote.enabled(ext) && visionSupported -> {
                    val (remote, why) = parseLoRemote(context, uri, name, size, ext, onStage)
                    if (remote != null) remote
                    else {
                        val local = parseLocalOffice(context, uri, name, size, ext, visionSupported, onStage)
                        Result(local.attachment, listOfNotNull(
                            "电脑 LibreOffice 不可用（$why），已改用本机排版", local.warning)?.joinToString(" · "))
                    }
                }
                ext in officeNewExt -> parseOffice(context, uri, name, size, ext, visionSupported, onStage)
                ext == "xls" -> parseLegacyXls(context, uri, name, size, onStage)
                ext == "ppt" -> parseLegacyPpt(context, uri, name, size, visionSupported, onStage)
                ext == "doc" -> parseLegacyDoc(context, uri, name, size, visionSupported, onStage)
                else -> Result(null, "已跳过不支持的文件：$name")
            }
        } catch (ex: Exception) {
            Result(null, "文件解析失败：${ex.message ?: ex.javaClass.simpleName}")
        }
    }

    private fun queryNameSize(context: Context, uri: Uri): Pair<String, Long> {
        var name = "文件"
        var size = 0L
        runCatching {
            context.contentResolver.query(uri, null, null, null, null)?.use { c ->
                val ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val si = c.getColumnIndex(OpenableColumns.SIZE)
                if (c.moveToFirst()) {
                    if (ni >= 0) name = c.getString(ni) ?: name
                    if (si >= 0 && !c.isNull(si)) size = c.getLong(si)
                }
            }
        }
        if (name == "文件") name = uri.lastPathSegment?.substringAfterLast('/') ?: "文件"
        return name to size
    }

    private fun isImageMime(context: Context, uri: Uri): Boolean =
        context.contentResolver.getType(uri)?.startsWith("image/") == true

    private fun open(context: Context, uri: Uri): InputStream =
        context.contentResolver.openInputStream(uri) ?: throw IllegalStateException("无法读取文件")

    /** 将纯文本以 UTF-8 覆盖写回目标 content URI（"wt" 截断原内容）。成功返回 true。 */
    fun writeText(context: Context, uri: Uri, text: String): Boolean = runCatching {
        val os = context.contentResolver.openOutputStream(uri, "wt") ?: return false
        os.use { it.write(text.toByteArray(Charsets.UTF_8)) }
        true
    }.getOrDefault(false)

    // ---- 音频：原生 input_audio（wav/mp3），发给能听音频的模型 ----

    private fun parseAudio(
        context: Context, uri: Uri, name: String, size: Long, ext: String, mime: String?
    ): Result {
        // 只认两种：接口层 input_audio.format 就这两个取值，别的格式发过去是必 400
        val format = when {
            ext == "wav" || mime in setOf("audio/wav", "audio/x-wav", "audio/wave") -> "wav"
            ext == "mp3" || mime in setOf("audio/mpeg", "audio/mp3") -> "mp3"
            else -> ""
        }
        require(format.isNotEmpty()) {
            "音频 $name 是 ${ext.uppercase().ifBlank { mime ?: "未知" }} 格式，接口只收 wav / mp3，请先转码再发"
        }
        require(size in 1..MAX_AUDIO_BYTES) {
            "音频大小上限 ${MAX_AUDIO_BYTES / 1024 / 1024}MB，当前 $name 约 ${(size + 1023) / 1024}KB"
        }
        val dir = File(context.filesDir, "audio")
        check(dir.isDirectory || dir.mkdirs()) { "无法创建音频目录" }
        val dest = File(dir, "${UUID.randomUUID()}.$format")
        var copied = 0L
        open(context, uri).use { input ->
            dest.outputStream().use { output ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    if (n == 0) continue
                    require(copied + n <= MAX_AUDIO_BYTES) { "音频超过 ${MAX_AUDIO_BYTES / 1024 / 1024}MB 上限" }
                    output.write(buf, 0, n)
                    copied += n
                }
            }
        }
        require(copied > 0) { "音频文件为空" }
        return Result(
            Attachment(
                fileName = name, size = copied, isAudio = true,
                base64 = android.util.Base64.encodeToString(dest.readBytes(), android.util.Base64.NO_WRAP),
                mediaType = if (format == "mp3") "audio/mpeg" else "audio/wav",
                sourcePath = dest.absolutePath
            ), null
        )
    }

    // ---- 视频：仅原生离线抽帧，交给多模态模型作为图片理解，不读取音轨 ----

    private fun parseVideo(
        context: Context, uri: Uri, name: String, size: Long, ext: String, mime: String,
        videoSupported: Boolean
    ): Result {
        val limit = MAX_VIDEO_BYTES
        val limitHint = "视频文件大小上限 ${limit / 1024 / 1024}MB"
        require(size <= limit) { "$limitHint，当前 $name 声明 ${(size + 1023) / 1024}KB" }
        require(uri.scheme == "content" || uri.scheme == "file") { "视频仅支持本地文件 URI" }
        val dir = File(context.filesDir, "videos")
        check(dir.isDirectory || dir.mkdirs()) { "无法创建视频保存目录" }
        val suffix = ext.takeIf { it in videoMimeByExt }
            ?: videoMimeByExt.entries.firstOrNull { it.value == mime }?.key ?: "video"
        val dest = File(dir, "${UUID.randomUUID()}.$suffix")
        var completed = false
        try {
            open(context, uri).use { input ->
                dest.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var copied = 0L
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        if (count == 0) continue
                        require(count.toLong() <= limit - copied) { "$limitHint，实际读取已超过 $name" }
                        output.write(buffer, 0, count)
                        copied += count
                    }
                    require(copied > 0) { "视频文件为空" }
                }
            }
            val retriever = MediaMetadataRetriever()
            val frames = mutableListOf<Attachment>()
            val times = mutableListOf<String>()
            val duration: Long
            var width = 0
            var height = 0
            try {
                retriever.setDataSource(dest.absolutePath)
                duration = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                    ?.toLongOrNull() ?: throw IllegalArgumentException("无法读取视频时长")
                require(duration in 1..MAX_VIDEO_DURATION_MS) { "视频时长必须大于 0 且不超过 10 分钟" }
                width = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
                    ?.toIntOrNull() ?: 0
                height = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
                    ?.toIntOrNull() ?: 0
                require(width > 0 && height > 0) { "视频缺少有效画面或格式不受系统支持" }
                val scale = minOf(1.0, 768.0 / maxOf(width, height))
                val targetWidth = maxOf(1, (width * scale).toInt())
                val targetHeight = maxOf(1, (height * scale).toInt())
                if (!videoSupported) {
                val maxFrames = Store.config.videoFrameCount.coerceIn(1, 30)
                val intervalSec = Store.config.videoFrameIntervalSec.coerceIn(0.0, 60.0)
                val sampleTimes = mutableListOf<Long>()
                if (intervalSec > 0.0) {
                    val intervalMs = (intervalSec * 1000.0).toLong().coerceAtLeast(1L)
                    var sampleTime = intervalMs / 2
                    while (sampleTime in 1L until duration && sampleTimes.size < maxFrames) {
                        sampleTimes.add(sampleTime)
                        sampleTime += intervalMs
                    }
                    if (sampleTimes.isEmpty()) sampleTimes.add((duration / 2).coerceAtLeast(1L))
                } else {
                    val count = minOf(maxFrames, ((duration + 999) / 1000).toInt().coerceAtLeast(1))
                    for (index in 0 until count) {
                        sampleTimes.add(duration * (2 * index + 1) / (2 * count))
                    }
                }
                for (timeMs in sampleTimes) {
                    // 时间是请求采样点而非精确帧 PTS；均匀分布取时间段中点，固定间隔取每段中点。
                    val timestamp = videoTimestamp(timeMs)
                    val raw = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                        retriever.getScaledFrameAtTime(
                            timeMs * 1000, MediaMetadataRetriever.OPTION_CLOSEST,
                            targetWidth, targetHeight
                        )
                    } else {
                        retriever.getFrameAtTime(timeMs * 1000, MediaMetadataRetriever.OPTION_CLOSEST)
                    } ?: throw IllegalStateException("视频在 $timestamp 抽帧失败，可能不支持该编码")
                    try {
                        frames.add(encodeVideoFrame(raw, "$name - ${timestamp.replace(':', '-')}.jpg"))
                        times.add(timestamp)
                    } finally {
                        raw.recycle()
                    }
                }
                }
            } finally {
                // release 失败也视为解析失败，由外层清理已复制的视频。
                retriever.release()
            }
            val videoNote = if (videoSupported) {
                "原生视频：时长 ${videoTimestamp(duration)}，分辨率 ${width}x${height}。App 未在本机抽帧，请求携带完整视频文件（含容器内原有音频轨）；" +
                    "App 不单独抽取或转码音频，声音和对白是否可理解取决于云端视频模型是否支持音频理解。"
            } else {
                "视频时长：${videoTimestamp(duration)}。共抽取 ${frames.size} 张图片帧。\n" +
                    "请求采样时间：${times.joinToString("、")}（取最近画面，实际帧时间可能略有偏差）。\n" +
                    "仅通过抽帧图片理解视频，不是原生视频协议；未读取或发送音轨，无法理解声音、对白，可能遗漏帧间动作。"
            }
            val videoWarning = if (videoSupported) null else "视频仅抽帧理解，无声音，可能遗漏动作：$name"
            val result = Result(
                Attachment(
                    fileName = name, size = dest.length(), isImage = false, mediaType = mime,
                    originUri = uri.toString(), sourcePath = dest.absolutePath, pageImages = frames,
                    extractedText = videoNote
                ),
                videoWarning
            )
            completed = true
            return result
        } finally {
            if (!completed && dest.exists()) {
                check(dest.delete()) { "视频解析失败，且无法清理临时视频：${dest.absolutePath}" }
            }
        }
    }

    private fun videoTimestamp(timeMs: Long): String = String.format(
        Locale.ROOT, "%02d:%02d:%02d.%03d",
        timeMs / 3_600_000, timeMs / 60_000 % 60, timeMs / 1000 % 60, timeMs % 1000
    )

    /** 图片帧只在内存中编码，最长边不超过 768，不写独立图片文件。 */
    private fun encodeVideoFrame(raw: Bitmap, name: String): Attachment {
        val scale = minOf(1.0, 768.0 / maxOf(raw.width, raw.height))
        val width = maxOf(1, (raw.width * scale).toInt())
        val height = maxOf(1, (raw.height * scale).toInt())
        val bitmap = if (width != raw.width || height != raw.height) {
            Bitmap.createScaledBitmap(raw, width, height, true)
        } else raw
        try {
            val bytes = ByteArrayOutputStream().use { output ->
                check(bitmap.compress(Bitmap.CompressFormat.JPEG, 82, output)) { "视频帧 JPEG 编码失败" }
                output.toByteArray()
            }
            return Attachment(
                fileName = name, size = bytes.size.toLong(), isImage = true, mediaType = "image/jpeg",
                base64 = android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
            )
        } finally {
            if (bitmap !== raw) bitmap.recycle()
        }
    }

    // ---- 图片：压缩 + base64，并把原图落盘供会话重载时重建缩略图 ----

    private fun parseImage(context: Context, uri: Uri, name: String, size: Long, ext: String): Attachment {
        // 原图复制到应用私有目录（content URI 重启后可能失效）
        val dir = File(context.filesDir, "attachments").apply { mkdirs() }
        val safeExt = ext.ifBlank { "jpg" }
        val dest = File(dir, "${UUID.randomUUID().toString().replace("-", "")}.$safeExt")
        open(context, uri).use { input -> dest.outputStream().use { input.copyTo(it) } }

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(dest.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) throw IllegalStateException("图片解码失败")

        val maxEdge = 1568
        val scale = minOf(1.0, maxEdge.toDouble() / maxOf(bounds.outWidth, bounds.outHeight))
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= maxEdge * 2 || bounds.outHeight / (sample * 2) >= maxEdge * 2) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        val raw = BitmapFactory.decodeFile(dest.absolutePath, opts) ?: throw IllegalStateException("图片解码失败")
        val nw = maxOf(1, Math.round(bounds.outWidth * scale).toInt())
        val nh = maxOf(1, Math.round(bounds.outHeight * scale).toInt())
        val bmp = if (raw.width != nw || raw.height != nh) Bitmap.createScaledBitmap(raw, nw, nh, true) else raw

        val allowPng = safeExt == "png"
        val usePng = allowPng && bmp.hasAlpha()
        val baos = ByteArrayOutputStream()
        if (usePng) bmp.compress(Bitmap.CompressFormat.PNG, 100, baos)
        else bmp.compress(Bitmap.CompressFormat.JPEG, 82, baos)
        val bytes = baos.toByteArray()
        if (bmp != raw) raw.recycle()

        return Attachment(
            fileName = name,
            size = if (size > 0) size else dest.length(),
            isImage = true,
            mediaType = if (usePng) "image/png" else "image/jpeg",
            base64 = android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP),
            sourcePath = dest.absolutePath
        )
    }

    // ---- 图片 OCR：模型不支持视觉时的兜底，用内置离线 OCR 提取图片文字 ----

    /** 对现成位图做离线 OCR；识别为空或失败时返回 null，不回收传入的原图。 */
    fun recognizeText(bitmap: Bitmap): String? {
        val scaled = scaleForOcr(bitmap)
        val processed = preprocessForOcr(scaled)
        return try {
            val task = ocrClient.process(InputImage.fromBitmap(processed, 0))
            Tasks.await(task, 60, TimeUnit.SECONDS).text.trim().ifEmpty { null }
        } catch (_: Exception) {
            null
        } finally {
            if (processed !== scaled) processed.recycle()
            if (scaled !== bitmap) scaled.recycle()
        }
    }

    /** OCR 前先转灰度并提高一点对比度，提升模糊、低对比度页面的文字识别率。 */
    private fun preprocessForOcr(src: Bitmap): Bitmap {
        return runCatching {
            val contrast = ColorMatrix().apply {
                setSaturation(0f)
                val scale = 1.18f
                val bias = -4f
                val values = floatArrayOf(
                    scale, 0f, 0f, 0f, bias,
                    0f, scale, 0f, 0f, bias,
                    0f, 0f, scale, 0f, bias,
                    0f, 0f, 0f, 1f, 0f
                )
                set(values)
            }
            val paint = Paint().apply { colorFilter = ColorMatrixColorFilter(contrast) }
            val out = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
            Canvas(out).drawBitmap(src, 0f, 0f, paint)
            out
        }.getOrDefault(src)
    }

    private fun scaleForOcr(src: Bitmap): Bitmap {
        val maxEdge = 2048
        val edge = maxOf(src.width, src.height)
        if (edge <= maxEdge) return src
        val s = maxEdge.toFloat() / edge
        return Bitmap.createScaledBitmap(
            src,
            (src.width * s).toInt().coerceAtLeast(1),
            (src.height * s).toInt().coerceAtLeast(1),
            true
        )
    }

    /** 解码图片为适合 OCR 的位图（最长边约 ≤2048，避免超大图占内存）；失败返回 null。 */
    private fun decodeForOcr(context: Context, uri: Uri): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        open(context, uri).use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val maxEdge = 2048
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= maxEdge || bounds.outHeight / (sample * 2) >= maxEdge) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        return open(context, uri).use { BitmapFactory.decodeStream(it, null, opts) }
    }

    /** 对图片做离线 OCR 提取文字；识别为空或失败时拒收并给出提示。 */
    private fun ocrImage(context: Context, uri: Uri, name: String, size: Long): Result {
        val bmp = decodeForOcr(context, uri)
            ?: return Result(null, "图片解码失败，无法 OCR：$name")
        return try {
            val task = ocrClient.process(InputImage.fromBitmap(bmp, 0))
            val text = Tasks.await(task, 60, TimeUnit.SECONDS).text.trim()
            if (text.isEmpty()) {
                Result(null, "图片未识别到文字（OCR 结果为空）：$name")
            } else {
                Result(
                    Attachment(fileName = name, size = size, extractedText = text),
                    "当前模型不支持视觉，已用内置 OCR 提取图片文字：$name"
                )
            }
        } catch (e: Exception) {
            Result(null, "图片 OCR 失败：${e.message ?: e.javaClass.simpleName}（$name）")
        } finally {
            bmp.recycle()
        }
    }

    // ---- txt：UTF-8 优先，失败回退 GB2312，再兜底 Latin1 ----

    private fun parseTxt(context: Context, uri: Uri, name: String, size: Long, originUri: String?): Attachment {
        val bytes = open(context, uri).use { it.readBytes() }
        val text = decodeText(bytes)
        return Attachment(
            fileName = name,
            size = if (size > 0) size else bytes.size.toLong(),
            extractedText = text.trim(),
            originUri = originUri
        )
    }

    private fun decodeText(bytes: ByteArray): String {
        // BOM 检测
        if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()) {
            return String(bytes, 3, bytes.size - 3, Charsets.UTF_8)
        }
        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        try {
            return decoder.decode(java.nio.ByteBuffer.wrap(bytes)).toString()
        } catch (_: CharacterCodingException) {
        }
        return try {
            String(bytes, charset("GB2312"))
        } catch (_: Exception) {
            String(bytes, Charsets.ISO_8859_1)
        }
    }

    // ---- PDF：视觉模型且页数≤上限 → 逐页渲染压缩图（image_url）；否则文字层 + 离线 OCR ----

    /**
     * 每份文档最多转多少页图（设置→高级功能→「文档转图片的页数上限」）。
     * docx/doc/ppt/pptx/pdf 共用同一个值，防止超大文档耗时/内存/token 失控。
     */
    private fun pageLimit(): Int = Store.config.docPageLimit.coerceIn(1, 100)

    /** ML Kit 中文识别器（兼容中英文，模型随 APK 打包，完全离线）。 */
    private val ocrClient by lazy {
        TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
    }

    private fun parsePdf(context: Context, uri: Uri, name: String, size: Long, visionSupported: Boolean): Result {
        PDFBoxResourceLoader.init(context.applicationContext)
        val bytes = open(context, uri).use { it.readBytes() }
        val fileSize = if (size > 0) size else bytes.size.toLong()
        PDDocument.load(bytes).use { doc ->
            val pages = doc.numberOfPages
            val limit = pageLimit()
            // 视觉模型：前 limit 页逐页渲染成压缩图，随消息以 image_url 发送，保留版面/表格/公式；
            // 超出上限的页不静默丢，抽成文字一并带上（能在提示里看到「哪部分只剩文字」）。
            if (visionSupported && pages > 0) {
                val n = minOf(pages, limit)
                val renderer = PDFRenderer(doc)
                val pageImages = mutableListOf<Attachment>()
                for (p in 0 until n) {
                    val raw = runCatching { renderer.renderImage(p, 2.0f) }.getOrNull()
                        ?: return Result(null, "PDF 第 ${p + 1} 页渲染失败：$name")
                    pageImages.add(encodeRenderedPage(context, raw, name, p + 1))
                    raw.recycle()
                }
                var restText: String? = null
                if (pages > n) {
                    restText = runCatching {
                        PDFTextStripper().apply { startPage = n + 1; endPage = pages }.getText(doc)
                    }.getOrDefault("").trim().ifEmpty { null }
                }
                val warning = if (pages > n)
                    "PDF 共 $pages 页，超过页数上限 $limit 页：前 $n 页转成图片，其余只带了文字：$name"
                else null
                return Result(
                    Attachment(fileName = name, size = fileSize, extractedText = restText, pageImages = pageImages),
                    warning
                )
            }
            // 回退：逐页提取文字层；扫描图片页自动离线 OCR
            val sb = StringBuilder()
            var ocrUsed = 0
            var ocrSkipped = 0
            val stripper = PDFTextStripper()
            val renderer = PDFRenderer(doc)
            for (p in 0 until pages) {
                stripper.startPage = p + 1
                stripper.endPage = p + 1
                var pageText = runCatching { stripper.getText(doc) }.getOrDefault("").trim()
                // 无文字层或文字极少的页视为扫描图片页：渲染后 OCR
                if (pageText.length < 8) {
                    if (ocrUsed < limit) {
                        ocrUsed++
                        pageText = ocrPage(renderer, p)
                    } else {
                        ocrSkipped++
                        continue
                    }
                }
                if (pageText.isNotEmpty()) {
                    if (sb.isNotEmpty()) sb.append("\n\n")
                    sb.append(pageText)
                }
            }
            val text = sb.toString().trim()
            if (text.isEmpty()) {
                return Result(null, "未能从 PDF 提取到文字（扫描版 OCR 也未识别出内容）：$name")
            }
            val warning = when {
                ocrSkipped > 0 ->
                    "PDF 扫描页过多，OCR 仅处理前 $limit 个图片页，其余 $ocrSkipped 页未识别：$name"
                else -> null
            }
            return Result(Attachment(fileName = name, size = fileSize, extractedText = text), warning)
        }
    }

    /** 渲染页图压缩（最长边≤1568、JPEG 质量82）并落盘，供 base64 发送与会话重载时重建缩略图。 */
    private fun encodeRenderedPage(context: Context, raw: Bitmap, pdfName: String, pageNo: Int): Attachment {
        val maxEdge = 1568
        val scale = minOf(1.0, maxEdge.toDouble() / maxOf(raw.width, raw.height))
        val nw = maxOf(1, Math.round(raw.width * scale).toInt())
        val nh = maxOf(1, Math.round(raw.height * scale).toInt())
        val bmp = if (raw.width != nw || raw.height != nh) Bitmap.createScaledBitmap(raw, nw, nh, true) else raw
        val baos = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 82, baos)
        val bytes = baos.toByteArray()
        if (bmp != raw) bmp.recycle()
        val dir = File(context.filesDir, "attachments").apply { mkdirs() }
        val dest = File(dir, "${UUID.randomUUID().toString().replace("-", "")}.jpg")
        dest.writeBytes(bytes)
        return Attachment(
            fileName = "$pdfName - 第$pageNo 页",
            size = bytes.size.toLong(),
            isImage = true,
            mediaType = "image/jpeg",
            base64 = android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP),
            sourcePath = dest.absolutePath
        )
    }

    /** 渲染单页 PDF（约 144 DPI）并做离线 OCR；失败返回空串不阻断整体解析。 */
    private fun ocrPage(renderer: PDFRenderer, pageIndex: Int): String {
        val bmp = runCatching { renderer.renderImage(pageIndex, 2.0f) }.getOrNull() ?: return ""
        return try {
            val task = ocrClient.process(InputImage.fromBitmap(bmp, 0))
            Tasks.await(task, 60, TimeUnit.SECONDS).text.trim()
        } catch (_: Exception) {
            ""
        } finally {
            bmp.recycle()
        }
    }

    // ---- docx / pptx：视觉模型先在本机渲染成逐页图片，出不了图才退回下面的 OOXML 抽文字 ----

    private const val TAG = "MyAI"

    /** 一条消息里内嵌图片的原始字节预算（设置项 imageBudgetMb，默认 8MB）：供应商按 base64 串长卡 10MB，base64 每 3 字节膨胀成 4 字符。 */
    private fun imageBudget(): Long = Store.config.imageBudgetMb.coerceIn(1, 15) * 1_000_000L

    /** .xls 走文字通道：工作表数量上限走设置项 sheetLimit；这里只留整体超时（比排版快得多，纯解析）。 */
    private const val MAX_PPT_BYTES = 120L * 1024 * 1024
    private const val XLS_BUDGET_MS = 90_000L
    /** .ppt 自绘排版：HTML 在 Kotlin 侧就拼好，WebView 只管截图，给 3 分钟够 40 页。 */
    private const val PPT_RENDER_BUDGET_MS = 180_000L
    const val PPT_RENDER_VERSION = 3
    const val DOC_RENDER_VERSION = 1
    const val OOXML_RENDER_VERSION = 1

    /**
     * 电脑 LibreOffice 排版（设置→高级功能 的开关打开时才走）：原始 doc/docx/ppt/pptx 字节发往局域网电脑，
     * 那边 LibreOffice 排版后**回传 PDF**（PDF 只是传输载体），本机再用已有 PDFBox 逐页出图。
     * 体积预算、丢页提示与原生链路同口径（`imageBudget()` + `pageLimit()`）。
     * 返回 null 表示这次远程排版没成（连不上/超时/画不出图），调用方接着走本机链路。
     */
    private fun parseLoRemote(
        context: Context, uri: Uri, name: String, size: Long, ext: String,
        onStage: ((String) -> Unit)?
    ): Pair<Result?, String?> {
        onStage?.invoke("正在请电脑 LibreOffice 排版 $name…")
        val bytes = try { open(context, uri).use { it.readBytes() } }
            catch (e: Exception) { return null to (e.message ?: e.javaClass.simpleName) }
        val (pdf, err) = LoRemote.convert(bytes, name)
        if (pdf == null) return null to (err ?: "没拿到 PDF")
        val (pages, note) = LoRemote.pages(context, pdf, pageLimit())
        if (pages.isNullOrEmpty()) return null to "LibreOffice 的 PDF 画不出页图"
        val images = ArrayList<Attachment>()
        var used = 0L
        var dropped = 0
        for ((i, jpg) in pages.toSortedMap()) {
            if (used + jpg.size > imageBudget()) { dropped = pages.size - i; break }
            val bmp = BitmapFactory.decodeByteArray(jpg, 0, jpg.size) ?: run { dropped++; continue }
            images.add(encodeRenderedPage(context, bmp, name, i + 1))
            bmp.recycle()
            used += jpg.size
        }
        if (images.isEmpty()) return null to "页图都解不出来"
        val notes = ArrayList<String>()
        notes.add("版面由电脑 LibreOffice 排版：${images.size} 页")
        note?.let { notes.add(it) }
        if (dropped > 0) notes.add("受一条消息的图片体积限制少带 $dropped 页")
        return Result(
            Attachment(
                fileName = name,
                size = if (size > 0) size else bytes.size.toLong(),
                pageImages = images,
                originUri = uri.toString(),
                renderVersion = OOXML_RENDER_VERSION
            ),
            notes.joinToString(" · ") + "：$name"
        ) to null
    }

    /** 本机 Office 链路（远程不可用时的兜底）：按扩展名分派到原来那三个函数。 */
    private fun parseLocalOffice(
        context: Context, uri: Uri, name: String, size: Long, ext: String,
        visionSupported: Boolean, onStage: ((String) -> Unit)?
    ): Result = when {
        ext in officeNewExt -> parseOffice(context, uri, name, size, ext, visionSupported, onStage)
        ext == "ppt" -> parseLegacyPpt(context, uri, name, size, visionSupported, onStage)
        else -> parseLegacyDoc(context, uri, name, size, visionSupported, onStage)
    }

    private fun parseOffice(
        context: Context, uri: Uri, name: String, size: Long, ext: String, visionSupported: Boolean,
        onStage: ((String) -> Unit)? = null
    ): Result {
        if (!visionSupported) return parseOoxml(context, uri, name, size, ext)
        onStage?.invoke("本机用 Canvas 渲染 $name…")
        val bytes = open(context, uri).use { it.readBytes() }
        val native = try {
            when (ext) {
                "docx" -> DocxCanvasRenderer.render(bytes, pageLimit()).let { Triple(it.pages, it.unsupported, it.notes) }
                "pptx" -> PptxCanvasRenderer.render(bytes, pageLimit()).let { Triple(it.pages, it.unsupported, it.notes) }
                else -> error("不支持的原生 Office 格式：$ext")
            }
        } catch (ex: Exception) {
            return Result(null, "$name 原生渲染失败：${ex.message ?: ex.javaClass.simpleName}")
        }
        val (pages, unsupported, renderNotes) = native
        val images = ArrayList<Attachment>()
        var used = 0L
        var dropped = 0
        for ((i, jpg) in pages.toSortedMap()) {
            if (used + jpg.size > imageBudget()) {
                dropped = pages.size - i
                break
            }
            val bmp = BitmapFactory.decodeByteArray(jpg, 0, jpg.size)
            if (bmp == null) {
                dropped++
                continue
            }
            images.add(encodeRenderedPage(context, bmp, name, i + 1))
            bmp.recycle()
            used += jpg.size
        }
        if (images.isEmpty()) {
            val why = unsupported.values.firstOrNull() ?: "一页图都没出"
            return Result(null, "$name 原生渲染失败：$why")
        }
        val notes = ArrayList(renderNotes)
        if (unsupported.isNotEmpty()) {
            notes.add("${unsupported.size} 页原生渲染未完成：${unsupported.values.take(3).joinToString("；")}")
        }
        if (dropped > 0) notes.add("受一条消息的图片体积限制少带 $dropped 页")
        return Result(
            Attachment(
                fileName = name,
                size = if (size > 0) size else bytes.size.toLong(),
                pageImages = images,
                originUri = uri.toString(),
                renderVersion = OOXML_RENDER_VERSION
            ),
            notes.takeIf { it.isNotEmpty() }?.joinToString(" · ")?.let { "$it：$name" }
        )
    }

    /**
     * 老式 .xls 是 BIFF8 二进制，不是 zip，`parseOoxml` 那套解压读 XML 的路子对它完全无效；
     * 本机唯一能读它的是 WebView 里的 SheetJS，所以走 DocRenderer 的**文字通道**（不是图片通道）：
     * 逐工作表出 CSV 文本。这样拿到的是纯数据，没有版式/合并单元格/公式结果之外的图形——
     * 这是能力边界，不是偷懒降级，读不到时下面的提示会明说。
     */
    private fun parseLegacyXls(
        context: Context, uri: Uri, name: String, size: Long,
        onStage: ((String) -> Unit)? = null
    ): Result {
        val dlog = DocRenderLog()
        dlog.onStage = onStage
        onStage?.invoke("本机读取 $name 的表格文字，可能要半分钟…")
        DocRenderer.render(context, uri, "xls", Store.config.sheetLimit.coerceIn(1, 200), XLS_BUDGET_MS, dlog)
        if (dlog.texts.isEmpty()) {
            val why = dlog.fatal ?: "一个工作表都没读出"
            android.util.Log.i(TAG, ".xls 读取失败 $name：$why｜" + dlog.logs.takeLast(5).joinToString(" | "))
            return Result(null, "$name 没能读出表格内容（$why）。如果它其实是 .xlsx 只是改了后缀，换回 .xlsx 再试")
        }
        val notes = ArrayList<String>()
        dlog.note?.let { notes.add(it) }
        dlog.pageErrs.takeIf { it.isNotEmpty() }
            ?.let { notes.add("${it.size} 个工作表没读出：${it.take(3).joinToString("；")}") }
        var inlineImages: MutableList<Attachment> = mutableListOf()
        var embeddedText: String? = null
        runCatching {
            val raw = open(context, uri).use { it.readBytes() }
            if (hasAscii(raw, "MSGraph")) notes.add("表格里含 MS Graph 图表对象")
            val rich = XlsRich.analyze(raw, name.removeSuffix(".xls"))
            inlineImages = rich.images.toMutableList()
            notes.addAll(rich.notes)
            val emb = embeddedSheetText(context, raw)
            embeddedText = emb.first
            if (emb.second > 0) notes.add("表格内 ${emb.second} 个嵌入表格（图表数据）已转成文字")
        }
        val bodyText = listOf(dlog.texts.joinToString("\n\n"), embeddedText).filter { !it.isNullOrBlank() }.joinToString("\n\n")
        return Result(
            Attachment(
                fileName = name,
                size = if (size > 0) size else dlog.docBytes,
                extractedText = bodyText,
                inlineImages = inlineImages
            ),
            notes.takeIf { it.isNotEmpty() }?.joinToString(" · ")?.let { "$it：$name" }
        )
    }

    /**
     * 老式 .ppt：自研 [PptBinary] 直接读 `PowerPoint Document` 流，逐页出标题/正文/备注；
     * 支持视觉的模型再走 [PptHtml] 自绘排版出逐页图——版面、颜色、图示位置只有图才带得过去。
     * 文字这条永远保留，排版失败也不至于让模型一个字都看不到。
     */
    private fun parseLegacyPpt(
        context: Context, uri: Uri, name: String, size: Long, visionSupported: Boolean,
        onStage: ((String) -> Unit)? = null
    ): Result {
        if (size > MAX_PPT_BYTES)
            return Result(null, "$name 有 ${size / 1024 / 1024}MB，超过本机读 .ppt 的上限（${MAX_PPT_BYTES / 1024 / 1024}MB）")
        onStage?.invoke("本机读取 $name 的文字，可能要十几秒…")
        val bytes = open(context, uri).use { it.readBytes() }
        val d = try {
            PptBinary.deck(CompoundFile.open(bytes))
        } catch (ex: Exception) {
            Result(null, "$name 读不出内容：它不是标准的 OLE2 复合文档（${ex.message ?: ex.javaClass.simpleName}）")
                .let { return it }
        } ?: return Result(null, "$name 里没有 PowerPoint Document 流，可能不是真的 .ppt")
        val text = d.text()
        val notes = ArrayList<String>()
        val images: ArrayList<Attachment> = if (visionSupported) pptSlides(context, bytes, name, notes, onStage)
            else ArrayList()
        if (text.isBlank() && images.isEmpty())
            return Result(null, "$name 里没读到文字（多半是整页贴图的片子），本机也没能把它排成图" +
                (notes.firstOrNull { it.isNotEmpty() }?.let { "：$it" } ?: ""))
        return Result(
            Attachment(
                fileName = name,
                size = if (size > 0) size else bytes.size.toLong(),
                extractedText = text,
                pageImages = images,
                originUri = uri.toString(),
                renderVersion = PPT_RENDER_VERSION
            ),
            notes.takeIf { it.isNotEmpty() }?.joinToString(" · ")?.let { "$it：$name" }
        )
    }

    /** .ppt → 自绘 HTML → 逐页图；预算、丢页、失败原因都写进 [notes]，不闷声少带。 */
    private fun pptSlides(
        context: Context, bytes: ByteArray, name: String, notes: MutableList<String>,
        onStage: ((String) -> Unit)?
    ): ArrayList<Attachment> {
        val dlog = DocRenderLog()
        dlog.onStage = onStage
        onStage?.invoke("本机把 $name 排成一页张图片，可能要一两分钟…")
        PptHtml.render(context, bytes, pageLimit(), PPT_RENDER_BUDGET_MS, dlog)
        dlog.note?.let { notes.add(it) }
        val images = ArrayList<Attachment>()
        var bytesUsed = 0L
        var dropped = 0
        for ((i, jpg) in dlog.pages.withIndex()) {
            if (bytesUsed + jpg.size > imageBudget()) {
                dropped = dlog.pages.size - i
                break
            }
            val bmp = BitmapFactory.decodeByteArray(jpg, 0, jpg.size)
            if (bmp == null) {
                dropped++
                continue
            }
            images.add(encodeRenderedPage(context, bmp, name, i + 1))
            bmp.recycle()
            bytesUsed += jpg.size
        }
        if (dropped > 0) notes.add("受一条消息的图片体积限制少带 $dropped 页")
        if (images.isEmpty()) {
            android.util.Log.i(TAG, ".ppt 自绘排版失败 $name：${dlog.fatal ?: "一页图都没出"}｜" +
                dlog.logs.takeLast(5).joinToString(" | "))
            notes.add("本机没排出图片（${dlog.fatal ?: "一页图都没出"}），只带了文字")
        }
        return images
    }

    /**
     * .doc（Word 97-2003）：文字永远带；支持视觉的模型再走 [DocHtml] 自绘排版出逐页图。
     * 浮动图片/OLE 图本版画不出来，[DocBinary.warnings] 会如实报数量，不闷声丢。
     */
    private fun parseLegacyDoc(
        context: Context, uri: Uri, name: String, size: Long, visionSupported: Boolean,
        onStage: ((String) -> Unit)? = null
    ): Result {
        if (size > MAX_PPT_BYTES)
            return Result(null, "$name 有 ${size / 1024 / 1024}MB，超过本机读 .doc 的上限（${MAX_PPT_BYTES / 1024 / 1024}MB）")
        onStage?.invoke("本机读取 $name 的文字，可能要十几秒…")
        val bytes = open(context, uri).use { it.readBytes() }
        val doc = try {
            DocBinary.open(CompoundFile.open(bytes))
        } catch (ex: Exception) {
            return Result(null, "$name 读不出内容：它不是标准的 OLE2 复合文档（${ex.message ?: ex.javaClass.simpleName}）")
        } ?: return Result(null, "$name 里没有 WordDocument 流，可能不是真的 .doc")
        val notes = ArrayList<String>(doc.warnings)
        if (hasAscii(bytes, "MSGraph")) notes.add("文档里含 MS Graph 图表对象")
        val embedded = embeddedSheetText(context, bytes)
        val images: ArrayList<Attachment> = if (visionSupported)
            docPages(context, bytes, name, notes, onStage)
        else ArrayList()
        // 视觉模型拿的是页图，图表已经画进图里，不再提示「已转成文字」。
        if (!visionSupported) embedded.first?.let { notes.add("文档内 ${embedded.second} 个嵌入表格（图表数据）已转成文字") }
        val bodyText = listOf(doc.text, embedded.first).filter { !it.isNullOrBlank() }.joinToString("\n\n")
        if (bodyText.isBlank() && images.isEmpty())
            return Result(null, "$name 里没读到正文（多半是整篇贴图），本机也没能把它排成图" +
                (notes.firstOrNull()?.let { "：$it" } ?: ""))
        return Result(
            Attachment(
                fileName = name,
                size = if (size > 0) size else bytes.size.toLong(),
                extractedText = if (visionSupported) null else bodyText,
                pageImages = images,
                originUri = uri.toString(),
                renderVersion = DOC_RENDER_VERSION
            ),
            notes.takeIf { it.isNotEmpty() }?.joinToString(" · ")?.let { "$it：$name" }
        )
    }

    /**
     * .doc → 逐页图。和「浏览器 → 浏览附件」共用 [DocHtml] 排版，
     * 保证同一份文件两个入口页数、图文位置一致。原来这里单独用 [DocCanvasRenderer]，
     * 同一份文档会排成 5 页（浏览器 2 页），图表标签还会叠在一起。
     */
    private fun docPages(
        context: Context, bytes: ByteArray, name: String, notes: MutableList<String>,
        onStage: ((String) -> Unit)?
    ): ArrayList<Attachment> {
        val dlog = DocRenderLog()
        dlog.onStage = onStage
        onStage?.invoke("本机排 $name…")
        val ok = DocHtml.render(context, bytes, pageLimit(), 200_000L, dlog)
        if (!ok) dlog.fatal?.let { notes.add(it) }
        dlog.note?.let { notes.add(it) }
        val images = ArrayList<Attachment>()
        var bytesUsed = 0L
        var dropped = 0
        for ((i, jpg) in dlog.pages.withIndex()) {
            if (bytesUsed + jpg.size > imageBudget()) {
                dropped = dlog.pages.size - i
                break
            }
            val bmp = BitmapFactory.decodeByteArray(jpg, 0, jpg.size)
            if (bmp == null) {
                dropped++
                continue
            }
            images.add(encodeRenderedPage(context, bmp, name, i + 1))
            bmp.recycle()
            bytesUsed += jpg.size
        }
        if (dropped > 0) notes.add("受一条消息的图片体积限制少带 $dropped 页")
        if (images.isEmpty()) {
            android.util.Log.i(TAG, ".doc 排版失败 $name：${dlog.fatal ?: "一页图都没出"}｜" +
                dlog.logs.takeLast(5).joinToString(" | "))
            notes.add("本机没排出图片（${dlog.fatal ?: "一页图都没出"}），只带了文字")
        }
        return images
    }

    // ---- OOXML：docx / pptx 解压提取纯文本（xlsx 走 [parseXlsxRich]，要连图片和图表一起拿） ----

    private fun parseOoxml(context: Context, uri: Uri, name: String, size: Long, ext: String): Result {
        val entries = HashMap<String, ByteArray>()
        var chartCount = 0
        var embedCount = 0
        ZipInputStream(open(context, uri).buffered()).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                if (!entry.isDirectory) {
                    val n = entry.name
                    if (ext == "docx" && n.startsWith("word/charts/")) chartCount++
                    if (ext == "docx" && n.startsWith("word/embeddings/")) embedCount++
                    val wanted = when (ext) {
                        "docx" -> n == "word/document.xml"
                        "pptx" -> n.startsWith("ppt/slides/slide") && n.endsWith(".xml")
                        else -> false
                    }
                    if (wanted) entries[n] = zis.readBytes()
                }
                zis.closeEntry()
            }
        }

        val sb = StringBuilder()
        when (ext) {
            "docx" -> {
                val xml = entries["word/document.xml"]?.toString(Charsets.UTF_8) ?: ""
                sb.append(extractOoxmlText(xml, "w:t", "w:p"))
            }
            "pptx" -> {
                val slides = entries.keys.filter { it.startsWith("ppt/slides/slide") }
                    .sortedBy { it.removePrefix("ppt/slides/slide").removeSuffix(".xml").toIntOrNull() ?: 0 }
                for ((i, key) in slides.withIndex()) {
                    if (i > 0) sb.append("\n\n")
                    sb.append("【幻灯片 ${i + 1}】\n")
                    sb.append(extractOoxmlText(entries[key]!!.toString(Charsets.UTF_8), "a:t", "a:p"))
                }
            }
        }
        val text = sb.toString().trim()
        if (text.isEmpty()) throw IllegalStateException("未能从文档中提取到文本")
        val notes = ArrayList<String>()
        if (chartCount > 0) notes.add("文档内有 $chartCount 个图表，文字提取通道拿不到图表内容")
        if (embedCount > 0) notes.add("另有 $embedCount 个嵌入对象（OLE）没带")
        return Result(
            Attachment(fileName = name, size = size, extractedText = text),
            notes.takeIf { it.isNotEmpty() }?.joinToString(" · ")
        )
    }

    /** xlsx：单元格文字 + 内嵌图片（真图片随消息发）+ 图表数据摘要。 */
    private fun parseXlsxRich(context: Context, uri: Uri, name: String, size: Long): Result {
        val bytes = open(context, uri).use { it.readBytes() }
        val rich = XlsxRich.analyze(
            bytes, name.removeSuffix(".xlsx"), Store.config.sheetLimit,
            Store.config.chartPoints, Store.config.chartTextChars
        )
        if (rich.sheetText.isBlank() && rich.images.isEmpty() && rich.chartText.isBlank()) {
            return Result(null, "$name 里没读到单元格内容，也没找到图片/图表")
        }
        val text = listOf(rich.sheetText, rich.chartText).filter { it.isNotBlank() }.joinToString("\n\n")
        return Result(
            Attachment(
                fileName = name,
                size = if (size > 0) size else bytes.size.toLong(),
                extractedText = text,
                inlineImages = rich.images.toMutableList()
            ),
            rich.notes.takeIf { it.isNotEmpty() }?.joinToString(" · ")
        )
    }

    /** docx 内嵌图表 → 文字数据（docx-preview 画不出图表，但图表缓存数据能读出来）。供浏览附件预览复用。 */
    internal fun docxChartText(context: Context, uri: Uri): Pair<String?, Int> {
        val charts = ArrayList<Pair<String, String>>() // 路径 to xml
        runCatching {
            ZipInputStream(open(context, uri).buffered()).use { zis ->
                while (true) {
                    val e = zis.nextEntry ?: break
                    if (!e.isDirectory && e.name.startsWith("word/charts/") && e.name.endsWith(".xml")) {
                        charts.add(e.name to zis.readBytes().toString(Charsets.UTF_8))
                    }
                    zis.closeEntry()
                }
            }
        }.onFailure { return null to 0 }
        if (charts.isEmpty()) return null to 0
        charts.sortBy { it.first.removePrefix("word/charts/chart").removeSuffix(".xml").toIntOrNull() ?: 0 }
        val sb = StringBuilder("【文档内图表（文字数据，本机未画成图）】\n")
        for ((i, c) in charts.withIndex()) {
            if (sb.length > Store.config.chartTextChars.coerceIn(1000, 32000)) { sb.append("…（图表太多，后面的没展开）"); break }
            sb.append(XlsxRich.summarizeChartXml(c.second, "", "?", i + 1, Store.config.chartPoints.coerceIn(10, 200)))
        }
        return sb.toString().trimEnd() to charts.size
    }

    /**
     * .doc/.xls 里嵌入的图表对象：MS Graph/WPS 把图表数据存在嵌套 OLE 子文档的迷你工作簿里
     * （实测 .doc：ObjectPool/…/Workbook，SheetJS 能直接读出「亚洲区 48.5…」这类数值）。
     * 这里把每个嵌套 Workbook 交给 DocRenderer 的表格文字通道转 CSV，再汇成文字摘要。
     */
    internal fun embeddedSheetText(context: Context, bytes: ByteArray): Pair<String?, Int> {
        val cf = runCatching { CompoundFile.open(bytes) }.getOrNull() ?: return null to 0
        val targets = cf.entries.filter { e ->
            e.type == 2 && e.path.contains('/') &&
                e.path.substringAfterLast('/').let { it.equals("Workbook", true) || it.equals("Book", true) }
        }
        if (targets.isEmpty()) return null to 0
        val sb = StringBuilder("【文档内嵌入表格的数据（图表背后的数值）】\n")
        var ok = 0
        for ((idx, e) in targets.withIndex()) {
            val data = runCatching { cf.read(e) }.getOrNull() ?: continue
            if (data.size < 512) continue
            val tmp = File(context.cacheDir, "embed-${System.nanoTime()}.xls")
            val texts = runCatching {
                tmp.writeBytes(data)
                val log = DocRenderLog()
                DocRenderer.render(context, Uri.fromFile(tmp), "xls", 10, 60_000L, log)
                synchronized(log.texts) { ArrayList(log.texts) }
            }.getOrDefault(ArrayList())
            runCatching { tmp.delete() }
            if (texts.isEmpty()) continue
            ok++
            sb.append("嵌入表格 ${idx + 1}（图表数据）：\n")
            for (t in texts) sb.append(t).append('\n')
            if (sb.length > 12000) { sb.append("…（内容太长，后面的没展开）"); break }
        }
        return if (ok > 0) sb.toString().trimEnd() to ok else null to 0
    }

    /** 提取 OOXML 文本：tag 为文本节点（w:t/a:t），paraTag 为段落节点（段落间换行）。 */
    private fun extractOoxmlText(xml: String, tag: String, paraTag: String): String {
        val sb = StringBuilder()
        // 按段落切分，段落内拼接所有文本节点
        val paraRegex = Regex("<$paraTag[ >].*?</$paraTag>", RegexOption.DOT_MATCHES_ALL)
        var matched = false
        for (m in paraRegex.findAll(xml)) {
            matched = true
            val t = extractTagText(m.value, tag)
            if (t.isNotEmpty()) sb.append(t).append('\n')
        }
        if (!matched) return extractTagText(xml, tag)
        return sb.toString().trimEnd('\n')
    }

    private fun extractTagText(xml: String, tag: String): String {
        val regex = Regex("<$tag(?:\\s[^>]*)?>(.*?)</$tag>", RegexOption.DOT_MATCHES_ALL)
        val sb = StringBuilder()
        for (m in regex.findAll(xml)) sb.append(unescapeXml(m.groupValues[1]))
        return sb.toString()
    }

    /** xlsx 工作表：按行提取单元格；t="s" 查共享字符串，t="inlineStr" 取 <is><t>。 */
    private fun extractSheetText(xml: String, shared: List<String>): String {
        val sb = StringBuilder()
        val rowRegex = Regex("<row[^>]*>(.*?)</row>", RegexOption.DOT_MATCHES_ALL)
        val cellRegex = Regex("<c([^>]*)>(.*?)</c>", RegexOption.DOT_MATCHES_ALL)
        val vRegex = Regex("<v>(.*?)</v>", RegexOption.DOT_MATCHES_ALL)
        for (row in rowRegex.findAll(xml)) {
            val cells = ArrayList<String>()
            for (cell in cellRegex.findAll(row.groupValues[1])) {
                val attrs = cell.groupValues[1]
                val inner = cell.groupValues[2]
                val value = when {
                    attrs.contains("t=\"s\"") -> {
                        val idx = vRegex.find(inner)?.groupValues?.get(1)?.toIntOrNull() ?: -1
                        shared.getOrElse(idx) { "" }
                    }
                    attrs.contains("t=\"inlineStr\"") -> extractTagText(inner, "t")
                    else -> unescapeXml(vRegex.find(inner)?.groupValues?.get(1) ?: "")
                }
                cells.add(value)
            }
            val line = cells.joinToString("\t").trimEnd()
            if (line.isNotEmpty()) sb.append(line).append('\n')
        }
        return sb.toString().trimEnd('\n')
    }

    private fun unescapeXml(s: String): String = s
        .replace("&lt;", "<").replace("&gt;", ">")
        .replace("&quot;", "\"").replace("&apos;", "'")
        .replace(Regex("&#x([0-9a-fA-F]+);")) { it.groupValues[1].toInt(16).toChar().toString() }
        .replace(Regex("&#([0-9]+);")) { it.groupValues[1].toInt().toChar().toString() }
        .replace("&amp;", "&")

    /** 在二进制里找一段 ASCII 标记（用来发现 MS Graph 图表等没解析的嵌入对象）。 */
    private fun hasAscii(data: ByteArray, token: String): Boolean {
        val t = token.toByteArray(Charsets.US_ASCII)
        if (t.isEmpty() || data.size < t.size) return false
        outer@ for (i in 0..data.size - t.size) {
            for (j in t.indices) if (data[i + j] != t[j]) continue@outer
            return true
        }
        return false
    }
}

package com.example.myai.util

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.ceil

/** 通用格式化与相对时间（对应 PC 版 FormatSize / RelativeTime）。 */
object Format {
    private val fullFmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())
    private val fileFmt = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault())
    private val mdFmt = SimpleDateFormat("M/d", Locale.getDefault())
    private val ymdFmt = SimpleDateFormat("yyyy/M/d", Locale.getDefault())

    fun fullTime(millis: Long): String = fullFmt.format(Date(millis))

    fun fileStamp(): String = fileFmt.format(Date())

    fun formatSize(bytes: Long): String {
        val units = arrayOf("B", "KB", "MB", "GB")
        var n = bytes.toDouble()
        var i = 0
        while (n >= 1024 && i < units.size - 1) {
            n /= 1024
            i++
        }
        return if (n == n.toLong().toDouble()) "${n.toLong()} ${units[i]}"
        else String.format(Locale.US, "%.2f %s", n, units[i])
    }

    /** 相对时间：今天显示“N 分钟前/几小时内”，昨天“昨天”，更早显示 M/d。 */
    fun relativeTime(millis: Long): String {
        val now = System.currentTimeMillis()
        val span = now - millis
        val calNow = java.util.Calendar.getInstance()
        val calThen = java.util.Calendar.getInstance().apply { timeInMillis = millis }
        val sameDay = calNow.get(java.util.Calendar.YEAR) == calThen.get(java.util.Calendar.YEAR) &&
                calNow.get(java.util.Calendar.DAY_OF_YEAR) == calThen.get(java.util.Calendar.DAY_OF_YEAR)
        if (sameDay) {
            val minutes = span / 60000
            if (minutes < 1) return "刚刚"
            if (minutes < 60) return "$minutes 分钟前"
            return "${span / 3600000} 小时前"
        }
        calNow.add(java.util.Calendar.DAY_OF_YEAR, -1)
        val yesterday = calNow.get(java.util.Calendar.YEAR) == calThen.get(java.util.Calendar.YEAR) &&
                calNow.get(java.util.Calendar.DAY_OF_YEAR) == calThen.get(java.util.Calendar.DAY_OF_YEAR)
        if (yesterday) return "昨天"
        val sameYear = java.util.Calendar.getInstance().get(java.util.Calendar.YEAR) ==
                calThen.get(java.util.Calendar.YEAR)
        return if (sameYear) mdFmt.format(Date(millis)) else ymdFmt.format(Date(millis))
    }
}

/** Token 估算与上下文窗口裁剪（对应 PC 版 EstimateTokens / PrepareContextWindow）。 */
object Tokens {
    // 预留给 AI 回答的输出空间
    const val RESERVE_OUTPUT = 1024

    // 单次请求最多发送的最近消息条数（硬上限）
    const val MAX_SEND_MESSAGES = 20

    // 单次请求的发送预算（token）：远小于模型物理窗口，强制“只发最近一点”，显著省 token
    const val MAX_SEND_TOKENS = 32000

    // 每张本轮图片的估算 token（视觉接口按图计费，取保守固定值）
    const val IMAGE_TOKEN_ESTIMATE = 1024

    /**
     * 中日韩文字的 token 密度。汉字/假名/韩文音节实际约 0.6~0.7 token 一个字
     * （Qwen、DeepSeek、GLM、Kimi 都在这个区间），按 1 算会系统性虚高四成。
     */
    const val CJK_WEIGHT = 0.7

    /** 估算 token（小数版）：汉字/假名/韩文音节约 0.7 token/字，其余约 4 字符 = 1 token。 */
    fun estimateDouble(s: String?): Double {
        if (s.isNullOrEmpty()) return 0.0
        var cjk = 0
        var other = 0
        for (ch in s) {
            val c = ch.code
            if (c in 0x4E00..0x9FFF ||      // 中日韩统一表意文字
                c in 0x3000..0x30FF ||      // 日文标点与假名
                c in 0xFF00..0xFF60 ||      // 全角符号
                c in 0xAC00..0xD7A3 ||      // 韩文音节（一个音节 ≈ 一个 token，实际约 1~1.3）
                c in 0x1100..0x11FF ||      // 韩文字母（jamo）
                c in 0x3130..0x318F         // 韩文兼容字母
            ) cjk++
            else other++
        }
        return cjk * CJK_WEIGHT + other / 4.0
    }

    /** 估算 token（整数版）：向上取整，宁多不少。 */
    fun estimate(s: String?): Int {
        val d = estimateDouble(s)
        return if (d <= 0.0) 0 else kotlin.math.ceil(d).toInt()
    }

    /**
     * 一张内联图片大概算多少 token：按 base64 长度反推字节数，再折算。
     * 经验值：1568 长边的 JPEG（约 300KB）≈ 850 token，小图下限 200，大图上限 2200。
     * 只求量级对，剩下的交给实测校准。
     */
    fun imageTokensByBase64(len: Int): Int {
        if (len <= 0) return 0
        val bytes = len * 3.0 / 4.0
        return (bytes / 350.0).toInt().coerceIn(200, 2200)
    }

    private val DATA_URL = Regex("""data:[\w/+.\-]+;base64,[A-Za-z0-9+/=]+""")

    /**
     * 估算整个请求体的 token。图片/视频帧是 base64 内联的，直接当文本数会虚高几十倍
     * （四十万字符的 base64 会被算成十万 token，实际模型只认一千多），所以先把 data URL
     * 抠掉，按张补一个合理的图片 token。
     */
    fun estimateRequestBody(body: String?): Int {
        if (body.isNullOrEmpty()) return 0
        var images = 0
        var imageTokens = 0
        val scrubbed = DATA_URL.replace(body) { m ->
            images++
            imageTokens += imageTokensByBase64(m.value.length)
            ""
        }
        return estimate(scrubbed) + imageTokens
    }

    data class WindowResult(
        val window: List<com.example.myai.data.SessionMessage>?,
        val status: String,
        val error: String? = null,
        val inputTokens: Int = 0
    )

    /**
     * 裁剪本次要发送的消息窗口：历史按“发送预算”精简以省 token；
     * 只有连模型物理窗口都放不下才拦截。
     */
    fun prepareWindow(
        history: List<com.example.myai.data.SessionMessage>,
        latest: com.example.myai.data.SessionMessage,
        systemPrompt: String,
        contextWindow: Int,
        pendingImageCount: Int,
        inputLimit: Int = 0
    ): WindowResult {
        val modelBudget = maxOf(1, contextWindow - RESERVE_OUTPUT)
        val sendBudget = if (inputLimit > 0) minOf(modelBudget, inputLimit) else minOf(modelBudget, MAX_SEND_TOKENS)
        val sysTok = estimate(systemPrompt)
        val imageTok = pendingImageCount * IMAGE_TOKEN_ESTIMATE

        val ordered = history + latest

        fun total(items: List<com.example.myai.data.SessionMessage>): Int {
            var t = sysTok + imageTok
            for (it in items) t += estimate(it.text)
            return t
        }

        // 从最旧一条开始丢弃，直到落进“发送预算”（至少保留最新一条）
        var head = 0
        while (head < ordered.size - 1 && total(ordered.subList(head, ordered.size)) > sendBudget) head++

        // 再叠加“最多发送最近 N 条”的硬上限
        val capHead = maxOf(0, ordered.size - MAX_SEND_MESSAGES)
        if (capHead > head) head = minOf(capHead, ordered.size - 1)

        val window = ordered.subList(head, ordered.size).toList()

        if (total(window) > modelBudget) {
            return WindowResult(
                null, "",
                "当前输入过长，估算已超出模型上下文窗口上限（约 $modelBudget tokens）。\n" +
                        "请“清空上下文”、缩短输入，或选择上下文窗口更大的模型。"
            )
        }

        val status = if (head > 0)
            "已精简上下文：仅发送最近 ${window.size} 条（约 ${total(window)} tokens），更早的 $head 条本轮不发送，以节省 token。"
        else ""
        return WindowResult(window, status, inputTokens = total(window))
    }
}

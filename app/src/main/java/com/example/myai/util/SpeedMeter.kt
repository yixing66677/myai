package com.example.myai.util

/**
 * 生成速度采样器：只按到达的字符估算 token，不依赖服务端返回的 usage。
 *
 * 口径（和界面文案一致）：
 * - 首字延迟：请求发出 → 第一个字符（思考或正文都算）到达。
 * - 平均速度：本次请求估算 token 合计 / 累计出字时长。出字时长只累计相邻两块的间隔，
 *   间隔超过 [MAX_COUNT_GAP_MS] 的那段不算（工具调用等待、网络卡顿一律剔除）。
 * - 当前速度：最近 [WINDOW_MS] 毫秒窗口内的估算 token / 窗口实际跨度。
 *
 * 网络回调在后台线程、界面在主线程，所以写入与读取都加锁；读取拿一份快照。
 */
class SpeedMeter {

    /** 给界面用的一次性读数。 */
    data class Snapshot(
        val running: Boolean,
        val hasFirst: Boolean,
        val liveSpeed: Double,
        val avgSpeed: Double,
        val ttftMs: Long,
        val estTokens: Int
    )

    private var startedAt = 0L
    private var firstAt = 0L
    private var lastAt = 0L
    private var tokens = 0.0
    private var genMs = 0L
    /** 工具事件会把连续出字打断，下一块到达时那段空档不计入时长。 */
    private var segmentOpen = false
    private var running = false

    /** 断流重连的回退点。 */
    private var markTokens = 0.0
    private var markGenMs = 0L
    private var markLastAt = 0L

    private val winAt = ArrayDeque<Long>()
    private val winTok = ArrayDeque<Double>()

    @Synchronized
    fun reset(now: Long) {
        startedAt = now
        firstAt = 0L
        lastAt = 0L
        tokens = 0.0
        genMs = 0L
        segmentOpen = false
        running = true
        markTokens = 0.0
        markGenMs = 0L
        markLastAt = 0L
        winAt.clear()
        winTok.clear()
    }

    /** 到达一块内容（思考与正文都算）。 */
    @Synchronized
    fun onDelta(text: String?, now: Long) {
        if (text.isNullOrEmpty()) return
        val t = Tokens.estimateDouble(text)
        if (t <= 0.0) return
        if (!running) reset(now)
        if (firstAt == 0L) firstAt = now
        if (lastAt > 0L && segmentOpen) {
            val gap = now - lastAt
            if (gap in 1..MAX_COUNT_GAP_MS) genMs += gap
        }
        lastAt = now
        segmentOpen = true
        tokens += t

        winAt.addLast(now)
        winTok.addLast(t)
        while (winAt.isNotEmpty() && now - winAt.first() > WINDOW_MS) {
            winAt.removeFirst()
            winTok.removeFirst()
        }
    }

    /** 同样的入口，但要一份可回退的计数：断流重连时用。 */
    @Synchronized
    fun mark() {
        markTokens = tokens
        markGenMs = genMs
        markLastAt = lastAt
    }

    /** 回到上一次 mark 的状态：断流重连会丢掉已收内容重来，这边也不能重复计。 */
    @Synchronized
    fun rollback() {
        tokens = markTokens
        genMs = markGenMs
        lastAt = markLastAt
        segmentOpen = false
        winAt.clear()
        winTok.clear()
    }

    /** 工具调用开始/结束：断开连续出字段，窗口里那些样本作废（这段没在出字）。 */
    @Synchronized
    fun onToolGap() {
        segmentOpen = false
        winAt.clear()
        winTok.clear()
    }

    /** 请求收尾：定格平均值。 */
    @Synchronized
    fun finish(now: Long) {
        if (!running) return
        running = false
        segmentOpen = false
        winAt.clear()
        winTok.clear()
    }

    @Synchronized
    fun snapshot(): Snapshot {
        val avg = if (genMs > 0L) tokens * 1000.0 / genMs else 0.0
        val live = if (!running) 0.0 else windowSpeed(System.currentTimeMillis())
        return Snapshot(
            running = running,
            hasFirst = firstAt > 0L,
            liveSpeed = live,
            avgSpeed = avg,
            ttftMs = if (firstAt > 0L) (firstAt - startedAt).coerceAtLeast(0L) else 0L,
            estTokens = kotlin.math.round(tokens).toInt()
        )
    }

    private fun windowSpeed(now: Long): Double {
        if (winAt.isEmpty()) return 0.0
        // 窗口要跟着真实时间往前滚：长时间没有新样本时，旧的样本早就该出窗
        while (winAt.isNotEmpty() && now - winAt.first() > WINDOW_MS) {
            winAt.removeFirst()
            winTok.removeFirst()
        }
        if (winAt.isEmpty()) return 0.0
        var sum = 0.0
        for (v in winTok) sum += v
        val span = now - winAt.first()
        // 窗口里样本太密时，用整段窗口做分母，避免瞬时爆表
        val ms = if (span < 200L) WINDOW_MS.toLong() else span
        return sum * 1000.0 / ms
    }

    companion object {
        /** 滑动窗口长度：短了抖，长了迟钝。 */
        const val WINDOW_MS = 2000
        /** 相邻两块间隔超过这个值就当中间断过（工具等待、网络停顿），不计入出字时长。 */
        const val MAX_COUNT_GAP_MS = 1500L
    }
}
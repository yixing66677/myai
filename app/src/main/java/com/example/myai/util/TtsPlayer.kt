package com.example.myai.util

import android.content.Context
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.os.Handler
import android.os.Looper
import java.util.Locale

/**
 * 手机原生 TTS 引擎封装。两种模式：
 *
 * 1) 整段朗读 [cycle]：已完成的气泡用。三态循环（每次从头开始）：
 *      停止 → 点一下朗读（1 倍速）→ 再点 2 倍速（从头重播）→ 再点停止 → 回到朗读……
 * 2) 流式朗读 [startStream] / [appendStream] / [finishStream]：AI 正在生成时用。
 *    每攒到一个断句标点，就把这一句塞进播放队列（首句 QUEUE_FLUSH，其后 QUEUE_ADD），
 *    做到「模型吐出一句、耳朵就听到一句」。流式期间按钮只有「停止」一态——正文还在增长，
 *    2 倍速和从头重播都没有意义。
 *
 * 断句口径：中文 ，。！？；、和换行都算断点；英文句点只在后面是空白或文末时才断，
 * 避免把 3.14、a.b、省略号切开。首次出声用宽口径（一有逗号就播），
 * 之后合并到 10 字以上再切，免得把话读得一句一顿。
 *
 * Android 11+ 包可见性：manifest 里必须声明 <queries> TTS_SERVICE intent，
 * 否则 TextToSpeech 能初始化但 speak() 静默失败、不出声。
 * 任何异常都不外抛：失败置 [lastError] 并回调 [onStateChanged]，由调用方决定是否 Toast。
 */
class TtsPlayer(context: Context) {

    /** 播报状态变化（含自然读完）时回调，用于刷新气泡按钮文案；回调在主线程。 */
    var onStateChanged: (() -> Unit)? = null

    private val appContext = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val lock = Any()
    private var tts: TextToSpeech? = null
    private var ready = false
    private var playing = false
    private var twoX = false
    private var pendingText: String? = null
    private var lastError: String? = null
    private var curUtterance = 0

    // ---- 流式状态 ----
    /** 流式会话是否还接受 append（生成结束后置 false，等队列播完再收尾）。 */
    private var streamActive = false
    /** 已提交给引擎的原文下标；每次切句后前移，保证同一段不会被播两遍。 */
    private var streamPos = 0
    /** 上次扫到文末都没找到断点的位置；新字符从这里接着扫，避免每来一个 token 就全文重扫。 */
    private var scanPos = 0
    /** 已入队但还没播完的句数，归零且不再流式时视为播完。 */
    private var streamOutstanding = 0
    private var streamSeq = 0
    /**
     * 动态切句门槛。模型出字比朗读慢时，队列会反复被播空，每句都要重启一次引擎，
     * 听感就是「一顿一顿」。饿过一次就把门槛抬高，让每段更长、启停更少；
     * 等队列排上两句以上（模型跟得上了）再降回细粒度。
     */
    private var minLenDynamic = 10
    /** 引擎还没就绪就点了流式朗读时，把全文暂存到这里，初始化完成后补播。 */
    private var pendingStreamText: String? = null

    val isPlaying: Boolean get() = synchronized(lock) { playing }
    val isTwoX: Boolean get() = synchronized(lock) { twoX }
    val isStreaming: Boolean get() = synchronized(lock) { streamActive }

    /** 取走最近一次错误说明（有则调用方 Toast 一次），无则返回 null。 */
    fun takeError(): String? = synchronized(lock) { lastError.also { lastError = null } }

    // ---- 整段朗读（原有行为，未改动）----

    /** 三态循环：未播 → 1 倍速朗读；1 倍速 → 2 倍速从头重播；2 倍速 → 停止。 */
    fun cycle(text: String) {
        synchronized(lock) {
            if (streamActive) stopLocked()
            lastError = null
            when {
                !playing -> startLocked(text, twoX = false)
                !twoX -> startLocked(text, twoX = true)
                else -> stopLocked()
            }
        }
    }

    fun stop() = synchronized(lock) { if (playing || streamActive) stopLocked() }

    fun shutdown() = synchronized(lock) {
        pendingText = null
        pendingStreamText = null
        main.removeCallbacks(idleWatchdog)
        runCatching { tts?.stop() }
        runCatching { tts?.shutdown() }
        tts = null
        ready = false
        playing = false
        twoX = false
        streamActive = false
        streamPos = 0
        scanPos = 0
        streamOutstanding = 0
    }

    // ---- 流式朗读 ----

    /**
     * 开始流式朗读：从 [fullText] 开头读起，已生成的句子立刻入队。
     * 之后每收到一段增量，就调用 [appendStream] 传入「当前全文」。
     */
    fun startStream(fullText: String) {
        synchronized(lock) {
            lastError = null
            if (!ready) {
                pendingStreamText = fullText
                initLocked()
                return
            }
            beginStreamLocked(fullText)
        }
    }

    /**
     * 追加增量：传「当前全文」即可（内部用 [streamPos] 算新增部分，不会重复读）。
     * 只在流式会话活跃时生效；用户已点停止则忽略，不会自动续播。
     */
    fun appendStream(fullText: String) {
        synchronized(lock) {
            if (!streamActive) return
            pumpLocked(fullText, first = false)
            // 模型还在出字就不算卡住：重置空转计时
            armWatchdogLocked()
            drainStateLocked()
        }
    }

    /**
     * 生成结束：把最后不足一句的尾巴也读出来，然后关闭流式会话。
     * 已入队的句子会继续播完，播完才回调状态变化。
     */
    fun finishStream(fullText: String) {
        synchronized(lock) {
            if (!streamActive) return
            val end = fullText.length.coerceAtLeast(0)
            if (end > streamPos) {
                val tail = fullText.substring(streamPos, end)
                streamPos = end
                if (!TtsChunker.inCodeBlock(fullText, end)) {
                    val clean = TtsChunker.clean(tail)
                    if (clean.isNotEmpty()) enqueueLocked(clean, first = false)
                }
            }
            streamActive = false
            cancelWatchdogLocked()
            if (streamOutstanding == 0) {
                playing = false
                twoX = false
            }
            drainStateLocked()
        }
    }

    private fun beginStreamLocked(fullText: String) {
        runCatching { tts?.stop() }
        streamActive = true
        streamPos = 0
        scanPos = 0
        streamOutstanding = 0
        minLenDynamic = LEN_QUEUED
        twoX = false
        playing = true
        pumpLocked(fullText, first = true)
        armWatchdogLocked()
        drainStateLocked()
    }

    /** 从 [streamPos] 起找断点，把成句的部分逐个入队；[first] 为 true 时首句用 FLUSH。 */
    private fun pumpLocked(text: String, first: Boolean) {
        if (tts == null) return
        // 从「已提交位置」和「上次空扫位置」中较后的那个开始，长文本不会平方级退化
        var from = if (scanPos > streamPos) scanPos else streamPos
        var flushed = !first
        while (true) {
            val segStart = streamPos
            // 首句宽口径（有逗号就播，尽快出声），之后合并到 10 字再切，避免一句一顿
            val minLen = if (segStart == 0) 0 else minLenDynamic
            val br = TtsChunker.findBreak(text, from, segStart, minLen)
            if (br < 0) {
                scanPos = text.length
                break
            }
            val seg = text.substring(streamPos, br)
            from = br
            streamPos = br
            scanPos = br
            // 代码块整段跳过：读出来全是符号
            if (TtsChunker.inCodeBlock(text, br)) continue
            val clean = TtsChunker.clean(seg)
            if (clean.isEmpty()) continue
            enqueueLocked(clean, first = !flushed)
            flushed = true
        }
    }

    private fun enqueueLocked(clean: String, first: Boolean) {
        val t = tts ?: return
        streamSeq++
        val id = "s$streamSeq"
        val mode = if (first) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
        val ok = runCatching {
            t.speak(clean, mode, null, id) == TextToSpeech.SUCCESS
        }.getOrDefault(false)
        if (ok) {
            streamOutstanding++
            playing = true
        } else {
            lastError = "朗读启动失败（检查系统 TTS 设置与引擎可见性）"
        }
    }

    // 切句、代码块判定、单句清洗都在 [TtsChunker] 里（纯函数，有单测覆盖）。

    // ---- 共用 ----

    private fun startLocked(text: String, twoX: Boolean) {
        this.twoX = twoX
        if (!ready) {
            pendingText = text
            initLocked()
            return
        }
        speakLocked(text)
    }

    private fun initLocked() {
        tts = TextToSpeech(appContext) { status ->
            synchronized(lock) {
                if (status != TextToSpeech.SUCCESS) {
                    lastError = "TTS 引擎初始化失败（可在系统设置里检查文字转语音）"
                    tts = null
                    playing = false
                    streamActive = false
                    drainStateLocked()
                    return@TextToSpeech
                }
                tts?.setOnUtteranceProgressListener(progressListener)
                if (!trySetLangLocked(Locale.SIMPLIFIED_CHINESE) &&
                    !trySetLangLocked(Locale.TRADITIONAL_CHINESE) &&
                    !trySetLangLocked(Locale.getDefault())
                ) {
                    lastError = "TTS 引擎无可用中文语音"
                    streamActive = false
                    drainStateLocked()
                    return@TextToSpeech
                }
                ready = true
                // 就绪前排队的流式朗读优先补播
                val ps = pendingStreamText
                pendingStreamText = null
                if (ps != null) {
                    beginStreamLocked(ps)
                    return@TextToSpeech
                }
                val t = pendingText
                pendingText = null
                if (t != null) speakLocked(t)
                else drainStateLocked()
            }
        }
    }

    private fun trySetLangLocked(locale: Locale): Boolean {
        val r = runCatching { tts?.setLanguage(locale) }.getOrNull()
        return r == TextToSpeech.LANG_AVAILABLE ||
            r == TextToSpeech.LANG_COUNTRY_AVAILABLE ||
            r == TextToSpeech.LANG_COUNTRY_VAR_AVAILABLE
    }

    /** 从头开始播报；QUEUE_FLUSH 会打断当前的，旧 utterance 的收尾走 onStop（默认空实现），不影响新状态。 */
    private fun speakLocked(text: String) {
        val t = tts ?: return
        val utterance = (++curUtterance).toString()
        runCatching { t.setSpeechRate(if (twoX) 2.0f else 1.0f) }
        playing = runCatching {
            t.speak(text, TextToSpeech.QUEUE_FLUSH, null, utterance) == TextToSpeech.SUCCESS
        }.getOrDefault(false)
        if (!playing) lastError = "朗读启动失败（检查系统 TTS 设置与引擎可见性）"
        drainStateLocked()
    }

    private fun stopLocked() {
        runCatching { tts?.stop() }
        playing = false
        twoX = false
        streamActive = false
        streamPos = 0
        scanPos = 0
        streamOutstanding = 0
        pendingStreamText = null
        cancelWatchdogLocked()
        drainStateLocked()
    }

    private fun drainStateLocked() {
        val cb = onStateChanged
        main.post { cb?.invoke() }
    }

    /**
     * 空转看门狗：队列已经播空、模型却迟迟不出新内容时主动收尾。
     * 否则按钮会一直挂在「停止」上，看起来像卡死。每次收到新内容都会重置计时。
     */
    private val idleWatchdog = Runnable {
        synchronized(lock) {
            if (streamActive && streamOutstanding == 0) {
                streamActive = false
                playing = false
                twoX = false
                drainStateLocked()
            }
        }
    }

    private fun armWatchdogLocked() {
        main.removeCallbacks(idleWatchdog)
        main.postDelayed(idleWatchdog, STALL_MS)
    }

    private fun cancelWatchdogLocked() {
        main.removeCallbacks(idleWatchdog)
    }

    private companion object {
        /** 队列空且这么久没有新内容，判定模型卡住，结束本次流式朗读。 */
        const val STALL_MS = 8000L
        /** 队列里还排着货：可以攒长一点再切，句子更完整、听感更连贯。 */
        const val LEN_QUEUED = 14
        /** 队列已被播空（模型比朗读慢）：门槛压到最低，下一个短句赶紧出声，别让用户干等。 */
        const val LEN_STARVING = 6
    }

    private val progressListener = object : UtteranceProgressListener() {
        override fun onStart(utteranceId: String?) = Unit

        override fun onDone(utteranceId: String?) {
            synchronized(lock) {
                val id = utteranceId ?: return
                if (id.startsWith("s")) {
                    if (streamOutstanding > 0) streamOutstanding--
                    when {
                        // 队列空了但还在流式：模型比朗读慢，门槛压到最低，下一个短句赶紧出声
                        streamOutstanding == 0 && streamActive -> {
                            minLenDynamic = LEN_STARVING
                            armWatchdogLocked()
                        }
                        // 队列里排着货：模型跟得上，攒长一点再切，求连贯
                        streamOutstanding >= 2 -> minLenDynamic = LEN_QUEUED
                        // 队列空了且已经不在流式：整段读完了
                        streamOutstanding == 0 -> {
                            playing = false
                            twoX = false
                            drainStateLocked()
                        }
                        // 还剩一句在播，不用动
                    }
                } else if (playing && id == curUtterance.toString()) {
                    playing = false
                    twoX = false
                    drainStateLocked()
                }
            }
        }

        @Deprecated("Deprecated in Java")
        override fun onError(utteranceId: String?) = onDone(utteranceId)
    }
}
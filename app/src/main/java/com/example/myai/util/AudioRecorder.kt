package com.example.myai.util

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import java.io.File
import java.io.RandomAccessFile
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 录音器：直接录成 WAV（单声道 / 16bit）。
 *
 * 为什么不用 MediaRecorder 录 m4a：接口的 input_audio 只收 wav 与 mp3，
 * 录成 m4a 还得再转一道；用 AudioRecord 拿裸 PCM 自己拼 44 字节 WAV 头，
 * 落地即可发送。
 *
 * 采样率与降噪都读「高级功能」里的设置：
 *  - 采样率 16000 / 44100。识别引擎内部基本都会重采样到 16k，所以 44100 提升的主要是留档音质，
 *    代价是文件约 2.8 倍；
 *  - 降噪同时挂 AEC（回声消除）、NS（噪声抑制）、AGC（自动增益），并改用 VOICE_COMMUNICATION
 *    音源，让系统走通话那条处理链，嘈杂环境比裸 MIC 稳。
 */
class AudioRecorder(private val context: Context) {

    companion object {
        /** 单条语音体积上限，和附件解析那边的 8MB 上限对齐（base64 会再涨 1.33 倍） */
        private const val MAX_BYTES = 7L * 1024 * 1024

        /** 按采样率算最长能录多少秒，免得录满 2 分钟才发现超限 */
        fun maxSecondsFor(sampleRate: Int): Int {
            val bytesPerSec = sampleRate * 2L   // 单声道 16bit
            return minOf(180, (MAX_BYTES / bytesPerSec).toInt()).coerceAtLeast(10)
        }
    }

    val sampleRate: Int = runCatching {
        com.example.myai.data.Store.config.audioSampleRate
    }.getOrDefault(16000).let { if (it == 44100) 44100 else 16000 }

    val noiseSuppress: Boolean = runCatching {
        com.example.myai.data.Store.config.audioNoiseSuppress
    }.getOrDefault(true)

    val maxSeconds: Int = maxSecondsFor(sampleRate)

    private var record: AudioRecord? = null
    private var worker: Thread? = null
    private val stopped = AtomicBoolean(false)
    private var target: File? = null
    private var aec: AcousticEchoCanceler? = null
    private var ns: NoiseSuppressor? = null
    private var agc: AutomaticGainControl? = null

    @Volatile
    var startedAt: Long = 0L
        private set

    /** 失败原因：界面直接显示它，"录音失败"太笼统，用户没法自查 */
    @Volatile
    var lastError: String? = null
        private set

    val isRecording: Boolean get() = record != null

    fun elapsedSeconds(): Int {
        val s = startedAt
        return if (s == 0L) 0 else ((System.currentTimeMillis() - s) / 1000).toInt()
    }

    @SuppressLint("MissingPermission")
    fun start(): File {
        check(record == null) { "已经在录音了" }
        lastError = null
        val dir = File(context.filesDir, "audio").apply { if (!exists()) mkdirs() }
        val f = File(dir, "rec_${UUID.randomUUID().toString().replace("-", "").take(10)}.wav")
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        require(minBuf > 0) { "当前设备不支持 ${sampleRate}Hz 录音，请把采样率改回 16000" }
        // 开降噪时优先走通话音源：系统会套上回声消除与噪声抑制，比裸 MIC 干净；
        // 少数机型不认这个音源，回退 MIC，别让录音直接失败。
        val sources = if (noiseSuppress)
            intArrayOf(MediaRecorder.AudioSource.VOICE_COMMUNICATION, MediaRecorder.AudioSource.MIC)
        else intArrayOf(MediaRecorder.AudioSource.MIC)
        var rec: AudioRecord? = null
        for (src in sources) {
            val r = runCatching {
                AudioRecord(
                    src, sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                    maxOf(minBuf * 2, sampleRate)
                )
            }.getOrNull() ?: continue
            if (r.state == AudioRecord.STATE_INITIALIZED) { rec = r; break }
            runCatching { r.release() }
        }
        requireNotNull(rec) { "麦克风初始化失败，可能被其他应用占用" }
        if (noiseSuppress) attachEffects(rec)
        stopped.set(false)
        target = f
        record = rec
        // 先落一个空头，录完再回填长度；中途被杀也留得下一个能打开的文件
        f.writeBytes(header(0))
        runCatching { rec.startRecording() }.onFailure {
            releaseAll()
            f.delete()
            throw IllegalStateException("开始录音失败：${it.message ?: "未知原因"}")
        }
        startedAt = System.currentTimeMillis()
        worker = Thread {
            val buf = ByteArray(8192)
            try {
                java.io.FileOutputStream(f, true).use { out ->
                    while (!stopped.get()) {
                        val n = rec.read(buf, 0, buf.size)
                        if (n <= 0) continue
                        out.write(buf, 0, n)
                        if (elapsedSeconds() >= maxSeconds) break
                    }
                }
            } catch (e: Exception) {
                lastError = "录音中断：${e.message ?: e.javaClass.simpleName}"
            }
        }.apply { isDaemon = true; start() }
        return f
    }

    /** 三个音效各自可能不被设备支持（create 返回 null），分开 runCatching，坏一个不影响别的。 */
    private fun attachEffects(rec: AudioRecord) {
        runCatching {
            if (AcousticEchoCanceler.isAvailable()) {
                aec = AcousticEchoCanceler.create(rec.audioSessionId)?.apply { enabled = true }
            }
        }
        runCatching {
            if (NoiseSuppressor.isAvailable()) {
                ns = NoiseSuppressor.create(rec.audioSessionId)?.apply { enabled = true }
            }
        }
        runCatching {
            if (AutomaticGainControl.isAvailable()) {
                agc = AutomaticGainControl.create(rec.audioSessionId)?.apply { enabled = true }
            }
        }
    }

    /** 停止并回填 WAV 头；没录到东西时返回 null，并把原因写进 [lastError]。 */
    fun stop(): File? {
        val rec = record ?: return null
        stopped.set(true)
        runCatching { rec.stop() }
        runCatching { worker?.join(1500) }
        worker = null
        releaseAll()
        startedAt = 0L
        val f = target ?: return null
        target = null
        return runCatching {
            val dataLen = (f.length() - 44).toInt()
            if (dataLen <= 0) {
                lastError = lastError ?: "麦克风没有捕获到声音，检查是否被其他应用占用或权限被收回"
                f.delete()
                return@runCatching null
            }
            // 每秒字节数的一半 = 约 0.5 秒；低于它基本是误触，直接丢
            if (dataLen < sampleRate) {
                lastError = "录音只有 ${dataLen * 1000L / (sampleRate * 2)} 毫秒，太短了"
                f.delete()
                return@runCatching null
            }
            RandomAccessFile(f, "rw").use { raf ->
                raf.seek(0)
                raf.write(header(dataLen))
            }
            f
        }.getOrNull()
    }

    /** 放弃这次录音并清理文件（用户点取消）。 */
    fun cancel() {
        stop()?.delete()
    }

    private fun releaseAll() {
        listOfNotNull(aec, ns, agc).forEach { e -> runCatching { e.release() } }
        aec = null; ns = null; agc = null
        record?.let { r -> runCatching { r.release() } }
        record = null
    }

    private fun header(dataLen: Int): ByteArray {
        val h = ByteArray(44)
        fun putStr(off: Int, s: String) {
            for (i in s.indices) h[off + i] = s[i].code.toByte()
        }
        fun putInt(off: Int, v: Int) {
            h[off] = (v and 0xff).toByte()
            h[off + 1] = ((v shr 8) and 0xff).toByte()
            h[off + 2] = ((v shr 16) and 0xff).toByte()
            h[off + 3] = ((v shr 24) and 0xff).toByte()
        }
        fun putShort(off: Int, v: Int) {
            h[off] = (v and 0xff).toByte()
            h[off + 1] = ((v shr 8) and 0xff).toByte()
        }
        putStr(0, "RIFF")
        putInt(4, 36 + dataLen)
        putStr(8, "WAVE")
        putStr(12, "fmt ")
        putInt(16, 16)              // fmt 块长度
        putShort(20, 1)             // PCM
        putShort(22, 1)             // 单声道
        putInt(24, sampleRate)      // 采样率
        putInt(28, sampleRate * 2)  // 字节率 = 采样率 × 声道 × 位宽/8
        putShort(32, 2)             // 块对齐
        putShort(34, 16)            // 位宽
        putStr(36, "data")
        putInt(40, dataLen)
        return h
    }
}
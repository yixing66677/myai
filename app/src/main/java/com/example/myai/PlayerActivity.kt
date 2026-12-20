package com.example.myai

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.MediaPlayer
import android.media.PlaybackParams
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Button
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import com.example.myai.data.DownloadSaver
import java.io.File
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * 音频播放器全屏界面：播放/暂停、进度拖动、倍速（0.75/1/1.25/1.5/2）、下载到公共下载目录。
 * 音频来源可以是 MCP 工具返回的音频，也可以是内置 TTS 合成的语音文件。
 */
class PlayerActivity : Activity() {

    companion object {
        private const val EXTRA_PATH = "path"
        private const val EXTRA_NAME = "name"
        private const val EXTRA_MIME = "mime"

        fun open(context: Context, path: String, name: String?, mime: String?) {
            val i = Intent(context, PlayerActivity::class.java)
            i.putExtra(EXTRA_PATH, path)
            i.putExtra(EXTRA_NAME, name)
            i.putExtra(EXTRA_MIME, mime)
            context.startActivity(i)
        }
    }

    private var player: MediaPlayer? = null
    private var playing = false
    private var speedIndex = 1
    private val speeds = floatArrayOf(0.75f, 1f, 1.25f, 1.5f, 2f)
    private val handler = Handler(Looper.getMainLooper())

    private lateinit var seek: SeekBar
    private lateinit var playBtn: Button
    private lateinit var speedBtn: Button
    private lateinit var timeLabel: TextView
    private var durationMs = 0L

    private val tick = object : Runnable {
        override fun run() {
            player?.let {
                if (playing) seek.progress = it.currentPosition.coerceIn(0, seek.max)
                timeLabel.text = "${fmt(it.currentPosition.toLong())} / ${fmt(durationMs)}"
            }
            handler.postDelayed(this, 500)
        }
    }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        val path = intent.getStringExtra(EXTRA_PATH)
        if (path == null) { finish(); return }
        val file = File(path)
        if (!file.exists()) {
            Toast.makeText(this, "音频文件不存在或已被清理", Toast.LENGTH_SHORT).show()
            finish(); return
        }

        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()

        val name = intent.getStringExtra(EXTRA_NAME)?.takeIf { it.isNotBlank() } ?: file.name
        val mime = intent.getStringExtra(EXTRA_MIME)?.takeIf { it.isNotBlank() } ?: "audio/wav"

        seek = SeekBar(this)
        playBtn = Button(this).apply { text = "播放" }
        speedBtn = Button(this).apply { text = "1.0×" }
        val downloadBtn = Button(this).apply { text = "下载" }
        timeLabel = TextView(this).apply {
            textSize = 13f
            gravity = android.view.Gravity.CENTER
            setPadding(0, dp(8), 0, dp(8))
        }
        val title = TextView(this).apply {
            text = name
            textSize = 16f
            gravity = android.view.Gravity.CENTER
            setPadding(0, 0, 0, dp(12))
        }
        val controls = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER
            addView(playBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(speedBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(downloadBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(28), dp(20), dp(20))
            addView(title)
            addView(seek)
            addView(timeLabel)
            addView(controls)
        }
        setContentView(root)

        player = MediaPlayer.create(this, Uri.fromFile(file))
        if (player == null) {
            Toast.makeText(this, "无法播放该音频格式", Toast.LENGTH_SHORT).show()
            finish(); return
        }
        durationMs = player!!.duration.coerceAtLeast(0).toLong()
        seek.max = durationMs.toInt()
        player?.setOnCompletionListener {
            playing = false
            playBtn.text = "播放"
            seek.progress = seek.max
        }

        playBtn.setOnClickListener { toggle() }
        speedBtn.setOnClickListener { cycleSpeed() }
        downloadBtn.setOnClickListener { download(file, mime) }
        handler.post(tick)
    }

    private fun toggle() {
        val p = player ?: return
        if (playing) {
            p.pause()
            playing = false
            playBtn.text = "播放"
        } else {
            p.start()
            playing = true
            playBtn.text = "暂停"
        }
    }

    private fun cycleSpeed() {
        speedIndex = (speedIndex + 1) % speeds.size
        val sp = speeds[speedIndex]
        runCatching {
            val base = player?.playbackParams ?: PlaybackParams()
            player?.playbackParams = base.setSpeed(sp)
        }
        speedBtn.text = String.format(Locale.US, "%.2g×", sp)
        Toast.makeText(this, "倍速 ${String.format(Locale.US, "%.2g", sp)}", Toast.LENGTH_SHORT).show()
    }

    private fun download(file: File, mime: String) {
        Thread {
            val ok = runCatching {
                val bytes = file.readBytes()
                val ext = file.extension.ifBlank { "wav" }
                DownloadSaver.save(this, DownloadSaver.timestampName("audio", ext), mime, bytes)
            }.getOrDefault(false)
            runOnUiThread {
                Toast.makeText(this, if (ok) "已下载到 Download/myai/tpsp" else "下载失败", Toast.LENGTH_SHORT).show()
            }
        }.start()
    }

    private fun fmt(ms: Long): String {
        if (ms <= 0) return "00:00"
        val m = TimeUnit.MILLISECONDS.toMinutes(ms)
        val s = TimeUnit.MILLISECONDS.toSeconds(ms) % 60
        return String.format(Locale.US, "%02d:%02d", m, s)
    }

    override fun onDestroy() {
        handler.removeCallbacks(tick)
        runCatching { player?.stop() }
        runCatching { player?.release() }
        player = null
        super.onDestroy()
    }
}

package com.example.myai

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Base64
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.example.myai.data.Attachment
import com.example.myai.data.MsgRole
import com.example.myai.data.ModelConfig
import com.example.myai.data.SessionMessage
import com.example.myai.data.Store
import com.example.myai.net.ApiException
import com.example.myai.net.ChatApi
import com.example.myai.ui.Markdown
import com.example.myai.ui.ScreenAskView
import com.example.myai.util.AttachmentParser
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.math.abs

/** 屏幕录制授权由 MainActivity 在前台弹窗后写入；悬浮球截图走 MediaProjection，不依赖无障碍服务。 */
object ProjectionToken {
    @Volatile
    var resultCode = 0

    @Volatile
    var data: Intent? = null
}

/**
 * 「屏幕提问」悬浮球。
 *
 * 前三个工具保持原选区提问流程；第四个「AI 搜题」只把整屏截图交给模型，
 * 结果在独立悬浮结果窗里显示可折叠思考和正文，不跳转 MyAI 主界面。
 */
class FloatingBallService : Service() {

    companion object {
        @Volatile
        var instance: FloatingBallService? = null
            private set

        val isRunning: Boolean get() = instance != null

        private const val CHANNEL_ID = "screen_ask_ball"
        private const val NOTIF_ID = 9531
        private const val ACTION_STOP = "com.example.myai.STOP_BALL"
        private const val MODE_AI_ASK = "com.example.myai.MODE_AI_ASK"
        private const val MODE_AI_ASK_NOTHINK = "com.example.myai.MODE_AI_ASK_NOTHINK"
        private const val MODE_MULTI_ARM = "com.example.myai.MODE_MULTI_ARM"
        private const val MODE_MULTI_SEND = "com.example.myai.MODE_MULTI_SEND"
        private const val MODE_MULTI_CANCEL = "com.example.myai.MODE_MULTI_CANCEL"
        private const val MODE_DELETE_PENDING = "com.example.myai.MODE_DELETE_PENDING"
        private const val MODE_CLOSE_BALL = "com.example.myai.MODE_CLOSE_BALL"
        private const val MAX_PENDING_AI_IMAGES = 9

        fun start(context: Context) {
            ContextCompat.startForegroundService(context, Intent(context, FloatingBallService::class.java))
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, FloatingBallService::class.java))
        }
    }

    private lateinit var wm: WindowManager
    private var ballRoot: View? = null
    private var ballParams: WindowManager.LayoutParams? = null
    private var panelRoot: View? = null
    private var panelParams: WindowManager.LayoutParams? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val handler = Handler(Looper.getMainLooper())

    private var resultPanel: LinearLayout? = null
    private var resultParams: WindowManager.LayoutParams? = null
    private var projection: MediaProjection? = null
    private var imageReader: ImageReader? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var reasoningHeader: TextView? = null
    private var reasoningBox: LinearLayout? = null
    private var reasoningView: TextView? = null
    private var bodyContainer: LinearLayout? = null
    private var statusView: TextView? = null
    private var resultJob: Job? = null
    private var resultCall: Call? = null
    private var restoreChip: View? = null
    private var lastModel: ModelConfig? = null
    private var lastAttachments: List<Attachment> = emptyList()
    private var lastOcrTexts: List<String> = emptyList()
    private var lastNoThinking = false
    /** 上一次请求时用户补充的纠错说明，重试时沿用。 */
    private var lastUserHint = ""
    /** 结果窗底部的补充说明输入框。 */
    private var retryHintInput: EditText? = null
    /** 当前是否正在生成回答；决定页脚是否显示「停止」。 */
    private var generating = false
    /**
     * 请求序号：每次发起 +1，[liveSeq] 指向仍然拥有界面的那一次。
     * 停止或重试时把 liveSeq 置 0，旧请求的迟到回调就不会再改写界面。
     */
    private var requestSeq = 0
    @Volatile private var liveSeq = 0
    private var stopButton: TextView? = null
    private var frameDeferred: CompletableDeferred<Unit>? = null
    private var multiArmed = false
    private var pendingModel: ModelConfig? = null
    /** 多图批次是否按“不思考”发送：由最后一次用哪个入口截图决定。 */
    private var pendingNoThinking = false
    private val pendingAttachments = mutableListOf<Attachment>()
    private val pendingOcrTexts = mutableListOf<String>()
    private var panelDragStartX = 0f
    private var panelDragStartY = 0f
    private var panelStartX = 0
    private var panelStartY = 0
    private var panelDragMoved = false
    private var resizeStartX = 0f
    private var resizeStartY = 0f
    private var resizeStartW = 0
    private var resizeStartH = 0

    private val resultLock = Any()
    private val reasoningBuf = StringBuilder()
    private val bodyBuf = StringBuilder()
    private var reasoningExpanded = false

    private val density by lazy { resources.displayMetrics.density }
    private fun dp(v: Int) = (v * density).toInt()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        createChannel()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIF_ID,
                buildNotification(),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(NOTIF_ID, buildNotification())
        }
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        showBall()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    override fun onDestroy() {
        closeResultPanel()
        releaseProjection()
        instance = null
        hidePanel()
        hideBall()
        scope.cancel()
        super.onDestroy()
    }

    // ---- 通知 ----

    private fun createChannel() {
        val mgr = getSystemService(NotificationManager::class.java)
        if (mgr.getNotificationChannel(CHANNEL_ID) == null) {
            val ch = NotificationChannel(CHANNEL_ID, "屏幕提问", NotificationManager.IMPORTANCE_MIN)
            ch.setShowBadge(false)
            mgr.createNotificationChannel(ch)
        }
    }

    private fun buildNotification(): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, FloatingBallService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("屏幕提问悬浮球运行中")
            .setContentText("点悬浮球可圈选提问")
            .setSmallIcon(R.mipmap.ic_launcher)
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(open)
            .addAction(0, "关闭悬浮球", stop)
            .build()
    }

    // ---- 悬浮球 ----

    private fun showBall() {
        if (ballRoot != null) return

        val ball = FrameLayout(this).apply {
            setBackgroundResource(R.drawable.bg_ask_ball)
        }
        ball.addView(
            ImageView(this).apply {
                setImageResource(R.drawable.ic_screen_ask)
                layoutParams = FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER)
            }
        )

        val lp = WindowManager.LayoutParams(
            dp(42), dp(42),
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            val dm: DisplayMetrics = resources.displayMetrics
            x = ballParams?.x ?: (dm.widthPixels - dp(72))
            y = ballParams?.y ?: (dm.heightPixels * 0.58f).toInt()
        }
        ballParams = lp

        var downRawX = 0f
        var downRawY = 0f
        var startX = 0
        var startY = 0
        var moved = false

        ball.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    downRawX = e.rawX; downRawY = e.rawY
                    startX = lp.x; startY = lp.y
                    moved = false
                    true
                }

                android.view.MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downRawX
                    val dy = e.rawY - downRawY
                    if (!moved && (abs(dx) > dp(6) || abs(dy) > dp(6))) {
                        moved = true
                        hidePanel()
                    }
                    if (moved) {
                        val dm: DisplayMetrics = resources.displayMetrics
                        lp.x = (startX + dx.toInt()).coerceIn(-dp(8), dm.widthPixels - dp(36))
                        lp.y = (startY + dy.toInt()).coerceIn(0, dm.heightPixels - dp(42))
                        runCatching { wm.updateViewLayout(ball, lp) }
                    }
                    true
                }

                android.view.MotionEvent.ACTION_UP -> {
                    if (!moved) togglePanel()
                    true
                }

                else -> true
            }
        }

        runCatching { wm.addView(ball, lp) }
        ballRoot = ball
    }

    private fun hideBall() {
        ballRoot?.let { runCatching { wm.removeView(it) } }
        ballRoot = null
    }

    /** 供 [ScreenAskActivity] 调用：全屏作答期间把球收起来，免得压在选区上。 */
    fun setBallVisible(visible: Boolean) {
        if (visible) showBall() else hideBall()
    }

    // ---- 展开的工具 ----

    private fun togglePanel() {
        if (panelRoot != null) hidePanel() else showPanel()
    }

    private fun showPanel() {
        val lp = ballParams ?: return
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        fun tool(label: String, mode: String) {
            panel.addView(
                TextView(this).apply {
                    text = label
                    setTextColor(Color.WHITE)
                    textSize = 13f
                    gravity = Gravity.CENTER
                    setBackgroundResource(R.drawable.bg_ask_tool)
                    setPadding(dp(16), dp(9), dp(16), dp(9))
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = dp(8) }
                    setOnClickListener { onTool(mode) }
                }
            )
        }
        tool("圈选提问", ScreenAskView.MODE_CIRCLE)
        tool("拉框提问", ScreenAskView.MODE_RECT)
        tool("全屏提问", ScreenAskView.MODE_FULL)
        tool("AI 搜题", MODE_AI_ASK)
        tool("不思考 AI 搜题", MODE_AI_ASK_NOTHINK)
        tool("多图 AI 搜题", MODE_MULTI_ARM)
        if (multiArmed) {
            val n = pendingCount()
            tool(if (pendingNoThinking) "✓ 不思考发送（$n）" else "✓ 发送（$n）", MODE_MULTI_SEND)
            tool("↩ 删除上一张", MODE_DELETE_PENDING)
            tool("✕ 取消多图", MODE_MULTI_CANCEL)
            addPendingPreview(panel)
        }
        tool("关闭悬浮球", MODE_CLOSE_BALL)

        panel.measure(
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        )
        val pw = panel.measuredWidth
        val ph = panel.measuredHeight

        val plp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (lp.x - pw - dp(6)).coerceAtLeast(dp(2))
            y = (lp.y + (dp(42) - ph) / 2).coerceAtLeast(dp(2))
        }
        runCatching { wm.addView(panel, plp) }
        panelRoot = panel
        panelParams = plp
    }

    private fun hidePanel() {
        panelRoot?.let { runCatching { wm.removeView(it) } }
        panelRoot = null
        panelParams = null
    }

    // ---- 工具分发 ----

    private fun onTool(mode: String) {
        when (mode) {
            MODE_MULTI_ARM -> armMultiAsk()
            MODE_MULTI_SEND -> sendMultiAsk()
            MODE_MULTI_CANCEL -> cancelMultiAsk()
            MODE_DELETE_PENDING -> deleteLastPending()
            MODE_CLOSE_BALL -> stopSelf()
            MODE_AI_ASK -> if (multiArmed) capturePendingAiImage() else startAiAsk()
            MODE_AI_ASK_NOTHINK -> if (multiArmed) capturePendingAiImage(noThinking = true) else startAiAsk(noThinking = true)
            else -> startAsk(mode)
        }
    }

    private fun pendingCount() = pendingAttachments.size + pendingOcrTexts.size

    private fun modelReady(model: ModelConfig?): Boolean {
        if (model == null || model.modelId.isBlank()) return false
        return model.isLocal || (model.baseUrl.isNotBlank() && model.apiKey.isNotBlank())
    }

    private fun clearPendingAiImages() {
        pendingAttachments.clear()
        pendingOcrTexts.clear()
        pendingModel = null
        pendingNoThinking = false
    }

    // ---- 前三个：保持原选区提问流程 ----

    private fun startAsk(mode: String) {
        hidePanel()
        hideRestoreChip()
        hideBall()
        scope.launch {
            delay(260)
            val bmp = runCatching { captureProjectionRaw() }.getOrNull()
            if (bmp == null) {
                showBall()
                Toast.makeText(this@FloatingBallService, "截屏失败：请回到 App 重新允许屏幕录制，或当前界面禁止截屏", Toast.LENGTH_LONG).show()
                return@launch
            }
            val dir = File(cacheDir, "screen_ask").apply { mkdirs() }
            val f = File(dir, "screen_${System.currentTimeMillis()}.jpg")
            val ok = withContext(Dispatchers.IO) {
                runCatching { f.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 95, it) } }.isSuccess
            }
            if (!ok) {
                showBall()
                Toast.makeText(this@FloatingBallService, "截图保存失败", Toast.LENGTH_SHORT).show()
                return@launch
            }
            startActivity(
                Intent(this@FloatingBallService, ScreenAskActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    putExtra(ScreenAskActivity.EXTRA_IMAGE, f.absolutePath)
                    putExtra(ScreenAskActivity.EXTRA_MODE, mode)
                }
            )
        }
    }

    // ---- 第四个：AI 搜题悬浮结果窗 ----

    private fun startAiAsk(noThinking: Boolean = false) {
        hidePanel()
        closeResultPanel()
        hideBall()
        resultJob = scope.launch {
            delay(260)
            val bmp = runCatching { captureProjectionRaw() }.getOrNull()
            if (bmp == null) {
                showBall()
                Toast.makeText(this@FloatingBallService, "截屏失败：请回到 App 重新允许屏幕录制，或当前界面禁止截屏", Toast.LENGTH_LONG).show()
                return@launch
            }

            val pickedModel = pickModel()
            if (!modelReady(pickedModel)) {
                runCatching { bmp.recycle() }
                showResultPanel("尚未配置可用模型")
                return@launch
            }
            val model = pickedModel!!

            // AI 搜题只带当前屏幕内容，不补聊天历史；视觉模型发截图，非视觉模型走本机 OCR 文本。
            val vision = model.supportVision
            var attachment: Attachment? = null
            var ocrText: String? = null
            withContext(Dispatchers.IO) {
                if (vision) {
                    val scaled = scaleDown(bmp)
                    val baos = ByteArrayOutputStream()
                    scaled.compress(Bitmap.CompressFormat.JPEG, 88, baos)
                    val bytes = baos.toByteArray()
                    attachment = Attachment(
                        fileName = "screen.jpg",
                        size = bytes.size.toLong(),
                        isImage = true,
                        mediaType = "image/jpeg",
                        base64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
                    )
                } else {
                    ocrText = AttachmentParser.recognizeText(bmp)
                }
            }
            runCatching { bmp.recycle() }

            if (!vision && ocrText.isNullOrBlank()) {
                showResultPanel("OCR 未识别到屏幕文字，当前模型不支持视觉")
                return@launch
            }

            // 截图完成后就把悬浮球恢复回来；悬浮球只在截屏瞬间隐藏，不随结果请求一直消失。
            showBall()
            sendAiRequest(model, listOfNotNull(attachment), listOfNotNull(ocrText), noThinking)
        }
    }

    // ---- 多图 AI 搜题：先暂存多张截图，点 ✓ 后一起发给模型 ----

    private fun armMultiAsk() {
        val model = pickModel()
        if (!modelReady(model)) {
            Toast.makeText(this, "尚未配置可用模型，不能开启多图 AI 搜题", Toast.LENGTH_LONG).show()
            return
        }
        clearPendingAiImages()
        pendingModel = model
        multiArmed = true
        hidePanel()
        showBall()
        Toast.makeText(
            this,
            "多图收集已开启：点 AI 搜题逐张暂存（点不思考 AI 搜题则整批不思考发送），完成后打开悬浮球点 ✓ 发送；最多 ${MAX_PENDING_AI_IMAGES} 张",
            Toast.LENGTH_LONG
        ).show()
    }

    private fun capturePendingAiImage(noThinking: Boolean = false) {
        hidePanel()
        hideRestoreChip()
        if (pendingCount() >= MAX_PENDING_AI_IMAGES) {
            showBall()
            Toast.makeText(this, "最多暂存 ${MAX_PENDING_AI_IMAGES} 张截图", Toast.LENGTH_LONG).show()
            return
        }
        val pickedModel = pendingModel ?: pickModel()
        if (!modelReady(pickedModel)) {
            showBall()
            Toast.makeText(this, "尚未配置可用模型", Toast.LENGTH_LONG).show()
            return
        }
        val model = pickedModel!!
        pendingModel = model
        hideBall()
        scope.launch {
            delay(260)
            val bmp = runCatching { captureProjectionRaw() }.getOrNull()
            if (bmp == null) {
                showBall()
                Toast.makeText(this@FloatingBallService, "截屏失败：请回到 App 重新允许屏幕录制，或当前界面禁止截屏", Toast.LENGTH_LONG).show()
                return@launch
            }

            val vision = model.supportVision
            var capturedAttachment: Attachment? = null
            var capturedOcr: String? = null
            withContext(Dispatchers.IO) {
                if (vision) {
                    capturedAttachment = compressScreenAttachment(bmp)
                } else {
                    capturedOcr = AttachmentParser.recognizeText(bmp)
                }
            }
            runCatching { bmp.recycle() }

            if (!vision && capturedOcr.isNullOrBlank()) {
                showBall()
                Toast.makeText(this@FloatingBallService, "这一张 OCR 没识别到文字，未暂存", Toast.LENGTH_LONG).show()
                return@launch
            }
            capturedAttachment?.let { pendingAttachments.add(it) }
            capturedOcr?.let { pendingOcrTexts.add(it) }
            // 以最近一次截图用的入口为准：用“不思考”截的这批就按不思考发
            pendingNoThinking = noThinking
            showBall()
            Toast.makeText(
                this@FloatingBallService,
                "已暂存 ${pendingCount()} 张${if (noThinking) "（不思考）" else ""}；打开悬浮球可 ✓ 发送或 ✕ 取消",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private fun sendMultiAsk() {
        if (pendingCount() == 0) {
            Toast.makeText(this, "还没有暂存截图", Toast.LENGTH_SHORT).show()
            return
        }
        val pickedModel = pendingModel ?: pickModel()
        if (!modelReady(pickedModel)) {
            Toast.makeText(this, "尚未配置可用模型", Toast.LENGTH_LONG).show()
            return
        }
        val model = pickedModel!!
        val attachments = pendingAttachments.toList()
        val ocrTexts = pendingOcrTexts.toList()
        val noThinking = pendingNoThinking
        clearPendingAiImages()
        multiArmed = false
        hidePanel()
        closeResultPanel()
        hideBall()
        resultJob = scope.launch {
            delay(150)
            sendAiRequest(model, attachments, ocrTexts, noThinking)
        }
    }

    private fun cancelMultiAsk() {
        clearPendingAiImages()
        multiArmed = false
        hidePanel()
        showBall()
        Toast.makeText(this, "已取消多图 AI 搜题", Toast.LENGTH_SHORT).show()
    }

    private fun deleteLastPending() {
        if (pendingCount() == 0) {
            Toast.makeText(this, "还没有暂存截图", Toast.LENGTH_SHORT).show()
            return
        }
        if (pendingAttachments.isNotEmpty()) {
            pendingAttachments.removeAt(pendingAttachments.lastIndex)
        } else {
            pendingOcrTexts.removeAt(pendingOcrTexts.lastIndex)
        }
        if (pendingCount() == 0) {
            multiArmed = false
            pendingModel = null
        }
        hidePanel()
        showBall()
        showPanel()
        Toast.makeText(this, "已删除上一张", Toast.LENGTH_SHORT).show()
    }

    private fun addPendingPreview(panel: LinearLayout) {
        if (pendingCount() == 0) return
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(6), 0, dp(6))
        }
        pendingAttachments.forEachIndexed { index, attachment ->
            val thumb = pendingThumb(attachment)
            if (thumb != null) {
                row.addView(ImageView(this).apply {
                    setImageBitmap(thumb)
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    layoutParams = LinearLayout.LayoutParams(dp(36), dp(36)).apply {
                        marginEnd = dp(6)
                    }
                })
            } else {
                row.addView(pendingChip("图${index + 1}"))
            }
        }
        pendingOcrTexts.forEachIndexed { index, _ ->
            row.addView(pendingChip("文${pendingAttachments.size + index + 1}"))
        }
        panel.addView(HorizontalScrollView(this).apply { addView(row) })
    }

    private fun pendingChip(text: String): TextView = TextView(this).apply {
        this.text = text
        textSize = 12f
        setTextColor(Color.BLACK)
        setPadding(dp(10), dp(8), dp(10), dp(8))
        background = GradientDrawable().apply {
            setColor(0xFFEEEEEE.toInt())
            cornerRadius = dp(8).toFloat()
        }
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(36)).apply {
            marginEnd = dp(6)
        }
    }

    private fun pendingThumb(attachment: Attachment): Bitmap? = runCatching {
        val base64 = attachment.base64 ?: return@runCatching null
        val bytes = Base64.decode(base64, Base64.DEFAULT or Base64.NO_WRAP)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 1000) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
    }.getOrNull()

    private suspend fun sendAiRequest(
        model: ModelConfig,
        attachments: List<Attachment>,
        ocrTexts: List<String>,
        noThinking: Boolean = false,
        userHint: String = ""
    ) {
        lastModel = model
        lastAttachments = attachments.toList()
        lastOcrTexts = ocrTexts.toList()
        lastNoThinking = noThinking
        lastUserHint = userHint.trim()
        val mySeq = ++requestSeq
        liveSeq = mySeq

        val hasImages = attachments.any { it.isImage }
        val initialStatus = when {
            model.isLocal -> "正在启动本地模型…"
            hasImages -> "正在识别截图…"
            else -> "正在整理屏幕文字…"
        }
        showResultPanel(if (noThinking) "$initialStatus（不思考）" else initialStatus)
        setGenerating(true)

        val hintBlock = lastUserHint.takeIf { it.isNotBlank() }?.let {
            "\n\n用户对上一次回答的补充说明（这是用户本人的纠正或提示，优先级高于你的判断，请据此重新作答）：\n$it"
        } ?: ""
        val messageText = if (model.supportVision) {
            val multiImageHint = if (attachments.size > 1) "\n本次包含多张连续截图，请按截图顺序合并理解题目。" else ""
            MainActivity.AI_ASK_PROMPT + multiImageHint + hintBlock
        } else {
            val ocrBlock = ocrTexts.mapIndexed { index, text ->
                "【第${index + 1}张屏幕识别文字】\n$text"
            }.joinToString("\n\n")
            "当前模型不支持视觉，下面是本机 OCR 从当前屏幕提取到的文字；请只依据这些文字辅导。\n" +
                MainActivity.AI_ASK_PROMPT + hintBlock + "\n" + ocrBlock
        }
        val message = SessionMessage(
            role = MsgRole.User,
            text = messageText,
            attachments = attachments.toMutableList()
        )

        try {
            val answer = ChatApi.complete(
                baseUrl = model.baseUrl.trim(),
                apiKey = model.apiKey.trim(),
                modelId = model.modelId.trim(),
                window = listOf(message),
                systemPrompt = "",
                maxTokens = model.outputLimit,
                proxyUrl = Store.config.proxy,
                reasoningWire = model.reasoningEffort,
                reasoningStyle = model.reasoningStyle,
                onReasoning = { delta ->
                    if (liveSeq == mySeq) {
                        synchronized(resultLock) { reasoningBuf.append(delta) }
                        postUi { if (liveSeq == mySeq) updateReasoningUi() }
                    }
                },
                onContent = { delta ->
                    if (liveSeq == mySeq) {
                        synchronized(resultLock) { bodyBuf.append(delta) }
                        postUi { if (liveSeq == mySeq) updateBodyUi() }
                    }
                },
                temperature = model.temperature,
                noThinking = noThinking,
                presencePenalty = model.presencePenalty,
                frequencyPenalty = model.frequencyPenalty,
                registerCall = { resultCall = it }
            )
            if (liveSeq != mySeq) return
            synchronized(resultLock) {
                bodyBuf.setLength(0)
                bodyBuf.append(answer)
            }
            postUi {
                if (liveSeq != mySeq) return@postUi
                statusView?.text = if (answer.isBlank()) "模型返回为空" else if (noThinking) "完成（不思考）" else "完成"
                if (answer.isBlank()) bodyBuf.append("模型没有返回内容，请换一张截图或点重试。")
                updateReasoningUi()
                updateBodyUi()
            }
        } catch (e: CancellationException) {
            postUi { if (liveSeq == mySeq) finishStopped() }
            throw e
        } catch (e: Exception) {
            if (liveSeq != mySeq) {
                // 已被停止或被新的重试取代，旧请求的失败不该覆盖当前界面
            } else {
                val message = friendlyError(e)
                postUi {
                    if (liveSeq != mySeq) return@postUi
                    statusView?.text = "请求失败"
                    bodyContainer?.removeAllViews()
                    bodyContainer?.addView(errorTextView(message))
                }
            }
        } finally {
            if (liveSeq == mySeq) {
                resultCall = null
                postUi { setGenerating(false) }
            }
        }
    }

    /** 停止后的收尾：保留已生成的内容，只改状态并恢复页脚按钮。 */
    private fun finishStopped() {
        statusView?.text = "已停止（已保留已生成的内容）"
        setGenerating(false)
        updateReasoningUi()
        updateBodyUi()
    }

    /** 生成中显示「停止」；结束后隐藏，避免误点。 */
    private fun setGenerating(on: Boolean) {
        generating = on
        stopButton?.visibility = if (on) View.VISIBLE else View.GONE
    }

    /** 用户点「停止」：只中断这一条请求，保留已流出的内容。 */
    private fun stopGenerating() {
        if (!generating) {
            Toast.makeText(this, "当前没有正在生成的回答", Toast.LENGTH_SHORT).show()
            return
        }
        // 先让这次请求失去界面的“所有权”，之后它迟到的回调一律不生效
        liveSeq = 0
        statusView?.text = "正在停止…"
        val call = resultCall
        resultCall = null
        if (call != null) {
            runCatching { call.cancel() }
            postUi { finishStopped() }
        } else {
            // 还没发出请求（截图/OCR 阶段）：直接取消协程
            runCatching { resultJob?.cancel() }
            finishStopped()
        }
    }

    private fun friendlyError(e: Throwable): String = when (e) {
        is ApiException -> when (e.code) {
            401, 403 -> "登录或模型权限失败：API Key 或模型权限有误"
            404 -> "模型不存在或接口地址不可用"
            429 -> "请求过于频繁，请稍后重试"
            500, 502, 503, 504 -> "模型服务暂时不可用"
            0 -> e.body.ifBlank { "本地模型启动失败，请检查模型文件" }
            else -> "模型请求失败（HTTP ${e.code}）"
        }
        is SocketTimeoutException -> "请求超时，请检查网络或本地模型状态"
        is UnknownHostException -> "网络地址无法解析，请检查网络或代理设置"
        is IOException -> "网络连接失败，请检查网络"
        else -> e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
    }

    private fun errorTextView(message: String): TextView = TextView(this).apply {
        text = message
        textSize = 13f
        setTextColor(Color.BLACK)
        setLineSpacing(4f, 1f)
    }

    private fun actionButton(text: String, onClick: () -> Unit): TextView = TextView(this).apply {
        this.text = text
        textSize = 13f
        setTextColor(Color.BLACK)
        setPadding(dp(10), dp(4), dp(10), dp(4))
        setOnClickListener { onClick() }
    }

    private fun copyAnswer() {
        val text = synchronized(resultLock) { bodyBuf.toString().trim() }
        if (text.isBlank()) {
            Toast.makeText(this, "暂时没有可复制的答案", Toast.LENGTH_SHORT).show()
            return
        }
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("AI 搜题答案", text))
        Toast.makeText(this, "答案已复制", Toast.LENGTH_SHORT).show()
    }

    private fun retryLastRequest() {
        val model = lastModel
        if (model == null) {
            Toast.makeText(this, "没有可重试的上次请求", Toast.LENGTH_SHORT).show()
            return
        }
        val attachments = lastAttachments
        val ocrTexts = lastOcrTexts
        val noThinking = lastNoThinking
        // 用户在底部输入框写的纠正说明，跟截图一起再发一次
        val hint = retryHintInput?.text?.toString()?.trim().orEmpty()
        hideHintKeyboard()
        // 让旧请求失去界面所有权，再把它的连接断掉
        liveSeq = 0
        runCatching { resultCall?.cancel() }
        resultCall = null
        resultJob?.cancel()
        resultJob = scope.launch { sendAiRequest(model, attachments, ocrTexts, noThinking, hint) }
    }

    /** 输入框收起键盘，并把悬浮窗恢复成不可聚焦，避免抢走返回键和输入焦点。 */
    private fun hideHintKeyboard() {
        val input = retryHintInput ?: return
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        runCatching { imm?.hideSoftInputFromWindow(input.windowToken, 0) }
        input.clearFocus()
        setResultPanelFocusable(false)
    }

    private fun showHintKeyboard(input: EditText) {
        setResultPanelFocusable(true)
        input.post {
            input.requestFocus()
            input.post {
                val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                runCatching { imm?.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT) }
            }
        }
    }

    private fun setResultPanelFocusable(focusable: Boolean) {
        val lp = resultParams ?: return
        val panel = resultPanel ?: return
        val notFocusable = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        val want = if (focusable) lp.flags and notFocusable.inv() else lp.flags or notFocusable
        if (want == lp.flags) return
        lp.flags = want
        runCatching { wm.updateViewLayout(panel, lp) }
    }

    private fun updateBodyUi() {
        val container = bodyContainer ?: return
        val text = synchronized(resultLock) { bodyBuf.toString() }
        container.removeAllViews()
        if (text.isBlank()) return
        val segments = Markdown.parseSegments(text)
        if (segments.isEmpty()) {
            container.addView(plainBodyTextView(text))
            return
        }
        segments.forEach { seg ->
            when {
                seg.isCode -> container.addView(codeBodyTextView(seg.text))
                seg.table != null -> container.addView(tableBodyTextView(seg.table!!))
                else -> container.addView(plainBodyTextView(Markdown.render(seg.text, null)))
            }
        }
    }

    private fun plainBodyTextView(text: CharSequence): TextView = TextView(this).apply {
        this.text = text
        textSize = 13f
        setTextColor(Color.BLACK)
        setLineSpacing(4f, 1f)
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(6) }
    }

    private fun codeBodyTextView(code: String): TextView = TextView(this).apply {
        text = code
        typeface = Typeface.MONOSPACE
        textSize = 12f
        setTextColor(Color.BLACK)
        background = GradientDrawable().apply {
            setColor(0xFFF0F0F0.toInt())
            cornerRadius = dp(8).toFloat()
        }
        setPadding(dp(10), dp(8), dp(10), dp(8))
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(6) }
    }

    private fun tableBodyTextView(table: com.example.myai.ui.Table): TextView = TextView(this).apply {
        val rows = listOf(table.header) + table.rows
        text = rows.joinToString("\n") { row -> row.joinToString(" | ") }
        typeface = Typeface.MONOSPACE
        textSize = 12f
        setTextColor(Color.BLACK)
        setLineSpacing(4f, 1f)
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(6) }
    }

    private suspend fun compressScreenAttachment(bmp: Bitmap): Attachment = withContext(Dispatchers.IO) {
        val scaled = scaleDown(bmp)
        val baos = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.JPEG, 88, baos)
        val bytes = baos.toByteArray()
        Attachment(
            fileName = "screen.jpg",
            size = bytes.size.toLong(),
            isImage = true,
            mediaType = "image/jpeg",
            base64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
        )
    }

    private fun pickModel(): ModelConfig? {
        val key = Store.config.selectedModel1
        if (key.isNotBlank()) {
            val i = key.indexOf('\n')
            val name = if (i >= 0) key.substring(0, i) else key
            val id = if (i >= 0) key.substring(i + 1) else ""
            Store.models.firstOrNull { it.displayName == name && it.modelId == id && !it.localVision }
                ?.let { return it }
        }
        return Store.models.firstOrNull {
            !it.localVision && it.modelId.isNotBlank() && (it.isLocal || it.apiKey.isNotBlank())
        }
    }

    private fun ensureProjection(): Boolean {
        if (projection != null) return true
        val token = ProjectionToken.data ?: return false
        val mgr = getSystemService(MediaProjectionManager::class.java) ?: return false
        val mp = runCatching { mgr.getMediaProjection(ProjectionToken.resultCode, token) }.getOrNull()
            ?: return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            mp.registerCallback(object : MediaProjection.Callback() {}, handler)
        }

        val dm = resources.displayMetrics
        val width = dm.widthPixels
        val height = dm.heightPixels
        val reader = runCatching {
            ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        }.getOrNull() ?: run {
            runCatching { mp.stop() }
            return false
        }
        frameDeferred = CompletableDeferred()
        reader.setOnImageAvailableListener({ _ ->
            frameDeferred?.complete(Unit)
        }, handler)
        val vd = runCatching {
            mp.createVirtualDisplay(
                "MyAI-Screen",
                width,
                height,
                dm.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                reader.surface,
                null,
                null
            )
        }.getOrNull()
        if (vd == null) {
            reader.close()
            runCatching { mp.stop() }
            return false
        }

        projection = mp
        imageReader = reader
        virtualDisplay = vd
        return true
    }

    private suspend fun captureProjectionRaw(): Bitmap? {
        if (!ensureProjection()) return null
        withTimeoutOrNull(1200) { frameDeferred?.await() }
        repeat(30) {
            val image = imageReader?.acquireLatestImage()
            if (image != null) {
                val bmp = runCatching { imageToBitmap(image) }.getOrNull()
                image.close()
                if (bmp != null) return bmp
            }
            delay(50)
        }
        return null
    }

    private fun imageToBitmap(image: Image): Bitmap? {
        val plane = image.planes.firstOrNull() ?: return null
        val buffer = plane.buffer
        buffer.rewind()
        val pixelStride = plane.pixelStride.coerceAtLeast(1)
        val stridePx = (plane.rowStride / pixelStride).coerceAtLeast(image.width)
        val full = Bitmap.createBitmap(stridePx, image.height, Bitmap.Config.ARGB_8888)
        full.copyPixelsFromBuffer(buffer)
        return if (stridePx == image.width) full else Bitmap.createBitmap(full, 0, 0, image.width, image.height)
    }

    private fun releaseProjection() {
        runCatching { virtualDisplay?.release() }
        runCatching { imageReader?.close() }
        runCatching { projection?.stop() }
        virtualDisplay = null
        imageReader = null
        projection = null
        frameDeferred = null
    }

    private fun scaleDown(src: Bitmap): Bitmap {
        val maxEdge = maxOf(src.width, src.height)
        if (maxEdge <= 1560) return src
        val s = 1560f / maxEdge
        return Bitmap.createScaledBitmap(
            src,
            (src.width * s).toInt().coerceAtLeast(1),
            (src.height * s).toInt().coerceAtLeast(1),
            true
        )
    }

    private fun overlayType(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE

    // ---- 悬浮结果窗 ----

    private fun postUi(block: () -> Unit) {
        handler.post(block)
    }

    private fun showResultPanel(status: String) {
        postUi {
            hideRestoreChip()
            ensureResultPanel()
            synchronized(resultLock) {
                reasoningBuf.setLength(0)
                bodyBuf.setLength(0)
            }
            reasoningExpanded = false
            statusView?.text = status
            updateReasoningUi()
            updateBodyUi()
        }
    }

    private fun ensureResultPanel() {
        if (resultPanel != null) return

        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        val bg = GradientDrawable()
        bg.setColor(0xF2FFFFFF.toInt())
        bg.cornerRadius = dp(12).toFloat()
        bg.setStroke(dp(1), Color.parseColor("#DDDDDD"))
        panel.background = bg

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val title = TextView(this).apply {
            text = "AI 搜题"
            setTextColor(Color.BLACK)
            textSize = 15f
            setTypeface(typeface, Typeface.BOLD)
        }
        val spacer = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
        }
        val minimize = TextView(this).apply {
            text = "—"
            setTextColor(Color.BLACK)
            textSize = 18f
            setPadding(dp(12), 0, dp(6), 0)
            contentDescription = "最小化结果窗"
            setOnClickListener { minimizeResultPanel() }
        }
        val close = TextView(this).apply {
            text = "✕"
            setTextColor(Color.RED)
            textSize = 16f
            setPadding(dp(12), 0, dp(12), 0)
            setOnClickListener {
                closeResultPanel()
                showBall()
            }
        }
        header.addView(title)
        header.addView(spacer)
        header.addView(minimize)
        header.addView(close)
        panel.addView(header)

        header.setOnTouchListener { _, e ->
            val lp = resultParams ?: return@setOnTouchListener true
            val panel = resultPanel ?: return@setOnTouchListener true
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    panelDragMoved = false
                    panelDragStartX = e.rawX
                    panelDragStartY = e.rawY
                    panelStartX = lp.x
                    panelStartY = lp.y
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - panelDragStartX
                    val dy = e.rawY - panelDragStartY
                    if (!panelDragMoved && (abs(dx) > dp(6) || abs(dy) > dp(6))) panelDragMoved = true
                    if (panelDragMoved) {
                        val dm = resources.displayMetrics
                        val panelW = if (lp.width > 0) lp.width else dm.widthPixels
                        lp.x = (panelStartX + dx.toInt()).coerceIn(-panelW + dp(48), dm.widthPixels - dp(48))
                        lp.y = (panelStartY + dy.toInt()).coerceIn(0, dm.heightPixels - dp(48))
                        runCatching { wm.updateViewLayout(panel, lp) }
                    }
                    true
                }

                else -> true
            }
        }

        statusView = TextView(this).apply {
            textSize = 11f
            setTextColor(Color.GRAY)
            setPadding(0, dp(6), 0, dp(2))
        }
        panel.addView(statusView)

        reasoningHeader = TextView(this).apply {
            textSize = 13f
            setTextColor(Color.BLACK)
            setPadding(0, dp(4), 0, dp(2))
            setOnClickListener {
                reasoningExpanded = !reasoningExpanded
                updateReasoningUi()
            }
        }
        panel.addView(reasoningHeader)

        reasoningBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        val reasoningScroll = ScrollView(this)
        reasoningView = TextView(this).apply {
            textSize = 12f
            setTextColor(Color.GRAY)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        reasoningScroll.addView(reasoningView)
        reasoningBox?.addView(reasoningScroll)
        panel.addView(reasoningBox, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(160)))

        val scroll = ScrollView(this)
        bodyContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        scroll.addView(bodyContainer)
        panel.addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))

        val footer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        val grip = TextView(this).apply {
            text = "⤡"
            setTextColor(Color.GRAY)
            textSize = 18f
            setPadding(dp(10), dp(2), dp(2), dp(2))
            contentDescription = "拖动右下角调整悬浮窗大小"
        }
        grip.setOnTouchListener { _, e ->
            val lp = resultParams ?: return@setOnTouchListener true
            val panel = resultPanel ?: return@setOnTouchListener true
            val dm = resources.displayMetrics
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    resizeStartX = e.rawX
                    resizeStartY = e.rawY
                    resizeStartW = if (lp.width > 0) lp.width else dm.widthPixels
                    resizeStartH = if (lp.height > 0) lp.height else dp(300)
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val newW = (resizeStartW + (e.rawX - resizeStartX).toInt())
                        .coerceIn(dp(150), dm.widthPixels - dp(8))
                    val newH = (resizeStartH + (e.rawY - resizeStartY).toInt())
                        .coerceIn(dp(100), dm.heightPixels - dp(8))
                    lp.width = newW
                    lp.height = newH
                    runCatching { wm.updateViewLayout(panel, lp) }
                    true
                }

                else -> true
            }
        }
        val stop = actionButton("停止") { stopGenerating() }.apply {
            visibility = if (generating) View.VISIBLE else View.GONE
        }
        stopButton = stop
        // 补充说明输入框：模型答错时在这里写纠正，点「重试」会连截图一起再发一次
        val hintInput = EditText(this).apply {
            hint = "答错了？在这里补充"
            textSize = 12f
            setTextColor(Color.BLACK)
            setHintTextColor(Color.GRAY)
            maxLines = 1
            isSingleLine = true
            setPadding(dp(8), 0, dp(8), 0)
            background = GradientDrawable().apply {
                setColor(0xFFF2F2F2.toInt())
                cornerRadius = dp(8).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(0, dp(30), 1f).apply {
                marginEnd = dp(6)
            }
            if (lastUserHint.isNotBlank()) setText(lastUserHint)
            setOnClickListener { showHintKeyboard(this) }
            setOnFocusChangeListener { view, hasFocus ->
                if (hasFocus) showHintKeyboard(view as EditText) else hideHintKeyboard()
            }
            setOnKeyListener { _, keyCode, event ->
                if (keyCode == android.view.KeyEvent.KEYCODE_BACK && event.action == android.view.KeyEvent.ACTION_UP) {
                    hideHintKeyboard()
                    true
                } else {
                    false
                }
            }
        }
        retryHintInput = hintInput
        footer.addView(hintInput)
        footer.addView(stop)
        footer.addView(actionButton("复制") { copyAnswer() })
        footer.addView(actionButton("重试") { retryLastRequest() })
        footer.addView(grip)
        panel.addView(footer)

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            dp(300),
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            y = dp(28)
        }
        wm.addView(panel, lp)
        resultPanel = panel
        resultParams = lp
    }

    private fun updateReasoningUi() {
        val text = synchronized(resultLock) { reasoningBuf.toString() }
        val has = text.isNotBlank()
        reasoningHeader?.visibility = if (has) View.VISIBLE else View.GONE
        reasoningHeader?.text = if (reasoningExpanded) "🧠 思考 ▾" else "🧠 思考 ▸"
        reasoningBox?.visibility = if (has && reasoningExpanded) View.VISIBLE else View.GONE
        reasoningView?.text = text
    }

    private fun minimizeResultPanel() {
        hideResultPanelView()
        showRestoreChip()
    }

    private fun restoreResultPanel() {
        hideRestoreChip()
        ensureResultPanel()
        updateReasoningUi()
        updateBodyUi()
        // 最小化期间请求可能还在跑：恢复时按真实状态决定「停止」是否露出
        setGenerating(generating)
    }

    private fun hideResultPanelView() {
        resultPanel?.let { runCatching { wm.removeView(it) } }
        resultPanel = null
        reasoningHeader = null
        reasoningBox = null
        reasoningView = null
        bodyContainer = null
        statusView = null
        stopButton = null
    }

    private fun showRestoreChip() {
        if (restoreChip != null) return
        val chip = TextView(this).apply {
            text = "AI"
            setTextColor(Color.WHITE)
            textSize = 13f
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            val bg = GradientDrawable()
            bg.setColor(0xFF1976D2.toInt())
            bg.cornerRadius = dp(19).toFloat()
            background = bg
            setOnClickListener { restoreResultPanel() }
        }
        val lp = WindowManager.LayoutParams(
            dp(38), dp(38),
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = dp(8)
            y = dp(120)
        }
        runCatching { wm.addView(chip, lp) }
        restoreChip = chip
    }

    private fun hideRestoreChip() {
        restoreChip?.let { runCatching { wm.removeView(it) } }
        restoreChip = null
    }

    private fun closeResultPanel() {
        liveSeq = 0
        requestSeq = 0
        generating = false
        stopButton = null
        retryHintInput = null
        lastUserHint = ""
        resultJob?.cancel()
        resultCall?.cancel()
        resultCall = null
        hideRestoreChip()
        resultPanel?.let { runCatching { wm.removeView(it) } }
        resultPanel = null
        resultParams = null
        reasoningHeader = null
        reasoningBox = null
        reasoningView = null
        bodyContainer = null
        statusView = null
    }
}

package com.example.myai

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Typeface
import android.media.ExifInterface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.ScaleGestureDetector
import android.view.View
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.FileOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.example.myai.databinding.ActivityCameraBinding
import java.io.File
import java.io.FileOutputStream
import java.util.Locale

/**
 * App 内自建拍照/录像界面，替掉「只能从相册选」的缺口。
 *
 * 版面按需求做过减法：顶部只留关闭与闪光灯，去掉滤镜/EV/更多；底部只留拍照与视频两档，
 * 去掉街拍、人像标签。拍完先进确认页，可重拍；点「使用」才把文件路径回传给调用方。
 */
class CameraActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_PATH = "captured_path"
        const val EXTRA_IS_VIDEO = "captured_is_video"

        /** 单段录像上限，防止误触录出几百 MB 的临时文件 */
        private const val MAX_RECORD_MS = 60_000L

        /** 临时拍摄文件的保留时长：超过这个时间的遗留文件在下次进入时清掉 */
        private const val STALE_MS = 60L * 60 * 1000

        fun intent(context: Context): Intent = Intent(context, CameraActivity::class.java)
    }

    private lateinit var b: ActivityCameraBinding

    private var cameraProvider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var imageCapture: ImageCapture? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var recording: Recording? = null

    private var lensFacing = CameraSelector.LENS_FACING_BACK
    private var videoMode = false
    private var torchOn = false

    /** 本次拍摄产物；点「使用」才回传，点「重拍」直接删掉。 */
    private var pendingFile: File? = null
    private var pendingIsVideo = false

    private val mainHandler = Handler(Looper.getMainLooper())
    private var recordStartMs = 0L
    private val tick = object : Runnable {
        override fun run() {
            val elapsed = System.currentTimeMillis() - recordStartMs
            b.tvTimer.text = String.format(Locale.US, "%02d:%02d", elapsed / 60000, elapsed / 1000 % 60)
            mainHandler.postDelayed(this, 500)
        }
    }

    private val askCamera = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            startCamera()
        } else {
            Toast.makeText(this, "没有相机权限，拍不了照片", Toast.LENGTH_LONG).show()
            finish()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityCameraBinding.inflate(layoutInflater)
        setContentView(b.root)
        applySystemBarInsets()

        cleanStaleFiles()

        b.btnClose.setOnClickListener { finish() }
        b.btnShutter.setOnClickListener { if (videoMode) toggleRecord() else takePhoto() }
        b.btnFlip.setOnClickListener { flipLens() }
        b.btnFlash.setOnClickListener { toggleTorch() }
        b.zoomBar.onZoomChange = { ratio -> runCatching { camera?.cameraControl?.setZoomRatio(ratio) } }
        setupPinchZoom()
        b.tabPhoto.setOnClickListener { if (videoMode) switchMode(false) }
        b.tabVideo.setOnClickListener { if (!videoMode) switchMode(true) }
        b.btnRetake.setOnClickListener { backToCamera() }
        b.btnUse.setOnClickListener { deliver() }

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startCamera()
        } else {
            askCamera.launch(Manifest.permission.CAMERA)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        mainHandler.removeCallbacks(tick)
        runCatching { recording?.stop() }
        recording = null
        runCatching { cameraProvider?.unbindAll() }
        // 只删没被采用的这一张；已回传的文件交给系统缓存回收，不能在这里删
        pendingFile?.delete()
        pendingFile = null
    }

    // ---- 目录与清理 ----

    /**
     * 整屏取景会顶到状态栏与手势条底下，控制条必须让开这两块，否则关闭/闪光灯会被时间图标压住。
     * 每次都设绝对值，避免多次回调时 padding 越加越大。
     */
    private fun applySystemBarInsets() {
        val d = resources.displayMetrics.density
        val padTop = (16 * d).toInt()
        val padBottomCtrl = (18 * d).toInt()
        val padBottomReview = (38 * d).toInt()
        // 底部黑区（档位 56 + 快门 96 + 模式 35 + 上下 padding）里的档位行中心离屏幕底约 177dp
        val zoomLift = (153 * d).toInt()
        ViewCompat.setOnApplyWindowInsetsListener(b.root) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            b.topBar.setPadding(padTop, padTop + bars.top, padTop, 0)
            b.ctrlBar.setPadding(0, 0, 0, padBottomCtrl + bars.bottom)
            b.reviewBar.setPadding(0, 0, 0, padBottomReview + bars.bottom)
            // 手势条抬高黑区，档位条要跟着一起抬，否则会掉进快门那一行
            (b.zoomBar.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
                lp.bottomMargin = zoomLift + bars.bottom
                b.zoomBar.layoutParams = lp
            }
            insets
        }
    }

    /**
     * 预览画布上双指捏合直接改倍率，跟原生相机一样；同时把档位条同步到新倍率。
     */
    private fun setupPinchZoom() {
        val detector = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val state = camera?.cameraInfo?.zoomState?.value ?: return false
                val next = (state.zoomRatio * detector.scaleFactor)
                    .coerceIn(state.minZoomRatio, state.maxZoomRatio)
                runCatching { camera?.cameraControl?.setZoomRatio(next) }
                b.zoomBar.setZoomSilently(next)
                return true
            }
        })
        b.preview.setOnTouchListener { _, event ->
            detector.onTouchEvent(event)
            true
        }
    }

    private fun captureDir(): File = File(cacheDir, "capture").apply { mkdirs() }

    /** 清掉上一次进来留下的临时文件，避免缓存目录越堆越大。 */
    private fun cleanStaleFiles() {
        val now = System.currentTimeMillis()
        runCatching {
            captureDir().listFiles()?.forEach { if (now - it.lastModified() > STALE_MS) it.delete() }
        }
    }

    // ---- 相机启动与用例绑定 ----

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            val provider = runCatching { future.get() }.getOrNull()
            if (provider == null) {
                Toast.makeText(this, "相机初始化失败，这台设备可能不支持", Toast.LENGTH_LONG).show()
                finish()
                return@addListener
            }
            cameraProvider = provider
            bindUseCases()
        }, ContextCompat.getMainExecutor(this))
    }

    /**
     * 拍照只用「预览+拍照」两路，录像只用「预览+录像」两路。
     * 三路同时绑定在部分机型上会直接失败，按模式分开绑更稳，代价是切换时轻微闪一下。
     */
    private fun bindUseCases(retryWithBack: Boolean = true) {
        val provider = cameraProvider ?: return
        val selector = CameraSelector.Builder().requireLensFacing(lensFacing).build()
        val preview = Preview.Builder().build().also { it.setSurfaceProvider(b.preview.surfaceProvider) }

        provider.unbindAll()
        val result = runCatching {
            if (videoMode) {
                val recorder = Recorder.Builder()
                    .setQualitySelector(
                        QualitySelector.fromOrderedList(
                            listOf(Quality.FHD, Quality.HD, Quality.SD),
                            FallbackStrategy.lowerQualityOrHigherThan(Quality.SD)
                        )
                    )
                    .build()
                val vc = VideoCapture.withOutput(recorder)
                camera = provider.bindToLifecycle(this, selector, preview, vc)
                videoCapture = vc
                imageCapture = null
            } else {
                val ic = ImageCapture.Builder()
                    .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                    .build()
                camera = provider.bindToLifecycle(this, selector, preview, ic)
                imageCapture = ic
                videoCapture = null
            }
        }

        if (result.isFailure) {
            val why = result.exceptionOrNull()?.message ?: "未知原因"
            if (retryWithBack && lensFacing != CameraSelector.LENS_FACING_BACK) {
                lensFacing = CameraSelector.LENS_FACING_BACK
                Toast.makeText(this, "这个摄像头不可用，已切回后置", Toast.LENGTH_SHORT).show()
                bindUseCases(retryWithBack = false)
            } else {
                Toast.makeText(this, "相机启动失败：$why", Toast.LENGTH_LONG).show()
                finish()
            }
            return
        }

        updateFlashUi()
        setupZoom()
    }

    // ---- 闪光灯 ----

    private fun toggleTorch() {
        val c = camera ?: return
        if (!c.cameraInfo.hasFlashUnit()) {
            Toast.makeText(this, "当前摄像头没有闪光灯", Toast.LENGTH_SHORT).show()
            return
        }
        torchOn = !torchOn
        runCatching { c.cameraControl.enableTorch(torchOn) }
        updateFlashUi()
    }

    private fun updateFlashUi() {
        val has = camera?.cameraInfo?.hasFlashUnit() == true
        b.btnFlash.alpha = if (has) 1f else 0.35f
        val lit = has && torchOn
        b.btnFlash.setBackgroundResource(if (lit) R.drawable.bg_cam_btn_on else R.drawable.bg_cam_btn)
        b.btnFlash.imageTintList = ColorStateList.valueOf(if (lit) Color.parseColor("#1F2329") else Color.WHITE)
        if (!has) {
            torchOn = false
            b.btnFlash.imageTintList = ColorStateList.valueOf(Color.WHITE)
            b.btnFlash.setBackgroundResource(R.drawable.bg_cam_btn)
        }
    }

    // ---- 变焦 ----

    /**
     * 档位与刻度盘的范围都跟着设备的真实能力走：给得到 0.6 才出现 0.6 档，
     * 给不到就不会出现点了没反应的假档位。
     */
    private fun setupZoom() {
        val state = camera?.cameraInfo?.zoomState?.value
        val minZ = state?.minZoomRatio ?: 1f
        val maxZ = state?.maxZoomRatio ?: 1f
        android.util.Log.d("CameraZoom", "min=$minZ max=$maxZ")
        b.zoomBar.configure(minZ, maxZ, 1f)
        runCatching { camera?.cameraControl?.setZoomRatio(1f) }
    }

    // ---- 前后摄像头 / 拍照与录像模式 ----

    private fun flipLens() {
        if (recording != null) {
            Toast.makeText(this, "录像中不能切换摄像头", Toast.LENGTH_SHORT).show()
            return
        }
        lensFacing = if (lensFacing == CameraSelector.LENS_FACING_BACK) {
            CameraSelector.LENS_FACING_FRONT
        } else {
            CameraSelector.LENS_FACING_BACK
        }
        torchOn = false
        bindUseCases()
    }

    private fun switchMode(toVideo: Boolean) {
        if (recording != null) return
        videoMode = toVideo
        b.tabPhoto.setTextColor(if (toVideo) Color.parseColor("#99FFFFFF") else Color.WHITE)
        b.tabPhoto.typeface = if (toVideo) Typeface.DEFAULT else Typeface.DEFAULT_BOLD
        b.tabVideo.setTextColor(if (toVideo) Color.WHITE else Color.parseColor("#99FFFFFF"))
        b.tabVideo.typeface = if (toVideo) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        b.btnShutter.setBackgroundResource(if (toVideo) R.drawable.bg_shutter_video else R.drawable.bg_shutter_photo)
        bindUseCases()
    }

    // ---- 拍照 ----

    private fun takePhoto() {
        val ic = imageCapture ?: return
        b.btnShutter.isEnabled = false
        val file = File(captureDir(), "IMG_" + System.currentTimeMillis() + ".jpg")
        val options = ImageCapture.OutputFileOptions.Builder(file).build()
        ic.takePicture(options, ContextCompat.getMainExecutor(this), object : ImageCapture.OnImageSavedCallback {
            override fun onImageSaved(outputFileResults: ImageCapture.OutputFileResults) {
                if (isFinishing || isDestroyed) return
                b.btnShutter.isEnabled = true
                // 解析附件那一侧不读 EXIF，这里先把方向摆正，否则竖着拍的照片进模型是躺倒的
                val fixed = runCatching { fixOrientation(file) }.getOrDefault(file)
                showReview(fixed, false)
            }

            override fun onError(exception: ImageCaptureException) {
                if (isFinishing || isDestroyed) return
                b.btnShutter.isEnabled = true
                file.delete()
                Toast.makeText(this@CameraActivity, "拍照失败：${exception.message}", Toast.LENGTH_SHORT).show()
            }
        })
    }

    /** 按 EXIF 方向把像素转正并写回同一文件，返回该文件。 */
    private fun fixOrientation(file: File): File {
        val exif = ExifInterface(file.absolutePath)
        val degrees = when (exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
            ExifInterface.ORIENTATION_ROTATE_90 -> 90f
            ExifInterface.ORIENTATION_ROTATE_180 -> 180f
            ExifInterface.ORIENTATION_ROTATE_270 -> 270f
            else -> 0f
        }
        if (degrees == 0f) return file

        val sample = decodeSampled(file, 2600)
        if (sample == null) {
            file.delete()
            return file
        }
        val matrix = Matrix().apply { postRotate(degrees) }
        val rotated = Bitmap.createBitmap(sample, 0, 0, sample.width, sample.height, matrix, true)
        FileOutputStream(file).use { rotated.compress(Bitmap.CompressFormat.JPEG, 92, it) }
        if (rotated !== sample) sample.recycle()
        rotated.recycle()
        return file
    }

    private fun decodeSampled(file: File, targetEdge: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= targetEdge || bounds.outHeight / (sample * 2) >= targetEdge) sample *= 2
        return BitmapFactory.decodeFile(file.absolutePath, BitmapFactory.Options().apply { inSampleSize = sample })
    }

    // ---- 录像 ----

    private fun toggleRecord() {
        val active = recording
        if (active != null) {
            active.stop()
            return
        }
        val vc = videoCapture ?: return
        val file = File(captureDir(), "VID_" + System.currentTimeMillis() + ".mp4")
        val options = FileOutputOptions.Builder(file).setDurationLimitMillis(MAX_RECORD_MS).build()
        recording = vc.output.prepareRecording(this, options).start(ContextCompat.getMainExecutor(this)) { event ->
            when (event) {
                is VideoRecordEvent.Start -> {
                    recordStartMs = System.currentTimeMillis()
                    b.tvTimer.visibility = View.VISIBLE
                    b.tvTimer.text = "00:00"
                    mainHandler.post(tick)
                }

                is VideoRecordEvent.Finalize -> {
                    mainHandler.removeCallbacks(tick)
                    if (isFinishing || isDestroyed) {
                        recording = null
                        return@start
                    }
                    b.tvTimer.visibility = View.GONE
                    recording = null
                    if (event.hasError()) {
                        file.delete()
                        Toast.makeText(this@CameraActivity, "录像没成功（错误码 ${event.error}）", Toast.LENGTH_SHORT).show()
                    } else {
                        showReview(file, true)
                    }
                }
            }
        }
    }

    // ---- 确认页 ----

    private fun showReview(file: File, isVideo: Boolean) {
        pendingFile?.delete()
        pendingFile = file
        pendingIsVideo = isVideo

        // PreviewView 用的是 SurfaceView，普通 View 盖不住它，只能把取景层隐藏起来
        b.camStage.visibility = View.INVISIBLE
        b.reviewWrap.visibility = View.VISIBLE

        if (isVideo) {
            b.reviewImage.visibility = View.GONE
            b.reviewVideo.visibility = View.VISIBLE
            b.reviewVideo.setVideoPath(file.absolutePath)
            b.reviewVideo.setOnPreparedListener { player ->
                player.isLooping = true
                b.reviewVideo.start()
            }
        } else {
            b.reviewVideo.visibility = View.GONE
            b.reviewImage.visibility = View.VISIBLE
            b.reviewImage.setImageBitmap(decodeSampled(file, 2400))
        }
    }

    private fun backToCamera() {
        pendingFile?.delete()
        pendingFile = null
        runCatching { b.reviewVideo.stopPlayback() }
        b.reviewVideo.visibility = View.GONE
        b.reviewImage.setImageDrawable(null)
        b.reviewImage.visibility = View.VISIBLE
        b.reviewWrap.visibility = View.GONE
        b.camStage.visibility = View.VISIBLE
    }

    private fun deliver() {
        val file = pendingFile ?: return
        setResult(
            RESULT_OK,
            Intent()
                .putExtra(EXTRA_PATH, file.absolutePath)
                .putExtra(EXTRA_IS_VIDEO, pendingIsVideo)
        )
        // 交接给调用方后不再由本页负责删除
        pendingFile = null
        finish()
    }
}
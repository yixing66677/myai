package com.example.myai

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.example.myai.databinding.ActivityScanBinding
import com.google.mlkit.vision.barcode.BarcodeScanner
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * 扫一扫：只做识码。
 *
 * 需求里砍掉了识物、识字、文档、翻译，所以这里只挂条码识别，识别到内容就带着文本返回，
 * 由调用方（浏览器）决定是直接打开网页还是弹窗展示。
 */
class ScanActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_TEXT = "scan_text"

        fun intent(context: Context): Intent = Intent(context, ScanActivity::class.java)
    }

    private lateinit var b: ActivityScanBinding

    private var cameraProvider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var analysis: ImageAnalysis? = null
    private var barcodeScanner: BarcodeScanner? = null
    private var executor: ExecutorService? = null

    private var torchOn = false

    @Volatile
    private var handled = false

    private val askCamera = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            startCamera()
        } else {
            Toast.makeText(this, "没有相机权限，扫不了码", Toast.LENGTH_LONG).show()
            finish()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityScanBinding.inflate(layoutInflater)
        setContentView(b.root)
        applySystemBarInsets()

        b.btnClose.setOnClickListener { finish() }
        b.btnTorch.setOnClickListener { toggleTorch() }
        b.btnZoom1.setOnClickListener { setZoom(1f) }
        b.btnZoom2.setOnClickListener { setZoom(2f) }
        b.btnZoom3.setOnClickListener { setZoom(3f) }

        // 只认条码：二维码、常见一维码、PDF417/DataMatrix/Aztec，不做识物识字文档翻译
        barcodeScanner = BarcodeScanning.getClient(
            BarcodeScannerOptions.Builder()
                .setBarcodeFormats(
                    Barcode.FORMAT_QR_CODE,
                    Barcode.FORMAT_DATA_MATRIX,
                    Barcode.FORMAT_AZTEC,
                    Barcode.FORMAT_PDF417,
                    Barcode.FORMAT_CODE_128,
                    Barcode.FORMAT_CODE_39,
                    Barcode.FORMAT_CODE_93,
                    Barcode.FORMAT_CODABAR,
                    Barcode.FORMAT_EAN_13,
                    Barcode.FORMAT_EAN_8,
                    Barcode.FORMAT_UPC_A,
                    Barcode.FORMAT_UPC_E,
                    Barcode.FORMAT_ITF
                )
                .build()
        )

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startCamera()
        } else {
            askCamera.launch(Manifest.permission.CAMERA)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        runCatching { analysis?.clearAnalyzer() }
        runCatching { cameraProvider?.unbindAll() }
        runCatching { executor?.shutdown() }
        runCatching { barcodeScanner?.close() }
    }

    /** 全屏取景会让控制条顶到状态栏/手势条下面，这里把两块让出来。 */
    private fun applySystemBarInsets() {
        val d = resources.displayMetrics.density
        val padTop = (16 * d).toInt()
        val padBottom = (64 * d).toInt()
        ViewCompat.setOnApplyWindowInsetsListener(b.root) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            b.topBar.setPadding(padTop, padTop + bars.top, padTop, 0)
            b.bottomBar.setPadding(0, 0, 0, padBottom + bars.bottom)
            insets
        }
    }

    /** 按设备的实际变焦上限决定露出几档，避免出现点了没反应的空档位。 */
    private fun setupZoom() {
        val max = camera?.cameraInfo?.zoomState?.value?.maxZoomRatio ?: 1f
        b.btnZoom2.visibility = if (max >= 1.9f) View.VISIBLE else View.GONE
        b.btnZoom3.visibility = if (max >= 2.9f) View.VISIBLE else View.GONE
        setZoom(1f)
    }

    private fun setZoom(ratio: Float) {
        runCatching { camera?.cameraControl?.setZoomRatio(ratio) }
        val level = when {
            ratio >= 2.9f -> 3
            ratio >= 1.9f -> 2
            else -> 1
        }
        for ((view, lv) in listOf(b.btnZoom1 to 1, b.btnZoom2 to 2, b.btnZoom3 to 3)) {
            val on = lv == level
            view.setBackgroundResource(if (on) R.drawable.bg_zoom_on else R.drawable.bg_zoom_off)
            view.setTextColor(if (on) Color.parseColor("#1F2329") else Color.WHITE)
        }
    }

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            val provider = runCatching { future.get() }.getOrNull()
            if (provider == null) {
                Toast.makeText(this, "相机初始化失败", Toast.LENGTH_LONG).show()
                finish()
                return@addListener
            }
            cameraProvider = provider
            bindAnalysis(provider)
        }, ContextCompat.getMainExecutor(this))
    }

    private fun bindAnalysis(provider: ProcessCameraProvider) {
        val preview = Preview.Builder().build().also { it.setSurfaceProvider(b.preview.surfaceProvider) }
        val pipeline = ImageAnalysis.Builder()
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .build()
        val worker = executor ?: Executors.newSingleThreadExecutor().also { executor = it }
        pipeline.setAnalyzer(worker) { proxy -> analyze(proxy) }

        val selector = CameraSelector.DEFAULT_BACK_CAMERA
        val bound = runCatching {
            provider.unbindAll()
            camera = provider.bindToLifecycle(this, selector, preview, pipeline)
            analysis = pipeline
        }
        if (bound.isFailure) {
            // 后置不可用时退到前置，平板/单摄设备上也能扫
            val fallback = runCatching {
                provider.unbindAll()
                pipeline.clearAnalyzer()
                val front = ImageAnalysis.Builder()
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()
                front.setAnalyzer(worker) { proxy -> analyze(proxy) }
                camera = provider.bindToLifecycle(this, CameraSelector.DEFAULT_FRONT_CAMERA, preview, front)
                analysis = front
            }
            if (fallback.isFailure) {
                Toast.makeText(this, "相机启动失败：${bound.exceptionOrNull()?.message}", Toast.LENGTH_LONG).show()
                finish()
                return
            }
        }
        updateTorchUi()
        setupZoom()
    }

    private fun analyze(proxy: ImageProxy) {
        if (handled) {
            proxy.close()
            return
        }
        val media = proxy.image
        val scanner = barcodeScanner
        if (media == null || scanner == null) {
            proxy.close()
            return
        }
        val image = InputImage.fromMediaImage(media, proxy.imageInfo.rotationDegrees)
        scanner.process(image)
            .addOnSuccessListener { codes ->
                if (handled) return@addOnSuccessListener
                val raw = codes.asSequence().mapNotNull { it.rawValue }.firstOrNull { it.isNotBlank() }
                if (raw != null) {
                    handled = true
                    onScanned(raw)
                }
            }
            .addOnCompleteListener { proxy.close() }
    }

    private fun onScanned(text: String) {
        runCatching {
            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            }
            vibrator.vibrate(VibrationEffect.createOneShot(60, VibrationEffect.DEFAULT_AMPLITUDE))
        }
        setResult(RESULT_OK, Intent().putExtra(EXTRA_TEXT, text))
        finish()
    }

    private fun toggleTorch() {
        val c = camera ?: return
        if (!c.cameraInfo.hasFlashUnit()) {
            Toast.makeText(this, "这台设备没有可用的补光灯", Toast.LENGTH_SHORT).show()
            return
        }
        torchOn = !torchOn
        runCatching { c.cameraControl.enableTorch(torchOn) }
        updateTorchUi()
    }

    private fun updateTorchUi() {
        val has = camera?.cameraInfo?.hasFlashUnit() == true
        b.btnTorch.alpha = if (has) 1f else 0.35f
        val lit = has && torchOn
        b.btnTorch.setBackgroundResource(if (lit) R.drawable.bg_cam_btn_on else R.drawable.bg_cam_btn)
        b.btnTorch.imageTintList = ColorStateList.valueOf(if (lit) Color.parseColor("#1F2329") else Color.WHITE)
    }
}
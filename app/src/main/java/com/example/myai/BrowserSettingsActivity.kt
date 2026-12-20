package com.example.myai

import android.os.Bundle
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.example.myai.data.BrowserSettings
import com.example.myai.databinding.ActivityBrowserSettingsBinding

/**
 * 浏览器设置页：UA、页面缩放、字体大小。
 * 保存后回到浏览器，由浏览器 onResume 读取并应用（改 UA 会重新加载当前页）。
 */
class BrowserSettingsActivity : AppCompatActivity() {

    private lateinit var b: ActivityBrowserSettingsBinding

    companion object {
        /** 常见的几套 UA，省得手打整串。空串 = 系统默认。 */
        private const val UA_ANDROID =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) " +
                "Chrome/120.0.0.0 Mobile Safari/537.36"
        private const val UA_IPHONE =
            "Mozilla/5.0 (iPhone; CPU iPhone OS 17_0 like Mac OS X) AppleWebKit/605.1.15 " +
                "(KHTML, like Gecko) Version/17.0 Mobile/15E148 Safari/604.1"
        private const val UA_DESKTOP =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) " +
                "Chrome/120.0.0.0 Safari/537.36"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        BrowserSettings.init(this)
        b = ActivityBrowserSettingsBinding.inflate(layoutInflater)
        setContentView(b.root)

        // 顶到状态栏/手势条底下的部分要让开，和设置页一致
        ViewCompat.setOnApplyWindowInsetsListener(b.browserSettingsRoot) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime()
            )
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        b.toolbar.setNavigationOnClickListener { finish() }

        // 现有值回填
        b.etUserAgent.setText(BrowserSettings.userAgent)
        b.sliderPageZoom.value = snap(BrowserSettings.pageZoom)
        b.sliderFontZoom.value = snap(BrowserSettings.fontZoom)
        b.tvPageZoom.text = "${b.sliderPageZoom.value.toInt()}%"
        b.tvFontZoom.text = "${b.sliderFontZoom.value.toInt()}%"

        b.sliderPageZoom.addOnChangeListener { _, value, _ ->
            b.tvPageZoom.text = "${value.toInt()}%"
        }
        b.sliderFontZoom.addOnChangeListener { _, value, _ ->
            b.tvFontZoom.text = "${value.toInt()}%"
        }

        b.btnUaDefault.setOnClickListener { b.etUserAgent.setText("") }
        b.btnUaAndroid.setOnClickListener { b.etUserAgent.setText(UA_ANDROID) }
        b.btnUaIphone.setOnClickListener { b.etUserAgent.setText(UA_IPHONE) }
        b.btnUaDesktop.setOnClickListener { b.etUserAgent.setText(UA_DESKTOP) }

        b.btnSaveBrowserSettings.setOnClickListener { save() }
    }

    /** 滑块步长固定 5，存进去的旧值可能不是 5 的倍数，先吸到最近的刻度，避免 setValue 抛异常。 */
    private fun snap(pct: Int): Float {
        val v = pct.coerceIn(BrowserSettings.MIN_PCT, BrowserSettings.MAX_PCT)
        val snapped = BrowserSettings.MIN_PCT + ((v - BrowserSettings.MIN_PCT + 2) / 5) * 5
        return snapped.coerceIn(BrowserSettings.MIN_PCT, BrowserSettings.MAX_PCT).toFloat()
    }

    private fun save() {
        BrowserSettings.userAgent = b.etUserAgent.text?.toString().orEmpty()
        BrowserSettings.pageZoom = b.sliderPageZoom.value.toInt()
        BrowserSettings.fontZoom = b.sliderFontZoom.value.toInt()
        Toast.makeText(this, "已保存", Toast.LENGTH_SHORT).show()
        finish()
    }
}
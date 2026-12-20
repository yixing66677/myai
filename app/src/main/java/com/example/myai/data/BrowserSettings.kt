package com.example.myai.data

import android.content.Context
import android.content.SharedPreferences

/**
 * 浏览器显示相关的三项设置：UA、页面缩放、字体大小。
 *
 * 单独一份 SharedPreferences，不塞进 Store.config —— 这三项只影响内置浏览器怎么显示网页，
 * 跟模型配置不是一类东西，混在一起以后不好维护。
 *
 * 页面缩放和字体大小是两回事：
 *  - 页面缩放改的是整页尺寸（CSS zoom，布局会跟着重排）；
 *  - 字体大小只放大文字（WebSettings.textZoom，布局基本不变）。
 * 两个都按 25%–300% 存。
 */
object BrowserSettings {

    private const val FILE = "browser_settings"
    private const val KEY_UA = "user_agent"
    private const val KEY_PAGE_ZOOM = "page_zoom"
    private const val KEY_FONT_ZOOM = "font_zoom"

    const val MIN_PCT = 25
    const val MAX_PCT = 300

    private var sp: SharedPreferences? = null

    fun init(context: Context) {
        if (sp == null) {
            sp = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        }
    }

    /** 空字符串表示用系统默认 UA。 */
    var userAgent: String
        get() = sp?.getString(KEY_UA, "").orEmpty()
        set(value) {
            val e = sp?.edit() ?: return
            e.putString(KEY_UA, value.trim()).apply()
        }

    /** 整页缩放百分比，25–300。 */
    var pageZoom: Int
        get() = (sp?.getInt(KEY_PAGE_ZOOM, 100) ?: 100).coerceIn(MIN_PCT, MAX_PCT)
        set(value) {
            val e = sp?.edit() ?: return
            e.putInt(KEY_PAGE_ZOOM, value.coerceIn(MIN_PCT, MAX_PCT)).apply()
        }

    /** 正文字号百分比，25–300。 */
    var fontZoom: Int
        get() = (sp?.getInt(KEY_FONT_ZOOM, 100) ?: 100).coerceIn(MIN_PCT, MAX_PCT)
        set(value) {
            val e = sp?.edit() ?: return
            e.putInt(KEY_FONT_ZOOM, value.coerceIn(MIN_PCT, MAX_PCT)).apply()
        }
}
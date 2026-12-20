package com.example.myai

import android.app.Activity
import android.view.Window
import android.view.WindowManager
import com.example.myai.data.Store

/**
 * 安全模式（防截屏 / 防录屏）：
 *  - 给窗口加 FLAG_SECURE 后，系统截图、录屏、投屏都会拍到黑屏/白屏，
 *    并弹出「由于该应用限制，涉及隐私/版权的界面不允许截屏」；
 *  - 多任务缩略图同步变白（快手那种效果），不会在后台卡片里露出聊天内容。
 *
 * 开关由「设置 → 高级设置 → 安全模式」控制，持久化在 config.json 的 SecurityMode。
 * 生效方式：[App] 注册了 ActivityLifecycleCallbacks，每个页面创建/进入时统一套一遍，
 * 所以不止聊天页，设置、终端、看图、网页等所有页面都受保护。
 */
object SecureScreen {

    /** 读配置；Store 还没初始化完（极早期）时按关闭处理，别让启动崩在这。 */
    fun enabled(): Boolean = runCatching { Store.config.securityMode }.getOrDefault(false)

    fun apply(activity: Activity) {
        runCatching { apply(activity.window) }
    }

    fun apply(window: Window) {
        if (enabled()) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
    }

    /** 设置页刚改完开关时用：立刻让当前页面按新值生效，不用退出去再进来。 */
    fun applyNow(activity: Activity) {
        apply(activity)
        if (enabled()) {
            activity.window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
    }
}

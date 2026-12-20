package com.example.myai.net

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import com.example.myai.BrowserActivity
import org.json.JSONObject
import java.util.concurrent.CountDownLatch

/**
 * 浏览器「交回用户」桥接：无头抓取遇到验证码/登录墙、或模型主动请求时，
 * 在主线程弹出一个可见的 BrowserActivity（交回模式）让用户手动完成，
 * 调用方在 IO 线程用 CountDownLatch 一直等用户点「完成并交回」或「取消」。
 * 登录态靠进程内全局共享的 CookieManager 自动带回，无需搬运。
 * 同一时刻只允许一个交回挂起。
 */
object BrowserHandoff {

    @Volatile private var latch: CountDownLatch? = null
    @Volatile private var result: String? = null

    /** 在 IO 线程调用：弹出浏览器交回用户，阻塞直到用户操作完成。无超时。 */
    fun request(context: Context, url: String, userAgent: String? = null): String {
        val cd = CountDownLatch(1)
        result = null
        latch = cd
        Handler(Looper.getMainLooper()).post {
            try {
                val i = Intent(context, BrowserActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                    putExtra("handoff", true)
                    putExtra("handoffUrl", url)
                    putExtra("overrideUserAgent", userAgent.orEmpty())
                }
                context.startActivity(i)
            } catch (e: Exception) {
                resolve(JSONObject().put("error", "无法打开浏览器交回用户：${e.message ?: e.javaClass.simpleName}").toString())
            }
        }
        cd.await()
        latch = null
        return result ?: JSONObject().put("error", "交回流程异常结束，请重试或手动打开网页。").toString()
    }

    /** 用户完成：回传处理后的页面 JSON。 */
    fun complete(json: String) = resolve(json)

    /** 用户取消/关闭：回传错误说明。 */
    fun cancel(reason: String) = resolve(JSONObject().put("error", reason).toString())

    private fun resolve(value: String) {
        result = value
        latch?.countDown()
    }
}

package com.example.myai.ui

import android.app.Activity
import android.app.Application
import android.os.Bundle

/**
 * 记录当前处于前台的 Activity。
 *
 * 后台线程（MCP elicitation、工具回调）需要在「用户看得见的那个界面」上弹窗，
 * 但它们拿不到 Activity 引用；这里统一开个窗口，避免到处传 Context。
 * 没有可见界面时 [current] 就是 null，调用方据此降级（例如把 elicitation 当作拒绝）。
 */
object Foreground {
    @Volatile
    var current: Activity? = null
        private set

    @Volatile
    private var installed = false

    fun install(app: Application) {
        if (installed) return
        installed = true
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityResumed(activity: Activity) {
                current = activity
            }

            override fun onActivityPaused(activity: Activity) {
                if (current === activity) current = null
            }

            override fun onActivityDestroyed(activity: Activity) {
                if (current === activity) current = null
            }

            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
            override fun onActivityStarted(activity: Activity) {}
            override fun onActivityStopped(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
        })
    }
}
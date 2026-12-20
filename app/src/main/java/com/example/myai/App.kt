package com.example.myai

import android.app.Activity
import android.app.Application
import android.os.Bundle
import com.example.myai.data.Store

/**
 * 应用入口：只做两件事
 *  1. 尽早 Store.init（各 Activity 里还会再 init，init 有守卫，重复调用直接返回）；
 *  2. 注册 ActivityLifecycleCallbacks，把「安全模式」的 FLAG_SECURE 统一套到每个页面窗口，
 *     这样设置、终端、看图、网页、相机等所有界面都受保护，不用逐个 Activity 写一遍。
 */
class App : Application() {

    override fun onCreate() {
        super.onCreate()
        runCatching { Store.init(this) }

        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
                SecureScreen.apply(activity)
            }

            override fun onActivityStarted(activity: Activity) {
                SecureScreen.apply(activity)
            }

            override fun onActivityResumed(activity: Activity) {
                // 从设置页改完开关返回时，靠这里把新值补上
                SecureScreen.apply(activity)
            }

            override fun onActivityPaused(activity: Activity) {}
            override fun onActivityStopped(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        })
    }
}

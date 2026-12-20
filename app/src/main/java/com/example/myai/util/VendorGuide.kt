package com.example.myai.util

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings

/**
 * 「厂商后台保活直达」：各国产 ROM 把"允许后台运行/自启动/后台弹窗"藏在自家设置页里，
 * 标准 Android 既没有这些开关也没有 API 能查询。这里把厂商私有 Activity 的组件名整理成表，逐个探测
 * "能否解析 + 是否导出"再尝试打开；都打不开就退回系统应用详情/电池优化页兜底。
 * 组件名是公开事实信息，页面可能随 ROM 版本变化，故一律先校验后启动、失败即降级，不静默吞掉。
 */
object VendorGuide {

    enum class Switch { BACKGROUND, AUTOSTART, POPUP }

    data class Page(
        val pkg: String,
        val cls: String? = null,
        val action: String? = null,
        val packageExtra: String? = null,
        val labelExtra: String? = null,
    )

    /** 由 Build.MANUFACTURER / BRAND 归一化到厂商键；标准 Android 及未知厂商返回 null。 */
    fun vendorOf(): String? = match(Build.MANUFACTURER) ?: match(Build.BRAND)

    private fun match(name: String?): String? {
        val n = name?.trim()?.lowercase() ?: return null
        fun any(vararg keys: String) = keys.any { n.startsWith(it) }
        return when {
            any("vivo", "iqoo") -> "vivo"
            any("xiaomi", "redmi", "poco") -> "xiaomi"
            any("huawei") -> "huawei"
            any("honor", "hihonor") -> "honor"
            any("oppo", "oneplus", "realme") -> "oppo"
            any("samsung") -> "samsung"
            else -> null
        }
    }

    /** 该厂商该开关对应的页面列表（按可用性排序）；OPPO/三星把开关放在应用详情里，故此处为空。 */
    fun pages(vendor: String?, switch: Switch): List<Page> = when (vendor) {
        "vivo" -> when (switch) {
            Switch.BACKGROUND -> listOf(
                Page("com.vivo.abe", "com.vivo.applicationbehaviorengine.ui.ExcessivePowerManagerActivity"),
                Page("com.iqoo.powersaving", "com.iqoo.powersaving.PowerSavingManagerActivity"),
            )
            Switch.AUTOSTART -> listOf(
                Page("com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerActivity"),
                Page("com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.BgStartUpManager"),
                Page("com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity"),
            )
            Switch.POPUP -> listOf(
                Page("com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.SoftPermissionDetailActivity", packageExtra = "packagename"),
                Page("com.vivo.permissionmanager", action = "permission.intent.action.softPermissionDetail", packageExtra = "packagename"),
                Page("com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.PurviewTabActivity"),
            )
        }
        "xiaomi" -> when (switch) {
            Switch.BACKGROUND -> listOf(
                Page("com.miui.powerkeeper", "com.miui.powerkeeper.ui.HiddenAppsConfigActivity", packageExtra = "package_name", labelExtra = "package_label"),
            )
            Switch.AUTOSTART -> listOf(
                Page("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"),
            )
            Switch.POPUP -> listOf(
                Page("com.miui.securitycenter", "com.miui.permcenter.permissions.PermissionsEditorActivity", packageExtra = "extra_pkgname"),
                Page("com.miui.securitycenter", "com.miui.permcenter.permissions.AppPermissionsEditorActivity", packageExtra = "extra_pkgname"),
            )
        }
        "huawei" -> if (switch == Switch.BACKGROUND) listOf(
            Page("com.huawei.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"),
            Page("com.huawei.systemmanager", "com.huawei.systemmanager.appcontrol.activity.StartupAppControlActivity"),
            Page("com.huawei.systemmanager", "com.huawei.systemmanager.optimize.process.ProtectActivity"),
        ) else emptyList()
        "honor" -> if (switch == Switch.BACKGROUND) listOf(
            Page("com.hihonor.systemmanager", "com.hihonor.systemmanager.startupmgr.ui.StartupNormalAppListActivity"),
            Page("com.huawei.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"),
        ) else emptyList()
        else -> emptyList()
    }

    /** 逐个尝试打开该开关对应的厂商页；命中并成功启动返回 true，全失败返回 false（调用方走兜底）。 */
    fun open(context: Context, switch: Switch): Boolean {
        val pm = context.packageManager
        for (p in pages(vendorOf(), switch)) {
            val intent = Intent().apply {
                if (p.action != null) action = p.action
                if (p.cls != null) component = ComponentName(p.pkg, p.cls)
                addCategory(Intent.CATEGORY_DEFAULT)
                p.packageExtra?.let { putExtra(it, context.packageName) }
                p.labelExtra?.let { putExtra(it, appLabel(context)) }
            }
            val available = runCatching {
                if (p.cls != null) pm.getActivityInfo(ComponentName(p.pkg, p.cls), 0).exported
                else pm.resolveActivity(intent, 0) != null
            }.getOrDefault(false)
            if (available && runCatching { context.startActivity(intent); true }.getOrDefault(false)) return true
        }
        return false
    }

    /** 系统应用详情页：所有厂商的电池/自启动入口最终都能从这里进。 */
    fun openAppDetails(context: Context) =
        launch(context, Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}")))

    /** 系统电池优化列表页（API 19+）；打不开退回应用详情。 */
    fun openBatteryOptimization(context: Context) {
        if (!launch(context, Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))) openAppDetails(context)
    }

    private fun launch(context: Context, intent: Intent): Boolean =
        runCatching { context.startActivity(intent); true }.getOrDefault(false)

    private fun appLabel(context: Context): String =
        runCatching { context.packageManager.getApplicationLabel(context.applicationInfo).toString() }
            .getOrDefault(context.packageName)
}

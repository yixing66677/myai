package com.example.myai.net

import android.webkit.WebResourceResponse
import java.io.ByteArrayInputStream

/**
 * 保守的广告/追踪域名黑名单：命中则用 shouldInterceptRequest 返回空响应拦掉，
 * 减少无头抓取与交回页面上的广告干扰。只列公认的广告/统计域，避免误伤正文。
 */
object AdBlock {
    private val blocked = listOf(
        "doubleclick.net", "googlesyndication.com", "googleadservices.com",
        "google-analytics.com", "googletagmanager.com", "adservice.google",
        "adnxs.com", "criteo.com", "criteo.net", "taboola.com", "outbrain.com",
        "adsafeprotected.com", "facebook.com/tr", "hm.baidu.com", "cpro.baidu.com",
        "pos.baidu.com", "union.baidu", "mmstat.com", "tanx.com", "adtrack",
        "mi.gdt.qq.com", "gdtimg.com", "adx.sogaha", "pstatp.com/ads",
        "sax.snssdk.com", "adn.snssdk.com", "ads.toutiao", "ad.toutiao",
        "ipinyou.com", "mediav.com", "am10.ru", "yandex.ru/ads", "adsystem",
        "/ads?", "/ad?", "adserver", "adstxt", "moji.com/ad", "gorgon.youdao"
    )

    fun isAd(url: String): Boolean {
        val u = url.lowercase()
        return blocked.any { u.contains(it) }
    }

    fun emptyResponse(): WebResourceResponse =
        WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
}

package com.jinbit.fastvideo.sniffer

import android.net.Uri
import android.webkit.WebResourceResponse
import java.io.ByteArrayInputStream

object AdBlocker {
    var enabled: Boolean = true

    // Never block real media / cover CDNs
    private val SAFE_MEDIA_SUFFIXES = listOf(
        "surrit.com",
        "nineyu.com",
        "fourhoi.com"
    )

    // Match host prefix/substring regardless of rotated TLD (.com/.net/.org/.live/.me/.tech)
    private val BLOCKED_HOST_TOKENS = listOf(
        "doppiocdn.",
        "bcrncdn.",
        "saawsedge.",
        "edge-hls.",
        "live-edge.",
        "strpst.",
        "stripst.",
        "stripchat.",
        "xlivrdr.",
        "rmhfrtnd.",
        "mnaspm.",
        "myavlive.",
        "camschat.",
        "tscprts.",
        "tsyndicate.",
        "pxlcntr.",
        "velocecdn.",
        "hpyrdr.",
        "blcdog.",
        "rndskittytor.",
        "sunnycloudstone.",
        "ochreplatform.",
        "b2bcams.",
        "lovense.",
        "chaturbate.",
        "highwebmedia.",
        "livejasmin.",
        "awempire.",
        "dditscdn.",
        "bongacams.",
        "bcncdn.",
        "cam4.",
        "camsoda.",
        "myfreecams.",
        "jerkmate.",
        "streamate.",
        "naiadsystems.",
        "exoclick.",
        "exosrv.",
        "magsrv.",
        "realsrv.",
        "juicyads.",
        "adsterra.",
        "adsterratools.",
        "highperformanceformat.",
        "profitablecpmrate.",
        "clickadilla.",
        "wpadmngr.",
        "trafficjunky.",
        "adtng.",
        "trafficstars.",
        "hilltopads.",
        "propellerads.",
        "onclkds.",
        "adxpansion.",
        "plugrush.",
        "ero-advertising.",
        "eroadvertising.",
        "spotscenered.",
        "onclickalgo.",
        "onclickperformance.",
        "carettareagent.",
        "pallingwiddergypsied.",
        "mistymeat.",
        "kosher-replacement.",
        "illexamination."
    )

    private val BLOCKED_SUFFIXES = listOf(
        "sexad.net",
        "superchat.live",
        "irtyc.com",
        "acscdn.com",
        "usrpubtrk.com",
        "jasmin.com",
        "mmcdn.com",
        "flirt4free.com",
        "imlive.com",
        "cherry.tv",
        "amateur.tv",
        "doubleclick.net",
        "googlesyndication.com",
        "googleadservices.com",
        "googletagservices.com",
        "adservice.google.com",
        "imasdk.googleapis.com",
        "2mdn.net",
        "jads.co",
        "popads.net",
        "popcash.net",
        "a-ads.com",
        "bidgear.com",
        "outbrain.com",
        "taboola.com",
        "mgid.com",
        "revcontent.com",
        "applovin.com",
        "applvn.com",
        "vungle.com",
        "inmobi.com",
        "pangle.io",
        "pangleglobal.com",
        "ad.deepthought.industries",
        "mc.yandex.ru",
        "hm.baidu.com",
        "fclick.baidu.com",
        "pos.baidu.com",
        "cpro.baidu.com"
    )

    private val BLOCKED_URL_KEYWORDS = listOf(
        "/api/cams",
        "/api/v4/models",
        "/api/front/models",
        "/b2b/models",
        "/popunder",
        "ad-provider",
        "tsyndicate",
        "doppiocdn",
        "bcrncdn",
        "saawsedge",
        "edge-hls",
        "strpst",
        "xlivrdr",
        "myavlive",
        "rmhfrtnd",
        "mnaspm",
        "highwebmedia",
        "naiadsystems",
        "exo_slider",
        "exo-native",
        "spot_id=",
        "utm_medium=cams",
        "?iframeid="
    )

    fun isAdUrl(url: String?): Boolean {
        if (!enabled || url.isNullOrBlank()) return false
        val lower = url.lowercase()
        val host = try {
            Uri.parse(url).host?.lowercase().orEmpty()
        } catch (_: Exception) {
            ""
        }
        if (host.isNotEmpty() && SAFE_MEDIA_SUFFIXES.any { host == it || host.endsWith(".$it") }) {
            return false
        }
        if (BLOCKED_URL_KEYWORDS.any { lower.contains(it) }) return true
        // Rotating-domain AdCash anti-adblock popunder payload (/gd/<zoneId>?md=eyJ...)
        if (lower.contains("/gd/") && lower.contains("?md=eyj")) return true
        if (host.isEmpty()) return false
        if (BLOCKED_HOST_TOKENS.any { host.contains(it) }) return true
        return BLOCKED_SUFFIXES.any { suffix ->
            host == suffix || host.endsWith(".$suffix")
        }
    }

    fun shouldBlockNavigation(currentPageUrl: String?, targetUrl: String?): Boolean {
        if (!enabled || targetUrl.isNullOrBlank()) return false
        if (!targetUrl.startsWith("http://") && !targetUrl.startsWith("https://")) {
            return true
        }
        if (isAdUrl(targetUrl)) return true
        val lower = targetUrl.lowercase()
        if (lower.contains("/out/") || lower.contains("aff_id=") || lower.contains("popunder=")) {
            return true
        }
        if (!currentPageUrl.isNullOrBlank()) {
            try {
                val curHost = Uri.parse(currentPageUrl).host?.lowercase()?.removePrefix("www.").orEmpty()
                val dstHost = Uri.parse(targetUrl).host?.lowercase()?.removePrefix("www.").orEmpty()
                if (curHost.isNotBlank() && dstHost.isNotBlank() && curHost != dstHost) {
                    val siteToken = curHost.substringBefore('.')
                    if (siteToken.length >= 4 && lower.contains("utm_source=$siteToken")) {
                        return true
                    }
                    if (lower.contains("live") && (lower.contains("cam") || lower.contains("girl") || lower.contains("chat"))) {
                        return true
                    }
                }
            } catch (_: Exception) {
            }
        }
        return false
    }

    fun emptyResponse(url: String? = null): WebResourceResponse {
        val lower = url?.lowercase().orEmpty()
        if (lower.contains("/api/") || lower.endsWith(".json")) {
            val jsonBytes = "{\"data\":[],\"models\":[]}".toByteArray(Charsets.UTF_8)
            return WebResourceResponse(
                "application/json",
                "utf-8",
                200,
                "OK",
                mapOf("Access-Control-Allow-Origin" to "*"),
                ByteArrayInputStream(jsonBytes)
            )
        }
        return WebResourceResponse(
            "text/plain",
            "utf-8",
            204,
            "No Content",
            mapOf("Access-Control-Allow-Origin" to "*"),
            ByteArrayInputStream(ByteArray(0))
        )
    }
}

package com.justplay

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import com.lagradost.api.Log
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.M3u8Helper
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import org.json.JSONObject
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine

internal object VidfastSite {

    private const val API = "https://api.vidfast.vc/v1"
    private const val PLAYER = "https://player.vidfast.vc"
    private const val UA =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

    private val wantedServers = listOf("vRapid", "vBlaze")

    @Volatile
    var context: Context? = null

    private data class WyzieSub(
        val display: String,
        val language: String,
        val url: String
    )

    private suspend fun availableServers(res: PlayLinkData): List<String>? {
        val tmdbId = res.id ?: return null
        val url = if (res.season != null && res.episode != null) {
            "$API/availability/tv/$tmdbId/${res.season}/${res.episode}"
        } else {
            "$API/availability/movie/$tmdbId"
        }
        val body = try {
            val resp = app.get(
                url,
                headers = mapOf("User-Agent" to UA, "Accept" to "application/json"),
                timeout = 10L
            )
            if (resp.code == 200) resp.text else null
        } catch (_: Exception) {
            null
        } ?: return null
        val root = try {
            JSONObject(body)
        } catch (_: Exception) {
            return null
        }
        if (root.optString("status") == "unavailable") return emptyList()
        val servers = root.optJSONArray("servers") ?: return null
        val ids = ArrayList<String>()
        for (i in 0 until servers.length()) {
            val id = servers.optJSONObject(i)?.optString("id")?.takeIf { it.isNotBlank() } ?: continue
            if (wantedServers.any { it.equals(id, true) }) ids.add(id)
        }
        return ids
    }

    private suspend fun loadMaster(playerUrl: String): Pair<String, Map<String, String>>? {
        val appContext = context ?: return null
        return withContext(Dispatchers.Main) {
            suspendCoroutine { continuation ->
                var captured = false
                var resumed = false

                fun finishOnce(result: Pair<String, Map<String, String>>?) {
                    if (resumed) return
                    resumed = true
                    try {
                        continuation.resume(result)
                    } catch (e: Exception) {
                        Log.d("Vidfast", "continuation resume failed: ${e.javaClass.simpleName}")
                    }
                }

                val webView = try {
                    WebView(appContext)
                } catch (_: Exception) {
                    finishOnce(null)
                    return@suspendCoroutine
                }
                webView.settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    mediaPlaybackRequiresUserGesture = false
                    mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                }

                fun capture(url: String, headers: Map<String, String>) {
                    if (captured) return
                    captured = true
                    try {
                        webView.destroy()
                    } catch (e: Exception) {
                        Log.d("Vidfast", "webview destroy failed: ${e.javaClass.simpleName}")
                    }
                    finishOnce(url to headers)
                }

                webView.webViewClient = object : WebViewClient() {
                    override fun shouldInterceptRequest(
                        view: WebView,
                        request: WebResourceRequest
                    ): WebResourceResponse? {
                        val requestUrl = request.url.toString()
                        if (!captured && requestUrl.contains("master.m3u8") &&
                            !requestUrl.contains("player.vidfast.vc")
                        ) {
                            capture(requestUrl, request.requestHeaders ?: emptyMap())
                        }
                        return super.shouldInterceptRequest(view, request)
                    }
                }
                webView.webChromeClient = object : WebChromeClient() {
                    override fun onCreateWindow(
                        view: WebView?,
                        isDialog: Boolean,
                        isUserGesture: Boolean,
                        resultMsg: android.os.Message?
                    ): Boolean = false
                }
                webView.loadUrl(playerUrl)
                Handler(Looper.getMainLooper()).postDelayed({
                    if (!captured) {
                        try {
                            webView.destroy()
                        } catch (e: Exception) {
                            Log.d("Vidfast", "webview destroy failed: ${e.javaClass.simpleName}")
                        }
                        finishOnce(null)
                    }
                }, 30_000)
            }
        }
    }

    private suspend fun wyzieSubtitles(res: PlayLinkData): List<WyzieSub> {
        val tmdbId = res.id ?: return emptyList()
        val url = buildString {
            append("$PLAYER/wyzie?id=").append(tmdbId)
            if (res.season != null && res.episode != null) {
                append("&season=").append(res.season).append("&episode=").append(res.episode)
            }
            append("&v=1")
        }
        val body = try {
            val resp = app.get(
                url,
                headers = mapOf("User-Agent" to UA, "Referer" to "$PLAYER/", "Accept" to "application/json"),
                timeout = 10L
            )
            if (resp.code == 200) resp.text else null
        } catch (_: Exception) {
            null
        } ?: return emptyList()
        val arr = try {
            org.json.JSONArray(body)
        } catch (_: Exception) {
            return emptyList()
        }
        val out = ArrayList<WyzieSub>()
        val seenLangs = HashSet<String>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val display = obj.optString("display").takeIf { it.isNotBlank() } ?: continue
            val language = obj.optString("language").takeIf { it.isNotBlank() } ?: display
            val subUrl = obj.optString("url").takeIf { it.isNotBlank() } ?: continue
            if (!seenLangs.add(language.lowercase())) continue
            out.add(WyzieSub(display, language, subUrl))
        }
        return out
    }

    suspend fun invoke(
        res: PlayLinkData,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        try {
            val tmdbId = res.id ?: return
            val servers = availableServers(res) ?: wantedServers
            if (servers.isEmpty()) return

            val season = res.season
            val episode = res.episode
            coroutineScope {
                servers.map { server ->
                    async {
                        val playerUrl = if (season != null && episode != null) {
                            "$PLAYER/tv/$tmdbId/$season/$episode?server=$server"
                        } else {
                            "$PLAYER/movie/$tmdbId?server=$server"
                        }
                        val (masterUrl, capturedHeaders) = loadMaster(playerUrl) ?: return@async
                        val headers = mutableMapOf(
                            "User-Agent" to UA,
                            "Origin" to PLAYER,
                            "Referer" to "$PLAYER/"
                        )
                        capturedHeaders.forEach { (k, v) ->
                            if (k.equals("User-Agent", true) || k.equals("Origin", true) || k.equals("Referer", true)) {
                                headers[k] = v
                            }
                        }
                        val links = try {
                            M3u8Helper.generateM3u8(
                                "VidFast $server",
                                masterUrl,
                                "$PLAYER/",
                                headers = headers
                            )
                        } catch (_: Exception) {
                            emptyList()
                        }
                        fun shortName(quality: Int): String {
                            val label = when {
                                quality >= 2000 -> "2160p"
                                quality > 0 -> "${quality}p"
                                else -> ""
                            }
                            return if (label.isBlank()) "[VidFast] - $server" else "[VidFast] - $server · $label"
                        }
                        if (links.isEmpty()) {
                            callback(
                                newExtractorLink("[VidFast]", shortName(0), masterUrl, ExtractorLinkType.M3U8) {
                                    this.referer = "$PLAYER/"
                                    this.headers = headers
                                }
                            )
                        } else {
                            for (link in links) {
                                callback(
                                    newExtractorLink(
                                        "[VidFast]",
                                        shortName(link.quality),
                                        link.url,
                                        link.type
                                    ) {
                                        this.referer = link.referer
                                        this.headers = headers
                                        this.quality = link.quality
                                    }
                                )
                            }
                        }
                    }
                }.forEach { it.await() }
            }

            for (sub in wyzieSubtitles(res)) {
                subtitleCallback(
                    com.lagradost.cloudstream3.newSubtitleFile(sub.display, sub.url) {}
                )
            }
        } catch (e: Exception) {
            Log.d("Vidfast", "resolve failed: ${e.javaClass.simpleName}")
        }
    }
}

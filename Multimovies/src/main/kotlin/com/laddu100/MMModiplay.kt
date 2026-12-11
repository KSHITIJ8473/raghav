package com.laddu100

import com.lagradost.api.Log
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.json.JSONObject
import org.jsoup.Jsoup

object MMCineverse {

    private const val TAG = "MM_Cineverse"
    private const val HUB = "https://rozgarlelo.modiplay.xyz"

    private val apiV1Hosts = mapOf(
        "multimovies.rpmhub.site" to "RPM Share",
        "multimovies.embedseek.xyz" to "Seek Streaming",
        "multimovies.p2pplay.pro" to "Stream P2P",
        "server1.uns.bio" to "Upn Share",
    )

    private val APIV1_KEY = "kiemtienmua911ca".toByteArray(Charsets.UTF_8)
    private val APIV1_IV = "1234567890oiuytr".toByteArray(Charsets.UTF_8)

    private data class SubServer(val url: String, val platform: String, val name: String, val code: String)

    private fun decryptApiV1(hex: String): JSONObject? {
        val data = try {
            MMCrypto.hexToBytes(hex)
        } catch (e: Exception) {
            Log.d(TAG, "api v1 hex: ${e.message}")
            return null
        }
        if (data.isEmpty() || data.size % 16 != 0) return null
        val plain = MMCrypto.aesCbcDecrypt(data, APIV1_KEY, APIV1_IV) ?: return null
        return try {
            JSONObject(String(plain, Charsets.UTF_8))
        } catch (e: Exception) {
            Log.d(TAG, "api v1 json: ${e.message}")
            null
        }
    }

    suspend fun resolveApiV1(
        host: String,
        code: String,
        label: String,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        MMNet.get(
            "https://$host/api/v1/info?id=$code",
            referer = "https://$host/",
        )?.let { decryptApiV1(it) }

        val videoHex = MMNet.get(
            "https://$host/api/v1/video?id=$code&w=1920&h=1080&r=$HUB",
            referer = "https://$host/",
        ) ?: return false
        val video = decryptApiV1(videoHex) ?: return false
        val title = video.optString("title")

        var added = false
        val cfNative = video.optString("cfNative")
        if (cfNative.isNotBlank()) {
            val quality = Regex("(\\d{3,4})p").find(title)?.groupValues?.get(1)
            callback(
                newExtractorLink(label, label + (quality?.let { " ${it}p" } ?: ""), cfNative, type = ExtractorLinkType.M3U8)
            )
            added = true
        }
        val tiktok = video.optString("hlsVideoTiktok")
        if (tiktok.isNotBlank()) {
            val ttDomain = try {
                JSONObject(video.optString("streamingConfig"))
                    .getJSONObject("adjust")
                    .getJSONObject("Tiktok")
                    .optString("domain")
            } catch (e: Exception) {
                ""
            }
            val ttVersion = try {
                JSONObject(video.optString("streamingConfig"))
                    .getJSONObject("adjust")
                    .getJSONObject("Tiktok")
                    .getJSONObject("params")
                    .optString("v")
            } catch (e: Exception) {
                ""
            }
            val url = if (ttDomain.isNotBlank()) {
                "https://$host/hlsmod/$ttDomain$tiktok?v=$ttVersion"
            } else {
                "https://$host$tiktok"
            }
            callback(newExtractorLink(label, "$label Relay", url, type = ExtractorLinkType.M3U8))
            added = true
        }
        return added
    }

    private suspend fun resolveProxyPage(
        platform: String,
        code: String,
        displayName: String,
        labelPrefix: String,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val proxyUrl = "$HUB/proxy.php?p=${MMNet.urlEncode(platform)}&c=${MMNet.urlEncode(code)}" +
            "&title=&site_ref=${MMNet.urlEncode(MMSite.referer)}&noredirect=1"

        val resp = try {
            app.get(
                proxyUrl,
                headers = mapOf(
                    "User-Agent" to MMNet.UA,
                    "Referer" to "$HUB/",
                ),
                timeout = 30_000L,
                allowRedirects = false,
            )
        } catch (e: Exception) {
            Log.d(TAG, "proxy $platform: ${e.message}")
            return false
        }

        if (resp.code in 300..399) {
            val location = resp.headers["location"] ?: return false
            val host = MMNet.hostOf(location)
            val hash = location.substringAfter("#", "")
            val name = apiV1Hosts[host]
            if (name != null && hash.isNotBlank()) {
                return resolveApiV1(host, hash, "$labelPrefix $name", callback)
            }
            if (host == "bysetayico.com" && hash.isBlank()) {
                val fileCode = location.substringAfterLast("/")
                return MMFilemoonBridge.resolveByse("$labelPrefix Filemoon", fileCode, callback)
            }
            return false
        }

        val html = resp.text
        val frame = Regex("<iframe[^>]+src=\"([^\"]+)\"").find(html)?.groupValues?.get(1)
        if (frame != null) {
            val frameUrl = MMNet.deEsc(frame)
            val frameHost = MMNet.hostOf(frameUrl)
            return when {
                frameHost.contains("vidrift.net") ->
                    MMVidrift.resolve(frameUrl, "$labelPrefix $displayName", {}, callback)
                frameHost == "bysetayico.com" ->
                    MMFilemoonBridge.resolveByse("$labelPrefix ${displayName}", frameUrl.substringAfterLast("/"), callback)
                frameHost == "vidara.to" ->
                    MMVidara.resolve(frameUrl, "$labelPrefix $displayName", callback)
                MMXvidStyle.isXvidStyle(frameHost) ->
                    MMXvidStyle.resolve(frameUrl, "$labelPrefix $displayName", callback)
                else -> MMXvidStyle.resolveGeneric(frameUrl, "$labelPrefix $displayName", callback)
            }
        }
        return resolveProxyHtml(html, "$labelPrefix $displayName", callback)
    }

    private suspend fun resolveProxyHtml(html: String, label: String, callback: (ExtractorLink) -> Unit): Boolean {
        val src = Regex("var\\s+src=\"([^\"]+)\"").find(html)?.groupValues?.get(1)
        if (src != null) {
            val stream = MMNet.abs(HUB, MMNet.deEsc(src))
            if (stream.startsWith("http")) {
                callback(
                    newExtractorLink(
                        label,
                        label,
                        stream,
                        type = ExtractorLinkType.M3U8,
                    ) {
                        this.headers = mapOf("Referer" to "$HUB/")
                    }
                )
                return true
            }
        }
        val urls = Regex("https?://[^\"'\\s\\\\]+\\.m3u8[^\"'\\s\\\\]*")
            .findAll(html)
            .map { MMNet.deEsc(it.groupValues.first()) }
            .filter { it.startsWith("http") }
            .toSet()
        for (u in urls) {
            callback(
                newExtractorLink(
                    label,
                    label,
                    u,
                    type = ExtractorLinkType.M3U8,
                )
            )
        }
        return urls.isNotEmpty()
    }

    suspend fun resolve(
        embedUrl: String,
        labelPrefix: String,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val html = MMNet.get(embedUrl, referer = MMSite.referer) ?: return false
        val doc = Jsoup.parse(html)

        val servers = doc.select(".srv-item").mapNotNull { el ->
            val platform = el.attr("data-platform").trim()
            val code = el.attr("data-code").trim()
            if (platform.isBlank() || code.isBlank()) return@mapNotNull null
            SubServer(MMNet.deEsc(el.attr("data-url").trim()), platform, el.attr("data-pname").trim(), code)
        }.distinctBy { it.platform }

        val defaultFrame = doc.selectFirst("#playerFrame")?.attr("src")
        val ordered = if (defaultFrame != null) {
            val defaultPlatform = Regex("[?&]p=([^&]+)").find(defaultFrame)?.groupValues?.get(1)
            servers.sortedByDescending { it.platform == defaultPlatform }
        } else servers

        var any = false
        for (server in ordered) {
            try {
                any = resolveMirror(server, labelPrefix, callback) || any
            } catch (e: Exception) {
                Log.e(TAG, "server ${server.platform}: ${e.message}")
            }
        }
        return any
    }

    private suspend fun resolveMirror(
        server: SubServer,
        labelPrefix: String,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        if (server.url.startsWith("http")) {
            val host = MMNet.hostOf(server.url)
            val code = server.url.substringAfter("#", "").trim().ifBlank { server.code }
            val apiV1Name = apiV1Hosts[host]
            if (apiV1Name != null && code.isNotBlank()) {
                return resolveApiV1(host, code, "$labelPrefix $apiV1Name", callback)
            }
            if (host == "bysetayico.com") {
                return MMFilemoonBridge.resolveByse("$labelPrefix Filemoon", server.code, callback)
            }
            if (host == "vidara.to") {
                return MMVidara.resolve(server.url, "$labelPrefix ${server.name}", callback)
            }
            if (MMXvidStyle.isXvidStyle(host) &&
                MMXvidStyle.resolve(server.url, "$labelPrefix ${server.name}", callback)
            ) {
                return true
            }
            if (MMXvidStyle.resolveGeneric(server.url, "$labelPrefix ${server.name}", callback)) {
                return true
            }
        } else if (server.url.startsWith("/")) {
            val page = MMNet.get(MMNet.abs(HUB, server.url), referer = "$HUB/")
            if (page != null) {
                val frame = Regex("<iframe[^>]+src=\"([^\"]+)\"").find(page)?.groupValues?.get(1)
                if (frame != null) {
                    val frameUrl = MMNet.deEsc(frame)
                    val frameHost = MMNet.hostOf(frameUrl)
                    if (frameHost.contains("vidrift.net")) {
                        return MMVidrift.resolve(frameUrl, "$labelPrefix ${server.name}", {}, callback)
                    }
                }
                if (resolveProxyHtml(page, "$labelPrefix ${server.name}", callback)) {
                    return true
                }
            }
        }
        return resolveProxyPage(server.platform, server.code, server.name, labelPrefix, callback)
    }
}

object MMFilemoonBridge {

    private const val TAG = "MM_Filemoon"

    suspend fun resolveByse(
        label: String,
        code: String,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val details = MMNet.get(
            "https://bysetayico.com/api/videos/$code/embed/details",
            referer = "https://bysetayico.com/e/$code",
        ) ?: return false
        val frameUrl = try {
            JSONObject(details).optString("embed_frame_url")
        } catch (e: Exception) {
            Log.d(TAG, "byse details: ${e.message}")
            ""
        }
        if (frameUrl.isBlank()) return false
        return MMFilemoon.resolve(frameUrl, code, label, "bysetayico.com", callback)
    }
}

object MMVidara {

    suspend fun resolve(
        embedUrl: String,
        label: String,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val code = embedUrl.substringAfterLast("/", "").substringBefore("?")
        if (code.isBlank()) return false
        val body = MMNet.postJson(
            "https://vidara.to/api/stream",
            JSONObject()
                .put("filecode", code)
                .put("device", "desktop")
                .put("codecs", org.json.JSONArray().put("h264").put("h265").put("av1"))
                .toString(),
            referer = embedUrl,
        )?.let { (status, text) ->
            if (status == 200) text else null
        } ?: return false
        val root = try {
            JSONObject(body)
        } catch (e: Exception) {
            null
        } ?: return false
        val url = root.optString("streaming_url")
        if (!url.startsWith("http")) return false
        callback(newExtractorLink(label, label, url, type = ExtractorLinkType.M3U8))
        return true
    }
}

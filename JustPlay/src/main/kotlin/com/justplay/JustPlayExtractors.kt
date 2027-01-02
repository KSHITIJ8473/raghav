package com.justplay

import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.databind.ObjectMapper
import com.lagradost.api.Log
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.base64Decode
import com.lagradost.cloudstream3.extractors.VidHidePro
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.getAndUnpack
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import java.net.URLDecoder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.MultipartBody
import okhttp3.Request
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.jsoup.nodes.Document
import java.util.concurrent.atomic.AtomicInteger

class PlayHubCloud : ExtractorApi() {
    override val name = "Hub-Cloud"
    override val mainUrl = "https://hubcloud.ist"
    override val requiresReferer = false

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val res = try {
            app.get(url, headers = PlayNet.headers(referer), timeout = 20L)
        } catch (_: Exception) {
            return
        }
        emitHubServers(res.document, PlayNet.getBaseUrl(res.url), res.url, subtitleCallback, callback)
    }

    companion object {

        private val hubJunk = Regex(
            "tinyurl|t\\.me|telegram|/tg/|winexch|a-ads|snvhost|one\\.one\\.one\\.one|" +
                "google\\.com/search|hubcloud\\.fans|drive/admin"
        )

        private val pxlRegex = Regex("""var\s+pxl\s*=\s*[\"']([^\"']+)[\"']""")

        private fun pixelFileUrl(pageHtml: String, buttonHref: String): String? {
            val pxl = pxlRegex.find(pageHtml)?.groupValues?.get(1)
            val link = pxl?.takeIf { it.startsWith("http") } ?: buttonHref
            if (!link.startsWith("http")) return null
            if (link.contains("download", true)) return link
            val id = link.substringBefore("?").substringBefore("#").substringAfterLast("/")
            if (id.isBlank()) return null
            return "${PlayNet.getBaseUrl(link)}/api/file/$id"
        }

        private val numberedServer = Regex("""(?i)server\s*:\s*\d+\b""")
        private val watchParam = Regex("""[?&]u=([^&]+)""")
        private val buzzCopy = Regex("""copyDownloadLink\s*\(\s*['"]([^'"]+)['"]\s*\)""")
        private val zipTail = Regex("""(?i)\.(?:zip|rar|7z)(?:$|[?#])""")
        private val linkJson = Regex(""""link"\s*:\s*"(https?:[^"]+)"""")

        private fun serverName(text: String): String? {
            val t = text.lowercase()
            return when {
                t.contains("fslv2") || t.contains("fsl v2") -> "FSLv2"
                t.contains("fsl") -> "FSL Server"
                t.contains("s3 server") -> "S3 Server"
                t.contains("mega server") -> "Mega Server"
                t.contains("pdl server") -> "PDL Server"
                t.contains("mgt") -> "MGT Server"
                t.contains("tbox") -> "TBOX Server"
                t.contains("10gbps") -> "10Gbps"
                t.contains("buzz") -> "BuzzServer"
                t.contains("instant") -> "Instant Download"
                t.contains("download file") -> "Download File"
                t.contains("watch online") || t.contains("hbplay") -> "Watch Online"
                t.contains("pixelserver") || t.contains("pixel server") || t.contains("pixeldra") -> "Pixeldrain"
                numberedServer.containsMatchIn(t) -> text.trim()
                else -> null
            }
        }

        private data class HubButton(val id: String?, val href: String, val server: String)

        private fun collectButtons(doc: Document, base: String, out: MutableList<HubButton>) {
            for (btn in doc.select("a.btn, a[download], a#download")) {
                val raw = btn.attr("href").trim()
                if (raw.isBlank() || raw.startsWith("#")) continue
                val link = PlayNet.absolute(raw, base)
                if (!link.startsWith("http")) continue
                if (hubJunk.containsMatchIn(link)) continue
                val server = serverName(btn.text()) ?: continue
                out.add(HubButton(btn.id().takeIf { it.isNotBlank() }, link, server))
            }
        }

        private suspend fun resolveMgt(href: String, fileName: String): String? {
            var current = href
            for (hop in 0 until 5) {
                if (PlayNet.isTransferIt(current)) break
                val res = try {
                    app.get(current, headers = PlayNet.headers(), allowRedirects = false, timeout = 10L)
                } catch (_: Exception) {
                    return null
                }
                val loc = res.headers["location"]?.trim().orEmpty()
                if (loc.isBlank()) {
                    val body = try {
                        res.text
                    } catch (_: Exception) {
                        ""
                    }
                    res.close()
                    val embedded = linkJson.find(body)?.groupValues?.get(1)?.replace("\\/", "/") ?: return null
                    current = embedded
                } else {
                    res.close()
                    current = PlayNet.absolute(PlayNet.unwrapLocalUrlParam(loc), current)
                }
                if (!current.startsWith("http")) return null
            }
            if (!PlayNet.isTransferIt(current)) return null
            return PlayNet.resolveTransferIt(current, fileName)
        }

        private suspend fun resolveBuzz(raw: String): String? {
            val page = raw.replace(Regex("""/download/?$"""), "")
            val base = PlayNet.getBaseUrl(page)
            val accept = mapOf(
                "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
                "Referer" to "$base/"
            )
            val first = try {
                app.get(page, headers = accept, timeout = 15L)
            } catch (_: Exception) {
                return null
            }
            val hxGet = first.document.selectFirst("a[hx-get*='download'], a.download-btn[hx-get]")?.attr("hx-get")
            val copy = buzzCopy.find(first.text)?.groupValues?.get(1)
            val cookies = first.cookies.entries.joinToString("; ") { "${it.key}=${it.value}" }
            first.close()
            val target = hxGet?.let { PlayNet.absolute(if (it.startsWith("/")) it else "/$it", base) }
                ?: copy?.let { PlayNet.absolute(it, base) }
                ?: return null
            val second = try {
                app.get(
                    target,
                    headers = accept + mapOf(
                        "HX-Request" to "true",
                        "HX-Current-URL" to page,
                        "Cookie" to cookies
                    ),
                    allowRedirects = false,
                    timeout = 15L
                )
            } catch (_: Exception) {
                return null
            }
            val out = second.headers["hx-redirect"]?.trim()?.takeIf { it.isNotBlank() }
                ?: second.headers["location"]?.trim()?.let { PlayNet.absolute(it, base) }
            second.close()
            return out?.takeIf { it.startsWith("http") }
        }

        private suspend fun emitServer(
            button: HubButton,
            html: String,
            fileName: String,
            labelExtras: String,
            quality: Int,
            referer: String,
            subtitleCallback: (SubtitleFile) -> Unit,
            callback: (ExtractorLink) -> Unit
        ): Boolean {
            var href = button.href
            if (button.id != null) {
                href = PlayNet.completeHubHref(button.id, href, html)
                href = PlayNet.scriptedHref(button.id, href, html)
            }
            if (!href.startsWith("http")) return false
            val server = button.server
            val lower = server.lowercase()
            val direct: String? = when {
                lower == "pixeldrain" -> pixelFileUrl(html, href)
                lower == "watch online" -> {
                    val u = watchParam.find(href)?.groupValues?.get(1)
                    u?.let {
                        runCatching { base64Decode(URLDecoder.decode(it, "UTF-8")) }.getOrNull()
                    }?.takeIf { it.startsWith("http") } ?: href
                }
                lower == "10gbps" -> PlayNet.resolveRedirectTarget(href, referer)?.let { PlayNet.unwrapLocalUrlParam(it) }
                lower == "instant download" -> PlayNet.resolveInstant(href, referer)
                lower == "buzzserver" -> resolveBuzz(href)
                lower == "mgt server" || lower == "tbox server" -> resolveMgt(href, fileName)
                numberedServer.containsMatchIn(lower) -> {
                    if (PlayNet.extractorFor(href) == null) {
                        try {
                            loadExtractor(href, referer, subtitleCallback, callback)
                        } catch (e: Exception) { Log.d("PlayExtract", "extractor load failed: ${e.javaClass.simpleName}") }
                    }
                    return false
                }
                else -> href
            }
            if (direct == null || !direct.startsWith("http")) return false
            if (zipTail.containsMatchIn(direct)) return false
            if (!PlayNet.servesFile(direct, PlayNet.headers(referer))) return false
            callback(
                newExtractorLink("Hub-Cloud", "$server [$labelExtras]", direct, ExtractorLinkType.VIDEO) {
                    this.quality = quality
                }
            )
            return true
        }

        suspend fun emitHubServers(
            doc: Document,
            base: String,
            pageUrl: String,
            subtitleCallback: (SubtitleFile) -> Unit,
            callback: (ExtractorLink) -> Unit
        ): Boolean {
            val logFailure = { stage: String, e: Exception ->
                Log.d("PlayExtract", "$stage failed: ${e.javaClass.simpleName}")
            }
            val header = doc.selectFirst("div.card-header")?.text().orEmpty()
            val size = doc.selectFirst("i#size")?.text().orEmpty().substringBefore("|").trim()
            if (Regex("(?i)\\.(zip|rar|7z)\\s*$").containsMatchIn(header.trim())) return false
            val quality = PlayNet.getIndexQuality(header)
            val labelExtras = listOf(header, size).filter { it.isNotBlank() }.joinToString(" ")
            val html = doc.toString()
            val fileName = header.trim().ifBlank { size }

            val buttons = mutableListOf<HubButton>()
            val generate = doc.select("a.btn, a[download]")
                .firstOrNull { it.text().contains("generate", true) }
                ?.attr("href")?.trim()
            if (!generate.isNullOrBlank()) {
                try {
                    val genUrl = PlayNet.absolute(generate, base)
                    val genDoc = app.get(genUrl, headers = PlayNet.headers(pageUrl), timeout = 20L).document
                    collectButtons(genDoc, PlayNet.getBaseUrl(genUrl), buttons)
                } catch (e: Exception) { logFailure("hub generator load", e) }
            }
            collectButtons(doc, base, buttons)
            if (buttons.isEmpty() && pageUrl.contains("/video/")) {
                val inner = doc.selectFirst("div.vd > center > a")?.attr("href")
                if (!inner.isNullOrBlank()) {
                    try {
                        val innerUrl = PlayNet.absolute(inner, base)
                        val innerDoc = app.get(innerUrl, headers = PlayNet.headers(base), timeout = 20L).document
                        collectButtons(innerDoc, PlayNet.getBaseUrl(innerUrl), buttons)
                    } catch (e: Exception) { logFailure("hub inner load", e) }
                }
            }
            if (buttons.isEmpty()) return false

            val emitted = AtomicInteger(0)
            val gate = Semaphore(6)
            coroutineScope {
                buttons.distinctBy { it.href }.forEach { button ->
                    async(Dispatchers.IO) {
                        gate.withPermit {
                            try {
                                if (emitServer(button, html, fileName, labelExtras, quality, base, subtitleCallback, callback)) {
                                    emitted.incrementAndGet()
                                }
                            } catch (e: Exception) { logFailure("hub server emit", e) }
                        }
                    }
                }
            }
            return emitted.get() > 0
        }
    }
}

class PlayInstantCloud : ExtractorApi() {
    override val name = "InstantCloud"
    override val mainUrl = "https://instantcloud.org"
    override val requiresReferer = false

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        try {
            val headers = mapOf(
                "User-Agent" to PLAY_UA,
                "Accept" to "application/json",
                "Referer" to url
            )
            var link = downloadLink(url, headers)
            if (link == null) {
                var ready = false
                repeat(3) {
                    if (ready) return@repeat
                    val meta = try {
                        app.get("$url?ajax=1&refresh=1", headers = headers, timeout = 15L).text
                    } catch (_: Exception) {
                        return
                    }
                    val obj = try {
                        JSONObject(meta)
                    } catch (_: Exception) {
                        null
                    } ?: return
                    ready = obj.optBoolean("downloadable") ||
                        obj.optString("gp_status").equals("VALID", true)
                    if (!ready && obj.optBoolean("needs_poll")) delay(1500L)
                }
                if (ready) link = downloadLink(url, headers)
            }
            if (link == null) return
            if (!PlayNet.alive(link, ExtractorLinkType.VIDEO)) return
            callback(
                newExtractorLink(name, name, link, ExtractorLinkType.VIDEO) {
                    this.quality = PlayNet.getIndexQuality(url)
                }
            )
        } catch (e: Exception) { Log.d("PlayExtract", "instant cloud failed: ${e.javaClass.simpleName}") }
    }

    private suspend fun downloadLink(url: String, headers: Map<String, String>): String? {
        val body = try {
            app.get("$url/download?json=1", headers = headers, timeout = 20L).text
        } catch (_: Exception) {
            return null
        }
        val obj = try {
            JSONObject(body)
        } catch (_: Exception) {
            return null
        }
        return obj.optString("download_url").trim().takeIf { it.startsWith("http") }
    }
}

class PlayVCloud : ExtractorApi() {
    override val name = "V-Cloud"
    override val mainUrl = "https://vcloud.fit"
    override val requiresReferer = false

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        try {

            val res = PlayNet.fetchWithCf(url, referer, timeout = 30L) ?: return
            val doc = res.document
            val base = PlayNet.getBaseUrl(res.url)
            var target: org.jsoup.nodes.Document = doc
            var link: String? = null

            val hop = doc.selectFirst("div.main h4 a")?.attr("href")?.trim()
            if (!hop.isNullOrBlank()) {
                val hopUrl = PlayNet.absolute(hop, base)
                val hopRes = try {
                    PlayNet.fetchWithCf(hopUrl, base, timeout = 30L)
                } catch (_: Exception) {
                    null
                }
                hopRes?.let {
                    target = it.document
                    link = extractVCloudLink(target)
                }
            }
            if (link.isNullOrBlank()) link = extractVCloudLink(doc)

            if (link.isNullOrBlank() && res.url.contains("/video/")) {
                link = target.selectFirst("div.vd > center > a")?.attr("href")?.trim()
            }
            if (link.isNullOrBlank()) return

            val abs = if (link.startsWith("http")) link else base + link
            if (!abs.startsWith("http")) return

            val targetRes = try {
                PlayNet.fetchWithCf(abs, base, timeout = 25L)
            } catch (_: Exception) {
                null
            } ?: return
            val emitted = PlayHubCloud.emitHubServers(
                targetRes.document, PlayNet.getBaseUrl(abs), abs, subtitleCallback, callback
            )

            if (!emitted && (abs.contains("drive.google.com") || abs.contains("googleusercontent"))) {
                callback(
                    newExtractorLink(name, name, abs, ExtractorLinkType.VIDEO) {
                        this.headers = mapOf("Referer" to "$mainUrl/")
                    }
                )
            }
        } catch (e: Exception) { Log.d("PlayExtract", "vcloud failed: ${e.javaClass.simpleName}") }
    }

    private fun extractVCloudLink(doc: Document): String? {
        val script = doc.selectFirst("script:containsData(url)")?.data().orEmpty()
        if (script.isBlank()) return null
        Regex("""var\s+url\s*=\s*atob\s*\(\s*atob\s*\(\s*['"]([^'"]+)['"]\s*\)\s*\)""")
            .find(script)?.groupValues?.get(1)
            ?.let { encoded ->
                val decoded = runCatching { base64Decode(encoded) }.getOrNull()
                    ?.let { runCatching { base64Decode(it) }.getOrNull() }
                if (decoded != null && decoded.startsWith("http")) return decoded
            }
        Regex("""var\s+url\s*=\s*['"]([^'"]*)['"]""").find(script)?.groupValues?.get(1)
            ?.takeIf { it.startsWith("http") }
            ?.let { return it }
        return doc.selectFirst("div.card-body h2 a.btn[href]")?.attr("href")?.trim()
            ?.takeIf { it.startsWith("http") }
    }
}

class PlayVegaDrive : ExtractorApi() {
    override val name = "V-Drive"
    override val mainUrl = "https://one.vegadrive.app"
    override val requiresReferer = false

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        try {
            val page = app.get(
                url,
                headers = PlayNet.browserHeaders("https://nexdrive.fit/"),
                timeout = 20L
            )
            val base = PlayNet.getBaseUrl(page.url)
            val token = url.substringAfter("/s/").substringBefore("?")

            val drop = providerLink(base, token, "skydrop")
            if (drop != null && drop.contains("googleusercontent") &&
                !drop.substringAfterLast("/").contains(".zip", true)
            ) {
                callback(newExtractorLink(name, "V-Drive Vegadrop (10Gbps)", drop, ExtractorLinkType.VIDEO))
            }

            val pixel = providerLink(base, token, "pixeldrain")
            if (pixel != null && pixel.contains("pixeldrain.com/u/")) {
                val id = pixel.substringBefore("?").substringBefore("#").substringAfterLast("/")
                if (id.isNotBlank()) {
                    callback(
                        newExtractorLink(name, "V-Drive Pixeldrain", "https://pixeldrain.com/api/file/$id", ExtractorLinkType.VIDEO)
                    )
                }
            }

            val buzz = providerLink(base, token, "buzzheavier")
            if (buzz != null && buzz.contains("bzzhr.co")) {
                callback(newExtractorLink(name, "V-Drive Buzzheavier", buzz, ExtractorLinkType.VIDEO))
            }

            val telegram = providerLink(base, token, "telegram")
            if (telegram != null && telegram.contains("tgfiles")) {
                callback(newExtractorLink(name, "V-Drive Telegram", telegram, ExtractorLinkType.VIDEO))
            }
        } catch (e: Exception) { Log.d("PlayExtract", "vegadrive failed: ${e.javaClass.simpleName}") }
    }

    private suspend fun providerLink(base: String, token: String, provider: String): String? {
        val start = if (provider == "skydrop") {
            "$base/go/$token/skydrop"
        } else {
            "$base/d/$token/$provider"
        }
        return try {
            PlayNet.resolveRedirectTarget(start, "$base/")
        } catch (_: Exception) {
            null
        }
    }
}

class PlayFilePress : ExtractorApi() {
    override val name = "FilePress"
    override val mainUrl = "https://filebee.xyz"
    override val requiresReferer = false

    private val fileId = Regex("""/file/([a-f0-9]{16,40})""")

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val id = fileId.find(url)?.groupValues?.get(1) ?: return
        try {
            val infoRes = app.get(
                "$mainUrl/api/file/get/$id",
                headers = PlayNet.browserHeaders("$mainUrl/"),
                timeout = 15L
            )
            if (!infoRes.isSuccessful) {
                infoRes.close()
                return
            }
            val info = try {
                JSONObject(infoRes.text).optJSONObject("data") ?: return
            } catch (_: Exception) {
                return
            }
            if (isArchiveName(info.optString("name"))) return

            val dotflix = download(id, "dotFlixDownlaod")
            if (dotflix != null && dotflix.startsWith("http")) {
                val direct = resolveDotFlix(dotflix)
                if (direct != null && direct.startsWith("http")) {
                    callback(newExtractorLink(name, "FilePress Instant", direct, ExtractorLinkType.VIDEO))
                }
            }

            val telegram = download(id, "telegramDownload")
            if (telegram != null && telegram.startsWith("http")) {
                callback(newExtractorLink(name, "FilePress Telegram", telegram, ExtractorLinkType.VIDEO))
            }

            val task = download(id, "indexDownlaod")
            if (task != null && task.matches(Regex("[a-f0-9]{16,40}"))) {
                val link = final(task, "indexDownlaod")
                if (link != null) {
                    val probe = PlayNet.probe(link, "$mainUrl/")
                    if (probe != null && probe in 200..299) {
                        callback(newExtractorLink(name, "FilePress Direct", link, ExtractorLinkType.VIDEO))
                    }
                }
            }
        } catch (e: Exception) { Log.d("PlayExtract", "filepress failed: ${e.javaClass.simpleName}") }
    }

    private fun isArchiveName(name: String): Boolean =
        Regex("""(?i)\.(zip|rar|7z)\s*$""").containsMatchIn(name.trim())

    private suspend fun download(id: String, method: String): String? {
        return try {
            val res = app.post(
                "$mainUrl/api/file/downlaod/",
                headers = PlayNet.browserHeaders("$mainUrl/").toMutableMap().apply {
                    put("Content-Type", "application/json")
                    put("Accept", "application/json")
                    put("Origin", mainUrl)
                },
                json = JSONObject()
                    .put("captchaValue", "")
                    .put("id", id)
                    .put("method", method)
                    .toString(),
                timeout = 25L
            )
            if (!res.isSuccessful) return null
            val parsed = try {
                JSONObject(res.text)
            } catch (_: Exception) {
                return null
            }
            if (!parsed.optBoolean("status")) return null
            when (val data = parsed.opt("data")) {
                is String -> data.takeIf { it.isNotBlank() }
                else -> null
            }
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun final(taskId: String, method: String): String? {
        return try {
            val res = app.post(
                "$mainUrl/api/file/downlaod2/",
                headers = PlayNet.browserHeaders("$mainUrl/").toMutableMap().apply {
                    put("Content-Type", "application/json")
                    put("Accept", "application/json")
                    put("Origin", mainUrl)
                },
                json = JSONObject()
                    .put("captchaValue", "")
                    .put("id", taskId)
                    .put("method", method)
                    .toString(),
                timeout = 30L
            )
            if (!res.isSuccessful) return null
            val parsed = try {
                JSONObject(res.text)
            } catch (_: Exception) {
                return null
            }
            if (!parsed.optBoolean("status")) return null
            when (val data = parsed.opt("data")) {
                is String -> data.takeIf { it.startsWith("http") }
                is org.json.JSONArray -> (0 until data.length())
                    .firstNotNullOfOrNull { i ->
                        data.optString(i).takeIf { it.startsWith("http") }
                    }
                else -> null
            }
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun resolveDotFlix(shareUrl: String): String? {
        return try {
            val text = app.get(
                shareUrl,
                headers = PlayNet.browserHeaders("https://new2.dotflix.shop/"),
                timeout = 20L
            ).text
            val code = Regex("""btoa\('([^']+)'\)""").find(text)?.groupValues?.get(1)
                ?: return null
            val obfuscated = java.util.Base64.getEncoder()
                .encodeToString(code.toByteArray())
                .reversed()
            val requestId = List(13) {
                "abcdefghijklmnopqrstuvwxyz0123456789".random()
            }.joinToString("")
            val timestamp = System.currentTimeMillis().toString()
            val res = app.post(
                "https://dotflix.store/api/extract-download",
                headers = PlayNet.browserHeaders("https://new2.dotflix.shop/").toMutableMap().apply {
                    put("Content-Type", "application/json")
                    put("Accept", "application/json")
                    put("X-Request-ID", requestId)
                    put("X-Timestamp", timestamp)
                    put("Origin", "https://new2.dotflix.shop")
                },
                json = JSONObject()
                    .put("requestId", requestId)
                    .put("timestamp", timestamp)
                    .put("data", obfuscated)
                    .toString(),
                timeout = 25L
            )
            if (!res.isSuccessful) return null
            val parsed = try {
                JSONObject(res.text)
            } catch (_: Exception) {
                return null
            }
            if (!parsed.optBoolean("success")) return null
            parsed.optString("downloadUrl").takeIf { it.startsWith("http") }
        } catch (_: Exception) {
            null
        }
    }
}

internal object PlayDirectStub {
    suspend fun resolve(
        url: String,
        referer: String?
    ): String? {
        try {
            val res = app.get(
                url,
                headers = PlayNet.headers(referer ?: "https://nexdrive.fit/"),
                timeout = 20L
            )
            val text = res.text
            val embedded = Regex("""var\s+reurl\s*=\s*"([^"]+)"""").find(text)?.groupValues?.get(1)
                ?: Regex("""'(https://fastdl[^']*dl\.php\?link=[^']+)'""").find(text)?.groupValues?.get(1)
                ?: return null
            val wrapped = Regex("""[?&]r=([A-Za-z0-9+/=_-]+)""").find(embedded)?.groupValues?.get(1)
            val carrier = if (wrapped != null) {
                val padded = if (wrapped.length % 4 > 0) {
                    wrapped + "=".repeat(4 - wrapped.length % 4)
                } else wrapped
                runCatching { base64Decode(padded) }.getOrNull() ?: return null
            } else {
                embedded
            }
            val encoded = Regex("""link=(https?://[^&"']+)""").find(carrier)?.groupValues?.get(1) ?: return null
            val direct = URLDecoder.decode(encoded, "UTF-8")
            return direct.takeIf { it.startsWith("http") }
        } catch (_: Exception) {
            return null
        }
    }
}

class PlayFastDl : ExtractorApi() {
    override val name = "G-Direct"
    override val mainUrl = "https://fastdl.zip"
    override val requiresReferer = false

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val direct = PlayDirectStub.resolve(url, referer) ?: return
        callback(
            newExtractorLink(
                "G-Direct",
                "G-Direct",
                direct,
                ExtractorLinkType.VIDEO
            ) {
                this.headers = mapOf("Referer" to "https://fastdl.zip/")
            }
        )
    }
}

class PlayHubCdn : ExtractorApi() {
    override val name = "HubCdn"
    override val mainUrl = "https://hubcdn.wiki"
    override val requiresReferer = false

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val direct = PlayDirectStub.resolve(url, referer) ?: return
        callback(
            newExtractorLink(
                "HubCdn",
                "G-Direct",
                direct,
                ExtractorLinkType.VIDEO
            ) {
                this.headers = mapOf("Referer" to "https://hubcdn.wiki/")
            }
        )
    }
}

class PlayHblinks : ExtractorApi() {
    override val name = "Hblinks"
    override val mainUrl = "https://hblinks.lol"
    override val requiresReferer = true

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        try {
            val doc = app.get(
                url,
                headers = PlayNet.headers(referer),
                interceptor = PlayNet.killerFor(url),
                timeout = 20L
            ).document
            val seen = mutableSetOf<String>()
            for (a in doc.select("div.entry-content a[href]")) {
                val href = a.attr("href").trim()
                if (!href.startsWith("http") || !seen.add(href)) continue
                val own = PlayNet.extractorFor(href)
                if (own != null) {
                    try {
                        own.getUrl(href, url, subtitleCallback, callback)
                    } catch (e: Exception) { Log.d("PlayExtract", "hblinks extractor failed: ${e.javaClass.simpleName}") }
                } else {
                    loadExtractor(href, url, subtitleCallback, callback)
                }
            }
        } catch (e: Exception) { Log.d("PlayExtract", "hblinks failed: ${e.javaClass.simpleName}") }
    }
}

class PlayHubdrive : ExtractorApi() {
    override val name = "Hubdrive"
    override val mainUrl = "https://hubdrive.pics"
    override val requiresReferer = false

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        try {
            val doc = app.get(
                url,
                headers = PlayNet.headers(referer),
                interceptor = PlayNet.killerFor(url),
                timeout = 20L
            ).document
            val seen = mutableSetOf<String>()
            for (a in doc.select("div.entry-content a[href], main a[href], a[href*='hubcloud']")) {
                val href = a.attr("href").trim()
                if (!href.startsWith("http") || href.contains("/tg/") || !seen.add(href)) continue
                if (href.contains("hubcloud")) {
                    try {
                        PlayHubCloud().getUrl(href, url, subtitleCallback, callback)
                    } catch (e: Exception) { Log.d("PlayExtract", "hubdrive hubcloud failed: ${e.javaClass.simpleName}") }
                }
            }
        } catch (e: Exception) { Log.d("PlayExtract", "hubdrive failed: ${e.javaClass.simpleName}") }
    }
}

class PlayHdStream4u : VidHidePro() {
    override val name = "HdStream4u"
    override val mainUrl = "https://hdstream4u.com"
}

class PlayGofile : ExtractorApi() {
    override val name = "GoFile"
    override val mainUrl = "https://gofile.io"
    override val requiresReferer = false

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        try {
            val code = url.substringAfterLast("/").substringBefore("#")
            if (code.isBlank()) return
            val api = "https://api.gofile.io"
            val token = try {
                JSONObject(
                    app.post("$api/accounts", timeout = 15L).text
                ).getJSONObject("data").getString("token")
            } catch (_: Exception) {
                return
            }
            val wt = try {
                Regex("""appdata\.wt\s*=\s*["']([^"']+)["']""").find(
                    app.get("$api/dist/js/global.js", timeout = 15L).text
                )?.groupValues?.get(1)
            } catch (_: Exception) {
                null
            }
            val contentUrl = if (wt.isNullOrBlank()) "$api/contents/$code?wt=$token"
            else "$api/contents/$code?wt=$wt"
            val contentRes = app.get(
                contentUrl,
                headers = mapOf("Authorization" to "Bearer $token"),
                timeout = 20L
            ).text
            val data = JSONObject(contentRes).getJSONObject("data")
            val children = data.optJSONObject("children") ?: return
            for (key in children.keys()) {
                val child = children.optJSONObject(key) ?: continue
                val link = child.optString("link").takeIf { it.startsWith("http") } ?: continue
                val name = child.optString("name")
                val size = child.optLong("size", 0L)
                val sizeText = if (size > 0) "${size / 1024 / 1024} MB" else ""
                val inner = listOf(name.take(60), sizeText).filter { it.isNotBlank() }.joinToString(" | ")
                val quality = PlayNet.getIndexQuality(name)
                callback(
                    newExtractorLink(
                        "GoFile",
                        if (inner.isBlank()) "GoFile" else "GoFile [$inner]",
                        link,
                        ExtractorLinkType.VIDEO
                    ) {
                        this.quality = quality
                        this.headers = mapOf("Authorization" to "Bearer $token")
                    }
                )
            }
        } catch (e: Exception) { Log.d("PlayExtract", "gofile failed: ${e.javaClass.simpleName}") }
    }
}

internal object PlayCrypto {

    private fun evpBytesToKey(
        password: ByteArray,
        salt: ByteArray,
        keyLen: Int = 32,
        ivLen: Int = 16
    ): Pair<ByteArray, ByteArray> {
        val md = java.security.MessageDigest.getInstance("MD5")
        val out = ArrayList<Byte>(keyLen + ivLen)
        var prev = ByteArray(0)
        while (out.size < keyLen + ivLen) {
            md.reset()
            md.update(prev)
            md.update(password)
            md.update(salt)
            prev = md.digest()
            out.addAll(prev.toList())
        }
        return out.subList(0, keyLen).toByteArray() to
            out.subList(keyLen, keyLen + ivLen).toByteArray()
    }

    fun aesEncrypt(plain: String, passphrase: String): String? = try {
        val salt = java.security.SecureRandom().generateSeed(8)
        val (key, iv) = evpBytesToKey(passphrase.toByteArray(Charsets.UTF_8), salt)
        val cipher = javax.crypto.Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(javax.crypto.Cipher.ENCRYPT_MODE, javax.crypto.spec.SecretKeySpec(key, "AES"), javax.crypto.spec.IvParameterSpec(iv))
        val out = "Salted__".toByteArray(Charsets.UTF_8) + salt + cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        java.util.Base64.getEncoder().encodeToString(out)
            .replace("+", "-")
            .replace("/", "_")
            .replace("=", "")
    } catch (_: Exception) {
        null
    }

    fun aesDecrypt(data: String, passphrase: String): String? = try {
        val b64 = data.trim()
            .replace("-", "+")
            .replace("_", "/")
            .let { if (it.length % 4 != 0) it + "=".repeat(4 - it.length % 4) else it }
        val raw = java.util.Base64.getDecoder().decode(b64)
        if (raw.size < 17 || String(raw, 0, 8, Charsets.UTF_8) != "Salted__") return null
        val salt = raw.copyOfRange(8, 16)
        val (key, iv) = evpBytesToKey(passphrase.toByteArray(Charsets.UTF_8), salt)
        val cipher = javax.crypto.Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(javax.crypto.Cipher.DECRYPT_MODE, javax.crypto.spec.SecretKeySpec(key, "AES"), javax.crypto.spec.IvParameterSpec(iv))
        String(cipher.doFinal(raw.copyOfRange(16, raw.size)), Charsets.UTF_8)
    } catch (_: Exception) {
        null
    }
}

open class PlayGDFlix : ExtractorApi() {
    override val name = "GDFlix"
    override val mainUrl = "https://*.gdflix.*"
    override val requiresReferer = false

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        try {
            val res = app.get(url, headers = PlayNet.headers(referer), timeout = 20L)
            val doc = res.document
            val base = PlayNet.getBaseUrl(res.url)
            val fileName = doc.select("ul > li.list-group-item:contains(Name)").text()
                .substringAfter("Name :").trim()
                .ifBlank { doc.title().substringAfter("GDFlix |").trim() }
            val sizeText = doc.select("ul > li.list-group-item:contains(Size)").text()
                .substringAfter("Size :").substringBefore("|").trim()
            val quality = PlayNet.getIndexQuality(fileName)

            suspend fun emit(link: String, server: String, probe: Boolean = true) {
                if (!link.startsWith("http")) return
                if (probe && !link.contains("pixeldrain.") && !PlayNet.servesFile(link, PlayNet.headers(base))) return
                val extras = listOf(fileName, sizeText).filter { it.isNotBlank() }.joinToString(" ")
                callback(
                    newExtractorLink(
                        "GDFlix",
                        "GDFlix $server [$extras]",
                        link,
                        ExtractorLinkType.VIDEO
                    ) {
                        this.quality = quality
                        this.referer = base
                    }
                )
            }

            for (a in doc.select("div.text-center a[href], div.mb-4 > a, a.btn")) {
                val text = a.text()
                val link = a.attr("href").trim()
                if (link.isBlank() || link.startsWith("#")) continue
                val abs = PlayNet.absolute(link, base)
                when {
                    text.contains("Login To DL", true) || link.startsWith("/login") -> {}
                    text.contains("DRIVEBOT", true) || link.contains("drivebot") ->
                        driveBot(abs, fileName, sizeText, quality, callback)
                    text.contains("FAST CLOUD", true) || text.contains("CLOUD DOWNLOAD", true) ||
                        text.contains("ZIPDISK", true) ->
                        fastCloud(abs, res.url, base) { final -> emit(final, "FastCloud", probe = false) }
                    text.contains("Instant DL", true) || text.contains("Instant Download", true) ->
                        PlayNet.resolveInstant(abs, res.url)?.let { emit(it, "Instant Download") }
                    text.contains("10GBPS", true) -> {
                        try {
                            val target = PlayNet.resolveRedirectTarget(abs, res.url)
                            if (target != null) {
                                val direct = PlayNet.unwrapLocalUrlParam(target)
                                emit(direct, "10Gbps")
                            }
                        } catch (e: Exception) { Log.d("PlayExtract", "gdflix target failed: ${e.javaClass.simpleName}") }
                    }
                    text.contains("DIRECT DL", true) || text.contains("DIRECT SERVER", true) -> {
                        if (PlayNet.isTransferIt(abs)) {
                            PlayNet.resolveTransferIt(abs, fileName)?.let { emit(it, "MGT Server", probe = false) }
                        } else {
                            emit(abs, "Direct")
                        }
                    }
                    text.contains("FSL", true) -> emit(abs, "FSL")
                    text.contains("S3 SERVER", true) -> emit(abs, "S3 Server")
                    text.contains("PDL SERVER", true) -> emit(abs, "PDL Server")
                    text.contains("MEGA SERVER", true) -> emit(abs, "Mega Server")
                    link.contains("pixeldrain") -> {
                        val pixelBase = PlayNet.getBaseUrl(link)
                        val final = if (link.contains("download", true)) link
                        else "$pixelBase/api/file/${link.substringAfterLast("/")}"
                        emit(final, "Pixeldrain")
                    }
                    link.contains("gofile") ->
                        PlayGofile().getUrl(abs, res.url, subtitleCallback, callback)
                }
            }
        } catch (e: Exception) { Log.d("PlayExtract", "gdflix emit failed: ${e.javaClass.simpleName}") }
    }

    private suspend fun fastCloud(
        cloudUrl: String,
        referer: String,
        base: String,
        emit: suspend (String) -> Unit
    ) {
        try {
            val page = app.get(cloudUrl, headers = PlayNet.browserHeaders(referer), timeout = 20L)
            val body = page.text
            val cookie = page.cookies.entries.joinToString("; ") { "${it.key}=${it.value}" }
            page.close()
            val key = Regex("""formData\.append\(\s*['"]key['"]\s*,\s*['"]([a-f0-9]+)['"]\s*\)""", RegexOption.IGNORE_CASE)
                .find(body)?.groupValues?.get(1) ?: return
            val token = Regex("""cf_token\s*=\s*["']([^"']*)["']""").find(body)?.groupValues?.get(1).orEmpty()
            val action = if (Regex("""id=["']quick["']""").containsMatchIn(body) && !Regex("""id=["']cloud["']""").containsMatchIn(body)) "quick" else "cloud"
            val form = MultipartBody.Builder().setType(MultipartBody.FORM)
                .addFormDataPart("action", action)
                .addFormDataPart("key", key)
                .addFormDataPart("action_token", token)
                .build()
            val host = PlayNet.hostOf(cloudUrl)
            val request = Request.Builder()
                .url(cloudUrl)
                .header("User-Agent", PLAY_UA)
                .header("Referer", cloudUrl)
                .header("x-token", host)
                .header("Cookie", cookie)
                .post(form)
                .build()
            val answer = try {
                app.baseClient.newBuilder().callTimeout(20, TimeUnit.SECONDS).build()
                    .newCall(request).execute().use { r -> r.body?.string().orEmpty() }
            } catch (_: Exception) {
                return
            }
            val json = try {
                JSONObject(answer)
            } catch (_: Exception) {
                return
            }
            val next = json.optString("visit_url").ifBlank { json.optString("Quick_url") }
                .ifBlank { json.optString("url") }.takeIf { it.isNotBlank() } ?: return
            val taskUrl = PlayNet.absolute(next, base)
            val xhr = mapOf(
                "User-Agent" to PLAY_UA,
                "Referer" to taskUrl,
                "Cookie" to cookie,
                "X-Requested-With" to "XMLHttpRequest"
            )
            var redirect: String? = null
            for (i in 0 until 8) {
                val res = app.get(taskUrl, headers = xhr, timeout = 15L)
                val text = res.text
                res.close()
                val j = try {
                    JSONObject(text)
                } catch (_: Exception) {
                    null
                }
                redirect = j?.optString("redirect")?.takeIf { it.isNotBlank() }
                if (redirect != null) break
                delay(1500)
            }
            val target = redirect?.let { PlayNet.absolute(it, base) } ?: return
            val pageHeaders = mapOf("User-Agent" to PLAY_UA, "Referer" to cloudUrl, "Cookie" to cookie)
            val finalHtml = app.get(target, headers = pageHeaders, timeout = 20L).text
            val doc = org.jsoup.Jsoup.parse(finalHtml)
            val links = doc.select("div.card-body a[href], div.text-center a.btn-success[href], a.btn-success[href], a[href*='.workers.dev/']")
                .map { it.attr("href").trim() }
                .filter { it.startsWith("http") }
                .distinct()
            for (raw in links) {
                val final = Regex("""(?i)\.zip(?=\?|$)""").replace(raw, "")
                if (PlayNet.servesMedia(final, pageHeaders)) emit(final)
            }
        } catch (e: Exception) { Log.d("PlayExtract", "gdflix fastcloud failed: ${e.javaClass.simpleName}") }
    }

    private suspend fun driveBot(
        url: String,
        fileName: String,
        sizeText: String,
        quality: Int,
        callback: (ExtractorLink) -> Unit
    ) {
        try {
            val page = app.get(url, headers = PlayNet.headers(), timeout = 20L)
            val body = page.text
            val token = Regex("""formData\.append\('token', '([a-f0-9]+)'""")
                .find(body)?.groupValues?.get(1)
            val downloadId = Regex("""fetch\('/download\?id=([a-zA-Z0-9/+]+)'""")
                .find(body)?.groupValues?.get(1)
            if (token == null || downloadId == null) return
            val answer = app.post(
                PlayNet.absolute("/download?id=$downloadId", PlayNet.getBaseUrl(page.url)),
                headers = mapOf(
                    "User-Agent" to PLAY_UA,
                    "Referer" to page.url,
                    "Content-Type" to "application/x-www-form-urlencoded"
                ),
                data = mapOf("token" to token),
                timeout = 20L
            ).text
            val link = Regex(""""url"\s*:\s*"(.*?)"""").find(answer)?.groupValues?.get(1)
                ?.replace("\\", "")
            if (!link.isNullOrBlank() && link.startsWith("http")) {
                val extras = listOf(fileName, sizeText).filter { it.isNotBlank() }.joinToString(" ")
                callback(
                    newExtractorLink(
                        "GDFlix",
                        "GDFlix DriveBot [$extras]",
                        link,
                        ExtractorLinkType.VIDEO
                    ) { this.quality = quality }
                )
            }
        } catch (e: Exception) { Log.d("PlayExtract", "gdflix drivebot failed: ${e.javaClass.simpleName}") }
    }
}

class PlayGDLink : PlayGDFlix() {
    override val mainUrl = "https://gdlink.*"
}

internal object PlayNxsha {
    private const val PASSPHRASE = "S8x!Jk4ZP1uG8\$my"
    private const val BASE = "https://nxsha.space"
    private const val TMDB_PROXY = "https://db.speedracelight.com/3"

    private suspend fun apiGet(path: String, payload: Map<String, String>, referer: String): String? {
        val obj = payload.toMutableMap()
        obj["_req_ts"] = System.currentTimeMillis().toString()
        obj["_req_salt"] = (1..10).map { ('a' + (0..35).random()) }.joinToString("")
        val q = PlayCrypto.aesEncrypt(org.json.JSONObject(obj).toString(), PASSPHRASE) ?: return null
        return try {
            app.get(
                "$BASE$path?q=${java.net.URLEncoder.encode(q, "UTF-8")}",
                headers = PlayNet.headers(referer),
                timeout = 20L
            ).text
        } catch (_: Exception) {
            null
        }
    }

    private fun <T> decodeHash(body: String?, clazz: Class<T>): T? {
        if (body.isNullOrBlank()) return null
        val hash = Regex(""""_hash"\s*:\s*"([^"]+)"""").find(body)?.groupValues?.get(1) ?: return null
        val plain = PlayCrypto.aesDecrypt(hash, PASSPHRASE) ?: return null
        return try {
            ObjectMapper().readValue(plain, clazz)
        } catch (_: Exception) {
            null
        }
    }

    private class NxServers(@JsonProperty("servers") val servers: List<NxServer>? = null)
    private class NxServer(
        @JsonProperty("name") val name: String? = null,
        @JsonProperty("scraper") val scraper: String? = null,
        @JsonProperty("webSupport") val webSupport: Boolean? = null
    )

    private class NxSources(@JsonProperty("sources") val sources: List<NxSource>? = null)
    private class NxSource(
        @JsonProperty("url") val url: String? = null,
        @JsonProperty("quality") val quality: String? = null,
        @JsonProperty("label") val label: String? = null,
        @JsonProperty("isEmbed") val isEmbed: Boolean? = null,
        @JsonProperty("type") val type: String? = null
    )

    private class NxSubs(@JsonProperty("subtitles") val subtitles: List<NxSub>? = null)
    private class NxSub(
        @JsonProperty("title") val title: String? = null,
        @JsonProperty("language") val language: String? = null,
        @JsonProperty("uri") val uri: String? = null
    )

    private suspend fun imdbToTmdb(imdbId: String): String? {
        val body = try {
            app.get("$TMDB_PROXY/find/$imdbId?external_source=imdb_id", timeout = 15L).text
        } catch (_: Exception) {
            return null
        }
        return Regex(""""movie_results"\s*:\s*\[\s*\{[^}]*?"id"\s*:\s*(\d+)""")
            .find(body)?.groupValues?.get(1)
    }

    suspend fun resolve(
        embedUrl: String,
        label: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        return try {
            val tvMatch = Regex("/embed/tv/(\\d+)/(\\d+)/(\\d+)").find(embedUrl)
            val movieMatch = Regex("/embed/movie/(tt\\d+)").find(embedUrl)
            var tmdbId: String? = null
            var imdbId = ""
            var type = "movie"
            var season = ""
            var episode = ""
            if (tvMatch != null) {
                tmdbId = tvMatch.groupValues[1]
                season = tvMatch.groupValues[2]
                episode = tvMatch.groupValues[3]
                type = "tv"
            } else if (movieMatch != null) {
                imdbId = movieMatch.groupValues[1]
                tmdbId = imdbToTmdb(imdbId)
                    ?: Regex("/embed/movie/(\\d+)").find(embedUrl)?.groupValues?.get(1)
            } else {
                return false
            }
            val tmdb = tmdbId ?: return false

            val base = mapOf(
                "tmdbId" to tmdb, "imdb_id" to imdbId, "type" to type,
                "season" to season, "episode" to episode
            )
            val serversBody = apiGet("/api/servers", base, embedUrl) ?: return false
            val servers = decodeHash(serversBody, NxServers::class.java)?.servers ?: return false

            var any = false
            coroutineScope {
                servers.map { server ->
                    async(Dispatchers.IO) {
                        if (server.webSupport == false) return@async
                        val scraper = server.scraper ?: return@async
                        val sourcesBody = try {
                            apiGet(
                                "/api/sources",
                                base + mapOf("ex_lang" to "false", "provider" to scraper),
                                embedUrl
                            )
                        } catch (_: Exception) {
                            null
                        } ?: return@async
                        val sources = decodeHash(sourcesBody, NxSources::class.java)?.sources ?: return@async
                        for (src in sources) {
                            val url = src.url?.trim()?.takeIf { it.startsWith("http") } ?: continue
                            if (src.isEmbed == true) continue
                            val name = PlayLabels.buildLabel("multimovies", "", "$label ${server.name ?: ""}")
                            val linkType = when (src.type?.lowercase()) {
                                "m3u8", "hls" -> ExtractorLinkType.M3U8
                                "mpd", "dash" -> ExtractorLinkType.DASH
                                "mp4", "video" -> ExtractorLinkType.VIDEO
                                else -> ExtractorLinkType.M3U8
                            }
                            val qualityNum = Regex("(2160|1080|720|480|360)")
                                .find(src.label ?: src.quality ?: "")?.groupValues?.get(1)?.toIntOrNull()
                            callback(
                                newExtractorLink("JustPlay", name, url, linkType) {

                                    this.headers = mapOf("Referer" to "$BASE/")
                                    qualityNum?.let { this.quality = it }
                                }
                            )
                            any = true
                        }
                    }
                }.forEach { it.join() }
            }

            try {
                val subsBody = apiGet("/api/subtitles", base, embedUrl)
                decodeHash(subsBody, NxSubs::class.java)?.subtitles?.forEach { sub ->
                    val uri = sub.uri?.trim()?.takeIf { it.startsWith("http") } ?: return@forEach
                    val name = sub.title?.takeIf { it.isNotBlank() }
                        ?: sub.language?.takeIf { it.isNotBlank() } ?: "English"
                    subtitleCallback(newSubtitleFile(name, uri) {})
                }
            } catch (e: Exception) { Log.d("PlayExtract", "nxsub subtitle failed: ${e.javaClass.simpleName}") }
            any
        } catch (_: Exception) {
            false
        }
    }
}

internal object PlayVidout {
    private const val REFERER = "https://vidout.pages.dev/"
    private const val GITHUB_RAW = "https://raw.githubusercontent.com/Watchout2025/api/refs/heads/main"

    private val langNames = mapOf(
        "eng" to "English", "hin" to "Hindi", "spa" to "Spanish", "fre" to "French",
        "ger" to "German", "ita" to "Italian", "por" to "Portuguese", "rus" to "Russian",
        "zho" to "Chinese", "ara" to "Arabic", "kor" to "Korean", "jpn" to "Japanese",
        "tam" to "Tamil", "tel" to "Telugu", "kan" to "Kannada", "mal" to "Malayalam"
    )

    private suspend fun getText(url: String): String? = try {
        val res = app.get(url, headers = PlayNet.headers(), timeout = 15L)
        if (res.isSuccessful) res.text else null
    } catch (_: Exception) {
        null
    }

    suspend fun resolve(
        embedUrl: String,
        label: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        return try {
            val tvMatch = Regex("/tv/(\\d+)/(?:s(\\d+)|(\\d+))/(?:e(\\d+)|(\\d+))", RegexOption.IGNORE_CASE)
                .find(embedUrl)
            val movieMatch = Regex("/movie/(tt\\d+|\\d+)", RegexOption.IGNORE_CASE).find(embedUrl)

            var streamUrl: String? = null
            var tmdbId: String? = null
            var season: Int? = null
            var episode: Int? = null
            if (tvMatch != null) {
                tmdbId = tvMatch.groupValues[1]
                season = (tvMatch.groupValues[2].ifEmpty { tvMatch.groupValues[3] }).toIntOrNull()
                episode = (tvMatch.groupValues[4].ifEmpty { tvMatch.groupValues[5] }).toIntOrNull()
                if (tmdbId == null || season == null || episode == null) return false
                val body = getText("$GITHUB_RAW/hls/tv/$tmdbId/S$season.json") ?: return false
                streamUrl = Regex("\"$episode\"\\s*:\\s*\"([^\"]+)\"").find(body)?.groupValues?.get(1)
            } else if (movieMatch != null) {
                val id = movieMatch.groupValues[1]
                tmdbId = if (id.startsWith("tt")) {
                    val body = try {
                        app.get(
                            "https://db.speedracelight.com/3/find/$id?external_source=imdb_id",
                            timeout = 15L
                        ).text
                    } catch (_: Exception) {
                        return false
                    }
                    Regex("\"movie_results\"\\s*:\\s*\\[\\s*\\{[^}]*?\"id\"\\s*:\\s*(\\d+)")
                        .find(body)?.groupValues?.get(1)
                } else id
                streamUrl = tmdbId?.let { getText("$GITHUB_RAW/hls/movie/$it")?.trim()?.takeIf { s -> s.startsWith("http") } }
            } else {
                return false
            }

            var url = streamUrl ?: return false
            url = PlayNet.deEsc(url)
            val lower = url.lowercase()

            if (url.contains("#")) return false
            if (lower.endsWith(".txt") && !lower.contains("/hls3/")) return false
            if (!lower.contains(".m3u8") && !lower.endsWith(".txt") && !lower.contains("/stream/")) {
                return false
            }

            val name = PlayLabels.buildLabel("multimovies", "", label)
            callback(
                newExtractorLink("JustPlay", name, url, ExtractorLinkType.M3U8) {
                    this.headers = mapOf("Referer" to REFERER)
                }
            )
            loadCdnSubtitles(url, subtitleCallback)
            loadGithubSubtitles(tmdbId, season, episode, subtitleCallback)
            true
        } catch (_: Exception) {
            false
        }
    }

    private suspend fun loadCdnSubtitles(streamUrl: String, subtitleCallback: (SubtitleFile) -> Unit) {
        try {
            val m = Regex("/([^/]+)/hls3/([^/]+)/([^/]+)/([^/]+)_(?:,|[nhl]/)").find(streamUrl) ?: return
            val (srv, prefix, folderId, filePrefix) = m.destructured
            for ((code, name) in langNames) {
                val cdn = "https://$srv.acek-cdn.com/vtt/$prefix/$folderId/${filePrefix}_$code.vtt"
                subtitleCallback(newSubtitleFile(name, cdn) {
                    this.headers = mapOf("Referer" to REFERER)
                })
            }
        } catch (e: Exception) { Log.d("PlayExtract", "cdn subtitles failed: ${e.javaClass.simpleName}") }
    }

    private suspend fun loadGithubSubtitles(
        tmdbId: String?,
        season: Int?,
        episode: Int?,
        subtitleCallback: (SubtitleFile) -> Unit
    ) {
        if (tmdbId == null) return
        try {
            val path = if (season != null && episode != null) {
                "sub/tv/$tmdbId/$season/$episode/subtitles.json"
            } else {
                "sub/movie/$tmdbId/subtitles.json"
            }
            val body = getText("$GITHUB_RAW/$path") ?: return
            for (m in Regex(""""([a-z]{2})"\s*:\s*"(https?[^"]+)"""").findAll(body)) {
                subtitleCallback(newSubtitleFile(m.groupValues[1].uppercase(), PlayNet.deEsc(m.groupValues[2])) {})
            }
        } catch (e: Exception) { Log.d("PlayExtract", "github subtitles failed: ${e.javaClass.simpleName}") }
    }
}

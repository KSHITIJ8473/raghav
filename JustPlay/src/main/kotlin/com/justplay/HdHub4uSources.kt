package com.justplay

import android.util.Base64
import com.lagradost.api.Log
import com.lagradost.cloudstream3.app
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import org.jsoup.Jsoup
import java.net.URI
import java.net.URLDecoder
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

data class HdHub4uResolved(
    val name: String,
    val url: String,
    val headers: Map<String, String>,
    val isM3u8: Boolean,
    val subtitle: String? = null
)

private data class HdHub4uTarget(
    val name: String,
    val url: String,
    val headers: Map<String, String>,
    val isM3u8: Boolean
)

object HdHub4uSources {
    private const val TAG = "HDHub4u"
    const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    private const val FALLBACK_DOMAIN = "https://new17.hdhub4u.cl"
    private const val TURBO_KEY_HEX = "1d54a1d53c1d56e1d6811d53c1d6831d"
    private const val TURBO_SALT_HEX = "1f5101f5dd1f5111f6aa1f6e126a1"

    private val statusHosts = listOf(
        "https://h4.suncdn.org/host/",
        "https://points.topapii.com/host/",
        "https://ml.theapii.org/host/",
        "https://dns.pingora.fyi/v2/host",
        "https://cdn.hub4u.cloud/host/"
    )

    @Volatile
    private var cachedDomain: String? = null

    @Volatile
    private var cachedAt = 0L

    private data class HtmlCache(val value: String, val at: Long)

    private val htmlCache = LinkedHashMap<String, HtmlCache>(64, 0.75f, true)
    private val htmlLock = Any()
    private const val HTML_TTL = 2 * 60_000L
    private const val HTML_MAX = 32

    private fun cachedHtml(url: String): String? {
        synchronized(htmlLock) {
            val entry = htmlCache[url] ?: return null
            if (System.currentTimeMillis() - entry.at > HTML_TTL) {
                htmlCache.remove(url)
                return null
            }
            return entry.value
        }
    }

    private fun cacheHtml(url: String, value: String) {
        synchronized(htmlLock) {
            htmlCache[url] = HtmlCache(value, System.currentTimeMillis())
            while (htmlCache.size > HTML_MAX) {
                htmlCache.remove(htmlCache.keys.first())
            }
        }
    }

    private fun log(where: String, e: Exception) {
        if (e is CancellationException) return
        Log.d(TAG, "$where: ${e.message}")
    }

    fun headers(referer: String? = null): Map<String, String> {
        val map = linkedMapOf(
            "User-Agent" to UA,
            "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
            "Accept-Language" to "en-US,en;q=0.9",
            "Cache-Control" to "no-cache"
        )
        if (referer != null) map["Referer"] = referer
        return map
    }

    suspend fun domain(): String {
        val now = System.currentTimeMillis()
        cachedDomain?.let { if (now - cachedAt < 10 * 60_000L) return it }
        for (status in statusHosts) {
            try {
                val res = app.get(
                    status,
                    headers = mapOf("User-Agent" to UA, "Referer" to "https://hdhub4u.hot/"),
                    timeout = 8_000L
                )
                if (!res.isSuccessful) continue
                val encoded = JSONObject(res.text).optString("c")
                if (encoded.isBlank()) continue
                val decoded = String(Base64.decode(encoded, Base64.DEFAULT), Charsets.UTF_8)
                val url = decoded.substringBefore("?").trim()
                if (url.startsWith("http")) {
                    val clean = url.trimEnd('/')
                    cachedDomain = clean
                    cachedAt = now
                    return clean
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                log("domain", e)
            }
        }
        for (ping in listOf("https://dns.pingora.fyi/v2/ping", "https://cdn.hub4u.cloud/v2/ping")) {
            try {
                val res = app.get(
                    ping,
                    headers = mapOf("User-Agent" to UA),
                    timeout = 8_000L
                )
                if (!res.isSuccessful) continue
                val encoded = JSONObject(res.text).optJSONObject("info")?.optString("c") ?: continue
                val decoded = String(Base64.decode(encoded, Base64.DEFAULT), Charsets.UTF_8)
                val url = decoded.substringBefore("?").trim()
                if (url.startsWith("http")) {
                    val clean = url.trimEnd('/')
                    cachedDomain = clean
                    cachedAt = now
                    return clean
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                log("domain", e)
            }
        }
        cachedDomain = FALLBACK_DOMAIN
        cachedAt = now
        return FALLBACK_DOMAIN
    }

    suspend fun page(url: String, referer: String? = null): String? {
        return text(url, referer, timeout = 30_000L)
    }

    private suspend fun text(
        url: String,
        referer: String? = null,
        timeout: Long = 15_000L,
        allowRedirects: Boolean = true
    ): String? {
        if (allowRedirects) {
            cachedHtml(url)?.let { return it }
        }
        return try {
            val res = app.get(
                url,
                headers = headers(referer),
                timeout = timeout,
                allowRedirects = allowRedirects
            )
            if (res.isSuccessful) {
                if (allowRedirects && res.code == 200 && res.text.isNotEmpty() &&
                    res.text.length <= 500_000
                ) {
                    cacheHtml(url, res.text)
                }
                res.text
            } else {
                null
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            log("text", e)
            null
        }
    }

    private suspend fun probeVideo(url: String, hdrs: Map<String, String>): Boolean {
        val host = HdHub4uPages.hostOf(url)
        if ("stape" !in host && "streamtape" !in host) return true
        return try {
            val res = app.get(
                url,
                headers = hdrs + mapOf("Range" to "bytes=0-1023"),
                timeout = 8_000L
            )
            res.isSuccessful && (res.code == 200 || res.code == 206)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            log("probeVideo", e)
            false
        }
    }

    suspend fun resolveEntry(entry: HdHub4uEntry, base: String): List<HdHub4uResolved> {
        val out = mutableListOf<HdHub4uResolved>()
        for (target in resolveChain(entry.url, base, 0)) {
            if (isSitePage(target.url)) continue
            if (HdHub4uPages.isWatchHost(target.url) || target.isM3u8) {
                val streams = resolveWatch(target.url, base)
                if (streams.isNotEmpty()) {
                    out.addAll(streams)
                } else if (target.url.endsWith(".m3u8") || "master.txt" in target.url) {
                    out.add(HdHub4uResolved(target.name, target.url, target.headers, true))
                }
            } else if (probeVideo(target.url, target.headers)) {
                out.add(HdHub4uResolved(target.name, target.url, target.headers, false))
            }
        }
        return out.distinctBy { it.url }.take(40)
    }

    private suspend fun resolveChain(url: String, base: String, depth: Int): List<HdHub4uTarget> {
        if (depth > 4) return emptyList()
        val host = HdHub4uPages.hostOf(url)
        return when {
            "greenmotors" in host -> {
                val target = idLinkTarget(url, base) ?: return emptyList()
                resolveChain(target, base, depth + 1)
            }
            "hblinks" in host -> resolveAll(hblinksTargets(url, base), base, depth + 1)
            "hubdrive" in host -> resolveAll(hubdriveLinks(url, base), base, depth + 1)
            "hubcloud" in host -> hubcloudDirect(url, base).map {
                HdHub4uTarget(it.first, it.second, headers(base), false)
            }
            "hubcdn" in host -> hubcdnDirect(url, base)?.let {
                listOf(HdHub4uTarget("Instant", it, headers(base), false))
            } ?: emptyList()
            "4khdhub" in host -> resolveAll(fourKLinks(url, base), base, depth + 1)
            else -> listOf(
                HdHub4uTarget(
                    "Server",
                    url,
                    headers(base),
                    url.endsWith(".m3u8") || "master.txt" in url
                )
            )
        }
    }

    private suspend fun resolveAll(urls: List<String>, base: String, depth: Int): List<HdHub4uTarget> {
        return urls.chunked(4).flatMap { chunk ->
            coroutineScope {
                chunk.map { async { resolveChain(it, base, depth) } }.awaitAll()
            }.flatten()
        }
    }

    private suspend fun resolveWatch(url: String, base: String): List<HdHub4uResolved> {
        val host = HdHub4uPages.hostOf(url)
        return when {
            "playdrive" in host || "play4u" in host -> paPlayStreams(url)
            "vidaraa" in host -> vidaraaStreams(url)
            "hdstream4u" in host -> hdstream4uStreams(url)
            "hubstream" in host -> hubstreamTargets(url).flatMap { resolveWatch(it, base) }
            "turboembed" in host -> {
                if ("/e/" in url) {
                    listOf(HdHub4uResolved("TurboEmbed", url, mapOf("Referer" to "https://$host/"), true))
                } else {
                    turboStreams(url)
                }
            }
            url.endsWith(".m3u8") || "master.txt" in url ->
                listOf(HdHub4uResolved("Watch", url, mapOf("Referer" to base), true))
            else -> emptyList()
        }
    }

    private suspend fun paPlayStreams(url: String): List<HdHub4uResolved> {
        val html = text(url) ?: return emptyList()
        val payload = extractVar(html, "__PA_PLAY__") ?: return emptyList()
        val obj = try {
            JSONObject(payload)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            log("paPlayStreams", e)
            return emptyList()
        }
        val key = Regex("""window\.__PA_SEAL_KEY__\s*=\s*"([^"]*)"""")
            .find(html)?.groupValues?.get(1)?.takeIf { it.isNotBlank() } ?: "pa4u-stream-seal-v1"
        val host = HdHub4uPages.hostOf(url)
        val streams = obj.optJSONArray("streams") ?: return emptyList()
        val out = mutableListOf<HdHub4uResolved>()
        for (i in 0 until streams.length()) {
            val stream = streams.optJSONObject(i) ?: continue
            val sealed = stream.optString("m3u8_url").ifBlank { stream.optString("m3u8_path") }
            val link = unseal(sealed, key)
            if (link.startsWith("http")) {
                out.add(
                    HdHub4uResolved(
                        "PlayDrive",
                        link,
                        mapOf("Referer" to "https://$host/", "Origin" to "https://$host"),
                        true
                    )
                )
            }
        }
        return out
    }

    private suspend fun vidaraaStreams(url: String): List<HdHub4uResolved> {
        val code = url.substringBefore("?").substringBefore("#").trimEnd('/').substringAfterLast('/')
        if (code.isBlank()) return emptyList()
        val body = JSONObject().put("filecode", code).put("device", "android").toString()
            .toRequestBody("application/json; charset=utf-8".toMediaTypeOrNull())
        val res = try {
            app.post(
                "https://vidaraa.cc/api/stream",
                headers = mapOf(
                    "User-Agent" to UA,
                    "Content-Type" to "application/json",
                    "Referer" to url
                ),
                requestBody = body,
                timeout = 20_000L
            )
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            log("vidaraaStreams", e)
            return emptyList()
        }
        val obj = try {
            JSONObject(res.text)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            log("vidaraaStreams", e)
            return emptyList()
        }
        val stream = obj.optString("streaming_url")
        if (!stream.startsWith("http")) return emptyList()
        val subtitle = obj.optJSONArray("subtitles")?.optJSONObject(0)
            ?.optString("file_path")?.takeIf { it.startsWith("http") }
        return listOf(
            HdHub4uResolved(
                "Vidaraa",
                stream,
                mapOf("Referer" to "https://vidaraa.cc/"),
                true,
                subtitle
            )
        )
    }

    private suspend fun hdstream4uStreams(url: String): List<HdHub4uResolved> {
        val html = text(url) ?: return emptyList()
        val marker = html.indexOf("return p}(")
        if (marker < 0) return emptyList()
        val segment = html.substring(marker + "return p}(".length)
        val match = Regex(
            """^(.*?),(\d+),(\d+),'([^']*)'\.split\('\|'\)""",
            RegexOption.DOT_MATCHES_ALL
        ).find(segment) ?: return emptyList()
        val payload = match.groupValues[1]
        val radix = match.groupValues[2].toIntOrNull() ?: return emptyList()
        val keys = match.groupValues[4].split("|")
        var unpacked = Regex("""\\x([0-9a-fA-F]{2})""").replace(payload) {
            it.groupValues[1].toInt(16).toChar().toString()
        }
        for (i in keys.indices.reversed()) {
            val token = baseN(i, radix)
            if (keys[i].isNotEmpty()) {
                unpacked = Regex("""\b${Regex.escape(token)}\b""").replace(unpacked, keys[i])
            }
        }
        var urls = Regex(""""(https?://[^"]+\.m3u8[^"]*)"""")
            .findAll(unpacked).map { it.groupValues[1] }.toList()
        if (urls.isEmpty()) {
            urls = Regex("""(https?://[^"'\s]+\.m3u8[^"'\s]*)""")
                .findAll(unpacked).map { it.groupValues[1] }.toList()
        }
        val subtitle = Regex("""file:"(https?://[^"]+\.vtt)"""")
            .find(unpacked)?.groupValues?.get(1)
        return urls.distinct().map {
            HdHub4uResolved("HDStream4u", it, mapOf("Referer" to "https://hdstream4u.com/"), true, subtitle)
        }
    }

    private suspend fun hubstreamTargets(url: String): List<String> {
        val hash = url.substringAfter("#", "").substringBefore("&").trim()
        if (hash.isBlank()) return emptyList()
        val res = try {
            app.get(
                "https://hubstream.art/api/public/resolve?file1=" +
                    java.net.URLEncoder.encode(hash, "UTF-8"),
                headers = mapOf("User-Agent" to UA, "Referer" to "https://hubstream.art/"),
                timeout = 20_000L
            )
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            log("hubstreamTargets", e)
            return emptyList()
        }
        val target = try {
            JSONObject(res.text).optString("url")
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            log("hubstreamTargets", e)
            return emptyList()
        }
        return if (target.startsWith("http")) listOf(target) else emptyList()
    }

    private suspend fun turboStreams(url: String): List<HdHub4uResolved> {
        val host = HdHub4uPages.hostOf(url).ifBlank { "turboembed.com" }
        val id = try {
            URI(url).path.trim('/').split('/').firstOrNull() ?: return emptyList()
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            log("turboStreams", e)
            return emptyList()
        }
        val key = hexToBytes(TURBO_KEY_HEX)
        val iv = hexToBytes((TURBO_SALT_HEX + hex(host.toByteArray())).take(32).padEnd(32, '0'))
        val encrypted = try {
            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
            hex(cipher.doFinal(id.toByteArray()))
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            log("turboStreams", e)
            return emptyList()
        }
        val res = try {
            app.get(
                "https://$host/api/stream/tracking?c=$encrypted",
                headers = mapOf(
                    "User-Agent" to UA,
                    "Referer" to url,
                    "Accept" to "application/json, text/plain, */*"
                ),
                timeout = 20_000L
            )
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            log("turboStreams", e)
            return emptyList()
        }
        val tracking = res.headers["x-tracking"] ?: res.headers["X-Tracking"] ?: return emptyList()
        val json = try {
            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
            String(cipher.doFinal(hexToBytes(tracking)), Charsets.UTF_8)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            log("turboStreams", e)
            return emptyList()
        }
        val stream = try {
            JSONObject(json).optJSONObject("stream")
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            log("turboStreams", e)
            null
        } ?: return emptyList()
        val out = mutableListOf<HdHub4uResolved>()
        for (name in listOf("hls", "tiktok")) {
            val link = stream.optString(name)
            if (link.startsWith("http")) {
                out.add(HdHub4uResolved("TurboEmbed", link, mapOf("Referer" to "https://$host/"), true))
            }
        }
        return out
    }

    private suspend fun hubcdnDirect(url: String, base: String): String? {
        val html = text(url, base) ?: return null
        val reurl = Regex("""var\s+reurl\s*=\s*"([^"]+)"""")
            .find(html)?.groupValues?.get(1) ?: return null
        val carrier = Regex("""[?&]r=([A-Za-z0-9+/=_-]+)""").find(reurl)?.groupValues?.get(1)?.let {
            try {
                String(
                    Base64.decode(padB64(it.replace('-', '+').replace('_', '/')), Base64.DEFAULT),
                    Charsets.UTF_8
                )
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                log("hubcdnDirect", e)
                null
            }
        } ?: reurl
        val link = Regex("""link=(https?://[^&"']+)""").find(carrier)?.groupValues?.get(1)
        return if (link != null) {
            URLDecoder.decode(link, "UTF-8")
        } else {
            carrier.takeIf { it.startsWith("http") }
        }
    }

    private suspend fun hubcloudDirect(url: String, base: String): List<Pair<String, String>> {
        val html = text(url, base) ?: return emptyList()
        val soup = Jsoup.parse(html, url)
        val header = soup.selectFirst("div.card-header")
        if (header != null && Regex("""(?i)\.(zip|rar|7z)\s*$""").containsMatchIn(header.text())) {
            return emptyList()
        }
        val out = mutableListOf<Pair<String, String>>()
        var generateUrl: String? = null
        for (anchor in soup.select("a.btn, a[download]")) {
            if (anchor.text().contains("generate", ignoreCase = true)) {
                generateUrl = anchor.absUrl("href").ifBlank { anchor.attr("href") }
                break
            }
        }
        var generateHtml: String? = null
        var generateBaseUrl: String? = null
        if (generateUrl != null) {
            val absoluteGenerate = HdHub4uPages.absolute(generateUrl, "https://${HdHub4uPages.hostOf(url)}")
            generateBaseUrl = absoluteGenerate
            generateHtml = text(absoluteGenerate, url, timeout = 20_000L)
        }
        val scopes = mutableListOf<Pair<String, org.jsoup.nodes.Document>>()
        if (generateHtml != null) scopes.add(generateHtml to Jsoup.parse(generateHtml, generateBaseUrl ?: url))
        scopes.add(html to soup)
        for ((scopeHtml, scope) in scopes) {
            for (anchor in scope.select("a[href]")) {
                val href = anchor.absUrl("href").ifBlank { anchor.attr("href") }
                if (!href.startsWith("http") || HdHub4uPages.isJunk(href)) continue
                val id = anchor.id().lowercase()
                val text = anchor.text().lowercase()
                val name = when {
                    id == "s3" || "fslv2" in text -> "FSLv2"
                    id == "fsl" || "fsl server" in text -> "FSL"
                    id == "t3dl" || "t3 server" in text -> "T3"
                    id == "pxl-1" || "pixelserver" in text -> "PixelDrain"
                    "10gbps" in text -> "10Gbps"
                    "buzz" in text -> "Buzz"
                    "instant" in text -> "Instant"
                    else -> null
                } ?: continue
                val resolved = when (name) {
                    "T3" -> resolveRedirect(href, base) ?: continue
                    "PixelDrain" -> pixelFileUrl(scopeHtml, href) ?: continue
                    "10Gbps" -> resolveRedirectChain(href, base) ?: continue
                    "Buzz" -> resolveRedirectChain(href, base) ?: continue
                    "Instant" -> resolveRedirect(href, base) ?: continue
                    else -> href
                }
                if (resolved.startsWith("http")) out.add(name to resolved)
            }
        }
        if (generateHtml != null) {
            for (match in Regex(""""(https?://[^"\\]+r2\.cloudflarestorage\.com/[^"\\]+)"""")
                .findAll(generateHtml)) {
                val link = match.groupValues[1].replace("\\u0026", "&").replace("\\/", "/")
                    .replace("&amp;", "&")
                if (out.none { it.second == link }) out.add("T3" to link)
            }
        }
        val candidates = out.filter { it.second.startsWith("http") }.distinctBy { it.second }
        val result = mutableListOf<Pair<String, String>>()
        coroutineScope {
            val gate = Semaphore(4)
            val checks = candidates.map { candidate ->
                async(Dispatchers.IO) {
                    gate.withPermit {
                        val (name, link) = candidate
                        val keep = link.contains("pixeldrain") || link.contains("googleusercontent") ||
                            PlayNet.servesFile(link, headers(base))
                        if (keep) synchronized(result) { result.add(name to link) }
                    }
                }
            }
            checks.awaitAll()
        }
        return result.take(10)
    }

    private suspend fun resolveRedirect(url: String, base: String): String? {
        return try {
            val res = app.get(url, headers = headers(base), timeout = 15_000L, allowRedirects = false)
            val location = res.headers["location"] ?: ""
            if (location.startsWith("http")) location else null
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            log("resolveRedirect", e)
            null
        }
    }

    private suspend fun resolveRedirectChain(url: String, base: String, depth: Int = 0): String? {
        if (depth > 3) return null
        return try {
            val res = app.get(url, headers = headers(base), timeout = 15_000L, allowRedirects = false)
            val location = res.headers["location"] ?: ""
            if (location.startsWith("http")) {
                val direct = listOf(
                    "r2.cloudflarestorage", ".r2.dev", "googleusercontent",
                    "pixeldrain", "fuckingfast"
                ).any { it in location }
                if (direct) location else resolveRedirectChain(location, base, depth + 1)
            } else if (res.isSuccessful) {
                val type = res.headers["content-type"] ?: ""
                if (type.startsWith("video") || type.contains("mpegurl") ||
                    type.contains("octet-stream")
                ) {
                    url
                } else {
                    null
                }
            } else {
                null
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            log("resolveRedirectChain", e)
            null
        }
    }

    private suspend fun hubdriveLinks(url: String, base: String): List<String> {
        val html = text(url, base) ?: return emptyList()
        val soup = Jsoup.parse(html, url)
        if ("/packs/" in url) {
            return soup.select("a[href]").mapNotNull { anchor ->
                val href = anchor.absUrl("href").ifBlank { anchor.attr("href") }
                if (Regex("""/file/\d+""").containsMatchIn(href)) {
                    HdHub4uPages.absolute(href, url)
                } else {
                    null
                }
            }.distinct().take(20)
        }
        val out = mutableListOf<String>()
        for (anchor in soup.select("a[href]")) {
            val href = anchor.absUrl("href").ifBlank { anchor.attr("href") }
            if (!href.startsWith("http") || "/tg/" in href) continue
            val host = HdHub4uPages.hostOf(href)
            if ("hubcloud" in host || "hubcdn" in host) out.add(href)
        }
        return out.distinct().take(12)
    }

    private suspend fun hblinksTargets(url: String, base: String): List<String> {
        val html = text(url, base) ?: return emptyList()
        val soup = Jsoup.parse(html, url)
        val out = mutableListOf<String>()
        for (anchor in soup.select("div.entry-content a[href], main a[href], a[href]")) {
            val href = anchor.absUrl("href").ifBlank { anchor.attr("href") }
            if (!href.startsWith("http") || HdHub4uPages.isJunk(href)) continue
            if (HdHub4uPages.isDownloadHost(href) || HdHub4uPages.isWatchHost(href)) out.add(href)
        }
        return out.distinct().take(12)
    }

    private suspend fun fourKLinks(url: String, base: String): List<String> {
        val html = text(url, base) ?: return emptyList()
        val soup = Jsoup.parse(html, url)
        return soup.select("a[href]").mapNotNull { anchor ->
            val href = anchor.absUrl("href").ifBlank { anchor.attr("href") }
            if ("greenmotors" in HdHub4uPages.hostOf(href)) href else null
        }.distinct().take(12)
    }

    private suspend fun idLinkTarget(url: String, base: String): String? {
        val html = text(url, base) ?: return null
        val tokens = Regex("""s\('o','([A-Za-z0-9+/=]+)'""")
            .findAll(html).map { it.groupValues[1] }.toList() +
            Regex("""ck\('_wp_http_\d+','([^']+)'""")
                .findAll(html).map { it.groupValues[1] }.toList()
        if (tokens.isEmpty()) return null
        val decoded = try {
            val once = Base64.decode(Base64.decode(tokens.joinToString(""), Base64.DEFAULT), Base64.DEFAULT)
            val rotated = buildString {
                for (char in String(once, Charsets.ISO_8859_1)) {
                    append(
                        when (char) {
                            in 'a'..'z' -> 'a' + (char - 'a' + 13) % 26
                            in 'A'..'Z' -> 'A' + (char - 'A' + 13) % 26
                            else -> char
                        }
                    )
                }
            }.toByteArray(Charsets.ISO_8859_1)
            Base64.decode(rotated, Base64.DEFAULT)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            log("idLinkTarget", e)
            return null
        }
        val text = String(decoded, Charsets.UTF_8)
        val obj = try {
            JSONObject(text)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            log("idLinkTarget", e)
            return text.takeIf { it.startsWith("http") }
        }
        val data = obj.optString("data").trim()
        val blog = obj.optString("blog_url").trim()
        if (data.isNotBlank() && blog.isNotBlank()) {
            try {
                val res = app.get("$blog?re=$data", headers = headers(url), timeout = 15_000L, allowRedirects = false)
                val body = Jsoup.parse(res.text).text().trim()
                if (body.startsWith("http")) return body
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                log("idLinkTarget", e)
            }
        }
        val encoded = obj.optString("o").trim()
        if (encoded.isNotBlank()) {
            return try {
                String(Base64.decode(padB64(encoded), Base64.DEFAULT), Charsets.UTF_8)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                log("idLinkTarget", e)
                encoded.takeIf { it.startsWith("http") }
            }
        }
        val link = obj.optString("l").trim()
        if (link.startsWith("http")) return link
        return try {
            String(Base64.decode(padB64(link), Base64.DEFAULT), Charsets.UTF_8)
                .takeIf { it.startsWith("http") }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            log("idLinkTarget", e)
            null
        }
    }

    private fun isSitePage(url: String): Boolean {
        val host = HdHub4uPages.hostOf(url)
        if (!host.contains("hdhub4u")) return false
        val path = try {
            URI(url).path
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            log("isSitePage", e)
            return false
        }
        return path == "/" || path.endsWith("/")
    }

    private fun pixelFileUrl(html: String, href: String): String? {
        val link = Regex("""var\s+pxl\s*=\s*["']([^"']+)["']""")
            .find(html)?.groupValues?.get(1)?.takeIf { it.startsWith("http") } ?: href
        if (!link.startsWith("http")) return null
        if ("/api/file/" in link) return link
        Regex("""pixeldrain\.dev/u/([A-Za-z0-9]+)""").find(link)?.let {
            return "https://pixeldrain.dev/api/file/${it.groupValues[1]}"
        }
        if ("pixeldrain.dev" in HdHub4uPages.hostOf(link)) {
            val id = link.substringBefore("?").trimEnd('/').substringAfterLast('/')
            if (id.isNotBlank()) return "https://pixeldrain.dev/api/file/$id"
        }
        if ("pixel.hubcloud" in HdHub4uPages.hostOf(link)) return null
        return if ("download" in link.lowercase()) link else null
    }

    fun unseal(value: String, key: String): String {
        if (!value.startsWith("pa!~")) return value
        var b64 = value.substring(4).replace("-", "+").replace("_", "/")
        when (b64.length % 4) {
            1 -> return ""
            2 -> b64 += "=="
            3 -> b64 += "="
        }
        return try {
            val raw = Base64.decode(b64, Base64.NO_WRAP)
            val keyBytes = key.toByteArray(Charsets.UTF_8)
            val out = StringBuilder(raw.size)
            for (i in raw.indices) {
                out.append(((raw[i].toInt() and 0xFF) xor (keyBytes[i % keyBytes.size].toInt() and 0xFF)).toChar())
            }
            out.toString()
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            log("unseal", e)
            ""
        }
    }

    private fun extractVar(html: String, name: String): String? {
        val marker = "window.$name = "
        val at = html.indexOf(marker)
        if (at < 0) return null
        var start = html.indexOf('=', at) + 1
        while (start < html.length && html[start].isWhitespace()) start++
        if (start >= html.length || html[start] != '{') return null
        var depth = 0
        var inString = false
        var escaped = false
        for (i in start until html.length) {
            val char = html[i]
            if (escaped) {
                escaped = false
                continue
            }
            when (char) {
                '\\' -> escaped = true
                '"' -> inString = !inString
                '{', '[' -> if (!inString) depth++
                '}', ']' -> if (!inString) {
                    depth--
                    if (depth == 0) return html.substring(start, i + 1)
                }
            }
        }
        return null
    }

    private fun baseN(number: Int, base: Int): String {
        if (number == 0) return "0"
        val digits = "0123456789abcdefghijklmnopqrstuvwxyz"
        var value = number
        val builder = StringBuilder()
        while (value > 0) {
            builder.append(digits[value % base])
            value /= base
        }
        return builder.reverse().toString()
    }

    private fun padB64(value: String): String {
        val clean = value.trim()
        val remainder = clean.length % 4
        return if (remainder == 0) clean else clean + "=".repeat(4 - remainder)
    }

    private fun hex(bytes: ByteArray): String {
        return bytes.joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }
    }

    private fun hexToBytes(value: String): ByteArray {
        val clean = value.trim()
        val out = ByteArray(clean.length / 2)
        for (i in out.indices) {
            out[i] = clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
        return out
    }
}

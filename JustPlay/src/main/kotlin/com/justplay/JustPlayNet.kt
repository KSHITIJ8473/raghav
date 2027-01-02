package com.justplay

import android.util.Log
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.base64Decode
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.nicehttp.NiceResponse
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.util.Calendar
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

internal const val PLAY_UA =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

internal fun NiceResponse.close() {
    try {
        okhttpResponse.close()
    } catch (e: Exception) { Log.d("PlayNet", "response close failed: ${e.javaClass.simpleName}") }
}

internal object PlayNet {

    private val cfKillers = ConcurrentHashMap<String, CloudflareKiller>()
    private val cfLocks = ConcurrentHashMap<String, Mutex>()

    fun killerFor(url: String): CloudflareKiller =
        cfKillers.getOrPut(hostOf(url)) { CloudflareKiller() }

    private fun lockFor(url: String): Mutex =
        cfLocks.getOrPut(hostOf(url)) { Mutex() }

    private val verifiedUrls: MutableSet<String> = ConcurrentHashMap.newKeySet()

    private val verifyGate = Semaphore(24)

    suspend fun <T> retry(attempts: Int = 2, gapMs: Long = 600L, block: suspend () -> T?): T? {
        repeat(attempts) { i ->
            try {
                block()?.let { return it }
            } catch (e: Exception) { Log.d("PlayNet", "retry attempt failed: ${e.javaClass.simpleName}") }
            if (i < attempts - 1) delay(gapMs)
        }
        return null
    }

    fun headers(referer: String? = null, extra: Map<String, String> = emptyMap()): Map<String, String> {
        val h = mutableMapOf("User-Agent" to PLAY_UA)
        if (referer != null) h["Referer"] = referer
        h.putAll(extra)
        return h
    }

    fun browserHeaders(referer: String? = null): Map<String, String> {
        val h = LinkedHashMap<String, String>()
        h["User-Agent"] = PLAY_UA
        h["Accept"] = "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8"
        h["Accept-Language"] = "en-US,en;q=0.9"
        h["sec-ch-ua"] = "\"Chromium\";v=\"131\", \"Not_A Brand\";v=\"24\""
        h["sec-ch-ua-mobile"] = "?0"
        h["sec-ch-ua-platform"] = "\"Windows\""
        h["Sec-Fetch-Dest"] = "document"
        h["Sec-Fetch-Mode"] = "navigate"
        h["Sec-Fetch-Site"] = if (referer != null) "same-origin" else "none"
        h["Sec-Fetch-User"] = "?1"
        h["Upgrade-Insecure-Requests"] = "1"
        referer?.let { h["Referer"] = it }
        return h
    }

    suspend fun probe(
        url: String,
        referer: String? = null,
        headers: Map<String, String> = emptyMap()
    ): Int? {
        return try {
            val h = browserHeaders(referer).toMutableMap()
            h.putAll(headers)
            h["Range"] = "bytes=0-1023"
            val res = app.get(url, headers = h, timeout = 12L)
            val code = res.code
            res.close()
            code
        } catch (_: Exception) {
            null
        }
    }

    suspend fun alive(
        url: String,
        type: ExtractorLinkType,
        headers: Map<String, String> = emptyMap(),
        referer: String? = null
    ): Boolean {
        if (!url.startsWith("http")) return false
        if (url in verifiedUrls) return true
        return verifyGate.withPermit {
            if (url in verifiedUrls) return@withPermit true
            val merged = if (referer != null && headers.keys.none { it.equals("Referer", true) }) {
                headers + mapOf("Referer" to referer)
            } else {
                headers
            }
            val ok = try {
                when (type) {
                    ExtractorLinkType.M3U8 -> m3u8Alive(url, merged)
                    else -> probe(url, referer, merged)?.let { it in 200..399 } ?: false
                }
            } catch (_: Exception) {
                false
            }
            if (ok) {
                if (verifiedUrls.size > 600) verifiedUrls.clear()
                verifiedUrls.add(url)
            }
            ok
        }
    }

    fun linkType(url: String): ExtractorLinkType {
        val clean = url.substringBefore("?").substringBefore("#").lowercase()
        return if (clean.endsWith(".mp4") || clean.endsWith(".mkv") || clean.endsWith(".avi") ||
            clean.endsWith(".webm") || clean.endsWith(".mov") || clean.endsWith(".m4a")
        ) ExtractorLinkType.VIDEO else ExtractorLinkType.M3U8
    }

    private val imageSegment = Regex("""(?i)\.(png|jpe?g|gif|webp|bmp)(?:[?#].*)?$""")

    private fun resolveManifestChild(href: String, manifestUrl: String): String = when {
        href.startsWith("http") -> href
        href.startsWith("//") -> "https:$href"
        !manifestUrl.contains("://") -> href
        else -> {
            val schemeHost = manifestUrl.substringBefore("://") + "://" +
                manifestUrl.substringAfter("://").substringBefore("/")
            if (href.startsWith("/")) schemeHost + href
            else manifestUrl.substringBeforeLast("/") + "/" + href
        }
    }

    suspend fun m3u8Alive(url: String, headers: Map<String, String> = emptyMap()): Boolean {
        if (!url.startsWith("http")) return false
        return try {
            val res = app.get(url, headers = headers, timeout = 12L)
            if (res.code != 200) {
                res.close()
                return false
            }
            val text = res.text
            if (!text.trimStart().startsWith("#EXTM3U")) return false
            playlistServesVideo(text, url, headers)
        } catch (e: Exception) {
            Log.d("PlayNet", "m3u8 probe failed ${e.javaClass.simpleName}")
            false
        }
    }

    private suspend fun playlistServesVideo(
        text: String,
        url: String,
        headers: Map<String, String>
    ): Boolean {
        val entries = text.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .toList()
        if (entries.isEmpty()) return false
        if (entries.any { imageSegment.containsMatchIn(it) }) return false

        val variants = mutableListOf<String>()
        val lines = text.lines()
        for (i in lines.indices) {
            if (lines[i].trim().startsWith("#EXT-X-STREAM-INF") && i + 1 < lines.size) {
                lines[i + 1].trim().takeIf { it.isNotEmpty() && !it.startsWith("#") }
                    ?.let { variants.add(it) }
            }
        }
        val child = variants.firstOrNull() ?: return true
        val childUrl = resolveManifestChild(child, url)
        if (childUrl == url) return true
        return try {
            val res = app.get(childUrl, headers = headers, timeout = 12L)
            if (res.code != 200) {
                res.close()
                return true
            }
            val childText = res.text
            if (!childText.trimStart().startsWith("#EXTM3U")) return false
            val childEntries = childText.lineSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() && !it.startsWith("#") }
                .toList()
            if (childEntries.isEmpty()) return false
            childEntries.all { imageSegment.containsMatchIn(it) }
        } catch (_: Exception) {
            true
        }
    }

    suspend fun fileAlive(url: String, referer: String? = null): Boolean {
        if (!url.startsWith("http")) return false
        return probe(url, referer) in 200..299
    }

    fun getBaseUrl(url: String): String = try {
        val uri = URI(url)
        "${uri.scheme}://${uri.host}"
    } catch (_: Exception) {
        url
    }

    suspend fun playlistMaxHeight(url: String, headers: Map<String, String> = emptyMap()): Int {
        val text = try {
            app.get(url, headers = headers, timeout = 8L).text
        } catch (_: Exception) {
            return 0
        }
        if (!text.startsWith("#EXTM3U")) return 0
        var maxHeight = 0
        for (m in Regex("""RESOLUTION=(\d+)x(\d+)""").findAll(text)) {
            val h = m.groupValues[2].toIntOrNull() ?: continue
            if (h > maxHeight) maxHeight = h
        }
        return maxHeight
    }

    fun getIndexQuality(str: String?): Int {
        if (str.isNullOrBlank()) return Qualities.Unknown.value
        Regex("""(\d{3,4})\s*[pP]""").find(str)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { return it }
        val lower = str.lowercase()
        val collapsed = lower.replace(Regex("""\s+"""), " ")
        return when {
            collapsed.contains("8k") -> 4320
            collapsed.contains("4k") || collapsed.contains("uhd") ||
                collapsed.contains("ultra hd") -> 2160
            collapsed.contains("full hd") || collapsed.contains("1080") -> 1080
            collapsed.contains("hd") && !collapsed.contains("uhd") -> 720
            collapsed.contains("2k") -> 1440
            else -> Regex("""\b(2160|1440|1080|720|480|360)\b(?!\s*(?:mb|gb|kb|tb))""").find(lower)
                ?.groupValues?.getOrNull(1)?.toIntOrNull() ?: Qualities.Unknown.value
        }
    }

    fun rot13(input: String): String = buildString {
        for (c in input) {
            when (c) {
                in 'a'..'z' -> append('a' + (c - 'a' + 13) % 26)
                in 'A'..'Z' -> append('A' + (c - 'A' + 13) % 26)
                else -> append(c)
            }
        }
    }

    fun normalizeTitle(s: String?): String =
        foldAccents(s ?: "").lowercase().replace("&", " and ")
            .replace(Regex("[^a-z0-9]"), "")

    private fun foldAccents(s: String): String = try {
        java.text.Normalizer.normalize(s, java.text.Normalizer.Form.NFD)
            .replace(Regex("\\p{Mn}+"), "")
    } catch (_: Exception) {
        s
    }

    private fun wordsOf(s: String): List<String> =
        foldAccents(s).lowercase().replace("&", " and ")
            .split(Regex("[^a-z0-9]+")).filter { it.isNotBlank() }

    private val tailJunk = setOf(
        "480p", "720p", "1080p", "1440p", "2160p", "4k", "2k", "8k", "uhd", "qhd", "fhd",
        "bluray", "web", "webdl", "webrip", "webhd", "webseries", "hdrip", "hdcam", "hdtc", "hdts",
        "dvdscr", "predvd", "dvdrip", "brrip", "nf", "amzn", "jio", "hotstar", "zee5",
        "sony", "sonyliv", "disney", "hbo", "imax", "hq", "sdr", "hdr", "dv", "10bit", "8bit", "60fps",
        "x264", "x265", "h264", "h265", "hevc", "avc", "aac", "aac5", "ddp", "dd5", "dd2",
        "atmos", "truehd", "dts", "opus", "51", "20", "ch",
        "hindi", "english", "dual", "multi", "audio", "org", "original", "originals", "dubbed", "dub",
        "subbed", "subs", "esub", "esubs", "subtitle", "subtitles", "hardsub",
        "tamil", "telugu", "punjabi", "marathi", "kannada", "malayalam", "bengali",
        "gujarati", "urdu", "japanese", "korean", "chinese", "mandarin", "cantonese",
        "spanish", "french", "russian", "arabic", "turkish", "thai", "german", "italian",
        "danish", "kazakh", "vietnamese",
        "amazon", "netflix", "prime", "video", "youtube", "apple", "paramount", "peacock",
        "hulu", "voot", "mx", "player", "altbalaji", "ullu", "discovery", "plus", "crunchyroll",
        "aha", "nxt", "tvf", "tvfplay", "liv", "tv", "tvshow", "shows", "serial", "all",
        "line", "clean", "uncut", "extended", "remastered", "proper", "repack", "full",
        "movie", "film", "desi", "studio", "v2", "added", "complete", "series", "season",
        "seasons", "episode", "episodes", "download", "watch", "online", "stream",
        "gbps", "tc", "cam", "scr"
    )

    private val boundaryPattern = Regex(
        """^(?:(?:19|20)\d{2}|\d{3,4}p|\d+(?:\.\d+)?(?:mb|gb|kb|tb)|[xh]\d{3}|dd[p]?\d*|\d+k|\d+gbps|\d+fps|\d+(?:\.\d+)?bit)$"""
    )

    private fun isBoundaryToken(token: String): Boolean =
        token in tailJunk || boundaryPattern.matches(token)

    private val leadNoise = setOf("download", "watch", "online", "stream")

    private fun nameStarts(postWords: List<String>): Sequence<Int> = sequence {
        yield(0)
        var idx = 0
        var skipped = 0
        while (skipped < 2 && idx < postWords.size) {
            val w = postWords[idx]
            val noise = w in leadNoise || (w.length <= 2 && w.all { it.isDigit() })
            if (!noise) break
            idx++
            skipped++
            if (idx < postWords.size) yield(idx)
        }
    }

    private fun colonLead(postTitle: String, query: String): Boolean =
        Regex("""(?i)^(?:\s*(?:download|watch)\s+)?""" + Regex.escape(query) + """\s*:""")
            .containsMatchIn(postTitle)

    fun titleMatches(postTitle: String?, query: String): Boolean {
        if (postTitle.isNullOrBlank()) return false
        val normQuery = normalizeTitle(query)
        if (normQuery.isBlank()) return false
        val normPost = normalizeTitle(postTitle)
        if (!normPost.contains(normQuery)) return false
        if (normQuery.length >= 10) return true

        val queryWords = wordsOf(query)
        val postWords = wordsOf(postTitle)
        if (queryWords.isEmpty() || postWords.isEmpty()) return false

        for (start in nameStarts(postWords)) {
            val maxEnd = minOf(start + queryWords.size, postWords.size)
            for (end in start + 1..maxEnd) {
                if (postWords.subList(start, end).joinToString("") != normQuery) continue
                val next = postWords.getOrNull(end)
                if (next == null || isBoundaryToken(next)) return true
                if (colonLead(postTitle, query)) return true
            }
        }
        return false
    }

    fun isSeriesPost(text: String?): Boolean {
        if (text.isNullOrBlank()) return false
        if (seasonsOf(text) != null) return true
        return Regex(
            "(?i)\\bweb[- ]?series\\b|\\bseasons?\\b|\\bepisodes?\\b|\\bS\\d{1,2}\\s*[- ]?E\\d{1,3}\\b"
        ).containsMatchIn(text)
    }

    fun titleMatchesFor(postTitle: String?, res: PlayLinkData): Boolean {
        val query = res.title ?: return false
        if (!titleMatches(postTitle, query)) return false
        if (res.season == null && isSeriesPost(postTitle) && !isSeriesPost(query)) return false
        return true
    }

    fun searchQueries(res: PlayLinkData): List<String> {
        val title = res.title?.takeIf { it.isNotBlank() } ?: return emptyList()
        val out = LinkedHashSet<String>()
        val year = res.matchYear
        if (res.season == null) {
            year?.let { out.add("$title $it") }
            out.add(title)
        } else {
            out.add(title)
            year?.let { out.add("$title $it") }
        }
        res.orgTitle
            ?.takeIf {
                it.isNotBlank() && normalizeTitle(it).isNotBlank() &&
                    normalizeTitle(it) != normalizeTitle(title)
            }
            ?.let { org ->
                if (res.season == null) {
                    year?.let { y -> out.add("$org $y") }
                    out.add(org)
                } else {
                    out.add(org)
                    year?.let { y -> out.add("$org $y") }
                }
            }
        return out.toList()
    }

    fun seasonsOf(text: String): Set<Int>? {
        val seasons = mutableSetOf<Int>()
        Regex("(?i)Season\\s*(\\d{1,2})\\s*[-\\u2013]\\s*(\\d{1,2})").findAll(text).forEach {
            val a = it.groupValues[1].toIntOrNull() ?: return@forEach
            val b = it.groupValues[2].toIntOrNull() ?: return@forEach
            (a..b).forEach { s -> if (s in 1..50) seasons.add(s) }
        }
        Regex("(?i)\\bS(\\d{1,2})\\s*[-\\u2013]\\s*S?(\\d{1,2})\\b").findAll(text).forEach {
            val a = it.groupValues[1].toIntOrNull() ?: return@forEach
            val b = it.groupValues[2].toIntOrNull() ?: return@forEach
            (a..b).forEach { s -> if (s in 1..50) seasons.add(s) }
        }
        Regex("(?i)Season\\s*(\\d{1,2})").findAll(text).forEach {
            it.groupValues[1].toIntOrNull()?.let { s -> if (s in 1..50) seasons.add(s) }
        }
        Regex("""\bS(\d{1,2})\b""").findAll(text).forEach {
            it.groupValues[1].toIntOrNull()?.let { s -> if (s in 1..50) seasons.add(s) }
        }
        return seasons.ifEmpty { null }
    }

    fun yearMatches(text: String, year: Int?): Boolean {
        if (year == null) return true
        val years = Regex("(19|20)\\d{2}").findAll(text).mapNotNull { it.value.toIntOrNull() }.toList()
        if (years.isEmpty()) return true
        return years.any { kotlin.math.abs(it - year) <= 1 }
    }

    fun deEsc(s: String): String =
        s.replace("\\/", "/").replace("\\\"", "\"").replace("&amp;", "&")

    fun slugify(s: String): String {
        val cleaned = s.replace(Regex("[^\\p{L}\\p{Nd}\\s]"), "").trim()
        return Regex("\\s+").replace(cleaned, "-").lowercase()
    }

    fun absolute(href: String, base: String): String = when {
        href.startsWith("http") -> href
        href.startsWith("//") -> "https:$href"
        href.startsWith("/") -> base.trimEnd('/') + href
        else -> base.trimEnd('/') + "/" + href
    }

    fun hostOf(url: String): String = try {
        URI(url).host?.lowercase() ?: ""
    } catch (_: Exception) {
        ""
    }

    suspend fun followManually(url: String, referer: String?): NiceResponse? {
        var current = url
        val jar = mutableMapOf<String, String>()
        val seen = mutableSetOf<String>()
        repeat(15) {
            if (!seen.add(current)) return null
            val res = try {
                app.get(
                    current,
                    headers = headers(referer),
                    cookies = jar,
                    allowRedirects = false,
                    timeout = 15L
                )
            } catch (_: Exception) {
                return null
            }
            jar.putAll(res.cookies)
            val loc = res.headers["location"]?.trim().orEmpty()
            if (loc.isEmpty()) {
                if (res.code != 200) {
                    res.close()
                    return null
                }
                return res
            }
            res.close()
            current = absolute(loc, current)
        }
        return null
    }

    private fun driveMirror(url: String): String = when {
        url.contains("nexdrive.fit") -> url.replace("nexdrive.fit", "mobilejsr.rest")
        url.contains("mobilejsr.rest") -> url.replace("mobilejsr.rest", "nexdrive.fit")
        else -> url
    }

    internal fun isCfChallenge(res: NiceResponse): Boolean {
        if (res.headers["cf-mitigated"] == "challenge") return true
        val body = try { res.text.lowercase() } catch (_: Exception) { "" }
        return (body.contains("just a moment") && body.contains("challenge-platform")) ||
            body.contains("checking your browser") ||
            body.contains("checking if the site connection is secure")
    }

    suspend fun fetchWithCf(
        url: String,
        referer: String? = null,
        timeout: Long = 20L,
        solveTimeout: Long = 60L
    ): NiceResponse? {
        val plain = try {
            app.get(url, headers = headers(referer), timeout = timeout)
        } catch (_: Exception) {
            null
        }
        if (plain != null && plain.code == 200 && !isCfChallenge(plain)) return plain
        plain?.close()

        return lockFor(url).withLock {
            val killer = killerFor(url)
            runCatching { killer.savedCookies.remove(URI(url).host) }
            val solved = try {
                app.get(url, headers = headers(referer), interceptor = killer, timeout = solveTimeout)
            } catch (_: Exception) {
                null
            }
            if (solved != null && solved.code == 200 && !isCfChallenge(solved)) {
                solved
            } else {
                solved?.close()
                null
            }
        }
    }

    suspend fun fetchDrivePage(url: String, referer: String?): NiceResponse? {
        for (candidate in listOf(url, driveMirror(url))) {
            fetchWithCf(candidate, referer)?.let { return it }
            followManually(candidate, referer)?.let { return it }
        }
        return null
    }

    suspend fun resolveRedirectTarget(url: String, referer: String? = null): String? {
        var current = url
        repeat(7) {
            val res = try {
                app.get(current, headers = headers(referer), allowRedirects = false, timeout = 8L)
            } catch (_: Exception) {
                return null
            }
            val loc = res.headers["location"]?.trim().orEmpty()
            res.close()
            if (loc.isEmpty()) {
                return current.takeIf { it.startsWith("http") }
            }
            current = absolute(loc, current)
        }
        return null
    }

    suspend fun decryptIdLink(url: String, referer: String? = null): String? {
        return try {
            val res = app.get(
                url,
                headers = headers(referer),
                allowRedirects = true,
                timeout = 15L
            )
            val text = res.text
            val m1 = Regex("""s\('o','([A-Za-z0-9+/=]+)'""").findAll(text)
                .map { it.groupValues[1] }.toList()
            val m2 = Regex("""ck\('_wp_http_\d+','([^']+)'""").findAll(text)
                .map { it.groupValues[1] }.toList()
            val concat = (m1 + m2).joinToString("")
            if (concat.isBlank()) return null
            val decoded = runCatching {
                base64Decode(rot13(base64Decode(base64Decode(concat))))
            }.getOrNull() ?: return null
            val obj = try {
                JSONObject(decoded)
            } catch (_: Exception) {
                null
            }
            if (obj == null) {
                val direct = runCatching { base64Decode(decoded) }.getOrNull() ?: decoded
                return direct.trim().takeIf { it.startsWith("http") }
            }
            val o = obj.optString("o").trim()
            val data = obj.optString("data").trim()
            val blog = obj.optString("blog_url").trim()
            if (data.isNotBlank() && blog.isNotBlank()) {
                val reRes = app.get(
                    "$blog?re=$data",
                    headers = headers(url),
                    allowRedirects = false,
                    timeout = 15L
                )
                val body = reRes.document.body().text().trim()
                return body.ifBlank { o }.ifBlank { null }
            }
            val target = o.ifBlank { obj.optString("l").trim() }
            if (target.startsWith("http")) return target
            val unbased = runCatching { base64Decode(target) }.getOrNull() ?: target
            return unbased.trim().takeIf { it.startsWith("http") } ?: target.ifBlank { null }
        } catch (_: Exception) {
            null
        }
    }

    private val refusedCodes = setOf(401, 403, 404, 410, 451)
    private val transferItRegex = Regex("""(?i)transfer\.it/t/([A-Za-z0-9_-]+)""")
    private val leechHosts = listOf("video-plex", "video-leech", "video-seed")

    fun isTransferIt(url: String): Boolean = transferItRegex.containsMatchIn(url)

    fun unwrapLocalUrlParam(raw: String): String {
        for (key in listOf("link=", "url=")) {
            val idx = raw.indexOf(key)
            if (idx < 0) continue
            var value = raw.substring(idx + key.length).substringBefore('&').substringBefore('#')
            if (value.startsWith("http%3A", true) || value.startsWith("https%3A", true)) {
                value = try {
                    java.net.URLDecoder.decode(value, "UTF-8")
                } catch (_: Exception) {
                    value
                }
            }
            if (value.startsWith("http")) return value
        }
        return raw
    }

    suspend fun servesFile(
        url: String,
        headers: Map<String, String> = emptyMap(),
        referer: String? = null
    ): Boolean {
        if (!url.startsWith("http")) return false
        if (url in verifiedUrls) return true
        return verifyGate.withPermit {
            if (url in verifiedUrls) return@withPermit true
            val merged = if (referer != null && headers.keys.none { it.equals("Referer", true) }) {
                headers + mapOf("Referer" to referer)
            } else {
                headers
            }
            var code: Int? = null
            try {
                val h = merged.toMutableMap()
                h["Range"] = "bytes=0-0"
                val res = app.get(url, headers = h, timeout = 8L)
                code = res.code
                res.close()
            } catch (e: Exception) { Log.d("PlayNet", "serve probe failed: ${e.javaClass.simpleName}") }
            val refused = code != null && code in refusedCodes
            if (!refused && code != null && code in 200..399) {
                if (verifiedUrls.size > 600) verifiedUrls.clear()
                verifiedUrls.add(url)
            }
            !refused
        }
    }

    suspend fun servesMedia(
        url: String,
        headers: Map<String, String> = emptyMap(),
        referer: String? = null
    ): Boolean {
        if (!url.startsWith("http")) return false
        return try {
            val h = headers.toMutableMap()
            if (referer != null && h.keys.none { it.equals("Referer", true) }) h["Referer"] = referer
            h["Range"] = "bytes=0-0"
            val res = app.get(url, headers = h, timeout = 8L)
            val type = res.headers["content-type"]?.lowercase().orEmpty()
            val ok = res.code in 200..399 && type.isNotBlank() &&
                listOf("text/html", "text/plain", "application/json").none { type.contains(it) }
            res.close()
            ok
        } catch (_: Exception) {
            false
        }
    }

    suspend fun resolveTransferIt(url: String, fileName: String?): String? = withContext(Dispatchers.IO) {
        val id = transferItRegex.find(url)?.groupValues?.get(1) ?: return@withContext null
        try {
            val client = app.baseClient.newBuilder().callTimeout(12, TimeUnit.SECONDS).build()
            val media = "application/json; charset=utf-8".toMediaTypeOrNull()
            fun call(body: String): String {
                val req = Request.Builder()
                    .url("https://g.api.mega.co.nz/cs?x=$id&bc=1")
                    .header("User-Agent", PLAY_UA)
                    .post(body.toRequestBody(media))
                    .build()
                client.newCall(req).execute().use { r -> return r.body?.string().orEmpty() }
            }
            val nodes = JSONArray(call("""[{"a":"f","c":1,"r":1}]"""))
                .optJSONObject(0)?.optJSONArray("f") ?: return@withContext null
            var handle: String? = null
            for (i in 0 until nodes.length()) {
                val node = nodes.optJSONObject(i) ?: continue
                if (node.optInt("t", 1) == 0) {
                    handle = node.optString("h")
                    break
                }
            }
            val file = handle?.takeIf { it.isNotBlank() } ?: return@withContext null
            val dl = JSONArray(call("""[{"a":"g","n":"$file","pt":1,"g":1,"ssl":1}]"""))
                .optJSONObject(0)?.optString("g")?.takeIf { it.startsWith("http") }
                ?: return@withContext null
            dl
        } catch (_: Exception) {
            null
        }
    }

    fun completeHubHref(elementId: String, href: String, html: String): String {
        if (href.isBlank() || !href.startsWith("http") || elementId.isBlank()) return href
        val m = Regex(
            """getElementById\(\s*["']${Regex.escape(elementId)}["']\s*\)\s*;?\s*""" +
                """(?:if\s*\(([^;{]*?)\)\s*)?\w+\.href\s*\+=\s*["']([^"']*)["']\s*\+\s*new Date\(\)\.(getTime|getMinutes)\(\)"""
        ).find(html) ?: return href
        val excluded = Regex("""!\s*\w+\.href\.includes\(\s*["']([^"']+)["']\s*\)""")
            .find(m.groupValues[1])?.groupValues?.get(1)
        if (excluded != null && href.contains(excluded, ignoreCase = true)) return href
        val now = System.currentTimeMillis()
        val stamp = if (m.groupValues[3] == "getTime") now
        else Calendar.getInstance().apply { timeInMillis = now }.get(Calendar.MINUTE)
        return href + m.groupValues[2] + stamp
    }

    fun scriptedHref(elementId: String, href: String, html: String): String {
        if (elementId.isBlank()) return href
        val m = Regex("""document\.getElementById\(\s*["']${Regex.escape(elementId)}["']\s*\)\s*;?\s*\w*\.?href\s*=\s*([^;]+)""")
            .find(html) ?: return href
        val expr = m.groupValues[1].trim().trim('"', '\'').trim()
        if (expr.startsWith("http")) return expr
        val value = Regex("""(?:var|let|const)\s+${Regex.escape(expr)}\s*=\s*["']([^"']+)["']""")
            .find(html)?.groupValues?.get(1)?.takeIf { it.startsWith("http") } ?: return href
        return value
    }

    suspend fun resolveInstant(url: String, referer: String?): String? {
        return try {
            val hop = app.get(url, headers = headers(referer), allowRedirects = false, timeout = 10L)
            val loc = hop.headers["location"]?.trim()
            hop.close()
            val decoded = loc?.let { l ->
                Regex("""[?&]url=([^&]+)""").find(l)?.groupValues?.get(1)?.let {
                    try {
                        java.net.URLDecoder.decode(it, "UTF-8")
                    } catch (_: Exception) {
                        it
                    }
                } ?: unwrapLocalUrlParam(l)
            }?.takeIf { it.startsWith("http") } ?: return null
            val host = hostOf(decoded)
            if (leechHosts.none { host.contains(it) }) return decoded
            val page = app.get(decoded, headers = browserHeaders(url), timeout = 12L).text
            val keys = Regex("""["']?keys["']?\s*[:=]\s*["']([^"']+)["']""").find(page)?.groupValues?.get(1).orEmpty()
            val token = Regex("""["']?x-token["']?\s*[:=]\s*["']([^"']+)["']""").find(page)?.groupValues?.get(1).orEmpty()
            val base = getBaseUrl(decoded)
            val res = app.post(
                "$base/api",
                headers = mapOf("User-Agent" to PLAY_UA, "keys" to keys, "x-token" to token, "Referer" to "$base/"),
                json = mapOf("keys" to keys, "x-token" to token),
                timeout = 15L
            )
            val direct = try {
                JSONObject(res.text).optString("url")
            } catch (_: Exception) {
                ""
            }.trim().trimStart('/')
            if (direct.isBlank()) decoded else if (direct.startsWith("http")) direct else "https://$direct"
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun buildSiteLink(
        site: String,
        label: String,
        quality: Int?,
        link: ExtractorLink
    ): ExtractorLink? {

        val server = link.name.substringBefore(" [").trim()
        val extras = link.name.substringAfter(" [", "").removeSuffix("]").trim()
        val info = listOf(extras, label).filter { it.isNotBlank() }.joinToString(" ")
        val name = PlayLabels.buildLabel(site, server, info)
        return newExtractorLink(
            "[${PlayLabels.siteName(site)}]",
            name,
            link.url,
            link.type
        ) {

            this.quality = quality?.takeIf { it > Qualities.Unknown.value } ?: link.quality
            this.referer = link.referer
            this.headers = link.headers
            this.extractorData = link.extractorData
        }
    }

    suspend fun emitSiteLink(
        site: String,
        url: String,
        label: String,
        quality: Int? = null,
        referer: String? = null,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ) {
        if (url.isBlank()) return
        try {
            val collected = mutableListOf<ExtractorLink>()
            loadExtractor(url, referer, subtitleCallback) { link ->
                collected.add(link)
            }
            emitChecked(site, label, quality, collected, callback)
        } catch (e: Exception) { Log.d("PlayNet", "site extractor failed: ${e.javaClass.simpleName}") }
    }

    fun extractorFor(url: String): ExtractorApi? {
        val host = hostOf(url)
        if (host.isEmpty()) return null
        return when {
            host.contains("hubcloud.") -> PlayHubCloud()
            host.contains("hubdrive") -> PlayHubdrive()
            host.contains("hubcdn") -> PlayHubCdn()
            host.contains("hblinks") -> PlayHblinks()
            host.contains("gdflix") || host.contains("gdlink") -> PlayGDFlix()
            host.contains("gofile") -> PlayGofile()
            host.contains("fastdl") -> PlayFastDl()
            host.contains("vcloud") -> PlayVCloud()
            host.contains("vegadrive") -> PlayVegaDrive()
            host.contains("instantcloud") -> PlayInstantCloud()
            host.contains("filebee") || host.contains("filepress") || host.contains("fpgo") ->
                PlayFilePress()
            else -> null
        }
    }

    suspend fun emitOwnLink(
        site: String,
        url: String,
        label: String,
        quality: Int? = null,
        referer: String? = null,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        if (url.isBlank()) return
        val api = extractorFor(url)
        if (api == null) {
            emitSiteLink(site, url, label, quality, referer, subtitleCallback, callback)
            return
        }
        try {
            val collected = mutableListOf<ExtractorLink>()
            api.getUrl(url, referer, subtitleCallback) { collected.add(it) }
            emitChecked(site, label, quality, collected, callback)
        } catch (e: Exception) { Log.d("PlayNet", "own extractor failed: ${e.javaClass.simpleName}") }
    }

    private suspend fun emitChecked(
        site: String,
        label: String,
        quality: Int?,
        links: List<ExtractorLink>,
        callback: (ExtractorLink) -> Unit
    ) {

        for (link in links) {
            buildSiteLink(site, label, quality, link)?.let(callback)
        }
    }
}

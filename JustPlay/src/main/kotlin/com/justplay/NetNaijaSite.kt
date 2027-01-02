package com.justplay

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.api.Log
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.AppUtils
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.M3u8Helper
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

internal object NetNaijaSite {
    private const val API = "https://h5-api.aoneroom.com"
    private const val BFF = "$API/wefeed-h5api-bff"
    private const val DEFAULT_SITE = "https://netnaija.film"
    private const val NA_UA =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

    @Volatile
    private var token: String? = null
    private val tokenMutex = Mutex()

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class NaDub(
        @JsonProperty("subjectId") val subjectId: String? = null,
        @JsonProperty("detailPath") val detailPath: String? = null,
        @JsonProperty("lanName") val lanName: String? = null,
        @JsonProperty("type") val type: Int? = null,
        @JsonProperty("original") val original: Boolean? = null
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class NaSubject(
        @JsonProperty("subjectId") val subjectId: String? = null,
        @JsonProperty("subjectType") val subjectType: Int? = null,
        @JsonProperty("title") val title: String? = null,
        @JsonProperty("releaseDate") val releaseDate: String? = null,
        @JsonProperty("dubs") val dubs: List<NaDub>? = null,
        @JsonProperty("detailPath") val detailPath: String? = null
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class NaSearchData(val items: List<NaSubject>? = null)

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class NaSearchResponse(val data: NaSearchData? = null)

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class NaSeason(
        @JsonProperty("se") val se: Int? = null,
        @JsonProperty("maxEp") val maxEp: Int? = null
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class NaResource(val seasons: List<NaSeason>? = null)

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class NaDetailData(
        val subject: NaSubject? = null,
        val resource: NaResource? = null
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class NaDetailResponse(val data: NaDetailData? = null)

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class NaStream(
        val format: String? = null,
        val id: String? = null,
        val url: String? = null,
        val resolutions: String? = null,
        val size: String? = null,
        val duration: Long? = null,
        val signCookie: String? = null,
        val signHeaderKey: String? = null,
        val vipLocked: Boolean? = null
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class NaPlayData(
        val streams: List<NaStream>? = null,
        val hls: List<NaStream>? = null,
        val dash: List<NaStream>? = null
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class NaPlayResponse(val data: NaPlayData? = null)

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class NaCaption(
        val lan: String? = null,
        val lanName: String? = null,
        val url: String? = null
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class NaCaptionData(val captions: List<NaCaption>? = null)

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class NaCaptionResponse(val data: NaCaptionData? = null)

    private fun xClientToken(): String {
        val ts = System.currentTimeMillis() / 1000
        val reversed = ts.toString().reversed()
        val md5 = MessageDigest.getInstance("MD5").digest(reversed.toByteArray())
            .joinToString("") { "%02x".format(it) }
        return "$ts,$md5"
    }

    private fun baseHeaders(site: String): Map<String, String> = mapOf(
        "User-Agent" to NA_UA,
        "Accept" to "application/json",
        "Origin" to site,
        "Referer" to "$site/",
        "X-Request-Lang" to "en",
        "X-Client-Info" to """{"timezone":"Asia/Kolkata"}"""
    )

    private fun readToken(response: com.lagradost.nicehttp.NiceResponse) {
        try {
            val xUser = response.headers["x-user"] ?: return
            if (xUser.isBlank()) return
            JSONObject(xUser).optString("token").takeIf { it.isNotBlank() }?.let { token = it }
        } catch (e: Exception) { Log.d("NetNaija", "token parse failed: ${e.javaClass.simpleName}") }
    }

    private suspend fun ensureToken(site: String): String? {
        token?.let { return it }
        return tokenMutex.withLock {
            token?.let { return@withLock it }
            try {
                val response = app.get(
                    "$BFF/subject/trending?page=1&perPage=1",
                    headers = baseHeaders(site) + mapOf("X-Client-Token" to xClientToken()),
                    timeout = 15L
                )
                readToken(response)
                response.close()
                token
            } catch (_: Exception) {
                null
            }
        }
    }

    private suspend fun authHeaders(site: String, extra: Map<String, String> = emptyMap()): Map<String, String> {
        val h = baseHeaders(site).toMutableMap()
        val t = ensureToken(site)
        if (!t.isNullOrBlank()) {
            h["Cookie"] = "token=$t"
            h["Authorization"] = "Bearer $t"
        } else {
            h["X-Client-Token"] = xClientToken()
        }
        h.putAll(extra)
        return h
    }

    private var webDomainCache: String? = null
    private var webDomainCacheAt = 0L

    private suspend fun rawGetText(url: String, headers: Map<String, String>): Pair<Int, String>? {
        return kotlinx.coroutines.withContext(Dispatchers.IO) {
            try {
                val uri = java.net.URI(url)
                val host = uri.host ?: return@withContext null
                val port = if (uri.port > 0) uri.port else 443
                val path = buildString {
                    append(uri.rawPath.takeUnless { it.isNullOrEmpty() } ?: "/")
                    if (!uri.rawQuery.isNullOrEmpty()) append("?").append(uri.rawQuery)
                }
                val plain = java.net.Socket()
                plain.connect(java.net.InetSocketAddress(host, port), 15000)
                plain.soTimeout = 15000
                val sock = (javax.net.ssl.SSLSocketFactory.getDefault() as javax.net.ssl.SSLSocketFactory)
                    .createSocket(plain, host, port, true)
                sock.soTimeout = 15000
                sock.use { socket ->
                    val sslSocket = socket as javax.net.ssl.SSLSocket
                    sslSocket.startHandshake()
                    val req = buildString {
                        append("GET ").append(path).append(" HTTP/1.1\r\n")
                        append("Host: ").append(host).append("\r\n")
                        headers.forEach { (k, v) -> append(k).append(": ").append(v).append("\r\n") }
                        append("x-fetc-url: h5sec\u00A0\r\n")
                        append("x-fetch-thief: everyday\u00A0\r\n")
                        append("Connection: close\r\n\r\n")
                    }
                    sslSocket.getOutputStream().write(req.toByteArray(Charsets.ISO_8859_1))
                    sslSocket.getOutputStream().flush()
                    val raw = sslSocket.getInputStream().readBytes()
                    var split = -1
                    for (i in 0 until raw.size - 3) {
                        if (raw[i] == 13.toByte() && raw[i + 1] == 10.toByte() && raw[i + 2] == 13.toByte() && raw[i + 3] == 10.toByte()) {
                            split = i
                            break
                        }
                    }
                    if (split < 0) return@use null
                    val head = String(raw, 0, split, Charsets.ISO_8859_1)
                    val code = Regex("^HTTP/\\d\\.\\d\\s+(\\d{3})").find(head)?.groupValues?.get(1)?.toIntOrNull() ?: -1
                    var body = raw.copyOfRange(split + 4, raw.size)
                    if (head.contains("transfer-encoding: chunked", true)) body = decodeChunked(body)
                    code to String(body, Charsets.UTF_8)
                }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                null
            }
        }
    }

    private fun decodeChunked(data: ByteArray): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        var i = 0
        while (i < data.size) {
            var end = -1
            for (j in i until data.size - 1) {
                if (data[j] == 13.toByte() && data[j + 1] == 10.toByte()) { end = j; break }
            }
            if (end < 0) break
            val size = String(data, i, end - i, Charsets.ISO_8859_1).trim().substringBefore(";").toIntOrNull(16) ?: break
            if (size <= 0) break
            val from = end + 2
            out.write(data, from, minOf(size, data.size - from))
            i = from + size + 2
        }
        return out.toByteArray()
    }

    private fun isDecoy(stream: NaStream, finalUrl: String): Boolean {
        if (finalUrl.contains("b164fbfb4347792950bdfbfb563d39d9")) return true
        if (finalUrl.contains("80da52722ee7de7a4303290af6783424")) return true
        if (finalUrl.contains("macdn.aoneroom.com/other/")) return true
        val duration = stream.duration ?: 0L
        return duration in 1..299
    }

    private fun policyUrl(stream: NaStream): String? {
        val signCookie = stream.signCookie?.takeUnless { it.isBlank() } ?: return null
        Regex("Edge-Cache-Cookie=urlprefix=([^:;\\s]+)").find(signCookie)?.let { match ->
            return try {
                val std = match.groupValues[1].replace('_', '/').replace('-', '+')
                val padded = std + "=".repeat((4 - std.length % 4) % 4)
                val decoded = String(java.util.Base64.getUrlDecoder().decode(padded)).trimEnd('/')
                if (decoded.contains("/hls/")) "$decoded/local.m3u8" else "$decoded/index.mpd"
            } catch (_: Exception) {
                null
            }
        }
        val policyRaw = Regex("CloudFront-Policy=([^;]+)").find(signCookie)?.groupValues?.get(1) ?: return null
        val candidates = listOf(
            policyRaw.replace('-', '+').replace('~', '/').replace('_', '='),
            policyRaw.replace('-', '+').replace('_', '/')
        )
        for (cand in candidates) {
            try {
                val padded = cand + "=".repeat((4 - cand.length % 4) % 4)
                val decoded = String(java.util.Base64.getDecoder().decode(padded))
                val statement = JSONObject(decoded).optJSONArray("Statement") ?: continue
                val resource = statement.optJSONObject(0)?.optString("Resource")?.takeUnless { it.isBlank() } ?: continue
                val trimmed = resource.trimEnd('*', '/')
                return if (trimmed.endsWith(".mpd", true)) trimmed else "$trimmed/index.mpd"
            } catch (e: Exception) {
                Log.d("NetNaija", "policy parse failed: ${e.javaClass.simpleName}")
            }
        }
        return null
    }

    private fun naStreamsFrom(arr: JSONArray?): List<NaStream> {
        if (arr == null) return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            try {
                arr.optJSONObject(i)?.let { AppUtils.parseJson<NaStream>(it.toString()) }
            } catch (_: Exception) {
                null
            }
        }
    }

    private fun streamHeaders(site: String, stream: NaStream): Map<String, String> {
        val headers = mutableMapOf(
            "Referer" to "$site/",
            "Origin" to site,
            "User-Agent" to NA_UA
        )
        val sign = stream.signCookie?.takeUnless { it.isBlank() }
        if (sign != null) {
            headers[stream.signHeaderKey?.takeUnless { it.isBlank() } ?: "X-MB-Token"] = sign
            headers["Cookie"] = sign
        }
        return headers
    }

    private suspend fun fetchWebDomain(site: String): String {
        val now = System.currentTimeMillis()
        webDomainCache?.takeIf { now - webDomainCacheAt < 300000 }?.let { return it }
        val host = try {
            java.net.URI(site).host ?: "netnaija.film"
        } catch (_: Exception) {
            "netnaija.film"
        }
        val fetched = try {
            val resp = app.get(
                "$API/wefeed-h5api-bff/media-player/get-domain?host=$host",
                headers = mapOf(
                    "User-Agent" to NA_UA,
                    "Referer" to "$site/",
                    "Origin" to site,
                    "Accept" to "application/json"
                ),
                timeout = 10L
            )
            if (resp.code == 200) {
                JSONObject(resp.text).optString("data").takeUnless { it.isBlank() }?.trimEnd('/')
            } else null
        } catch (_: Exception) {
            null
        }
        val domain = fetched?.takeIf { it.startsWith("http") } ?: "https://mzfi.me"
        webDomainCache = domain
        webDomainCacheAt = now
        return domain
    }

    private fun dubLabel(dub: NaDub): String {
        if (dub.original == true) return "Original"
        val base = (dub.lanName ?: "").substringBefore(" dub").substringBefore(" sub").trim()
        val pretty = when (base.lowercase()) {
            "ptbr" -> "PT-BR"
            "esla" -> "ES-LA"
            else -> base.replaceFirstChar { it.uppercase() }
        }
        if (pretty.isBlank()) return "Original"
        return if (dub.type == 1) "$pretty Hardsub" else pretty
    }

    private fun pickSubject(items: List<NaSubject>, res: PlayLinkData): NaSubject? {
        val wantTv = res.season != null
        val title = res.title ?: return null
        val typeOk: (NaSubject) -> Boolean = {
            when (it.subjectType) {
                1 -> !wantTv
                2 -> wantTv
                else -> false
            }
        }
        fun yearOk(s: NaSubject): Boolean {
            val itemYear = s.releaseDate?.take(4)?.toIntOrNull() ?: return true
            val want = res.matchYear ?: return true
            return kotlin.math.abs(itemYear - want) <= 1
        }
        return items.firstOrNull { typeOk(it) && yearOk(it) && PlayNet.normalizeTitle(it.title) == PlayNet.normalizeTitle(title) }
            ?: items.firstOrNull { typeOk(it) && yearOk(it) && PlayNet.titleMatches(it.title, title) }
    }

    suspend fun invoke(
        res: PlayLinkData,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val logFailure = { stage: String, e: Exception ->
            Log.d("NetNaija", "$stage failed: ${e.javaClass.simpleName}")
        }
        try {
            val site = FirebaseDomainHelper.getDomain("justplay_netnaija")
                ?: FirebaseDomainHelper.getDomain("netnaija")
                ?: DEFAULT_SITE
            val title = res.title ?: return

            val searchRes = PlayNet.retry {
                try {
                    app.post(
                        "$BFF/subject/search",
                        headers = authHeaders(site),
                        json = mapOf("keyword" to title, "page" to 1, "perPage" to 30),
                        timeout = 15L
                    )
                } catch (_: Exception) {
                    null
                }
            } ?: return
            readToken(searchRes)
            val items = try {
                AppUtils.parseJson<NaSearchResponse>(searchRes.text).data?.items.orEmpty()
            } catch (_: Exception) {
                emptyList()
            }
            val subject = pickSubject(items, res) ?: return
            val detailPath = subject.detailPath ?: return

            val detailRes = app.get(
                "$BFF/detail",
                params = mapOf("detailPath" to detailPath),
                headers = authHeaders(site),
                timeout = 15L
            )
            readToken(detailRes)
            val detail = try {
                AppUtils.parseJson<NaDetailResponse>(detailRes.text).data
            } catch (_: Exception) {
                null
            } ?: return
            val subj = detail.subject ?: return
            if (res.season != null) {
                val seasonOk = detail.resource?.seasons.orEmpty().any { it.se == res.season }
                if (!seasonOk) return
            }

            val dubs = (subj.dubs ?: emptyList())
                .ifEmpty {
                    listOf(
                        NaDub(
                            subjectId = subj.subjectId,
                            detailPath = detailPath,
                            lanName = "Original",
                            type = 0,
                            original = true
                        )
                    )
                }
                .take(6)

            coroutineScope {
                dubs.forEach { dub ->
                    async(Dispatchers.IO) {
                        val dubSubjectId = dub.subjectId ?: return@async
                        val dubDetailPath = dub.detailPath ?: detailPath
                        val audioLabel = dubLabel(dub)
                        try {
                            val playRoutes = ArrayList<Pair<String, Map<String, String>>>()
                            playRoutes.add(
                                "$BFF/subject/play?subjectId=$dubSubjectId&se=${res.season ?: 0}&ep=${res.episode ?: 0}&detailPath=$dubDetailPath" to
                                    mapOf(
                                        "User-Agent" to NA_UA,
                                        "Accept" to "application/json",
                                        "Origin" to site,
                                        "Referer" to "$site/videoPlayPage/$dubDetailPath",
                                        "X-Source" to "webNetnaijaSite",
                                        "X-Client-Info" to """{"timezone":"Asia/Kolkata"}"""
                                    )
                            )
                            val webDomains = LinkedHashSet<String>()
                            webDomains.add(fetchWebDomain(site))
                            webDomains.add("https://mzfi.me")
                            webDomains.add("https://123moviesfree.club")
                            webDomains.add("https://movie-box.co")
                            webDomains.add("https://movieboxonline.net")
                            webDomains.add("https://netnaija.film")
                            webDomains.add("https://movieboxhd.net")
                            webDomains.forEach { domain ->
                                val clean = domain.trimEnd('/')
                                playRoutes.add(
                                    "$clean/wefeed-h5api-bff/subject/play?subjectId=$dubSubjectId&se=${res.season ?: 0}&ep=${res.episode ?: 0}&detailPath=$dubDetailPath&streamSignType=1&supportCodecs%5Bhevc%5D=1&supportCodecs%5Bh264%5D=1" to
                                        mapOf(
                                            "User-Agent" to NA_UA,
                                            "Accept" to "application/json",
                                            "Origin" to clean,
                                            "Referer" to "$clean/movies/$dubDetailPath?id=$dubSubjectId&type=/movie/detail&detailSe=&detailEp=&lang=en",
                                            "X-Client-Info" to """{"timezone":"Asia/Calcutta"}""",
                                            "x-request-lang" to "en",
                                            "x-vip-restrict" to "0",
                                            "x-no-high-risk-restrict" to "0",
                                            "x-source" to ""
                                        )
                                )
                            }
                            var play: NaPlayData? = null
                            for ((routeUrl, routeHeaders) in playRoutes) {
                                val text = rawGetText(routeUrl, routeHeaders)?.second ?: continue
                                val root = try {
                                    JSONObject(text).optJSONObject("data")
                                } catch (_: Exception) {
                                    null
                                } ?: continue
                                val dashItems = naStreamsFrom(root.optJSONArray("dash"))
                                    .ifEmpty { naStreamsFrom(root.optJSONObject("dash")?.optJSONArray("dashItems")) }
                                val parsed = try {
                                    AppUtils.parseJson<NaPlayResponse>(text).data
                                } catch (_: Exception) {
                                    null
                                }
                                val streams = parsed?.streams ?: naStreamsFrom(root.optJSONArray("streams"))
                                val hls = parsed?.hls ?: naStreamsFrom(root.optJSONArray("hls"))
                                val hasReal = listOf(streams, dashItems, hls).any { list ->
                                    list.orEmpty().any { stream ->
                                        val rawUrl = stream.url?.takeUnless { it.isBlank() }
                                        rawUrl != null && stream.vipLocked != true && !isDecoy(stream, policyUrl(stream) ?: rawUrl)
                                    }
                                }
                                if (hasReal) {
                                    play = NaPlayData(streams = streams, hls = hls, dash = dashItems)
                                    break
                                }
                            }
                            if (play == null) {
                                val dlUrl = "$BFF/subject/download?subjectId=$dubSubjectId&se=${res.season ?: 0}&ep=${res.episode ?: 0}&detailPath=$dubDetailPath"
                                val dlHeaders = mapOf(
                                    "User-Agent" to NA_UA,
                                    "Accept" to "application/json",
                                    "Origin" to site,
                                    "Referer" to "$site/videoPlayPage/$dubDetailPath",
                                    "X-Source" to "webNetnaijaSite",
                                    "X-Client-Info" to """{"timezone":"Asia/Kolkata"}"""
                                )
                                val dlText = rawGetText(dlUrl, dlHeaders)?.second
                                val downloads = dlText?.let {
                                    try {
                                        val arr = JSONObject(it).optJSONObject("data")?.optJSONArray("downloads")
                                        (0 until (arr?.length() ?: 0)).mapNotNull { i -> arr?.optJSONObject(i) }
                                    } catch (_: Exception) {
                                        emptyList()
                                    }
                                }.orEmpty()
                                downloads.forEach { node ->
                                    val stream = try {
                                        AppUtils.parseJson<NaStream>(node.toString())
                                    } catch (_: Exception) {
                                        null
                                    } ?: return@forEach
                                    val rawUrl = stream.url ?: return@forEach
                                    val url = policyUrl(stream) ?: rawUrl
                                    if (isDecoy(stream, url)) return@forEach
                                    val headers = streamHeaders(site, stream)
                                    if (!PlayNet.alive(url, ExtractorLinkType.VIDEO, headers = headers)) return@forEach
                                    val resolution = node.optString("resolution").ifBlank { node.optString("resolutions") }
                                    val sizeBytes = node.optString("size").toLongOrNull() ?: 0L
                                    val sizeText = if (sizeBytes > 0) "${sizeBytes / 1048576} MB" else ""
                                    val quality = node.optString("resolutions").ifBlank { resolution }.split(",").firstOrNull()?.trim()?.toIntOrNull() ?: Qualities.Unknown.value
                                    val parts = listOfNotNull(
                                        audioLabel.takeIf { it.isNotBlank() },
                                        resolution.takeIf { it.isNotBlank() }?.let { r -> "${r}p" },
                                        sizeText.takeIf { it.isNotBlank() }
                                    )
                                    callback(
                                        newExtractorLink(
                                            "[NetNaija]",
                                            "[NetNaija] - " + parts.joinToString(" · "),
                                            url,
                                            ExtractorLinkType.VIDEO
                                        ) {
                                            this.quality = quality
                                            this.headers = headers
                                        }
                                    )
                                }
                                return@async
                            }
                            val playData = play
                            var emittedStreamId: String? = null

                            playData.streams.orEmpty().filter { it.vipLocked != true }.forEach { stream ->
                                val rawUrl = stream.url ?: return@forEach
                                val url = policyUrl(stream) ?: rawUrl
                                if (isDecoy(stream, url)) return@forEach
                                val streamHeaders = streamHeaders(site, stream)
                                if (!PlayNet.alive(url, ExtractorLinkType.VIDEO, headers = streamHeaders)) return@forEach
                                if (emittedStreamId == null) emittedStreamId = stream.id
                                val quality = stream.resolutions?.toIntOrNull() ?: Qualities.Unknown.value
                                val sizeText = stream.size?.toLongOrNull()?.let { if (it > 0) "${it / 1048576} MB" else "" } ?: ""
                                val parts = listOfNotNull(
                                    audioLabel.takeIf { it.isNotBlank() },
                                    stream.resolutions?.let { r -> "${r}p" },
                                    sizeText.takeIf { it.isNotBlank() }
                                )
                                val name = "[NetNaija] - " + parts.joinToString(" · ")
                                callback(
                                    newExtractorLink(
                                        "[NetNaija]",
                                        name,
                                        url,
                                        ExtractorLinkType.VIDEO
                                    ) {
                                        this.quality = quality
                                        this.headers = streamHeaders
                                    }
                                )
                            }

                            playData.dash.orEmpty().forEach { stream ->
                                val rawUrl = stream.url ?: return@forEach
                                val url = policyUrl(stream) ?: rawUrl
                                if (isDecoy(stream, url)) return@forEach
                                val dashHeaders = streamHeaders(site, stream)
                                if (!PlayNet.alive(url, ExtractorLinkType.DASH, headers = dashHeaders)) return@forEach
                                if (emittedStreamId == null) emittedStreamId = stream.id
                                val dashName = if (audioLabel.isBlank()) {
                                    "[NetNaija] - DASH"
                                } else {
                                    "[NetNaija] - $audioLabel · DASH"
                                }
                                callback(
                                    newExtractorLink(
                                        "[NetNaija]",
                                        dashName,
                                        url,
                                        ExtractorLinkType.DASH
                                    ) {
                                        this.headers = dashHeaders
                                    }
                                )
                            }

                            playData.hls.orEmpty().forEach { stream ->
                                val rawUrl = stream.url ?: return@forEach
                                val url = policyUrl(stream) ?: rawUrl
                                if (isDecoy(stream, url)) return@forEach
                                if (emittedStreamId == null) emittedStreamId = stream.id
                                val hlsHeaders = streamHeaders(site, stream)
                                try {
                                    M3u8Helper.generateM3u8(
                                        "[NetNaija] - $audioLabel",
                                        url,
                                        "$site/",
                                        headers = hlsHeaders
                                    ).forEach { hlsLink ->
                                        callback(
                                            newExtractorLink(
                                                "[NetNaija]",
                                                hlsLink.name,
                                                hlsLink.url,
                                                hlsLink.type
                                            ) {
                                                this.quality = hlsLink.quality
                                                this.headers = hlsHeaders
                                            }
                                        )
                                    }
                                } catch (e: Exception) {
                                    val hlsName = if (audioLabel.isBlank()) {
                                        "[NetNaija] - HLS"
                                    } else {
                                        "[NetNaija] - $audioLabel · HLS"
                                    }
                                    callback(
                                        newExtractorLink(
                                            "[NetNaija]",
                                            hlsName,
                                            url,
                                            ExtractorLinkType.M3U8
                                        ) {
                                            this.headers = hlsHeaders
                                        }
                                    )
                                }
                            }

                            val firstStreamId = emittedStreamId
                            if (firstStreamId != null) {
                                try {
                                    val capUrl = "$BFF/subject/caption?format=MP4&id=$firstStreamId&subjectId=$dubSubjectId&detailPath=$dubDetailPath"
                                    val capHeaders = mapOf(
                                        "User-Agent" to NA_UA,
                                        "Accept" to "application/json",
                                        "Origin" to site,
                                        "Referer" to "$site/videoPlayPage/$dubDetailPath",
                                        "X-Source" to "webNetnaijaSite",
                                        "X-Client-Info" to """{"timezone":"Asia/Kolkata"}"""
                                    )
                                    val capRes = rawGetText(capUrl, capHeaders)?.second ?: ""
                                    AppUtils.parseJson<NaCaptionResponse>(capRes).data?.captions?.forEach { cap ->
                                        if (!cap.url.isNullOrBlank()) {
                                            subtitleCallback(
                                                com.lagradost.cloudstream3.newSubtitleFile(
                                                    cap.lanName ?: cap.lan ?: "English",
                                                    cap.url
                                                ) {}
                                            )
                                        }
                                    }
                                } catch (e: Exception) { logFailure("caption fetch", e) }
                            }
                        } catch (e: Exception) { logFailure("dub stream", e) }
                    }
                }
            }
        } catch (e: Exception) { logFailure("resolve", e) }
    }
}

package com.netnaija

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ArrayNode
import com.fasterxml.jackson.databind.node.ObjectNode
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.LoadResponse.Companion.addTrailer
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import com.lagradost.cloudstream3.utils.AppUtils.toJson
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.M3u8Helper
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.cloudstream3.newSubtitleFile
import android.os.Looper
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import com.netnaija.donation.DonationManager

class NetNaija : MainAPI() {
    override var mainUrl = "https://netnaija.film"
    override var name = "NetNaija"
    override var lang = "en"
    override val hasMainPage = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(
        TvType.Movie,
        TvType.TvSeries,
        TvType.Anime,
        TvType.AnimeMovie,
        TvType.OVA
    )

    private val apiUrl = "https://h5-api.aoneroom.com"
    private val bff = "$apiUrl/wefeed-h5api-bff"

    private val tmdbApi = "https://api.themoviedb.org/3"
    private val tmdbKey = "1865f43a0549ca50d341dd9ab8b29f49"
    private val tmdbKeyAlt = "98ae14df2b8d8f8f8136499daf79f0e0"

    private val ua = "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

    private val baseHeaders = mapOf(
        "User-Agent" to ua,
        "Accept" to "application/json",
        "Origin" to mainUrl,
        "Referer" to "$mainUrl/",
        "X-Request-Lang" to "en",
        "X-Client-Info" to """{"timezone":"Asia/Kolkata"}"""
    )

    private val playHeaders = mapOf(
        "Referer" to "$mainUrl/",
        "Origin" to mainUrl,
        "User-Agent" to ua
    )

    private var webDomainCache: String? = null
    private var webDomainCacheAt = 0L

    private val moviesChannel = 1
    private val seriesChannel = 2
    private val animeChannel = 1006

    private val trendingAnimeRanking = "62133389738001440"
    private val top100AnimeRanking = "1513079728666723416"

    private val mapper: ObjectMapper = jacksonObjectMapper()

    private var jwtToken: String? = null
    private val tokenMutex = Mutex()

    private fun generateXClientToken(): String {
        val ts = System.currentTimeMillis() / 1000
        val reversed = ts.toString().reversed()
        val md5 = MessageDigest.getInstance("MD5").digest(reversed.toByteArray())
            .joinToString("") { "%02x".format(it) }
        return "$ts,$md5"
    }

    private fun extractTokenFromResponse(response: com.lagradost.nicehttp.NiceResponse): String? {
        try {
            val xUser = response.headers["x-user"] ?: return null
            if (xUser.isBlank()) return null
            val token = mapper.readTree(xUser)["token"]?.asText()
            if (!token.isNullOrBlank()) {
                jwtToken = token
                return token
            }
        } catch (_: Exception) {}
        return null
    }

    private fun tokenAlive(token: String?): Boolean {
        if (token.isNullOrBlank() || token.count { it == '.' } != 2) return false
        return try {
            val payload = token.split(".")[1].replace("-", "+").replace("_", "/")
            val padded = payload + "=".repeat((4 - payload.length % 4) % 4)
            val exp = mapper.readTree(java.util.Base64.getDecoder().decode(padded))["exp"]?.asLong() ?: 0L
            exp > System.currentTimeMillis() / 1000 + 3600
        } catch (_: Exception) {
            false
        }
    }

    private suspend fun ensureToken(): String {
        if (tokenAlive(jwtToken)) return jwtToken!!
        return tokenMutex.withLock {
            if (tokenAlive(jwtToken)) return@withLock jwtToken!!
            try {
                val headers = baseHeaders.toMutableMap()
                headers["X-Client-Token"] = generateXClientToken()
                val response = app.get("$bff/subject/trending?page=1&perPage=1", headers = headers)
                extractTokenFromResponse(response) ?: ""
            } catch (_: Exception) {
                ""
            }
        }
    }

    private suspend fun authHeaders(extra: Map<String, String> = emptyMap()): Map<String, String> {
        val token = ensureToken()
        val headers = baseHeaders.toMutableMap()
        if (token.isNotEmpty()) {
            headers["Cookie"] = "token=$token"
            headers["Authorization"] = "Bearer $token"
        } else {
            headers["X-Client-Token"] = generateXClientToken()
        }
        headers.putAll(extra)
        return headers
    }

    private val homeMutex = Mutex()
    private val homeCacheTtl = 10 * 60_000L

    @Volatile
    private var homeSectionsCache: Map<String, List<NetNaijaSubject>> = emptyMap()

    @Volatile
    private var homeCacheTime = 0L

    @Volatile
    private var dynamicRows: List<MainPageData> = emptyList()

    @Volatile
    private var homeRowsFuture: CompletableFuture<Unit>? = null

    private val doneFuture = CompletableFuture.completedFuture(Unit)

    private fun homeRowsFresh(): Boolean =
        homeSectionsCache.isNotEmpty() && System.currentTimeMillis() - homeCacheTime < homeCacheTtl

    @Synchronized
    private fun refreshHomeRowsAsync(): CompletableFuture<Unit> {
        if (homeRowsFresh()) return doneFuture
        homeRowsFuture?.let { return it }
        val future = CompletableFuture<Unit>()
        homeRowsFuture = future
        CoroutineScope(Dispatchers.IO).launch {
            try {
                homeSections()
            } catch (_: Exception) {} finally {
                homeRowsFuture = null
                future.complete(Unit)
            }
        }
        return future
    }

    private fun awaitHomeRows() {
        if (homeRowsFresh()) return
        try {
            refreshHomeRowsAsync().get(4000, TimeUnit.MILLISECONDS)
        } catch (_: Exception) {}
    }

    private fun buildDynamicRows(byTitle: Map<String, List<NetNaijaSubject>>): List<MainPageData> {
        val used = HashSet<String>()
        val rows = ArrayList<MainPageData>(byTitle.size)
        byTitle.forEach { (rawTitle, _) ->
            val display = cleanSectionTitle(rawTitle).ifBlank { rawTitle }
            if (used.add(display.lowercase())) {
                rows.add(MainPageData(name = display, data = "home:$rawTitle"))
            }
        }
        return rows
    }

    private suspend fun homeSections(): Map<String, List<NetNaijaSubject>> {
        if (homeRowsFresh()) return homeSectionsCache
        return homeMutex.withLock {
            if (homeRowsFresh()) return@withLock homeSectionsCache
            val sections = try {
                val response = app.get("$bff/home", headers = authHeaders())
                extractTokenFromResponse(response)
                parseJson<NetNaijaHomeResponse>(response.text).data?.operatingList.orEmpty()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                emptyList()
            }
            val byTitle = LinkedHashMap<String, List<NetNaijaSubject>>()
            sections.forEach { section ->
                val subjects = section.subjects.orEmpty()
                    .filter { !it.title.isNullOrBlank() && !it.detailPath.isNullOrBlank() }
                if (subjects.isNotEmpty()) {
                    byTitle[section.title ?: return@forEach] = subjects
                }
            }
            if (byTitle.isNotEmpty()) {
                homeSectionsCache = byTitle
                homeCacheTime = System.currentTimeMillis()
                val rows = buildDynamicRows(byTitle)

                if (rows.map { it.data } != dynamicRows.map { it.data }) {
                    dynamicRows = rows
                }
            }
            byTitle
        }
    }

    fun warmUp() {
        refreshHomeRowsAsync()
    }

    private val staticMainPage = mainPageOf(
        "trending" to "Trending Now",
        "filter:$moviesChannel:Latest" to "Latest Movies",
        "filter:$seriesChannel:Latest" to "Latest Series",
        "filter:$animeChannel:Hottest" to "Anime",
        "filter:$animeChannel:Latest" to "Latest Anime",
        "rank:$trendingAnimeRanking" to "Trending Anime",
        "rank:$top100AnimeRanking" to "Top 100 Anime",
    )

    override val mainPage: List<MainPageData>
        get() {
            if (Looper.myLooper() === Looper.getMainLooper()) {
                refreshHomeRowsAsync()
            } else {
                awaitHomeRows()
            }
            val used = HashSet<String>()
            staticMainPage.forEach { used.add(it.name.lowercase()) }
            val rows = ArrayList<MainPageData>(staticMainPage.size + dynamicRows.size)
            rows.add(staticMainPage.first())
            dynamicRows.forEach { row ->
                if (used.add(row.name.lowercase())) rows.add(row)
            }
            rows.addAll(staticMainPage.drop(1))
            return rows
        }

    private fun cleanSectionTitle(title: String): String =
        title.replace(Regex("[^\\p{L}\\p{N} &+\\[\\]().'-]"), "").trim()

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        DonationManager.checkAndShow()
        mainUrl = FirebaseDomainHelper.getDomain("netnaija") ?: mainUrl
        val key = request.data
        return try {
            when {
                key == "trending" -> {
                    val response = app.get("$bff/subject/trending?page=$page&perPage=24", headers = authHeaders())
                    extractTokenFromResponse(response)
                    val data = parseJson<NetNaijaTrendingResponse>(response.text).data
                    val items = data?.subjectList.orEmpty().mapNotNull { it.toSearchResponse() }
                    newHomePageResponse(request.name, items, hasNext = data?.pager?.hasMore == true)
                }

                key.startsWith("filter:") -> {
                    val parts = key.split(":")
                    val channelId = parts.getOrNull(1)?.toIntOrNull() ?: return newHomePageResponse(request.name, emptyList(), hasNext = false)
                    val sort = parts.getOrNull(2) ?: "Hottest"
                    val body = """{"page":$page,"perPage":24,"channelId":$channelId,"sort":"$sort"}"""
                    val response = app.post(
                        "$bff/subject/filter",
                        headers = authHeaders(mapOf("Content-Type" to "application/json")),
                        requestBody = body.toRequestBody("application/json".toMediaType())
                    )
                    extractTokenFromResponse(response)
                    val data = parseJson<NetNaijaListResponse>(response.text).data
                    val items = data?.items.orEmpty().mapNotNull { it.toSearchResponse() }
                    newHomePageResponse(request.name, items, hasNext = data?.pager?.hasMore == true)
                }

                key.startsWith("rank:") -> {
                    val listId = key.removePrefix("rank:")
                    val response = app.get("$bff/ranking-list/content?id=$listId&page=$page&perPage=24", headers = authHeaders())
                    extractTokenFromResponse(response)
                    val data = parseJson<NetNaijaRankingResponse>(response.text).data
                    val items = data?.subjectList.orEmpty().mapNotNull { it.toSearchResponse() }
                    newHomePageResponse(request.name, items, hasNext = data?.pager?.hasMore == true)
                }

                key.startsWith("home:") -> {

                    if (page > 1) return newHomePageResponse(request.name, emptyList(), hasNext = false)
                    val rawTitle = key.removePrefix("home:")
                    val items = homeSections()[rawTitle].orEmpty().mapNotNull { it.toSearchResponse() }
                    newHomePageResponse(request.name, items, hasNext = false)
                }

                else -> newHomePageResponse(request.name, emptyList(), hasNext = false)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            newHomePageResponse(request.name, emptyList(), hasNext = false)
        }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        mainUrl = FirebaseDomainHelper.getDomain("netnaija") ?: mainUrl
        if (query.isBlank()) return emptyList()

        apiSearch(query)?.let { return it }
        return try {
            val html = app.get(
                "$mainUrl/search-result?keyword=${URLEncoder.encode(query, "UTF-8")}",
                headers = mapOf("User-Agent" to ua)
            ).text
            parseSearchPage(html)
        } catch (_: Exception) {
            emptyList()
        }
    }

    private suspend fun apiSearch(query: String): List<SearchResponse>? {
        return try {
            val response = app.post(
                "$bff/subject/search",
                json = mapOf("keyword" to query, "page" to 1, "perPage" to 20),
                headers = authHeaders()
            )
            val parsed = parseJson<NetNaijaListResponse>(response.text)
            parsed.data?.items?.mapNotNull { it.toSearchResponse() }
        } catch (_: Exception) {
            null
        }
    }

    private val nuxtDataRegex = Regex(
        """<script[^>]*id="__NUXT_DATA__"[^>]*>(.*?)</script>""",
        RegexOption.DOT_MATCHES_ALL
    )

    private fun parseSearchPage(html: String): List<SearchResponse> {
        val match = nuxtDataRegex.find(html) ?: return emptyList()
        val root = try {
            mapper.readTree(match.groupValues[1])
        } catch (_: Exception) {
            return emptyList()
        }
        if (root !is ArrayNode) return emptyList()
        for (i in 0 until root.size()) {
            val node = root.get(i)
            if (node is ObjectNode && node.has("items") && node.has("pager") && node.get("items").isNumber) {
                val resolved = resolveNuxtNode(root, node.get("items").asInt(), 0) as? List<*> ?: continue
                return resolved.mapNotNull { entry ->
                    try {
                        mapper.convertValue(entry, NetNaijaSubject::class.java).toSearchResponse()
                    } catch (_: Exception) {
                        null
                    }
                }
            }
        }
        return emptyList()
    }

    private fun resolveNuxtNode(arr: ArrayNode, idx: Int, depth: Int): Any? {
        if (idx < 0 || idx >= arr.size() || depth > 8) return null
        return when (val node = arr.get(idx)) {
            is ObjectNode -> {
                val out = LinkedHashMap<String, Any?>()
                val fields = node.fields()
                while (fields.hasNext()) {
                    val field = fields.next()
                    out[field.key] = resolveNuxtValue(arr, field.value, depth)
                }
                out
            }

            is ArrayNode -> {
                val out = ArrayList<Any?>(node.size())
                for (i in 0 until node.size()) {
                    out.add(resolveNuxtValue(arr, node.get(i), depth))
                }
                out
            }

            else -> plainNuxtValue(node)
        }
    }

    private fun resolveNuxtValue(arr: ArrayNode, value: JsonNode, depth: Int): Any? =
        if (value.isNumber) resolveNuxtNode(arr, value.asInt(), depth + 1) else plainNuxtValue(value)

    private fun plainNuxtValue(node: JsonNode): Any? = when {
        node.isTextual -> node.asText()
        node.isBoolean -> node.asBoolean()
        node.isInt || node.isLong -> node.asLong()
        node.isNumber -> node.asDouble()
        else -> null
    }

    override suspend fun load(url: String): LoadResponse? {
        mainUrl = FirebaseDomainHelper.getDomain("netnaija") ?: mainUrl
        val detailPath = url.substringAfterLast("/").substringBefore("?").takeIf { it.isNotBlank() }
            ?: return null

        return try {
            val response = app.get("$bff/detail?detailPath=$detailPath", headers = authHeaders())
            extractTokenFromResponse(response)
            val data = parseJson<NetNaijaDetailResponse>(response.text).data ?: return null
            val subject = data.subject ?: return null
            val title = subject.title ?: return null

            val poster = subject.cover?.url
            val plot = subject.description?.takeIf { it.isNotBlank() }
            val genres = subject.genre?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
            val year = subject.releaseDate?.substringBefore("-")?.toIntOrNull()
            val score = subject.imdbRatingValue?.takeIf { it.isNotBlank() }
                ?.let { runCatching { Score.from10(it) }.getOrNull() }
            val runtime = subject.duration?.takeIf { it > 0 }?.let { it / 60 }
            val cast = data.stars.orEmpty().mapNotNull { staff ->
                staff.name?.let { ActorData(Actor(it, staff.avatarUrl)) }
            }.take(15)
            val trailer = subject.trailer?.videoAddress?.url?.takeIf { it.isNotBlank() }
            val recommendations = fetchRecommendations(subject.subjectId, detailPath)
            val logo = tmdbLogoUrl(title, year)

            val tvType = when (subject.subjectType) {
                1 -> TvType.Movie
                2 -> TvType.TvSeries
                else -> TvType.Movie
            }

            val seasons = data.resource?.seasons ?: emptyList()
            val dubs = subject.dubs.orEmpty().ifEmpty {
                listOf(
                    NetNaijaDub(
                        subjectId = subject.subjectId ?: "",
                        detailPath = detailPath,
                        lanName = "Original Audio",
                        lanCode = "en",
                        type = 0,
                        original = true
                    )
                )
            }

            NetNaijaSources.register(dubs.mapNotNull { sourceLabel(it) })

            if (tvType == TvType.Movie || seasons.isEmpty()) {

                val movieData = NetNaijaEpisodeData(dubs = dubs, season = 0, episode = 0).toJson()
                return newMovieLoadResponse(title, url, tvType, movieData) {
                    this.posterUrl = poster
                    this.logoUrl = logo
                    this.plot = plot
                    this.tags = genres
                    this.year = year
                    this.score = score
                    this.duration = runtime
                    this.actors = cast
                    this.recommendations = recommendations
                    if (trailer != null) addTrailer(trailer)
                }
            } else {
                val episodes = mutableListOf<Episode>()
                seasons.forEach { season ->
                    val seasonNum = season.se ?: return@forEach
                    val maxEp = season.maxEp ?: 0
                    for (ep in 1..maxEp) {
                        val epData = NetNaijaEpisodeData(dubs = dubs, season = seasonNum, episode = ep).toJson()
                        episodes.add(newEpisode(epData) {
                            this.season = seasonNum
                            this.episode = ep
                            this.name = "Episode $ep"
                        })
                    }
                }
                return newTvSeriesLoadResponse(title, url, tvType, episodes) {
                    this.posterUrl = poster
                    this.logoUrl = logo
                    this.plot = plot
                    this.tags = genres
                    this.year = year
                    this.score = score
                    this.duration = runtime
                    this.actors = cast
                    this.recommendations = recommendations
                    if (trailer != null) addTrailer(trailer)
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun tmdbGet(path: String, params: String): JsonNode? {
        return try {
            mapper.readTree(app.get("$tmdbApi$path?api_key=$tmdbKey$params").text)
        } catch (e: Exception) {
            try {
                mapper.readTree(app.get("$tmdbApi$path?api_key=$tmdbKeyAlt$params").text)
            } catch (_: Exception) {
                null
            }
        }
    }

    private fun pickClearLogo(logos: JsonNode?): String? {
        if (logos == null || !logos.isArray || logos.size() == 0) return null
        fun urlOf(node: JsonNode): String =
            "https://image.tmdb.org/t/p/w500" + node.path("file_path").asText()

        var svgFallback: JsonNode? = null
        for (node in logos) {
            val filePath = node.path("file_path").asText("")
            if (filePath.isBlank()) continue
            if (node.path("iso_639_1").asText("").equals("en", ignoreCase = true)) {
                if (!filePath.endsWith(".svg", true)) return urlOf(node)
                if (svgFallback == null) svgFallback = node
            }
        }

        var best: JsonNode? = null
        var bestVotes = -1.0
        for (node in logos) {
            val filePath = node.path("file_path").asText("")
            if (filePath.isBlank() || filePath.endsWith(".svg", true)) continue
            val votes = node.path("vote_average").asDouble(0.0)
            if (votes > bestVotes) {
                bestVotes = votes
                best = node
            }
        }
        best?.let { return urlOf(it) }
        svgFallback?.let { return urlOf(it) }
        return null
    }

    private suspend fun tmdbLogoUrl(title: String, year: Int?): String? {
        return try {
            val query = URLEncoder.encode(title, "UTF-8")
            val yearParam = year?.let { "&year=$it" } ?: ""
            val search = tmdbGet("/search/multi", "&query=$query&include_adult=false$yearParam") ?: return null
            val results = search.path("results")
            if (!results.isArray) return null

            var matchType: String? = null
            var matchId = 0
            for (node in results) {
                val type = node.path("media_type").asText("")
                if (type == "movie" || type == "tv") {
                    matchType = type
                    matchId = node.path("id").asInt()
                    break
                }
            }
            if (matchType == null || matchId == 0) return null

            val detail = tmdbGet("/$matchType/$matchId", "&append_to_response=images") ?: return null
            pickClearLogo(detail.path("images").path("logos"))
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun fetchRecommendations(subjectId: String?, detailPath: String): List<SearchResponse> {
        if (subjectId.isNullOrBlank()) return emptyList()
        return try {
            val response = app.get(
                "$bff/subject/detail-rec?subjectId=$subjectId&detailPath=$detailPath",
                headers = authHeaders()
            )
            val items = parseJson<NetNaijaListResponse>(response.text).data?.items.orEmpty()
            items.filter { it.detailPath != detailPath }.mapNotNull { it.toSearchResponse() }.take(12)
        } catch (_: Exception) {
            emptyList()
        }
    }

    private suspend fun rawGetText(url: String, headers: Map<String, String>): Pair<Int, String>? {
        return withContext(Dispatchers.IO) {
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
                if (e is CancellationException) throw e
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

    private fun isDecoyStream(stream: JsonNode, finalUrl: String): Boolean {
        if (finalUrl.contains("b164fbfb4347792950bdfbfb563d39d9")) return true
        if (finalUrl.contains("80da52722ee7de7a4303290af6783424")) return true
        if (finalUrl.contains("macdn.aoneroom.com/other/")) return true
        val duration = stream.get("duration")?.asLong(0L) ?: 0L
        return duration in 1..299
    }

    private fun extractPolicyResource(signCookie: String?): String? {
        if (signCookie.isNullOrBlank()) return null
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
                val resource = mapper.readTree(decoded)?.get("Statement")?.get(0)?.get("Resource")?.asText() ?: continue
                val trimmed = resource.trimEnd('*', '/')
                return if (trimmed.endsWith(".mpd", true)) trimmed else "$trimmed/index.mpd"
            } catch (_: Exception) {
            }
        }
        return null
    }

    private suspend fun fetchWebDomain(): String {
        val now = System.currentTimeMillis()
        webDomainCache?.takeIf { now - webDomainCacheAt < 300000 }?.let { return it }
        val host = try {
            java.net.URI(mainUrl).host ?: "netnaija.film"
        } catch (_: Exception) {
            "netnaija.film"
        }
        val fetched = try {
            val resp = app.get(
                "$apiUrl/wefeed-h5api-bff/media-player/get-domain?host=$host",
                headers = mapOf(
                    "User-Agent" to ua,
                    "Referer" to "$mainUrl/",
                    "Origin" to mainUrl,
                    "Accept" to "application/json"
                )
            )
            if (resp.code == 200) {
                mapper.readTree(resp.text)?.get("data")?.asText()?.takeUnless { it.isBlank() }?.trimEnd('/')
            } else null
        } catch (_: Exception) {
            null
        }
        val domain = fetched?.takeIf { it.startsWith("http") } ?: "https://mzfi.me"
        webDomainCache = domain
        webDomainCacheAt = now
        return domain
    }

    private data class PlayRoute(val url: String, val headers: Map<String, String>)

    private suspend fun playRoutes(subjectId: String, detailPath: String, season: Int, episode: Int): List<PlayRoute> {
        val routes = ArrayList<PlayRoute>()
        routes.add(
            PlayRoute(
                "$bff/subject/play?subjectId=$subjectId&se=$season&ep=$episode&detailPath=$detailPath",
                mapOf(
                    "User-Agent" to ua,
                    "Accept" to "application/json",
                    "Origin" to mainUrl,
                    "Referer" to "$mainUrl/videoPlayPage/$detailPath",
                    "X-Source" to "webNetnaijaSite",
                    "X-Client-Info" to """{"timezone":"Asia/Kolkata"}"""
                )
            )
        )
        val domains = LinkedHashSet<String>()
        domains.add(fetchWebDomain())
        domains.addAll(listOf("https://mzfi.me", "https://123moviesfree.club", "https://movie-box.co", "https://movieboxonline.net", "https://netnaija.film", "https://movieboxhd.net"))
        domains.forEach { domain ->
            val clean = domain.trimEnd('/')
            routes.add(
                PlayRoute(
                    "$clean/wefeed-h5api-bff/subject/play?subjectId=$subjectId&se=$season&ep=$episode&detailPath=$detailPath&streamSignType=1&supportCodecs%5Bhevc%5D=1&supportCodecs%5Bh264%5D=1",
                    mapOf(
                        "User-Agent" to ua,
                        "Accept" to "application/json",
                        "Origin" to clean,
                        "Referer" to "$clean/movies/$detailPath?id=$subjectId&type=/movie/detail&detailSe=&detailEp=&lang=en",
                        "X-Client-Info" to """{"timezone":"Asia/Calcutta"}"""
                    )
                )
            )
        }
        return routes
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val epData = try {
            parseJson<NetNaijaEpisodeData>(data)
        } catch (_: Exception) {
            return false
        }

        NetNaijaSources.register(epData.dubs.mapNotNull { sourceLabel(it) })

        val dubs = epData.dubs.filter { dub ->
            sourceLabel(dub)?.let { NetNaijaSources.isEnabled(it) } == true
        }
        var found = false

        var captionStream: Triple<String, String, String>? = null

        dubs.forEach { dub ->
            val dubSubjectId = dub.subjectId ?: return@forEach
            val dubDetailPath = dub.detailPath ?: return@forEach
            val label = sourceLabel(dub)
            if (label == null) return@forEach

            fun signedHeaders(node: JsonNode): Map<String, String> {
                val sign = node.get("signCookie")?.asText()?.takeUnless { it.isBlank() }
                if (sign == null) return playHeaders
                val key = node.get("signHeaderKey")?.asText()?.takeUnless { it.isBlank() } ?: "X-MB-Token"
                return playHeaders + mapOf(key to sign, "Cookie" to sign)
            }
            fun resolvedUrl(node: JsonNode): String? {
                val raw = node.get("url")?.asText()?.takeUnless { it.isBlank() } ?: return null
                return extractPolicyResource(node.get("signCookie")?.asText()) ?: raw
            }
            fun qualityOf(node: JsonNode): Int {
                val text = node.get("resolutions")?.asText() ?: node.get("resolution")?.asText() ?: ""
                return text.split(",").firstOrNull()?.trim()?.toIntOrNull() ?: Qualities.Unknown.value
            }
            fun noteCaption(node: JsonNode) {
                if (dub.original != true && captionStream != null) return
                val id = node.get("id")?.asText()?.takeUnless { it.isBlank() } ?: return
                captionStream = Triple(id, dubSubjectId, dubDetailPath)
            }

            var playRoot: JsonNode? = null
            for (route in playRoutes(dubSubjectId, dubDetailPath, epData.season, epData.episode)) {
                val text = rawGetText(route.url, route.headers)?.second ?: continue
                val root = try {
                    mapper.readTree(text)?.get("data")
                } catch (_: Exception) {
                    null
                } ?: continue
                val hasReal = listOf("streams", "dash", "hls").any { key ->
                    root.get(key)?.any { node ->
                        val rawUrl = node.get("url")?.asText().orEmpty()
                        val finalUrl = extractPolicyResource(node.get("signCookie")?.asText()) ?: rawUrl
                        rawUrl.isNotBlank() && !isDecoyStream(node, finalUrl) && node.get("vipLocked")?.asBoolean(false) != true
                    } == true
                }
                if (hasReal) {
                    playRoot = root
                    break
                }
            }

            if (playRoot == null) {
                val dlHeaders = mapOf(
                    "User-Agent" to ua,
                    "Accept" to "application/json",
                    "Origin" to mainUrl,
                    "Referer" to "$mainUrl/videoPlayPage/$dubDetailPath",
                    "X-Source" to "webNetnaijaSite",
                    "X-Client-Info" to """{"timezone":"Asia/Kolkata"}"""
                )
                val dlUrl = "$bff/subject/download?subjectId=$dubSubjectId&se=${epData.season}&ep=${epData.episode}&detailPath=$dubDetailPath"
                val dlText = rawGetText(dlUrl, dlHeaders)?.second
                val downloads = dlText?.let {
                    try {
                        mapper.readTree(it)?.get("data")?.get("downloads")
                    } catch (_: Exception) {
                        null
                    }
                }
                downloads?.forEach { node ->
                    val url = resolvedUrl(node) ?: return@forEach
                    if (isDecoyStream(node, url)) return@forEach
                    val resolution = node.get("resolution")?.asText() ?: node.get("resolutions")?.asText() ?: ""
                    val sizeBytes = node.get("size")?.asText()?.toLongOrNull() ?: 0L
                    val sizeLabel = if (sizeBytes > 0) " (${sizeBytes / (1024 * 1024)}MB)" else ""
                    callback.invoke(
                        newExtractorLink("NetNaija $label", "$label ${resolution}p$sizeLabel", url, type = ExtractorLinkType.VIDEO) {
                            this.referer = "$mainUrl/"
                            this.quality = qualityOf(node)
                            this.headers = signedHeaders(node)
                        }
                    )
                    noteCaption(node)
                    found = true
                }
                return@forEach
            }

            playRoot.get("streams")?.forEach { node ->
                val url = resolvedUrl(node) ?: return@forEach
                if (node.get("vipLocked")?.asBoolean(false) == true) return@forEach
                if (isDecoyStream(node, url)) return@forEach
                val resolution = node.get("resolutions")?.asText() ?: ""
                val sizeBytes = node.get("size")?.asText()?.toLongOrNull() ?: 0L
                val sizeLabel = if (sizeBytes > 0) " (${sizeBytes / (1024 * 1024)}MB)" else ""
                callback.invoke(
                    newExtractorLink("NetNaija $label", "$label ${resolution}p$sizeLabel", url, type = ExtractorLinkType.VIDEO) {
                        this.referer = "$mainUrl/"
                        this.quality = qualityOf(node)
                        this.headers = signedHeaders(node)
                    }
                )
                noteCaption(node)
                found = true
            }

            playRoot.get("dash")?.forEach { node ->
                val url = resolvedUrl(node) ?: return@forEach
                if (isDecoyStream(node, url)) return@forEach
                callback.invoke(
                    newExtractorLink("NetNaija $label", "$label DASH (Adaptive)", url, type = ExtractorLinkType.DASH) {
                        this.referer = "$mainUrl/"
                        this.headers = signedHeaders(node)
                    }
                )
                noteCaption(node)
                found = true
            }

            playRoot.get("hls")?.forEach { node ->
                val url = resolvedUrl(node) ?: return@forEach
                if (isDecoyStream(node, url)) return@forEach
                val resolution = node.get("resolutions")?.asText() ?: "0"
                try {
                    M3u8Helper.generateM3u8(
                        "NetNaija $label HLS ${resolution}p",
                        url,
                        "$mainUrl/",
                        headers = signedHeaders(node)
                    ).forEach(callback)
                    found = true
                } catch (e: Exception) {
                    callback.invoke(
                        newExtractorLink(
                            "NetNaija $label",
                            "$label HLS ${resolution}p",
                            url,
                            type = if (url.contains(".mpd")) ExtractorLinkType.DASH else ExtractorLinkType.M3U8
                        ) {
                            this.referer = "$mainUrl/"
                            this.headers = signedHeaders(node)
                        }
                    )
                    found = true
                }
                noteCaption(node)
            }
        }

        captionStream?.let { (streamId, subjectId, detailPath) ->
            fetchSubtitles(streamId, subjectId, detailPath, subtitleCallback)
        }

        return found
    }

    private fun sourceLabel(dub: NetNaijaDub): String? {
        val lanName = dub.lanName ?: return null
        if (dub.original == true) return "Original"
        val base = lanName.substringBefore(" dub").substringBefore(" sub").trim()
        if (base.isEmpty()) return null
        val pretty = when (base.lowercase()) {
            "ptbr" -> "PT-BR"
            "esla" -> "ES-LA"
            else -> base.replaceFirstChar { it.uppercase() }
        }
        return if (dub.type == 1) "$pretty Hardsub" else "$pretty Dub"
    }

    private suspend fun fetchSubtitles(
        streamId: String,
        subjectId: String,
        detailPath: String,
        subtitleCallback: (SubtitleFile) -> Unit
    ) {
        try {
            val captionUrl = "$bff/subject/caption" +
                "?format=MP4&id=$streamId&subjectId=$subjectId&detailPath=$detailPath"
            val captionHeaders = mapOf(
                "User-Agent" to ua,
                "Accept" to "application/json",
                "Origin" to mainUrl,
                "Referer" to "$mainUrl/videoPlayPage/$detailPath",
                "X-Source" to "webNetnaijaSite",
                "X-Client-Info" to """{"timezone":"Asia/Kolkata"}"""
            )
            val data = rawGetText(captionUrl, captionHeaders)?.second?.let {
                try {
                    parseJson<NetNaijaCaptionResponse>(it).data
                } catch (_: Exception) {
                    null
                }
            }
            data?.captions?.forEach { caption ->
                val url = caption.url ?: return@forEach
                val lang = caption.lanName ?: caption.lan ?: "Unknown"
                subtitleCallback.invoke(newSubtitleFile(lang, url))
            }
        } catch (_: Exception) {}
    }

    private fun NetNaijaSubject.toSearchResponse(): SearchResponse? {
        val title = this.title ?: return null
        val path = detailPath ?: return null
        val poster = cover?.url
        val isMovie = subjectType == 1
        return if (isMovie) {
            newMovieSearchResponse(title, "$mainUrl/movieDetail/$path", TvType.Movie) {
                this.posterUrl = poster
                this.year = releaseDate?.substringBefore("-")?.toIntOrNull()
            }
        } else {
            newTvSeriesSearchResponse(title, "$mainUrl/movieDetail/$path", TvType.TvSeries) {
                this.posterUrl = poster
                this.year = releaseDate?.substringBefore("-")?.toIntOrNull()
            }
        }
    }
}

data class NetNaijaDub(
    @JsonProperty("subjectId") val subjectId: String? = null,
    @JsonProperty("detailPath") val detailPath: String? = null,
    @JsonProperty("lanName") val lanName: String? = null,
    @JsonProperty("lanCode") val lanCode: String? = null,
    @JsonProperty("type") val type: Int? = null,
    @JsonProperty("original") val original: Boolean? = null
)

data class NetNaijaEpisodeData(
    val dubs: List<NetNaijaDub>,
    val season: Int,
    val episode: Int
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class NetNaijaCover(
    @JsonProperty("url") val url: String? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class NetNaijaSubject(
    @JsonProperty("subjectId") val subjectId: String? = null,
    @JsonProperty("subjectType") val subjectType: Int? = null,
    @JsonProperty("title") val title: String? = null,
    @JsonProperty("description") val description: String? = null,
    @JsonProperty("releaseDate") val releaseDate: String? = null,
    @JsonProperty("duration") val duration: Int? = null,
    @JsonProperty("genre") val genre: String? = null,
    @JsonProperty("cover") val cover: NetNaijaCover? = null,
    @JsonProperty("countryName") val countryName: String? = null,
    @JsonProperty("dubs") val dubs: List<NetNaijaDub>? = null,
    @JsonProperty("imdbRatingValue") val imdbRatingValue: String? = null,
    @JsonProperty("trailer") val trailer: NetNaijaTrailer? = null,
    @JsonProperty("detailPath") val detailPath: String? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class NetNaijaTrailer(
    @JsonProperty("videoAddress") val videoAddress: NetNaijaTrailerVideo? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class NetNaijaTrailerVideo(
    @JsonProperty("url") val url: String? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class NetNaijaStaff(
    @JsonProperty("staffId") val staffId: String? = null,
    @JsonProperty("name") val name: String? = null,
    @JsonProperty("character") val character: String? = null,
    @JsonProperty("avatarUrl") val avatarUrl: String? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class NetNaijaPager(
    @JsonProperty("hasMore") val hasMore: Boolean? = null,
    @JsonProperty("page") val page: String? = null,
    @JsonProperty("perPage") val perPage: Int? = null,
    @JsonProperty("totalCount") val totalCount: Int? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class NetNaijaTrendingData(
    @JsonProperty("subjectList") val subjectList: List<NetNaijaSubject>? = null,
    @JsonProperty("pager") val pager: NetNaijaPager? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class NetNaijaTrendingResponse(
    @JsonProperty("code") val code: Int? = null,
    @JsonProperty("data") val data: NetNaijaTrendingData? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class NetNaijaHomeSection(
    @JsonProperty("type") val type: String? = null,
    @JsonProperty("title") val title: String? = null,
    @JsonProperty("subjects") val subjects: List<NetNaijaSubject>? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class NetNaijaHomeData(
    @JsonProperty("operatingList") val operatingList: List<NetNaijaHomeSection>? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class NetNaijaHomeResponse(
    @JsonProperty("code") val code: Int? = null,
    @JsonProperty("data") val data: NetNaijaHomeData? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class NetNaijaListData(
    @JsonProperty("items") val items: List<NetNaijaSubject>? = null,
    @JsonProperty("pager") val pager: NetNaijaPager? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class NetNaijaListResponse(
    @JsonProperty("code") val code: Int? = null,
    @JsonProperty("data") val data: NetNaijaListData? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class NetNaijaRankingData(
    @JsonProperty("title") val title: String? = null,
    @JsonProperty("subjectList") val subjectList: List<NetNaijaSubject>? = null,
    @JsonProperty("pager") val pager: NetNaijaPager? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class NetNaijaRankingResponse(
    @JsonProperty("code") val code: Int? = null,
    @JsonProperty("data") val data: NetNaijaRankingData? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class NetNaijaResolution(
    @JsonProperty("resolution") val resolution: Int? = null,
    @JsonProperty("epNum") val epNum: Int? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class NetNaijaSeason(
    @JsonProperty("se") val se: Int? = null,
    @JsonProperty("maxEp") val maxEp: Int? = null,
    @JsonProperty("resolutions") val resolutions: List<NetNaijaResolution>? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class NetNaijaResource(
    @JsonProperty("seasons") val seasons: List<NetNaijaSeason>? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class NetNaijaDetailData(
    @JsonProperty("subject") val subject: NetNaijaSubject? = null,
    @JsonProperty("resource") val resource: NetNaijaResource? = null,
    @JsonProperty("stars") val stars: List<NetNaijaStaff>? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class NetNaijaDetailResponse(
    @JsonProperty("code") val code: Int? = null,
    @JsonProperty("data") val data: NetNaijaDetailData? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class NetNaijaStream(
    @JsonProperty("format") val format: String? = null,
    @JsonProperty("id") val id: String? = null,
    @JsonProperty("url") val url: String? = null,
    @JsonProperty("resolutions") val resolutions: String? = null,
    @JsonProperty("size") val size: String? = null,
    @JsonProperty("duration") val duration: Int? = null,
    @JsonProperty("codecName") val codecName: String? = null,
    @JsonProperty("vipLocked") val vipLocked: Boolean? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class NetNaijaPlayData(
    @JsonProperty("streams") val streams: List<NetNaijaStream>? = null,
    @JsonProperty("hls") val hls: List<NetNaijaStream>? = null,
    @JsonProperty("dash") val dash: List<NetNaijaStream>? = null,
    @JsonProperty("limited") val limited: Boolean? = null,
    @JsonProperty("hasResource") val hasResource: Boolean? = null,
    @JsonProperty("vipLocked") val vipLocked: Boolean? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class NetNaijaPlayResponse(
    @JsonProperty("code") val code: Int? = null,
    @JsonProperty("data") val data: NetNaijaPlayData? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class NetNaijaCaption(
    @JsonProperty("id") val id: String? = null,
    @JsonProperty("lan") val lan: String? = null,
    @JsonProperty("lanName") val lanName: String? = null,
    @JsonProperty("url") val url: String? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class NetNaijaCaptionData(
    @JsonProperty("captions") val captions: List<NetNaijaCaption>? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class NetNaijaCaptionResponse(
    @JsonProperty("code") val code: Int? = null,
    @JsonProperty("data") val data: NetNaijaCaptionData? = null
)

package com.hicine

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.newTvSeriesSearchResponse
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import com.lagradost.cloudstream3.utils.AppUtils.toJson
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.raghav.donation.DonationManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.net.URLEncoder
import java.util.concurrent.atomic.AtomicBoolean

class HiCine : MainAPI() {
    override var mainUrl = "https://hicine.help"
    override var name = "HiCine"
    override val hasMainPage = true
    override val hasDownloadSupport = true
    override val instantLinkLoading = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Anime, TvType.AnimeMovie)
    override var lang = "hi"

    companion object {
        private val APIS = listOf("https://hicine.help", "https://hicine.biz")
        private const val API_TTL_MS = 10 * 60 * 1000L

        @Volatile
        private var api = APIS[0]

        @Volatile
        private var apiCheckedAt = 0L

        private val SERVER_LABELS = mapOf(
            "fsl" to "FSL",
            "fsl2" to "FSLv2",
            "pixel" to "PixelDrain",
            "ten" to "10Gbps",
            "gdirect" to "G-Direct",
            "server1" to "Server 1"
        )

        private val HOST_ORDER = listOf("vcloud", "gdirect", "vdrive")

        private val dlGate = Semaphore(4)

        private val variantRegex = Regex(
            """(?i)\b(2160p|1440p|1080p|720p|480p|360p|4k|60fps|imax|10bit|8bit|""" +
                """x264|x265|h\.?264|h\.?265|hevc|av1|dv|hdr10\+|hdr10|hdr|sdr|""" +
                """ddp5\.1|dd5\.1|atmos|ddp|aac)\b"""
        )
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class Card(
        val id: String? = null,
        val title: String? = null,
        val year: Int? = null,
        val kind: String? = null,
        val poster: String? = null
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class Row(val title: String? = null, val items: List<Card>? = null)

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class HomeResponse(val rows: List<Row>? = null)

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class BrowseResponse(
        val items: List<Card>? = null,
        val hasMore: Boolean? = null
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class SearchReply(val items: List<Card>? = null)

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class Meta(
        val poster: String? = null,
        val description: String? = null
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class Group(
        val head: String? = null,
        val season: Int? = null,
        val quality: String? = null,
        val size: String? = null,
        val k: String? = null
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class TitleResponse(
        val title: String? = null,
        val year: Int? = null,
        val kind: String? = null,
        val imdb: String? = null,
        val plot: String? = null,
        val groups: List<Group>? = null,
        val meta: Meta? = null
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class Host(
        val id: String? = null,
        val name: String? = null,
        val k: String? = null
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class GroupItem(
        val ep: Int? = null,
        val hosts: List<Host>? = null
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class GroupResponse(val items: List<GroupItem>? = null)

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class DlOption(
        val id: String? = null,
        val name: String? = null,
        val kind: String? = null,
        val k: String? = null,
        val ks: String? = null
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class DlResponse(val options: List<DlOption>? = null)

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class LinkPayload(
        val id: String = "",
        val season: Int? = null,
        val ep: Int? = null
    )

    private fun hostRank(id: String?): Int {
        val idx = HOST_ORDER.indexOf(id)
        return if (idx < 0) HOST_ORDER.size else idx
    }

    private fun encode(value: String): String = URLEncoder.encode(value, "UTF-8")

    private suspend fun servesApi(base: String): Boolean {
        return try {
            app.get("$base/hapi/home", headers = mapOf("Referer" to "$base/"), timeout = 6L)
                .text.trimStart().startsWith("{")
        } catch (_: Exception) {
            false
        }
    }

    private suspend fun refreshDomain() {
        val now = System.currentTimeMillis()
        if (now - apiCheckedAt < API_TTL_MS) return
        apiCheckedAt = now
        val remote = FirebaseDomainHelper.getDomain("hicine")?.trimEnd('/')
        val candidates = buildList {
            remote?.takeIf { it.startsWith("http") }?.let { add(it) }
            APIS.filter { it != remote }.forEach { add(it) }
        }
        for (base in candidates) {
            if (servesApi(base)) {
                api = base
                mainUrl = base
                return
            }
        }
    }

    private suspend fun switchApi(): Boolean {
        apiCheckedAt = 0L
        val current = api
        for (base in APIS) {
            if (base == current) continue
            if (servesApi(base)) {
                api = base
                mainUrl = base
                return true
            }
        }
        return false
    }

    private suspend fun fetchJson(path: String): String? {
        repeat(2) {
            val base = api
            val text = try {
                app.get("$base/hapi/$path", headers = mapOf("Referer" to "$base/"), timeout = 12L).text
            } catch (_: Exception) {
                null
            }
            if (text != null && text.trimStart().startsWith("{")) return text
            if (!switchApi()) return null
        }
        return null
    }

    private fun fixPoster(raw: String?): String? {
        val value = raw?.trim().orEmpty()
        if (value.isEmpty()) return null
        if (value.startsWith("http")) return value
        return "$api${if (value.startsWith("/")) "" else "/"}$value"
    }

    override val mainPage = mainPageOf(
        "latest" to "Latest Additions",
        "row:Latest in Hollywood" to "Latest in Hollywood",
        "row:Latest in Bollywood" to "Latest in Bollywood",
        "row:Netflix" to "Netflix",
        "row:Prime Video" to "Prime Video",
        "row:JioHotstar" to "JioHotstar",
        "row:Anime" to "Anime",
        "row:K-Drama" to "K-Drama",
        "row:MX Player" to "MX Player"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        DonationManager.checkAndShow()
        refreshDomain()

        if (request.data == "latest") {
            val parsed = fetchJson("browse?page=$page")?.let { text ->
                try {
                    parseJson<BrowseResponse>(text)
                } catch (_: Exception) {
                    null
                }
            } ?: return emptyPage(request.name)
            val cards = parsed.items.orEmpty().mapNotNull(::toCard)
            return newHomePageResponse(request.name, cards, hasNext = parsed.hasMore == true)
        }

        if (page > 1) return emptyPage(request.name)
        val rowName = request.data.removePrefix("row:")
        val home = fetchJson("home")?.let { text ->
            try {
                parseJson<HomeResponse>(text)
            } catch (_: Exception) {
                null
            }
        } ?: return emptyPage(request.name)
        val cards = home.rows.orEmpty()
            .firstOrNull { it.title == rowName }
            ?.items.orEmpty()
            .mapNotNull(::toCard)
        return newHomePageResponse(request.name, cards, hasNext = false)
    }

    private fun emptyPage(name: String): HomePageResponse =
        newHomePageResponse(name, emptyList<SearchResponse>(), hasNext = false)

    private fun toCard(item: Card): SearchResponse? {
        val id = item.id?.takeIf { it.isNotBlank() } ?: return null
        val title = item.title?.takeIf { it.isNotBlank() } ?: return null
        val url = "$mainUrl/title/$id"
        val poster = fixPoster(item.poster)
        return if (item.kind == "series") {
            newTvSeriesSearchResponse(title, url) {
                this.posterUrl = poster
                this.year = item.year
            }
        } else {
            newMovieSearchResponse(title, url) {
                this.posterUrl = poster
                this.year = item.year
            }
        }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        if (query.isBlank()) return emptyList()
        refreshDomain()
        val parsed = fetchJson("search?q=${encode(query)}&page=1")?.let { text ->
            try {
                parseJson<SearchReply>(text)
            } catch (_: Exception) {
                null
            }
        } ?: return emptyList()
        val seen = mutableSetOf<String>()
        return parsed.items.orEmpty()
            .filter { !it.id.isNullOrBlank() && !it.title.isNullOrBlank() }
            .filter { seen.add(it.id!!) }
            .mapNotNull(::toCard)
    }

    private suspend fun fetchTitle(id: String): TitleResponse? {
        val text = fetchJson("t?c=${encode(id)}") ?: return null
        return try {
            parseJson<TitleResponse>(text)
        } catch (_: Exception) {
            null
        }
    }

    override suspend fun load(url: String): LoadResponse? {
        refreshDomain()
        val id = url.substringAfterLast("/").takeIf { it.isNotBlank() } ?: return null
        val detail = fetchTitle(id) ?: return null
        val title = detail.title?.takeIf { it.isNotBlank() } ?: return null
        val groups = detail.groups.orEmpty().filter { !it.k.isNullOrBlank() }
        val poster = fixPoster(detail.meta?.poster)
        val plot = detail.meta?.description ?: detail.plot

        val seasons = groups.mapNotNull { it.season }.distinct().sorted()
        if (seasons.isEmpty()) {
            return newMovieLoadResponse(title, url, TvType.Movie, LinkPayload(id).toJson()) {
                this.posterUrl = poster
                this.year = detail.year
                this.plot = plot
            }
        }

        val episodesBySeason = coroutineScope {
            seasons.map { season ->
                async(Dispatchers.IO) {
                    val seasonGroups = groups.filter { it.season == season }
                    var collected: List<GroupItem> = emptyList()
                    for (group in seasonGroups) {
                        val items = fetchGroup(group.k ?: continue)
                        if (items.isNotEmpty()) {
                            collected = items
                            break
                        }
                    }
                    collected.filter { it.ep != null }.map { season to it }
                }
            }.awaitAll().flatten()
        }
        if (episodesBySeason.isEmpty()) return null

        val built = episodesBySeason.map { (season, item) ->
            newEpisode(LinkPayload(id, season, item.ep).toJson()) {
                this.season = season
                this.episode = item.ep
                this.name = "Episode ${item.ep}"
            }
        }
        return newTvSeriesLoadResponse(title, url, TvType.TvSeries, built) {
            this.posterUrl = poster
            this.year = detail.year
            this.plot = plot
        }
    }

    private suspend fun fetchGroup(k: String): List<GroupItem> {
        val text = fetchJson("g?k=${encode(k)}") ?: return emptyList()
        return try {
            parseJson<GroupResponse>(text).items.orEmpty()
        } catch (_: Exception) {
            emptyList()
        }
    }

    private suspend fun fetchDlOptions(k: String): List<DlOption> {
        val text = dlGate.withPermit {
            fetchJson("dl?k=${encode(k)}")
        } ?: return emptyList()
        return try {
            parseJson<DlResponse>(text).options.orEmpty()
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun variantLabel(head: String?): String {
        if (head.isNullOrBlank()) return ""
        val found = variantRegex.findAll(head).map { it.value.lowercase() }.distinct().toMutableList()
        if ("x265" in found) found.removeAll(listOf("hevc", "h.265", "h265"))
        if ("x264" in found) found.removeAll(listOf("h.264", "h264"))
        return found.joinToString(" ")
    }

    private fun qualityValue(quality: String?): Int = when (quality?.lowercase()) {
        "2160p", "4k" -> Qualities.P2160.value
        "1440p" -> Qualities.P1440.value
        "1080p" -> Qualities.P1080.value
        "720p" -> Qualities.P720.value
        "480p" -> Qualities.P480.value
        "360p" -> Qualities.P360.value
        else -> Qualities.Unknown.value
    }

    private fun goUrl(key: String): String = "$api/hapi/go?k=${encode(key)}&m=d"

    private fun pixelDirect(pageUrl: String): String? {
        val id = pageUrl.substringBefore("?").trimEnd('/').substringAfterLast('/')
        if (id.length !in 5..15) return null
        return "https://pixeldrain.dev/api/file/$id"
    }

    private suspend fun redirectTarget(url: String): String? {
        return try {
            val res = app.get(
                url,
                headers = mapOf("Referer" to "$api/", "Range" to "bytes=0-0"),
                allowRedirects = false,
                timeout = 10L
            )
            res.headers["location"]?.trim()?.takeIf { it.startsWith("http") }
        } catch (_: Exception) {
            null
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val payload = try {
            parseJson<LinkPayload>(data)
        } catch (_: Exception) {
            return false
        }
        if (payload.id.isBlank()) return false

        val detail = fetchTitle(payload.id) ?: return false
        val all = detail.groups.orEmpty().filter { !it.k.isNullOrBlank() }
        val groups = if (payload.season != null) {
            all.filter { it.season == payload.season }.ifEmpty { all }
        } else {
            all
        }
        if (groups.isEmpty()) return false

        val emitted = AtomicBoolean(false)
        coroutineScope {
            groups.map { group ->
                async(Dispatchers.IO) {
                    val items = fetchGroup(group.k ?: return@async)
                    val scoped = if (payload.ep != null) {
                        val exact = items.filter { it.ep == payload.ep }
                        if (exact.isNotEmpty()) exact else items.filter { it.ep == null }
                    } else {
                        items.filter { it.ep == null }.ifEmpty { items.take(1) }
                    }
                    val item = scoped.firstOrNull() ?: return@async
                    val hosts = item.hosts.orEmpty()
                        .distinctBy { it.id }
                        .sortedBy { hostRank(it.id) }
                        .take(3)
                    for (host in hosts) {
                        val key = host.k?.takeIf { it.isNotBlank() } ?: continue
                        for (option in fetchDlOptions(key)) {
                            if (emitOption(group, option, callback)) emitted.set(true)
                        }
                    }
                }
            }.awaitAll()
        }
        return emitted.get()
    }

    private suspend fun emitOption(
        group: Group,
        option: DlOption,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val id = option.id.orEmpty()
        val key = option.ks?.takeIf { it.isNotBlank() }
            ?: option.k?.takeIf { it.isNotBlank() }
            ?: return false
        val server = SERVER_LABELS[id] ?: option.name?.takeIf { it.isNotBlank() } ?: id.ifBlank { "Server" }
        val variant = variantLabel(group.head)
        if (id == "pixel") {
            val target = redirectTarget(goUrl(key)) ?: return false
            val direct = pixelDirect(target) ?: return false
            emit(direct, server, variant, group.quality, group.size, callback)
            return true
        }
        if (option.kind == "page") return false
        emit(goUrl(key), server, variant, group.quality, group.size, callback)
        return true
    }

    private suspend fun emit(
        url: String,
        server: String,
        variant: String,
        quality: String?,
        size: String?,
        callback: (ExtractorLink) -> Unit
    ) {
        val name = listOfNotNull(server, variant.ifBlank { null }, size?.let { "[$it]" })
            .joinToString(" ")
        callback(
            newExtractorLink("HiCine", name, url, ExtractorLinkType.VIDEO) {
                this.quality = qualityValue(quality)
                this.headers = mapOf("Referer" to "$api/")
            }
        )
    }
}

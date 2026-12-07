package com.laddu100.animeinweb

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.lagradost.cloudstream3.DubStatus
import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.ShowStatus
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.addPoster
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.addEpisodes
import com.lagradost.cloudstream3.newAnimeLoadResponse
import com.lagradost.cloudstream3.newAnimeSearchResponse
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newSearchResponseList
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.newTvSeriesSearchResponse
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.raghav.donation.DonationManager
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import java.net.URI
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap

class AnimeInWebProvider : MainAPI() {
    override var mainUrl = "https://animeinweb.com"
    override var name = "AnimeInWeb"
    override var lang = "id"
    override val hasMainPage = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie, TvType.OVA, TvType.TvSeries)

    private data class CachedBody(val text: String, val at: Long, val ttl: Long)

    private val responseCache = ConcurrentHashMap<String, CachedBody>()

    private fun cacheTtl(url: String): Long = when {
        url.contains("/home/data") -> 60_000L
        url.contains("/schedule/data") -> 5 * 60_000L
        url.contains("/explore/movie") -> 60_000L
        url.contains("/movie/detail") -> 5 * 60_000L
        url.contains("/movie/episode") -> 5 * 60_000L
        else -> 30_000L
    }

    private fun cacheGet(url: String): String? {
        if (!AnimeInWebSettings.cacheEnabled()) return null
        val hit = responseCache[url] ?: return null
        if (System.currentTimeMillis() - hit.at > hit.ttl) {
            responseCache.remove(url)
            return null
        }
        return hit.text
    }

    private fun cachePut(url: String, text: String) {
        if (!AnimeInWebSettings.cacheEnabled()) return
        responseCache[url] = CachedBody(text, System.currentTimeMillis(), cacheTtl(url))
        if (responseCache.size > 96) {
            val cutoff = System.currentTimeMillis() - 5 * 60_000L
            responseCache.entries.removeIf { it.value.at < cutoff }
        }
    }

    private fun apiUrl(path: String): String = "$mainUrl/api/proxy/3/2$path"

    private suspend inline fun <reified T : Any> fetchJson(url: String): T {
        cacheGet(url)?.let { return parseJson<T>(it) }

        var headers = AnimeInWebAuth.authHeaders()
        var response = app.get(url, headers = headers, timeout = 20_000L)
        if (response.code == 401) {
            headers = AnimeInWebAuth.retryAfterAuthFailure()
            response = app.get(url, headers = headers, timeout = 20_000L)
        }
        if (response.code == 401) {
            AnimeInWebAuth.clear()
            throw AnimeInWebLoginRequired()
        }
        if (!response.isSuccessful) {
            throw Exception("AnimeInWeb error ${response.code}")
        }
        val text = response.text
        if (text.isBlank()) throw Exception("AnimeInWeb returned an empty response.")
        if (text.contains("\"error\":true") && text.contains("\"data\":null")) {
            if (text.contains("AUTH_REQUIRED") || text.contains("INVALID_ACCESS_TOKEN")) {
                throw AnimeInWebLoginRequired()
            }
            throw Exception("AnimeInWeb returned an error response.")
        }
        cachePut(url, text)
        return parseJson<T>(text)
    }

    private fun tvTypeOf(type: String?): TvType = when (type?.uppercase()) {
        "MOVIE" -> TvType.AnimeMovie
        "OVA", "ONA", "SPECIAL" -> TvType.OVA
        "LIVE ACTION" -> TvType.TvSeries
        else -> TvType.Anime
    }

    private fun showStatusOf(status: String?): ShowStatus? = when (status?.uppercase()) {
        "ONGOING" -> ShowStatus.Ongoing
        "FINISHED" -> ShowStatus.Completed
        else -> null
    }

    private fun qualityValue(label: String?): Int = when {
        label?.contains("1080") == true -> Qualities.P1080.value
        label?.contains("720") == true -> Qualities.P720.value
        label?.contains("480") == true -> Qualities.P480.value
        label?.contains("360") == true -> Qualities.P360.value
        else -> Qualities.Unknown.value
    }

    // the schedule API only answers full Indonesian day names
    private fun todayIndonesianDay(): String {
        val cal = Calendar.getInstance(TimeZone.getTimeZone("Asia/Jakarta"))
        val names = arrayOf("MINGGU", "SENIN", "SELASA", "RABU", "KAMIS", "JUMAT", "SABTU")
        return names[cal.get(Calendar.DAY_OF_WEEK) - 1]
    }

    private fun parseAirDate(value: String?): Long? {
        if (value.isNullOrBlank()) return null
        return runCatching {
            val sdf = SimpleDateFormat("d MMM yyyy", Locale.ENGLISH)
            sdf.timeZone = TimeZone.getTimeZone("Asia/Jakarta")
            sdf.parse(value.trim())?.time
        }.getOrNull()
    }

    private suspend fun MovieItem.toSearchResponse(): SearchResponse {
        val url = "$mainUrl/anime/$id"
        val poster = AnimeInWebPosters.forTitle(title, image_poster)
        val type = tvTypeOf(this.type)
        val titleValue = title?.takeIf { it.isNotBlank() } ?: "Unknown"
        return when (type) {
            TvType.TvSeries -> newTvSeriesSearchResponse(titleValue, url, TvType.TvSeries) {
                addPoster(poster)
            }
            else -> newAnimeSearchResponse(titleValue, url, type) {
                addPoster(poster)
            }
        }
    }

    // the explore API has no newest-first sort, so Terbaru reads the home/data new list
    override val mainPage = mainPageOf(
        "home:new" to "Terbaru",
        "views" to "Populer",
        "schedule" to "Jadwal Hari Ini",
        "home:hot" to "Hot",
        "home:waiting" to "Akan Tayang",
        "home:random" to "Acak"
    )

    override suspend fun getMainPage(
        page: Int,
        request: com.lagradost.cloudstream3.MainPageRequest
    ): com.lagradost.cloudstream3.HomePageResponse {
        DonationManager.checkAndShow()
        mainUrl = FirebaseDomainHelper.getDomain("animeinweb") ?: mainUrl
        return when {
            request.data == "views" -> explorePage(page, request)
            request.data == "schedule" -> {
                // page 1 only, higher pages are row expansions
                if (page > 1) return newHomePageResponse(request, emptyList(), false)
                val day = todayIndonesianDay()
                val items = coroutineScope {
                    fetchJson<ScheduleEnvelope>("${apiUrl("/schedule/data")}?day=$day")
                        .data.movie.map { async { it.toSearchResponse() } }.awaitAll()
                }
                newHomePageResponse(request, items, false)
            }
            request.data.startsWith("home:") -> {
                if (page > 1) return newHomePageResponse(request, emptyList(), false)
                val key = request.data.removePrefix("home:")
                val data = fetchJson<HomeEnvelope>(
                    "${apiUrl("/home/data")}?day=${todayIndonesianDay()}&limit=16"
                ).data
                val list = when (key) {
                    "new" -> data.new
                    "hot" -> data.hot
                    "waiting" -> data.waiting
                    "random" -> data.random
                    else -> emptyList()
                }
                val items = coroutineScope {
                    list.map { async { it.toSearchResponse() } }.awaitAll()
                }
                newHomePageResponse(request, items, false)
            }
            else -> explorePage(page, request)
        }
    }

    // the explore API pages start at 0 while cloudstream pages start at 1
    private suspend fun explorePage(
        page: Int,
        request: com.lagradost.cloudstream3.MainPageRequest
    ): com.lagradost.cloudstream3.HomePageResponse {
        val res = fetchJson<ExploreEnvelope>(
            "${apiUrl("/explore/movie")}?page=${page - 1}&sort=views&keyword="
        )
        val items = coroutineScope {
            res.data.movie.map { async { it.toSearchResponse() } }.awaitAll()
        }
        return newHomePageResponse(request, items, items.size >= EXPLORE_PAGE_SIZE)
    }

    override suspend fun search(query: String, page: Int): com.lagradost.cloudstream3.SearchResponseList? {
        if (query.isBlank()) return newSearchResponseList(emptyList(), false)
        mainUrl = FirebaseDomainHelper.getDomain("animeinweb") ?: mainUrl
        val encoded = URLEncoder.encode(query, "UTF-8")
        // cloudstream search pages start at 1, the API at 0
        val res = fetchJson<ExploreEnvelope>(
            "${apiUrl("/explore/movie")}?page=${page - 1}&sort=&keyword=$encoded"
        )
        val items = coroutineScope {
            res.data.movie.map { async { it.toSearchResponse() } }.awaitAll()
        }
        return newSearchResponseList(items, items.size >= EXPLORE_PAGE_SIZE)
    }

    override suspend fun load(url: String): LoadResponse? {
        mainUrl = FirebaseDomainHelper.getDomain("animeinweb") ?: mainUrl
        val id = url.substringAfterLast("/").takeIf { it.isNotBlank() } ?: return null
        val detail = fetchJson<DetailEnvelope>("${apiUrl("/movie/detail")}/$id").data
        val movie = detail.movie
        val title = movie.title?.takeIf { it.isNotBlank() } ?: return null
        val tvType = tvTypeOf(movie.type)

        val episodes = fetchEpisodePages(id)
            .reversed()
            .distinctBy { it.id }
            .mapIndexed { idx, ep ->
                newEpisode(ep.id) {
                    this.name = ep.title?.takeIf { it.isNotBlank() } ?: "Episode ${ep.index ?: (idx + 1)}"
                    this.episode = ep.index?.toIntOrNull() ?: (idx + 1)
                    this.date = parseAirDate(ep.key_time)
                }
            }

        return if (tvType == TvType.TvSeries) {
            newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
                this.plot = movie.synopsis
                this.tags = movie.genre?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() }
                this.year = movie.year?.toIntOrNull()
                this.showStatus = showStatusOf(movie.status)
                addPoster(AnimeInWebPosters.forTitle(movie.title, movie.image_poster))
            }
        } else {
            newAnimeLoadResponse(title, url, tvType) {
                this.plot = movie.synopsis
                this.tags = movie.genre?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() }
                this.year = movie.year?.toIntOrNull()
                this.showStatus = showStatusOf(movie.status)
                this.synonyms = movie.synonyms?.split(";")?.map { it.trim() }?.filter { it.isNotEmpty() }
                addPoster(AnimeInWebPosters.forTitle(movie.title, movie.image_poster))
                addEpisodes(DubStatus.Subbed, episodes)
            }
        }
    }

    // the API serves 30 episodes per page, so full lists need parallel batches
    private suspend fun fetchEpisodePages(id: String): List<EpisodeItem> {
        val first = episodePage(id, 0)
        if (first.size < EPISODES_PER_PAGE) return first
        val all = mutableListOf<EpisodeItem>()
        all.addAll(first)
        if (!AnimeInWebSettings.parallelEpisodes()) {
            var page = 1
            while (page <= MAX_EPISODE_PAGES) {
                val batch = runCatching { episodePage(id, page) }.getOrDefault(emptyList())
                all.addAll(batch)
                if (batch.size < EPISODES_PER_PAGE) break
                page++
            }
            return all
        }
        coroutineScope {
            var start = 1
            while (start <= MAX_EPISODE_PAGES) {
                val range = start until start + PAGE_BATCH
                val pages = range.map { p ->
                    async {
                        runCatching { episodePage(id, p) }.getOrDefault(emptyList())
                    }
                }.awaitAll()
                pages.forEach { all.addAll(it) }
                if (pages.any { it.size < EPISODES_PER_PAGE }) break
                start += PAGE_BATCH
            }
        }
        return all
    }

    private suspend fun episodePage(id: String, page: Int): List<EpisodeItem> {
        val res = fetchJson<EpisodeListEnvelope>("${apiUrl("/movie/episode")}/$id?page=$page")
        return res.data.episode
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        if (data.isBlank()) return false
        // some app builds hand back the episode url instead of the raw id
        val epId = data.trimEnd('/').substringAfterLast('/').takeIf { it.isNotBlank() } ?: return false
        val stream = fetchJson<StreamEnvelope>("${apiUrl("/episode/streamnew")}/$epId").data
        var found = false

        val direct = stream.server.filter { it.type == "direct" && !it.link.isNullOrBlank() }
        val ordered = if (AnimeInWebSettings.bestQualityFirst()) {
            direct.sortedByDescending { qualityValue(it.quality) }
        } else {
            direct
        }
        for (server in ordered) {
            val link = server.link ?: continue
            val label = server.name?.takeIf { it.isNotBlank() } ?: "RAPSODI"
            callback.invoke(
                newExtractorLink(
                    source = name,
                    name = label,
                    url = link,
                    type = ExtractorLinkType.VIDEO
                ) {
                    this.quality = qualityValue(server.quality)
                    this.referer = "$mainUrl/"
                }
            )
            found = true
        }

        if (AnimeInWebSettings.showAllServers()) {
            for (server in stream.server) {
                if (server.type == "direct") continue
                val link = server.link?.takeIf { it.isNotBlank() } ?: continue
                // the site's player only streams direct servers, the rest are legacy
                val host = runCatching { URI(link).host ?: "" }.getOrDefault("")
                if (host == "www.blogger.com" || host == "gdplayer.to") {
                    try {
                        if (loadExtractor(link, "$mainUrl/", subtitleCallback, callback)) found = true
                    } catch (e: Exception) {
                        android.util.Log.d("AnimeInWeb", "embed extraction failed: ${e.message}")
                    }
                }
            }
        }

        return found
    }

    companion object {
        private const val EXPLORE_PAGE_SIZE = 60
        private const val EPISODES_PER_PAGE = 30
        private const val PAGE_BATCH = 6
        private const val MAX_EPISODE_PAGES = 60

        @JsonIgnoreProperties(ignoreUnknown = true)
        data class MovieItem(
            val id: String = "",
            val title: String? = null,
            val synopsis: String? = null,
            val synonyms: String? = null,
            val image_poster: String? = null,
            val image_cover: String? = null,
            val type: String? = null,
            val year: String? = null,
            val day: String? = null,
            val status: String? = null,
            val studio: String? = null,
            val aired_start: String? = null,
            val genre: String? = null
        )

        @JsonIgnoreProperties(ignoreUnknown = true)
        data class EpisodeItem(
            val id: String = "",
            val index: String? = null,
            val title: String? = null,
            val id_movie: String? = null,
            val key_time: String? = null,
            val image: String? = null
        )

        @JsonIgnoreProperties(ignoreUnknown = true)
        data class ServerItem(
            val id: String = "",
            val link: String? = null,
            val quality: String? = null,
            val key_file_size: String? = null,
            val name: String? = null,
            val type: String? = null,
            val domain: String? = null,
            val username: String? = null,
            val server_id: String? = null
        )

        @JsonIgnoreProperties(ignoreUnknown = true)
        data class HomeData(
            val hot: List<MovieItem> = emptyList(),
            val new: List<MovieItem> = emptyList(),
            val popular: List<MovieItem> = emptyList(),
            val waiting: List<MovieItem> = emptyList(),
            val random: List<MovieItem> = emptyList(),
            val today: List<MovieItem> = emptyList()
        )

        @JsonIgnoreProperties(ignoreUnknown = true)
        data class HomeEnvelope(val data: HomeData = HomeData())

        @JsonIgnoreProperties(ignoreUnknown = true)
        data class ExploreData(val movie: List<MovieItem> = emptyList())

        @JsonIgnoreProperties(ignoreUnknown = true)
        data class ExploreEnvelope(val data: ExploreData = ExploreData())

        @JsonIgnoreProperties(ignoreUnknown = true)
        data class ScheduleData(val movie: List<MovieItem> = emptyList())

        @JsonIgnoreProperties(ignoreUnknown = true)
        data class ScheduleEnvelope(val data: ScheduleData = ScheduleData())

        @JsonIgnoreProperties(ignoreUnknown = true)
        data class DetailData(val movie: MovieItem = MovieItem(), val episode: EpisodeItem? = null)

        @JsonIgnoreProperties(ignoreUnknown = true)
        data class DetailEnvelope(val data: DetailData = DetailData())

        @JsonIgnoreProperties(ignoreUnknown = true)
        data class EpisodeListData(val episode: List<EpisodeItem> = emptyList())

        @JsonIgnoreProperties(ignoreUnknown = true)
        data class EpisodeListEnvelope(val data: EpisodeListData = EpisodeListData())

        @JsonIgnoreProperties(ignoreUnknown = true)
        data class StreamData(
            val episode: EpisodeItem? = null,
            val episode_next: EpisodeItem? = null,
            val server: List<ServerItem> = emptyList()
        )

        @JsonIgnoreProperties(ignoreUnknown = true)
        data class StreamEnvelope(val data: StreamData = StreamData())
    }
}

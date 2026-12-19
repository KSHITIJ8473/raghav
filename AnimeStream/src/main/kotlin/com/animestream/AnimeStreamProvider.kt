package com.animestream

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.lagradost.api.Log
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import com.raghav.donation.DonationManager
import java.net.URLEncoder

private const val TAG = "AnimeStream"

private const val UA =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/159.0.0.0 Safari/537.36"

class AnimeStreamProvider : MainAPI() {
    override var mainUrl = "https://anime.uniquestream.net"
    override var name = "AnimeStream"
    override var lang = "en"
    override val hasMainPage = true
    override val hasQuickSearch = false
    override val supportedTypes = setOf(
        TvType.Anime, TvType.AnimeMovie, TvType.Movie, TvType.TvSeries
    )

    override val mainPage = mainPageOf(
        "$mainUrl/api/v1/videos/new?limit=20" to "New Releases",
        "$mainUrl/api/v1/videos/popular?limit=20" to "Popular",
        "$mainUrl/api/v1/videos/trending?days=7&limit=20" to "Trending",
        "$mainUrl/api/v1/videos/highest-rated?limit=20" to "Highest Rated",
        "$mainUrl/api/v1/videos/movies?limit=20&sort=popular" to "Movies",
        "$mainUrl/api/v1/videos/hidden-gems?limit=20" to "Hidden Gems",
        "$mainUrl/api/v1/videos/upcoming?days_ahead=7&limit=20" to "Upcoming"
    )

    private val apiHeaders get() = mapOf(
        "User-Agent" to UA,
        "Accept" to "application/json, text/plain, */*",
        "Referer" to "$mainUrl/",
        "Origin" to mainUrl
    )

    private val mediaHeaders get() = mapOf(
        "User-Agent" to UA,
        "Accept" to "*/*",
        "Referer" to "$mainUrl/"
    )

    private suspend fun refreshDomain() {
        FirebaseDomainHelper.getDomain("animestream")?.takeIf { it.contains("uniquestream") }?.let {
            mainUrl = it.trimEnd('/')
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        DonationManager.checkAndShow()
        refreshDomain()
        val separator = if (request.data.contains("?")) "&" else "?"
        val root = getAny("${request.data}${separator}page=$page") ?: return newHomePageResponse(request.name, emptyList())
        val array = when {
            root.isJsonArray -> root.asJsonArray
            root.isJsonObject -> root.asJsonObject.getAsJsonArray("data")
            else -> null
        }
        val items = array?.mapNotNull { it.toSearchResult() } ?: emptyList()
        return newHomePageResponse(request.name, items, hasNext = items.isNotEmpty())
    }

    override suspend fun search(query: String): List<SearchResponse> {
        refreshDomain()
        val root = getJson("$mainUrl/api/v1/search?query=${URLEncoder.encode(query, "UTF-8")}")
            ?: return emptyList()
        val series = root.getAsJsonArray("series")?.mapNotNull { it.toSearchResult("series") } ?: emptyList()
        val movies = root.getAsJsonArray("movies")?.mapNotNull { it.toSearchResult("movie") } ?: emptyList()
        return series + movies
    }

    private fun JsonElement.toSearchResult(fallbackKind: String? = null): SearchResponse? {
        val item = takeIf { it.isJsonObject }?.asJsonObject ?: return null
        val id = item.str("content_id") ?: item.intOrNull("id")?.toString() ?: return null
        val title = item.str("title")?.trim()?.takeIf { it.isNotBlank() } ?: return null
        val kind = item.str("type")?.let { if (it == "movie") "movie" else "series" } ?: fallbackKind ?: "series"
        val tvType = if (kind == "movie") TvType.AnimeMovie else TvType.Anime
        return newAnimeSearchResponse(title, "$mainUrl/$kind/$id", tvType) {
            this.posterUrl = item.str("image")
            this.year = item.str("year")?.take(4)?.toIntOrNull() ?: item.intOrNull("year")
        }
    }

    override suspend fun load(url: String): LoadResponse? {
        refreshDomain()
        val match = Regex("""/(series|movie)/([A-Za-z0-9_]+)""").find(url) ?: return null
        val kind = match.groupValues[1]
        val id = match.groupValues[2]
        return if (kind == "movie") loadMovie(id, url) else loadSeries(id, url)
    }

    private suspend fun loadMovie(id: String, url: String): LoadResponse? {
        val root = getJson("$mainUrl/api/v1/movie/$id") ?: return null
        val title = root.str("title") ?: return null
        return newMovieLoadResponse(title, url, TvType.AnimeMovie, "as|movie|$id") {
            this.posterUrl = root.poster()
            this.plot = root.str("description")
            this.year = root.intOrNull("year") ?: root.str("year")?.take(4)?.toIntOrNull()
            this.tags = root.genreList()
            this.score = root.doubleOrNull("rating_avg")?.let { Score.from10(it) }
            this.duration = root.intOrNull("duration_ms")?.let { it / 60000 }
        }
    }

    private suspend fun loadSeries(id: String, url: String): LoadResponse? {
        val root = getJson("$mainUrl/api/v1/series/$id") ?: return null
        val title = root.str("title") ?: return null
        val episodes = mutableListOf<Episode>()
        root.getAsJsonArray("seasons")?.forEach { element ->
            val season = element.takeIf { it.isJsonObject }?.asJsonObject ?: return@forEach
            val seasonId = season.str("content_id") ?: return@forEach
            val seasonNumber = season.intOrNull("season_number") ?: 0
            episodes.addAll(fetchSeasonEpisodes(seasonId, seasonNumber))
        }
        if (episodes.isEmpty()) return null
        return newTvSeriesLoadResponse(title, url, TvType.Anime, episodes) {
            this.posterUrl = root.poster()
            this.plot = root.str("description")
            this.tags = root.genreList()
            this.score = root.doubleOrNull("rating_avg")?.let { Score.from10(it) }
        }
    }

    private suspend fun fetchSeasonEpisodes(seasonId: String, seasonNumber: Int): List<Episode> {
        val episodes = mutableListOf<Episode>()
        var page = 1
        while (page <= 200) {
            val array = getJsonArray("$mainUrl/api/v1/season/$seasonId/episodes?page=$page&limit=20&order_by=asc")
                ?: break
            if (array.size() == 0) break
            array.forEach { element ->
                val ep = element.takeIf { it.isJsonObject }?.asJsonObject ?: return@forEach
                val contentId = ep.str("content_id") ?: return@forEach
                val number = ep.str("episode")?.toIntOrNull()
                    ?: ep.doubleOrNull("episode_number")?.toInt() ?: return@forEach
                episodes.add(newEpisode("as|episode|$contentId") {
                    this.season = seasonNumber
                    this.episode = number
                    this.name = ep.str("title")
                    this.posterUrl = ep.str("image")
                    this.runTime = ep.intOrNull("duration_ms")?.let { it / 60000 }
                })
            }
            if (array.size() < 20) break
            page++
        }
        return episodes
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val parts = data.substringAfter("as|").split("|")
        val kind = parts.getOrNull(0) ?: return false
        val id = parts.getOrNull(1) ?: return false
        val path = if (kind == "movie") "/api/v1/movie/$id/media/dash/ja-JP" else "/api/v1/episode/$id/media/dash/ja-JP"
        val media = getJson(mainUrl + path) ?: return false
        val mediaId = media.str("media_id") ?: return false

        val seenSubtitles = mutableSetOf<String>()
        var emitted = 0

        suspend fun emitVersion(version: JsonObject?, isOriginal: Boolean) {
            if (version == null) return
            val locale = version.str("locale") ?: "en-US"
            AnimeStreamSources.register(listOf(locale))
            if (!AnimeStreamSources.isEnabled(locale)) return
            val playlist = version.str("playlist")
            if (playlist != null) {
                val master = runCatching { app.get(playlist, headers = mediaHeaders).text }.getOrNull()
                val suffix = if (isOriginal) "Sub" else "Dub"
                val label = "${AnimeStreamSources.displayName(locale)} $suffix"
                callback.invoke(
                    newExtractorLink("AnimeStream", label, StreamKeyFixer.fix(playlist, mediaId), type = ExtractorLinkType.M3U8) {
                        this.referer = "$mainUrl/"
                        this.headers = mediaHeaders
                        this.quality = master?.let { maxHeight(it) } ?: Qualities.Unknown.value
                    }
                )
                emitted++
            }
            version.get("subtitles")?.takeIf { it.isJsonArray }?.asJsonArray?.forEach { element ->
                val track = element.takeIf { it.isJsonObject }?.asJsonObject ?: return@forEach
                val language = track.str("language") ?: return@forEach
                val url = track.str("url") ?: return@forEach
                if (!seenSubtitles.add(language)) return@forEach
                subtitleCallback.invoke(
                    newSubtitleFile(AnimeStreamSources.displayName(language), url) {
                        this.lang = language
                        this.headers = mediaHeaders
                    }
                )
            }
            version.get("hard_subs")?.takeIf { it.isJsonArray }?.asJsonArray?.forEach { element ->
                val hard = element.takeIf { it.isJsonObject }?.asJsonObject ?: return@forEach
                val hardLocale = hard.str("locale") ?: return@forEach
                if (!AnimeStreamSources.isEnabled(hardLocale)) return@forEach
                val hardPlaylist = hard.str("playlist") ?: return@forEach
                callback.invoke(
                    newExtractorLink("AnimeStream", "${AnimeStreamSources.displayName(hardLocale)} Hardsub", StreamKeyFixer.fix(hardPlaylist, mediaId), type = ExtractorLinkType.M3U8) {
                        this.referer = "$mainUrl/"
                        this.headers = mediaHeaders
                    }
                )
                emitted++
            }
        }

        emitVersion(media.get("hls")?.takeIf { it.isJsonObject }?.asJsonObject, isOriginal = true)
        media.get("versions")?.takeIf { it.isJsonObject }?.asJsonObject
            ?.get("hls")?.takeIf { it.isJsonArray }?.asJsonArray?.forEach { element ->
                val version = element.takeIf { it.isJsonObject }?.asJsonObject ?: return@forEach
                emitVersion(version, isOriginal = version.bool("original"))
            }

        Log.d(TAG, "links=$emitted subtitles=${seenSubtitles.size}")
        return emitted > 0
    }

    private fun maxHeight(master: String): Int =
        Regex("""RESOLUTION=\d+x(\d+)""").findAll(master)
            .mapNotNull { it.groupValues[1].toIntOrNull() }
            .maxOrNull() ?: Qualities.Unknown.value

    private suspend fun getAny(url: String): JsonElement? = runCatching {
        JsonParser.parseString(app.get(url, headers = apiHeaders).text)
    }.getOrNull()

    private suspend fun getJson(url: String): JsonObject? =
        getAny(url)?.takeIf { it.isJsonObject }?.asJsonObject

    private suspend fun getJsonArray(url: String): JsonArray? =
        getAny(url)?.takeIf { it.isJsonArray }?.asJsonArray

    private fun JsonObject.str(key: String): String? =
        get(key)?.takeIf { !it.isJsonNull && it.isJsonPrimitive }?.asString?.ifBlank { null }

    private fun JsonObject.intOrNull(key: String): Int? =
        get(key)?.takeIf { !it.isJsonNull && it.isJsonPrimitive }?.let {
            runCatching { it.asInt }.getOrNull()
        }

    private fun JsonObject.doubleOrNull(key: String): Double? =
        get(key)?.takeIf { !it.isJsonNull && it.isJsonPrimitive }?.let {
            runCatching { it.asDouble }.getOrNull()
        }

    private fun JsonObject.bool(key: String): Boolean =
        get(key)?.takeIf { !it.isJsonNull && it.isJsonPrimitive }?.asBoolean ?: false

    private fun JsonObject.poster(): String? =
        getAsJsonArray("images")?.mapNotNull { element ->
            val image = element.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
            image.str("url")?.takeIf { image.str("type") == "poster_tall" }
        }?.firstOrNull()
            ?: getAsJsonArray("images")?.mapNotNull { element ->
                element.takeIf { it.isJsonObject }?.asJsonObject?.str("url")
            }?.firstOrNull()

    private fun JsonObject.genreList(): List<String> =
        getAsJsonArray("genre")?.mapNotNull { element ->
            element.takeIf { !it.isJsonNull && it.isJsonPrimitive }?.asString?.ifBlank { null }
        } ?: emptyList()
}

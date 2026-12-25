package com.cno

import com.lagradost.api.Log
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.LoadResponse.Companion.addActors
import com.lagradost.cloudstream3.LoadResponse.Companion.addTrailer
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import java.util.Locale
import com.raghav.donation.DonationManager
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope

private const val TAG = "Cno"

class CnoProvider : MainAPI() {
    override var mainUrl = CnoApi.baseUrl
    override var name = "Cno"
    override var lang = "en"
    override val hasMainPage = true
    override val hasDownloadSupport = true
    override val instantLinkLoading = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Anime, TvType.AnimeMovie)

    override val mainPage = mainPageOf(
        "shelf|hero" to "Trending Now",
        "shelf|top10-movies" to "Top 10 Movies Today",
        "shelf|top10-shows" to "Top 10 Shows Today",
        "shelf|most-liked" to "Most Liked",
        "shelf|now" to "New in Theaters",
        "shelf|popular-shows" to "Popular Shows",
        "shelf|scifi" to "Sci-Fi & Fantasy",
        "shelf|acclaimed" to "Critically Acclaimed",
        "shelf|soon" to "Coming Soon",
        "shelf|comedy-tv" to "Comedy Series",
        "shelf|crime-tv" to "Crime Series",
        "shelf|animation" to "Animation",
        "shelf|docs" to "Documentaries",
        "shelf|hits" to "Box Office Hits",
        "shelf|classics" to "Timeless Classics"
    )

    private fun qualityFromBucket(bucket: Int): Int = when (bucket) {
        2160 -> Qualities.P2160.value
        1440 -> Qualities.P1440.value
        1080 -> Qualities.P1080.value
        720 -> Qualities.P720.value
        480 -> Qualities.P480.value
        360 -> Qualities.P360.value
        else -> Qualities.Unknown.value
    }

    private fun qualityFromHeight(height: Int): Int =
        qualityFromBucket(CnoParse.qualityBucketFromHeight(height))

    private fun payloadParts(raw: String): List<String> = CnoParse.payloadParts(raw)

    private fun CnoTitle.toSearch(): SearchResponse? {
        if (playable == false) return null
        val kind = type?.takeIf { it == "movie" || it == "tv" } ?: return null
        val titleId = id ?: return null
        val titleText = title?.takeIf { it.isNotBlank() } ?: return null
        val animated = genres.orEmpty().any { it.equals("Animation", true) }
        val tvType = when {
            kind == "tv" && animated -> TvType.Anime
            kind == "tv" -> TvType.TvSeries
            animated -> TvType.AnimeMovie
            else -> TvType.Movie
        }
        return newAnimeSearchResponse(titleText, "cno|$kind|$titleId", tvType) {
            this.posterUrl = CnoApi.tmdbImage(poster)
            this.year = year ?: date?.take(4)?.toIntOrNull()
            this.score = rating?.let { Score.from10(it) }
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse? {
        DonationManager.checkAndShow()
        CnoApi.refreshDomain()
        mainUrl = CnoApi.baseUrl
        if (page > 1) return null
        val shelfId = request.data.substringAfter("shelf|")
        val home = CnoApi.home() ?: return null
        val titles = if (shelfId == "hero") {
            home.hero.orEmpty()
        } else {
            home.shelves?.firstOrNull { it.id == shelfId }?.items.orEmpty()
        }
        val items = titles.mapNotNull { it.toSearch() }
        if (items.isEmpty()) return null
        return newHomePageResponse(request.name, items, hasNext = false)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        CnoApi.refreshDomain()
        mainUrl = CnoApi.baseUrl
        if (query.isBlank()) return emptyList()
        val results = CnoApi.search(query, 1)?.results.orEmpty()
        return results.filter { it.playable != false }.mapNotNull { it.toSearch() }
    }

    override suspend fun load(url: String): LoadResponse? {
        CnoApi.refreshDomain()
        mainUrl = CnoApi.baseUrl
        val parts = payloadParts(url)
        if (parts.size < 3 || parts[0] != "cno") return null
        val kind = parts[1]
        val id = parts[2].toIntOrNull() ?: return null
        val detail = CnoApi.detail(kind, id) ?: return null
        val title = detail.title?.takeIf { it.isNotBlank() } ?: return null
        val poster = CnoApi.tmdbImage(detail.poster)
        val backdrop = CnoApi.tmdbImage(detail.backdrop, "original")
        val genres = detail.genres.orEmpty()
        val animated = genres.any { it.equals("Animation", true) }

        if (kind == "movie") {
            val response = newMovieLoadResponse(
                title, url,
                if (animated) TvType.AnimeMovie else TvType.Movie,
                "cno|movie|$id"
            ) {
                this.posterUrl = poster
                this.backgroundPosterUrl = backdrop
                this.plot = detail.overview
                this.year = detail.year ?: detail.date?.take(4)?.toIntOrNull()
                this.duration = detail.runtime?.takeIf { it > 0 }
                this.tags = genres
                this.score = detail.rating?.let { Score.from10(it) }
            }
            addActors(detail, response)
            addTrailerIfAny(detail, response)
            return response
        }

        val episodes = mutableListOf<Episode>()
        var seasons = detail.seasonList.orEmpty()
            .filter { (it.number ?: 0) > 0 && (it.episodes ?: 0) > 0 && it.playable != false }
        if (seasons.isEmpty() && (detail.episodeCount ?: 0) > 0) {
            seasons = listOf(CnoSeasonRef(number = 1, episodes = detail.episodeCount, playable = true))
        }
        for (seasonRef in seasons) {
            val seasonNo = seasonRef.number ?: continue
            val season = CnoApi.season(id, seasonNo)
            val list = season?.episodes.orEmpty()
                .filter { it.playable != false }
                .mapNotNull { ep ->
                    val number = ep.episode ?: return@mapNotNull null
                    newEpisode("cno|tv|$id|$seasonNo|$number") {
                        this.season = seasonNo
                        this.episode = number
                        this.name = ep.title?.takeIf { it.isNotBlank() }
                        this.posterUrl = CnoApi.tmdbImage(ep.still, "w300")
                        this.description = ep.overview?.takeIf { it.isNotBlank() }
                        this.runTime = ep.runtime?.takeIf { it > 0 }
                    }
                }
            if (list.isNotEmpty()) {
                episodes.addAll(list)
            } else {
                for (number in 1..(seasonRef.episodes ?: 0)) {
                    episodes.add(newEpisode("cno|tv|$id|$seasonNo|$number") {
                        this.season = seasonNo
                        this.episode = number
                    })
                }
            }
        }
        if (episodes.isEmpty()) return null
        return newTvSeriesLoadResponse(
            title, url,
            if (animated) TvType.Anime else TvType.TvSeries,
            episodes
        ) {
            this.posterUrl = poster
            this.backgroundPosterUrl = backdrop
            this.plot = detail.overview
            this.year = detail.year ?: detail.date?.take(4)?.toIntOrNull()
            this.tags = genres
            this.score = detail.rating?.let { Score.from10(it) }
            this.showStatus = when (detail.status) {
                "Returning Series" -> ShowStatus.Ongoing
                "Ended", "Canceled" -> ShowStatus.Completed
                else -> null
            }
        }
    }

    private fun addActors(detail: CnoDetail, response: LoadResponse) {
        val actors = detail.cast.orEmpty()
            .mapNotNull { person ->
                val actorName = person.name?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                Actor(actorName, CnoApi.tmdbImage(person.photo, "w185") ?: "") to (person.role ?: "")
            }
        if (actors.isNotEmpty()) {
            try {
                response.addActors(actors)
            } catch (e: Exception) {
                Log.d(TAG, "actors: ${e.message}")
            }
        }
    }

    private suspend fun addTrailerIfAny(detail: CnoDetail, response: LoadResponse) {
        val trailer = detail.trailer ?: return
        val key = trailer.key?.takeIf { it.isNotBlank() } ?: return
        if (!trailer.site.isNullOrBlank() && !trailer.site.equals("YouTube", true)) return
        try {
            response.addTrailer("https://www.youtube.com/watch?v=$key")
        } catch (e: Exception) {
            Log.d(TAG, "trailer: ${e.message}")
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        CnoApi.refreshDomain()
        mainUrl = CnoApi.baseUrl
        val parts = payloadParts(data)
        if (parts.size < 3 || parts[0] != "cno") return false
        val kind = parts[1]
        val id = parts[2].toIntOrNull() ?: return false
        val season = parts.getOrNull(3)?.toIntOrNull()
        val episode = parts.getOrNull(4)?.toIntOrNull()
        if (kind == "tv" && (season == null || episode == null)) return false

        val sources = CnoApi.detail(kind, id)?.sources
        if (!sources.isNullOrEmpty() && sources.none { it.kind == "hls" && it.own == true }) {
            return false
        }

        var emitted = false
        val streamHeaders = mapOf(
            "User-Agent" to CNO_UA,
            "Accept" to "*/*",
            "Referer" to "${CnoApi.baseUrl}/"
        )

        val variants = CnoApi.masterVariants(kind, id, season, episode)
        if (variants.isNotEmpty()) {
            for ((height, uri) in variants.sortedByDescending { it.first }) {
                callback.invoke(
                    newExtractorLink(
                        source = name,
                        name = "CNO Original \u2022 Server 21 \u00b7 ${height}p",
                        url = uri,
                        type = ExtractorLinkType.M3U8
                    ) {
                        this.referer = "${CnoApi.baseUrl}/"
                        this.headers = streamHeaders
                        this.quality = qualityFromHeight(height)
                    }
                )
                emitted = true
            }
        } else {
            callback.invoke(
                newExtractorLink(
                    source = name,
                    name = "CNO Original \u2022 Server 21",
                    url = CnoApi.gatedMasterUrl(kind, id, season, episode),
                    type = ExtractorLinkType.M3U8
                ) {
                    this.referer = "${CnoApi.baseUrl}/"
                    this.headers = streamHeaders
                    this.quality = Qualities.Unknown.value
                }
            )
            emitted = true
        }

        val subs = coroutineScope {
            async { CnoApi.subtitles(kind, id, season, episode) }
        }.await()
        val seenSubs = mutableSetOf<String>()
        for (sub in subs) {
            val fileId = sub.id?.takeIf { it.isNotBlank() } ?: continue
            val langKey = "${sub.lang}|${sub.hi == true}|${sub.forced == true}"
            if (!seenSubs.add(langKey)) continue
            val labelBase = sub.label?.takeIf { it.isNotBlank() }
                ?: sub.lang?.takeIf { it.isNotBlank() }
                ?: "Subtitle"
            var label = labelBase
            if (sub.hi == true) label += " SDH"
            if (sub.forced == true) label += " forced"
            val url = CnoApi.subtitleUrl(kind, id, season, episode, fileId)
            subtitleCallback.invoke(
                newSubtitleFile(label, url) {
                    this.headers = streamHeaders
                    val tag = CnoParse.subtitleLangTag(sub.lang)
                    if (tag != null) {
                        Locale.forLanguageTag(tag).language.takeIf { it.isNotBlank() }?.let { this.lang = it }
                    }
                }
            )
        }

        return emitted
    }
}

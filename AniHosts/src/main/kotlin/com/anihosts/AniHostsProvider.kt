package com.anihosts

import com.lagradost.api.Log
import com.lagradost.cloudstream3.DubStatus
import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.ErrorLoadingException
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.LoadResponse.Companion.addAniListId
import com.lagradost.cloudstream3.LoadResponse.Companion.addMalId
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageData
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.Score
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.ShowStatus
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.addEpisodes
import com.lagradost.cloudstream3.newAnimeLoadResponse
import com.lagradost.cloudstream3.newAnimeSearchResponse
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.raghav.donation.DonationManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import org.json.JSONArray
import org.json.JSONObject
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

class AniHostsProvider : MainAPI() {

    override var mainUrl = AniHostsApi.SITE
    override var name = "AniHosts"
    override var lang = "en"
    override val hasMainPage = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie, TvType.OVA)

    override val mainPage = listOf(
        MainPageData("Latest Releases", "latest"),
        MainPageData("Trending", "trending"),
        MainPageData("Popular", "popular"),
        MainPageData("Movies", "movies"),
        MainPageData("Top Rated", "score"),
    )

    private fun tvTypeOf(format: String): TvType = when (format.uppercase()) {
        "MOVIE" -> TvType.AnimeMovie
        "OVA", "ONA", "SPECIAL", "TV_SHORT" -> TvType.OVA
        else -> TvType.Anime
    }

    private fun itemToSearch(item: JSONObject): SearchResponse? {
        val mal = item.optJSONObject("externalIds")?.optText("mal")?.takeIf { it.isNotBlank() }
            ?: item.optText("id").takeIf { it.isNotBlank() }
            ?: return null

        val title = item.optText("titleEnglish")
            .ifBlank { item.optText("title") }
            .ifBlank { item.optText("titleNative") }
            .ifBlank { item.optText("japaneseTitle") }
            .takeIf { it.isNotBlank() } ?: return null

        val rawSlug = item.optText("slug").trim()
        if (rawSlug.isBlank()) return null
        val fullSlug = if (rawSlug.endsWith("-$mal")) rawSlug else "$rawSlug-$mal"

        val images = item.optJSONObject("images")
        val poster = images?.optText("poster").orEmpty()
            .ifBlank { images?.optText("cover").orEmpty() }
            .ifBlank { images?.optText("banner").orEmpty() }
            .ifBlank { item.optText("poster") }
            .ifBlank { item.optText("image") }
            .ifBlank { item.optText("bannerImage") }
            .takeIf { it.startsWith("http") }

        val scoreAvg = item.optJSONObject("scores")?.optInt("average", 0) ?: 0
        val feedScore = item.optDouble("score", 0.0)
        val format = item.optText("format").ifBlank { item.optText("type") }

        return newAnimeSearchResponse(title, "/anime/$fullSlug", tvTypeOf(format)) {
            posterUrl = poster
            val y = item.optInt("seasonYear", 0).takeIf { it > 0 }
                ?: item.optInt("year", 0)
            if (y > 0) year = y
            if (scoreAvg > 0) {
                score = Score.from10(scoreAvg / 10.0)
            } else if (feedScore > 0.0) {
                score = Score.from10(feedScore)
            }
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        DonationManager.checkAndShow()
        val items: List<SearchResponse> = when (request.data) {
            "latest" -> {
                if (page > 1) emptyList()
                else AniHostsApi.latestReleases().mapNotNull { (slug, card) ->
                    val mal = slug.substringAfterLast('-').takeIf { it.isNotBlank() } ?: return@mapNotNull null
                    if (mal.toIntOrNull() == null) return@mapNotNull null
                    newAnimeSearchResponse(
                        card.optText("title"),
                        "/anime/$slug",
                        TvType.Anime
                    ) {
                        posterUrl = card.optText("poster").takeIf { it.startsWith("http") }
                    }
                }
            }
            "trending" -> if (page > 1) emptyList() else AniHostsApi.trending().mapNotNull(::itemToSearch)
            "popular" -> if (page > 1) emptyList() else AniHostsApi.popular().mapNotNull(::itemToSearch)
            "movies" -> {
                val (list, hasNext) = AniHostsApi.movies(page)
                return newHomePageResponse(request.name, list.mapNotNull(::itemToSearch), hasNext = hasNext)
            }
            else -> {
                val (list, hasNext) = AniHostsApi.sorted(request.data, page)
                return newHomePageResponse(request.name, list.mapNotNull(::itemToSearch), hasNext = hasNext)
            }
        }
        return newHomePageResponse(request.name, items, hasNext = false)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        return AniHostsApi.searchCatalog(query).mapNotNull(::itemToSearch)
    }

    private fun slugOf(url: String): String {
        var s = url.trim()
        if (s.startsWith(mainUrl)) s = s.removePrefix(mainUrl)
        s = s.trim('/')
        if (s.startsWith("anime/")) s = s.removePrefix("anime/")
        return s.substringBefore('?').substringBefore('#').trim('/')
    }

    private class EpEntry(
        val mal: String,
        val ep: String,
        val title: String?,
        val number: Double,
        val thumb: String?,
        val season: Int
    )

    private fun parseEpisodes(episodes: JSONArray?, seasonNumber: Int): List<EpEntry> {
        if (episodes == null) return emptyList()
        val out = mutableListOf<EpEntry>()
        for (i in 0 until episodes.length()) {
            val e = episodes.optJSONObject(i) ?: continue
            // ids are "{mal}:{ep}:{flag}" and only flag 1 entries have actual uploads
            val parts = e.optText("ids").split(":")
            if (parts.size < 3 || parts[2] != "1") continue
            val mal = parts[0].takeIf { it.isNotBlank() } ?: continue
            val num = e.optDouble("number", -1.0)
            if (num < 0) continue
            val ep = e.optText("slug").ifBlank {
                if (num % 1.0 == 0.0) "${num.toInt()}" else "$num"
            }
            out.add(
                EpEntry(
                    mal = mal,
                    ep = ep,
                    title = e.optText("title").trim().takeIf { it.isNotBlank() },
                    number = num,
                    thumb = e.optText("thumbnail").takeIf { it.startsWith("http") },
                    season = seasonNumber
                )
            )
        }
        return out
    }

    override suspend fun load(url: String): LoadResponse {
        val slug = slugOf(url)
        if (slug.isBlank()) throw ErrorLoadingException("Title not found: $url")

        val first = AniHostsApi.season(slug, 1)
        if (!first.ok || first.info == null) {
            throw ErrorLoadingException(
                AniHostsApi.lastSeasonError?.let { "AniHosts unreachable: $it" }
                    ?: "Title not found on AniHosts ($slug)"
            )
        }
        val info = first.info!!

        val title = info.optText("title").ifBlank { "Anime $slug" }
        val poster = info.optText("image").takeIf { it.startsWith("http") }
        val background = info.optText("bannerImage").ifBlank { info.optText("bannerFallback") }
            .takeIf { it.startsWith("http") }
        val plot = info.optText("description").takeIf { it.isNotBlank() }
        val year = info.optInt("year", 0).takeIf { it > 0 }
        val scoreRaw = info.optDouble("score", 0.0)
        val tags = info.optJSONArray("genres")?.let { arr ->
            (0 until arr.length()).mapNotNull { arr.optText(it).takeIf { s -> s.isNotBlank() } }
        }
        val showStatus = when (info.optText("status").uppercase()) {
            "RELEASING", "ONGOING" -> ShowStatus.Ongoing
            "FINISHED", "COMPLETED" -> ShowStatus.Completed
            else -> null
        }
        val rawFormat = info.optText("format").ifBlank { info.optText("type") }.ifBlank { "TV" }
        val baseType = tvTypeOf(rawFormat)
        val malId = info.optInt("malId", 0)
        val anilistId = info.optInt("anilistId", 0)
        val anilistStr = anilistId.takeIf { it > 0 }?.toString()

        val seasonIds = info.optJSONArray("seasons")?.let { arr ->
            (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.optInt("id", -1) }
                .filter { it > 1 }
                .distinct()
        } ?: emptyList()

        val allEpisodes = coroutineScope {
            val extra = seasonIds.map { sid ->
                async(Dispatchers.IO) { AniHostsApi.season(slug, sid) }
            }.awaitAll()
            val lists = mutableListOf<EpEntry>()
            lists.addAll(parseEpisodes(first.episodes, 1))
            extra.forEachIndexed { idx, res ->
                val sid = seasonIds.getOrNull(idx) ?: return@forEachIndexed
                if (res.ok) lists.addAll(parseEpisodes(res.episodes, sid))
            }
            lists
        }

        // movies can return an empty episode list but still resolve at /malId/1
        if (allEpisodes.isEmpty() && malId > 0) {
            allEpisodes.add(
                EpEntry(
                    mal = malId.toString(),
                    ep = "1",
                    title = title,
                    number = 1.0,
                    thumb = poster ?: background,
                    season = 1
                )
            )
        }

        if (allEpisodes.isEmpty()) {
            throw ErrorLoadingException("No episodes available on AniHosts for $title")
        }

        val probe = allEpisodes.first()
        val hasDub = coroutineScope {
            val edge = async(Dispatchers.IO) {
                AniHostsSources.edgeExists(probe.mal, probe.ep, "dub")
            }
            val mega = async(Dispatchers.IO) {
                AniHostsSources.megaplayExists(probe.mal, probe.ep, "dub", anilistStr)
            }
            edge.await() || mega.await()
        }

        // Cloudstream hides the Sub/Dub tabs on AnimeMovie, so dubbed movies stay Anime
        val finalType = if (baseType == TvType.AnimeMovie && hasDub) TvType.Anime else baseType

        fun buildList(audio: String): List<Episode> = allEpisodes.map { entry ->
            newEpisode("anihosts|${entry.mal}|${entry.ep}|$audio|$anilistId") {
                this.episode = entry.number.toInt()
                name = entry.title ?: if (baseType == TvType.AnimeMovie && allEpisodes.size == 1) {
                    title
                } else {
                    "Episode " + if (entry.number % 1.0 == 0.0) "${entry.number.toInt()}" else "${entry.number}"
                }
                this.season = entry.season
                entry.thumb?.let { posterUrl = it }
            }
        }

        return newAnimeLoadResponse(title, "$mainUrl/anime/$slug", finalType) {
            this.posterUrl = poster
            this.backgroundPosterUrl = background
            this.plot = plot
            this.year = year
            this.showStatus = showStatus
            if (scoreRaw > 0) score = Score.from10(scoreRaw)
            tags?.let { this.tags = it }
            malId.takeIf { it > 0 }?.let { addMalId(it) }
            anilistId.takeIf { it > 0 }?.let { addAniListId(it) }
            addEpisodes(DubStatus.Subbed, buildList("sub"))
            if (hasDub) addEpisodes(DubStatus.Dubbed, buildList("dub"))
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        // newEpisode prefixes the marker with mainUrl through fixUrl
        var clean = data.trim()
        if (clean.startsWith(mainUrl)) clean = clean.removePrefix(mainUrl)
        clean = clean.trimStart('/')
        if (!clean.startsWith("anihosts|")) return false

        val parts = clean.split("|")
        if (parts.size < 4) return false
        val mal = parts[1]
        val episode = parts[2]
        val audio = if (parts[3] == "dub") "dub" else "sub"
        val anilist = parts.getOrNull(4)?.takeIf { it.isNotBlank() && it != "0" }
        if (mal.isBlank() || episode.isBlank()) return false

        val seenSubUrls = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
        var found = false
        coroutineScope {
            val jobs = listOf(
                async(Dispatchers.IO) {
                    try {
                        AniHostsSources.kaze(mal, episode, anilist, seenSubUrls, subtitleCallback, callback)
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        Log.d(name, "kaze: ${e.message}")
                        false
                    }
                },
                async(Dispatchers.IO) {
                    try {
                        AniHostsSources.edge(mal, episode, audio, seenSubUrls, subtitleCallback, callback)
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        Log.d(name, "edge: ${e.message}")
                        false
                    }
                },
                async(Dispatchers.IO) {
                    try {
                        AniHostsSources.megaplay(mal, episode, audio, anilist, seenSubUrls, subtitleCallback, callback)
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        Log.d(name, "megaplay: ${e.message}")
                        false
                    }
                }
            )
            jobs.forEach { job -> found = job.await() || found }
        }
        return found
    }
}

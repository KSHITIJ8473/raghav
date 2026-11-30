package com.hdhub4u

import com.lagradost.api.Log
import com.raghav.donation.DonationManager
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.cloudstream3.newSubtitleFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.json.JSONObject
import org.jsoup.Jsoup
import java.net.URI
import java.net.URLEncoder
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

class HDHub4uProvider : MainAPI() {
    override var mainUrl = "https://new17.hdhub4u.cl"
    override var name = "HDHub4u"
    override var lang = "hi"
    override val hasMainPage = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)
    override val loadLinksTimeoutMs: Long? = 3 * 60_000L

    override val mainPage = mainPageOf(
        "trending" to "Trending",
        "$mainUrl/" to "Latest",
        "$mainUrl/category/bollywood-movies/" to "Bollywood",
        "$mainUrl/category/hollywood-movies/" to "Hollywood",
        "$mainUrl/category/hindi-dubbed/" to "Hindi Dubbed",
        "$mainUrl/category/south-hindi-movies/" to "South Hindi",
        "$mainUrl/category/web-series/" to "Web Series",
        "$mainUrl/category/300mb-movies/" to "300mb Movies",
        "$mainUrl/category/hd-movies/" to "HD Movies",
        "$mainUrl/category/punjabi/" to "Punjabi",
        "$mainUrl/category/gujarati/" to "Gujarati",
        "$mainUrl/category/marathi/" to "Marathi",
        "$mainUrl/category/dual-audio/" to "Dual Audio",
        "$mainUrl/category/netflix/" to "Netflix",
        "$mainUrl/category/amazon-prime-video/" to "Prime Video",
        "$mainUrl/category/wrestling-shows/" to "WWE",
        "$mainUrl/category/animated-movies/" to "Animation"
    )

    private suspend fun currentDomain(): String {
        return try {
            HdhubSources.domain()
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.d(name, "domain: ${e.message}")
            mainUrl
        }
    }

    private fun displayName(name: String, season: Int?): String {
        return if (season != null && !name.contains("season", ignoreCase = true)) {
            "$name (Season $season)"
        } else {
            name
        }
    }

    private fun HdhubCard.toSearchResponse(): SearchResponse? {
        val title = displayName(name, season)
        return if (series) {
            newTvSeriesSearchResponse(title, url, TvType.TvSeries) {
                this.posterUrl = poster
            }
        } else {
            newMovieSearchResponse(title, url, TvType.Movie) {
                this.posterUrl = poster
            }
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        DonationManager.checkAndShow()
        if (request.data == "trending") {
            return newHomePageResponse(request.name, trendingItems(), hasNext = false)
        }
        val base = currentDomain()
        val path = request.data.removePrefix(mainUrl).ifBlank { "/" }
        val cleanPath = if (path == "/") "" else path.trimEnd('/')
        val url = if (page <= 1) "$base$cleanPath/" else "$base$cleanPath/page/$page/"
        val doc = try {
            app.get(url, headers = HdhubSources.headers("$base/"), timeout = 30_000L).document
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.d(name, "main page: ${e.message}")
            return newHomePageResponse(request.name, emptyList(), hasNext = false)
        }
        val items = HdhubPages.parseCards(doc, base).mapNotNull { it.toSearchResponse() }
        return newHomePageResponse(request.name, items, hasNext = items.size >= 10)
    }

    private suspend fun trendingItems(): List<SearchResponse> {
        val base = currentDomain()
        val text = try {
            val res = app.get(
                "https://dns.pingora.fyi/v2/ping",
                headers = mapOf("User-Agent" to HdhubSources.UA),
                timeout = 20_000L
            )
            if (res.isSuccessful) res.text else return emptyList()
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.d(name, "trending: ${e.message}")
            return emptyList()
        }
        val items = try {
            JSONObject(text).optJSONArray("tr") ?: return emptyList()
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            return emptyList()
        }
        val out = mutableListOf<SearchResponse>()
        for (i in 0 until items.length()) {
            val item = items.optJSONObject(i) ?: continue
            val slug = item.optString("slug")
            val path = try {
                URI(slug).path
            } catch (e: Exception) {
                null
            }
            val url = if (!path.isNullOrBlank()) "$base$path" else slug
            val title = HdhubPages.titleOf(item.optString("name"))
            if (title.isBlank() || !url.startsWith("http")) continue
            val display = displayName(title, HdhubPages.seasonOf(item.optString("name")))
            val poster = item.optString("image").takeIf { it.startsWith("http") }
            val series = item.optBoolean("is_show", false) ||
                HdhubPages.looksLikeSeries(item.optString("name")) ||
                item.optString("caption").startsWith("S", ignoreCase = true)
            if (series) {
                out.add(
                    newTvSeriesSearchResponse(display, url, TvType.TvSeries) {
                        this.posterUrl = poster
                    }
                )
            } else {
                out.add(
                    newMovieSearchResponse(display, url, TvType.Movie) {
                        this.posterUrl = poster
                    }
                )
            }
        }
        return out
    }

    override suspend fun search(query: String): List<SearchResponse> {
        return typesenseSearch(query, currentDomain())
    }

    private suspend fun typesenseSearch(query: String, base: String): List<SearchResponse> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val url = "https://search.pingora.fyi/collections/post/documents/search?q=$encoded" +
            "&query_by=post_title,category,stars,director,imdb_id" +
            "&query_by_weights=4,2,2,2,4&sort_by=sort_by_date:desc" +
            "&limit=20&highlight_fields=none&use_cache=true&page=1"
        val text = try {
            val res = app.get(
                url,
                headers = mapOf("User-Agent" to HdhubSources.UA, "Referer" to "$base/"),
                timeout = 20_000L
            )
            if (res.isSuccessful) res.text else return emptyList()
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.d(name, "search: ${e.message}")
            return emptyList()
        }
        val hits = try {
            JSONObject(text).optJSONArray("hits") ?: return emptyList()
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            return emptyList()
        }
        val out = mutableListOf<SearchResponse>()
        for (i in 0 until hits.length()) {
            val document = hits.optJSONObject(i)?.optJSONObject("document") ?: continue
            val title = document.optString("post_title")
            val permalink = document.optString("permalink")
            if (title.isBlank() || permalink.isBlank()) continue
            val path = try {
                URI(permalink).path
            } catch (e: Exception) {
                null
            }
            val postUrl = if (!path.isNullOrBlank()) "$base$path" else permalink
            val postName = HdhubPages.titleOf(title)
            if (postName.isBlank()) continue
            val display = displayName(postName, HdhubPages.seasonOf(title))
            val poster = document.optString("post_thumbnail").takeIf { it.startsWith("http") }
            if (HdhubPages.looksLikeSeries(title)) {
                out.add(
                    newTvSeriesSearchResponse(display, postUrl, TvType.TvSeries) {
                        this.posterUrl = poster
                    }
                )
            } else {
                out.add(
                    newMovieSearchResponse(display, postUrl, TvType.Movie) {
                        this.posterUrl = poster
                    }
                )
            }
        }
        return out
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> = search(query)

    override suspend fun load(url: String): LoadResponse? {
        val base = currentDomain()
        val html = try {
            HdhubSources.page(url, "$base/")
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.d(name, "load: ${e.message}")
            null
        } ?: return null
        val doc = Jsoup.parse(html, url)
        val detail = HdhubPages.parseDetail(doc, url) ?: return null

        if (detail.series) {
            val episodes = mutableListOf<Episode>()
            for ((episode, _) in detail.entries.groupBy { it.episode ?: 0 }) {
                episodes.add(
                    newEpisode("$url#hdhubep=$episode") {
                        this.name = if (episode == 0) "Special" else "Episode $episode"
                        this.season = detail.season ?: 1
                        this.episode = episode
                    }
                )
            }
            if (detail.packEntries.isNotEmpty()) {
                val packEpisode = if (detail.entries.isEmpty()) 1 else 0
                episodes.add(
                    newEpisode("$url#hdhubep=pack") {
                        this.name = "Season Pack"
                        this.season = detail.season ?: 1
                        this.episode = packEpisode
                    }
                )
            }
            if (episodes.isEmpty()) return null
            return newTvSeriesLoadResponse(detail.title, url, TvType.TvSeries, episodes) {
                this.posterUrl = detail.poster
                this.plot = detail.plot
                this.year = detail.year
                this.tags = detail.tags
                detail.score?.let { this.score = Score.from10(it.toString()) }
            }
        }

        return newMovieLoadResponse(detail.title, url, TvType.Movie, url) {
            this.posterUrl = detail.poster
            this.plot = detail.plot
            this.year = detail.year
            this.tags = detail.tags
            detail.score?.let { this.score = Score.from10(it.toString()) }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val marker = "#hdhubep="
        val postUrl: String
        val markerValue: String?
        if (marker in data) {
            postUrl = data.substringBefore(marker)
            markerValue = data.substringAfter(marker)
        } else {
            postUrl = data
            markerValue = null
        }

        val base = currentDomain()
        val html = try {
            HdhubSources.page(postUrl, "$base/")
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.d(name, "loadLinks: ${e.message}")
            null
        } ?: return false
        val detail = HdhubPages.parseDetail(Jsoup.parse(html, postUrl), postUrl) ?: return false
        val entries = when (markerValue) {
            null, "pack" -> detail.packEntries
            else -> {
                val episode = markerValue.toIntOrNull()
                val matched = detail.entries.filter { it.episode == episode }
                if (matched.isNotEmpty()) matched else detail.packEntries
            }
        }
        if (entries.isEmpty()) return false

        val seen = Collections.synchronizedSet(mutableSetOf<String>())
        val subtitles = Collections.synchronizedSet(mutableSetOf<String>())
        val emitted = AtomicInteger(0)
        val lock = Any()

        coroutineScope {
            val gate = Semaphore(8)
            entries.map { entry ->
                async {
                    gate.withPermit {
                        try {
                            for (resolved in HdhubSources.resolveEntry(entry, base)) {
                                if (!seen.add(resolved.url)) continue
                                val link = newExtractorLink(
                                    source = name,
                                    name = "${entry.quality} ${resolved.name}".trim(),
                                    url = resolved.url,
                                    type = if (resolved.isM3u8) {
                                        ExtractorLinkType.M3U8
                                    } else {
                                        ExtractorLinkType.VIDEO
                                    }
                                ) {
                                    val urlQuality = HdhubPages.qualityOf(resolved.url)
                                    this.quality = if (urlQuality > 0) urlQuality else entry.qualityInt
                                    this.headers = resolved.headers +
                                        mapOf("User-Agent" to HdhubSources.UA)
                                    this.referer = resolved.headers["Referer"] ?: "$base/"
                                }
                                synchronized(lock) { callback.invoke(link) }
                                emitted.incrementAndGet()
                                resolved.subtitle?.let { subtitle ->
                                    if (subtitles.add(subtitle)) {
                                        val file = newSubtitleFile("English", subtitle)
                                        synchronized(lock) { subtitleCallback.invoke(file) }
                                    }
                                }
                            }
                        } catch (e: Exception) {
                            if (e is CancellationException) throw e
                            Log.d(name, "resolve: ${e.message}")
                        }
                    }
                }
            }.awaitAll()
        }
        return emitted.get() > 0
    }
}

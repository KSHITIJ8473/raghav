package com.laddu100.reanime

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.KotlinModule
import com.lagradost.cloudstream3.app
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.net.URLEncoder

object ReAnimeApi {

    private val FALLBACKS = listOf("https://reanime.wtf", "https://reanime.cz", "https://reanime.bz")

    private val mapper = ObjectMapper().registerModule(KotlinModule.Builder().build())

    private const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

    @Volatile
    private var mainUrl = FALLBACKS[0]

    suspend fun refreshDomain() {
        FirebaseDomainHelper.getDomain("reanime")?.takeIf { it.startsWith("http") }?.let { mainUrl = it.removeSuffix("/") }
    }

    fun url(): String = mainUrl

    val BROWSER_HEADERS: Map<String, String>
        get() = mapOf(
            "User-Agent" to USER_AGENT,
            "Accept" to "application/json",
            "Referer" to "$mainUrl/"
        )

    private val homeMutex = Mutex()
    private val homeCursors = mutableMapOf<String, String?>()

    private inline fun <reified T> parse(text: String): T? =
        try {
            mapper.readValue(text, T::class.java)
        } catch (_: Exception) {
            null
        }

    private suspend fun getJson(path: String, headers: Map<String, String> = BROWSER_HEADERS): String? {
        val bases = (listOf(mainUrl) + FALLBACKS).distinct()
        for (base in bases) {
            val response = try {
                app.get("$base$path", headers = headers, timeout = 12L)
            } catch (_: Exception) {
                continue
            }
            if (response.isSuccessful) {
                if (base != mainUrl) mainUrl = base
                return response.text
            }
        }
        return null
    }

    suspend fun search(query: String, page: Int, limit: Int = 40): List<SearchItem> {
        val offset = (page - 1) * limit
        val body = getJson("/api/v1/search?q=${urlEncode(query)}&limit=$limit&offset=$offset")
            ?: return emptyList()
        return parse<SearchEnvelope>(body)?.results ?: emptyList()
    }

    suspend fun searchSorted(sort: String, page: Int, limit: Int = 40): List<SearchItem> {
        val offset = (page - 1) * limit
        val body = getJson("/api/v1/search?limit=$limit&offset=$offset&sort=$sort")
            ?: return emptyList()
        return parse<SearchEnvelope>(body)?.results ?: emptyList()
    }

    suspend fun homeSection(
        section: String,
        page: Int,
        limit: Int = 40
    ): Pair<List<SearchItem>, Boolean> {
        val cursor = homeMutex.withLock {
            if (page <= 1) {
                homeCursors.keys.filter { it.startsWith("$section-") }.forEach { homeCursors.remove(it) }
                null
            } else {
                homeCursors["$section-$page"]
            }
        }
        val sep = if (cursor == null) "?" else "&cursor=${urlEncode(cursor)}"
        val body = getJson("/api/v1/home/$section?limit=$limit$sep")
            ?: return Pair(emptyList<SearchItem>(), false)
        val env = parse<HomeEnvelope>(body) ?: return Pair(emptyList<SearchItem>(), false)
        val items = env.data ?: emptyList()
        if (page >= 1 && env.nextCursor != null) {
            homeMutex.withLock {
                homeCursors["$section-${page + 1}"] = env.nextCursor
            }
        }
        return items to (env.hasMore == true)
    }

    suspend fun animeDetail(slug: String): AnimeDetail? {
        val body = getJson("/api/v1/anime/${urlEncode(slug)}") ?: return null
        return parse<AnimeDetail>(body)
    }

    suspend fun episodes(slug: String): List<EpisodeEntry> {
        val body = getJson("/api/v1/anime/${urlEncode(slug)}/episodes?limit=2000")
            ?: return emptyList()
        return parse<EpisodesEnvelope>(body)?.data ?: emptyList()
    }

    suspend fun flixServers(
        anilistId: Int?,
        tmdbId: Int?,
        season: Int?,
        episode: Int,
        malId: Int? = null
    ): List<FlixServer> {
        val mal = if (malId != null && malId > 0) "mal=$malId" else null
        val path = when {
            anilistId != null && anilistId > 0 ->
                "/api/flix/$anilistId/$episode" + (mal?.let { "?$it" } ?: "")
            tmdbId != null && tmdbId > 0 ->
                "/api/flix/0/$episode?tmdb=$tmdbId&season=${season ?: 1}" + (mal?.let { "&$it" } ?: "")
            mal != null -> "/api/flix/0/$episode?$mal"
            else -> return emptyList()
        }
        val body = getJson(path, BROWSER_HEADERS + mapOf("Referer" to "$mainUrl/watch/"))
            ?: return emptyList()
        val res = parse<FlixResponse>(body) ?: return emptyList()
        if (res.success != true) return emptyList()
        return res.servers ?: emptyList()
    }

    fun urlEncode(s: String): String = URLEncoder.encode(s, "UTF-8")
}

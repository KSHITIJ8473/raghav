package com.laddu100.animeinweb

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import com.lagradost.cloudstream3.utils.AppUtils.toJson
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

object AnimeInWebPosters {

    private const val PREFS = "animeinweb_posters"
    private const val KEY_MAP = "map_v1"
    private const val KITSU_API = "https://kitsu.app/api/edge"
    private const val USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    private val memory = ConcurrentHashMap<String, String>()
    private val semaphore = Semaphore(12)
    private var diskCache: MutableMap<String, String>? = null

    @Volatile
    private var prefs: SharedPreferences? = null

    fun init(context: Context) {
        if (prefs == null) {
            prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        }
    }

    private fun store(): SharedPreferences? = prefs

    private fun persisted(): Map<String, String> {
        diskCache?.let { return it }
        val loaded = try {
            store()?.getString(KEY_MAP, null)?.let { parseJson<Map<String, String>>(it) }
                ?.toMutableMap() ?: mutableMapOf()
        } catch (e: Exception) {
            Log.d("AnimeInWeb", "poster cache unreadable: ${e.message}")
            mutableMapOf()
        }
        diskCache = loaded
        return loaded
    }

    private fun remember(key: String, url: String) {
        memory[key] = url
        try {
            val current = persisted().toMutableMap()
            current[key] = url
            diskCache = current
            store()?.edit()?.putString(KEY_MAP, current.toJson())?.apply()
        } catch (e: Exception) {
            Log.d("AnimeInWeb", "poster cache write failed: ${e.message}")
        }
    }

    // the app image loader drops plugin headers, so posters come from kitsu
    suspend fun forTitle(title: String?, siteUrl: String?): String? {
        val fallback = fixUrl(siteUrl)
        val key = title?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return fallback
        memory[key]?.let { return it }
        persisted()[key]?.let { cached ->
            memory[key] = cached
            return cached
        }
        val found = try {
            semaphore.withPermit { kitsuPoster(key) ?: aniListPoster(key) }
        } catch (e: Exception) {
            Log.d("AnimeInWeb", "poster lookup failed: ${e.message}")
            null
        }
        if (found != null) {
            remember(key, found)
            return found
        }
        return fallback
    }

    private fun fixUrl(url: String?): String? {
        val value = url?.takeIf { it.isNotBlank() } ?: return null
        return if (value.startsWith("http")) value else "https://xyz-api.animein.net$value"
    }

    private fun normalize(value: String): String = value.lowercase().filter { it.isLetterOrDigit() }

    private fun tokens(value: String): List<String> =
        value.lowercase().split(Regex("[^a-z0-9]+")).filter { it.isNotEmpty() }

    private fun score(site: String, candidate: String): Int {
        if (site.isEmpty() || candidate.isEmpty()) return 0
        if (site == candidate) return 3
        if (minOf(site.length, candidate.length) >= 6 &&
            (candidate.startsWith(site) || site.startsWith(candidate))
        ) return 2
        val siteTokens = tokens(site).toSet()
        val candidateTokens = tokens(candidate).toSet()
        val shared = siteTokens.intersect(candidateTokens).size
        val smallest = minOf(siteTokens.size, candidateTokens.size)
        return if (shared >= 2 && shared * 10 >= smallest * 6) 1 else 0
    }

    private suspend fun kitsuPoster(key: String): String? {
        val query = URLEncoder.encode(key, "UTF-8")
        val text = app.get(
            "$KITSU_API/anime?filter[text]=$query&page%5Blimit%5D=5",
            headers = mapOf(
                "Accept" to "application/vnd.api+json",
                "User-Agent" to USER_AGENT
            ),
            timeout = 6_000L
        ).text
        val site = normalize(key)
        var bestScore = 0
        var bestUrl: String? = null
        for (item in parseJson<KitsuEnvelope>(text).data) {
            val attrs = item.attributes
            val url = attrs.posterImage.large
                ?: attrs.posterImage.medium
                ?: attrs.posterImage.small
                ?: continue
            for (candidate in sequenceOf(
                attrs.canonicalTitle,
                attrs.titles["en"],
                attrs.titles["en_jp"]
            ).filterNotNull().distinct()) {
                val value = score(site, normalize(candidate))
                if (value > bestScore) {
                    bestScore = value
                    bestUrl = url
                }
            }
        }
        return bestUrl
    }

    private suspend fun aniListPoster(key: String): String? {
        val payload = mapOf(
            "query" to "query(\$search: String){Media(search: \$search, type: ANIME){coverImage{extraLarge large}}}",
            "variables" to mapOf("search" to key)
        ).toJson()
        val text = app.post(
            "https://graphql.anilist.co",
            requestBody = payload.toRequestBody("application/json".toMediaType()),
            headers = mapOf(
                "Accept" to "application/json",
                "Content-Type" to "application/json",
                "User-Agent" to USER_AGENT
            ),
            timeout = 6_000L
        ).text
        val media = parseJson<AniListEnvelope>(text).data?.media ?: return null
        return media.coverImage?.extraLarge ?: media.coverImage?.large
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class AniListCover(val extraLarge: String? = null, val large: String? = null)

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class AniListMedia(val coverImage: AniListCover? = null)

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class AniListData(val media: AniListMedia? = null)

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class AniListEnvelope(val data: AniListData? = null)

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class KitsuPosterImage(
        val small: String? = null,
        val medium: String? = null,
        val large: String? = null
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class KitsuAttributes(
        val canonicalTitle: String? = null,
        val titles: Map<String, String> = emptyMap(),
        val posterImage: KitsuPosterImage = KitsuPosterImage()
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class KitsuItem(val attributes: KitsuAttributes = KitsuAttributes())

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class KitsuEnvelope(val data: List<KitsuItem> = emptyList())
}

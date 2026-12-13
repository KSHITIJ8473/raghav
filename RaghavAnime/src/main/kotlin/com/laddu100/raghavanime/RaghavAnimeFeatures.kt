package com.laddu100.raghavanime

import com.lagradost.api.Log
import com.lagradost.cloudstream3.CloudStreamApp.Companion.getKey
import com.lagradost.cloudstream3.CloudStreamApp.Companion.setKey
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import com.lagradost.cloudstream3.utils.AppUtils.toJson
import com.lagradost.nicehttp.RequestBodyTypes
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.RequestBody.Companion.toRequestBody
import com.fasterxml.jackson.annotation.JsonIgnoreProperties

object RaghavAnimeFeatures {

    private const val PREFIX = "raghavanime_feat_"

    // watch time has no switch anymore, the recommendations read it
    fun isEnabled(feature: String): Boolean = when (feature) {
        "watch_time" -> true
        else -> getKey<Boolean>(PREFIX + feature) ?: (feature == "recommendations")
    }
    fun setEnabled(feature: String, enabled: Boolean) { setKey(PREFIX + feature, enabled) }

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class WatchEntry(
        val anilistId: Int,
        val title: String,
        val posterUrl: String?,
        val watchTimeMs: Long,
        val episodesWatched: Int,
        val lastWatched: Long
    )

    fun recordWatchTime(anilistId: Int, title: String, posterUrl: String?, durationMs: Long) {
        try {
            val list = getWatchHistory().toMutableList()
            val existing = list.find { it.anilistId == anilistId }
            if (existing != null) {
                list.remove(existing)
                list.add(existing.copy(
                    watchTimeMs = existing.watchTimeMs + durationMs,
                    episodesWatched = existing.episodesWatched + 1,
                    lastWatched = System.currentTimeMillis()
                ))
            } else {
                list.add(WatchEntry(anilistId, title, posterUrl, durationMs, 1, System.currentTimeMillis()))
            }
            setKey(PREFIX + "watch_history", list.take(100).toJson())
            setKey(PREFIX + "rec_reset", false)
            invalidateRecommendationsCache()
        } catch (e: Exception) {
            Log.d("RaghavAnimeFeatures", "watch history write failed: ${e.javaClass.simpleName}")
        }
    }

    fun getWatchHistory(): List<WatchEntry> = try {
        val raw = getKey<String>(PREFIX + "watch_history") ?: return emptyList()
        parseJson(raw)
    } catch (_: Exception) { emptyList() }

    fun getWatchTimeForAnime(anilistId: Int): Long = getWatchHistory().find { it.anilistId == anilistId }?.watchTimeMs ?: 0L

    fun formatWatchTime(ms: Long): String {
        val h = ms / 3600000
        val m = (ms / 60000) % 60
        return if (h > 0) "${h}h ${m}m" else if (m > 0) "${m}m" else "Just started"
    }

    fun getTotalWatchTime(): Long = getWatchHistory().sumOf { it.watchTimeMs }
    fun getTotalEpisodesWatched(): Int = getWatchHistory().sumOf { it.episodesWatched }
    fun getAnimeWatchedCount(): Int = getWatchHistory().size

    fun resetWatchHistory() {
        try { setKey(PREFIX + "watch_history", emptyList<WatchEntry>().toJson()) } catch (e: Exception) {
            Log.d("RaghavAnimeFeatures", "watch history reset failed: ${e.javaClass.simpleName}")
        }
        invalidateRecommendationsCache()
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class SimpleAnime(val title: String, val url: String, val posterUrl: String?)

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class RecommendationEntry(
        val id: Int,
        val title: String,
        val posterUrl: String?,
        val score: Int?
    )

    private suspend fun fetchRecommendationsForAnime(anilistId: Int): List<RecommendationEntry> {
        return try {
            val query = """
                query (${'$'}id: Int) {
                    Media(id: ${'$'}id, type: ANIME) {
                        recommendations(sort: RATING_DESC, perPage: 20) {
                            nodes {
                                mediaRecommendation {
                                    id
                                    title { english romaji }
                                    coverImage { extraLarge large }
                                    averageScore
                                }
                            }
                        }
                    }
                }
            """.trimIndent()
            val responseText = anilistQuery(query, mapOf("id" to anilistId))
            val response = parseJson<AniListResponse>(responseText)
            val nodes = response.data?.Media?.recommendations?.nodes ?: emptyList()
            nodes.mapNotNull { node ->
                val media = node.mediaRecommendation ?: return@mapNotNull null
                val id = media.id ?: return@mapNotNull null
                val title = media.title?.english ?: media.title?.romaji ?: return@mapNotNull null
                val poster = media.coverImage?.extraLarge ?: media.coverImage?.large
                RecommendationEntry(id, title, poster, media.averageScore)
            }
        } catch (_: Exception) { emptyList() }
    }

    suspend fun regenerateRecommendations(): List<RecommendationEntry> {
        val history = getWatchHistory()
        if (history.isEmpty()) {
            try { setKey(PREFIX + "rec_cache", emptyList<RecommendationEntry>().toJson()) } catch (e: Exception) {
                Log.d("RaghavAnimeFeatures", "rec cache write failed: ${e.javaClass.simpleName}")
            }
            return emptyList()
        }

        val watchedIds = history.map { it.anilistId }.toSet()
        val allRecs = mutableMapOf<Int, RecommendationEntry>()

        for (entry in history.take(50)) {
            val recs = fetchRecommendationsForAnime(entry.anilistId)
            for (rec in recs) {
                if (rec.id in watchedIds) continue
                val existing = allRecs[rec.id]
                if (existing == null || (rec.score ?: 0) > (existing.score ?: 0)) {
                    allRecs[rec.id] = rec
                }
            }
        }

        val result = allRecs.values
            .sortedByDescending { it.score ?: 0 }
            .take(20)

        try { setKey(PREFIX + "rec_cache", result.toJson()) } catch (e: Exception) {
            Log.d("RaghavAnimeFeatures", "rec cache write failed: ${e.javaClass.simpleName}")
        }
        return result
    }

    suspend fun getRecommendationsList(): List<SimpleAnime> {
        val isReset = getKey<Boolean>(PREFIX + "rec_reset") ?: false
        if (isReset) return emptyList()

        val cached = getCachedRecommendations()
        if (cached.isNotEmpty()) {
            return cached.map { SimpleAnime(it.title, "https://graphql.anilist.co/info/${it.id}", it.posterUrl) }
        }
        val recs = regenerateRecommendations()
        return recs.map { SimpleAnime(it.title, "https://graphql.anilist.co/info/${it.id}", it.posterUrl) }
    }

    fun getCachedRecommendations(): List<RecommendationEntry> = try {
        val raw = getKey<String>(PREFIX + "rec_cache") ?: return emptyList()
        parseJson(raw)
    } catch (_: Exception) { emptyList() }

    fun invalidateRecommendationsCache() {
        try { setKey(PREFIX + "rec_cache", emptyList<RecommendationEntry>().toJson()) } catch (e: Exception) {
            Log.d("RaghavAnimeFeatures", "rec cache clear failed: ${e.javaClass.simpleName}")
        }
    }

    private suspend fun anilistQuery(query: String, variables: Map<String, Any?>): String {
        val requestData = mapOf("query" to query, "variables" to variables).toJson()
            .toRequestBody(RequestBodyTypes.JSON.toMediaTypeOrNull())
        return app.post(
            "https://graphql.anilist.co",
            headers = ANILIST_HEADERS,
            requestBody = requestData,
            timeout = 10L
        ).text
    }
}

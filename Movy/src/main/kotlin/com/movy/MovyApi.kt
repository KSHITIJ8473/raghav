package com.movy

import com.lagradost.api.Log
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import kotlinx.coroutines.delay

object MovyApi {

    private const val TAG = "Movy"

    @Volatile
    var MAIN_URL = "https://www.racz.to"
        private set

    suspend fun refreshDomain() {
        FirebaseDomainHelper.getDomain("movy")
            ?.takeIf { it.startsWith("http") }
            ?.let { MAIN_URL = it.trimEnd('/') }
    }

    val ORIGIN: String
        get() {
            val scheme = MAIN_URL.substringBefore("://")
            val host = MAIN_URL.substringAfter("://").substringBefore('/')
            return if (host.startsWith("www.")) "$scheme://$host" else "$scheme://www.$host"
        }

    val REFERER get() = "$ORIGIN/"
    private const val TMDB_BASE = "https://db.wecollege.net/3"
    private const val STREAM_BASE = "https://api.wecollege.net"
    private const val IMAGE_BASE = "https://image.tmdb.org/t/p"

    const val USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/155.0.0.0 Safari/537.36"

    val baseHeaders get() = mapOf(
        "User-Agent" to USER_AGENT,
        "Accept" to "*/*",
        "Accept-Language" to "en-US,en;q=0.8",
        "Referer" to REFERER,
        "Origin" to ORIGIN,
    )

    val playHeaders get() = mapOf(
        "User-Agent" to USER_AGENT,
        "Accept-Language" to "en-US,en;q=0.8",
        "Referer" to REFERER,
        "Origin" to ORIGIN,
    )

    class City(val slug: String, val display: String, val langNote: String? = null)

    val cities = listOf(
        City("miami", "Miami"),
        City("boise", "Boise"),
        City("nashville", "Nashville"),
        City("chicago", "Chicago"),
        City("vegas", "Vegas"),
        City("reno", "Reno"),
        City("oakland", "Oakland"),
        City("seattle", "Seattle"),
        City("phoenix", "Phoenix"),
        City("atlanta", "Atlanta"),
        City("portland", "Portland"),
        City("austin", "Austin"),
        City("dallas", "Dallas"),
        City("munich", "Munich", "German"),
        City("berlin", "Berlin", "German"),
        City("paris", "Paris", "French"),
        City("delhi", "Delhi"),
        City("cancun", "Cancun", "Spanish"),
    )

    fun poster(path: String?, width: String = "w500"): String? =
        path?.takeIf { it.isNotBlank() }?.let { "$IMAGE_BASE/$width$it" }

    private suspend fun getBody(url: String, timeout: Long = 20L): Pair<Int, String?> {
        return try {
            val res = app.get(url, headers = baseHeaders, timeout = timeout)
            res.code to res.text
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            Log.e(TAG, "request failed: ${e.message}")
            -1 to null
        }
    }

    suspend fun tmdbPage(path: String, page: Int): MovyTmdbPage? {
        val sep = if (path.contains('?')) "&" else "?"
        val (code, body) = getBody("$TMDB_BASE/$path${sep}page=$page&language=en&include_adult=false")
        if (code != 200 || body.isNullOrBlank()) return null
        return try {
            parseJson<MovyTmdbPage>(body)
        } catch (e: Exception) {
            Log.e(TAG, "tmdb page parse: ${e.message}")
            null
        }
    }

    suspend fun searchMulti(query: String, page: Int): MovyTmdbPage? {
        val encoded = java.net.URLEncoder.encode(query, "UTF-8")
        val (code, body) =
            getBody("$TMDB_BASE/search/multi?query=$encoded&page=$page&language=en&include_adult=false")
        if (code != 200 || body.isNullOrBlank()) return null
        return try {
            parseJson<MovyTmdbPage>(body)
        } catch (e: Exception) {
            Log.e(TAG, "search parse: ${e.message}")
            null
        }
    }

    suspend fun movieDetails(id: Int): MovyMovieDetails? {
        val (code, body) = getBody(
            "$TMDB_BASE/movie/$id?language=en&append_to_response=external_ids,translations"
        )
        if (code != 200 || body.isNullOrBlank()) return null
        return try {
            parseJson<MovyMovieDetails>(body)
        } catch (e: Exception) {
            Log.e(TAG, "movie parse: ${e.message}")
            null
        }
    }

    suspend fun tvDetails(id: Int): MovyTvDetails? {
        val (code, body) = getBody(
            "$TMDB_BASE/tv/$id?language=en&append_to_response=external_ids,translations"
        )
        if (code != 200 || body.isNullOrBlank()) return null
        return try {
            parseJson<MovyTvDetails>(body)
        } catch (e: Exception) {
            Log.e(TAG, "tv parse: ${e.message}")
            null
        }
    }

    suspend fun seasonDetails(id: Int, season: Int): MovySeasonDetails? {
        val (code, body) = getBody("$TMDB_BASE/tv/$id/season/$season?language=en")
        if (code != 200 || body.isNullOrBlank()) return null
        return try {
            parseJson<MovySeasonDetails>(body)
        } catch (e: Exception) {
            Log.e(TAG, "season parse: ${e.message}")
            null
        }
    }

    class SeedPool(private val mediaId: String) {
        @Volatile private var seed: String? = null
        @Volatile private var expiresAt = 0L
        private var lastFetchAt = 0L
        @Volatile private var nextAllowedAt = 0L
        private val mutex = kotlinx.coroutines.sync.Mutex()

        fun drop() {
            seed = null
            expiresAt = 0L
        }

        suspend fun current(): String? {
            mutex.lock()
            try {
                val now = System.currentTimeMillis()
                if (seed != null && now < expiresAt) return seed
                if (now < nextAllowedAt) return null
                return fetchPaced()
            } finally {
                mutex.unlock()
            }
        }

        private suspend fun fetchPaced(): String? {
            var failures = 0
            while (true) {
                val paceWait = lastFetchAt + 1000L - System.currentTimeMillis()
                if (paceWait > 0) delay(paceWait)
                val res = try {
                    app.get(
                        "$STREAM_BASE/seed?mediaId=$mediaId",
                        headers = baseHeaders,
                        timeout = 15L
                    )
                } catch (e: Exception) {
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    lastFetchAt = System.currentTimeMillis()
                    failures++
                    if (failures >= 3) {
                        nextAllowedAt = System.currentTimeMillis() + 3000L
                        Log.e(TAG, "seed fetch: ${e.message}")
                        return null
                    }
                    delay(500L * failures)
                    continue
                }
                lastFetchAt = System.currentTimeMillis()
                when {
                    res.code == 200 -> {
                        val reply = try {
                            parseJson<MovySeedReply>(res.text)
                        } catch (e: Exception) {
                            Log.e(TAG, "seed parse: ${e.message}")
                            null
                        }
                        val fresh = reply?.seed?.takeIf { it.isNotBlank() }
                        if (fresh.isNullOrBlank()) {
                            nextAllowedAt = lastFetchAt + 3000L
                            return null
                        }
                        seed = fresh
                        val ttl = reply.ttlMs ?: 30000L
                        expiresAt = if (ttl > 3_600_000L) ttl - 5000L else lastFetchAt - 5000L + ttl
                        nextAllowedAt = 0L
                        return fresh
                    }
                    res.code == 429 || res.code == 403 -> {
                        failures++
                        if (failures >= 4) {
                            nextAllowedAt = System.currentTimeMillis() + 8000L
                            Log.e(TAG, "seed http ${res.code}")
                            return null
                        }
                        delay(1000L shl (failures - 1))
                    }
                    else -> {
                        nextAllowedAt = System.currentTimeMillis() + 3000L
                        Log.e(TAG, "seed http ${res.code}")
                        return null
                    }
                }
            }
        }
    }

    private val seedPools = java.util.concurrent.ConcurrentHashMap<String, SeedPool>()

    fun poolFor(mediaId: String): SeedPool = seedPools.computeIfAbsent(mediaId) { SeedPool(it) }

    class SourcesRequest(
        val mediaType: String,
        val tmdbId: String,
        val imdbId: String,
        val title: String,
        val year: String,
        val season: Int,
        val episode: Int,
        val germanTitle: String? = null,
        val originalTitle: String? = null,
    )

    private fun titleOnWire(title: String): String {
        val once = java.net.URLEncoder.encode(title, "UTF-8").replace("+", "%20")
        return once.replace("%", "%25")
    }

    private fun buildUrl(city: City, request: SourcesRequest, seed: String): String {
        val parts = StringBuilder()
        parts.append("title=").append(titleOnWire(request.title))
        parts.append("&mediaType=").append(request.mediaType)
        parts.append("&year=").append(request.year)
        parts.append("&episodeId=").append(request.episode)
        parts.append("&seasonId=").append(request.season)
        parts.append("&tmdbId=").append(request.tmdbId)
        if (request.imdbId.isNotBlank()) {
            parts.append("&imdbId=").append(request.imdbId)
        }
        if (city.slug == "munich") {
            parts.append("&language=german")
        }
        if (city.slug == "berlin" && !request.germanTitle.isNullOrBlank()) {
            parts.append("&altTitle=").append(titleOnWire(request.germanTitle))
        }
        if ((city.slug == "nashville" || city.slug == "chicago") &&
            !request.originalTitle.isNullOrBlank() && request.originalTitle != request.title
        ) {
            parts.append("&altTitle=").append(titleOnWire(request.originalTitle))
        }
        parts.append("&seed=").append(java.net.URLEncoder.encode(seed, "UTF-8"))
        return "$STREAM_BASE/${city.slug}/sources?$parts"
    }

    suspend fun citySources(
        city: City,
        request: SourcesRequest,
        pool: SeedPool,
    ): MovySourcesReply? {
        var transportRetries = 1
        var coolDowns = 0
        var serverRetries = 0
        for (attempt in 0 until 8) {
            val seed = pool.current() ?: return null
            val url = buildUrl(city, request, seed)
            val code: Int
            val body: String?
            try {
                val res = app.get(url, headers = baseHeaders, timeout = 30L)
                code = res.code
                body = if (code == 200) res.text else null
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                if (transportRetries > 0) {
                    transportRetries--
                    delay(500)
                    continue
                }
                return null
            }
            when {
                code == 200 && body != null -> {
                    val plain = MovyCrypto.decrypt(body, seed, request.tmdbId)
                    if (plain == null) {
                        pool.drop()
                        delay(250)
                        continue
                    }
                    return try {
                        parseJson<MovySourcesReply>(plain)
                    } catch (e: Exception) {
                        Log.e(TAG, "sources parse ${city.slug}: ${e.message}")
                        null
                    }
                }
                code == 401 -> {
                    pool.drop()
                    delay(250)
                }
                code == 429 -> {
                    if (coolDowns >= 2) return null
                    coolDowns++
                    delay(2500)
                    pool.drop()
                }
                code == 500 -> {
                    if (serverRetries >= 1) return null
                    serverRetries++
                    delay(700)
                }
                else -> return null
            }
        }
        return null
    }
}

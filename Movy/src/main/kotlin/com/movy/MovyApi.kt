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
            ?.takeIf { it.startsWith("https://") }
            ?.let { MAIN_URL = it.trimEnd('/') }
    }

    val REFERER get() = "$MAIN_URL/"
    private const val TMDB_BASE = "https://db.wecollege.net/3"
    private const val STREAM_BASE = "https://api.wecollege.net"
    private const val IMAGE_BASE = "https://image.tmdb.org/t/p"

    const val USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/155.0.0.0 Safari/537.36"

    // the api rejects seed requests without an Accept-Language header
    val baseHeaders get() = mapOf(
        "User-Agent" to USER_AGENT,
        "Accept" to "*/*",
        "Accept-Language" to "en-US,en;q=0.8",
        "Referer" to REFERER,
        "Origin" to MAIN_URL,
    )

    // the cdn fronts check the site referer on playback requests
    val playHeaders get() = mapOf(
        "User-Agent" to USER_AGENT,
        "Accept-Language" to "en-US,en;q=0.8",
        "Referer" to REFERER,
        "Origin" to MAIN_URL,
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

    // seeds live for roughly 30 seconds and the nodes behind cloudflare often
    // disagree about which one is current; the api rate limits hard so pace it
    class SeedPool(private val mediaId: String) {
        @Volatile private var seed: String? = null
        private var expiresAt = 0L
        private var lastFetchAt = 0L
        private val mutex = kotlinx.coroutines.sync.Mutex()

        fun drop() {
            seed = null
        }

        suspend fun current(): String? {
            mutex.lock()
            try {
                val now = System.currentTimeMillis()
                if (seed != null && now < expiresAt) return seed
                return fetchPaced()
            } finally {
                mutex.unlock()
            }
        }

        private suspend fun fetchPaced(): String? {
            var fourTwenties = 0
            while (true) {
                val now = System.currentTimeMillis()
                val wait = lastFetchAt + 1000L - now
                if (wait > 0) delay(wait)
                val res = try {
                    app.get(
                        "$STREAM_BASE/seed?mediaId=$mediaId",
                        headers = baseHeaders,
                        timeout = 15L
                    )
                } catch (e: Exception) {
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    Log.e(TAG, "seed fetch: ${e.message}")
                    return null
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
                        val fresh = reply?.seed?.takeIf { it.isNotBlank() } ?: return null
                        seed = fresh
                        expiresAt = lastFetchAt - 5000L + (reply.ttlMs ?: 30000L)
                        return fresh
                    }
                    res.code == 429 && fourTwenties < 1 -> {
                        fourTwenties++
                        delay(2500)
                    }
                    else -> {
                        Log.e(TAG, "seed http ${res.code}")
                        return null
                    }
                }
            }
        }
    }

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

    // the site double encodes the title (their http client encodes an already
    // encoded value) and the extractors expect the leftover percent escaping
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
        // nashville and chicago match on the original title when it differs
        if ((city.slug == "nashville" || city.slug == "chicago") &&
            !request.originalTitle.isNullOrBlank() && request.originalTitle != request.title
        ) {
            parts.append("&altTitle=").append(titleOnWire(request.originalTitle))
        }
        parts.append("&seed=").append(java.net.URLEncoder.encode(seed, "UTF-8"))
        return "$STREAM_BASE/${city.slug}/sources?$parts"
    }

    // a 401 means the node knows a different seed so retry before pulling a new
    // one, a 429 cools down, one transport retry covers slow extractors
    suspend fun citySources(
        city: City,
        request: SourcesRequest,
        pool: SeedPool,
    ): MovySourcesReply? {
        var transportRetries = 1
        var staleSeedStrikes = 0
        var coolDowns = 0
        var serverRetries = 0
        for (attempt in 0 until 6) {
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
                        // marker mismatch, this node scrambled with another seed
                        staleSeedStrikes++
                        if (staleSeedStrikes >= 2) {
                            pool.drop()
                            staleSeedStrikes = 0
                        }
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
                    staleSeedStrikes++
                    if (staleSeedStrikes >= 3) {
                        pool.drop()
                        staleSeedStrikes = 0
                    }
                    delay(250)
                }
                code == 429 -> {
                    if (coolDowns >= 1) return null
                    coolDowns++
                    delay(2500)
                    pool.drop()
                }
                // extractor blew up upstream on this node, one more try often lands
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

package com.justplay

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.lagradost.api.Log
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

@JsonIgnoreProperties(ignoreUnknown = true)
internal data class MovySeedReply(
    val seed: String? = null,
    val ttlMs: Long? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
internal data class MovySource(
    val quality: String? = null,
    val url: String? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
internal data class MovySubtitle(
    val lang: String? = null,
    val language: String? = null,
    val url: String? = null,
    val type: String? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
internal data class MovySourcesReply(
    val sources: List<MovySource>? = null,
    val subtitles: List<MovySubtitle>? = null
)

internal object MovyCrypto {

    private const val GOLDEN = -1640531527
    private const val MAGIC_M = 109
    private const val MAGIC_V = 118
    private const val MAGIC_1 = 49

    private fun fmix(value: Int): Int {
        var v = value
        v = v xor (v ushr 16)
        v *= 0x85ebca6b.toInt()
        v = v xor (v ushr 13)
        v *= 0xc2b2ae35.toInt()
        v = v xor (v ushr 16)
        return v
    }

    private fun rotl(value: Int, shift: Int): Int {
        val s = shift and 31
        if (s == 0) return value
        return (value shl s) or (value ushr (32 - s))
    }

    private fun mod61(value: Int): Int = ((value.toLong() and 0xFFFFFFFFL) % 61L).toInt()

    private fun fnv1aMixed(text: String): Int {
        var hash = -2128831035
        for (ch in text) {
            hash = hash xor ch.code
            hash *= 0x1000193
        }
        return fmix(hash)
    }

    private fun toUint32(text: String): Int {
        val parsed = text.trim().toDoubleOrNull() ?: return 0
        if (parsed.isNaN() || parsed.isInfinite()) return 0
        val truncated = parsed.toLong()
        return (truncated and 0xFFFFFFFFL).toInt()
    }

    private class State(val slots: IntArray, val filled: BooleanArray, var acc: Int)

    private fun initState(seed: String, mediaId: String): State {
        val slots = IntArray(61)
        val filled = BooleanArray(61)
        var n = fmix(fnv1aMixed(seed) xor fmix(toUint32(mediaId) xor GOLDEN))
        for (round in 0 until 8) {
            val slot = mod61(n)
            n = rotl(n + GOLDEN, 7 + (7 and round))
            slots[slot] = n xor fmix(n)
            filled[slot] = true
            n = fmix(n + slot)
        }
        val acc = fmix(0xa5a5a5a5.toInt() xor n)
        return State(slots, filled, acc)
    }

    private fun nextWord(state: State, counter: Int): Int {
        val slot = mod61(state.acc)
        val known = state.filled[slot]
        val picked = if (known) state.slots[slot] else 0
        val salt = picked xor (GOLDEN * (counter + 1))
        val acc = state.acc
        val blended = if (known) acc or salt else acc xor salt
        val rotated = rotl(blended + acc, slot and 31) xor rotl(acc, 31 and (slot * 7))
        val word = fmix(rotated + GOLDEN)
        state.slots[slot] = word
        state.filled[slot] = true
        state.acc = word
        return word
    }

    private fun keystream(seed: String, mediaId: String, length: Int): ByteArray {
        val state = initState(seed, mediaId)
        val out = ByteArray(length)
        var index = 0
        var counter = 0
        while (index < length) {
            val word = nextWord(state, counter++)
            out[index++] = word.toByte()
            if (index < length) out[index++] = (word ushr 8).toByte()
            if (index < length) out[index++] = (word ushr 16).toByte()
            if (index < length) out[index++] = (word ushr 24).toByte()
        }
        return out
    }

    private fun decodeBase64Url(payload: String): ByteArray {
        var text = payload.replace("-", "+").replace("_", "/")
        text = text.trimEnd('=')
        while (text.length % 4 != 0) text += "="
        return Base64.getDecoder().decode(text)
    }

    fun decrypt(payload: String, seed: String, mediaId: String): String? {
        return try {
            val raw = decodeBase64Url(payload)
            if (raw.size <= 4) return null
            val mask = keystream(seed, mediaId, raw.size)
            val plain = ByteArray(raw.size)
            for (i in raw.indices) {
                plain[i] = (raw[i].toInt() xor mask[i].toInt()).toByte()
            }
            if (plain[0] != MAGIC_M.toByte() || plain[1] != MAGIC_V.toByte() ||
                plain[2] != MAGIC_M.toByte() || plain[3] != MAGIC_1.toByte()
            ) {
                return null
            }
            String(plain, 4, plain.size - 4, Charsets.UTF_8)
        } catch (_: Exception) {
            null
        }
    }
}

internal object MovySite {

    private const val DEFAULT_MAIN = "https://www.racz.to"
    private const val STREAM_BASE = "https://api.wecollege.net"
    private const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/155.0.0.0 Safari/537.36"

    @Volatile
    private var mainUrl: String = DEFAULT_MAIN

    private fun origin(): String {
        val scheme = mainUrl.substringBefore("://")
        val host = mainUrl.substringAfter("://").substringBefore('/')
        return if (host.startsWith("www.")) "$scheme://$host" else "$scheme://www.$host"
    }

    private fun baseHeaders(): Map<String, String> = mapOf(
        "User-Agent" to UA,
        "Accept" to "*/*",
        "Accept-Language" to "en-US,en;q=0.8",
        "Referer" to "${origin()}/",
        "Origin" to origin()
    )

    private fun playHeaders(): Map<String, String> = mapOf(
        "User-Agent" to UA,
        "Accept-Language" to "en-US,en;q=0.8",
        "Referer" to "${origin()}/",
        "Origin" to origin()
    )

    private suspend fun syncDomain() {
        if (mainUrl != DEFAULT_MAIN) return
        val candidates = listOf(
            FirebaseDomainHelper.getDomain("justplay_movy"),
            FirebaseDomainHelper.getDomain("movy")
        )
        candidates.firstOrNull { it?.startsWith("http") == true && !it.contains("movy.sx") }
            ?.let { mainUrl = it.trimEnd('/') }
    }

    private class City(val slug: String, val display: String, val langNote: String? = null)

    private val cities = listOf(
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
        City("cancun", "Cancun", "Spanish")
    )

    private class SeedPool(private val mediaId: String) {
        @Volatile
        private var seed: String? = null
        private var expiresAt = 0L
        private var lastFetchAt = 0L
        @Volatile
        private var nextAllowedAt = 0L
        private val mutex = Mutex()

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
            val logError = { msg: String -> Log.d("Movy", msg) }
            var failures = 0
            while (true) {
                val paceWait = lastFetchAt + 1000L - System.currentTimeMillis()
                if (paceWait > 0) delay(paceWait)
                val res = try {
                    app.get(
                        "$STREAM_BASE/seed?mediaId=$mediaId",
                        headers = baseHeaders(),
                        timeout = 15L
                    )
                } catch (e: Exception) {
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    lastFetchAt = System.currentTimeMillis()
                    failures++
                    if (failures >= 3) {
                        nextAllowedAt = System.currentTimeMillis() + 3000L
                        logError("seed fetch: ${e.message}")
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
                        } catch (_: Exception) {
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
                            logError("seed http ${res.code}")
                            return null
                        }
                        delay(1000L shl (failures - 1))
                    }
                    else -> {
                        nextAllowedAt = System.currentTimeMillis() + 3000L
                        logError("seed http ${res.code}")
                        return null
                    }
                }
            }
        }
    }

    private val seedPools = ConcurrentHashMap<String, SeedPool>()

    private fun poolFor(mediaId: String): SeedPool = seedPools.computeIfAbsent(mediaId) { SeedPool(it) }

    private fun titleOnWire(title: String): String {
        val once = java.net.URLEncoder.encode(title, "UTF-8").replace("+", "%20")
        return once.replace("%", "%25")
    }

    private fun buildUrl(
        city: City,
        mediaType: String,
        tmdbId: String,
        imdbId: String,
        title: String,
        year: String,
        season: Int,
        episode: Int,
        seed: String,
        germanTitle: String? = null,
        originalTitle: String? = null
    ): String {
        val parts = StringBuilder()
        parts.append("title=").append(titleOnWire(title))
        parts.append("&mediaType=").append(mediaType)
        parts.append("&year=").append(year)
        parts.append("&episodeId=").append(episode)
        parts.append("&seasonId=").append(season)
        parts.append("&tmdbId=").append(tmdbId)
        if (imdbId.isNotBlank()) parts.append("&imdbId=").append(imdbId)
        if (city.slug == "munich") parts.append("&language=german")
        if (city.slug == "berlin" && !germanTitle.isNullOrBlank()) {
            parts.append("&altTitle=").append(titleOnWire(germanTitle))
        }
        if ((city.slug == "nashville" || city.slug == "chicago") &&
            !originalTitle.isNullOrBlank() && originalTitle != title
        ) {
            parts.append("&altTitle=").append(titleOnWire(originalTitle))
        }
        parts.append("&seed=").append(java.net.URLEncoder.encode(seed, "UTF-8"))
        return "$STREAM_BASE/${city.slug}/sources?$parts"
    }

    private suspend fun citySources(
        city: City,
        mediaType: String,
        tmdbId: String,
        imdbId: String,
        title: String,
        year: String,
        season: Int,
        episode: Int,
        pool: SeedPool,
        germanTitle: String? = null,
        originalTitle: String? = null
    ): MovySourcesReply? {
        var transportRetries = 1
        var coolDowns = 0
        var serverRetries = 0
        repeat(8) {
            val seed = pool.current() ?: return null
            val url = buildUrl(
                city, mediaType, tmdbId, imdbId, title, year, season, episode, seed,
                germanTitle, originalTitle
            )
            val code: Int
            val body: String?
            try {
                val res = app.get(url, headers = baseHeaders(), timeout = 30L)
                code = res.code
                body = if (code == 200) res.text else null
            } catch (_: Exception) {
                if (transportRetries > 0) {
                    transportRetries--
                    delay(500)
                    return@repeat
                }
                return null
            }
            when {
                code == 200 && body != null -> {
                    val plain = MovyCrypto.decrypt(body, seed, tmdbId) ?: run {
                        pool.drop()
                        delay(250)
                        return@repeat
                    }
                    return try {
                        parseJson<MovySourcesReply>(plain)
                    } catch (_: Exception) {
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

    private fun qualityFromHeight(height: Int): Int = when {
        height >= 2160 -> Qualities.P2160.value
        height >= 1080 -> Qualities.P1080.value
        height >= 720 -> Qualities.P720.value
        height >= 480 -> Qualities.P480.value
        height >= 360 -> Qualities.P360.value
        else -> Qualities.Unknown.value
    }

    private fun qualityFromUrl(url: String): Int {
        val match = Regex("""[/\-._]s?(2160|1440|1080|720|576|480|360)p([/\-._]|$)""").find(url)
        return match?.groupValues?.get(1)?.toIntOrNull()?.let { qualityFromHeight(it) }
            ?: Qualities.Unknown.value
    }

    private fun qualityValue(quality: String, url: String = ""): Int {
        qualityFromUrl(url).takeIf { it != Qualities.Unknown.value }?.let { return it }
        val fromLabel = PlayNet.getIndexQuality(quality)
        if (fromLabel != Qualities.Unknown.value) return fromLabel
        return Regex("""(\d{3,4})x(\d{3,4})""").find(url)?.groupValues?.get(2)?.toIntOrNull()
            ?.let { qualityFromHeight(it) } ?: Qualities.Unknown.value
    }

    private suspend fun emitSubtitles(
        city: City,
        reply: MovySourcesReply,
        seenUrls: MutableSet<String>,
        seenLabels: MutableSet<String>,
        subtitleCallback: (SubtitleFile) -> Unit
    ) {
        reply.subtitles.orEmpty().forEach { sub ->
            val url = sub.url?.takeIf { it.startsWith("http") } ?: return@forEach
            val path = url.substringBefore('?').lowercase()
            val format = sub.type?.lowercase()
                ?: path.substringAfterLast('.', "").takeIf { it == "vtt" || it == "srt" }
                ?: return@forEach
            if (format != "vtt" && format != "srt") return@forEach
            var label = sub.language?.takeIf { it.isNotBlank() } ?: sub.lang ?: return@forEach
            val cut = label.indexOf(" - [")
            if (cut > 0) label = label.substring(0, cut).trim()
            if (!seenUrls.add(url)) return@forEach
            if (!seenLabels.add(label.lowercase())) {
                label = "$label (${city.display})"
            }
            try {
                subtitleCallback.invoke(newSubtitleFile(label, url) {
                    headers = playHeaders()
                })
            } catch (e: Exception) {
                Log.d("Movy", "subtitle emit: ${e.message}")
            }
        }
    }

    private suspend fun emitLinks(
        city: City,
        reply: MovySourcesReply,
        seenUrls: MutableSet<String>,
        callback: (ExtractorLink) -> Unit
    ) {
        reply.sources.orEmpty().forEach { source ->
            val url = source.url?.takeIf { it.startsWith("http") } ?: return@forEach
            val qualityLabel = source.quality.orEmpty().trim()
            if (qualityLabel.isEmpty()) return@forEach
            if (city.slug == "austin" && qualityLabel != "English") return@forEach
            if (!seenUrls.add(url)) return@forEach
            val info = buildString {
                append(qualityLabel)
                city.langNote?.let { append(' ').append(it) }
            }
            val type = when {
                url.substringBefore('?').lowercase().endsWith(".mpd") -> ExtractorLinkType.DASH
                url.contains("/mp4/") || url.substringBefore('?').lowercase().endsWith(".mp4") -> ExtractorLinkType.VIDEO
                else -> ExtractorLinkType.M3U8
            }
            val name = PlayLabels.buildLabel("movy", city.display, info)
            try {
                var qv = qualityValue(qualityLabel, url)
                if (qv == Qualities.Unknown.value && type == ExtractorLinkType.M3U8) {
                    val probed = PlayNet.playlistMaxHeight(url, playHeaders())
                    if (probed > 0) qv = qualityFromHeight(probed)
                }
                callback.invoke(
                    newExtractorLink("[Movy]", name, url, type) {
                        quality = qv
                        referer = "${origin()}/"
                        headers = playHeaders()
                    }
                )
            } catch (e: Exception) {
                Log.d("Movy", "link emit: ${e.message}")
            }
        }
    }

    private suspend fun germanTitle(mediaType: String, tmdbId: String, fallback: String): String? {
        val body = try {
            app.get(
                "https://db.wecollege.net/3/$mediaType/$tmdbId?language=en&append_to_response=translations",
                headers = baseHeaders(),
                timeout = 15L
            ).text
        } catch (e: Exception) {
            Log.d("Movy", "german title: ${e.message}")
            return null
        }
        return try {
            val translations = org.json.JSONObject(body)
                .optJSONObject("translations")?.optJSONArray("translations") ?: return null
            for (i in 0 until translations.length()) {
                val entry = translations.optJSONObject(i) ?: continue
                if (entry.optString("iso_639_1") != "de") continue
                val data = entry.optJSONObject("data") ?: continue
                val german = data.optString("title").ifBlank { data.optString("name") }
                return german.takeIf { it.isNotBlank() && it != fallback }
            }
            null
        } catch (e: Exception) {
            Log.d("Movy", "german title parse: ${e.message}")
            null
        }
    }

    suspend fun invoke(
        res: PlayLinkData,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        syncDomain()
        val tmdbId = res.id?.toString() ?: return
        val title = res.title?.takeIf { it.isNotBlank() } ?: return
        val mediaType = if (res.isMovie) "movie" else "tv"
        val imdbId = res.imdbId.orEmpty()
        val year = (res.matchYear ?: 0).toString()
        val season = res.season ?: 1
        val episode = res.episode ?: 1
        val pool = poolFor(tmdbId)

        val seenLinks = ConcurrentHashMap.newKeySet<String>()
        val seenSubUrls = ConcurrentHashMap.newKeySet<String>()
        val seenSubLabels = ConcurrentHashMap.newKeySet<String>()

        coroutineScope {
            val germanDeferred = async(Dispatchers.IO) { germanTitle(mediaType, tmdbId, title) }
            cities.map { city ->
                async(Dispatchers.IO) {
                    val german = if (city.slug == "berlin") germanDeferred.await() else null
                    val reply = citySources(
                        city, mediaType, tmdbId, imdbId, title, year, season, episode, pool,
                        germanTitle = german,
                        originalTitle = res.orgTitle
                    ) ?: return@async
                    emitSubtitles(city, reply, seenSubUrls, seenSubLabels, subtitleCallback)
                    emitLinks(city, reply, seenLinks, callback)
                }
            }.awaitAll()
        }
    }
}

package com.justplay

import android.util.Base64
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ArrayNode
import com.fasterxml.jackson.databind.node.ObjectNode
import com.lagradost.api.Log
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import java.net.URLEncoder
import java.security.MessageDigest

@JsonIgnoreProperties(ignoreUnknown = true)
internal data class Play4uSearchPage(
    val ok: Boolean? = false,
    val items: List<Play4uSearchItem> = emptyList()
)

@JsonIgnoreProperties(ignoreUnknown = true)
internal data class Play4uSearchItem(
    val title: String? = null,
    val year: String? = null,
    val media_type: String? = null,
    val watch: String? = null,
    val imdb_id: String? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
internal data class Play4uPlayPayload(
    val ok: Boolean? = false,
    val movie: Play4uMovieMeta? = null,
    val item: Play4uPlayItem? = null,
    val streams: List<Play4uPlayStream> = emptyList(),
    val rv: List<String> = emptyList(),
    val k: Play4uLockBox? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
internal data class Play4uLockBox(
    val v: Int? = null,
    val s: String? = null,
    val c: String? = null,
    val m: Int? = null,
    val b: String? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
internal data class Play4uPlayItem(
    val video_url: String? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
internal data class Play4uMovieMeta(
    val title: String? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
internal data class Play4uPlayStream(
    val label: String? = null,
    val m3u8_url: String? = null,
    val m3u8_path: String? = null,
    val domain_name: String? = null,
    val languages: List<Play4uAudioLang>? = null,
    val qualities: List<Play4uQuality>? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
internal data class Play4uAudioLang(
    val name: String? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
internal data class Play4uQuality(
    val slug: String? = null,
    val height: Int? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
internal data class Play4uSeriesPayload(
    val key: String? = null,
    val slug: String? = null,
    val imdb_id: String? = null,
    val root: String? = null,
    val path_style: String? = null,
    val seasons: Map<String, Play4uSeasonInfo> = emptyMap()
) {
    fun episodePath(season: Int, episode: Int): String? {
        val id = slug ?: imdb_id ?: key ?: return null
        return if (path_style == "tt") {
            "/$id?s=$season&ep=$episode"
        } else {
            val base = root?.trimEnd('/') ?: "/series"
            "$base/$id/s-${season.toString().padStart(2, '0')}/ep-${episode.toString().padStart(2, '0')}"
        }
    }
}

@JsonIgnoreProperties(ignoreUnknown = true)
internal data class Play4uSeasonInfo(
    val number: Int? = null,
    val episodes: Map<String, Play4uEpisodeInfo> = emptyMap()
)

@JsonIgnoreProperties(ignoreUnknown = true)
internal data class Play4uEpisodeInfo(
    val number: Int? = null,
    val hls: String? = null,
    val languages: List<Play4uAudioLang>? = null,
    val qualities: List<Play4uQuality>? = null
)

internal object Play4uSite {

    private const val TAG = "Play4uSite"
    private const val DEFAULT_MAIN = "https://play4u.org"
    private const val SEAL_PREFIX = "pa!~"
    private const val DEFAULT_SEAL_KEY = "pa4u-stream-seal-v1"
    private const val LOCK_SALT =
        "f7329be5140bfa12d1865b74cb5b39a310bf83344e86a977dce89065d549f926"

    private val lockMapper = ObjectMapper()

    @Volatile
    private var domainOverride: String? = null

    private suspend fun base(): String {
        domainOverride?.let { return it }
        val remote = FirebaseDomainHelper.getDomain("justplay_play4u")
            ?: FirebaseDomainHelper.getDomain("play4u")
        if (remote != null) {
            val trimmed = remote.trimEnd('/')
            domainOverride = trimmed
            return trimmed
        }
        return DEFAULT_MAIN
    }

    private fun apiHeaders(base: String): Map<String, String> = mapOf(
        "User-Agent" to PLAY_UA,
        "Accept" to "application/json, text/html;q=0.9, */*;q=0.8",
        "Referer" to "$base/"
    )

    private fun playHeaders(base: String): Map<String, String> = mapOf(
        "Referer" to "$base/",
        "Origin" to base
    )

    private fun unseal(value: String?, key: String): String {
        if (value.isNullOrBlank()) return ""
        if (!value.startsWith(SEAL_PREFIX)) return value
        var b64 = value.substring(SEAL_PREFIX.length)
            .replace("-", "+")
            .replace("_", "/")
        when (b64.length % 4) {
            1 -> return ""
            2 -> b64 += "=="
            3 -> b64 += "="
        }
        return try {
            val raw = Base64.decode(b64, Base64.NO_WRAP)
            val kb = key.toByteArray(Charsets.UTF_8)
            val out = StringBuilder(raw.size)
            for (i in raw.indices) {
                out.append(((raw[i].toInt() and 0xFF) xor (kb[i % kb.size].toInt() and 0xFF)).toChar())
            }
            val text = out.toString()
            if (text.isEmpty() || text.any { it < ' ' || it > '~' }) "" else text
        } catch (_: IllegalArgumentException) {
            ""
        }
    }

    private val sealKeyPattern = Regex("""window\.__PA_SEAL_KEY__\s*=\s*"([^"]*)"""")

    private fun sealKeyOf(html: String): String =
        sealKeyPattern.find(html)?.groupValues?.get(1)?.takeIf { it.isNotBlank() }
            ?: DEFAULT_SEAL_KEY

    private fun extractVar(html: String, name: String): String? {
        val marker = "window.$name = "
        val at = html.indexOf(marker)
        if (at < 0) return null
        var start = html.indexOf('=', at) + 1
        while (start < html.length && html[start].isWhitespace()) start++
        if (start >= html.length || html[start] != '{') return null
        var depth = 0
        var inString = false
        var escaped = false
        for (i in start until html.length) {
            val c = html[i]
            if (escaped) {
                escaped = false
                continue
            }
            when (c) {
                '\\' -> escaped = true
                '"' -> inString = !inString
                '{', '[' -> if (!inString) depth++
                '}', ']' -> if (!inString) {
                    depth--
                    if (depth == 0) return html.substring(start, i + 1)
                }
            }
        }
        return null
    }

    private fun playVar(html: String): Play4uPlayPayload? =
        extractVar(html, "__PA_PLAY__")?.let {
            try {
                parseJson<Play4uPlayPayload>(it)
            } catch (_: Exception) {
                null
            }
        }

    private fun seriesVar(html: String): Play4uSeriesPayload? =
        extractVar(html, "__PA_SERIES__")?.let {
            try {
                parseJson<Play4uSeriesPayload>(it)
            } catch (_: Exception) {
                null
            }
        }

    private fun sha256(bytes: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(bytes)

    private fun hexToBytes(hex: String?): ByteArray? {
        val text = hex?.trim() ?: return null
        if (text.isEmpty() || text.length % 2 != 0) return null
        return try {
            ByteArray(text.length / 2) { i -> text.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
        } catch (_: NumberFormatException) {
            null
        }
    }

    private fun writeDecimal(buffer: ByteArray, offset: Int, value: Int): Int {
        if (value == 0) {
            buffer[offset] = '0'.code.toByte()
            return 1
        }
        var digits = 0
        var probe = value
        while (probe > 0) {
            digits++
            probe /= 10
        }
        var rest = value
        for (i in digits - 1 downTo 0) {
            buffer[offset + i] = ('0'.code + rest % 10).toByte()
            rest /= 10
        }
        return digits
    }

    private fun solveLock(box: Play4uLockBox): Int? {
        val prefix = (box.s ?: return null).toByteArray(Charsets.UTF_8)
        val target = hexToBytes(box.c) ?: return null
        val limit = box.m ?: return null
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(prefix.size + 10)
        prefix.copyInto(buffer)
        for (n in 0..limit) {
            val length = prefix.size + writeDecimal(buffer, prefix.size, n)
            digest.update(buffer, 0, length)
            if (digest.digest().contentEquals(target)) return n
        }
        return null
    }

    private fun readTree(json: String): JsonNode? = try {
        lockMapper.readTree(json)
    } catch (e: Exception) {
        Log.d(TAG, "json: ${e.message}")
        null
    }

    private fun unlock(box: Play4uLockBox?): List<Pair<List<JsonNode>, JsonNode>> {
        if (box == null || box.v != 2) return emptyList()
        val solution = solveLock(box) ?: return emptyList()
        val encoded = box.b ?: return emptyList()
        val data = try {
            java.util.Base64.getDecoder().decode(encoded)
        } catch (_: IllegalArgumentException) {
            return emptyList()
        }
        val key = sha256("${box.s}:$solution:$LOCK_SALT".toByteArray(Charsets.UTF_8))
        val plain = ByteArray(data.size)
        var block = 0
        while (block * 32 < data.size) {
            val index = ByteArray(4) { i -> (block ushr (24 - i * 8)).toByte() }
            val mask = sha256(key + index)
            for (i in 0 until 32) {
                val at = block * 32 + i
                if (at >= data.size) break
                plain[at] = (data[at].toInt() xor mask[i].toInt()).toByte()
            }
            block++
        }
        var end = plain.size
        while (end > 0 && plain[end - 1].toInt() == 0) end--
        val tree = readTree(String(plain, 0, end, Charsets.UTF_8)) as? ArrayNode ?: return emptyList()
        return tree.mapNotNull { entry ->
            if (entry !is ArrayNode || entry.size() != 2 || !entry[0].isArray) return@mapNotNull null
            entry[0].toList() to entry[1]
        }
    }

    private fun child(node: JsonNode, step: JsonNode, next: JsonNode): JsonNode? {
        if (node is ObjectNode) {
            val name = step.asText()
            val existing = node.get(name)
            if (existing != null && !existing.isNull) return existing
            val created: JsonNode =
                if (next.isNumber) lockMapper.createArrayNode() else lockMapper.createObjectNode()
            node.set<JsonNode>(name, created)
            return created
        }
        if (node is ArrayNode) {
            val index = step.asInt()
            while (node.size() <= index) node.addNull()
            val existing = node.get(index)
            if (existing != null && !existing.isNull) return existing
            val created: JsonNode =
                if (next.isNumber) lockMapper.createArrayNode() else lockMapper.createObjectNode()
            node.set(index, created)
            return created
        }
        return null
    }

    private fun applyPatches(
        json: String,
        patches: List<Pair<List<JsonNode>, JsonNode>>,
        root: String
    ): String {
        if (patches.isEmpty()) return json
        val tree = readTree(json) ?: return json
        for ((path, value) in patches) {
            if (path.isEmpty() || path[0].asText() != root) continue
            var node: JsonNode? = tree
            for (i in 1 until path.size - 1) {
                node = child(node ?: break, path[i], path[i + 1])
            }
            when (val target = node) {
                is ObjectNode -> target.set<JsonNode>(path.last().asText(), value)
                is ArrayNode -> {
                    val index = path.last().asInt()
                    while (target.size() <= index) target.addNull()
                    target.set(index, value)
                }
                else -> {}
            }
        }
        return lockMapper.writeValueAsString(tree)
    }

    internal data class Unlocked(
        val play: Play4uPlayPayload?,
        val series: Play4uSeriesPayload?
    )

    private inline fun <reified T : Any> parseOrNull(json: String): T? = try {
        parseJson<T>(json)
    } catch (_: Exception) {
        null
    }

    private fun unlockedVars(html: String): Unlocked {
        val playJson = extractVar(html, "__PA_PLAY__")
        val seriesJson = extractVar(html, "__PA_SERIES__")
        val rawPlay = playJson?.let { parseOrNull<Play4uPlayPayload>(it) }
        val patches = unlock(rawPlay?.k)
        val play = playJson?.let { parseOrNull<Play4uPlayPayload>(applyPatches(it, patches, "p")) }
        val series = seriesJson?.let { parseOrNull<Play4uSeriesPayload>(applyPatches(it, patches, "c")) }
        return Unlocked(play, series)
    }

    private suspend fun fetchPage(url: String, base: String): String? {
        return try {
            val res = app.get(url, headers = apiHeaders(base), timeout = 25L)
            if (res.isSuccessful) res.text else null
        } catch (e: Exception) {
            Log.d(TAG, "page $url: ${e.message}")
            null
        }
    }

    private suspend fun searchItems(query: String, base: String): List<Play4uSearchItem> {
        val url = "$base/api/search.php?q=${URLEncoder.encode(query, "UTF-8")}&page=1&per_page=40"
        return try {
            val res = app.get(url, headers = apiHeaders(base), timeout = 20L)
            if (!res.isSuccessful) return emptyList()
            parseJson<Play4uSearchPage>(res.text).items
        } catch (_: Exception) {
            emptyList()
        }
    }

    private val titleYearTail = Regex("""\s*\((19|20)\d{2}\)\s*$""")

    private fun cleanTitle(title: String?): String =
        (title ?: "").replace(titleYearTail, "").trim()

    private fun yearOk(item: Play4uSearchItem, want: Int?): Boolean {
        if (want == null) return true
        val year = item.year?.take(4)?.toIntOrNull() ?: return true
        return kotlin.math.abs(year - want) <= 1
    }

    private fun typeOk(item: Play4uSearchItem, wantSeries: Boolean): Boolean = when (item.media_type) {
        "series" -> wantSeries
        "movie" -> !wantSeries
        else -> true
    }

    private fun isMoviePage(html: String): Boolean {
        val play = playVar(html) ?: return false
        return play.ok == true && play.movie != null
    }

    private fun isSeriesPage(html: String): Boolean = seriesVar(html) != null

    private suspend fun resolvePage(
        res: PlayLinkData,
        base: String
    ): String? {
        val wantSeries = res.season != null

        val imdb = res.imdbId?.takeIf { it.startsWith("tt") && it.length > 2 }
        if (imdb != null) {
            val direct = if (wantSeries) "$base/series/$imdb" else "$base/watch/$imdb"
            val html = fetchPage(direct, base)
            if (html != null) {
                val payload = if (wantSeries) isSeriesPage(html) else isMoviePage(html)
                if (payload) return html
            }
        }

        val title = res.title?.takeIf { it.isNotBlank() } ?: return null
        for (query in PlayNet.searchQueries(res)) {
            val hits = searchItems(query, base)
            if (hits.isEmpty()) continue
            val wanted = PlayNet.normalizeTitle(title)
            val candidates = hits
                .filter { typeOk(it, wantSeries) }
                .filter { PlayNet.titleMatches(cleanTitle(it.title), title) }
            val pool = candidates.filter { yearOk(it, res.matchYear) }.ifEmpty { candidates }
            val ranked = pool.sortedByDescending {
                PlayNet.normalizeTitle(cleanTitle(it.title)) == wanted
            }
            for (item in ranked.take(3)) {
                val watch = item.watch?.takeIf { it.startsWith("/") } ?: continue
                val html = fetchPage("$base$watch", base) ?: continue
                val payload = if (wantSeries) isSeriesPage(html) else isMoviePage(html)
                if (payload) return html
            }
        }
        return null
    }

    private fun maxHeight(list: List<Play4uQuality>?): Int? {
        return list.orEmpty()
            .mapNotNull { q ->
                q.height ?: q.slug?.removeSuffix("p")?.takeIf { it.all(Char::isDigit) }?.toIntOrNull()
            }
            .maxOrNull()
    }

    private fun audioLabel(list: List<Play4uAudioLang>?): String? =
        list.orEmpty()
            .mapNotNull { it.name?.takeIf { name -> name.isNotBlank() } }
            .joinToString("/")
            .takeIf { it.isNotBlank() }

    private fun usableLink(raw: String, base: String): String? = when {
        raw.startsWith("https://") || raw.startsWith("http://") -> raw
        raw.startsWith("//") -> "https:$raw"
        raw.startsWith("/") -> "$base$raw"
        else -> null
    }

    private suspend fun emit(
        server: String,
        info: String,
        quality: Int?,
        url: String,
        base: String,
        callback: (ExtractorLink) -> Unit
    ) {
        val name = PlayLabels.buildLabel("play4u", server, info)
        callback.invoke(
            newExtractorLink("[Play4u]", name, url, ExtractorLinkType.M3U8) {
                this.quality = quality ?: Qualities.Unknown.value
                this.headers = playHeaders(base)
            }
        )
    }

    private fun mirrors(url: String, hosts: List<String>): List<String> {
        if (hosts.isEmpty()) return emptyList()
        val rest = url.removePrefix("https://").removePrefix("http://")
        val host = rest.substringBefore('/')
        val path = rest.substringAfter('/', "")
        if (host.isEmpty() || path.isEmpty()) return emptyList()
        return hosts.mapNotNull { raw ->
            val alt = raw.removePrefix("https://").removePrefix("http://").trimEnd('/')
            if (alt.isEmpty() || alt == host) null else "https://$alt/$path"
        }.distinct()
    }

    private suspend fun emitStreams(
        play: Play4uPlayPayload,
        sealKey: String,
        base: String,
        callback: (ExtractorLink) -> Unit
    ) {
        var emitted = false
        for (stream in play.streams) {

            val link = usableLink(unseal(stream.m3u8_url, sealKey), base)
                ?: stream.let {
                    val host = it.domain_name?.takeIf { d -> d.isNotBlank() }
                    val path = it.m3u8_path?.takeIf { p -> p.startsWith("/") }
                    if (host != null && path != null) "https://$host$path" else null
                }
            if (link == null) continue
            val server = stream.label?.takeIf { it.isNotBlank() } ?: "Play4u"
            val quality = maxHeight(stream.qualities)
            val info = listOfNotNull(
                quality?.let { "${it}p" },
                audioLabel(stream.languages)
            ).joinToString(" ")
            emit(server, info, quality, link, base, callback)
            mirrors(link, play.rv).forEachIndexed { index, mirror ->
                emit("$server Mirror ${index + 2}", info, quality, mirror, base, callback)
            }
            emitted = true
        }
        if (!emitted) {
            val link = usableLink(unseal(play.item?.video_url, sealKey), base) ?: return
            emit("Play4u", "", null, link, base, callback)
            mirrors(link, play.rv).forEachIndexed { index, mirror ->
                emit("Play4u Mirror ${index + 2}", "", null, mirror, base, callback)
            }
        }
    }

    private suspend fun emitEpisode(
        vars: Unlocked,
        sealKey: String,
        res: PlayLinkData,
        base: String,
        callback: (ExtractorLink) -> Unit
    ) {
        val series = vars.series ?: return
        val seasonNo = res.season ?: 1
        val episodeNo = res.episode ?: 1

        val season = series.seasons.entries.firstOrNull { (key, s) ->
            s.number == seasonNo || key.toIntOrNull() == seasonNo
        }?.value ?: series.seasons.values.singleOrNull()
        val episode = season?.episodes?.values?.firstOrNull { it.number == episodeNo }
        var hls = episode?.hls
        var key = sealKey
        if (hls.isNullOrBlank()) {
            val path = series.episodePath(seasonNo, episodeNo) ?: return
            val episodeHtml = fetchPage("$base$path", base) ?: return
            key = sealKeyOf(episodeHtml)
            val episodeVars = unlockedVars(episodeHtml)
            hls = episodeVars.series?.seasons?.entries?.firstOrNull { (k, s) ->
                s.number == seasonNo || k.toIntOrNull() == seasonNo
            }?.value?.episodes?.values?.firstOrNull { it.number == episodeNo }?.hls
                ?: episodeVars.play?.streams?.firstOrNull()?.m3u8_url
                ?: episodeVars.play?.item?.video_url
        }
        val link = usableLink(unseal(hls, key), base) ?: return
        val quality = maxHeight(episode?.qualities)
        val info = listOfNotNull(
            quality?.let { "${it}p" },
            audioLabel(episode?.languages)
        ).joinToString(" ")
        emit("Play4u", info, quality, link, base, callback)
    }

    suspend fun invoke(
        res: PlayLinkData,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        try {
            val base = base()
            val html = resolvePage(res, base) ?: return
            val sealKey = sealKeyOf(html)
            val vars = unlockedVars(html)
            if (res.season != null) {
                emitEpisode(vars, sealKey, res, base, callback)
            } else {
                val play = vars.play ?: return
                if (play.ok != true || play.movie == null) return
                emitStreams(play, sealKey, base, callback)
            }
        } catch (e: Exception) {
            Log.d(TAG, "invoke: ${e.message}")
        }
    }
}

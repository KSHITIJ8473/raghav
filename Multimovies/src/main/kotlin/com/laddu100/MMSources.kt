package com.laddu100

import com.lagradost.api.Log
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.delay
import org.json.JSONObject

object MMVidout {

    private const val TAG = "MM_Vidout"

    private const val RAW = "https://raw.githubusercontent.com/Watchout2025/api/refs/heads/main"

    private suspend fun addLink(url: String, label: String, callback: (ExtractorLink) -> Unit) {
        callback(
            newExtractorLink(label, label, url, type = ExtractorLinkType.M3U8) {
                this.headers = mapOf("Referer" to "https://vidout.pages.dev/")
            }
        )
    }

    suspend fun resolve(
        tmdbId: String,
        isTv: Boolean,
        season: Int?,
        episode: Int?,
        labelPrefix: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        var added = false
        if (!isTv) {
            val url = MMNet.get("$RAW/hls/movie/$tmdbId", referer = "https://vidout.pages.dev/")
                ?.trim()
            if (!url.isNullOrBlank() && url.startsWith("http")) {
                addLink(url, "$labelPrefix Vidout", callback)
                added = true
            }
            val subsBody = MMNet.get("$RAW/sub/movie/$tmdbId/subtitles.json", referer = "https://vidout.pages.dev/")
            if (!subsBody.isNullOrBlank()) {
                try {
                    val subs = JSONObject(subsBody).optJSONObject("subtitles")
                    if (subs != null) {
                        for (lang in subs.keys()) {
                            val subUrl = subs.optString(lang)
                            if (subUrl.isNotBlank()) {
                                subtitleCallback(SubtitleFile(lang, subUrl))
                            }
                        }
                    }
                } catch (e: Exception) {
                    Log.d(TAG, "subs: ${e.message}")
                }
            }
        } else if (season != null) {
            val body = MMNet.get("$RAW/hls/tv/$tmdbId/S$season.json", referer = "https://vidout.pages.dev/")
            if (!body.isNullOrBlank()) {
                val map = try {
                    JSONObject(body)
                } catch (e: Exception) {
                    Log.d(TAG, "tv map: ${e.message}")
                    null
                }
                if (map != null) {
                    val key = episode?.toString()
                    val url = key?.let { map.optString(it) }
                    if (!url.isNullOrBlank() && url.startsWith("http")) {
                        addLink(url, "$labelPrefix Vidout", callback)
                        added = true
                    }
                }
            }
        }
        return added
    }
}

object MMVidsync {
    suspend fun resolve(
        url: String,
        label: String,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val html = MMNet.get(url, referer = MMSite.referer) ?: return false
        val urls = Regex("https?://[^\"'\\s\\\\]+\\.m3u8[^\"'\\s\\\\]*")
            .findAll(html)
            .map { MMNet.deEsc(it.groupValues.first()) }
            .toSet()
        for (u in urls) {
            callback(newExtractorLink(label, label, u, type = ExtractorLinkType.M3U8))
        }
        return urls.isNotEmpty()
    }
}

object MMVidrift {

    private const val TAG = "MM_Vidrift"
    private const val ORIGIN = "https://embed.vidrift.net"

    private fun embedHeaders(referer: String): Map<String, String> = mapOf(
        "User-Agent" to MMNet.UA,
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8",
        "Accept-Language" to "en-US,en;q=0.9",
        "Referer" to referer,
        "Sec-Fetch-Dest" to "iframe",
        "Sec-Fetch-Mode" to "navigate",
        "Sec-Fetch-Site" to "cross-site",
    )

    private fun extractJsonObject(html: String, marker: String): String? {
        val start = html.indexOf(marker)
        if (start < 0) return null
        val braceStart = html.indexOf('{', start)
        if (braceStart < 0) return null
        var depth = 0
        var inString = false
        var escaped = false
        for (i in braceStart until html.length) {
            val ch = html[i]
            if (escaped) {
                escaped = false
                continue
            }
            when {
                ch == '\\' && inString -> escaped = true
                ch == '"' -> inString = !inString
                ch == '{' && !inString -> depth++
                ch == '}' && !inString -> {
                    depth--
                    if (depth == 0) return html.substring(braceStart, i + 1)
                }
            }
        }
        return null
    }

    private suspend fun addSubs(
        arr: org.json.JSONArray?,
        subtitleCallback: (SubtitleFile) -> Unit
    ) {
        if (arr == null) return
        for (i in 0 until arr.length()) {
            val sub = arr.optJSONObject(i) ?: continue
            val url = sub.optString("url")
            if (!url.startsWith("http")) continue
            val lang = sub.optString("lang").ifBlank { "en" }
            subtitleCallback(SubtitleFile(lang, url))
        }
    }

    suspend fun resolve(
        embedUrl: String,
        labelPrefix: String,
        subtitleCallback: (SubtitleFile) -> Unit = {},
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val html = try {
            app.get(embedUrl, headers = embedHeaders(MMSite.referer), timeout = 20_000L).text
        } catch (e: Exception) {
            Log.d(TAG, "embed: ${e.message}")
            return false
        }
        val raw = extractJsonObject(html, "embedMeta") ?: return false
        val meta = try {
            JSONObject(raw)
        } catch (e: Exception) {
            Log.d(TAG, "meta: ${e.message}")
            return false
        }

        var added = false
        val streamHeaders = mapOf("Referer" to "$ORIGIN/")
        val streams = meta.optJSONArray("orionStreams")
        if (streams != null) {
            for (i in 0 until streams.length()) {
                val s = streams.optJSONObject(i) ?: continue
                var url = s.optString("url").ifBlank { s.optString("proxyUrl") }
                if (url.isBlank()) continue
                if (url.startsWith("/")) url = "$ORIGIN$url"
                if (!url.startsWith("http")) continue
                val name = s.optString("name").ifBlank { "Orion" }
                val quality = s.optString("quality").ifBlank { "HD" }
                callback(
                    newExtractorLink(
                        "$labelPrefix Vidrift",
                        "$labelPrefix Vidrift $name $quality",
                        url,
                        type = ExtractorLinkType.VIDEO,
                    ) {
                        this.headers = streamHeaders
                    }
                )
                added = true
                if (s.optString("subtitleListUrl").startsWith("/")) {
                    val subs = MMNet.get("$ORIGIN${s.optString("subtitleListUrl")}", referer = "$ORIGIN/")
                    if (!subs.isNullOrBlank()) {
                        try {
                            addSubs(JSONObject(subs).optJSONArray("tracks"), subtitleCallback)
                        } catch (e: Exception) {
                            Log.d(TAG, "orion subs: ${e.message}")
                        }
                    }
                }
            }
        }
        for (key in listOf("bigbangUrl", "bigbangFallback")) {
            val url = meta.optString(key)
            if (!url.startsWith("http")) continue
            val tag = if (key == "bigbangUrl") "BigBang 1" else "BigBang 2"
            callback(
                newExtractorLink(
                    "$labelPrefix Vidrift",
                    "$labelPrefix Vidrift $tag",
                    MMVidriftProxy.register(url) ?: url,
                    type = ExtractorLinkType.M3U8,
                ) {
                    this.headers = streamHeaders
                }
            )
            added = true
        }
        addSubs(meta.optJSONArray("bigbangSubtitles"), subtitleCallback)
        for (key in listOf("evionUrl", "vexonUrl", "selfhostUrl")) {
            val url = meta.optString(key)
            if (!url.startsWith("http")) continue
            callback(
                newExtractorLink(
                    "$labelPrefix Vidrift",
                    "$labelPrefix Vidrift ${key.removeSuffix("Url").replaceFirstChar { it.uppercase() }}",
                    url,
                    type = ExtractorLinkType.M3U8,
                ) {
                    this.headers = streamHeaders
                }
            )
            added = true
        }
        return added
    }
}

object MMBingr {

    private const val TAG = "MM_Bingr"

    private data class Server(val id: String, val name: String)

    private val servers = listOf(
        Server("s40", "Aphelion"),
        Server("s70", "Polaris"),
        Server("s62", "Bastion"),
        Server("s63", "Hallyu"),
        Server("s30", "Nova"),
        Server("s60", "Vertex"),
        Server("s61", "Corvus"),
        Server("s31", "Orion"),
        Server("s3", "Edmunds"),
    )

    private const val API = "https://api.bingr.one"

    private suspend fun call(
        server: Server,
        isTv: Boolean,
        id: String,
        title: String,
        year: String?,
        season: Int?,
        episode: Int?,
    ): JSONObject? {
        if (server.id == "s40" && isTv && season != null && episode != null) {
            val body = MMNet.get(
                "$API/stream/aphelion-tv/$id/$season/$episode",
                referer = "https://bingr.one/",
            ) ?: return null
            return try {
                JSONObject(body)
            } catch (e: Exception) {
                Log.d(TAG, "aphelion: ${e.message}")
                null
            }
        }
        val query = JSONObject().put("title", title)
        if (!year.isNullOrBlank()) query.put("year", year)
        if (isTv && season != null) query.put("season", season)
        if (isTv && episode != null) query.put("episode", episode)
        val body = JSONObject()
            .put("srv", server.id)
            .put("t", if (isTv) "tv" else "movie")
            .put("id", id)
            .put("query", query)
        val resp = MMNet.postJson(
            "$API/stream",
            body.toString(),
            referer = "https://bingr.one/",
            extraHeaders = mapOf("Origin" to "https://bingr.one"),
        ) ?: return null
        if (resp.first != 200) return null
        return try {
            JSONObject(resp.second)
        } catch (e: Exception) {
            Log.d(TAG, "${server.id}: ${e.message}")
            null
        }
    }

    private suspend fun addSubtitles(
        root: JSONObject,
        subtitleCallback: (SubtitleFile) -> Unit,
    ) {
        val subs = root.optJSONArray("subtitles") ?: return
        for (i in 0 until subs.length()) {
            val sub = subs.optJSONObject(i) ?: continue
            val url = sub.optString("url")
            if (url.isBlank()) continue
            val lang = sub.optString("lang").ifBlank { sub.optString("label").ifBlank { "en" } }
            subtitleCallback(SubtitleFile(lang, url))
        }
    }

    suspend fun resolve(
        isTv: Boolean,
        id: String,
        title: String,
        year: String?,
        season: Int?,
        episode: Int?,
        labelPrefix: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        var any = false
        for (server in servers) {
            val root = try {
                call(server, isTv, id, title, year, season, episode)
            } catch (e: Exception) {
                Log.e(TAG, "${server.name}: ${e.message}")
                null
            } ?: continue
            val sources = root.optJSONArray("sources") ?: continue
            for (i in 0 until sources.length()) {
                val src = sources.optJSONObject(i) ?: continue
                val url = src.optString("url")
                if (url.isBlank()) continue
                val quality = src.optString("quality").ifBlank { "HD" }
                callback(
                    newExtractorLink(
                        "$labelPrefix ${server.name}",
                        "$labelPrefix ${server.name} $quality",
                        url,
                        type = ExtractorLinkType.M3U8,
                    )
                )
                any = true
            }
            addSubtitles(root, subtitleCallback)
        }
        return any
    }
}

object MMFilmu {

    private const val TAG = "MM_Filmu"

    private const val HOST = "https://embed.filmu.in"

    private suspend fun addSource(
        url: String,
        quality: String,
        label: String,
        callback: (ExtractorLink) -> Unit,
    ) {
        callback(
            newExtractorLink(
                label,
                "$label $quality",
                url,
                type = ExtractorLinkType.M3U8,
            )
        )
    }

    private fun addSubtitles(
        root: JSONObject,
        subtitleCallback: (SubtitleFile) -> Unit,
    ) {
        val subs = root.optJSONArray("subtitles") ?: return
        for (i in 0 until subs.length()) {
            val sub = subs.optJSONObject(i) ?: continue
            val url = sub.optString("url")
            if (url.isBlank()) continue
            val lang = sub.optString("lang").ifBlank { "en" }
            subtitleCallback(SubtitleFile(lang, url))
        }
    }

    suspend fun resolve(
        isTv: Boolean,
        tmdbId: String,
        season: Int?,
        episode: Int?,
        labelPrefix: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val path = if (isTv) {
            if (season == null || episode == null) return false
            "$HOST/api/singularity-tv?tmdb=$tmdbId&s=$season&e=$episode"
        } else {
            "$HOST/api/singularity-movie?id=$tmdbId"
        }
        val referer = if (isTv) "$HOST/tv/$tmdbId/$season/$episode" else "$HOST/movie/$tmdbId"
        val body = MMNet.get(path, referer = referer) ?: return false
        val root = try {
            JSONObject(body)
        } catch (e: Exception) {
            Log.d(TAG, "json: ${e.message}")
            return false
        }

        var any = false
        val sources = root.optJSONArray("sources")
        if (sources != null) {
            val base = root.optString("_base")
            for (i in 0 until sources.length()) {
                val src = sources.optJSONObject(i) ?: continue
                var url = src.optString("url")
                if (url.isBlank()) continue
                if (!url.startsWith("http") && base.isNotBlank()) url = MMNet.abs(base, url)
                if (!url.startsWith("http")) continue
                addSource(url, src.optString("quality").ifBlank { "1080p" }, "$labelPrefix Filmu", callback)
                any = true
            }
            addSubtitles(root, subtitleCallback)
        }
        if (!any) {
            val single = root.optString("url").ifBlank {
                if (root.optBoolean("multilingual")) root.optString("multilingual_url") else ""
            }
            if (single.startsWith("http")) {
                addSource(single, root.optString("quality").ifBlank { "1080p" }, "$labelPrefix Filmu", callback)
                addSubtitles(root, subtitleCallback)
                any = true
            } else {
                val m3u8Path = root.optString("m3u8_path")
                val base = root.optString("_base")
                if (m3u8Path.isNotBlank() && base.isNotBlank()) {
                    addSource(
                        MMNet.abs(base, m3u8Path),
                        root.optString("quality").ifBlank { "1080p" },
                        "$labelPrefix Filmu",
                        callback,
                    )
                    any = true
                }
            }
        }
        return any
    }
}

object MMVidbolt {

    private const val TAG = "MM_Vidbolt"

    private const val HOST = "https://vidbolt.xyz"

    private val servers = listOf(
        "orion", "callisto", "luna", "quantum", "vega",
        "dracula", "stray", "titan", "atlas", "lyra",
    )

    private fun apiHeaders(): Map<String, String> = mapOf(
        "User-Agent" to MMNet.UA,
        "Accept" to "application/json, text/plain, */*",
        "Referer" to "$HOST/",
        "Sec-Fetch-Dest" to "empty",
        "Sec-Fetch-Mode" to "cors",
        "Sec-Fetch-Site" to "same-origin",
    )

    private suspend fun fetchStream(path: String): JSONObject? {
        val body = try {
            app.get("$HOST/api/resolve?$path", headers = apiHeaders(), timeout = 15_000L).text
        } catch (e: Exception) {
            Log.d(TAG, "resolve: ${e.message}")
            return null
        }
        val root = try {
            JSONObject(body)
        } catch (e: Exception) {
            null
        } ?: return null
        return root.optJSONObject("stream")
    }

    private suspend fun emitStream(
        stream: JSONObject?,
        serverName: String,
        labelPrefix: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        if (stream == null) return false
        val sources = stream.optJSONArray("sources") ?: return false
        var any = false
        for (i in 0 until sources.length()) {
            val src = sources.optJSONObject(i) ?: continue
            val url = src.optString("url")
            if (!url.startsWith("http")) continue
            val quality = src.optString("quality").ifBlank { "HD" }
            val language = src.optString("language")
            val langTag = if (language.isNotBlank() && language.lowercase() != "original") " $language" else ""
            val type = if (src.optString("kind") == "mp4") ExtractorLinkType.VIDEO else ExtractorLinkType.M3U8
            callback(
                newExtractorLink(
                    "$labelPrefix Vidbolt",
                    "$labelPrefix Vidbolt $serverName $quality$langTag",
                    url,
                    type = type,
                ) {
                    this.quality = quality.removeSuffix("p").toIntOrNull() ?: 0
                }
            )
            any = true
        }
        val subs = stream.optJSONArray("subtitles")
        if (subs != null) {
            for (i in 0 until subs.length()) {
                val sub = subs.optJSONObject(i) ?: continue
                val url = sub.optString("url")
                if (!url.startsWith("http")) continue
                val lang = sub.optString("lang").ifBlank { sub.optString("label").ifBlank { "en" } }
                subtitleCallback(SubtitleFile(lang, url))
            }
        }
        return any
    }

    suspend fun resolve(
        isTv: Boolean,
        tmdbId: String,
        imdbId: String?,
        title: String,
        year: String?,
        season: Int?,
        episode: Int?,
        labelPrefix: String,
        subtitleCallback: (SubtitleFile) -> Unit = {},
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        if (isTv && (season == null || episode == null)) return false
        val idPath = if (isTv) {
            "type=tv&id=$tmdbId&season=$season&episode=$episode"
        } else {
            "type=movie&id=$tmdbId"
        }

        var any = false
        val default = fetchStream(idPath)
        any = emitStream(default, default?.optString("server").orEmpty().replaceFirstChar { it.uppercase() }, labelPrefix, subtitleCallback, callback) || any

        val covered = mutableSetOf(default?.optString("server").orEmpty())
        var misses = 0
        for (server in servers) {
            if (server in covered) continue
            if (misses >= 2) break
            val stream = fetchStream("$idPath&only=$server")
            if (!emitStream(stream, server.replaceFirstChar { it.uppercase() }, labelPrefix, subtitleCallback, callback)) {
                misses++
            } else {
                misses = 0
                any = true
            }
            delay(400L)
        }
        return any
    }
}

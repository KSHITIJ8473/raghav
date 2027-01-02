package com.laddu100.raghavanime

import com.lagradost.api.Log
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.fasterxml.jackson.databind.JsonNode
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException

class RaghavAniPM : MainAPI() {
    override var mainUrl = "https://ani.pm"
    override var name = "AniPM"
    override var lang = "en"
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie, TvType.OVA)

    private companion object {
        const val SETTLAR_EMBED = "https://embed.settlar.io"
        const val SETTLAR_REFERER = "https://embed.settlar.io/"
        const val MEGAPLAY_REFERER = "https://megaplay.buzz/"
        const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    }

    private class AniPMEntry(val anilistId: Int? = null, val seriesId: Int? = null)

    private fun headers(referer: String = "$mainUrl/"): Map<String, String> = mapOf(
        "User-Agent" to USER_AGENT,
        "Accept" to "application/json",
        "Referer" to referer
    )

    private suspend fun getJson(url: String, referer: String = "$mainUrl/"): String? {
        return try {
            val res = app.get(url, headers = headers(referer), timeout = 15L)
            if (res.code == 200) res.text else null
        } catch (e: Exception) {
            Log.d("AniPM", "get json failed: ${e.javaClass.simpleName}")
            null
        }
    }

    private suspend fun bootstrap(
        entry: AniPMEntry,
        episode: Int,
        lang: String
    ): JsonNode? {
        val idPart = when {
            entry.anilistId != null -> "anilist/${entry.anilistId}"
            entry.seriesId != null -> "settlar/${entry.seriesId}"
            else -> return null
        }
        val url = "$mainUrl/api/anime/playback-bootstrap/$idPart?ep=$episode&lang=$lang&backup=1"
        val text = getJson(url) ?: return null
        return try {
            parseJson<JsonNode>(text)
        } catch (e: Exception) {
            Log.d("AniPM", "bootstrap parse failed: ${e.javaClass.simpleName}")
            null
        }
    }

    private suspend fun settlarSession(selection: String, episode: Int, channel: String): String? {
        val url = "$mainUrl/api/anime/settlar/session" +
            "?selection=${encode(selection)}&provider=anipm&ep=$episode&channel=$channel&telemetry=0"
        val text = getJson(url) ?: return null
        return try {
            parseJson<JsonNode>(text).path("embedUrl").asText("").ifBlank { null }
        } catch (e: Exception) {
            Log.d("AniPM", "settlar session parse failed: ${e.javaClass.simpleName}")
            null
        }
    }

    private suspend fun settlarResolve(embedUrl: String): JsonNode? {
        val token = Regex("t=([^&]+)").find(embedUrl)?.groupValues?.get(1) ?: return null
        val text = getJson("$SETTLAR_EMBED/api/embed/session?t=$token", "$SETTLAR_EMBED/embed/v1")
            ?: return null
        return try {
            parseJson<JsonNode>(text)
        } catch (e: Exception) {
            Log.d("AniPM", "settlar resolve parse failed: ${e.javaClass.simpleName}")
            null
        }
    }

    private fun cleanTitle(s: String): String {
        return s.lowercase()
            .replace(Regex("[^a-z0-9\\s]"), "")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    private suspend fun findSeriesByTitle(title: String?, jpTitle: String?): Int? {
        val queries = listOfNotNull(title, jpTitle).filter { it.isNotBlank() }
        if (queries.isEmpty()) return null
        val targets = queries.map { cleanTitle(it) }

        for (q in queries) {
            val text = getJson("$mainUrl/api/anime/search?q=${encode(q)}") ?: continue
            val items = try {
                parseJson<JsonNode>(text).path("items")
            } catch (e: Exception) {
                Log.d("AniPM", "search parse failed: ${e.javaClass.simpleName}")
                null
            } ?: continue
            if (!items.isArray || items.size() == 0) continue

            val candidates = items.mapNotNull { node ->
                val id = node.path("id").asInt(0)
                val name = node.path("title").asText("")
                if (id > 0 && name.isNotBlank()) id to cleanTitle(name) else null
            }
            candidates.firstOrNull { it.second in targets }?.let { return it.first }
            candidates.firstOrNull { c ->
                targets.any { it.contains(c.second) || c.second.contains(it) }
            }?.let { return it.first }
        }
        return null
    }

    suspend fun loadLinksByAnilistId(
        anilistId: Int,
        title: String?,
        jpTitle: String?,
        episode: Int,
        isDub: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        mainUrl = FirebaseDomainHelper.getDomain("anipm") ?: mainUrl
        val channel = if (isDub) "dub" else "sub"

        var entry: AniPMEntry? = if (anilistId > 0) AniPMEntry(anilistId = anilistId) else null
        var root = entry?.let { bootstrap(it, episode, channel) }
        if (root == null) {
            entry = findSeriesByTitle(title, jpTitle)?.let { AniPMEntry(seriesId = it) }
                ?: return false
            root = bootstrap(entry, episode, channel) ?: return false
        }
        val resolvedRoot = root ?: return false

        if (resolvedRoot.path("effectiveLanguage").asText("") != channel) return false

        val packageAnilist = if (anilistId > 0) anilistId
        else resolvedRoot.path("core").path("anilistId").asText("").toIntOrNull() ?: 0

        val found = AtomicBoolean(false)
        val seenLinks = ConcurrentHashMap.newKeySet<String>()
        val seenSubUrls = ConcurrentHashMap.newKeySet<String>()
        val seenSubLabels = ConcurrentHashMap.newKeySet<String>()
        val logFailure = { stage: String, e: Exception ->
            Log.d("AniPM", "$stage failed: ${e.javaClass.simpleName}")
        }

        coroutineScope {
            listOf(
                async {
                    try {
                        if (emitSettlar(resolvedRoot, episode, channel, seenLinks, seenSubUrls, seenSubLabels, subtitleCallback, callback)) {
                            found.set(true)
                        }
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        logFailure("settlar", e)
                    }
                },
                async {
                    try {
                        if (emitBackup(resolvedRoot, seenLinks, subtitleCallback, callback)) {
                            found.set(true)
                        }
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        logFailure("backup", e)
                    }
                },
                async {
                    try {
                        if (packageAnilist > 0 && emitHardsub(
                                packageAnilist, resolvedRoot, episode, channel,
                                seenLinks, seenSubUrls, seenSubLabels, subtitleCallback, callback
                            )
                        ) {
                            found.set(true)
                        }
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        logFailure("hardsub", e)
                    }
                },
                async {
                    try {
                        if (packageAnilist > 0 && emitBetaServer(
                                packageAnilist, episode, channel, seenLinks, callback
                            )
                        ) {
                            found.set(true)
                        }
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        logFailure("beta server", e)
                    }
                }
            ).awaitAll()
        }
        return found.get()
    }

    private suspend fun emitSubtitle(
        label: String,
        url: String,
        subHeaders: Map<String, String>,
        seenUrls: MutableSet<String>,
        seenLabels: MutableSet<String>,
        subtitleCallback: (SubtitleFile) -> Unit
    ) {
        if (!url.startsWith("http")) return
        if (!seenUrls.add(url)) return
        if (!seenLabels.add(label.trim().lowercase())) return
        try {
            subtitleCallback.invoke(newSubtitleFile("$label - AniPM", url) {
                this.headers = subHeaders
            })
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.d("AniPM", "subtitle emit failed: ${e.javaClass.simpleName}")
        }
    }

    private suspend fun emitSettlar(
        root: JsonNode,
        episode: Int,
        channel: String,
        seenLinks: MutableSet<String>,
        seenSubUrls: MutableSet<String>,
        seenSubLabels: MutableSet<String>,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
        label: String = "AniPM"
    ): Boolean {
        val selection = root.path("settlarSelection").asText("")
        if (selection.isBlank()) return false

        val embedUrl = settlarSession(selection, episode, channel) ?: return false
        val stream = settlarResolve(embedUrl) ?: return false
        val master = stream.path("source").asText("")
        if (!master.startsWith("http")) return false

        val playHeaders = mapOf(
            "User-Agent" to USER_AGENT,
            "Referer" to SETTLAR_REFERER
        )
        for (sub in stream.path("subtitles")) {
            emitSubtitle(
                sub.path("label").asText("").ifBlank { "Subtitle" },
                sub.path("url").asText(""),
                playHeaders, seenSubUrls, seenSubLabels, subtitleCallback
            )
        }

        if (!seenLinks.add(master)) return true
        callback.invoke(
            newExtractorLink(name, "$label 1080p", master, type = ExtractorLinkType.M3U8) {
                referer = SETTLAR_REFERER
                quality = Qualities.P1080.value
                headers = playHeaders
            }
        )
        return true
    }

    private suspend fun emitBackup(
        root: JsonNode,
        seenLinks: MutableSet<String>,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val embed = root.path("backupEmbed")
        if (!embed.path("available").asBoolean(false)) return false
        val embedUrl = embed.path("url").asText("")
        if (!embedUrl.startsWith("http")) return false

        val stream = MegaPlayHelper.resolveStream(embedUrl, "$mainUrl/", "AniPM") ?: return false
        if (!seenLinks.add(stream.m3u8)) return true

        return MegaPlayHelper.emitLinks(
            name, "MegaPlay", stream.m3u8, MEGAPLAY_REFERER,
            stream.subtitles, subtitleCallback, callback,
            audioType = stream.audioType
        )
    }

    private suspend fun emitHardsub(
        anilistId: Int,
        root: JsonNode,
        episode: Int,
        channel: String,
        seenLinks: MutableSet<String>,
        seenSubUrls: MutableSet<String>,
        seenSubLabels: MutableSet<String>,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val text = getJson("$mainUrl/api/anime/anipm-server/_packages?anilistId=$anilistId") ?: return false
        val packages = try {
            parseJson<JsonNode>(text)
        } catch (e: Exception) {
            Log.d("AniPM", "hardsub packages parse failed: ${e.javaClass.simpleName}")
            null
        } ?: return false
        val field = if (channel == "dub") "dubhard" else "subhard"
        if (!packages.path("episodes").path(episode.toString()).path(field).asBoolean(false)) return false
        return emitSettlar(
            root, episode, "${channel}hard", seenLinks, seenSubUrls, seenSubLabels,
            subtitleCallback, callback, "AniPm Hardsub ($channel)"
        )
    }

    private suspend fun emitBetaServer(
        anilistId: Int,
        episode: Int,
        channel: String,
        seenLinks: MutableSet<String>,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val logFailure = { stage: String, e: Exception ->
            Log.d("AniPM", "$stage failed: ${e.javaClass.simpleName}")
        }
        val text = getJson("$mainUrl/api/anime/beta-server/$anilistId") ?: return false
        val info = try {
            parseJson<JsonNode>(text)
        } catch (e: Exception) {
            logFailure("beta info parse", e)
            null
        } ?: return false
        if (!info.path("available").asBoolean(false)) return false
        val episodeList = info.path("episodes")
        if (!episodeList.isArray || episodeList.none { it.asInt(-1) == episode }) return false
        if (channel == "dub" && !info.path("dub").asBoolean(false)) return false
        if (channel == "sub" && !info.path("sub").asBoolean(false)) return false

        val watchPath = info.path("path").asText("").removePrefix("/watch/").takeIf { it.isNotBlank() }
            ?: return false
        val split = watchPath.lastIndexOf('-')
        if (split <= 0) return false
        val origin = info.path("origin").asText("").takeIf { it.isNotBlank() }?.removeSuffix("/")
            ?: return false
        val slug = watchPath.substring(0, split)
        val betaId = watchPath.substring(split + 1)
        val masterUrl = "$origin/hls/$betaId-$slug/E${"%04d".format(episode)}/master.m3u8"

        repeat(2) {
            try {
                val res = app.get(
                    masterUrl,
                    headers = mapOf(
                        "User-Agent" to USER_AGENT,
                        "Accept" to "*/*",
                        "Referer" to "$origin/"
                    ),
                    timeout = 15L
                )
                if (res.code == 200 && res.text.startsWith("#EXTM3U")) {
                    if (seenLinks.add(masterUrl)) {
                        callback.invoke(
                            newExtractorLink(name, "AniPm- Multi audio 1080p", masterUrl, type = ExtractorLinkType.M3U8) {
                                referer = "$origin/"
                                quality = Qualities.P1080.value
                                headers = mapOf(
                                    "User-Agent" to USER_AGENT,
                                    "Referer" to "$origin/"
                                )
                            }
                        )
                    }
                    return true
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                logFailure("beta stream", e)
            }
        }
        return false
    }

    private fun encode(value: String): String =
        URLEncoder.encode(value, "UTF-8")
}

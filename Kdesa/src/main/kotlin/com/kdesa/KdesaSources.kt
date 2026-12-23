package com.kdesa

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.databind.JsonNode
import com.lagradost.api.Log
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import java.util.Locale
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

private const val TAG = "Kdesa"

internal const val EMBED = "https://embed.vidrift.net"
internal const val EMBED_PLAY = "https://embed.vidrift.net/embed2/play"
internal const val MEDIA_REFERER = "https://embed.vidrift.net/"

internal const val UA =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/159.0.0.0 Safari/537.36"

private val clientHints = mapOf(
    "sec-ch-ua" to "\"Brave\";v=\"159\", \"Not/A)Brand\";v=\"8\", \"Chromium\";v=\"159\"",
    "sec-ch-ua-mobile" to "?0",
    "sec-ch-ua-platform" to "\"Windows\"",
    "sec-gpc" to "1",
    "priority" to "u=1, i",
    "Accept-Language" to "en-US,en;q=0.7"
)

internal fun browserHeaders(referer: String): Map<String, String> = mapOf(
    "Accept" to "*/*",
    "User-Agent" to UA,
    "Referer" to referer,
    "sec-fetch-site" to "same-origin",
    "sec-fetch-mode" to "cors",
    "sec-fetch-dest" to "empty"
) + clientHints

internal fun embedHeaders(referer: String = EMBED_PLAY): Map<String, String> = browserHeaders(referer)

@JsonIgnoreProperties(ignoreUnknown = true)
private data class TokenResp(val token: String? = null)

@JsonIgnoreProperties(ignoreUnknown = true)
private data class SubTrack(
    val code: String? = null,
    val lang: String? = null,
    val label: String? = null,
    val url: String? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
private data class OrionRung(val width: Int? = null, val height: Int? = null)

@JsonIgnoreProperties(ignoreUnknown = true)
private data class OrionStream(
    val index: Int? = null,
    val url: String? = null,
    @JsonProperty("proxyUrl") val proxyUrl: String? = null,
    val name: String? = null,
    val rungs: List<OrionRung>? = null,
    @JsonProperty("subtitleListUrl") val subtitleListUrl: String? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
private data class BootMeta(
    @JsonProperty("bigbangUrl") val bigbangUrl: String? = null,
    @JsonProperty("bigbangFallback") val bigbangFallback: String? = null,
    @JsonProperty("bigbangSubtitles") val bigbangSubtitles: List<SubTrack>? = null,
    @JsonProperty("evionUrl") val evionUrl: String? = null,
    @JsonProperty("vexonUrl") val vexonUrl: String? = null,
    @JsonProperty("selfhostUrl") val selfhostUrl: String? = null,
    @JsonProperty("selfhostKind") val selfhostKind: String? = null,
    val anime: JsonNode? = null,
    @JsonProperty("orionStreams") val orionStreams: List<OrionStream>? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
private data class BootShell(val subtitles: List<SubTrack>? = null)

@JsonIgnoreProperties(ignoreUnknown = true)
private data class BootResp(val meta: BootMeta? = null, val shell: BootShell? = null)

@JsonIgnoreProperties(ignoreUnknown = true)
private data class SubtitleListResp(val tracks: List<SubTrack>? = null)

@JsonIgnoreProperties(ignoreUnknown = true)
private data class ProviderStream(
    val index: Int? = null,
    val url: String? = null,
    @JsonProperty("proxyUrl") val proxyUrl: String? = null,
    val type: String? = null,
    val provider: String? = null,
    val name: String? = null,
    val label: String? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
private data class SourceResp(
    val provider: String? = null,
    @JsonProperty("maxRes") val maxRes: Int? = null,
    val streams: List<ProviderStream>? = null,
    val subtitles: List<SubTrack>? = null
)

private data class StreamRef(
    val label: String,
    val url: String,
    val quality: Int,
    val type: ExtractorLinkType,
    val proxy: Boolean = false
)

private data class ProviderResult(
    val streams: List<StreamRef> = emptyList(),
    val subtitles: List<SubTrack> = emptyList()
)

private fun playableUrl(raw: String?): String? {
    val url = raw?.takeIf { it.isNotBlank() && it != "None" } ?: return null
    return if (url.startsWith("http")) url else EMBED + url
}

private fun qualityFromHeight(height: Int): Int = when {
    height >= 2160 -> Qualities.P2160.value
    height >= 1080 -> Qualities.P1080.value
    height >= 720 -> Qualities.P720.value
    height >= 480 -> Qualities.P480.value
    else -> Qualities.Unknown.value
}

private fun qualityFromLabel(label: String?): Int {
    val text = label ?: return Qualities.Unknown.value
    return when {
        text.contains("2160", true) || text.contains("4k", true) -> Qualities.P2160.value
        text.contains("1080", true) -> Qualities.P1080.value
        text.contains("720", true) -> Qualities.P720.value
        text.contains("480", true) -> Qualities.P480.value
        else -> Qualities.Unknown.value
    }
}

private fun qualityFromUrl(url: String): Int {
    val match = Regex("[/\\-._]s?(2160|1440|1080|720|576|480|360)p([/\\-._]|$)").find(url)
    return match?.groupValues?.get(1)?.toIntOrNull()?.let { qualityFromHeight(it) }
        ?: Qualities.Unknown.value
}

private fun animeProviders(meta: BootMeta): List<String> {
    val node = meta.anime ?: return emptyList()
    if (!node.isArray) return emptyList()
    return node.mapNotNull { it.asText("").takeIf { s -> s.isNotBlank() && s != "None" } }
}

private fun languageTag(raw: String?): String? {
    val tag = raw?.trim()?.replace('_', '-')?.takeIf { it.isNotBlank() } ?: return null
    val language = Locale.forLanguageTag(tag).language
    return language.takeIf { it.isNotBlank() }
}

private fun displayLabel(label: String?, lang: String?): String {
    val raw = label?.trim().orEmpty()
    val first = raw.substringBefore('\u00b7').trim()
    val mapped = if (Regex("^[a-z]{2,3}(-[a-zA-Z0-9]{2,8})?$").matches(first)) {
        Locale.forLanguageTag(first.replace('_', '-')).displayLanguage
            .takeIf { it.isNotBlank() && !it.equals(first, true) }
    } else {
        null
    }
    val base = if (mapped != null) mapped + raw.removePrefix(first) else raw
    return base.ifBlank { languageTag(lang)?.let { Locale.forLanguageTag(it).displayLanguage } ?: "Subtitle" }
}

class KdesaSources(private val parent: String) {

    private val parentHost = parent.removePrefix("https://").removePrefix("http://").trimEnd('/')

    private suspend fun fetchToken(type: String, tmdbId: Int, season: Int, episode: Int): String? {
        return try {
            val response = app.post(
                "$parent/api/playback-token",
                json = mapOf(
                    "tmdbId" to tmdbId,
                    "type" to type,
                    "season" to season,
                    "episode" to episode
                ),
                headers = browserHeaders("$parent/${if (type == "tv") "tv" else "movie"}/$tmdbId") +
                    mapOf("Content-Type" to "application/json", "Origin" to parent),
                timeout = 30L
            )
            if (response.code == 200) {
                parseJson<TokenResp>(response.text).token
            } else {
                Log.d(TAG, "token http ${response.code}")
                null
            }
        } catch (e: Exception) {
            Log.d(TAG, "token: ${e.message}")
            null
        }
    }

    private suspend fun fetchBoot(
        type: String,
        tmdbId: Int,
        season: Int,
        episode: Int,
        token: String
    ): BootResp? {
        val path = if (type == "tv") {
            "/api/boot/tv/$tmdbId/$season/$episode?type=tv&id=$tmdbId&season=$season&episode=$episode&source=0&shell=1&token=$token"
        } else {
            "/api/boot/movie/$tmdbId?type=movie&id=$tmdbId&source=0&shell=1&token=$token"
        }
        return try {
            val response = app.get(
                EMBED + path,
                headers = embedHeaders() + mapOf("x-embed-parent" to parent),
                timeout = 30L
            )
            if (response.code == 200) parseJson<BootResp>(response.text) else null
        } catch (e: Exception) {
            Log.d(TAG, "boot: ${e.message}")
            null
        }
    }

    private fun sourcePath(type: String, tmdbId: Int, season: Int, episode: Int): String {
        return if (type == "tv") {
            "/api/source/tv/$tmdbId/$season/$episode"
        } else {
            "/api/source/movie/$tmdbId"
        }
    }

    private suspend fun fetchProvider(
        provider: String,
        type: String,
        tmdbId: Int,
        season: Int,
        episode: Int,
        token: String
    ): ProviderResult {
        val path = "${sourcePath(type, tmdbId, season, episode)}?token=$token&provider=$provider&parent=$parentHost"
        var response = try {
            app.get(EMBED + path, headers = embedHeaders(), timeout = 30L)
        } catch (e: Exception) {
            null
        }
        if ((response == null || response.code != 200) && provider == "orion") {
            response = try {
                app.get("$EMBED$path&low=1", headers = embedHeaders(), timeout = 30L)
            } catch (e: Exception) {
                null
            }
        }
        if (response == null || response.code != 200) {
            Log.d(TAG, "$provider http ${response?.code ?: "failed"}")
            return ProviderResult()
        }

        val parsed = try {
            parseJson<SourceResp>(response.text)
        } catch (e: Exception) {
            return ProviderResult()
        }
        val providerName = parsed.provider?.takeIf { it.isNotBlank() } ?: provider
        val maxRes = parsed.maxRes ?: 0
        val streams = parsed.streams.orEmpty().mapNotNull { stream ->
            val url = playableUrl(stream.url) ?: playableUrl(stream.proxyUrl) ?: return@mapNotNull null
            val display = stream.provider?.takeIf { it.isNotBlank() } ?: providerName
            val trackName = stream.name?.takeIf { it.isNotBlank() }
            val bigBang = provider.equals("bigbang", true) || providerName.contains("bigbang", true)
            var label = stream.label?.takeIf { it.isNotBlank() }
                ?: if (trackName != null) "$display \u00b7 $trackName" else display
            if (bigBang) {
                if (!label.contains("multi audio", true)) label = "$label MULTI AUDIO"
                if (!label.contains("1080p", true)) label = "$label 1080p"
            }
            var quality = qualityFromUrl(url)
                .takeIf { it != Qualities.Unknown.value }
                ?: qualityFromHeight(maxRes).takeIf { it != Qualities.Unknown.value }
                ?: qualityFromLabel(label)
            if (bigBang) quality = qualityFromHeight(1080)
            val linkType = if (stream.type?.equals("mp4", true) == true) {
                ExtractorLinkType.VIDEO
            } else {
                ExtractorLinkType.M3U8
            }
            StreamRef(label, url, quality, linkType, bigBang)
        }
        return ProviderResult(streams, parsed.subtitles.orEmpty())
    }

    private suspend fun fetchProviderSubtitles(listUrl: String?): List<SubTrack> {
        val url = playableUrl(listUrl) ?: return emptyList()
        return try {
            val response = app.get(url, headers = embedHeaders())
            parseJson<SubtitleListResp>(response.text).tracks.orEmpty()
        } catch (e: Exception) {
            emptyList()
        }
    }

    private fun providerList(meta: BootMeta): List<String> {
        val cascade = animeProviders(meta).toMutableList()
        cascade.addAll(listOf("lyra", "polaris", "orion", "vela", "titan", "atlas", "bigbang"))
        return cascade.distinct()
    }

    private suspend fun resolve(
        type: String,
        tmdbId: Int,
        season: Int?,
        episode: Int?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val seasonNum = season ?: 1
        val episodeNum = episode ?: 1
        val token = fetchToken(type, tmdbId, seasonNum, episodeNum) ?: return false
        val boot = fetchBoot(type, tmdbId, seasonNum, episodeNum, token) ?: return false
        val meta = boot.meta ?: return false

        val streams = mutableListOf<StreamRef>()
        val subtitleTracks = mutableListOf<SubTrack>()

        fun addStream(
            label: String,
            rawUrl: String?,
            type: ExtractorLinkType = ExtractorLinkType.M3U8,
            proxy: Boolean = false,
            quality: Int? = null
        ) {
            val url = playableUrl(rawUrl) ?: return
            streams.add(StreamRef(label, url, quality ?: qualityFromUrl(url), type, proxy))
        }

        addStream("BigBang 1 MULTI AUDIO 1080p", meta.bigbangUrl, proxy = true, quality = qualityFromHeight(1080))
        addStream("BigBang 2 MULTI AUDIO 1080p", meta.bigbangFallback, proxy = true, quality = qualityFromHeight(1080))
        addStream("Vexon", meta.vexonUrl)
        addStream("Evion", meta.evionUrl)
        addStream(
            "Selfhost",
            meta.selfhostUrl,
            if (meta.selfhostKind?.contains("mp4", true) == true) ExtractorLinkType.VIDEO else ExtractorLinkType.M3U8
        )

        meta.orionStreams.orEmpty().forEach { stream ->
            val url = playableUrl(stream.url) ?: playableUrl(stream.proxyUrl) ?: return@forEach
            val label = stream.name?.takeIf { it.isNotBlank() } ?: "Orion"
            val height = stream.rungs.orEmpty().mapNotNull { it.height }.maxOrNull() ?: 0
            streams.add(
                StreamRef(
                    label,
                    url,
                    qualityFromHeight(height).takeIf { it != Qualities.Unknown.value } ?: qualityFromUrl(url),
                    ExtractorLinkType.M3U8
                )
            )
            if (boot.shell?.subtitles.isNullOrEmpty()) {
                subtitleTracks.addAll(fetchProviderSubtitles(stream.subtitleListUrl))
            }
        }

        meta.bigbangSubtitles.orEmpty().let { subtitleTracks.addAll(it) }
        boot.shell?.subtitles.orEmpty().let { subtitleTracks.addAll(it) }

        val providerResults = coroutineScope {
            val gate = Semaphore(3)
            providerList(meta).map { provider ->
                async {
                    gate.withPermit {
                        fetchProvider(provider, type, tmdbId, seasonNum, episodeNum, token)
                    }
                }
            }.awaitAll()
        }
        providerResults.forEach {
            streams.addAll(it.streams)
            subtitleTracks.addAll(it.subtitles)
        }

        val seenLinks = mutableSetOf<String>()
        val seenSubtitles = mutableSetOf<String>()
        var linkCount = 0
        var subtitleCount = 0

        for (stream in streams) {
            if (!seenLinks.add(stream.url)) continue
            val playUrl = if (stream.proxy && stream.type == ExtractorLinkType.M3U8) {
                KdesaProxy.register(stream.url) ?: stream.url
            } else {
                stream.url
            }
            callback.invoke(
                newExtractorLink(source = "KDesa", name = stream.label, url = playUrl, type = stream.type) {
                    this.referer = MEDIA_REFERER
                    this.headers = browserHeaders(MEDIA_REFERER)
                    this.quality = stream.quality
                }
            )
            linkCount++
        }

        for (track in subtitleTracks) {
            val url = playableUrl(track.url) ?: continue
            if (!seenSubtitles.add(url)) continue
            subtitleCallback.invoke(
                newSubtitleFile(displayLabel(track.label, track.lang), url) {
                    languageTag(track.lang)?.let { this.lang = it }
                    this.headers = browserHeaders(MEDIA_REFERER)
                }
            )
            subtitleCount++
        }

        Log.d(TAG, "resolved $linkCount links, $subtitleCount subtitles")
        return linkCount > 0
    }

    suspend fun resolveMovie(
        tmdbId: Int,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean = resolve("movie", tmdbId, null, null, subtitleCallback, callback)

    suspend fun resolveShow(
        tmdbId: Int,
        season: Int,
        episode: Int,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean = resolve("tv", tmdbId, season, episode, subtitleCallback, callback)
}

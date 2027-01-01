package com.justplay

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

private const val SEVEN_TAG = "7Movies"

private const val SEVEN_EMBED = "https://embed.vidrift.net"
private const val SEVEN_EMBED_PLAY = "https://embed.vidrift.net/embed2/play"
private const val SEVEN_MEDIA_REFERER = "https://embed.vidrift.net/"

private const val SEVEN_UA =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/159.0.0.0 Safari/537.36"

private val sevenHints = mapOf(
    "sec-ch-ua" to "\"Brave\";v=\"159\", \"Not/A)Brand\";v=\"8\", \"Chromium\";v=\"159\"",
    "sec-ch-ua-mobile" to "?0",
    "sec-ch-ua-platform" to "\"Windows\"",
    "sec-gpc" to "1",
    "priority" to "u=1, i",
    "Accept-Language" to "en-US,en;q=0.7"
)

private fun sevenHeaders(referer: String): Map<String, String> = mapOf(
    "Accept" to "*/*",
    "User-Agent" to SEVEN_UA,
    "Referer" to referer,
    "sec-fetch-site" to "same-origin",
    "sec-fetch-mode" to "cors",
    "sec-fetch-dest" to "empty"
) + sevenHints

@JsonIgnoreProperties(ignoreUnknown = true)
private data class SevenToken(val token: String? = null)

@JsonIgnoreProperties(ignoreUnknown = true)
private data class SevenSubTrack(
    val code: String? = null,
    val lang: String? = null,
    val label: String? = null,
    val url: String? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
private data class SevenRung(val width: Int? = null, val height: Int? = null)

@JsonIgnoreProperties(ignoreUnknown = true)
private data class SevenOrionStream(
    val index: Int? = null,
    val url: String? = null,
    @JsonProperty("proxyUrl") val proxyUrl: String? = null,
    val name: String? = null,
    val rungs: List<SevenRung>? = null,
    @JsonProperty("subtitleListUrl") val subtitleListUrl: String? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
private data class SevenBootMeta(
    @JsonProperty("bigbangUrl") val bigbangUrl: String? = null,
    @JsonProperty("bigbangFallback") val bigbangFallback: String? = null,
    @JsonProperty("bigbangSubtitles") val bigbangSubtitles: List<SevenSubTrack>? = null,
    @JsonProperty("evionUrl") val evionUrl: String? = null,
    @JsonProperty("vexonUrl") val vexonUrl: String? = null,
    @JsonProperty("selfhostUrl") val selfhostUrl: String? = null,
    @JsonProperty("selfhostKind") val selfhostKind: String? = null,
    val anime: JsonNode? = null,
    @JsonProperty("orionStreams") val orionStreams: List<SevenOrionStream>? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
private data class SevenBootShell(val subtitles: List<SevenSubTrack>? = null)

@JsonIgnoreProperties(ignoreUnknown = true)
private data class SevenBootResp(val meta: SevenBootMeta? = null, val shell: SevenBootShell? = null)

@JsonIgnoreProperties(ignoreUnknown = true)
private data class SevenSubtitleList(val tracks: List<SevenSubTrack>? = null)

@JsonIgnoreProperties(ignoreUnknown = true)
private data class SevenProviderStream(
    val index: Int? = null,
    val url: String? = null,
    @JsonProperty("proxyUrl") val proxyUrl: String? = null,
    val type: String? = null,
    val provider: String? = null,
    val name: String? = null,
    val label: String? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
private data class SevenSourceResp(
    val provider: String? = null,
    @JsonProperty("maxRes") val maxRes: Int? = null,
    val streams: List<SevenProviderStream>? = null,
    val subtitles: List<SevenSubTrack>? = null
)

private data class SevenStreamRef(
    val label: String,
    val url: String,
    val quality: Int,
    val type: ExtractorLinkType,
    val proxy: Boolean = false
)

private data class SevenProviderResult(
    val streams: List<SevenStreamRef> = emptyList(),
    val subtitles: List<SevenSubTrack> = emptyList()
)

internal object SevenMoviesSite {

    private const val DEFAULT_MAIN = "https://7movies.mn"

    @Volatile
    private var mainUrl: String = DEFAULT_MAIN

    private suspend fun base(): String {
        if (mainUrl != DEFAULT_MAIN) return mainUrl
        val remote = FirebaseDomainHelper.getDomain("justplay_7movies")
            ?: FirebaseDomainHelper.getDomain("kdesa")
        remote?.takeIf { it.startsWith("https://") }?.let {
            mainUrl = it.trimEnd('/')
        }
        return mainUrl
    }

    private fun headers(referer: String): Map<String, String> = sevenHeaders(referer)

    private fun playableUrl(raw: String?): String? {
        val url = raw?.takeIf { it.isNotBlank() && it != "None" } ?: return null
        return if (url.startsWith("http")) url else SEVEN_EMBED + url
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

    private fun animeProviders(meta: SevenBootMeta): List<String> {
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
        return base.ifBlank {
            languageTag(lang)?.let { Locale.forLanguageTag(it).displayLanguage } ?: "Subtitle"
        }
    }

    private suspend fun fetchToken(parent: String, type: String, tmdbId: Int, season: Int, episode: Int): String? {
        return try {
            val response = app.post(
                "$parent/api/playback-token",
                json = mapOf(
                    "tmdbId" to tmdbId,
                    "type" to type,
                    "season" to season,
                    "episode" to episode
                ),
                headers = headers("$parent/${if (type == "tv") "tv" else "movie"}/$tmdbId") +
                    mapOf("Content-Type" to "application/json", "Origin" to parent),
                timeout = 30L
            )
            if (response.code == 200) parseJson<SevenToken>(response.text).token else null
        } catch (e: Exception) {
            Log.d(SEVEN_TAG, "token: ${e.message}")
            null
        }
    }

    private suspend fun fetchBoot(
        type: String,
        tmdbId: Int,
        season: Int,
        episode: Int,
        token: String
    ): SevenBootResp? {
        val path = if (type == "tv") {
            "/api/boot/tv/$tmdbId/$season/$episode?type=tv&id=$tmdbId&season=$season&episode=$episode&source=0&shell=1&token=$token"
        } else {
            "/api/boot/movie/$tmdbId?type=movie&id=$tmdbId&source=0&shell=1&token=$token"
        }
        return try {
            val response = app.get(
                SEVEN_EMBED + path,
                headers = headers(SEVEN_EMBED_PLAY) + mapOf("x-embed-parent" to mainUrl),
                timeout = 30L
            )
            if (response.code == 200) parseJson<SevenBootResp>(response.text) else null
        } catch (e: Exception) {
            Log.d(SEVEN_TAG, "boot: ${e.message}")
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
        parentHost: String,
        provider: String,
        type: String,
        tmdbId: Int,
        season: Int,
        episode: Int,
        token: String
    ): SevenProviderResult {
        val path = "${sourcePath(type, tmdbId, season, episode)}?token=$token&provider=$provider&parent=$parentHost"
        var response = try {
            app.get(SEVEN_EMBED + path, headers = headers(SEVEN_EMBED_PLAY), timeout = 30L)
        } catch (e: Exception) {
            null
        }
        if ((response == null || response.code != 200) && provider == "orion") {
            response = try {
                app.get("$SEVEN_EMBED$path&low=1", headers = headers(SEVEN_EMBED_PLAY), timeout = 30L)
            } catch (e: Exception) {
                null
            }
        }
        if (response == null || response.code != 200) return SevenProviderResult()

        val parsed = try {
            parseJson<SevenSourceResp>(response.text)
        } catch (e: Exception) {
            return SevenProviderResult()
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
            SevenStreamRef(label, url, quality, linkType, bigBang)
        }
        return SevenProviderResult(streams, parsed.subtitles.orEmpty())
    }

    private suspend fun fetchProviderSubtitles(listUrl: String?): List<SevenSubTrack> {
        val url = playableUrl(listUrl) ?: return emptyList()
        return try {
            val response = app.get(url, headers = headers(SEVEN_EMBED_PLAY))
            parseJson<SevenSubtitleList>(response.text).tracks.orEmpty()
        } catch (e: Exception) {
            emptyList()
        }
    }

    private fun providerList(meta: SevenBootMeta): List<String> {
        val cascade = animeProviders(meta).toMutableList()
        cascade.addAll(listOf("lyra", "polaris", "orion", "vela", "titan", "atlas", "bigbang"))
        return cascade.distinct()
    }

    suspend fun invoke(
        res: PlayLinkData,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val tmdbId = res.id ?: return
        val parent = base()
        val parentHost = parent.removePrefix("https://").removePrefix("http://").trimEnd('/')
        val type = if (res.isMovie) "movie" else "tv"
        val season = res.season ?: 1
        val episode = res.episode ?: 1

        val token = fetchToken(parent, type, tmdbId, season, episode) ?: return
        val boot = fetchBoot(type, tmdbId, season, episode, token) ?: return
        val meta = boot.meta ?: return

        val streams = mutableListOf<SevenStreamRef>()
        val subtitleTracks = mutableListOf<SevenSubTrack>()

        fun addStream(
            label: String,
            rawUrl: String?,
            type: ExtractorLinkType = ExtractorLinkType.M3U8,
            proxy: Boolean = false,
            quality: Int? = null
        ) {
            val url = playableUrl(rawUrl) ?: return
            streams.add(SevenStreamRef(label, url, quality ?: qualityFromUrl(url), type, proxy))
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
                SevenStreamRef(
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
                        fetchProvider(parentHost, provider, type, tmdbId, season, episode, token)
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
        for (stream in streams) {
            if (!seenLinks.add(stream.url)) continue
            val playUrl = if (stream.proxy && stream.type == ExtractorLinkType.M3U8) {
                PlayM3u8Proxy.register(stream.url, "7movies") ?: stream.url
            } else {
                stream.url
            }
            val name = PlayLabels.buildLabel("7movies", stream.label, "")
            var resolvedQuality = when {
                stream.quality != Qualities.Unknown.value -> stream.quality
                qualityFromUrl(playUrl) != Qualities.Unknown.value -> qualityFromUrl(playUrl)
                PlayNet.getIndexQuality(name) != Qualities.Unknown.value ->
                    PlayNet.getIndexQuality(name)
                else -> PlayNet.getIndexQuality(stream.label)
            }
            if (resolvedQuality == Qualities.Unknown.value && stream.type == ExtractorLinkType.M3U8) {
                val probed = PlayNet.playlistMaxHeight(playUrl, headers(SEVEN_MEDIA_REFERER))
                if (probed > 0) resolvedQuality = qualityFromHeight(probed)
            }
            callback.invoke(
                newExtractorLink(source = "7Movies", name = name, url = playUrl, type = stream.type) {
                    this.referer = SEVEN_MEDIA_REFERER
                    this.headers = headers(SEVEN_MEDIA_REFERER)
                    this.quality = resolvedQuality
                }
            )
        }
        for (track in subtitleTracks) {
            val url = playableUrl(track.url) ?: continue
            if (!seenSubtitles.add(url)) continue
            subtitleCallback.invoke(
                newSubtitleFile(displayLabel(track.label, track.lang), url) {
                    languageTag(track.lang)?.let { this.lang = it }
                    this.headers = headers(SEVEN_MEDIA_REFERER)
                }
            )
        }
    }
}

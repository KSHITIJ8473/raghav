package com.laddu100.raghavanime

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.KotlinModule
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink

class RaghavReAnime : MainAPI() {
    override var mainUrl = "https://reanime.wtf"
    override var name = "Re:ANIME"
    override val hasMainPage = false
    override var lang = "en"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie, TvType.OVA)

    private val mapper = ObjectMapper().registerModule(KotlinModule.Builder().build())
    private val embedIdPattern = Regex("""/e/([a-z0-9]+)""", RegexOption.IGNORE_CASE)
    private val variantPattern = Regex("""[?&]v=(\d+)""")

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class FlixResponse(
        @JsonProperty("success") val success: Boolean? = null,
        @JsonProperty("servers") val servers: List<FlixServer>? = null
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class FlixServer(
        @JsonProperty("serverName") val serverName: String? = null,
        @JsonProperty("dataLink") val dataLink: String? = null,
        @JsonProperty("dataType") val dataType: String? = null,
        @JsonProperty("hardsub") val hardsub: Boolean? = null
    )

    suspend fun loadLinksByAnilistId(
        anilistId: Int,
        episode: Int,
        isDub: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        if (anilistId <= 0 || episode <= 0) return false
        mainUrl = FirebaseDomainHelper.getDomain("reanime")?.removeSuffix("/") ?: mainUrl

        val servers = flixServers(anilistId, episode)
        if (servers.isEmpty()) return false

        val byVariant = servers.mapNotNull { server ->
            val link = server.dataLink?.takeIf { it.startsWith("http") } ?: return@mapNotNull null
            val id = embedIdPattern.find(link)?.groupValues?.get(1) ?: return@mapNotNull null
            val variant = variantPattern.find(link)?.groupValues?.get(1)?.toIntOrNull() ?: 1
            Triple(id, variant, server)
        }.groupBy { it.second }

        val hasDub = servers.any { it.dataType == "dub" }
        val softsubVariant = listOf(2, 1).firstOrNull { byVariant[it]?.isNotEmpty() == true }
            ?: byVariant.keys.filter { it != 3 }.minOrNull()
        val softsubId = softsubVariant?.let { byVariant[it]?.first()?.first }
        val hardsubId = byVariant[3]?.firstOrNull()?.takeIf { it.third.hardsub != false }?.first
        if (softsubId == null && hardsubId == null) return false

        var any = false
        if (softsubId != null && softsubVariant != null) {
            val page = FlixCloud.embed(softsubId, softsubVariant)
            val quality = page?.quality
            val audio = if (isDub && hasDub) "english" else "native"
            FlixProxy.register(softsubId, softsubVariant, audio)?.let { url ->
                any = true
                callback.invoke(
                    newExtractorLink(name, if (audio == "english") "Re:ANIME Dub" else "Re:ANIME Sub", url, type = ExtractorLinkType.M3U8) {
                        quality?.let { this.quality = it }
                    }
                )
            }
            page?.subtitles
                ?.filter { it.format.lowercase() in setOf("ass", "ssa", "srt", "vtt") && !it.language.contains("Forced", ignoreCase = true) }
                ?.sortedByDescending { it.isDefault }
                ?.take(12)
                ?.forEach {
                    subtitleCallback.invoke(
                        newSubtitleFile(it.language, it.url) {
                            headers = FlixCloud.HEADERS
                        }
                    )
                }
        }
        if (hardsubId != null) {
            FlixProxy.register(hardsubId, 3, "native")?.let { url ->
                any = true
                callback.invoke(
                    newExtractorLink(name, "Re:ANIME Hardsub", url, type = ExtractorLinkType.M3U8)
                )
            }
        }
        return any
    }

    private suspend fun flixServers(anilistId: Int, episode: Int): List<FlixServer> {
        val url = "$mainUrl/api/flix/$anilistId/$episode"
        val body = try {
            val resp = app.get(
                url,
                headers = mapOf(
                    "User-Agent" to FlixCloud.USER_AGENT,
                    "Accept" to "application/json",
                    "Referer" to "$mainUrl/watch/"
                ),
                timeout = 12000L
            )
            if (resp.isSuccessful) resp.text else null
        } catch (e: Exception) {
            null
        } ?: return emptyList()
        return try {
            mapper.readValue(body, FlixResponse::class.java).servers ?: emptyList()
        } catch (e: Exception) {
            emptyList()
        }
    }
}

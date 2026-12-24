package com.laddu100.raghavanime

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.KotlinModule
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope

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

    private data class FlixEmbed(
        val id: String,
        val variant: Int,
        val serverName: String,
        val hardsub: Boolean
    )

    override fun getVideoInterceptor(link: ExtractorLink): okhttp3.Interceptor? =
        FlixStream.interceptorFor(link.url)

    suspend fun loadLinksByAnilistId(
        anilistId: Int,
        episode: Int,
        isDub: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
        malId: Int? = null,
        sourceName: String = name
    ): Boolean {
        if (anilistId <= 0 || episode <= 0) return false
        mainUrl = FirebaseDomainHelper.getDomain("reanime")?.removeSuffix("/") ?: mainUrl

        val servers = flixServers(anilistId, episode, malId)
        if (servers.isEmpty()) return false

        val embeds = servers.mapNotNull { server ->
            val link = server.dataLink?.takeIf { it.startsWith("http") } ?: return@mapNotNull null
            val id = embedIdPattern.find(link)?.groupValues?.get(1) ?: return@mapNotNull null
            val variant = variantPattern.find(link)?.groupValues?.get(1)?.toIntOrNull() ?: 1
            FlixEmbed(id, variant, server.serverName ?: "HD-$variant", server.hardsub == true || variant == 3)
        }.distinctBy { it.variant }
            .filter { !it.hardsub || !isDub }
        if (embeds.isEmpty()) return false

        var any = false
        var subsSent = false
        coroutineScope {
            embeds.map { embed ->
                async {
                    val resolved = FlixStream.resolve(embed.id, embed.variant, "$mainUrl/")
                        ?: return@async
                    any = true
                    if (!embed.hardsub && !subsSent) {
                        subsSent = true
                        resolved.subtitles.forEach { sub ->
                            subtitleCallback.invoke(SubtitleFile(sub.language, sub.url))
                        }
                    }
                    val suffix = when {
                        embed.hardsub -> "Hardsub"
                        isDub -> "Dub"
                        else -> "Sub"
                    }
                    callback.invoke(
                        newExtractorLink(
                            sourceName,
                            "$name ${embed.serverName} $suffix",
                            resolved.masterUrl,
                            type = ExtractorLinkType.M3U8
                        ) {
                            resolved.quality?.let { this.quality = it }
                            this.headers = mapOf(
                                "User-Agent" to FlixStream.USER_AGENT,
                                "Referer" to resolved.embedUrl
                            )
                        }
                    )
                }
            }.forEach { it.await() }
        }

        return any
    }

    private suspend fun flixServers(anilistId: Int, episode: Int, malId: Int?): List<FlixServer> {
        val mal = if (malId != null && malId > 0) "?mal=$malId" else ""
        val url = "$mainUrl/api/flix/$anilistId/$episode$mal"
        val body = try {
            val resp = app.get(
                url,
                headers = mapOf(
                    "User-Agent" to FlixStream.USER_AGENT,
                    "Accept" to "application/json",
                    "Referer" to "$mainUrl/watch/"
                ),
                timeout = 12L
            )
            if (resp.isSuccessful) resp.text else null
        } catch (_: Exception) {
            null
        } ?: return emptyList()
        return try {
            mapper.readValue(body, FlixResponse::class.java).servers ?: emptyList()
        } catch (_: Exception) {
            emptyList()
        }
    }
}

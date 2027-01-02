package com.laddu100.raghavanime

import com.lagradost.api.Log
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.M3u8Helper
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.cloudstream3.utils.loadExtractor
import java.net.URL
import java.net.URLDecoder
import kotlinx.coroutines.CancellationException

object RaghavEmbeds {

    private const val USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    private val m3u8Regex = Regex("""https?://[^\s"'<>\\]+\.m3u8[^\s"'<>\\]*""")
    private val flixEmbedId = Regex("""/e/([a-z0-9]+)""", RegexOption.IGNORE_CASE)
    private const val MAIN_SOURCE = "RaghavAnime(Kitsu)"
    private val flixVariant = Regex("""[?&]v=(\d+)""")

    fun hostOf(url: String): String = try {
        URL(url).host
    } catch (e: Exception) {
        Log.d("RaghavEmbeds", "host parse failed: ${e.javaClass.simpleName}")
        ""
    }

    suspend fun resolveEmbed(
        embedUrl: String,
        referer: String,
        label: String,
        sourceTag: String,
        audio: String? = null,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        if (embedUrl.isBlank()) return false
        val host = hostOf(embedUrl)
        return try {
            when {
                host.endsWith("megaplay.buzz") || host.endsWith("vidwish.live") ||
                    host.endsWith("vidtube.site") || host.contains("megaplay-") ->
                    resolveMegaPlayFamily(embedUrl, referer, label, sourceTag, subtitleCallback, callback)

                host.endsWith("vivibebe.site") || host.endsWith("bibiemb.xyz") ->
                    resolveInlineM3u8(embedUrl, referer, label, sourceTag, subtitleCallback, callback)

                host.endsWith("flixcloud.cc") ->
                    resolveFlix(embedUrl, referer, label, sourceTag, audio, subtitleCallback, callback)

                host.endsWith("otakuhg.site") || host.endsWith("otakuvid.online") || host.endsWith("kwik.cx") ->
                    resolvePackedM3u8(embedUrl, referer, label, sourceTag, subtitleCallback, callback)

                host.endsWith("playmogo.com") -> {
                    passSubtitle(embedUrl, subtitleCallback, sourceTag)
                    loadExtractor(embedUrl, referer, subtitleCallback, callback)
                }

                else -> resolveGeneric(embedUrl, referer, label, sourceTag, subtitleCallback, callback)
            }
        } catch (e: Exception) {
            Log.d("RaghavEmbeds", "embed resolve failed: ${e.javaClass.simpleName}")
            false
        }
    }

    private suspend fun resolveMegaPlayFamily(
        embedUrl: String,
        referer: String,
        label: String,
        sourceTag: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val stream = MegaPlayHelper.resolveStream(embedUrl, referer, sourceTag)
            ?: return false
        return MegaPlayHelper.emitLinks(
            sourceTag, label, stream.m3u8, "https://${hostOf(embedUrl)}/",
            stream.subtitles, subtitleCallback, callback,
            audioType = stream.audioType
        )
    }

    private suspend fun resolveInlineM3u8(
        embedUrl: String,
        referer: String,
        label: String,
        sourceTag: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        passSubtitle(embedUrl, subtitleCallback, sourceTag)
        val html = fetchEmbedHtml(embedUrl, referer) ?: return false
        val m3u8 = m3u8Regex.find(html)?.value ?: return false
        if (!streamPlayable(m3u8, "https://${hostOf(embedUrl)}/")) {
            return false
        }
        return emitM3u8(label, m3u8, "https://${hostOf(embedUrl)}/", subtitleCallback, callback)
    }

    private suspend fun resolveFlix(
        embedUrl: String,
        referer: String,
        label: String,
        sourceTag: String,
        audio: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val id = flixEmbedId.find(embedUrl)?.groupValues?.get(1) ?: return false
        val variant = flixVariant.find(embedUrl)?.groupValues?.get(1)?.toIntOrNull() ?: 1
        val resolved = FlixStream.resolve(id, variant, referer) ?: return false
        val hardsub = variant == 3
        if (!hardsub) {
            resolved.subtitles.forEach { sub ->
                if (sub.url.substringBefore('?').lowercase().endsWith(".sup")) return@forEach
                subtitleCallback.invoke(newSubtitleFile("${sub.language} - $sourceTag", sub.url) {
                    headers = mapOf(
                        "User-Agent" to FlixStream.USER_AGENT,
                        "Referer" to resolved.embedUrl
                    )
                })
            }
        }
        val name = if (hardsub) "$label (Hardsub)" else "ReAnime HD-$variant DUB & SUB"
        callback.invoke(
            newExtractorLink(MAIN_SOURCE, name, resolved.masterUrl, type = ExtractorLinkType.M3U8) {
                resolved.quality?.let { this.quality = it }
                this.headers = mapOf(
                    "User-Agent" to FlixStream.USER_AGENT,
                    "Referer" to resolved.embedUrl
                )
            }
        )
        return true
    }

    private suspend fun resolvePackedM3u8(
        embedUrl: String,
        referer: String,
        label: String,
        sourceTag: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        passSubtitle(embedUrl, subtitleCallback, sourceTag)
        val html = fetchEmbedHtml(embedUrl, referer) ?: return false
        var m3u8 = m3u8Regex.find(html)?.value
        if (m3u8 == null) {
            m3u8 = JsPacker.parseAndUnpack(html)?.let { m3u8Regex.find(it)?.value }
        }
        if (m3u8 == null) return false
        return emitM3u8(label, m3u8, "https://${hostOf(embedUrl)}/", subtitleCallback, callback)
    }

    private suspend fun resolveGeneric(
        embedUrl: String,
        referer: String,
        label: String,
        sourceTag: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val loaded = try {
            loadExtractor(embedUrl, referer, subtitleCallback, callback)
        } catch (e: Exception) {
            Log.d("RaghavEmbeds", "extractor load failed: ${e.javaClass.simpleName}")
            false
        }
        if (loaded) return true

        val html = fetchEmbedHtml(embedUrl, referer) ?: return false
        var m3u8 = m3u8Regex.find(html)?.value
        if (m3u8 == null) {
            m3u8 = JsPacker.parseAndUnpack(html)?.let { m3u8Regex.find(it)?.value }
        }
        if (m3u8 == null) return false
        return emitM3u8(label, m3u8, "https://${hostOf(embedUrl)}/", subtitleCallback, callback)
    }

    private suspend fun fetchEmbedHtml(embedUrl: String, referer: String): String? {
        return try {
            app.get(
                embedUrl,
                headers = mapOf(
                    "User-Agent" to USER_AGENT,
                    "Referer" to referer
                ),
                timeout = 15L
            ).text
        } catch (e: Exception) {
            Log.d("RaghavEmbeds", "embed html fetch failed: ${e.javaClass.simpleName}")
            null
        }
    }

    suspend fun streamPlayable(m3u8Url: String, referer: String): Boolean {
        return try {
            val headers = mapOf("User-Agent" to USER_AGENT, "Referer" to referer)
            val master = app.get(m3u8Url, headers = headers, timeout = 15L).text
            if (!master.contains("#EXTM3U")) return false
            val playlistUrl: String
            val playlist: String
            if (master.contains("#EXT-X-STREAM-INF")) {
                val variant = firstEntry(master) ?: return false
                playlistUrl = relativeTo(m3u8Url, variant)
                playlist = app.get(playlistUrl, headers = headers, timeout = 15L).text
                if (!playlist.contains("#EXTM3U")) return false
            } else {
                playlistUrl = m3u8Url
                playlist = master
            }
            val seg = firstEntry(playlist) ?: return true
            val probe = app.get(
                relativeTo(playlistUrl, seg),
                headers = headers + mapOf("Range" to "bytes=0-0"),
                timeout = 15L
            )
            probe.code == 200 || probe.code == 206
        } catch (e: Exception) {
            Log.d("RaghavEmbeds", "stream probe failed: ${e.javaClass.simpleName}")
            false
        }
    }

    private fun firstEntry(playlist: String): String? =
        playlist.lineSequence().map { it.trim() }
            .firstOrNull { it.isNotEmpty() && !it.startsWith("#") }

    private fun relativeTo(baseUrl: String, entry: String): String {
        if (entry.startsWith("http://") || entry.startsWith("https://")) return entry
        return baseUrl.substringBeforeLast("/") + "/" + entry.removePrefix("./")
    }

    private suspend fun emitM3u8(
        label: String,
        m3u8: String,
        referer: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val headers = mapOf("User-Agent" to USER_AGENT, "Referer" to referer)
        val generated = try {
            M3u8Helper.generateM3u8(label, m3u8, referer, headers = headers)
        } catch (e: Exception) {
            Log.d("RaghavEmbeds", "m3u8 generate failed: ${e.javaClass.simpleName}")
            emptyList()
        }
        if (generated.isNotEmpty()) {
            generated.forEach(callback)
            return true
        }
        callback.invoke(
            newExtractorLink(label, label, m3u8, type = ExtractorLinkType.M3U8) {
                this.headers = headers
            }
        )
        return true
    }

    private suspend fun passSubtitle(embedUrl: String, subtitleCallback: (SubtitleFile) -> Unit, sourceTag: String) {
        try {
            val query = URL(embedUrl).query ?: return
            val sub = Regex("""(?:sub|caption_1|c1_file)=([^&]+)""").find(query)?.groupValues?.get(1)
                ?: return
            val decoded = URLDecoder.decode(sub, "UTF-8")
            val label = Regex("""(?:sub_1|c1_label)=([^&]+)""").find(query)?.groupValues?.get(1)
                ?.let { URLDecoder.decode(it, "UTF-8") } ?: "English"
            subtitleCallback.invoke(newSubtitleFile("$label - $sourceTag", decoded) {
                headers = mapOf("User-Agent" to USER_AGENT, "Referer" to "https://${hostOf(embedUrl)}/")
            })
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.d("RaghavEmbeds", "subtitle emit failed: ${e.javaClass.simpleName}")
        }
    }
}

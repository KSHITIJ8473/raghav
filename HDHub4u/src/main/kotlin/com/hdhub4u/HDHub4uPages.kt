package com.hdhub4u

import com.lagradost.api.Log
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URI

data class HdhubCard(
    val name: String,
    val url: String,
    val poster: String?,
    val series: Boolean,
    val year: Int?,
    val season: Int?
)

data class HdhubEntry(
    val episode: Int?,
    val quality: String,
    val qualityInt: Int,
    val server: String,
    val url: String,
    val watch: Boolean,
    val label: String
)

data class HdhubDetail(
    val title: String,
    val rawTitle: String,
    val poster: String?,
    val year: Int?,
    val plot: String,
    val score: Float?,
    val tags: List<String>,
    val entries: List<HdhubEntry>,
    val packEntries: List<HdhubEntry>,
    val series: Boolean,
    val season: Int?
)

object HdhubPages {
    private const val TAG = "HDHub4u"
    private val leadingTagRegex = Regex("""^\s*\[[^\]]{0,40}\]\s*""")
    private val metaCut = Regex(
        """(?i)\s+(?:web-?dl|web-?rip|blu-?ray|hdrip|hdtv|hdts|hdcam|hd ?tc|dvdrip|remux|ds4k|""" +
            """2160p|1440p|1080[pi]|720[pi]|480[pi]|360p|4k|8k|x26[45]|hevc|av1|hindi|""" +
            """dual[ -]audio|multi[ -]audio|complete series|web series|full series|all episodes)\b.*$"""
    )
    private val nameGroup = Regex(
        """(?i)^(.*?)\s*\(\s*((?:19|20)\d{2}|season\s*\d+(?:\s*part\s*-?\s*\d+)?|part\s*\d+|full series|hindi dubbed|english dubbed|dual audio)\s*\)(.*)$"""
    )
    private val qualityRegex = Regex("""(?i)\b(2160p|1440p|1080[pi]|720[pi]|480[pi]|360p|4k|8k|uhd|2k|60fps)\b""")
    private val junkRegex = Regex(
        """(?i)sugarke|parklogic|linkrit|telegram|t\.me|whatsapp|facebook|twitter|pinterest|""" +
            """google\.com/search|imdb\.com|youtube\.com|""" +
            """/tg/|winexch|a-ads|pixabay|scene-source|vglist|sharethis|catimages|image\.tmdb|""" +
            """fonts\.|gstatic|schema\.org|w\.org|gravatar|myimg|snvhost|bonuscaf|hubcloud\.fans"""
    )
    private val watchHosts = listOf("playdrive", "play4u", "hdstream4u", "vidaraa", "hubstream", "turboembed")
    private val downloadHosts = listOf("hubcdn", "hubdrive", "hubcloud", "greenmotors", "hblinks", "4khdhub")

    private val noiseRegex = Regex(
        """[\u0000-\u0008\u000B\u000C\u000E-\u001F\u007F\u00AD\u200B-\u200F\u202A-\u202E""" +
            """\uFE00-\uFE0F\uE000-\uF8FF\u4E00-\u9FFF\u3400-\u4DBF\u3040-\u30FF""" +
            """\uAC00-\uD7AF\u31C0-\u31EF\u3000-\u303F\uFF00-\uFFEF]+"""
    )

    fun cleanText(text: String?): String {
        val t = text?.replace('\u00a0', ' ') ?: ""
        return t.replace(noiseRegex, " ").replace(Regex("""\s+"""), " ").trim()
    }

    fun hostOf(url: String): String {
        return try {
            URI(url).host?.lowercase() ?: ""
        } catch (e: Exception) {
            Log.d(TAG, "host: ${e.message}")
            ""
        }
    }

    fun absolute(href: String, base: String): String {
        val value = href.trim()
        if (value.isEmpty()) return ""
        if (value.startsWith("http")) return value
        if (value.startsWith("//")) return "https:$value"
        return try {
            URI(base).resolve(value).toString()
        } catch (e: Exception) {
            Log.d(TAG, "url: ${e.message}")
            value
        }
    }

    fun looksLikeSeries(raw: String): Boolean {
        return Regex(
            """(?i)\bseason\s*\d|\bS\d{1,2}\s*[- ]?[xE]|\bS\d{1,2}\b.*\bS\d{1,2}\b|complete series|""" +
                """\ball episodes\b|\bepisodes?\b|\bweb[- ]series\b|\bfull series\b|\bS\d{2}\b"""
        ).containsMatchIn(raw)
    }

    fun seasonOf(raw: String): Int? {
        Regex("""(?i)season\s*[-]?\s*0*(\d{1,2})""").find(raw)?.groupValues?.get(1)?.toIntOrNull()?.let { return it }
        Regex("""(?i)\bS(\d{1,2})\s*[- ]?E""").find(raw)?.groupValues?.get(1)?.toIntOrNull()?.let { return it }
        Regex("""(?i)\bS(\d{2})\b""").find(raw)?.groupValues?.get(1)?.toIntOrNull()?.let { return it }
        return null
    }

    fun episodeOf(raw: String): Int? {
        Regex("""(?i)\bepisodes?\s*[:\-]?\s*0*(\d{1,3})\b""").find(raw)?.groupValues?.get(1)?.toIntOrNull()?.let { return it }
        Regex("""(?i)\bE(?:P)?\s*[-]?\s*0*(\d{1,3})\b""").find(raw)?.groupValues?.get(1)?.toIntOrNull()?.let { return it }
        Regex("""(?i)\bS\d{1,2}\s*[- ]?E\s*0*(\d{1,3})\b""").find(raw)?.groupValues?.get(1)?.toIntOrNull()?.let { return it }
        return null
    }

    fun titleOf(raw: String): String {
        var text = cleanText(
            raw.replace("&#8211;", "-").replace("&#8217;", "'").replace("&#038;", "&").replace("&amp;", "&")
        )
        text = text.replace(Regex("""(?i)^\s*download\s+"""), "")
        text = text.replace(Regex("""^[\s;,:._-]+"""), "")
        while (true) {
            val tag = leadingTagRegex.find(text) ?: break
            text = text.substring(tag.range.last + 1)
        }
        text = text.replace(Regex("""^[\s;,:._-]+"""), "")
        text = text.split("|")[0].split("[")[0].trim()
        val group = nameGroup.find(text)
        text = if (group != null) group.groupValues[1] else {
            val cut = metaCut.find(text)
            if (cut != null) text.substring(0, cut.range.first) else text
        }
        return cleanText(text)
    }

    fun yearOf(raw: String): Int? {
        return Regex("""\(((?:19|20)\d{2})\)""").find(raw)?.groupValues?.get(1)?.toIntOrNull()
    }

    fun qualityOf(label: String?): Int {
        if (label.isNullOrBlank()) return 0
        Regex("""(\d{3,4})\s*[pP]""").find(label)?.groupValues?.get(1)?.toIntOrNull()?.let { return it }
        val low = label.lowercase()
        return when {
            "2160" in low || "4k" in low || "uhd" in low || "8k" in low -> 2160
            "1440" in low || "2k" in low -> 1440
            "1080" in low -> 1080
            "720" in low -> 720
            "480" in low -> 480
            "360" in low -> 360
            else -> 0
        }
    }

    fun defaultQuality(rawTitle: String): Int {
        return qualityOf(rawTitle).takeIf { it > 0 } ?: 1080
    }

    fun isWatchHost(href: String): Boolean {
        val host = hostOf(href)
        return watchHosts.any { host.contains(it) }
    }

    fun isDownloadHost(href: String): Boolean {
        val host = hostOf(href)
        return downloadHosts.any { host.contains(it) }
    }

    fun isWatchLink(href: String, linkText: String): Boolean {
        val low = linkText.lowercase()
        return isWatchHost(href) || "watch" in low || "player" in low
    }

    fun isJunk(href: String): Boolean = junkRegex.containsMatchIn(href)

    fun usableLink(href: String, linkText: String): Boolean {
        if (!href.startsWith("http")) return false
        if (isJunk(href)) return false
        if (linkText.isBlank()) return false
        return isDownloadHost(href) || isWatchLink(href, linkText) || "4khdhub" in hostOf(href)
    }

    fun serverName(linkText: String, href: String): String {
        val low = linkText.lowercase()
        val host = hostOf(href)
        return when {
            "instant" in low || "hubcdn" in host -> "Instant"
            "pixel" in low || "pixeldrain" in host -> "PixelDrain"
            "t3" in low || "cloudflarestorage" in host || ".r2.dev" in host -> "T3 Server"
            "drive" in low && "hubdrive" !in host -> "Drive"
            "watch" in low || "player" in low || isWatchHost(href) -> "Watch"
            "hubcloud" in low || "hubcloud" in host -> "HubCloud"
            "hubdrive" in low || "hubdrive" in host -> "HubDrive"
            "gdtot" in low -> "GDTOT"
            "4khdhub" in host -> "4K"
            else -> "Server"
        }
    }

    fun parseCards(doc: Document, base: String): List<HdhubCard> {
        val out = mutableListOf<HdhubCard>()
        for (li in doc.select("ul.recent-movies li.thumb")) {
            val link = li.selectFirst("figure a[href]") ?: continue
            val href = link.absUrl("href").ifBlank { link.attr("href") }
            if (href.isBlank()) continue
            val img = li.selectFirst("img.nx-poster")
            var title = img?.attr("alt")?.trim().orEmpty()
            if (title.isBlank()) title = li.selectFirst("figcaption p")?.text()?.trim().orEmpty()
            if (title.isBlank()) continue
            val poster = img?.let {
                it.absUrl("src").ifBlank { it.attr("data-src") }.ifBlank { it.attr("src") }
            }?.takeIf { it.startsWith("http") }
            val name = titleOf(title)
            if (name.isBlank()) continue
            out.add(
                HdhubCard(
                    name = name,
                    url = absolute(href, base),
                    poster = poster,
                    series = looksLikeSeries(title),
                    year = yearOf(title),
                    season = seasonOf(title)
                )
            )
        }
        return out.distinctBy { it.url }
    }

    fun parseDetail(doc: Document, pageUrl: String): HdhubDetail? {
        val rawTitle = doc.selectFirst("h1")?.let { cleanText(it.text()) }
            ?: cleanText(doc.title().substringBefore("~")).ifBlank { return null }
        val title = titleOf(rawTitle)
        if (title.isBlank()) return null

        val poster = doc.selectFirst("meta[property=og:image]")?.attr("content")
            ?.takeIf { it.startsWith("http") }
        val year = yearOf(rawTitle)

        var plot = ""
        for (heading in doc.select("h2, h3")) {
            if (Regex("""(?i)storyline|synopsis|plot""").containsMatchIn(heading.text())) {
                plot = heading.nextElementSibling()?.let { cleanText(it.text()) } ?: ""
                if (plot.isNotBlank()) break
            }
        }
        if (plot.isBlank()) {
            plot = doc.selectFirst("meta[name=description]")?.attr("content")?.let { cleanText(it) } ?: ""
        }

        val score = Regex("""(?i)imdb\s*(?:rating)?\s*[:\-]?\s*(\d(?:\.\d)?)""")
            .find(doc.selectFirst("body")?.text() ?: "")?.groupValues?.get(1)?.toFloatOrNull()
            ?.takeIf { it in 0f..10f }

        val tags = mutableListOf<String>()
        for (heading in doc.select("h2, h3")) {
            if (Regex("""(?i)movie info|series info|info:""").containsMatchIn(heading.text())) {
                var sibling = heading.nextElementSibling()
                var hops = 0
                while (sibling != null && hops < 4 && tags.size < 6) {
                    val text = cleanText(sibling.text())
                    for (field in listOf("Language", "Quality", "Format", "Subtitle", "Genre")) {
                        val value = Regex("""(?i)$field\s*:?\s*([^|]{1,40})""").find(text)?.groupValues?.get(1)?.trim()
                        if (!value.isNullOrBlank() && value.length < 40) tags.add(value)
                    }
                    sibling = sibling.nextElementSibling()
                    hops++
                }
                break
            }
        }
        if (tags.isEmpty()) {
            tags.addAll(doc.select("a[rel=category tag]").map { cleanText(it.text()) }.filter { it.isNotBlank() })
        }

        val content = doc.selectFirst("section.left-wrapper")
            ?: doc.selectFirst(".entry-content")
            ?: doc.selectFirst("body")
            ?: return null

        var section = "pack"
        var currentEpisode: Int? = null
        var currentQuality = ""
        val entries = mutableListOf<HdhubEntry>()

        fun addEntry(anchor: Element) {
            val href = absolute(anchor.absUrl("href").ifBlank { anchor.attr("href") }, pageUrl)
            val text = cleanText(anchor.text())
            if (!usableLink(href, text)) return
            var episode = episodeOf(text)
            if (section == "episode" && episode == null) episode = currentEpisode
            if (section == "pack") episode = null
            val quality = qualityOf(text).takeIf { it > 0 }
                ?: qualityOf(currentQuality).takeIf { it > 0 }
                ?: defaultQuality(rawTitle)
            val qualityLabel = if (quality > 0) "${quality}p" else "Unknown"
            val server = serverName(text, href)
            val watch = isWatchLink(href, text)
            val label = listOf(qualityLabel, server).filter { it.isNotBlank() }.joinToString(" ")
            entries.add(
                HdhubEntry(
                    episode = episode,
                    quality = qualityLabel,
                    qualityInt = quality,
                    server = server,
                    url = href,
                    watch = watch,
                    label = label
                )
            )
        }

        for (element in content.select("*")) {
            when (element.tagName()) {
                "h2", "h3", "h4", "h5" -> {
                    val text = cleanText(element.text())
                    val low = text.lowercase()
                    when {
                        "single episode" in low || "episode links" in low || "per episode" in low -> {
                            section = "episode"
                            currentEpisode = null
                            currentQuality = ""
                        }
                        "download links" in low || "download link" in low -> {
                            section = "pack"
                            currentEpisode = null
                            currentQuality = ""
                        }
                        "special episode" in low -> {
                            section = "episode"
                            currentEpisode = 0
                            currentQuality = ""
                        }
                        else -> {
                            val episode = episodeOf(text)
                            if (episode != null) {
                                section = "episode"
                                currentEpisode = episode
                                if (!qualityRegex.containsMatchIn(text)) currentQuality = ""
                            }
                            if (qualityRegex.containsMatchIn(text)) currentQuality = text
                            if ("season" in low && "part" in low && !qualityRegex.containsMatchIn(text)) {
                                section = "pack"
                                currentEpisode = null
                                currentQuality = ""
                            }
                            if (("watch" in low || "player" in low) && !qualityRegex.containsMatchIn(text)) {
                                currentQuality = ""
                            }
                        }
                    }
                }
                "a" -> if (element.hasAttr("href")) addEntry(element)
            }
        }

        val epEntries = entries.filter { it.episode != null }.distinctBy { "${it.url}|${it.episode}|${it.label}|${it.watch}" }
        val packEntries = entries.filter { it.episode == null }.distinctBy { "${it.url}|${it.label}|${it.watch}" }
        val series = looksLikeSeries(rawTitle) || seasonOf(rawTitle) != null || epEntries.isNotEmpty()
        return HdhubDetail(
            title = title,
            rawTitle = rawTitle,
            poster = poster,
            year = year,
            plot = plot,
            score = score,
            tags = tags.distinct().take(5),
            entries = epEntries,
            packEntries = packEntries,
            series = series,
            season = seasonOf(rawTitle) ?: if (series) 1 else null
        )
    }
}

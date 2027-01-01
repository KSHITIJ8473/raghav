package com.justplay

import com.lagradost.cloudstream3.utils.ExtractorLink

internal object PlaySourceFilter {

    private val downloadTokens = listOf(
        "10gbps",
        "gdflix instant download",
        "instant download",
        "download",
        "gdflix",
        "gd flix",
        "gdlink",
        "g-direct",
        "gdirect",
        "gd direct",
        "g direct",
        "fastdl",
        "hubcdn",
        "fast cloud",
        "cloud download"
    )

    private val fslRegex = Regex("(^|[^a-z0-9])fsl([^a-z0-9]|$)")

    fun isDownloadOnlyName(name: String, source: String = ""): Boolean {
        val n = (source + " " + name.substringBefore(" [")).lowercase()
        if (n.contains("pixeldrain") || n.contains("pixel drain") || n.contains("pixelserver") || n.contains("pixel server")) {
            return false
        }
        if (n.contains("fslv2") || n.contains("fsl v2") || fslRegex.containsMatchIn(n)) {
            return false
        }
        if (n.contains("mgt server") || n.contains("fastcloud")) {
            return false
        }
        return downloadTokens.any { n.contains(it) }
    }

    fun taggedDownloadOnly(link: ExtractorLink): ExtractorLink {
        val name = if (link.name.contains("(DOWNLOAD ONLY)", ignoreCase = true)) {
            link.name
        } else {
            "${link.name.trimEnd()} (DOWNLOAD ONLY)"
        }
        return ExtractorLink(
            link.source,
            name,
            link.url,
            link.referer,
            link.quality,
            link.headers,
            link.extractorData,
            link.type,
            link.audioTracks
        )
    }
}

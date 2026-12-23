package com.cno

object CnoParse {

    fun tmdbImage(path: String?, width: String = "w500"): String? =
        path?.takeIf { it.isNotBlank() }?.let { "https://image.tmdb.org/t/p/$width$it" }

    fun payloadParts(raw: String): List<String> {
        val parts = raw.split("|")
        if (parts.isEmpty()) return parts
        return listOf(parts[0].substringAfterLast('/')) + parts.drop(1)
    }

    fun qualityBucketFromHeight(height: Int): Int = when {
        height >= 2160 -> 2160
        height >= 1440 -> 1440
        height >= 1080 -> 1080
        height >= 720 -> 720
        height >= 480 -> 480
        height >= 360 -> 360
        else -> 0
    }

    fun parseMasterVariants(body: String): List<Pair<Int, String>> {
        val out = mutableListOf<Pair<Int, String>>()
        val lines = body.lines().map { it.trim() }
        for (i in lines.indices) {
            val line = lines[i]
            if (!line.startsWith("#EXT-X-STREAM-INF")) continue
            val height = Regex("""RESOLUTION=\d+x(\d+)""").find(line)
                ?.groupValues?.get(1)?.toIntOrNull() ?: continue
            var uri: String? = null
            for (j in i + 1 until lines.size) {
                val cand = lines[j]
                if (cand.startsWith("http")) { uri = cand; break }
                if (cand.startsWith("#")) break
            }
            if (uri != null) out.add(height to uri)
        }
        return out
    }

    fun subtitleLangTag(lang: String?): String? =
        lang?.trim()?.replace('_', '-')?.takeIf {
            it.matches(Regex("^[a-z]{2,3}(-[a-zA-Z0-9]{2,8})?$"))
        }
}

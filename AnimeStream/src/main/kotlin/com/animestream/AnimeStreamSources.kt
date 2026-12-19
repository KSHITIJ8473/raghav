package com.animestream

import com.lagradost.cloudstream3.CloudStreamApp.Companion.getKey
import com.lagradost.cloudstream3.CloudStreamApp.Companion.setKey
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import com.lagradost.cloudstream3.utils.AppUtils.toJson
import java.util.Locale

object AnimeStreamSources {

    private const val DISABLED_KEY = "animestream_disabled_sources"
    private const val KNOWN_KEY = "animestream_known_sources"

    const val ORIGINAL = "ja-JP"

    private val seedSources = listOf(
        "ja-JP", "en-US", "en-IN", "hi-IN", "ar-SA", "de-DE", "es-419", "es-ES",
        "fr-FR", "id-ID", "it-IT", "kn-IN", "ko-KR", "ml-IN", "ms-MY", "pl-PL",
        "pt-BR", "pt-PT", "ru-RU", "ta-IN", "te-IN", "th-TH", "tl-PH", "tr-TR",
        "vi-VN", "zh-CN", "zh-HK"
    )

    fun displayName(tag: String): String {
        val locale = Locale.forLanguageTag(tag.replace('_', '-'))
        return locale.getDisplayName(Locale.ENGLISH).ifBlank { tag }
    }

    fun disabled(): Set<String> = try {
        val raw = getKey<String>(DISABLED_KEY) ?: return emptySet()
        parseJson<Set<String>>(raw)
    } catch (_: Exception) {
        emptySet()
    }

    fun setDisabled(tags: Set<String>) {
        try {
            setKey(DISABLED_KEY, tags.toJson())
        } catch (_: Exception) {
        }
    }

    fun isEnabled(tag: String): Boolean = tag !in disabled()

    fun knownSources(): List<String> {
        val found = try {
            getKey<String>(KNOWN_KEY)?.let { parseJson<Set<String>>(it) } ?: emptySet()
        } catch (_: Exception) {
            emptySet<String>()
        }
        return (seedSources + found).distinct().sortedWith(
            compareBy({ it != ORIGINAL }, { displayName(it) })
        )
    }

    fun register(tags: List<String>) {
        if (tags.isEmpty()) return
        try {
            val known = knownSources().toMutableSet()
            if (known.addAll(tags)) {
                setKey(KNOWN_KEY, known.toJson())
            }
        } catch (_: Exception) {
        }
    }
}

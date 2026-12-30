package com.laddu100.animeworldindia

import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.AppUtils.parseJson

object FirebaseDomainHelper {
    private val URLS = listOf(
        "https://kshitij8473.github.io/plugin-domains/domains.json",
        "https://raw.githubusercontent.com/KSHITIJ8473/plugin-domains/main/domains.json",
        "https://cdn.jsdelivr.net/gh/KSHITIJ8473/plugin-domains@main/domains.json"
    )
    private const val CACHE_TTL_MS = 5 * 60 * 1000L

    @Volatile
    private var domains: Map<String, String> = emptyMap()

    @Volatile
    private var lastLoadTime: Long = 0L

    private suspend fun load(force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && lastLoadTime > 0L && now - lastLoadTime < CACHE_TTL_MS) return
        for (url in URLS) {
            try {
                val parsed = parseJson<Map<String, String>>(app.get(url, timeout = 5L).text)
                val cleaned = parsed.filterValues { it.isNotBlank() }
                    .mapValues { it.value.trim().trim('"', '\'').trim().trimEnd('/') }
                if (cleaned.isEmpty()) continue
                domains = cleaned
                lastLoadTime = now
                return
            } catch (_: Exception) {
            }
        }
        lastLoadTime = now
    }

    suspend fun getDomain(key: String): String? {
        load()
        return domains[key] ?: domains["${key}_url"] ?: domains["${key}_domain"]
    }

    fun invalidate() {
        lastLoadTime = 0L
    }
}

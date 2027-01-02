package com.laddu100.raghavanime

import com.lagradost.api.Log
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

    @Volatile
    private var everLoadedSuccessfully: Boolean = false

    @Volatile
    private var lastFailTime: Long = 0L

    private suspend fun load(force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && everLoadedSuccessfully && now - lastLoadTime < CACHE_TTL_MS) return
        if (!force && !everLoadedSuccessfully && lastFailTime > 0L && now - lastFailTime < 30_000L) return
        for (url in URLS) {
            try {
                val parsed = parseJson<Map<String, String>>(app.get(url, timeout = 5L).text)
                val cleaned = parsed.filterValues { it.isNotBlank() }
                    .mapValues { it.value.trim().trim('"', '\'').trim().trimEnd('/') }
                if (cleaned.isEmpty()) continue
                domains = cleaned
                lastLoadTime = now
                everLoadedSuccessfully = true
                return
            } catch (e: Exception) {
                Log.d("RaghavDomains", "domain fetch failed: ${e.javaClass.simpleName}")
            }
        }
        lastFailTime = now
    }

    suspend fun getDomain(key: String): String? {
        load()
        return domains[key] ?: domains["${key}_url"] ?: domains["${key}_domain"]
    }

    fun invalidate() {
        lastLoadTime = 0L
        lastFailTime = 0L
    }
}

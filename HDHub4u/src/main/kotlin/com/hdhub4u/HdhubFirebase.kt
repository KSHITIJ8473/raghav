package com.hdhub4u

import com.lagradost.api.Log
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.AppUtils.parseJson

object HdhubFirebase {
    private const val URL = "https://cloudstreampluginhelper-default-rtdb.firebaseio.com/.json"
    private const val CACHE_TTL_MS = 5 * 60 * 1000L

    @Volatile
    private var domains: Map<String, String> = emptyMap()

    @Volatile
    private var lastLoadTime = 0L

    @Volatile
    private var everLoaded = false

    private suspend fun load(force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && everLoaded && now - lastLoadTime < CACHE_TTL_MS) return
        try {
            val parsed = parseJson<Map<String, String>>(app.get(URL, timeout = 5L).text)
            domains = parsed.filterValues { it.isNotBlank() }
                .mapValues { it.value.trim().trim('"', '\'').trim().trimEnd('/') }
            lastLoadTime = now
            everLoaded = true
        } catch (e: Exception) {
            Log.d("HDHub4u", "firebase: ${e.message}")
            lastLoadTime = now
        }
    }

    suspend fun domain(): String? {
        load()
        return domains["hdhub4u"] ?: domains["justplay_hdhub4u"]
    }
}

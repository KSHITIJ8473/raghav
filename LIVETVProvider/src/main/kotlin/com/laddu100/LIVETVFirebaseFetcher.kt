package com.laddu100

import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

object LIVETVFirebaseFetcher {

    private val URLS = listOf(
        "https://kshitij8473.github.io/plugin-domains/domains.json",
        "https://raw.githubusercontent.com/KSHITIJ8473/plugin-domains/main/domains.json",
        "https://cdn.jsdelivr.net/gh/KSHITIJ8473/plugin-domains@main/domains.json"
    )

    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .build()

    private suspend fun fetchDomains(): Map<String, String>? {
        return withContext(Dispatchers.IO) {
            for (url in URLS) {
                try {
                    val request = Request.Builder().url(url).build()
                    val parsed = client.newCall(request).execute().use { response ->
                        if (!response.isSuccessful) return@use null
                        val body = response.body?.string()
                        if (body.isNullOrBlank()) null else parseJson<Map<String, String>>(body)
                    } ?: continue
                    val cleaned = parsed.filterValues { it.isNotBlank() }
                    if (cleaned.isNotEmpty()) return@withContext cleaned
                } catch (_: Exception) {
                }
            }
            null
        }
    }

    suspend fun getLora(): String? {
        return fetchDomains()?.get("livetv_lora")
    }

    suspend fun getBaseUrl(): String? {
        return fetchDomains()?.get("livetv_baseurl")?.trimEnd('/')
    }
}

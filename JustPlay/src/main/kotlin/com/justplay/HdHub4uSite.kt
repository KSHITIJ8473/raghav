package com.justplay

import android.net.Uri
import com.lagradost.api.Log
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.jsoup.Jsoup
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicInteger

internal object HdHub4uSite {
    private const val TAG = "HDHub4u"
    private const val DEFAULT_DOMAIN = "https://new17.hdhub4u.cl"
    private const val DOMAIN_REGISTRY =
        "https://raw.githubusercontent.com/phisher98/TVVVV/refs/heads/main/domains.json"

    @Volatile
    private var registryDomain: String? = null

    @Volatile
    private var registryCheckedAt = 0L

    private suspend fun registryDomain(): String? {
        val now = System.currentTimeMillis()
        if (registryDomain == null && now - registryCheckedAt > 10 * 60 * 1000L) {
            registryCheckedAt = now
            registryDomain = try {
                val text = app.get(DOMAIN_REGISTRY, timeout = 10L).text
                JSONObject(text).optString("HDHUB4u").takeIf { it.startsWith("http") }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Log.d(TAG, "registry: ${e.message}")
                null
            }
        }
        return registryDomain
    }

    private suspend fun domain(): String =
        FirebaseDomainHelper.getDomain("hdhub4u")
            ?: FirebaseDomainHelper.getDomain("justplay_hdhub4u")
            ?: registryDomain()
            ?: DEFAULT_DOMAIN

    private data class HubPost(val title: String, val url: String, val imdbId: String)

    private suspend fun typesenseSearch(domain: String, query: String): List<HubPost> {
        val url = "https://search.pingora.fyi/collections/post/documents/search" +
            "?q=${Uri.encode(query)}" +
            "&query_by=post_title,category,stars,director,imdb_id" +
            "&query_by_weights=4,2,2,2,4" +
            "&sort_by=sort_by_date:desc&limit=20&highlight_fields=none&use_cache=true&page=1"
        val text = PlayNet.retry {
            try {
                app.get(
                    url,
                    headers = mapOf("User-Agent" to PLAY_UA, "Referer" to "$domain/"),
                    timeout = 15L
                ).text
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Log.d(TAG, "search: ${e.message}")
                null
            }
        } ?: return emptyList()
        val hits = try {
            JSONObject(text).optJSONArray("hits") ?: return emptyList()
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.d(TAG, "search parse: ${e.message}")
            return emptyList()
        }
        return (0 until hits.length()).mapNotNull { i ->
            val document = hits.optJSONObject(i)?.optJSONObject("document") ?: return@mapNotNull null
            val title = document.optString("post_title")
            val permalink = document.optString("permalink")
            if (title.isBlank() || permalink.isBlank()) return@mapNotNull null
            val postUrl = if (permalink.startsWith("http", true)) {
                val path = Uri.parse(permalink).path
                if (path.isNullOrBlank()) permalink else domain + path
            } else {
                domain + permalink
            }
            HubPost(title, postUrl, document.optString("imdb_id"))
        }
    }

    private suspend fun emit(
        resolved: HdHub4uResolved,
        entry: HdHub4uEntry,
        domain: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val type = if (resolved.isM3u8) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
        val headers = resolved.headers + mapOf("User-Agent" to PLAY_UA)
        val referer = resolved.headers["Referer"] ?: "$domain/"
        if (!PlayNet.alive(resolved.url, type, headers, referer)) return
        val server = if (resolved.name == "Instant") "Instant Download" else resolved.name
        val quality = HdHub4uPages.qualityOf(resolved.url).takeIf { it > 0 } ?: entry.qualityInt
        callback(
            newExtractorLink(
                "[HDHub4u]",
                "[HDHub4u] ${entry.quality} $server",
                resolved.url,
                type
            ) {
                this.quality = quality
                this.headers = headers
                this.referer = referer
            }
        )
        resolved.subtitle?.let { subtitleCallback(newSubtitleFile("English", it)) }
    }

    private suspend fun processPost(
        domain: String,
        postUrl: String,
        res: PlayLinkData,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        try {
            val html = HdHub4uSources.page(postUrl, "$domain/") ?: return
            val detail = HdHub4uPages.parseDetail(Jsoup.parse(html, postUrl), postUrl) ?: return
            val entries = when {
                res.season == null -> detail.packEntries
                res.episode == null -> detail.packEntries
                else -> {
                    val matched = detail.entries.filter { it.episode == res.episode }
                    if (matched.isNotEmpty()) matched else detail.packEntries
                }
            }.take(12)
            if (entries.isEmpty()) return
            val gate = Semaphore(8)
            val emitted = AtomicInteger(0)
            coroutineScope {
                entries.forEach { entry ->
                    async(Dispatchers.IO) {
                        gate.withPermit {
                            for (resolved in HdHub4uSources.resolveEntry(entry, domain)) {
                                if (emitted.incrementAndGet() > 80) break
                                emit(resolved, entry, domain, subtitleCallback, callback)
                            }
                        }
                    }
                }
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.d(TAG, "post: ${e.message}")
        }
    }

    suspend fun invoke(
        res: PlayLinkData,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        try {
            val domain = domain()
            if (res.title.isNullOrBlank()) return

            var chosen: List<HubPost> = emptyList()
            for (query in PlayNet.searchQueries(res)) {
                val posts = typesenseSearch(domain, query)
                if (posts.isEmpty()) continue

                res.imdbId?.takeIf { it.isNotBlank() }?.let { id ->
                    posts.firstOrNull { it.imdbId.equals(id, ignoreCase = true) }?.let { hit ->
                        chosen = listOf(hit)
                    }
                }

                if (chosen.isEmpty()) {
                    val matched = posts.filter { PlayNet.titleMatchesFor(it.title, res) }
                    if (matched.isNotEmpty()) {
                        chosen = if (res.season != null) {
                            val seasonPosts = matched.filter {
                                PlayNet.seasonsOf(it.title)?.contains(res.season) == true
                            }
                            if (seasonPosts.isNotEmpty()) seasonPosts
                            else matched.filter { PlayNet.seasonsOf(it.title) == null }
                        } else {
                            matched.filter { PlayNet.yearMatches(it.title, res.matchYear) }
                        }.take(2)
                    }
                }
                if (chosen.isNotEmpty()) break
            }
            if (chosen.isEmpty()) return

            coroutineScope {
                chosen.forEach { post ->
                    async(Dispatchers.IO) {
                        processPost(domain, post.url, res, subtitleCallback, callback)
                    }
                }
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.d(TAG, "invoke: ${e.message}")
        }
    }
}

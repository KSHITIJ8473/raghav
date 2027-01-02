package com.justplay

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.lagradost.api.Log
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.net.URLEncoder

internal object HiCineSite {
    private val APIS = listOf("https://hicine.help", "https://hicine.biz")

    @Volatile
    private var api: String = APIS[0]

    @Volatile
    private var apiCheckedAt = 0L

    private val SERVER_LABELS = mapOf(
        "fsl" to "FSL",
        "fsl2" to "FSLv2",
        "pixel" to "PixelDrain",
        "ten" to "10Gbps",
        "gdirect" to "G-Direct",
        "server1" to "Server 1"
    )

    private val HOST_ORDER = listOf("vcloud", "gdirect", "vdrive")

    private val dlGate = Semaphore(4)

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class SearchItem(
        val id: String? = null,
        val title: String? = null,
        val year: Int? = null,
        val kind: String? = null
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class SearchReply(val items: List<SearchItem>? = null)

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class Group(
        val head: String? = null,
        val season: Int? = null,
        val quality: String? = null,
        val size: String? = null,
        val k: String? = null
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class TitleReply(
        val title: String? = null,
        val kind: String? = null,
        val groups: List<Group>? = null
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class Host(
        val id: String? = null,
        val name: String? = null,
        val k: String? = null
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class GroupItem(
        val ep: Int? = null,
        val hosts: List<Host>? = null
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class GroupReply(val items: List<GroupItem>? = null)

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class DlOption(
        val id: String? = null,
        val name: String? = null,
        val kind: String? = null,
        val k: String? = null,
        val ks: String? = null
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class DlReply(val options: List<DlOption>? = null)

    private fun encode(value: String): String = URLEncoder.encode(value, "UTF-8")

    private fun hostRank(id: String?): Int {
        val idx = HOST_ORDER.indexOf(id)
        return if (idx < 0) HOST_ORDER.size else idx
    }

    private suspend fun servesApi(base: String): Boolean {
        return try {
            app.get("$base/hapi/home", headers = PlayNet.headers(referer = "$base/"), timeout = 6L)
                .text.trimStart().startsWith("{")
        } catch (_: Exception) {
            false
        }
    }

    private suspend fun refreshApi() {
        val now = System.currentTimeMillis()
        if (now - apiCheckedAt < 10 * 60 * 1000L) return
        apiCheckedAt = now
        val remote = FirebaseDomainHelper.getDomain("justplay_hicine")
            ?.trimEnd('/')
            ?.takeIf { it.startsWith("http") }
        val candidates = buildList {
            remote?.let { add(it) }
            APIS.filter { it != remote }.forEach { add(it) }
        }
        for (base in candidates) {
            if (servesApi(base)) {
                api = base
                return
            }
        }
    }

    private suspend fun switchApi(): Boolean {
        apiCheckedAt = 0L
        val current = api
        for (base in APIS) {
            if (base == current) continue
            if (servesApi(base)) {
                api = base
                return true
            }
        }
        return false
    }

    private suspend fun fetchJson(path: String): String? {
        repeat(2) {
            val base = api
            val text = try {
                app.get(
                    "$base/hapi/$path",
                    headers = PlayNet.headers(referer = "$base/"),
                    timeout = 12L
                ).text
            } catch (_: Exception) {
                null
            }
            if (text != null && text.trimStart().startsWith("{")) return text
            if (!switchApi()) return null
        }
        return null
    }

    private suspend fun search(query: String): List<SearchItem> {
        val text = fetchJson("search?q=${encode(query)}&page=1") ?: return emptyList()
        return try {
            parseJson<SearchReply>(text).items.orEmpty().filter { !it.id.isNullOrBlank() }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private suspend fun fetchTitle(id: String): TitleReply? {
        val text = fetchJson("t?c=${encode(id)}") ?: return null
        return try {
            parseJson<TitleReply>(text)
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun fetchGroup(k: String): List<GroupItem> {
        val text = fetchJson("g?k=${encode(k)}") ?: return emptyList()
        return try {
            parseJson<GroupReply>(text).items.orEmpty()
        } catch (_: Exception) {
            emptyList()
        }
    }

    private suspend fun fetchDlOptions(k: String): List<DlOption> {
        val text = dlGate.withPermit {
            fetchJson("dl?k=${encode(k)}")
        } ?: return emptyList()
        return try {
            parseJson<DlReply>(text).options.orEmpty()
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun yearOk(item: SearchItem, want: Int?): Boolean {
        if (want == null || item.year == null) return true
        return kotlin.math.abs(item.year - want) <= 1
    }

    private fun pickTitle(hits: List<SearchItem>, res: PlayLinkData): SearchItem? {
        val wantSeries = res.season != null
        val title = res.title ?: return null
        hits.firstOrNull { hit ->
            hit.title != null && PlayNet.titleMatches(hit.title, title) &&
                (hit.kind == "series") == wantSeries && yearOk(hit, res.matchYear)
        }?.let { return it }
        hits.firstOrNull { hit ->
            hit.title != null && PlayNet.titleMatches(hit.title, title)
        }?.let { return it }
        hits.firstOrNull { hit ->
            (hit.kind == "series") == wantSeries && yearOk(hit, res.matchYear)
        }?.let { return it }
        return hits.firstOrNull { yearOk(it, res.matchYear) }
    }

    private fun pickGroups(groups: List<Group>, res: PlayLinkData): List<Group> {
        val withKey = groups.filter { !it.k.isNullOrBlank() }
        return if (res.season != null) {
            withKey.filter { it.season == res.season }.ifEmpty { withKey }
        } else {
            withKey
        }
    }

    private fun goUrl(key: String, mode: String = "d"): String = "$api/hapi/go?k=${encode(key)}&m=$mode"

    private fun pixelDirect(pageUrl: String): String? {
        val id = pageUrl.substringBefore("?").trimEnd('/').substringAfterLast('/')
        if (id.length !in 5..15) return null
        return "https://pixeldrain.dev/api/file/$id"
    }

    private suspend fun redirectTarget(url: String, attempts: Int = 3): String? {
        repeat(attempts) { i ->
            val res = try {
                app.get(
                    url,
                    headers = PlayNet.headers(referer = "$api/"),
                    allowRedirects = false,
                    timeout = 10L
                )
            } catch (_: Exception) {
                return null
            }
            val loc = res.headers["location"]?.trim()?.takeIf { it.startsWith("http") }
            res.close()
            if (loc != null) return loc
            if (i < attempts - 1) delay(400)
        }
        return null
    }

    private suspend fun emit(
        url: String,
        server: String,
        head: String?,
        quality: String?,
        callback: (ExtractorLink) -> Unit
    ) {
        val info = head?.takeIf { it.isNotBlank() }
            ?: listOfNotNull(quality?.uppercase(), server).joinToString(" ")
        val name = PlayLabels.buildLabel("hicine", server, info)
        callback(
            newExtractorLink("[HiCine]", name, url, ExtractorLinkType.VIDEO) {
                this.quality = PlayNet.getIndexQuality(head ?: quality)
                this.headers = PlayNet.headers(referer = "$api/")
            }
        )
    }

    private suspend fun emitOption(group: Group, option: DlOption, callback: (ExtractorLink) -> Unit): Boolean {
        val id = option.id.orEmpty()
        val key = option.ks?.takeIf { it.isNotBlank() }
            ?: option.k?.takeIf { it.isNotBlank() }
            ?: return false
        val server = SERVER_LABELS[id] ?: option.name?.takeIf { it.isNotBlank() } ?: id.ifBlank { "Server" }
        if (id == "pixel") {
            val target = redirectTarget(goUrl(key, "v")) ?: return false
            val direct = pixelDirect(target) ?: return false
            emit(direct, server, group.head, group.quality, callback)
            return true
        }
        if (option.kind == "page") return false
        val target = redirectTarget(goUrl(key, "d")) ?: return false
        if (target.contains("pixeldrain.")) {
            val direct = pixelDirect(target) ?: return false
            emit(direct, server, group.head, group.quality, callback)
            return true
        }
        if (!PlayNet.servesFile(target, PlayNet.headers(referer = "$api/"))) return false
        emit(target, server, group.head, group.quality, callback)
        return true
    }

    suspend fun invoke(
        res: PlayLinkData,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        try {
            refreshApi()
            val title = res.title ?: return

            var picked: SearchItem? = null
            for (query in PlayNet.searchQueries(res)) {
                val hits = search(query)
                if (hits.isEmpty()) continue
                picked = pickTitle(hits, res)
                if (picked != null) break
            }
            val hit = picked ?: return
            val detail = fetchTitle(hit.id ?: return) ?: return
            val groups = pickGroups(detail.groups.orEmpty(), res)
            if (groups.isEmpty()) return

            coroutineScope {
                groups.map { group ->
                    async(Dispatchers.IO) {
                        val items = fetchGroup(group.k ?: return@async)
                        val scoped = if (res.season != null && res.episode != null) {
                            val exact = items.filter { it.ep == res.episode }
                            if (exact.isNotEmpty()) exact else items.filter { it.ep == null }
                        } else {
                            items.filter { it.ep == null }.ifEmpty { items.take(1) }
                        }
                        val item = scoped.firstOrNull() ?: return@async
                        val hosts = item.hosts.orEmpty()
                            .distinctBy { it.id }
                            .sortedBy { hostRank(it.id) }
                            .take(3)
                        for (host in hosts) {
                            val key = host.k?.takeIf { it.isNotBlank() } ?: continue
                            for (option in fetchDlOptions(key)) {
                                emitOption(group, option, callback)
                            }
                        }
                    }
                }.awaitAll()
            }
        } catch (e: Exception) { Log.d("HiCine", "resolve failed: ${e.javaClass.simpleName}") }
    }
}

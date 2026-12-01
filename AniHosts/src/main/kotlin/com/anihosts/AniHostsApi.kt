package com.anihosts

import com.lagradost.api.Log
import com.lagradost.cloudstream3.app
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

internal fun JSONObject.optText(name: String): String = if (isNull(name)) "" else optString(name)

internal fun JSONArray.optText(index: Int): String = if (isNull(index)) "" else optString(index)

object AniHostsApi {
    private const val TAG = "AniHosts"

    const val SITE = "https://anihosts.xyz"
    const val CATALOG = "https://anicore.dpdns.org/v1"
    const val CDN_PRIMARY = "https://cdn.anihosts.xyz"
    const val CDN_FALLBACK = "https://cdn.animetvplus.site"
    const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    private val siteHeaders = mapOf(
        "User-Agent" to UA,
        "Accept" to "application/json, text/javascript, */*; q=0.01",
        "Accept-Language" to "en-US,en;q=0.9",
        "Referer" to "$SITE/",
    )

    private val catalogHeaders = mapOf(
        "User-Agent" to UA,
        "Accept" to "*/*",
        "Origin" to SITE,
        "Referer" to "$SITE/",
    )

    private fun log(where: String, e: Exception) {
        if (e is CancellationException) return
        Log.d(TAG, "$where: ${e.message}")
    }

    suspend fun searchCatalog(query: String, perPage: Int = 30): List<JSONObject> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val text = try {
            app.get("$CATALOG/anime?search=$encoded&perPage=$perPage", headers = catalogHeaders, timeout = 15L).text
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            log("catalog search", e)
            null
        }
        val primary = text?.let { itemsOf(parseJson(it)) }
        if (primary != null && primary.isNotEmpty()) return primary

        // the site's own feed is the fallback when anicore is unreachable
        val feedText = try {
            app.get("$SITE/api/feed?type=category&page=1&perPage=$perPage&search=$encoded", headers = siteHeaders, timeout = 15L).text
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            log("feed search", e)
            return emptyList()
        }
        return itemsOf(parseJson(feedText))
    }

    suspend fun trending(): List<JSONObject> {
        val text = try {
            app.get("$CATALOG/trending", headers = catalogHeaders, timeout = 15L).text
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            log("trending", e)
            return emptyList()
        }
        return itemsOf(parseJson(text))
    }

    suspend fun popular(): List<JSONObject> {
        val text = try {
            app.get("$CATALOG/popular", headers = catalogHeaders, timeout = 15L).text
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            log("popular", e)
            return emptyList()
        }
        return itemsOf(parseJson(text))
    }

    suspend fun movies(page: Int, perPage: Int = 24): Pair<List<JSONObject>, Boolean> {
        val url = "$CATALOG/anime?format=MOVIE&perPage=$perPage&page=$page"
        val text = try {
            app.get(url, headers = catalogHeaders, timeout = 15L).text
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            log("movies", e)
            return emptyList<JSONObject>() to false
        }
        val root = parseJson(text) ?: return emptyList<JSONObject>() to false
        val hasNext = root.optJSONObject("pageInfo")?.optBoolean("hasNextPage") ?: false
        return itemsOf(root) to hasNext
    }

    suspend fun sorted(sort: String, page: Int, perPage: Int = 24): Pair<List<JSONObject>, Boolean> {
        val url = "$CATALOG/anime?sort=$sort&perPage=$perPage&page=$page"
        val text = try {
            app.get(url, headers = catalogHeaders, timeout = 15L).text
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            log("sorted $sort", e)
            return emptyList<JSONObject>() to false
        }
        val root = parseJson(text) ?: return emptyList<JSONObject>() to false
        val hasNext = root.optJSONObject("pageInfo")?.optBoolean("hasNextPage") ?: false
        return itemsOf(root) to hasNext
    }

    private fun parseJson(text: String): JSONObject? = try {
        JSONObject(text)
    } catch (e: Exception) {
        if (e is CancellationException) throw e
        log("json", e)
        null
    }

    private fun itemsOf(root: JSONObject?): List<JSONObject> {
        if (root == null) return emptyList()
        val arr = root.optJSONArray("items") ?: return emptyList()
        val out = mutableListOf<JSONObject>()
        for (i in 0 until arr.length()) {
            arr.optJSONObject(i)?.let(out::add)
        }
        return out
    }

    suspend fun latestReleases(): List<Pair<String, JSONObject>> {
        val html = try {
            app.get(
                SITE,
                headers = mapOf(
                    "User-Agent" to UA,
                    "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
                ),
                timeout = 20L
            ).text
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            log("latest releases", e)
            return emptyList()
        }
        val doc = org.jsoup.Jsoup.parse(html)
        val seen = HashSet<String>()
        val out = mutableListOf<Pair<String, JSONObject>>()
        for (anchor in doc.select("a.yt-card__thumb-box[href^=/anime/]")) {
            val slug = anchor.attr("href").removePrefix("/anime/").trim('/')
            if (slug.isBlank() || !seen.add(slug)) continue
            val img = anchor.selectFirst("img.yt-card__thumb, img")
            val title = img?.attr("alt")?.trim().orEmpty()
            if (title.isBlank()) continue
            val poster = img?.attr("src")?.takeIf { it.startsWith("http") }
            val card = JSONObject()
                .put("title", title)
                .put("slug", slug.substringBeforeLast('-'))
                .put("poster", poster ?: JSONObject.NULL)
            out.add(slug to card)
        }
        return out
    }

    class SeasonResult(val ok: Boolean, val root: JSONObject?) {
        val info: JSONObject? get() = root?.optJSONObject("info")
        val episodes: JSONArray? get() = root?.optJSONArray("episodes")
    }

    @Volatile
    var lastSeasonError: String? = null

    suspend fun season(slug: String, seasonId: Int): SeasonResult {
        val url = "$SITE/api/season?slug=${URLEncoder.encode(slug, "UTF-8")}&season=$seasonId"
        return try {
            val res = app.get(url, headers = siteHeaders, timeout = 20L)
            lastSeasonError = null
            val root = parseJson(res.text)
            SeasonResult(res.code == 200 && root != null && root.optBoolean("ok", true), root)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            log("season", e)
            lastSeasonError = e.message ?: e.javaClass.simpleName
            SeasonResult(false, null)
        }
    }

    private val originsCache = ConcurrentHashMap<String, Pair<Long, List<String>>>()

    suspend fun edgeOrigins(): List<String> {
        originsCache["origins"]?.let { (at, list) ->
            if (System.currentTimeMillis() - at < 10 * 60 * 1000L && list.isNotEmpty()) return list
        }
        val fallback = listOf("https://edge.animetvplus.com", "https://edge.anihosts.xyz")
        val list = try {
            val root = JSONObject(app.get("$SITE/srv-pick.json", headers = siteHeaders, timeout = 15L).text)
            val servers = root.optJSONArray("servers") ?: JSONArray()
            val ranked = mutableListOf<Pair<Int, String>>()
            for (i in 0 until servers.length()) {
                val srv = servers.optJSONObject(i) ?: continue
                val origin = srv.optString("origin").trimEnd('/').takeIf { it.startsWith("https://") } ?: continue
                if (srv.optBoolean("ok", false)) {
                    ranked.add(srv.optInt("rank", i + 1) to origin)
                }
            }
            val ordered = ranked.sortedBy { it.first }.map { it.second }.distinct().toMutableList()
            for (fb in fallback) {
                if (!ordered.contains(fb)) ordered.add(fb)
            }
            ordered.also {
                originsCache["origins"] = System.currentTimeMillis() to it
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            log("edge origins", e)
            fallback
        }
        return list.ifEmpty { fallback }
    }

    suspend fun cdnTracks(mal: String, episode: String): JSONObject? {
        val headers = mapOf(
            "User-Agent" to UA,
            "Accept" to "application/json",
            "Referer" to "$SITE/",
        )
        for (cdn in listOf(CDN_PRIMARY, CDN_FALLBACK)) {
            val res = try {
                app.get("$cdn/$mal/$episode", headers = headers, timeout = 15L)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                log("cdn $cdn", e)
                continue
            }
            if (res.code == 200) {
                val parsed = try {
                    JSONObject(res.text)
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    log("cdn tracks", e)
                    null
                }
                if (parsed != null && parsed.optJSONArray("tracks") != null) return parsed
            }
        }
        return null
    }
}

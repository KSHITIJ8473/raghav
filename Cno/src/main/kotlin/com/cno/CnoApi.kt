package com.cno

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.lagradost.api.Log
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.AppUtils.parseJson

private const val TAG = "Cno"

const val CNO_BASE = "https://cno.to"
const val CNO_UA =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/159.0.0.0 Safari/537.36"

fun cnoHeaders(referer: String? = null): Map<String, String> = mapOf(
    "User-Agent" to CNO_UA,
    "Accept" to "application/json, text/plain, */*",
    "Accept-Language" to "en-US,en;q=0.9",
    "Referer" to (referer ?: "${CnoApi.baseUrl}/")
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class CnoTitle(
    val type: String? = null,
    val id: Int? = null,
    val title: String? = null,
    val year: Int? = null,
    val date: String? = null,
    val overview: String? = null,
    val poster: String? = null,
    val backdrop: String? = null,
    val genres: List<String>? = null,
    val rating: Double? = null,
    val votes: Int? = null,
    val runtime: Int? = null,
    val playable: Boolean? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class CnoShelf(
    val id: String? = null,
    val title: String? = null,
    val kind: String? = null,
    val items: List<CnoTitle>? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class CnoHome(
    val hero: List<CnoTitle>? = null,
    val shelves: List<CnoShelf>? = null,
    val billboards: List<CnoTitle>? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class CnoSearchResp(
    val page: Int? = null,
    val totalPages: Int? = null,
    val results: List<CnoTitle>? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class CnoPerson(
    val id: Int? = null,
    val name: String? = null,
    val role: String? = null,
    val photo: String? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class CnoTrailer(
    val key: String? = null,
    val name: String? = null,
    val site: String? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class CnoGenreRef(
    val id: Int? = null,
    val name: String? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class CnoSeasonRef(
    val number: Int? = null,
    val name: String? = null,
    val episodes: Int? = null,
    val year: Int? = null,
    val poster: String? = null,
    val playable: Boolean? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class CnoSource(
    val id: String? = null,
    val kind: String? = null,
    val url: String? = null,
    val label: String? = null,
    val origin: String? = null,
    val family: Int? = null,
    val own: Boolean? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class CnoDetail(
    val type: String? = null,
    val id: Int? = null,
    val title: String? = null,
    val year: Int? = null,
    val date: String? = null,
    val overview: String? = null,
    val poster: String? = null,
    val backdrop: String? = null,
    val genres: List<String>? = null,
    val genreList: List<CnoGenreRef>? = null,
    val rating: Double? = null,
    val votes: Int? = null,
    val runtime: Int? = null,
    val certification: String? = null,
    val tagline: String? = null,
    val trailer: CnoTrailer? = null,
    val cast: List<CnoPerson>? = null,
    val directors: List<CnoPerson>? = null,
    val status: String? = null,
    val seasonList: List<CnoSeasonRef>? = null,
    val episodeCount: Int? = null,
    val playable: Boolean? = null,
    val sources: List<CnoSource>? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class CnoEpisode(
    val season: Int? = null,
    val episode: Int? = null,
    val title: String? = null,
    val overview: String? = null,
    val still: String? = null,
    val runtime: Int? = null,
    val date: String? = null,
    val rating: Double? = null,
    val playable: Boolean? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class CnoSeasonResp(
    val showId: Int? = null,
    val number: Int? = null,
    val name: String? = null,
    val overview: String? = null,
    val poster: String? = null,
    val episodes: List<CnoEpisode>? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class CnoSubFile(
    val id: String? = null,
    val lang: String? = null,
    val label: String? = null,
    val source: String? = null,
    val release: String? = null,
    val hi: Boolean? = null,
    val forced: Boolean? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class CnoSubsResp(
    val files: List<CnoSubFile>? = null
)

object CnoApi {

    private const val HOME_TTL_MS = 10 * 60 * 1000L

    @Volatile
    private var homeCache: CnoHome? = null

    @Volatile
    private var homeAt = 0L

    @Volatile
    var baseUrl: String = CNO_BASE
        private set

    suspend fun refreshDomain() {
        FirebaseDomainHelper.getDomain("cno")
            ?.takeIf { it.startsWith("https://") }
            ?.let { baseUrl = it.trimEnd('/') }
    }

    fun tmdbImage(path: String?, width: String = "w500"): String? =
        CnoParse.tmdbImage(path, width)

    private suspend fun getJson(url: String): String? {
        return try {
            val res = app.get(url, headers = cnoHeaders(), timeout = 30L)
            if (res.code == 200) res.text else null
        } catch (e: Exception) {
            Log.d(TAG, "get: ${e.message}")
            null
        }
    }

    private inline fun <reified T : Any> parseOrNull(body: String?): T? {
        if (body.isNullOrBlank()) return null
        return try {
            parseJson<T>(body)
        } catch (e: Exception) {
            Log.d(TAG, "parse: ${e.message}")
            null
        }
    }

    suspend fun home(): CnoHome? {
        val now = System.currentTimeMillis()
        homeCache?.let { if (now - homeAt < HOME_TTL_MS) return it }
        val fresh = parseOrNull<CnoHome>(getJson("${baseUrl}/api/home")) ?: return homeCache
        homeCache = fresh
        homeAt = now
        return fresh
    }

    suspend fun search(query: String, page: Int): CnoSearchResp? {
        val encoded = java.net.URLEncoder.encode(query, "UTF-8")
        return parseOrNull(getJson("${baseUrl}/api/search?q=$encoded&page=$page"))
    }

    suspend fun detail(kind: String, id: Int): CnoDetail? =
        parseOrNull(getJson("${baseUrl}/api/$kind/$id"))

    suspend fun season(id: Int, number: Int): CnoSeasonResp? =
        parseOrNull(getJson("${baseUrl}/api/tv/$id/season/$number"))

    fun masterUrl(kind: String, id: Int, season: Int?, episode: Int?): String =
        if (kind == "tv") {
            "${baseUrl}/api/s/21/tv/$id/${season ?: 1}/${episode ?: 1}?v=3"
        } else {
            "${baseUrl}/api/s/21/movie/$id?v=3"
        }

    suspend fun gatedMasterUrl(kind: String, id: Int, season: Int?, episode: Int?): String =
        "${masterUrl(kind, id, season, episode)}&${CnoGate.gateParam()}"

    suspend fun masterVariants(kind: String, id: Int, season: Int?, episode: Int?): List<Pair<Int, String>> {
        val url = gatedMasterUrl(kind, id, season, episode)
        repeat(2) {
            val body = getJson(url)
            if (body != null) {
                val out = CnoParse.parseMasterVariants(body)
                if (out.isNotEmpty()) return out
            }
        }
        return emptyList()
    }

    suspend fun subtitles(kind: String, id: Int, season: Int?, episode: Int?): List<CnoSubFile> {
        val url = if (kind == "tv") {
            "${baseUrl}/api/subs/list/tv/$id/${season ?: 1}/${episode ?: 1}"
        } else {
            "${baseUrl}/api/subs/list/movie/$id"
        }
        return parseOrNull<CnoSubsResp>(getJson(url))?.files.orEmpty()
    }

    fun subtitleUrl(kind: String, id: Int, season: Int?, episode: Int?, fileId: String): String =
        if (kind == "tv") {
            "${baseUrl}/api/subs/file/tv/$id/${season ?: 1}/${episode ?: 1}/$fileId.vtt"
        } else {
            "${baseUrl}/api/subs/file/movie/$id/$fileId.vtt"
        }
}

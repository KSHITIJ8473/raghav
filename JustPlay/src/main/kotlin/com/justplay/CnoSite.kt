package com.justplay

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.lagradost.api.Log
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.mozilla.javascript.BaseFunction
import org.mozilla.javascript.Context
import org.mozilla.javascript.Scriptable
import org.mozilla.javascript.ScriptableObject
import java.util.Locale
import java.util.UUID

@JsonIgnoreProperties(ignoreUnknown = true)
internal data class CnoSiteSource(
    val kind: String? = null,
    val own: Boolean? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
internal data class CnoSiteDetail(
    val sources: List<CnoSiteSource>? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
internal data class CnoSiteSub(
    val id: String? = null,
    val lang: String? = null,
    val label: String? = null,
    val hi: Boolean? = null,
    val forced: Boolean? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
internal data class CnoSiteSubs(
    val files: List<CnoSiteSub>? = null
)

internal object CnoPlayGate {

    private val TOKEN_REGEX = Regex("""^[0-9a-z]{6,8}\.[\w-]{12}\.[\w-]{16}$""")
    private const val TTL_MS = 9 * 60 * 1000L

    @Volatile
    private var cachedToken: String? = null

    @Volatile
    private var cachedAt = 0L

    @Volatile
    private var cachedError: String? = null

    private fun stubScript(userAgent: String): String {
        val ua = userAgent.replace('\\', ' ').replace('"', ' ').replace('$', ' ')
        return """
            var window = {
                document: {
                    nodeType: 9, nodeName: "#document", childNodes: [{}, {}],
                    documentElement: { nodeType: 1, nodeName: "HTML", childNodes: [{}, {}], tagName: "HTML", style: {}, dataset: {} },
                    head: { appendChild: function () {}, nodeType: 1, nodeName: "HEAD", tagName: "HEAD", childNodes: [] },
                    body: { nodeType: 1, nodeName: "BODY", tagName: "BODY", childNodes: [] },
                    createElement: function (tag) {
                        var up = String(tag || "").toUpperCase();
                        return { nodeType: 1, nodeName: up, tagName: up,
                                 canPlayType: function () { return ""; },
                                 childNodes: [], style: {}, dataset: {} };
                    }
                },
                navigator: {
                    userAgent: "$ua", platform: "Win32", vendor: "Google Inc.",
                    vendorSub: "", language: "en-US", languages: ["en-US", "en"],
                    maxTouchPoints: 0, hardwareConcurrency: 8
                },
                setTimeout: function () { return 1; },
                clearTimeout: function () {},
                location: { href: "https://cno.to/", protocol: "https:", host: "cno.to" },
                screen: { width: 1920, height: 1080, colorDepth: 24 },
                innerWidth: 1920, innerHeight: 1080, devicePixelRatio: 1
            };
            window.self = window;
            window.window = window;
        """.trimIndent()
    }

    private fun generateToken(script: String, callbackName: String): String? {
        var captured: String? = null
        val ctx = Context.enter()
        try {
            ctx.optimizationLevel = -1
            val scope: Scriptable = ctx.initStandardObjects()
            ctx.evaluateString(scope, stubScript(CnoSite.UA), "stub", 1, null)
            val windowObj = ScriptableObject.getProperty(scope, "window") as? Scriptable
                ?: return null
            val callback = object : BaseFunction() {
                override fun call(
                    cx: Context, scope: Scriptable, thisObj: Scriptable, args: Array<out Any?>
                ): Any? {
                    captured = args.firstOrNull()?.toString()
                    return null
                }
            }
            ScriptableObject.putProperty(windowObj, callbackName, callback)
            ctx.evaluateString(scope, script, "pass", 1, null)
        } catch (_: Exception) {
            return null
        } finally {
            Context.exit()
        }
        return captured?.takeIf { TOKEN_REGEX.matches(it) }
    }

    suspend fun gateParam(base: String, headers: Map<String, String>): String {
        val now = System.currentTimeMillis()
        cachedToken?.let { if (now - cachedAt < TTL_MS) return "g=$it" }
        cachedError?.let { if (now - cachedAt < TTL_MS) return "g=x-$it" }
        var lastError = "load"
        for (kind in listOf("pass.js", "pass.txt", "pass.js")) {
            val cb = "__p" + UUID.randomUUID().toString().replace("-", "").substring(0, 10)
            val millis36 = System.currentTimeMillis().toString(36)
            val script = try {
                val res = app.get("$base/api/s/21/$kind?c=$cb&_=$millis36", headers = headers, timeout = 15L)
                if (res.code == 200) res.text else null
            } catch (_: Exception) {
                null
            } ?: continue
            val token = generateToken(script, cb)
            cachedAt = System.currentTimeMillis()
            if (token != null) {
                cachedToken = token
                cachedError = null
                return "g=$token"
            }
            lastError = "empty"
        }
        val error = lastError.replace(Regex("[^A-Za-z]"), "").take(24).ifEmpty { "load" }
        cachedToken = null
        cachedError = error
        cachedAt = System.currentTimeMillis()
        return "g=x-$error"
    }
}

internal object CnoSite {

    const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/159.0.0.0 Safari/537.36"

    private const val DEFAULT_MAIN = "https://cno.to"

    private suspend fun resolveBase(): String {
        val remote = FirebaseDomainHelper.getDomain("justplay_cno")
            ?: FirebaseDomainHelper.getDomain("cno")
        return remote?.takeIf { it.startsWith("https://") }?.trimEnd('/') ?: DEFAULT_MAIN
    }

    private fun headers(base: String): Map<String, String> = mapOf(
        "User-Agent" to UA,
        "Accept" to "application/json, text/plain, */*",
        "Accept-Language" to "en-US,en;q=0.9",
        "Referer" to "$base/"
    )

    private suspend fun getJson(base: String, path: String): String? {
        return try {
            val res = app.get("$base$path", headers = headers(base), timeout = 30L)
            if (res.code == 200) res.text else null
        } catch (e: Exception) {
            Log.d("CnoSite", "get $path: ${e.message}")
            null
        }
    }

    private inline fun <reified T : Any> parseOrNull(body: String?): T? {
        if (body.isNullOrBlank()) return null
        return try {
            parseJson<T>(body)
        } catch (_: Exception) {
            null
        }
    }

    private fun qualityFromHeight(height: Int): Int = when {
        height >= 2160 -> Qualities.P2160.value
        height >= 1440 -> Qualities.P1440.value
        height >= 1080 -> Qualities.P1080.value
        height >= 720 -> Qualities.P720.value
        height >= 480 -> Qualities.P480.value
        height >= 360 -> Qualities.P360.value
        else -> Qualities.Unknown.value
    }

    private fun parseMasterVariants(body: String): List<Pair<Int, String>> {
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

    suspend fun invoke(
        res: PlayLinkData,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val id = res.id ?: return
        val base = resolveBase()
        val isMovie = res.isMovie || res.type == "movie"
        val season = res.season ?: 1
        val episode = res.episode ?: 1
        val streamHeaders = mapOf(
            "User-Agent" to UA,
            "Accept" to "*/*",
            "Referer" to "$base/"
        )

        val detail = parseOrNull<CnoSiteDetail>(getJson(base, if (isMovie) "/api/movie/$id" else "/api/tv/$id"))
        val sources = detail?.sources
        if (!sources.isNullOrEmpty() && sources.none { it.kind == "hls" && it.own == true }) return

        val masterPath = if (isMovie) "/api/s/21/movie/$id?v=3" else "/api/s/21/tv/$id/$season/$episode?v=3"
        val gatedMaster = "$base$masterPath&${CnoPlayGate.gateParam(base, headers(base))}"

        val masterBody = getJson(base, gatedMaster.removePrefix(base))
        var variants = masterBody?.let { parseMasterVariants(it) }.orEmpty()
        if (variants.isEmpty()) {
            val again = getJson(base, gatedMaster.removePrefix(base))
            variants = again?.let { parseMasterVariants(it) }.orEmpty()
        }

        if (variants.isNotEmpty()) {
            for ((height, uri) in variants.sortedByDescending { it.first }) {
                callback.invoke(
                    newExtractorLink(
                        "[Cno]",
                        PlayLabels.buildLabel("cno", "CNO Original \u2022 Server 21", "${height}p"),
                        uri,
                        ExtractorLinkType.M3U8
                    ) {
                        this.referer = "$base/"
                        this.headers = streamHeaders
                        this.quality = qualityFromHeight(height)
                    }
                )
            }
        } else {
            callback.invoke(
                newExtractorLink(
                    "[Cno]",
                    PlayLabels.buildLabel("cno", "CNO Original \u2022 Server 21", ""),
                    gatedMaster,
                    ExtractorLinkType.M3U8
                ) {
                    this.referer = "$base/"
                    this.headers = streamHeaders
                    this.quality = Qualities.Unknown.value
                }
            )
        }

        if (variants.isEmpty()) {
            emitSubs(res, base, streamHeaders, subtitleCallback)
            return
        }

        callback.invoke(
            newExtractorLink(
                "[Cno]",
                PlayLabels.buildLabel("cno", "CNO Original \u2022 Server 21", "Download"),
                gatedMaster,
                ExtractorLinkType.M3U8
            ) {
                this.referer = "$base/"
                this.headers = streamHeaders
                this.quality = Qualities.Unknown.value
            }
        )

        emitSubs(res, base, streamHeaders, subtitleCallback)
    }

    private suspend fun emitSubs(
        res: PlayLinkData,
        base: String,
        streamHeaders: Map<String, String>,
        subtitleCallback: (SubtitleFile) -> Unit
    ) {
        val id = res.id ?: return
        val isMovie = res.isMovie || res.type == "movie"
        val season = res.season ?: 1
        val episode = res.episode ?: 1
        val subsPath = if (isMovie) "/api/subs/list/movie/$id" else "/api/subs/list/tv/$id/$season/$episode"
        val subs = parseOrNull<CnoSiteSubs>(getJson(base, subsPath))?.files.orEmpty()
        val seen = mutableSetOf<String>()
        for (sub in subs) {
            val fileId = sub.id?.takeIf { it.isNotBlank() } ?: continue
            val key = "${sub.lang}|${sub.hi == true}|${sub.forced == true}"
            if (!seen.add(key)) continue
            var label = sub.label?.takeIf { it.isNotBlank() } ?: sub.lang ?: continue
            if (sub.hi == true) label += " SDH"
            if (sub.forced == true) label += " forced"
            val filePath = if (isMovie) "/api/subs/file/movie/$id/$fileId.vtt"
                else "/api/subs/file/tv/$id/$season/$episode/$fileId.vtt"
            subtitleCallback.invoke(
                newSubtitleFile(label, "$base$filePath") {
                    this.headers = streamHeaders
                    val tag = sub.lang?.trim()?.replace('_', '-')?.takeIf {
                        it.matches(Regex("^[a-z]{2,3}(-[a-zA-Z0-9]{2,8})?$"))
                    }
                    if (tag != null) {
                        Locale.forLanguageTag(tag).language.takeIf { it.isNotBlank() }
                            ?.let { this.lang = it }
                    }
                }
            )
        }
    }
}

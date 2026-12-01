package com.anihosts

import android.util.Base64
import com.lagradost.api.Log
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject
import java.util.regex.Matcher
import java.util.regex.Pattern
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

object AniHostsSources {

    private const val TAG = "AniHosts"
    const val SRC = "AniHosts"
    const val UA = AniHostsApi.UA

    private const val KAZE_LABEL = "Kage - Multi audio"
    private const val EDGE_SUB_LABEL = "Edge - Sub"
    private const val EDGE_DUB_LABEL = "Edge - Dub"
    private const val MEGA_SUB_LABEL = "Megaplay - Subbed"
    private const val MEGA_DUB_LABEL = "Megaplay - Dubbed"

    private fun log(where: String, e: Exception) {
        if (e is CancellationException) return
        Log.d(TAG, "$where: ${e.message}")
    }

    private fun edgeLabel(audio: String) = if (audio == "dub") EDGE_DUB_LABEL else EDGE_SUB_LABEL
    private fun megaLabel(audio: String) = if (audio == "dub") MEGA_DUB_LABEL else MEGA_SUB_LABEL

    private suspend fun emitSubtitle(
        label: String,
        url: String,
        headers: Map<String, String>,
        seenUrls: MutableSet<String>,
        subtitleCallback: (SubtitleFile) -> Unit
    ) {
        if (url.isBlank() || !url.startsWith("http")) return
        if (!seenUrls.add(url)) return
        try {
            subtitleCallback(
                newSubtitleFile(label.ifBlank { "English" }, url) {
                    this.headers = headers
                }
            )
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            log("subtitle $label", e)
        }
    }

    private fun bestHeight(master: String): Int =
        Regex("""RESOLUTION=(\d+)x(\d+)""").findAll(master)
            .mapNotNull { it.groupValues[2].toIntOrNull() }
            .maxOrNull() ?: 0

    suspend fun kaze(
        mal: String,
        episode: String,
        anilist: String?,
        seenSubUrls: MutableSet<String>,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val embedUrls = buildList {
            add("https://anihosts.xyz/p/home/embed/mal/$mal/$episode")
            if (!anilist.isNullOrBlank()) {
                add("https://anihosts.xyz/p/home/embed/anilist/$anilist/$episode")
            }
        }

        for (embedUrl in embedUrls) {
            for (round in 0 until 2) {
                val page = try {
                    app.get(
                        embedUrl,
                        headers = mapOf(
                            "User-Agent" to UA,
                            "Accept" to "text/html,application/xhtml+xml,*/*;q=0.8",
                            "Referer" to "${AniHostsApi.SITE}/"
                        ),
                        timeout = 20L
                    ).text
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    log("kaze embed", e)
                    continue
                }

                val stateMatch = Regex("""id="state-data"[^>]*>(.*?)</script>""", RegexOption.DOT_MATCHES_ALL)
                    .find(page) ?: continue
                val state = try {
                    JSONObject(stateMatch.groupValues[1])
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    log("kaze state", e)
                    continue
                }
                if (state.optString("status") != "ready") break
                val src = state.optString("src").takeIf { it.startsWith("http") } ?: continue

                val embedHtml = try {
                    app.get(
                        src,
                        headers = mapOf(
                            "User-Agent" to UA,
                            "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
                            "Referer" to "${AniHostsApi.SITE}/"
                        ),
                        timeout = 20L
                    ).text
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    log("kaze player", e)
                    continue
                }

                val setupSource = unpackPacker(embedHtml) ?: embedHtml
                val rawFile = (
                    Regex("""sources:\[\{file:"([^"]+)"""").find(setupSource)?.groupValues?.get(1)
                        ?: Regex("""file:"([^"]+)"""").find(setupSource)?.groupValues?.get(1)
                    )?.takeIf { it.startsWith("http") } ?: continue
                val isHls = rawFile.contains(".m3u8")
                val master = rawFile

                // uqload 403s master fetches carrying its own referer or origin, keep the headers bare
                val playHeaders = mapOf("User-Agent" to UA)

                var masterText: String? = null
                if (isHls) {
                    for (attempt in 0 until 2) {
                        val text = try {
                            app.get(master, headers = playHeaders, timeout = 20L).text
                        } catch (e: Exception) {
                            if (e is CancellationException) throw e
                            log("kaze master", e)
                            null
                        }
                        if (text != null && text.startsWith("#EXTM3U")) {
                            val promo = !text.contains("TYPE=AUDIO") && text.contains("index.m3u8")
                            if (!promo) {
                                masterText = text
                                break
                            }
                        }
                        if (attempt == 0) delay(1500)
                    }
                }

                for (m in Regex("""file:"([^"]+\.(?:vtt|srt))",label:"([^"]*)",kind:"captions"""").findAll(setupSource)) {
                    val subUrl = m.groupValues[1]
                    if (subUrl.contains("thumb", ignoreCase = true) || subUrl.contains("empty.", ignoreCase = true)) continue
                    emitSubtitle(
                        m.groupValues[2].ifBlank { "English" },
                        subUrl,
                        playHeaders,
                        seenSubUrls,
                        subtitleCallback
                    )
                }

                val height = masterText?.let { bestHeight(it) } ?: 0
                callback(
                    newExtractorLink(
                        SRC, KAZE_LABEL, master,
                        type = if (isHls) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                    ) {
                        this.headers = playHeaders
                        if (height > 0) quality = height
                    }
                )
                return true
            }
        }
        return false
    }

    fun unpackPacker(html: String): String? {
        val idx = html.indexOf("eval(function(p,a,c,k,e,d)")
        if (idx < 0) return null
        val packed = html.substring(idx)
        val m = Regex("""\}\('([^']*(?:\\.[^']*)*)',(\d+),(\d+),'([^']*(?:\\.[^']*)*)'\.split\('\|'\)""")
            .find(packed) ?: return null

        var p = m.groupValues[1]
            .replace("\\\\", "\u0000")
            .replace("\\'", "'")
            .replace("\u0000", "\\")
        val a = m.groupValues[2].toIntOrNull() ?: return null
        val c = m.groupValues[3].toIntOrNull() ?: return null
        val k = m.groupValues[4].split("|")
        if (a < 2 || a > 36 || c <= 0) return null

        val chars = "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ"
        fun baseN(num: Int, base: Int): String {
            var n = num
            val sb = StringBuilder()
            while (n > 0) {
                sb.insert(0, chars[n % base])
                n /= base
            }
            return if (sb.isEmpty()) "0" else sb.toString()
        }

        // replacements are quoted to keep the regex safe on packed payloads
        for (i in (c - 1) downTo 0) {
            val replacement = k.getOrNull(i)?.takeIf { it.isNotEmpty() } ?: continue
            val token = baseN(i, a)
            p = p.replace(
                Regex("""\b${Pattern.quote(token)}\b"""),
                Matcher.quoteReplacement(replacement)
            )
        }
        return p
    }

    suspend fun edge(
        mal: String,
        episode: String,
        audio: String,
        seenSubUrls: MutableSet<String>,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val kind = if (audio == "dub") "dub" else "sub"
        val origins = try {
            AniHostsApi.edgeOrigins()
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            log("edge origins", e)
            listOf("https://edge.animetvplus.com", "https://edge.anihosts.xyz")
        }

        var master: String? = null
        var masterText: String? = null
        for (origin in origins) {
            val url = "$origin/v/$mal/$episode/$kind.m3u8"
            val res = try {
                app.get(url, headers = mapOf("User-Agent" to UA), timeout = 15L)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                log("edge $origin", e)
                continue
            }
            if (res.code == 200 && res.text.contains("#EXTM3U")) {
                master = url
                masterText = res.text
                break
            }
        }
        master ?: return false

        callback(
            newExtractorLink(SRC, edgeLabel(kind), master, type = ExtractorLinkType.M3U8) {
                this.referer = "${AniHostsApi.SITE}/"
                this.headers = mapOf("User-Agent" to UA)
                val h = masterText?.let { bestHeight(it) } ?: 0
                if (h > 0) quality = h
            }
        )

        emitCdnSubtitles(mal, episode, kind, seenSubUrls, subtitleCallback)
        return true
    }

    suspend fun edgeExists(mal: String, episode: String, audio: String): Boolean {
        val kind = if (audio == "dub") "dub" else "sub"
        val origins = try {
            AniHostsApi.edgeOrigins()
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            log("edge origins", e)
            listOf("https://edge.animetvplus.com", "https://edge.anihosts.xyz")
        }.take(2)
        for (origin in origins) {
            val ok = try {
                val res = app.get(
                    "$origin/v/$mal/$episode/$kind.m3u8",
                    headers = mapOf("User-Agent" to UA),
                    timeout = 12L
                )
                res.code == 200 && res.text.contains("#EXTM3U")
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                log("edge probe $origin", e)
                false
            }
            if (ok) return true
        }
        return false
    }

    private suspend fun emitCdnSubtitles(
        mal: String,
        episode: String,
        kind: String,
        seenSubUrls: MutableSet<String>,
        subtitleCallback: (SubtitleFile) -> Unit
    ) {
        val root = AniHostsApi.cdnTracks(mal, episode) ?: return
        val tracks = root.optJSONArray("tracks") ?: return

        val wantedRoles = if (kind == "dub") setOf("dubtitle", "full", "signs") else setOf("full", "signs", "dubtitle")

        data class RankedTrack(val idx: Int, val track: JSONObject)

        val candidates = mutableListOf<RankedTrack>()
        for (i in 0 until tracks.length()) {
            val t = tracks.optJSONObject(i) ?: continue
            val role = t.optText("role").lowercase()
            if (role in wantedRoles) {
                candidates.add(RankedTrack(i, t))
            }
        }

        val sorted = candidates.sortedWith(compareBy(
            { rt ->
                val role = rt.track.optText("role").lowercase()
                when {
                    kind == "dub" && role == "dubtitle" -> 0
                    kind == "dub" && role == "full" -> 1
                    kind == "dub" -> 2
                    role == "full" -> 0
                    role == "signs" -> 1
                    else -> 2
                }
            },
            { rt -> if (rt.track.optBoolean("default", false)) 0 else 1 },
            { rt ->
                val lang = rt.track.optText("lang").lowercase()
                val label = rt.track.optText("label").lowercase()
                if (lang == "en" || lang == "eng" || label.startsWith("english")) 0 else 1
            },
            { it.idx }
        ))

        val subHeaders = mapOf("User-Agent" to UA, "Referer" to "${AniHostsApi.SITE}/")

        // no format=vtt request so typeset ASS tracks keep their original files
        for ((_, t) in sorted) {
            val files = t.optJSONObject("files") ?: JSONObject()
            val rawUrl = t.optText("url").takeIf { it.startsWith("http") }
            val format = t.optText("format").lowercase()
            val isTypesetAss = format == "ass" || t.optBoolean("typeset", false)

            val file = if (isTypesetAss) {
                files.optText("ass").takeIf { it.startsWith("http") }
                    ?: rawUrl?.takeIf { it.endsWith(".ass", ignoreCase = true) }
                    ?: files.optText("srt").takeIf { it.startsWith("http") }
                    ?: files.optText("vtt").takeIf { it.startsWith("http") }
                    ?: rawUrl
            } else {
                files.optText("srt").takeIf { it.startsWith("http") }
                    ?: files.optText("vtt").takeIf { it.startsWith("http") }
                    ?: rawUrl
                    ?: files.optText("ass").takeIf { it.startsWith("http") }
            } ?: continue

            val baseLabel = t.optText("label").ifBlank { "English" }
            val role = t.optText("role").lowercase()
            val finalLabel = when {
                role == "signs" && !baseLabel.contains("sign", ignoreCase = true) -> "$baseLabel [Signs]"
                role == "dubtitle" && !baseLabel.contains("dubtitle", ignoreCase = true) -> "$baseLabel [Dubtitle]"
                else -> baseLabel
            }
            emitSubtitle(finalLabel, file, subHeaders, seenSubUrls, subtitleCallback)
        }
    }

    private const val MEGA_KEY_SEED = "i?LMTAx0Q6,:}50U"
    private const val MEGA_IV_SEED = "W0;27ToaUpl_P%'c"
    private const val MEGA_TOKEN_KEY = "MpCdnT0k3n!9f2K#xQ7vL5mR8wN1pY4s"
    private const val MEGA_TOKEN_LIFETIME = 7L * 24L * 60L * 60L

    private data class MegaCryptoConfig(
        val keySeed: String,
        val ivSeed: String,
        val tokenSecret: String
    )

    @Volatile
    private var cachedMegaConfig: MegaCryptoConfig? = null

    private fun b64url(bytes: ByteArray): String =
        Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)

    private fun decryptEnc(enc: String, keySeed: String, ivSeed: String): String? = try {
        var b64 = enc.replace('-', '+').replace('_', '/')
        while (b64.length % 4 != 0) b64 += "="
        val cipherBytes = Base64.decode(b64, Base64.DEFAULT)

        val kb = keySeed.toByteArray(Charsets.UTF_8)
        val keyBytes = ByteArray(32)
        System.arraycopy(kb, 0, keyBytes, 0, minOf(32, kb.size))

        val ivb = ivSeed.toByteArray(Charsets.UTF_8)
        val ivBytes = ByteArray(16)
        System.arraycopy(ivb, 0, ivBytes, 0, minOf(16, ivb.size))

        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), IvParameterSpec(ivBytes))
        String(cipher.doFinal(cipherBytes), Charsets.UTF_8)
    } catch (e: Exception) {
        log("mega decrypt", e)
        null
    }

    private suspend fun megaConfig(): MegaCryptoConfig {
        cachedMegaConfig?.let { return it }
        val pinned = MegaCryptoConfig(MEGA_KEY_SEED, MEGA_IV_SEED, MEGA_TOKEN_KEY)
        val parsed = try {
            val js = app.get(
                "https://megaplay.buzz/lib/e1-player.min.js",
                headers = megaHeaders(),
                timeout = 15L
            ).text
            val k = Regex("""SOURCE_ENC_KEY\s*=\s*"([^"]+)"""").find(js)?.groupValues?.get(1)
            val iv = Regex("""SOURCE_ENC_IV\s*=\s*"([^"]+)"""").find(js)?.groupValues?.get(1)
            val tok = Regex("""CDN_TOKEN_SECRET\s*=\s*"([^"]+)"""").find(js)?.groupValues?.get(1)
            if (k != null && iv != null) {
                MegaCryptoConfig(k, iv, tok ?: MEGA_TOKEN_KEY).also { cachedMegaConfig = it }
            } else null
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            log("mega config", e)
            null
        }
        return parsed ?: pinned
    }

    private fun megaHeaders() = mapOf(
        "User-Agent" to UA,
        "Accept" to "*/*",
        "Referer" to "https://megaplay.buzz/"
    )

    private fun migrateLegacyUrl(url: String, host: String = "https://megap.norami.top"): String =
        if (url.contains("https://cdn.imgnex.top/anime")) {
            url.replace("https://cdn.imgnex.top/anime", host)
        } else url

    private fun signUrl(url: String, tokenSecret: String): String {
        val m = Regex("""/([a-f0-9]{32})/([a-f0-9]{32})/""", RegexOption.IGNORE_CASE).find(url)
            ?: return url
        val expires = System.currentTimeMillis() / 1000L + MEGA_TOKEN_LIFETIME
        val payload = "$expires|${m.groupValues[1].lowercase()}/${m.groupValues[2].lowercase()}"
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(tokenSecret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        val signature = mac.doFinal(payload.toByteArray(Charsets.UTF_8))
        val token = "${b64url(payload.toByteArray(Charsets.UTF_8))}.${b64url(signature)}"
        return "$url${if (url.contains('?')) '&' else '?'}token=$token"
    }

    private fun megaPageUrls(mal: String, episode: String, kind: String, anilist: String?): List<String> = buildList {
        add("https://megaplay.buzz/stream/mal/$mal/$episode/$kind")
        if (!anilist.isNullOrBlank()) {
            add("https://megaplay.buzz/stream/ani/$anilist/$episode/$kind")
        }
    }

    suspend fun megaplayExists(
        mal: String,
        episode: String,
        audio: String,
        anilist: String? = null
    ): Boolean {
        val kind = if (audio == "dub") "dub" else "sub"
        for (url in megaPageUrls(mal, episode, kind, anilist)) {
            val found = try {
                val page = app.get(
                    url,
                    headers = mapOf("User-Agent" to UA, "Accept" to "text/html", "Referer" to "${AniHostsApi.SITE}/"),
                    timeout = 12L
                ).text
                Regex("""data-id="\d+"""").containsMatchIn(page)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                log("mega probe", e)
                false
            }
            if (found) return true
        }
        return false
    }

    suspend fun megaplay(
        mal: String,
        episode: String,
        audio: String,
        anilist: String?,
        seenSubUrls: MutableSet<String>,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val kind = if (audio == "dub") "dub" else "sub"
        var pageUrl: String? = null
        var fileId: String? = null

        for (candidateUrl in megaPageUrls(mal, episode, kind, anilist)) {
            val page = try {
                app.get(
                    candidateUrl,
                    headers = mapOf(
                        "User-Agent" to UA,
                        "Accept" to "text/html",
                        "Referer" to "${AniHostsApi.SITE}/"
                    ),
                    timeout = 15L
                ).text
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                log("mega page", e)
                continue
            }
            val fid = Regex("""data-id="(\d+)"""").find(page)?.groupValues?.get(1)
                ?: Regex("""File (\d+) - MegaPlay""").find(page)?.groupValues?.get(1)
            if (!fid.isNullOrBlank()) {
                pageUrl = candidateUrl
                fileId = fid
                break
            }
        }
        if (pageUrl == null || fileId == null) return false

        val ajaxHeaders = mapOf(
            "User-Agent" to UA,
            "Accept" to "application/json, text/javascript, */*; q=0.01",
            "X-Requested-With" to "XMLHttpRequest",
            "Origin" to "https://megaplay.buzz",
            "Referer" to pageUrl
        )
        var root: JSONObject? = null
        for (endpoint in listOf("getSources", "getSourcesNew")) {
            val text = try {
                app.get(
                    "https://megaplay.buzz/stream/$endpoint?id=$fileId&platform=OTHER&st=other",
                    headers = ajaxHeaders,
                    timeout = 20L
                ).text
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                log("mega $endpoint", e)
                continue
            }
            val parsed = try {
                JSONObject(text)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                log("mega $endpoint json", e)
                continue
            }
            val hasSources = parsed.opt("sources")?.let { it is JSONArray && it.length() > 0 || it is JSONObject } == true
            if (hasSources || parsed.optText("enc").isNotBlank()) {
                root = parsed
                break
            }
        }
        root ?: return false

        val cfg = megaConfig()

        var master: String? = null
        when (val sources = root.opt("sources")) {
            is JSONArray -> if (sources.length() > 0) {
                master = sources.optJSONObject(0)?.optText("file")?.takeIf { it.startsWith("http") }
            }
            is JSONObject -> master = sources.optText("file").takeIf { it.startsWith("http") }
        }
        if (master == null) {
            val enc = root.optText("enc").takeIf { it.isNotBlank() } ?: return false
            val seeds = listOf(cfg.keySeed to cfg.ivSeed, MEGA_KEY_SEED to MEGA_IV_SEED).distinct()
            for ((keySeed, ivSeed) in seeds) {
                val plain = decryptEnc(enc, keySeed, ivSeed) ?: continue
                master = try {
                    JSONObject(plain).optText("file")
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    log("mega master json", e)
                    null
                }?.takeIf { it.startsWith("http") }
                if (master != null) break
            }
            master ?: return false
        }

        val masterUrl = migrateLegacyUrl(master)
        val masterOrigin = Regex("""https?://[^/]+""").find(masterUrl)?.value ?: "https://megap.norami.top"

        val tracks = root.optJSONArray("tracks")
        if (tracks != null) {
            for (i in 0 until tracks.length()) {
                val t = tracks.optJSONObject(i) ?: continue
                val kindField = t.optText("kind")
                if (kindField != "captions" && kindField != "subtitles") continue
                val rawFile = t.optText("file").takeIf { it.startsWith("http") } ?: continue
                val file = migrateLegacyUrl(rawFile, masterOrigin)
                emitSubtitle(t.optText("label"), file, megaHeaders(), seenSubUrls, subtitleCallback)
            }
        }

        val sep = if (masterUrl.contains('?')) "&" else "?"
        val stamped = "$masterUrl${sep}t=$kind"
        val signed = signUrl(stamped, cfg.tokenSecret)
        val masterText = try {
            app.get(signed, headers = megaHeaders(), timeout = 20L).text
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            log("mega master", e)
            null
        }

        // with separate audio renditions emit the full master so the player keeps language selection
        val hasAudioRendition = masterText != null &&
            Regex("""#EXT-X-MEDIA:TYPE=AUDIO[^\r\n]*URI="""").containsMatchIn(masterText)

        if (masterText != null && hasAudioRendition) {
            callback(
                newExtractorLink(SRC, megaLabel(kind), signed, type = ExtractorLinkType.M3U8) {
                    this.referer = "https://megaplay.buzz/"
                    this.headers = megaHeaders()
                    val h = bestHeight(masterText)
                    if (h > 0) quality = h
                }
            )
            return true
        }

        if (masterText != null && masterText.startsWith("#EXTM3U")) {
            val base = masterUrl.substringBefore('?').substringBeforeLast('/') + "/"
            val lines = masterText.lines()
            var i = 0
            var emitted = false
            while (i < lines.size) {
                val line = lines[i].trim()
                if (line.startsWith("#EXT-X-STREAM-INF:")) {
                    val quality = Regex("""RESOLUTION=(\d+)x(\d+)""").find(line)?.groupValues?.get(2)?.toIntOrNull()
                    var j = i + 1
                    while (j < lines.size && (lines[j].isBlank() || lines[j].startsWith("#"))) j++
                    if (j < lines.size) {
                        val uri = lines[j].trim()
                        if (uri.isNotEmpty()) {
                            val variant = if (uri.startsWith("http")) uri else base + uri
                            callback(
                                newExtractorLink(
                                    SRC,
                                    if (quality != null) "${megaLabel(kind)} ${quality}p" else megaLabel(kind),
                                    signUrl(variant, cfg.tokenSecret),
                                    type = ExtractorLinkType.M3U8
                                ) {
                                    this.referer = "https://megaplay.buzz/"
                                    this.headers = megaHeaders()
                                    if (quality != null) this.quality = quality
                                }
                            )
                            emitted = true
                        }
                        i = j
                    }
                }
                i++
            }
            if (emitted) return true

            callback(
                newExtractorLink(SRC, megaLabel(kind), signed, type = ExtractorLinkType.M3U8) {
                    this.referer = "https://megaplay.buzz/"
                    this.headers = megaHeaders()
                    val h = bestHeight(masterText)
                    if (h > 0) quality = h
                }
            )
            return true
        }

        callback(
            newExtractorLink(SRC, megaLabel(kind), signed, type = ExtractorLinkType.M3U8) {
                this.referer = "https://megaplay.buzz/"
                this.headers = megaHeaders()
            }
        )
        return true
    }
}

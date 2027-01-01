package com.justplay

import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

internal object BingeSite {
    internal const val BASE = "https://bingeapi.st"
    private const val HOME = "https://bingeapi.com/"
    private const val SALT = "8d0332232640f6e6a422f2603be4be29"
    internal const val PLAYER_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    internal const val PLAYLIST_MIME = "application/vnd.apple.mpegurl"

    private val ticketRegex = Regex("""ticket:\s*"([^"]+)"""")
    private val configKeyRegex = Regex("""\bk=\[([0-9,\s]+)\]""")
    private val configDataRegex = Regex("""\bd=\[([0-9,\s]+)\]""")
    private val obfHostsRegex = Regex("""obfHosts:\s*\[([^\]]*)\]""")
    private val bundleKeyRegex = Regex("""\}\(\[([0-9,]+)\]\)""")
    internal val m3u8Tail = Regex("""\.m3u8(\?|#|$)""", RegexOption.IGNORE_CASE)
    internal val uriAttrRegex = Regex("""URI="([^"]+)"""")

    internal val obfHosts = AtomicReference<Set<String>>(emptySet())
    internal val streamKey = AtomicReference<ByteArray?>(null)

    private fun sha256(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(data)

    private fun b64UrlDecode(value: String): ByteArray {
        val normalized = value.trim().replace('-', '+').replace('_', '/')
        val padded = normalized + "=".repeat((4 - normalized.length % 4) % 4)
        return Base64.getDecoder().decode(padded)
    }

    fun decodeConfig(html: String): String? {
        val k = configKeyRegex.find(html)?.groupValues?.get(1)?.split(',')?.mapNotNull { it.trim().toIntOrNull() }
            ?: return null
        val d = configDataRegex.find(html)?.groupValues?.get(1)?.split(',')?.mapNotNull { it.trim().toIntOrNull() }
            ?: return null
        if (k.isEmpty() || d.isEmpty()) return null
        val raw = ByteArray(d.size) { (d[it] xor k[it % k.size]).toByte() }
        val latin = String(raw, Charsets.ISO_8859_1)
        return String(latin.toByteArray(Charsets.ISO_8859_1), Charsets.UTF_8)
    }

    fun parseObfHosts(config: String): Set<String> =
        obfHostsRegex.find(config)?.groupValues?.get(1)?.let { body ->
            Regex(""""([^"]+)"""").findAll(body).map { it.groupValues[1].lowercase() }.toSet()
        } ?: emptySet()

    fun decrypt(enc: String, ticket: String): String? {
        return try {
            val key = sha256((SALT + ticket).toByteArray(Charsets.UTF_8))
            val data = b64UrlDecode(enc)
            if (data.size <= 16) return null
            val iv = data.copyOfRange(0, 16)
            val body = data.copyOfRange(16, data.size)
            val out = ByteArray(body.size)
            var offset = 0
            var counter = 0
            while (offset < body.size) {
                val block = sha256(key + iv + byteArrayOf(
                    (counter ushr 24).toByte(), (counter ushr 16).toByte(),
                    (counter ushr 8).toByte(), counter.toByte()
                ))
                val n = minOf(32, body.size - offset)
                for (i in 0 until n) out[offset + i] = (body[offset + i].toInt() xor block[i].toInt()).toByte()
                offset += n
                counter++
            }
            String(out, Charsets.UTF_8).takeIf { it.trimStart().startsWith("{") }
        } catch (_: Exception) {
            null
        }
    }

    internal val bundledStreamKey = byteArrayOf(
        0x5d.toByte(), 0x62.toByte(), 0xd1.toByte(), 0xc8.toByte(), 0x75.toByte(), 0x99.toByte(), 0x75.toByte(), 0xd6.toByte(),
        0xed.toByte(), 0x1c.toByte(), 0x13.toByte(), 0x87.toByte(), 0xb4.toByte(), 0xd8.toByte(), 0x72.toByte(), 0x24.toByte(),
        0xc4.toByte(), 0x96.toByte(), 0x94.toByte(), 0xb9.toByte(), 0xa2.toByte(), 0x4f.toByte(), 0x82.toByte(), 0x17.toByte(),
        0xc9.toByte(), 0xef.toByte(), 0xc2.toByte(), 0xbf.toByte(), 0x27.toByte(), 0xf0.toByte(), 0x5b.toByte(), 0xc3.toByte()
    )

    fun streamKeyFromBundle(js: String): ByteArray? {
        val arr = bundleKeyRegex.find(js)?.groupValues?.get(1)?.split(',')?.mapNotNull { it.trim().toIntOrNull() }
            ?: return null
        if (arr.size < 16) return null
        return ByteArray(arr.size) { (arr[it] xor ((it * 37 + 11) and 255)).toByte() }
    }

    fun unxor(bytes: ByteArray, key: ByteArray): ByteArray {
        val out = ByteArray(bytes.size)
        for (i in bytes.indices) out[i] = (bytes[i].toInt() xor key[i % key.size].toInt()).toByte()
        return out
    }

    private fun apiHeaders(ticket: String): Map<String, String> = mapOf(
        "User-Agent" to PLAYER_UA,
        "Accept" to "application/json",
        "X-BB-Player" to "1",
        "X-BB-Ticket" to ticket
    )

    private val streamHeaders = mapOf(
        "User-Agent" to PLAYER_UA,
        "Referer" to "$BASE/",
        "Origin" to BASE
    )

    private fun embedUrl(res: PlayLinkData): String {
        val id = res.id?.toString() ?: res.imdbId ?: return ""
        return if (res.season != null && res.episode != null) {
            "$BASE/embed/tv/$id/${res.season}/${res.episode}"
        } else if (res.season != null) {
            "$BASE/embed/tv/$id/${res.season}/1"
        } else {
            "$BASE/embed/movie/$id"
        }
    }

    private fun extractConfig(html: String): String? {
        ticketRegex.find(html)?.let { return html }
        val decoded = decodeConfig(html) ?: return null
        return decoded.takeIf { ticketRegex.containsMatchIn(it) }
    }

    private suspend fun fetchConfig(url: String): String? {
        val html = try {
            app.get(url, headers = PlayNet.browserHeaders(HOME), timeout = 20L).text
        } catch (_: Exception) {
            ""
        }
        extractConfig(html)?.let { return it }
        return try {
            val killer = PlayNet.killerFor(url)
            extractConfig(app.get(url, headers = PlayNet.browserHeaders(HOME), interceptor = killer, timeout = 45L).text)
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun apiJson(path: String, ticket: String): JSONObject? {
        repeat(3) { attempt ->
            try {
                val text = app.get("$BASE$path", headers = apiHeaders(ticket), timeout = 15L).text
                if (text.trimStart().startsWith("{")) {
                    runCatching { return JSONObject(text) }
                }
            } catch (_: Exception) {
            }
            if (attempt < 2) kotlinx.coroutines.delay(700L)
        }
        return null
    }

    private fun decrypted(json: JSONObject?, ticket: String): JSONObject? {
        val enc = json?.optString("enc")?.takeIf { it.isNotBlank() } ?: return null
        return decrypt(enc, ticket)?.let { runCatching { JSONObject(it) }.getOrNull() }
    }

    private fun linkType(type: String?, url: String): ExtractorLinkType {
        val clean = url.substringBefore("?").lowercase()
        return when {
            clean.endsWith(".mpd") || type.equals("dash", true) -> ExtractorLinkType.DASH
            clean.endsWith(".m3u8") || type.equals("hls", true) -> ExtractorLinkType.M3U8
            else -> ExtractorLinkType.VIDEO
        }
    }

    private data class Rendition(val label: String, val url: String)
    private data class Resolved(
        val url: String,
        val type: String?,
        val quality: String?,
        val renditions: List<Rendition>,
        val subtitles: List<Triple<String, String, String>>
    )

    private fun parseResolved(json: JSONObject?): Resolved? {
        if (json == null || !json.optBoolean("ok", false)) return null
        val renditions = mutableListOf<Rendition>()
        json.optJSONArray("qualities")?.let { arr ->
            for (i in 0 until arr.length()) {
                val q = arr.optJSONObject(i) ?: continue
                val u = q.optString("url").takeIf { it.startsWith("http") } ?: continue
                renditions.add(Rendition(q.optString("label").ifBlank { "Auto" }, u))
            }
        }
        val subtitles = mutableListOf<Triple<String, String, String>>()
        json.optJSONArray("subtitles")?.let { arr ->
            for (i in 0 until arr.length()) {
                val s = arr.optJSONObject(i) ?: continue
                val u = s.optString("url").takeIf { it.startsWith("http") } ?: continue
                subtitles.add(Triple(s.optString("lang").ifBlank { "en" }, s.optString("label"), u))
            }
        }
        val url = json.optString("url").takeIf { it.startsWith("http") }
        if (url == null && renditions.isEmpty()) return null
        return Resolved(url.orEmpty(), json.optString("type"), json.optString("quality"), renditions, subtitles)
    }

    suspend fun invoke(
        res: PlayLinkData,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        try {
            val embed = embedUrl(res)
            if (embed.isBlank()) return
            val config = fetchConfig(embed) ?: return
            val ticket = ticketRegex.find(config)?.groupValues?.get(1) ?: return
            obfHosts.set(parseObfHosts(config))
            val sources = decrypted(apiJson("/api/player/sources", ticket), ticket) ?: return
            if (!sources.optBoolean("ok", false)) return
            val servers = sources.optJSONArray("servers") ?: return
            val entries = mutableListOf<Pair<String, String>>()
            for (i in 0 until servers.length()) {
                val s = servers.optJSONObject(i) ?: continue
                val src = s.optString("source_url").ifBlank { s.optString("sourceUrl") }.takeIf { it.isNotBlank() } ?: continue
                entries.add(s.optString("label").ifBlank { s.optString("id").ifBlank { "Server" } } to src)
            }
            if (entries.isEmpty()) return
            val gate = Semaphore(6)
            val unique: List<Pair<String, String>> = entries.distinctBy { it.second }
            coroutineScope {
                val jobs = unique.map { entry ->
                    async(Dispatchers.IO) {
                        gate.withPermit {
                            val path = "/api/player/resolve?src=" + URLEncoder.encode(entry.second, "UTF-8")
                            val resolved = withTimeoutOrNull(15_000L) {
                                parseResolved(decrypted(apiJson(path, ticket), ticket))
                            } ?: return@withPermit
                            emit(entry.first, resolved, subtitleCallback, callback)
                        }
                    }
                }
                jobs.forEach { runCatching { it.await() } }
            }
        } catch (_: Exception) {}
    }

    private fun playUrl(url: String): Pair<String, ExtractorLinkType> {
        val host = runCatching { java.net.URI(url).host?.lowercase() }.getOrNull() ?: ""
        val type = linkType(null, url)
        return if (host.isNotEmpty() && host in obfHosts.get() && BingeProxy.ready(url)) {
            BingeProxy.url(url) to ExtractorLinkType.M3U8
        } else {
            url to type
        }
    }

    private suspend fun emit(
        server: String,
        resolved: Resolved,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        for ((lang, label, url) in resolved.subtitles) {
            subtitleCallback(SubtitleFile(lang.ifBlank { label }.ifBlank { "en" }, url).apply { headers = streamHeaders })
        }
        val baseInfo = resolved.quality?.takeIf { it.isNotBlank() }.orEmpty()
        val targets = if (resolved.renditions.isNotEmpty()) {
            resolved.renditions.distinctBy { it.url }
        } else {
            if (resolved.url.isBlank()) return
            listOf(Rendition(baseInfo, resolved.url))
        }
        for ((label, url) in targets) {
            val (play, type) = playUrl(url)
            val qualityLabel = listOfNotNull(label.takeIf { it.isNotBlank() }, baseInfo.takeIf { it.isNotBlank() })
                .joinToString(" · ")
            callback(
                newExtractorLink(
                    "[BingeAPI]",
                    PlayLabels.buildLabel("bingeapi", server, qualityLabel.ifBlank { resolved.type.orEmpty() }),
                    play,
                    type
                ) {
                    this.quality = PlayNet.getIndexQuality(label.ifBlank { baseInfo })
                    this.headers = streamHeaders
                }
            )
        }
    }
}

internal object BingeProxy {
    private val server = AtomicReference<ServerSocket?>(null)
    private val pool = Executors.newFixedThreadPool(4)
    private var baseUrl = ""

    fun url(target: String): String {
        val base = ensureServer()
        val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(target.toByteArray(Charsets.UTF_8))
        return "$base/p/$encoded"
    }

    private fun ensureServer(): String {
        server.get()?.let { return baseUrl }
        synchronized(this) {
            server.get()?.let { return baseUrl }
            val socket = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
            baseUrl = "http://127.0.0.1:${socket.localPort}"
            server.set(socket)
            pool.execute { while (!socket.isClosed) runCatching { handle(socket.accept()) } }
            return baseUrl
        }
    }

    private fun handle(client: Socket) {
        client.use { socket ->
            socket.soTimeout = 20_000
            val reader = java.io.BufferedReader(java.io.InputStreamReader(socket.getInputStream(), Charsets.ISO_8859_1))
            val requestLine = reader.readLine() ?: return
            val path = requestLine.split(" ").getOrNull(1) ?: return
            val requestHeaders = mutableMapOf<String, String>()
        while (true) {
            val headerLine = reader.readLine() ?: break
            if (headerLine.isBlank()) break
            val colon = headerLine.indexOf(':')
            if (colon > 0) {
                requestHeaders[headerLine.substring(0, colon).trim().lowercase()] =
                    headerLine.substring(colon + 1).trim()
            }
        }
            val encoded = path.removePrefix("/p/")
            val target = runCatching {
                String(Base64.getUrlDecoder().decode(encoded), Charsets.UTF_8)
            }.getOrDefault("")
            if (!target.startsWith("http")) {
                respond(socket, 400, "text/plain", "bad request".toByteArray())
                return
            }
            val body = fetchPlaylist(target)
            if (body == null) {
                respond(socket, 502, "text/plain", "upstream failed".toByteArray())
                return
            }
            val range = requestHeaders["range"]
            if (range != null) {
                val rangeMatch = Regex("""bytes=(\d+)-(\d*)""").find(range)
                val start = rangeMatch?.groupValues?.get(1)?.toLongOrNull() ?: 0L
                val requestedEnd = rangeMatch?.groupValues?.getOrNull(2)?.toLongOrNull()
                val end = minOf(body.lastIndex.toLong(), requestedEnd ?: body.lastIndex.toLong())
                if (start in 0..end) {
                    val slice = body.copyOfRange(start.toInt(), end.toInt() + 1)
                    respondRange(socket, slice, start, end, body.size.toLong())
                    return
                }
            }
            respond(socket, 200, BingeSite.PLAYLIST_MIME, body)
        }
    }

    private fun currentKey(): ByteArray = BingeSite.streamKey.get() ?: BingeSite.bundledStreamKey

    private fun upstreamBytes(fetchUrl: String): ByteArray? {
        repeat(3) {
            try {
                val request = Request.Builder()
                    .url(fetchUrl)
                    .header("User-Agent", BingeSite.PLAYER_UA)
                    .header("Referer", "${BingeSite.BASE}/")
                    .header("Origin", BingeSite.BASE)
                    .build()
                val bytes = app.baseClient.newBuilder().callTimeout(20, TimeUnit.SECONDS).build()
                    .newCall(request).execute().use { r ->
                        if (r.isSuccessful) r.body?.bytes() else null
                    }
                if (bytes != null && bytes.isNotEmpty()) return bytes
            } catch (_: Exception) {
            }
            Thread.sleep(500L)
        }
        return null
    }

    private fun playlistFromBytes(bytes: ByteArray, target: String): ByteArray? {
        if (bytes.size > 7 && bytes.copyOfRange(0, 7).toString(Charsets.US_ASCII) == "#EXTM3U") {
            return rewrite(bytes.toString(Charsets.UTF_8), target)
        }
        val text = BingeSite.unxor(bytes, currentKey()).toString(Charsets.UTF_8)
        if (text.startsWith("#EXTM3U")) return rewrite(text, target)
        refreshKeyFromBundle()?.let { fresh ->
            val retry = BingeSite.unxor(bytes, fresh).toString(Charsets.UTF_8)
            if (retry.startsWith("#EXTM3U")) return rewrite(retry, target)
        }
        return null
    }

    private fun fetchPlaylist(target: String): ByteArray? {
        val direct = upstreamBytes(target)
        if (direct != null) {
            playlistFromBytes(direct, target)?.let { return it }
        }
        val txtUrl = BingeSite.m3u8Tail.replace(target) { m -> m.value.replace(".m3u8", ".txt", ignoreCase = true) }
        if (txtUrl == target) return null
        val bytes = upstreamBytes(txtUrl) ?: return null
        return playlistFromBytes(bytes, target)
    }

    fun ready(target: String): Boolean {
        return fetchPlaylist(target) != null
    }

    private fun refreshKeyFromBundle(): ByteArray? {
        BingeSite.streamKey.get()?.let { return it }
        return try {
            val request = Request.Builder()
                .url("${BingeSite.BASE}/assets/js/player/player.bundle.min.js")
                .header("User-Agent", BingeSite.PLAYER_UA)
                .build()
            val js = app.baseClient.newBuilder().callTimeout(15, TimeUnit.SECONDS).build()
                .newCall(request).execute().use { r -> r.body?.string().orEmpty() }
            BingeSite.streamKeyFromBundle(js)?.also { BingeSite.streamKey.set(it) }
        } catch (_: Exception) {
            null
        }
    }

    private fun rewrite(playlist: String, playlistUrl: String): ByteArray {
        val base = playlistUrl.substringBefore("?").substringBeforeLast("/") + "/"
        val out = StringBuilder(playlist.length + 256)
        for (rawLine in playlist.lines()) {
            val line = rawLine.trim()
            if (line.isEmpty()) {
                out.append('\n')
                continue
            }
            if (line.startsWith("#")) {
                out.append(BingeSite.uriAttrRegex.replace(line) { m -> "URI=\"${mapUrl(m.groupValues[1], base)}\"" })
                out.append('\n')
                continue
            }
            out.append(mapUrl(line, base)).append('\n')
        }
        return out.toString().toByteArray(Charsets.UTF_8)
    }

    private fun mapUrl(raw: String, base: String): String {
        val abs = when {
            raw.startsWith("http") -> raw
            raw.startsWith("/") -> runCatching {
                val u = java.net.URI(base)
                "${u.scheme}://${u.host}$raw"
            }.getOrDefault(raw)
            else -> base + raw
        }
        val host = runCatching { java.net.URI(abs).host?.lowercase() }.getOrNull() ?: ""
        return if (host.isNotEmpty() && host in BingeSite.obfHosts.get()) url(abs) else abs
    }

    private fun respondRange(socket: Socket, slice: ByteArray, start: Long, end: Long, total: Long) {
        try {
            val head = "HTTP/1.1 206 Partial Content\r\nContent-Type: ${BingeSite.PLAYLIST_MIME}\r\n" +
                "Content-Length: ${slice.size}\r\nContent-Range: bytes $start-$end/$total\r\nConnection: close\r\n\r\n"
            socket.getOutputStream().apply {
                write(head.toByteArray(Charsets.ISO_8859_1))
                write(slice)
                flush()
            }
        } catch (_: IOException) {}
    }

    private fun respond(socket: Socket, code: Int, mime: String, body: ByteArray) {
        try {
            val head = "HTTP/1.1 $code ${if (code == 200) "OK" else "Error"}\r\nContent-Type: $mime\r\n" +
                "Content-Length: ${body.size}\r\nConnection: close\r\n\r\n"
            socket.getOutputStream().apply {
                write(head.toByteArray(Charsets.ISO_8859_1))
                write(body)
                flush()
            }
        } catch (_: IOException) {}
    }
}

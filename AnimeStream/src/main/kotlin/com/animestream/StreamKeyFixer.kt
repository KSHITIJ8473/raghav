package com.animestream

import com.lagradost.api.Log
import com.lagradost.cloudstream3.CommonActivity
import com.lagradost.cloudstream3.app
import java.io.BufferedInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.Request
import org.chromium.net.CronetEngine
import org.chromium.net.CronetException
import org.chromium.net.UrlRequest
import org.chromium.net.UrlResponseInfo

/**
 * The site's HLS playlists point at a key endpoint that does not return the
 * raw AES-128 key. Every audio/video version lives under an asset id in the
 * playlist path, and the real segment key is that asset id hex-decoded, which
 * the site's player derives in JavaScript. ExoPlayer cannot do that, so this
 * server serves the playlists with the key uri swapped for the derived key.
 * Media segments are fetched by the player directly from the CDN.
 */
object StreamKeyFixer {

    private const val TAG = "AnimeStream"
    private const val USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/159.0.0.0 Safari/537.36"

    private var serverSocket: ServerSocket? = null
    private var serverPort = 0

    @Volatile
    private var running = false

    @Volatile
    private var cronetEngine: CronetEngine? = null

    private val token: String = UUID.randomUUID().toString().replace("-", "").take(16)
    private val playlistCache = ConcurrentHashMap<String, String>()

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    @Synchronized
    private fun ensureServer(): Int {
        if (running && serverPort > 0) return serverPort
        return try {
            val socket = ServerSocket(0)
            serverSocket = socket
            serverPort = socket.localPort
            running = true
            Thread {
                while (running) {
                    try {
                        val client = socket.accept()
                        Thread { handleRequest(client) }.start()
                    } catch (e: Exception) {
                        if (running) Log.e(TAG, "accept: ${e.message}")
                    }
                }
            }.apply { isDaemon = true }.start()
            serverPort
        } catch (e: Exception) {
            Log.e(TAG, "server: ${e.message}")
            0
        }
    }

    fun fix(playlistUrl: String, mediaId: String): String {
        val port = ensureServer()
        if (port == 0) return playlistUrl
        return "http://127.0.0.1:$port/$token/play.m3u8" +
            "?u=${URLEncoder.encode(playlistUrl, "UTF-8")}&k=$mediaId"
    }

    private fun keyPath(assetId: String): String =
        "http://127.0.0.1:$serverPort/$token/key.bin?k=$assetId"

    // the media cdn rejects jvm and okhttp TLS fingerprints, so on a device the
    // request is repeated through cronet, which uses the browser TLS stack
    private fun fetchPlaylist(url: String): String? {
        playlistCache[url]?.let { return it }
        val viaOkHttp = try {
            httpClient.newCall(
                Request.Builder().url(url).header("User-Agent", USER_AGENT).header("Accept", "*/*").get().build()
            ).execute().use { response ->
                if (response.code == 200) response.body?.string() else null
            }
        } catch (e: Exception) {
            null
        }
        val text = viaOkHttp?.takeIf { it.trimStart('\uFEFF').trimStart().startsWith("#EXTM3U") }
            ?: fetchWithCronet(url)
        if (text != null && text.trimStart('\uFEFF').trimStart().startsWith("#EXTM3U")) {
            if (playlistCache.size > 200) playlistCache.clear()
            playlistCache[url] = text
            return text
        }
        return null
    }

    private fun fetchWithCronet(url: String): String? {
        val context = CommonActivity.activity?.applicationContext ?: return null
        val engine = cronetEngine ?: try {
            CronetEngine.Builder(context)
                .enableHttpCache(CronetEngine.Builder.HTTP_CACHE_DISABLED, 0)
                .build()
                .also { cronetEngine = it }
        } catch (e: Exception) {
            Log.e(TAG, "cronet: ${e.message}")
            return null
        }

        val latch = CountDownLatch(1)
        val body = StringBuilder()
        val callback = object : UrlRequest.Callback() {
            override fun onRedirectReceived(request: UrlRequest?, info: UrlResponseInfo?, newLocation: String?) {
                request?.followRedirect()
            }

            override fun onResponseStarted(request: UrlRequest, info: UrlResponseInfo) {
                request.read(ByteBuffer.allocateDirect(64 * 1024))
            }

            override fun onReadCompleted(request: UrlRequest, info: UrlResponseInfo, buffer: ByteBuffer) {
                buffer.flip()
                val bytes = ByteArray(buffer.remaining())
                buffer.get(bytes)
                buffer.clear()
                body.append(String(bytes, Charsets.UTF_8))
                request.read(buffer)
            }

            override fun onSucceeded(request: UrlRequest, info: UrlResponseInfo) {
                latch.countDown()
            }

            override fun onFailed(request: UrlRequest, info: UrlResponseInfo?, error: CronetException?) {
                latch.countDown()
            }

            override fun onCanceled(request: UrlRequest, info: UrlResponseInfo) {
                latch.countDown()
            }
        }

        val executor = Executors.newSingleThreadExecutor()
        try {
            engine.newUrlRequestBuilder(url, callback, executor)
                .addHeader("User-Agent", USER_AGENT)
                .addHeader("Accept", "*/*")
                .build()
                .start()
            latch.await(30, TimeUnit.SECONDS)
        } catch (e: Exception) {
            Log.e(TAG, "cronet request: ${e.message}")
        } finally {
            executor.shutdown()
        }
        return body.toString().takeIf { it.isNotBlank() }
    }

    private fun handleRequest(client: Socket) {
        client.use { socket ->
            try {
                val input = BufferedInputStream(socket.getInputStream())
                val requestLine = readLine(input) ?: return
                val method = requestLine.split(" ").getOrNull(0) ?: "GET"
                val path = requestLine.split(" ").getOrNull(1) ?: return
                while (true) {
                    val line = readLine(input) ?: break
                    if (line.isEmpty()) break
                }

                val query = if (path.contains('?')) path.substringAfter('?') else ""
                val params = query.split('&').mapNotNull {
                    val idx = it.indexOf('=')
                    if (idx <= 0) null
                    else it.substring(0, idx) to runCatching { URLDecoder.decode(it.substring(idx + 1), "UTF-8") }.getOrDefault("")
                }.toMap()
                val mediaId = params["k"]?.takeIf { it.matches(Regex("[0-9a-f]{32}")) }

                when {
                    path.startsWith("/$token/key.bin") -> {
                        if (mediaId == null) {
                            writeResponse(socket.getOutputStream(), 400, "text/plain", ByteArray(0), method == "HEAD")
                        } else {
                            writeResponse(
                                socket.getOutputStream(), 200, "application/octet-stream",
                                hexToBytes(mediaId), method == "HEAD"
                            )
                        }
                    }
                    path.startsWith("/$token/") && mediaId != null -> {
                        val target = params["u"]
                        if (target == null || !target.startsWith("http")) {
                            writeResponse(socket.getOutputStream(), 400, "text/plain", ByteArray(0), method == "HEAD")
                            return
                        }
                        val text = fetchPlaylist(target)
                        if (text == null) {
                            writeResponse(socket.getOutputStream(), 404, "text/plain", ByteArray(0), method == "HEAD")
                            return
                        }
                        val rewritten = rewritePlaylist(text, target, mediaId)
                        writeResponse(
                            socket.getOutputStream(), 200, "application/vnd.apple.mpegurl",
                            rewritten.toByteArray(Charsets.UTF_8), method == "HEAD"
                        )
                    }
                    else -> writeResponse(socket.getOutputStream(), 404, "text/plain", ByteArray(0), method == "HEAD")
                }
            } catch (e: Exception) {
                Log.e(TAG, "request: ${e.message}")
                runCatching { writeResponse(socket.getOutputStream(), 502, "text/plain", ByteArray(0), false) }
            }
        }
    }

    private fun rewritePlaylist(text: String, baseUrl: String, fallbackId: String): String {
        // every version lives under /{assetId}_{locale}/..., and the aes key is
        // the hex-decoded asset id of that version
        val assetId = Regex("[0-9a-f]{32}").find(baseUrl)?.value ?: fallbackId
        val sb = StringBuilder()
        for (raw in text.lineSequence()) {
            val line = raw.trim()
            when {
                line.isEmpty() -> sb.append(raw)
                line.startsWith("#EXT-X-KEY") && line.contains("URI=\"") -> {
                    sb.append(line.replace(Regex("""URI="([^"]+)""""), "URI=\"${keyPath(assetId)}\""))
                }
                line.startsWith("#") -> {
                    if (line.contains("URI=\"")) {
                        sb.append(Regex("""URI="([^"]+)"""").replace(line) { m ->
                            val absolute = resolve(baseUrl, m.groupValues[1])
                            val out = if (absolute.contains(".m3u8")) proxied(absolute, fallbackId) else absolute
                            "URI=\"$out\""
                        })
                    } else {
                        sb.append(line)
                    }
                }
                else -> {
                    val absolute = resolve(baseUrl, line)
                    sb.append(if (absolute.contains(".m3u8")) proxied(absolute, fallbackId) else absolute)
                }
            }
            sb.append('\n')
        }
        return sb.toString()
    }

    private fun proxied(url: String, mediaId: String): String =
        "http://127.0.0.1:$serverPort/$token/play.m3u8?u=${URLEncoder.encode(url, "UTF-8")}&k=$mediaId"

    private fun resolve(base: String, ref: String): String =
        try {
            URI(base).resolve(ref).toString()
        } catch (_: Exception) {
            ref
        }

    private fun hexToBytes(hex: String): ByteArray =
        ByteArray(hex.length / 2) { i -> hex.substring(i * 2, i * 2 + 2).toInt(16).toByte() }

    private fun readLine(input: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b == -1) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) return sb.toString().trimEnd('\r')
            sb.append(b.toChar())
        }
    }

    private fun writeResponse(out: OutputStream, code: Int, contentType: String, body: ByteArray, headOnly: Boolean) {
        val reason = when (code) {
            200 -> "OK"
            400 -> "Bad Request"
            404 -> "Not Found"
            else -> "Bad Gateway"
        }
        val header = "HTTP/1.1 $code $reason\r\n" +
            "Content-Type: $contentType\r\n" +
            "Content-Length: ${body.size}\r\n" +
            "Access-Control-Allow-Origin: *\r\n" +
            "Connection: close\r\n\r\n"
        out.write(header.toByteArray(Charsets.US_ASCII))
        if (!headOnly) out.write(body)
        out.flush()
    }
}

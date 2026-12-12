package com.laddu100.raghavanime

import com.lagradost.cloudstream3.app
import kotlinx.coroutines.runBlocking
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

object FlixProxy {

    private const val MAX_SESSIONS = 64
    private const val HLS_TYPE = "application/vnd.apple.mpegurl"
    private const val TS_TYPE = "video/mp2t"
    private const val STREAM_TTL_MS = 30 * 60 * 1000L

    private class SegmentKey(val key: ByteArray, val iv: ByteArray?)

    private class Session(val embedId: String, val variant: Int, val audio: String) {
        val lock = Any()
        val playlistCache = ConcurrentHashMap<String, String>()
        val keyCache = ConcurrentHashMap<String, ByteArray>()
        val segmentKeys = ConcurrentHashMap<String, SegmentKey>()
        var stream: FlixCloud.Stream? = null
        var resolvedAt = 0L
    }

    private var serverSocket: ServerSocket? = null
    private var serverPort = 0
    @Volatile
    private var running = false
    private val pool: ExecutorService = Executors.newCachedThreadPool()
    private val streams = ConcurrentHashMap<String, Pair<FlixCloud.Stream, Long>>()

    private val sessions = object : LinkedHashMap<String, Session>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Session>?) = size > MAX_SESSIONS
    }

    private val uriAttribute = Regex("""([A-Z0-9-]+)=("[^"]*"|[^,]*)""")
    private val rangePattern = Regex("""bytes=(\d+)-(\d*)""")

    @Synchronized
    private fun ensureServer(): Int {
        if (running && serverPort > 0) return serverPort
        try {
            val socket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
            serverSocket = socket
            serverPort = socket.localPort
            running = true
            Thread {
                while (running) {
                    try {
                        val connection = socket.accept()
                        pool.execute { handle(connection) }
                    } catch (_: Exception) {
                    }
                }
            }.start()
        } catch (_: Exception) {
        }
        return serverPort
    }

    fun register(embedId: String, variant: Int, audio: String): String? {
        val port = ensureServer()
        if (port == 0) return null
        val key = sessionKey(embedId, variant, audio)
        synchronized(sessions) { sessions.getOrPut(key) { Session(embedId, variant, audio) } }
        return "http://127.0.0.1:$port/$key/master.m3u8"
    }

    private fun sessionKey(embedId: String, variant: Int, audio: String): String {
        val raw = "$embedId|$variant|$audio".toByteArray(Charsets.UTF_8)
        return android.util.Base64.encodeToString(raw, android.util.Base64.URL_SAFE or android.util.Base64.NO_PADDING or android.util.Base64.NO_WRAP)
    }

    private fun sessionFor(key: String): Session? {
        synchronized(sessions) { sessions[key] }?.let { return it }
        val parts = try {
            String(android.util.Base64.decode(key, android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP), Charsets.UTF_8).split("|")
        } catch (_: Exception) {
            return null
        }
        if (parts.size != 3) return null
        val session = Session(parts[0], parts[1].toIntOrNull() ?: return null, parts[2])
        synchronized(sessions) { sessions[key] = session }
        return session
    }

    private fun handle(connection: Socket) {
        try {
            connection.soTimeout = 30000
            val reader = BufferedReader(InputStreamReader(connection.getInputStream()))
            val requestLine = reader.readLine() ?: return
            val rawPath = requestLine.split(" ").getOrNull(1) ?: return
            val headers = mutableMapOf<String, String>()
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
                val index = line.indexOf(':')
                if (index > 0) headers[line.substring(0, index).trim().lowercase()] = line.substring(index + 1).trim()
            }
            val path = rawPath.substringBefore("?")
            val query = rawPath.substringAfter('?', "").split("&").mapNotNull {
                val idx = it.indexOf('=')
                if (idx > 0) it.substring(0, idx) to it.substring(idx + 1) else null
            }.toMap()
            val parts = path.split("/").filter { it.isNotEmpty() }
            if (parts.size < 2) {
                sendStatus(connection, 404)
                return
            }
            val session = sessionFor(parts[0]) ?: run { sendStatus(connection, 404); return }
            when {
                parts[1] == "master.m3u8" -> serveMaster(connection, session)
                parts[1] == "p" -> decode(parts.getOrNull(2))?.let { servePlaylist(connection, session, it) } ?: sendStatus(connection, 404)
                parts[1] == "s" -> decode(parts.getOrNull(2))?.let {
                    serveSegment(connection, session, it, query["k"], query["seq"]?.toLongOrNull() ?: 0L, headers["range"])
                } ?: sendStatus(connection, 404)
                else -> sendStatus(connection, 404)
            }
        } catch (_: Exception) {
        } finally {
            try { connection.close() } catch (_: Exception) {}
        }
    }

    private fun stream(session: Session, force: Boolean = false): FlixCloud.Stream? {
        synchronized(session.lock) {
            val now = System.currentTimeMillis()
            val current = session.stream
            val cacheKey = "${session.embedId}|${session.variant}"
            if (!force) {
                if (current != null && now - session.resolvedAt < STREAM_TTL_MS) return current
                streams[cacheKey]?.takeIf { now - it.second < STREAM_TTL_MS }?.let {
                    session.stream = it.first
                    session.resolvedAt = it.second
                    return it.first
                }
            }
            val fresh = runBlocking { FlixCloud.resolve(session.embedId, session.variant) }
                ?: return if (force) current else null
            if (fresh !== current) {
                session.playlistCache.clear()
                session.keyCache.clear()
            }
            session.stream = fresh
            session.resolvedAt = now
            streams[cacheKey] = fresh to now
            return fresh
        }
    }

    private fun fetchPlaylist(session: Session, url: String): String? {
        session.playlistCache[url]?.let { return it }
        val stream = session.stream ?: return null
        val response = try {
            runBlocking { app.get(url, headers = FlixCloud.HEADERS) }
        } catch (_: Exception) {
            null
        }
        if (response == null || !response.isSuccessful) return null
        val plain = FlixCloud.decryptPlaylist(response.text, stream.playlistKey) ?: return null
        session.playlistCache[url] = plain
        return plain
    }

    private fun loadPlaylist(session: Session, url: String): String? {
        stream(session) ?: return null
        fetchPlaylist(session, url)?.let { return it }
        stream(session, force = true) ?: return null
        return fetchPlaylist(session, url)
    }

    private fun serveMaster(connection: Socket, session: Session) {
        val stream = stream(session) ?: run { sendStatus(connection, 404); return }
        val body = loadPlaylist(session, stream.masterUrl) ?: run { sendStatus(connection, 404); return }
        val lines = body.split("\n").map { it.trim() }.filter { it.isNotEmpty() }
        if (lines.none { it.startsWith("#EXT-X-STREAM-INF") }) {
            sendBytes(connection, mediaPlaylist(session, stream.masterUrl, body).toByteArray(Charsets.UTF_8), HLS_TYPE)
            return
        }
        val base = URI(stream.masterUrl)
        val audioEntries = lines.filter { it.startsWith("#EXT-X-MEDIA") && it.contains("TYPE=AUDIO") }
        val chosenAudio = pickAudio(audioEntries, session.audio)
        val variantIndex = lines.indexOfFirst { it.startsWith("#EXT-X-STREAM-INF") }
        var bestIndex = variantIndex
        var bestHeight = -1
        for (i in lines.indices) {
            if (!lines[i].startsWith("#EXT-X-STREAM-INF")) continue
            val height = attribute(lines[i], "RESOLUTION")?.substringAfter('x')?.toIntOrNull() ?: 0
            if (height > bestHeight) {
                bestHeight = height
                bestIndex = i
            }
        }
        val out = StringBuilder("#EXTM3U\n")
        if (lines[bestIndex].contains("AUDIO=")) {
            chosenAudio?.let { out.append(rewriteUri(it, base, session, "p")).append('\n') }
        }
        out.append(lines[bestIndex]).append('\n')
        lines.getOrNull(bestIndex + 1)?.takeIf { !it.startsWith("#") }?.let {
            out.append(proxyPath(session, base.resolve(it).toString(), "p")).append('\n')
        }
        sendBytes(connection, out.toString().toByteArray(Charsets.UTF_8), HLS_TYPE)
    }

    private fun pickAudio(entries: List<String>, audio: String): String? {
        if (entries.isEmpty()) return null
        if (audio.isNotEmpty()) {
            val wanted = if (audio == "english") listOf("eng", "english") else listOf("jpn", "native")
            entries.firstOrNull { entry ->
                val language = attribute(entry, "LANGUAGE")?.lowercase()
                val name = attribute(entry, "NAME")?.lowercase()
                wanted.any { it == language || it == name }
            }?.let { return it }
        }
        return entries.firstOrNull { it.contains("DEFAULT=YES") } ?: entries.first()
    }

    private fun mediaPlaylist(session: Session, url: String, body: String): String {
        val base = URI(url)
        val out = StringBuilder("#EXTM3U\n")
        var mediaSequence = 0L
        var segmentIndex = 0L
        var keyId: String? = null
        for (raw in body.split("\n")) {
            val line = raw.trim()
            if (line.isEmpty() || line == "#EXTM3U") continue
            when {
                line.startsWith("#EXT-X-MEDIA-SEQUENCE") -> {
                    mediaSequence = line.substringAfter(':').toLongOrNull() ?: 0L
                    out.append(line).append('\n')
                }
                line.startsWith("#EXT-X-KEY") -> {
                    keyId = registerKey(session, line, base)
                }
                line.startsWith("#EXT-X-MAP") -> {
                    val uri = attribute(line, "URI") ?: continue
                    val absolute = base.resolve(uri).toString()
                    out.append(line.replace(uri, proxyPath(session, absolute, "s"))).append('\n')
                }
                line.startsWith("#") -> out.append(line).append('\n')
                else -> {
                    val absolute = base.resolve(line).toString()
                    out.append(proxyPath(session, absolute, "s")).append("?seq=").append(mediaSequence + segmentIndex)
                    keyId?.let { out.append("&k=").append(it) }
                    out.append('\n')
                    segmentIndex++
                }
            }
        }
        return out.toString()
    }

    private fun registerKey(session: Session, line: String, base: URI): String? {
        val method = attribute(line, "METHOD") ?: return null
        if (method == "NONE") return null
        if (method != "AES-128") return null
        val uri = attribute(line, "URI") ?: return null
        val absolute = base.resolve(uri).toString()
        val ivHex = attribute(line, "IV")
        val id = (absolute + ivHex).hashCode().toUInt().toString(16)
        if (session.segmentKeys.containsKey(id)) return id
        val cached = session.keyCache[absolute]
        val key = cached ?: fetchKey(absolute) ?: return null
        session.keyCache[absolute] = key
        val iv = ivHex?.removePrefix("0x")?.padStart(32, '0')?.let { hex ->
            ByteArray(16) { i -> hex.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
        }
        session.segmentKeys[id] = SegmentKey(key, iv)
        return id
    }

    private fun fetchKey(url: String): ByteArray? {
        val response = try {
            runBlocking { app.get(url, headers = FlixCloud.HEADERS) }
        } catch (_: Exception) {
            null
        } ?: return null
        if (!response.isSuccessful) return null
        val bytes = response.body.bytes()
        return bytes.takeIf { it.size == 16 }
    }

    private fun servePlaylist(connection: Socket, session: Session, target: String) {
        val body = loadPlaylist(session, target) ?: run { sendStatus(connection, 404); return }
        val rewritten = mediaPlaylist(session, target, body)
        sendBytes(connection, rewritten.toByteArray(Charsets.UTF_8), HLS_TYPE)
    }

    private fun serveSegment(connection: Socket, session: Session, target: String, keyId: String?, sequence: Long, range: String?) {
        val response = try {
            runBlocking { app.get(target, headers = FlixCloud.HEADERS) }
        } catch (_: Exception) {
            null
        }
        if (response == null || !response.isSuccessful) {
            sendStatus(connection, 404)
            return
        }
        var bytes = FlixCloud.unwrapSegment(response.body.bytes())
        if (keyId != null) {
            val key = session.segmentKeys[keyId] ?: run { sendStatus(connection, 404); return }
            bytes = FlixCloud.decryptSegment(bytes, key.key, key.iv ?: FlixCloud.sequenceIv(sequence)) ?: run { sendStatus(connection, 404); return }
        }
        serveRange(connection, bytes, range)
    }

    private fun serveRange(connection: Socket, bytes: ByteArray, range: String?) {
        val start: Int
        val end: Int
        val match = range?.let { rangePattern.find(it) }
        if (match != null) {
            start = match.groupValues[1].toInt()
            end = if (match.groupValues[2].isEmpty()) bytes.size - 1 else minOf(match.groupValues[2].toInt(), bytes.size - 1)
        } else {
            start = 0
            end = bytes.size - 1
        }
        if (start > end || start >= bytes.size) {
            sendStatus(connection, 416)
            return
        }
        val slice = bytes.copyOfRange(start, end + 1)
        val out: OutputStream = connection.getOutputStream()
        val head = "HTTP/1.1 ${if (match != null) "206 Partial Content" else "200 OK"}\r\n" +
            "Content-Type: $TS_TYPE\r\n" +
            "Content-Length: ${slice.size}\r\n" +
            "Content-Range: bytes $start-$end/${bytes.size}\r\n" +
            "Accept-Ranges: bytes\r\n" +
            "Access-Control-Allow-Origin: *\r\n" +
            "Connection: close\r\n\r\n"
        out.write(head.toByteArray(Charsets.ISO_8859_1))
        out.write(slice)
        out.flush()
    }

    private fun attribute(line: String, name: String): String? {
        for (match in uriAttribute.findAll(line)) {
            if (match.groupValues[1] == name) return match.groupValues[2].trim('"')
        }
        return null
    }

    private fun rewriteUri(line: String, base: URI, session: Session, route: String): String {
        val uri = attribute(line, "URI") ?: return line
        return line.replace(uri, proxyPath(session, base.resolve(uri).toString(), route))
    }

    private fun proxyPath(session: Session, target: String, route: String): String =
        "/${sessionKey(session.embedId, session.variant, session.audio)}/$route/${URLEncoder.encode(target, "UTF-8")}"

    private fun decode(segment: String?): String? {
        return try {
            URLDecoder.decode(segment ?: return null, "UTF-8")
        } catch (_: Exception) {
            null
        }
    }

    private fun sendBytes(connection: Socket, bytes: ByteArray, contentType: String) {
        try {
            val out: OutputStream = connection.getOutputStream()
            val head = "HTTP/1.1 200 OK\r\n" +
                "Content-Type: $contentType\r\n" +
                "Content-Length: ${bytes.size}\r\n" +
                "Access-Control-Allow-Origin: *\r\n" +
                "Connection: close\r\n\r\n"
            out.write(head.toByteArray(Charsets.ISO_8859_1))
            out.write(bytes)
            out.flush()
        } catch (_: Exception) {
        }
    }

    private fun sendStatus(connection: Socket, code: Int) {
        try {
            val out: OutputStream = connection.getOutputStream()
            out.write("HTTP/1.1 $code Status\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
            out.flush()
        } catch (_: Exception) {
        }
    }
}

package com.laddu100.raghavanime

import android.util.Base64
import com.lagradost.api.Log
import com.lagradost.cloudstream3.app
import kotlinx.coroutines.runBlocking
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.util.concurrent.Executors

// playlists arrive base64 wrapped and xor masked, segments are plain aes
// hls, so only the playlist text needs rewriting on a local port
object FlixPlaylistProxy {

    private const val B64 = Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP
    private const val STREAMS = 100

    private var serverSocket: ServerSocket? = null
    private var serverPort = 0
    private val pool = Executors.newCachedThreadPool()

    private class Session(val masterUrl: String, val embedUrl: String, val xorKey: ByteArray)

    private val sessions = object : LinkedHashMap<String, Session>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Session>?) = size > STREAMS
    }

    @Synchronized
    private fun ensureServer(): Int {
        if (serverPort > 0) return serverPort
        try {
            val socket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
            serverSocket = socket
            serverPort = socket.localPort
            Thread {
                while (true) {
                    try {
                        val conn = socket.accept()
                        pool.execute { handle(conn) }
                    } catch (e: Exception) {
                        Log.d("FlixProxy", "accept failed: ${e.message}")
                        break
                    }
                }
            }.start()
        } catch (e: Exception) {
            Log.d("FlixProxy", "start failed: ${e.message}")
        }
        return serverPort
    }

    fun register(masterUrl: String, embedUrl: String, xorKey: ByteArray): String? {
        val port = ensureServer()
        if (port == 0) return null
        val id = encode(masterUrl, embedUrl, xorKey)
        synchronized(sessions) { sessions[id] = Session(masterUrl, embedUrl, xorKey) }
        return "http://127.0.0.1:$port/$id/master.m3u8"
    }

    private fun encode(masterUrl: String, embedUrl: String, xorKey: ByteArray): String {
        val fields = listOf(masterUrl, embedUrl, Base64.encodeToString(xorKey, B64))
        return Base64.encodeToString(fields.joinToString("\n").toByteArray(Charsets.UTF_8), B64)
    }

    private fun sessionFor(id: String): Session? {
        synchronized(sessions) { sessions[id] }?.let { return it }
        val fields = try {
            String(Base64.decode(id, B64), Charsets.UTF_8).split("\n")
        } catch (_: Exception) {
            return null
        }
        if (fields.size != 3) return null
        val key = try {
            Base64.decode(fields[2], B64)
        } catch (_: Exception) {
            return null
        }
        val session = Session(fields[0], fields[1], key)
        synchronized(sessions) { sessions[id] = session }
        return session
    }

    private fun handle(conn: Socket) {
        try {
            conn.soTimeout = 30000
            val reader = BufferedReader(InputStreamReader(conn.getInputStream()))
            val line = reader.readLine() ?: return
            val path = line.split(" ").getOrNull(1) ?: return
            while (true) {
                val header = reader.readLine() ?: break
                if (header.isEmpty()) break
            }
            val segments = path.substringBefore("?").split("/").filter { it.isNotEmpty() }
            if (segments.size < 2) {
                send(conn, 404, "text/plain", "not found")
                return
            }
            val session = sessionFor(segments[0]) ?: run {
                send(conn, 404, "text/plain", "not found")
                return
            }
            val target = when {
                segments.size == 2 && segments[1] == "master.m3u8" -> session.masterUrl
                segments.size >= 3 && segments[1] == "p" -> decodeUrl(segments.drop(2).joinToString("/"))
                else -> null
            } ?: run {
                send(conn, 404, "text/plain", "not found")
                return
            }
            val body = fetchPlaylist(session, target)
            if (body == null) {
                send(conn, 502, "text/plain", "upstream failed")
                return
            }
            send(conn, 200, "application/vnd.apple.mpegurl", rewrite(session, target, body))
        } catch (e: Exception) {
            Log.d("FlixProxy", "request failed: ${e.message}")
        } finally {
            try {
                conn.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun fetchPlaylist(session: Session, url: String): String? {
        val text = try {
            runBlocking {
                val response = app.get(
                    url,
                    headers = mapOf(
                        "User-Agent" to FlixStream.USER_AGENT,
                        "Referer" to session.embedUrl
                    ),
                    timeout = 20L
                )
                if (response.isSuccessful) response.text else null
            }
        } catch (_: Exception) {
            null
        } ?: return null
        return FlixStream.unwrapPlaylist(text, session.xorKey)
    }

    private fun rewrite(session: Session, baseUrl: String, playlist: String): String {
        val port = serverPort
        val id = encode(session.masterUrl, session.embedUrl, session.xorKey)
        return playlist.lineSequence().joinToString("\n") { raw ->
            val line = raw.trim()
            when {
                line.isEmpty() -> line
                line.startsWith("#") -> rewriteUriAttr(line, baseUrl)
                else -> {
                    val absolute = resolve(baseUrl, line)
                    if (absolute.substringBefore("?").endsWith(".m3u8")) {
                        "http://127.0.0.1:$port/$id/p/${encodeUrl(absolute)}"
                    } else {
                        absolute
                    }
                }
            }
        }
    }

    private fun rewriteUriAttr(line: String, baseUrl: String): String {
        val match = Regex("""URI="([^"]+)"""").find(line) ?: return line
        val absolute = resolve(baseUrl, match.groupValues[1])
        return line.replace(match.value, "URI=\"$absolute\"")
    }

    private fun resolve(baseUrl: String, entry: String): String {
        if (entry.startsWith("http://") || entry.startsWith("https://")) return entry
        return try {
            URI(baseUrl).resolve(entry).toString()
        } catch (_: Exception) {
            entry
        }
    }

    private fun encodeUrl(url: String): String =
        Base64.encodeToString(url.toByteArray(Charsets.UTF_8), B64)

    private fun decodeUrl(text: String): String? = try {
        String(Base64.decode(text, B64), Charsets.UTF_8)
    } catch (_: Exception) {
        null
    }

    private fun send(conn: Socket, code: Int, type: String, body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val head = "HTTP/1.1 $code\r\nContent-Type: $type\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
        val out: OutputStream = conn.getOutputStream()
        out.write(head.toByteArray(Charsets.UTF_8))
        out.write(bytes)
        out.flush()
    }
}

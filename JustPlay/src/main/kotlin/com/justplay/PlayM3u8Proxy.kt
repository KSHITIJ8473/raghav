package com.justplay

import com.lagradost.api.Log
import com.lagradost.cloudstream3.app
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.util.Base64
import java.util.Locale
import java.util.concurrent.Executors
import kotlinx.coroutines.runBlocking

// bigbang masters name their audio renditions but never tag a language, so
// the player shows every track as und; serve the master with LANGUAGE set
// from the rendition name while playlists and segments stay on the cdn
object PlayM3u8Proxy {

    private const val TAG = "JustPlay"
    private const val HLS_TYPE = "application/vnd.apple.mpegurl"

    private var serverSocket: ServerSocket? = null
    private var serverPort = 0
    @Volatile
    private var running = false

    private val pool = Executors.newCachedThreadPool()

    private val playHeaders = mapOf(
        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/159.0.0.0 Safari/537.36",
        "Accept" to "*/*",
        "Accept-Language" to "en-US,en;q=0.7",
        "Referer" to "https://embed.vidrift.net/"
    )

    // sites sharing this proxy pass a tag so identical masters from two
    // sites don't collapse into one link when the player dedupes by url
    @Synchronized
    fun register(masterUrl: String, tag: String? = null): String? {
        val port = ensureRunning()
        if (port == 0) return null
        val middle = if (tag.isNullOrBlank()) encode(masterUrl) else "$tag/${encode(masterUrl)}"
        return "http://127.0.0.1:$port/$middle/master.m3u8"
    }

    @Synchronized
    private fun ensureRunning(): Int {
        if (running && serverPort > 0) return serverPort
        try {
            val socket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
            serverSocket = socket
            serverPort = socket.localPort
            running = true
            Thread {
                while (running) {
                    try {
                        val conn = socket.accept()
                        pool.execute { handleRequest(conn) }
                    } catch (e: Exception) {
                        Log.d(TAG, "accept: ${e.message}")
                    }
                }
            }.start()
        } catch (e: Exception) {
            Log.d(TAG, "server start: ${e.message}")
        }
        return serverPort
    }

    private fun handleRequest(conn: Socket) {
        try {
            conn.soTimeout = 30000
            val reader = BufferedReader(InputStreamReader(conn.getInputStream()))
            val requestLine = reader.readLine() ?: return
            val rawPath = requestLine.split(" ").getOrNull(1) ?: return
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
            }
            val segments = rawPath.substringBefore("?").split("/").filter { it.isNotEmpty() }
            val masterAt = segments.indexOf("master.m3u8")
            val playlistAt = segments.indexOf("p")
            when {
                masterAt >= 1 && masterAt == segments.lastIndex -> {
                    val master = decode(segments[masterAt - 1]) ?: return send404(conn)
                    val body = fetch(master) ?: return send404(conn)
                    val prefix = segments.subList(0, masterAt).joinToString("/")
                    val rewritten = rewriteMaster(body, master) {
                        "/$prefix/p/${encode(it)}"
                    }
                    sendBytes(conn, rewritten.toByteArray(Charsets.UTF_8))
                }
                playlistAt >= 1 && playlistAt == segments.lastIndex - 1 -> {
                    val target = decode(segments.last()) ?: return send404(conn)
                    val body = fetch(target) ?: return send404(conn)
                    sendBytes(conn, rewriteMedia(body, target).toByteArray(Charsets.UTF_8))
                }
                else -> send404(conn)
            }
        } catch (e: Exception) {
            Log.d(TAG, "request: ${e.message}")
        } finally {
            try {
                conn.close()
            } catch (e: Exception) {
                Log.d(TAG, "close: ${e.message}")
            }
        }
    }

    private fun fetch(url: String): String? {
        return try {
            val response = runBlocking {
                app.get(url, headers = playHeaders, timeout = 20L)
            }
            if (response.code == 200) response.text else null
        } catch (e: Exception) {
            Log.d(TAG, "fetch: ${e.message}")
            null
        }
    }

    fun rewriteMaster(body: String, masterUrl: String, proxied: (String) -> String): String {
        val base = URI(masterUrl.substringBefore("?"))
        val out = StringBuilder()
        for (raw in body.split("\n")) {
            val line = raw.trim()
            if (line.isEmpty()) continue
            when {
                line.startsWith("#EXT-X-MEDIA:") -> {
                    var tagged = line
                    if (tagged.contains("TYPE=AUDIO") && !tagged.contains("LANGUAGE=")) {
                        languageCodeFor(
                            nameAttr.find(tagged)?.groupValues?.get(1),
                            uriAttr.find(tagged)?.groupValues?.get(1)
                        )?.let { code -> tagged = insertLanguage(tagged, code) }
                    }
                    out.append(rewriteUriAttr(tagged, base, proxied)).append('\n')
                }
                line.startsWith("#EXT-X-KEY") || line.startsWith("#EXT-X-MAP") ||
                    line.startsWith("#EXT-X-SESSION-KEY") ||
                    line.startsWith("#EXT-X-I-FRAME-STREAM-INF") -> {
                    out.append(rewriteUriAttr(line, base, proxied)).append('\n')
                }
                line.startsWith("#") -> out.append(line).append('\n')
                else -> {
                    val abs = resolveUri(base, line)
                    out.append(abs?.let(proxied) ?: line).append('\n')
                }
            }
        }
        return out.toString()
    }

    fun rewriteMedia(body: String, playlistUrl: String): String {
        val base = URI(playlistUrl.substringBefore("?"))
        val out = StringBuilder()
        for (raw in body.split("\n")) {
            val line = raw.trim()
            if (line.isEmpty()) continue
            when {
                line.startsWith("#EXT-X-MAP") || line.startsWith("#EXT-X-KEY") ||
                    line.startsWith("#EXT-X-MEDIA") || line.startsWith("#EXT-X-SESSION-KEY") -> {
                    out.append(rewriteUriAttr(line, base) { it }).append('\n')
                }
                line.startsWith("#") -> out.append(line).append('\n')
                else -> out.append(resolveUri(base, line) ?: line).append('\n')
            }
        }
        return out.toString()
    }

    private val uriAttr = Regex("""URI="([^"]+)"""")
    private val nameAttr = Regex("""NAME="([^"]+)"""")
    private val audioStem = Regex("""audio_([a-z]+)""")

    private fun insertLanguage(line: String, code: String): String {
        val name = nameAttr.find(line)
        if (name != null) {
            return line.substring(0, name.range.last + 1) + ",LANGUAGE=\"$code\"" +
                line.substring(name.range.last + 1)
        }
        val uri = uriAttr.find(line)
        if (uri != null) {
            return line.substring(0, uri.range.first) + "LANGUAGE=\"$code\"," +
                line.substring(uri.range.first)
        }
        return "$line,LANGUAGE=\"$code\""
    }

    private fun rewriteUriAttr(
        line: String,
        base: URI,
        proxied: (String) -> String
    ): String {
        val match = uriAttr.find(line) ?: return line
        val abs = resolveUri(base, match.groupValues[1]) ?: return line
        return line.replaceRange(match.range, """URI="${proxied(abs)}"""")
    }

    private fun resolveUri(base: URI, ref: String): String? {
        return try {
            base.resolve(ref).toString()
        } catch (_: Exception) {
            null
        }
    }

    fun languageCodeFor(name: String?, uri: String?): String? {
        val word = name?.trim()?.lowercase()?.substringBefore("(")?.trim()
            ?.replace(Regex("""\d+$"""), "")?.trim()
        codeForWord(word)?.let { return it }
        if (word != null && Regex("""^[a-z]{2,3}$""").matches(word)) {
            codeWords[word]?.let { return it }
            val tag = Locale.forLanguageTag(word).language
            if (tag.isNotBlank() && tag.all { it.isLetter() }) return tag
        }
        val stem = uri?.lowercase()?.substringAfterLast('/')?.let { audioStem.find(it)?.groupValues?.get(1) }
        return when (stem) {
            "mandaringuoyu" -> "zh"
            "filipinotagalog" -> "fil"
            else -> codeForWord(stem)
        }
    }

    private fun codeForWord(word: String?): String? {
        if (word.isNullOrBlank()) return null
        return words[word] ?: codeWords[word]
    }

    private val words = mapOf(
        "english" to "en", "hindi" to "hi", "spanish" to "es", "portuguese" to "pt",
        "french" to "fr", "german" to "de", "italian" to "it", "japanese" to "ja",
        "korean" to "ko", "arabic" to "ar", "russian" to "ru", "turkish" to "tr",
        "polish" to "pl", "dutch" to "nl", "indonesian" to "id", "tamil" to "ta",
        "telugu" to "te", "thai" to "th", "vietnamese" to "vi", "bengali" to "bn",
        "mandarin" to "zh", "chinese" to "zh", "czech" to "cs", "greek" to "el",
        "filipino" to "fil", "tagalog" to "fil", "gujarati" to "gu", "hungarian" to "hu",
        "malayalam" to "ml", "marathi" to "mr", "malay" to "ms", "punjabi" to "pa",
        "romanian" to "ro", "ukrainian" to "uk", "urdu" to "ur", "persian" to "fa",
        "hebrew" to "he", "norwegian" to "nb", "swedish" to "sv", "danish" to "da",
        "finnish" to "fi", "kannada" to "kn", "sinhala" to "si", "nepali" to "ne",
        "khmer" to "km", "burmese" to "my", "georgian" to "ka", "armenian" to "hy",
        "azerbaijani" to "az", "kazakh" to "kk", "uzbek" to "uz", "serbian" to "sr",
        "croatian" to "hr", "bulgarian" to "bg", "slovak" to "sk", "slovenian" to "sl",
        "lithuanian" to "lt", "latvian" to "lv", "estonian" to "et", "icelandic" to "is",
        "irish" to "ga", "welsh" to "cy", "catalan" to "ca", "basque" to "eu",
        "galician" to "gl"
    )

    private val codeWords = mapOf(
        "eng" to "en", "hin" to "hi", "spa" to "es", "por" to "pt", "fre" to "fr",
        "fra" to "fr", "ger" to "de", "deu" to "de", "ita" to "it", "rus" to "ru",
        "jpn" to "ja", "kor" to "ko", "chi" to "zh", "zho" to "zh", "ara" to "ar",
        "tur" to "tr", "pol" to "pl", "dut" to "nl", "nld" to "nl", "ind" to "id",
        "tam" to "ta", "tel" to "te", "tha" to "th", "vie" to "vi", "ben" to "bn",
        "ces" to "cs", "cze" to "cs", "ell" to "el", "gre" to "el", "guj" to "gu",
        "hun" to "hu", "mal" to "ml", "mar" to "mr", "msa" to "ms", "may" to "ms",
        "pan" to "pa", "ron" to "ro", "rum" to "ro", "ukr" to "uk", "fas" to "fa",
        "per" to "fa", "srp" to "sr", "urd" to "ur", "fil" to "fil", "nob" to "nb",
        "nor" to "no", "swe" to "sv", "dan" to "da", "fin" to "fi", "heb" to "he",
        "kan" to "kn", "sin" to "si", "nep" to "ne", "kat" to "ka", "hye" to "hy",
        "aze" to "az", "kaz" to "kk", "uzb" to "uz", "hrv" to "hr", "bul" to "bg",
        "slk" to "sk", "slv" to "sl", "lit" to "lt", "lav" to "lv", "est" to "et",
        "isl" to "is", "gle" to "ga", "cym" to "cy", "cat" to "ca", "eus" to "eu",
        "glg" to "gl"
    )

    private fun encode(text: String): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(text.toByteArray(Charsets.UTF_8))

    private fun decode(text: String): String? {
        return try {
            var padded = text
            while (padded.length % 4 != 0) padded += "="
            String(Base64.getUrlDecoder().decode(padded), Charsets.UTF_8)
        } catch (_: Exception) {
            null
        }
    }

    private fun sendBytes(conn: Socket, bytes: ByteArray) {
        try {
            val out: OutputStream = conn.getOutputStream()
            val head = "HTTP/1.1 200 OK\r\n" +
                "Content-Type: $HLS_TYPE\r\n" +
                "Content-Length: ${bytes.size}\r\n" +
                "Access-Control-Allow-Origin: *\r\n" +
                "Connection: close\r\n\r\n"
            out.write(head.toByteArray(Charsets.ISO_8859_1))
            out.write(bytes)
            out.flush()
        } catch (e: Exception) {
            Log.d(TAG, "send: ${e.message}")
        }
    }

    private fun send404(conn: Socket) {
        try {
            val out: OutputStream = conn.getOutputStream()
            out.write(
                "HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                    .toByteArray(Charsets.ISO_8859_1)
            )
            out.flush()
        } catch (e: Exception) {
            Log.d(TAG, "send404: ${e.message}")
        }
    }
}

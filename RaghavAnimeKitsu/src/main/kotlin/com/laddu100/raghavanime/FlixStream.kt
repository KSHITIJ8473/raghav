package com.laddu100.raghavanime

import com.fasterxml.jackson.databind.ObjectMapper
import com.lagradost.api.Log
import com.lagradost.cloudstream3.app
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody

object FlixStream {

    const val BASE = "https://flixcloud.cc"
    const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

    private val mapper = ObjectMapper()

    // master url -> playlist xor key, filled by resolve() and read back by
    // getVideoInterceptor when the player asks for this link
    private val playlistKeys = ConcurrentHashMap<String, ByteArray>()

    fun interceptorFor(url: String): Interceptor? {
        val key = playlistKeys[url] ?: return null
        return Interceptor { chain ->
            val request = chain.request()
            val response = chain.proceed(request)
            if (!request.url.toString().contains(".m3u8")) {
                return@Interceptor response
            }
            val body = response.body ?: return@Interceptor response
            var consumed: ByteArray? = null
            val text = try {
                body.source().peek().readString(Charsets.UTF_8).trim()
            } catch (_: Exception) {
                val bytes = body.bytes()
                consumed = bytes
                bytes.toString(Charsets.UTF_8).trim()
            }
            if (text.startsWith("#EXTM3U")) {
                val taken = consumed
                return@Interceptor if (taken == null) response else response.newBuilder()
                    .body(taken.toResponseBody(body.contentType()))
                    .build()
            }
            val plain = unwrapPlaylist(text, key) ?: run {
                val taken = consumed
                return@Interceptor if (taken == null) response else response.newBuilder()
                    .body(taken.toResponseBody(body.contentType()))
                    .build()
            }
            response.newBuilder()
                .body(plain.toByteArray(Charsets.UTF_8).toResponseBody("application/vnd.apple.mpegurl".toMediaType()))
                .removeHeader("Content-Encoding")
                .removeHeader("Content-Length")
                .build()
        }
    }

    class Subtitle(val url: String, val language: String)

    class Resolved(
        val masterUrl: String,
        val xorKey: ByteArray,
        val subtitles: List<Subtitle>,
        val quality: Int?,
        val embedUrl: String
    )

    private class Fields(
        val keyField: String,
        val ivField: String,
        val containerName: String,
        val arrayName: String,
        val objectName: String,
        val tokenField: String,
        val keyFrag2Field: String
    )

    private fun shaHex(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun fieldNames(seed: String): Fields {
        var e = seed
        repeat(3) { e = shaHex(e + it) }
        var r = e
        repeat(3) { r = shaHex(r + it) }
        return Fields(
            "kf_${e.substring(8, 16)}",
            "ivf_${e.substring(16, 24)}",
            "cd_${e.substring(24, 32)}",
            "ad_${e.substring(32, 40)}",
            "od_${e.substring(40, 48)}",
            "${e.substring(48, 64)}_${e.substring(56, 64)}",
            "${r.substring(0, 16)}_${r.substring(16, 24)}"
        )
    }

    @Suppress("UNCHECKED_CAST")
    fun parseEmbedData(html: String): Map<String, Any?>? {
        val start = html.indexOf("data:{")
        if (start < 0) return null
        var depth = 0
        var inString = false
        var escaped = false
        var end = -1
        var i = start + 5
        while (i < html.length) {
            val ch = html[i]
            if (inString) {
                if (escaped) escaped = false
                else if (ch == '\\') escaped = true
                else if (ch == '"') inString = false
            } else when (ch) {
                '"' -> inString = true
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) {
                        end = i
                        break
                    }
                }
            }
            i++
        }
        if (end < 0) return null
        val raw = html.substring(start + 5, end + 1)
        return try {
            mapper.readValue(quoteKeys(raw), Map::class.java) as Map<String, Any?>
        } catch (e: Exception) {
            Log.d("FlixStream", "embed data parse failed: ${e.javaClass.simpleName}")
            null
        }
    }

    private fun quoteKeys(raw: String): String {
        val out = StringBuilder(raw.length + 64)
        var i = 0
        var inString = false
        var escaped = false
        while (i < raw.length) {
            val ch = raw[i]
            if (inString) {
                out.append(ch)
                if (escaped) escaped = false
                else if (ch == '\\') escaped = true
                else if (ch == '"') inString = false
                i++
                continue
            }
            if (ch == '"') {
                inString = true
                out.append(ch)
                i++
                continue
            }
            if (ch == '{' || ch == ',') {
                out.append(ch)
                i++
                while (i < raw.length && raw[i] == ' ') i++
                val keyStart = i
                while (i < raw.length && (raw[i].isLetterOrDigit() || raw[i] == '_' || raw[i] == '$')) i++
                if (i > keyStart) {
                    var j = i
                    while (j < raw.length && raw[j] == ' ') j++
                    if (j < raw.length && raw[j] == ':') {
                        out.append('"').append(raw, keyStart, i).append('"')
                        continue
                    }
                }
                out.append(raw, keyStart, i)
                continue
            }
            out.append(ch)
            i++
        }
        return out.toString()
    }

    private fun pbkdf2(password: ByteArray, salt: ByteArray, iterations: Int, length: Int): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(password, "HmacSHA256"))
        val out = ByteArray(length)
        var block = 1
        var offset = 0
        while (offset < length) {
            mac.update(salt)
            mac.update(byteArrayOf(0, 0, 0, block.toByte()))
            var u = mac.doFinal()
            val t = u.copyOf()
            repeat(iterations - 1) {
                u = mac.doFinal(u)
                for (k in t.indices) t[k] = (t[k].toInt() xor u[k].toInt()).toByte()
            }
            val take = minOf(t.size, length - offset)
            System.arraycopy(t, 0, out, offset, take)
            offset += take
            block++
        }
        return out
    }

    private fun b64(text: String): ByteArray =
        android.util.Base64.decode(text, android.util.Base64.DEFAULT)

    fun decryptMasterUrl(data: Map<String, Any?>, tokenResponse: Map<String, Any?>): String? {
        val seed = data["obfuscation_seed"] as? String ?: return null
        val fields = fieldNames(seed)
        val cryptoData = data["obfuscated_crypto_data"] as? Map<*, *> ?: return null
        val container = cryptoData[fields.containerName] as? Map<*, *> ?: return null
        val list = container[fields.arrayName] as? List<*> ?: return null
        val obj = (list.getOrNull(0) as? Map<*, *>)?.get(fields.objectName) as? Map<*, *> ?: return null
        val frag1 = obj[fields.keyField] as? String ?: return null
        val iv = obj[fields.ivField] as? String ?: return null
        val token = data[fields.tokenField] as? String ?: return null
        val frag2 = data[fields.keyFrag2Field] as? String ?: return null
        val vid = tokenResponse[shaHex(token + "vid").substring(0, 10)] as? String ?: return null
        val keyFrag = tokenResponse[shaHex(token + "key").substring(0, 10)] as? String ?: return null
        val wasmText = data["w_payload"] as? String ?: return null
        val wasm = try {
            b64(wasmText)
        } catch (_: Exception) {
            return null
        }
        val mixed = FlixWasm.mix(
            wasm,
            seed.substring(0, 8).toUIntOrNull(16)?.toInt() ?: return null,
            try {
                b64(frag1)
            } catch (_: Exception) {
                return null
            },
            try {
                b64(frag2)
            } catch (_: Exception) {
                return null
            },
            try {
                b64(keyFrag)
            } catch (_: Exception) {
                return null
            }
        ) ?: return null
        val derived = pbkdf2(mixed, seed.toByteArray(Charsets.UTF_8), 1000, 32)
        for (k in derived.indices) {
            derived[k] = (derived[k].toInt() xor seed[k % seed.length].code).toByte()
        }
        val aesKey = MessageDigest.getInstance("SHA-256").digest(derived)
        return try {
            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(aesKey, "AES"), IvParameterSpec(b64(iv)))
            String(cipher.doFinal(b64(vid)), Charsets.UTF_8)
        } catch (e: Exception) {
            Log.d("FlixStream", "master decrypt failed: ${e.javaClass.simpleName}")
            null
        }
    }

    fun unwrapPlaylist(body: String, xorKey: ByteArray): String? {
        val text = body.trim()
        if (text.startsWith("#EXTM3U")) return text
        val raw = try {
            b64(text)
        } catch (e: Exception) {
            Log.d("FlixStream", "playlist decode failed: ${e.javaClass.simpleName}")
            return null
        }
        val out = ByteArray(raw.size)
        for (i in raw.indices) {
            out[i] = (raw[i].toInt() xor xorKey[i % xorKey.size].toInt()).toByte()
        }
        val plain = String(out, Charsets.UTF_8)
        return plain.takeIf { it.startsWith("#EXTM3U") }
    }

    fun masterQuality(master: String): Int? {
        val res = Regex("""RESOLUTION=\d+x(\d+)""").find(master) ?: return null
        val height = res.groupValues[1].toIntOrNull() ?: return null
        return when {
            height >= 2160 -> 2160
            height >= 1080 -> 1080
            height >= 720 -> 720
            height >= 480 -> 480
            else -> 360
        }
    }

    @Suppress("UNCHECKED_CAST")
    suspend fun resolve(embedId: String, variant: Int, referer: String): Resolved? {
        val embedUrl = "$BASE/e/$embedId?v=$variant"
        val headers = mapOf(
            "User-Agent" to USER_AGENT,
            "Accept" to "*/*",
            "Referer" to referer
        )
        val html = try {
            val response = app.get(embedUrl, headers = headers, timeout = 15L)
            if (response.isSuccessful) response.text else null
        } catch (e: Exception) {
            Log.d("FlixStream", "embed failed: ${e.javaClass.simpleName}")
            null
        } ?: return null
        val data = parseEmbedData(html) ?: return null
        val fields = fieldNames(data["obfuscation_seed"] as? String ?: return null)
        val token = data[fields.tokenField] as? String ?: return null
        val tokenResponse = try {
            val response = app.get(
                "$BASE/api/m3u8/$token",
                headers = headers + mapOf("Referer" to embedUrl),
                timeout = 15L
            )
            if (!response.isSuccessful) null
            else mapper.readValue(response.text, Map::class.java) as? Map<String, Any?>
        } catch (e: Exception) {
            Log.d("FlixStream", "token failed: ${e.javaClass.simpleName}")
            null
        } ?: return null
        val masterUrl = decryptMasterUrl(data, tokenResponse)?.takeIf { it.startsWith("http") }
            ?: return null
        val wasm = try {
            b64(data["w_payload"] as? String ?: return null)
        } catch (_: Exception) {
            return null
        }
        val xorKey = FlixWasm.xorKey(wasm) ?: return null
        val masterBody = try {
            val response = app.get(
                masterUrl,
                headers = mapOf("User-Agent" to USER_AGENT, "Referer" to "$BASE/")
            )
            if (response.isSuccessful) response.text else null
        } catch (e: Exception) {
            Log.d("FlixStream", "master fetch failed: ${e.javaClass.simpleName}")
            null
        }
        val master = masterBody?.let { unwrapPlaylist(it, xorKey) } ?: return null
        if (playlistKeys.size > 200) playlistKeys.clear()
        playlistKeys[masterUrl] = xorKey
        val subtitles = (data["subtitles"] as? List<*>)?.mapNotNull { item ->
            val map = item as? Map<*, *> ?: return@mapNotNull null
            val url = map["url"] as? String ?: return@mapNotNull null
            val language = map["language"] as? String ?: "English"
            Subtitle(url, language)
        } ?: emptyList()
        return Resolved(masterUrl, xorKey, subtitles, masterQuality(master), embedUrl)
    }
}

package com.laddu100.raghavanime

import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import kotlinx.coroutines.delay
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

object FlixCloud {

    const val BASE = "https://flixcloud.cc"
    const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

    val HEADERS: Map<String, String> = mapOf(
        "User-Agent" to USER_AGENT,
        "Referer" to "$BASE/",
        "Origin" to BASE,
        "Accept" to "*/*"
    )

    private val segmentMask = byteArrayOf(
        157.toByte(), 42, 241.toByte(), 71, 179.toByte(), 142.toByte(), 92, 112,
        166.toByte(), 25, 228.toByte(), 59, 216.toByte(), 98, 15, 197.toByte()
    )

    class Subtitle(val url: String, val language: String, val format: String, val isDefault: Boolean)

    class Embed(val id: String, val variant: Int, private val data: Map<String, Any?>) {

        val seed: String = data["obfuscation_seed"] as? String ?: ""

        val title: String? get() = data["video_title"] as? String

        val audioType: String? get() = data["audio_type"] as? String

        val subtitles: List<Subtitle>
            get() = (data["subtitles"] as? List<*>)?.mapNotNull { item ->
                val map = item as? Map<*, *> ?: return@mapNotNull null
                val url = map["url"] as? String ?: return@mapNotNull null
                Subtitle(url, map["language"] as? String ?: "", map["format"] as? String ?: "", map["default"] == true)
            } ?: emptyList()

        val quality: Int?
            get() = Regex("""(\d{3,4})p""").find(title ?: "")?.groupValues?.get(1)?.toIntOrNull()

        private val fieldNames: Map<String, String>? by lazy {
            if (seed.isBlank()) return@lazy null
            var e = seed
            for (i in 0 until 3) e = sha256Hex(e + i)
            var r = e
            for (i in 0 until 3) r = sha256Hex(r + i)
            mapOf(
                "key" to "kf_${e.substring(8, 16)}",
                "iv" to "ivf_${e.substring(16, 24)}",
                "container" to "cd_${e.substring(24, 32)}",
                "array" to "ad_${e.substring(32, 40)}",
                "object" to "od_${e.substring(40, 48)}",
                "token" to "${e.substring(48, 64)}_${e.substring(56, 64)}",
                "frag2" to "${r.substring(0, 16)}_${r.substring(16, 24)}"
            )
        }

        private fun cryptoObject(): Map<*, *>? {
            val names = fieldNames ?: return null
            val container = (data["obfuscated_crypto_data"] as? Map<*, *>)?.get(names["container"]) as? Map<*, *>?
                ?: return null
            val array = container[names["array"]] as? List<*> ?: return null
            val entry = array.firstOrNull() as? Map<*, *> ?: return null
            return entry[names["object"]] as? Map<*, *>
        }

        private fun base64Field(name: String): ByteArray? {
            val value = cryptoObject()?.get(fieldNames?.get(name)) as? String ?: return null
            return try {
                android.util.Base64.decode(value, android.util.Base64.DEFAULT)
            } catch (_: Exception) {
                null
            }
        }

        val token: String? get() = fieldNames?.get("token")?.let { data[it] as? String }

        val frag1: ByteArray? get() = base64Field("key")

        val iv: ByteArray? get() = base64Field("iv")

        val frag2: ByteArray?
            get() {
                val value = data[fieldNames?.get("frag2") ?: return null] as? String ?: return null
                return try {
                    android.util.Base64.decode(value, android.util.Base64.DEFAULT)
                } catch (_: Exception) {
                    null
                }
            }

        val playlistKey: ByteArray?
            get() {
                val payload = data["w_payload"] as? String ?: return null
                return try {
                    val wasm = FlixWasm(android.util.Base64.decode(payload, android.util.Base64.DEFAULT))
                    val pointer = wasm.call("_c")?.toInt() ?: return null
                    wasm.read(pointer, 32)
                } catch (_: Exception) {
                    null
                }
            }

        fun deriveKeyMaterial(frag3: ByteArray): ByteArray? {
            val f1 = frag1 ?: return null
            val f2 = frag2 ?: return null
            val payload = data["w_payload"] as? String ?: return null
            return try {
                val wasm = FlixWasm(android.util.Base64.decode(payload, android.util.Base64.DEFAULT))
                wasm.write(1000, f1)
                wasm.write(1032, f2)
                wasm.write(1064, frag3)
                val seedValue = seed.substring(0, 8).toLong(16)
                wasm.call("_s", seedValue)
                wasm.call("_r", 1000L, 1032L, 1064L, 1096L, 32L) ?: return null
                wasm.read(1096, 32)
            } catch (_: Exception) {
                null
            }
        }
    }

    class Stream(val masterUrl: String, val playlistKey: ByteArray)

    suspend fun embed(id: String, variant: Int): Embed? {
        val response = try {
            app.get("$BASE/e/$id?v=$variant", headers = HEADERS)
        } catch (_: Exception) {
            return null
        }
        if (!response.isSuccessful) return null
        return parseEmbed(id, variant, response.text)
    }

    internal fun parseEmbed(id: String, variant: Int, html: String): Embed? {
        val start = html.indexOf("data:{")
        val end = html.indexOf("},uses:{", start)
        if (start < 0 || end < 0) return null
        val parsed = JsLiteral(html.substring(start + 5, end + 1)).parse() as? Map<*, *> ?: return null
        val data = parsed.entries.associate { it.key.toString() to it.value }
        if ((data["obfuscation_seed"] as? String).isNullOrBlank()) return null
        return Embed(id, variant, data)
    }

    suspend fun resolve(id: String, variant: Int): Stream? {
        var backoff = 2500L
        repeat(7) {
            val page = embed(id, variant) ?: return null
            val token = page.token ?: return null
            val response = try {
                app.get("$BASE/api/m3u8/$token", headers = HEADERS)
            } catch (_: Exception) {
                null
            }
            if (response != null && response.isSuccessful) {
                val stream = openStream(page, token, response.text) ?: return null
                return stream
            }
            val code = response?.code ?: 0
            if (code != 410 && code != 429 && code != 0) return null
            delay(backoff)
            backoff = minOf(backoff + 2500L, 10000L)
        }
        return null
    }

    internal suspend fun openStream(page: Embed, token: String, body: String): Stream? {
        val fields = try {
            parseJson<Map<String, Any?>>(body)
        } catch (_: Exception) {
            return null
        }
        val encryptedUrl = fields[sha256Hex(token + "vid").substring(0, 10)] as? String ?: return null
        val frag3Value = fields[sha256Hex(token + "key").substring(0, 10)] as? String ?: return null
        val iv = page.iv ?: return null
        val frag3 = try {
            android.util.Base64.decode(frag3Value, android.util.Base64.DEFAULT)
        } catch (_: Exception) {
            return null
        }
        val material = page.deriveKeyMaterial(frag3) ?: return null
        val seed = page.seed.toByteArray(Charsets.UTF_8)
        val derived = pbkdf2(material, seed, 1000, 32)
        for (i in derived.indices) derived[i] = (derived[i].toInt() xor page.seed.codePointAt(i % page.seed.length)).toByte()
        val key = sha256(derived)
        val url = try {
            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
            String(cipher.doFinal(android.util.Base64.decode(encryptedUrl, android.util.Base64.DEFAULT)), Charsets.UTF_8)
        } catch (_: Exception) {
            return null
        }
        if (!url.startsWith("https://")) return null
        return Stream(url, page.playlistKey ?: return null)
    }

    fun decryptPlaylist(text: String, key: ByteArray): String? {
        val trimmed = text.trim()
        if (trimmed.startsWith("#EXTM3U")) return trimmed
        if (trimmed.length % 4 != 0) return null
        val blob = try {
            android.util.Base64.decode(trimmed, android.util.Base64.DEFAULT)
        } catch (_: Exception) {
            return null
        }
        if (blob.size <= key.size) return null
        val plain = ByteArray(blob.size)
        for (i in blob.indices) plain[i] = (blob[i].toInt() xor key[i % key.size].toInt()).toByte()
        val text = String(plain, Charsets.UTF_8)
        return text.takeIf { it.startsWith("#EXTM3U") }
    }

    fun unwrapSegment(data: ByteArray): ByteArray {
        var offset = -1
        var masked = true
        if (data.size >= 12 && data[0] == 'R'.code.toByte() && data[1] == 'I'.code.toByte() &&
            data[2] == 'F'.code.toByte() && data[3] == 'F'.code.toByte() &&
            data[8] == 'W'.code.toByte() && data[9] == 'E'.code.toByte() &&
            data[10] == 'B'.code.toByte() && data[11] == 'P'.code.toByte()
        ) {
            offset = 12
            if (data.size > 12 && data[12] == 0x47.toByte()) masked = false
        } else if (data.size >= 8 && data[0] == 0x89.toByte() && data[1] == 'P'.code.toByte() &&
            data[2] == 'N'.code.toByte() && data[3] == 'G'.code.toByte() &&
            data[4] == 0x0D.toByte() && data[5] == 0x0A.toByte() &&
            data[6] == 0x1A.toByte() && data[7] == 0x0A.toByte()
        ) {
            offset = 8
            if (data.size > 8 && data[8] == 0x47.toByte()) masked = false
        }
        if (offset < 0) return data
        val body = data.copyOfRange(offset, data.size)
        if (!masked) return body
        for (i in body.indices) body[i] = (body[i].toInt() xor segmentMask[i and 15].toInt()).toByte()
        return body
    }

    fun decryptSegment(data: ByteArray, key: ByteArray, iv: ByteArray): ByteArray? {
        return try {
            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
            cipher.doFinal(data)
        } catch (_: Exception) {
            null
        }
    }

    fun sequenceIv(sequence: Long): ByteArray {
        val iv = ByteArray(16)
        for (i in 0 until 8) iv[15 - i] = ((sequence ushr (8 * i)) and 0xFF).toByte()
        return iv
    }

    fun sha256(input: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(input)

    private fun sha256Hex(input: String): String =
        sha256(input.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    private fun pbkdf2(password: ByteArray, salt: ByteArray, iterations: Int, length: Int): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(password, "HmacSHA256"))
        val out = ByteArrayOutputStream()
        var block = 1
        while (out.size() < length) {
            mac.reset()
            mac.update(salt)
            mac.update(byteArrayOf((block ushr 24).toByte(), (block ushr 16).toByte(), (block ushr 8).toByte(), block.toByte()))
            var u = mac.doFinal()
            val t = u.copyOf()
            for (round in 2..iterations) {
                u = mac.doFinal(u)
                for (k in t.indices) t[k] = (t[k].toInt() xor u[k].toInt()).toByte()
            }
            out.write(t)
            block++
        }
        return out.toByteArray().copyOf(length)
    }

    private class JsLiteral(private val text: String) {
        private var pos = 0

        fun parse(): Any? = value()

        private fun value(): Any? {
            skip()
            return when (text[pos]) {
                '{' -> obj()
                '[' -> array()
                '"' -> string()
                't' -> literal("true", true)
                'f' -> literal("false", false)
                'n' -> literal("null", null)
                else -> number()
            }
        }

        private fun literal(word: String, result: Boolean?): Any? {
            pos += word.length
            return result
        }

        private fun obj(): Map<String, Any?> {
            val map = LinkedHashMap<String, Any?>()
            pos++
            skip()
            while (text[pos] != '}') {
                val key = if (text[pos] == '"') string() else identifier()
                skip()
                pos++
                map[key] = value()
                skip()
                if (text[pos] == ',') {
                    pos++
                    skip()
                }
            }
            pos++
            return map
        }

        private fun array(): List<Any?> {
            val list = ArrayList<Any?>()
            pos++
            skip()
            while (text[pos] != ']') {
                list.add(value())
                skip()
                if (text[pos] == ',') {
                    pos++
                    skip()
                }
            }
            pos++
            return list
        }

        private fun identifier(): String {
            val start = pos
            while (text[pos].isLetterOrDigit() || text[pos] == '_' || text[pos] == '$') pos++
            return text.substring(start, pos)
        }

        private fun string(): String {
            pos++
            val out = StringBuilder()
            while (text[pos] != '"') {
                val c = text[pos++]
                if (c != '\\') {
                    out.append(c)
                    continue
                }
                when (val e = text[pos++]) {
                    'n' -> out.append('\n')
                    't' -> out.append('\t')
                    'r' -> out.append('\r')
                    'b' -> out.append('\b')
                    'f' -> out.append('\u000C')
                    '/' -> out.append('/')
                    '\\' -> out.append('\\')
                    '"' -> out.append('"')
                    'u' -> {
                        if (text[pos] == '{') {
                            val end = text.indexOf('}', pos)
                            out.append(text.substring(pos + 1, end).toInt(16).toChar())
                            pos = end + 1
                        } else {
                            out.append(text.substring(pos, pos + 4).toInt(16).toChar())
                            pos += 4
                        }
                    }
                    else -> out.append(e)
                }
            }
            pos++
            return out.toString()
        }

        private fun number(): Any {
            val start = pos
            if (text[pos] == '-') pos++
            while (text[pos].isDigit() || text[pos] == '.' || text[pos] == 'e' || text[pos] == 'E' || text[pos] == '+' || text[pos] == '-') pos++
            val raw = text.substring(start, pos)
            return raw.toLongOrNull() ?: raw.toDouble()
        }

        private fun skip() {
            while (pos < text.length && text[pos].isWhitespace()) pos++
        }
    }
}

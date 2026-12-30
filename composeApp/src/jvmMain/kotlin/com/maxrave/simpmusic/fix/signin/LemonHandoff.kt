/*
 * SimpMusic Fix - a personal build of SimpMusic (GPL-3.0).
 *
 * SMLH1, the "Sign in with Lemon" handoff (SimpMusic receives, Lemon sends). Pure JDK crypto plus
 * kotlinx.serialization's JSON tree, so CI can compile this file alone and check it against the
 * test vectors both apps share (docs/lemon-handoff-vectors.json, fix/ci/LemonHandoffCheck.kt).
 * The full protocol and threat model: docs/lemon-handoff.md. Lemon's side: src/simpsign.rs in
 * MoHasan7/lemon, same vectors.
 *
 *  code     20 random bytes, shown as 32 base32 letters in groups of 4 (ABCD-EFGH-...); pairing
 *           string for copy/paste "SMLH1:<port>:<code>".
 *  keys     HKDF-SHA256(salt "SMLH1 SimpMusic<-Lemon handoff", ikm code, info
 *           "SMLH1 keys|127.0.0.1:<port>", 64 bytes) = AES-256-GCM key || HMAC-SHA256 key.
 *  hello    GET /smlh1/hello?n=<b64url 16 random bytes> → {"v":1,"proof":HMAC(mac,"SMLH1 hello|"+n)}
 *  handoff  POST /smlh1/handoff {"v":1,"n":<b64url 12-byte nonce>,"ct":<b64url AES-GCM(ct||tag)>},
 *           AAD "SMLH1 handoff|127.0.0.1:<port>" → {"ok":true,"ack":HMAC(mac,"SMLH1 ack|"+n)}
 *  payload  {"v":1,"from":"Lemon","ts":<unix s>,"cookies":[{name,value,domain,path,secure,httpOnly,expires}]}
 */

package com.maxrave.simpmusic.fix.signin

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

data class HandoffCookie(
    val name: String,
    val value: String,
    val domain: String,
    val path: String,
    val secure: Boolean,
    val httpOnly: Boolean,
    /** Unix seconds; -1 = session cookie. */
    val expires: Long,
)

class HandoffException(
    message: String,
) : Exception(message)

object LemonHandoff {
    const val PROTOCOL = "SMLH1"
    const val CODE_BYTES = 20
    const val HELLO_PATH = "/smlh1/hello"
    const val HANDOFF_PATH = "/smlh1/handoff"

    /** A payload older or newer than this (Lemon's clock vs ours) is refused. */
    const val MAX_SKEW_S = 300L

    /** Largest request body read (a full Google + YouTube cookie jar is ~10 KB). */
    const val MAX_BODY = 512 * 1024

    private const val ALPH = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"
    private val SALT = "SMLH1 SimpMusic<-Lemon handoff".toByteArray()
    private val rng = SecureRandom()
    private val json = Json { ignoreUnknownKeys = true }

    class Keys(
        val aes: ByteArray,
        val mac: ByteArray,
    )

    fun newCode(): ByteArray = ByteArray(CODE_BYTES).also { rng.nextBytes(it) }

    fun randomBytes(n: Int): ByteArray = ByteArray(n).also { rng.nextBytes(it) }

    fun encodeCode(code: ByteArray): String {
        val sb = StringBuilder()
        var buffer = 0
        var bits = 0
        for (b in code) {
            buffer = (buffer shl 8) or (b.toInt() and 0xFF)
            bits += 8
            while (bits >= 5) {
                sb.append(ALPH[(buffer shr (bits - 5)) and 31])
                bits -= 5
            }
        }
        if (bits > 0) sb.append(ALPH[(buffer shl (5 - bits)) and 31])
        return sb.toString()
    }

    /** "ABCD-EFGH-..." */
    fun displayCode(code: ByteArray): String = encodeCode(code).chunked(4).joinToString("-")

    /** Accepts the code with or without dashes/spaces, any case; null when it is not 32 base32 letters. */
    fun parseCode(text: String): ByteArray? {
        val s = text.uppercase().filter { it != '-' && !it.isWhitespace() }
        if (s.length != 32 || s.any { it !in ALPH }) return null
        val out = ByteArray(CODE_BYTES)
        var buffer = 0
        var bits = 0
        var i = 0
        for (c in s) {
            buffer = (buffer shl 5) or ALPH.indexOf(c)
            bits += 5
            if (bits >= 8) {
                out[i++] = (buffer shr (bits - 8)).toByte()
                bits -= 8
            }
        }
        return out
    }

    fun pairing(
        port: Int,
        code: ByteArray,
    ): String = "$PROTOCOL:$port:${displayCode(code)}"

    fun keys(
        code: ByteArray,
        port: Int,
    ): Keys {
        val okm = hkdf(SALT, code, "SMLH1 keys|127.0.0.1:$port".toByteArray(), 64)
        return Keys(okm.copyOfRange(0, 32), okm.copyOfRange(32, 64))
    }

    fun aad(port: Int): ByteArray = "SMLH1 handoff|127.0.0.1:$port".toByteArray()

    fun proof(
        keys: Keys,
        label: String,
        n: String,
    ): String = b64u(hmac(keys.mac, "SMLH1 $label|$n".toByteArray()))

    /** Constant-time comparison of two proofs. */
    fun sameProof(
        a: String,
        b: String,
    ): Boolean = MessageDigest.isEqual(a.toByteArray(), b.toByteArray())

    fun seal(
        keys: Keys,
        port: Int,
        nonce: ByteArray,
        plaintext: ByteArray,
    ): ByteArray {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keys.aes, "AES"), GCMParameterSpec(128, nonce))
        c.updateAAD(aad(port))
        return c.doFinal(plaintext)
    }

    /** Throws when the ciphertext was not made with these keys for this port (wrong code, tampering). */
    fun open(
        keys: Keys,
        port: Int,
        nonce: ByteArray,
        ciphertext: ByteArray,
    ): ByteArray {
        if (nonce.size != 12) throw HandoffException("bad nonce")
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, SecretKeySpec(keys.aes, "AES"), GCMParameterSpec(128, nonce))
        c.updateAAD(aad(port))
        return try {
            c.doFinal(ciphertext)
        } catch (e: Exception) {
            throw HandoffException("could not decrypt (wrong code or changed on the way)")
        }
    }

    /**
     * Reads a decrypted payload and keeps only the cookies YouTube Music needs (youtube.com and
     * google.com, their subdomains). Throws when it is not a current SMLH1 payload with a YouTube sign-in.
     */
    fun parsePayload(
        plaintext: ByteArray,
        nowS: Long,
    ): List<HandoffCookie> {
        val o =
            runCatching { json.parseToJsonElement(plaintext.decodeToString()).jsonObject }.getOrNull()
                ?: throw HandoffException("payload is not JSON")
        if (o["v"]?.jsonPrimitive?.intOrNull != 1) throw HandoffException("unknown payload version")
        val ts = o["ts"]?.jsonPrimitive?.longOrNull ?: throw HandoffException("payload has no time")
        if (kotlin.math.abs(nowS - ts) > MAX_SKEW_S) throw HandoffException("payload too old or from the future (clock difference over 5 minutes)")
        val arr = o["cookies"] as? JsonArray ?: throw HandoffException("payload has no cookies")
        val cookies =
            arr.mapNotNull { el ->
                val c = el as? JsonObject ?: return@mapNotNull null
                val name = c["name"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                val domain = c["domain"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                if (name.isEmpty() || name.any { it == ';' || it == '=' || it.isWhitespace() }) return@mapNotNull null
                val value = c["value"]?.jsonPrimitive?.contentOrNull ?: ""
                if (value.any { it == ';' || it == '\n' || it == '\r' }) return@mapNotNull null
                if (!allowedDomain(domain)) return@mapNotNull null
                HandoffCookie(
                    name = name,
                    value = value,
                    domain = domain,
                    path = c["path"]?.jsonPrimitive?.contentOrNull ?: "/",
                    secure = c["secure"]?.jsonPrimitive?.booleanOrNull ?: false,
                    httpOnly = c["httpOnly"]?.jsonPrimitive?.booleanOrNull ?: false,
                    expires = c["expires"]?.jsonPrimitive?.longOrNull ?: -1L,
                )
            }
        if (cookies.none { (it.name == "SAPISID" || it.name == "__Secure-3PAPISID") && host(it.domain).endsWith("youtube.com") }) {
            throw HandoffException("no YouTube sign-in in the payload (SAPISID missing)")
        }
        return cookies
    }

    fun host(domain: String): String = domain.trimStart('.').lowercase()

    fun allowedDomain(domain: String): Boolean {
        val h = host(domain)
        return h == "youtube.com" || h.endsWith(".youtube.com") || h == "google.com" || h.endsWith(".google.com")
    }

    fun b64u(b: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(b)

    fun unb64u(s: String): ByteArray =
        try {
            Base64.getUrlDecoder().decode(s)
        } catch (e: IllegalArgumentException) {
            throw HandoffException("bad base64")
        }

    private fun hmac(
        key: ByteArray,
        data: ByteArray,
    ): ByteArray {
        val m = Mac.getInstance("HmacSHA256")
        m.init(SecretKeySpec(key, "HmacSHA256"))
        return m.doFinal(data)
    }

    /** RFC 5869. */
    private fun hkdf(
        salt: ByteArray,
        ikm: ByteArray,
        info: ByteArray,
        len: Int,
    ): ByteArray {
        val prk = hmac(salt, ikm)
        val out = java.io.ByteArrayOutputStream()
        var t = ByteArray(0)
        var i = 1
        while (out.size() < len) {
            t = hmac(prk, t + info + byteArrayOf(i.toByte()))
            out.write(t)
            i++
        }
        return out.toByteArray().copyOf(len)
    }
}

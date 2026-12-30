// SimpMusic Fix CI: checks the "Sign in with Lemon" handoff (SMLH1, LemonHandoff.kt) against the test
// vectors Lemon checks too (docs/lemon-handoff-vectors.json, same file in MoHasan7/lemon).
// usage: java -cp handoff-check.jar:<kotlinx-serialization jars> LemonHandoffCheckKt docs/lemon-handoff-vectors.json
import com.maxrave.simpmusic.fix.signin.HandoffException
import com.maxrave.simpmusic.fix.signin.LemonHandoff
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import kotlin.system.exitProcess

private var failures = 0
private var checks = 0

private fun check(
    what: String,
    ok: Boolean,
) {
    checks++
    if (ok) println("ok   $what") else {
        failures++
        println("FAIL $what")
    }
}

private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }

fun main(args: Array<String>) {
    val v = Json.parseToJsonElement(File(args.getOrElse(0) { "docs/lemon-handoff-vectors.json" }).readText()).jsonObject
    fun s(k: String) = v[k]!!.jsonPrimitive.content
    val port = v["port"]!!.jsonPrimitive.int
    val codeBytes = s("code_bytes_hex").chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    check("code encodes to base32", LemonHandoff.encodeCode(codeBytes) == s("code"))
    check("code display groups of 4", LemonHandoff.displayCode(codeBytes) == s("code_display"))
    check("pairing string", LemonHandoff.pairing(port, codeBytes) == s("pairing"))
    check("code parses back (display form)", LemonHandoff.parseCode(s("code_display"))?.contentEquals(codeBytes) == true)
    check("code parses back (lower case, spaces)", LemonHandoff.parseCode(s("code").lowercase().chunked(8).joinToString(" "))?.contentEquals(codeBytes) == true)
    check("short code refused", LemonHandoff.parseCode(s("code").dropLast(1)) == null)
    check("non-base32 code refused", LemonHandoff.parseCode(s("code").dropLast(1) + "1") == null)
    repeat(50) {
        val c = LemonHandoff.newCode()
        if (LemonHandoff.parseCode(LemonHandoff.displayCode(c))?.contentEquals(c) != true) check("random code round trip", false)
    }
    check("random codes round trip (50)", true)

    val keys = LemonHandoff.keys(codeBytes, port)
    check("AES key (HKDF)", hex(keys.aes) == s("aes_key_hex"))
    check("MAC key (HKDF)", hex(keys.mac) == s("mac_key_hex"))
    check("another port gives another key", hex(LemonHandoff.keys(codeBytes, port + 1).aes) == s("other_port_aes_key_hex"))
    check("hello proof", LemonHandoff.proof(keys, "hello", s("hello_n")) == s("hello_proof"))
    check("ack", LemonHandoff.proof(keys, "ack", s("nonce")) == s("ack"))
    check("aad", String(LemonHandoff.aad(port)) == s("aad"))

    val nonce = LemonHandoff.unb64u(s("nonce"))
    val sealed = LemonHandoff.seal(keys, port, nonce, s("plaintext").toByteArray())
    check("seal matches the vector", LemonHandoff.b64u(sealed) == s("ct"))
    val opened = LemonHandoff.open(keys, port, nonce, LemonHandoff.unb64u(s("ct")))
    check("open gives the plaintext", String(opened) == s("plaintext"))
    check("tampered ciphertext refused", runCatching { LemonHandoff.open(keys, port, nonce, LemonHandoff.unb64u(s("tampered_ct"))) }.exceptionOrNull() is HandoffException)
    check("other port refused", runCatching { LemonHandoff.open(keys, port + 1, nonce, LemonHandoff.unb64u(s("ct"))) }.exceptionOrNull() is HandoffException)
    val wrongCode = codeBytes.copyOf().also { it[0] = (it[0] + 1).toByte() }
    check("wrong code refused", runCatching { LemonHandoff.open(LemonHandoff.keys(wrongCode, port), port, nonce, LemonHandoff.unb64u(s("ct"))) }.exceptionOrNull() is HandoffException)

    val ts = 1798675200L
    val cookies = LemonHandoff.parsePayload(opened, ts + 10)
    check("payload: 2 cookies kept", cookies.size == 2 && cookies[0].name == "SAPISID" && cookies[1].httpOnly && cookies[1].expires == -1L)
    check("payload: too old refused", runCatching { LemonHandoff.parsePayload(opened, ts + 301) }.exceptionOrNull() is HandoffException)
    check("payload: from the future refused", runCatching { LemonHandoff.parsePayload(opened, ts - 301) }.exceptionOrNull() is HandoffException)
    val foreign = """{"v":1,"ts":$ts,"cookies":[{"name":"SAPISID","value":"x","domain":".youtube.com.evil.net"},{"name":"a","value":"b","domain":"example.com"}]}"""
    check("payload: foreign domains dropped → no sign-in", runCatching { LemonHandoff.parsePayload(foreign.toByteArray(), ts) }.exceptionOrNull() is HandoffException)
    val injected = """{"v":1,"ts":$ts,"cookies":[{"name":"SAPISID","value":"x; SID=y","domain":".youtube.com"},{"name":"SAPISID","value":"ok","domain":"music.youtube.com"}]}"""
    val inj = LemonHandoff.parsePayload(injected.toByteArray(), ts)
    check("payload: header injection value dropped", inj.size == 1 && inj[0].value == "ok")
    check("payload: v2 refused", runCatching { LemonHandoff.parsePayload("""{"v":2,"ts":$ts,"cookies":[]}""".toByteArray(), ts) }.exceptionOrNull() is HandoffException)
    check("proof compare constant-time helper", LemonHandoff.sameProof(s("ack"), s("ack")) && !LemonHandoff.sameProof(s("ack"), s("hello_proof")))

    println("$checks checks, $failures failed")
    if (failures > 0) exitProcess(1)
}

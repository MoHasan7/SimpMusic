/*
 * SimpMusic Fix - a personal build of SimpMusic (GPL-3.0).
 *
 * "Sign in with Lemon", the receiving side (protocol SMLH1: LemonHandoff.kt, docs/lemon-handoff.md).
 *
 * 1. A one-time HTTP listener opens on 127.0.0.1 only, on a port the OS picks, with a fresh 20-byte
 *    code. Lemon is started with `--simpmusic-signin <port> <code>` when lemon.exe is found (the
 *    lemon:// protocol registration, %LOCALAPPDATA%\Programs\Lemon, or a remembered path); otherwise
 *    the card shows "SMLH1:<port>:<code>" to paste into Lemon › Settings › SimpMusic › Sign in for SimpMusic.
 * 2. Lemon proves it has the code (GET /smlh1/hello, HMAC) and later POSTs exactly one AES-256-GCM
 *    payload made with the code-derived key, bound to this port. Requests that carry an Origin header
 *    (a web page) or another Host (DNS rebinding) are refused before anything is read.
 * 3. The first payload that decrypts and holds a YouTube sign-in is answered with an HMAC "ack",
 *    the listener closes, the code and keys are wiped, and the cookies go to the app's normal
 *    sign-in (DPAPI-sealed, core patches 09/10).
 *
 * Expiry: 5 minutes for Lemon to say hello; after a valid hello, 10 more minutes for the user to sign
 * in to Google there. 5 wrong attempts close the listener. Nothing is logged about the code, the
 * port, the cookies or file paths.
 */

package com.maxrave.simpmusic.fix.signin

import com.maxrave.domain.repository.BrowserCookies
import com.maxrave.logger.Logger
import com.maxrave.simpmusic.fix.recognize.FixText
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

private const val TAG = "Fix/SignIn"
private const val HELLO_WINDOW_MS = 5L * 60 * 1000
private const val SIGNIN_WINDOW_MS = 10L * 60 * 1000
private const val MAX_FAILURES = 5
private const val KEY_LEMON = "lemon.path"

object LemonHandoffReceiver : LemonSignIn {
    private val json = Json { ignoreUnknownKeys = true }

    @Volatile
    private var active: CompletableDeferred<BrowserCookies?>? = null

    fun install() {
        FixDesktopSignIn.lemon = this
    }

    /** lemon.exe: remembered path, the lemon:// protocol's command, then the installer's default folder. */
    fun lemonExe(): File? {
        SignInBrowsers.prefs().getProperty(KEY_LEMON)?.let { File(it) }?.takeIf { it.isFile }?.let { return it }
        if (!System.getProperty("os.name").orEmpty().lowercase().contains("win")) return null
        SignInBrowsers.regDefault("HKCU\\Software\\Classes\\lemon\\shell\\open\\command")?.let { cmd ->
            val exe = if (cmd.startsWith("\"")) cmd.drop(1).substringBefore('"') else cmd.substringBefore(' ')
            File(exe).takeIf { it.isFile && it.name.lowercase().endsWith(".exe") }?.let { return it }
        }
        System.getenv("LOCALAPPDATA")?.let { File(it, "Programs\\Lemon\\lemon.exe") }?.takeIf { it.isFile }?.let { return it }
        return null
    }

    override fun lemonFound(): Boolean = lemonExe() != null

    override fun browseForLemon(): Boolean {
        val f = SignInBrowsers.browseForExe() ?: return false
        SignInBrowsers.savePref(KEY_LEMON, f.absolutePath)
        Logger.i(TAG, "Lemon picked by hand (${f.name})")
        return true
    }

    override fun copy(text: String) {
        runCatching {
            java.awt.Toolkit
                .getDefaultToolkit()
                .systemClipboard
                .setContents(java.awt.datatransfer.StringSelection(text), null)
        }
    }

    override fun cancel() {
        active?.complete(null)
    }

    override suspend fun signIn(
        onStatus: (String) -> Unit,
        onPairing: (String) -> Unit,
    ): BrowserCookies? =
        withContext(Dispatchers.IO) {
            active?.complete(null)
            val result = CompletableDeferred<BrowserCookies?>()
            active = result
            val code = LemonHandoff.newCode()
            val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 4)
            val port = server.address.port
            val keys = LemonHandoff.keys(code, port)
            val failures = AtomicInteger(0)
            val opened = System.currentTimeMillis()
            val deadline = AtomicLong(opened + HELLO_WINDOW_MS)
            val helloSeen = AtomicBoolean(false)
            val pool = Executors.newSingleThreadExecutor { r -> Thread(r, "lemon-handoff").apply { isDaemon = true } }
            server.executor = pool

            fun refuse(
                ex: HttpExchange,
                status: Int,
                error: String,
            ) {
                val body = """{"ok":false,"error":"$error"}""".toByteArray()
                ex.responseHeaders.add("Content-Type", "application/json")
                ex.sendResponseHeaders(status, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }

            fun reply(
                ex: HttpExchange,
                body: String,
            ) {
                val b = body.toByteArray()
                ex.responseHeaders.add("Content-Type", "application/json")
                ex.responseHeaders.add("Cache-Control", "no-store")
                ex.sendResponseHeaders(200, b.size.toLong())
                ex.responseBody.use { it.write(b) }
            }

            /** Loopback Host only (DNS rebinding) and no Origin (a web page in a browser). */
            fun localOnly(ex: HttpExchange): Boolean {
                val host = ex.requestHeaders.getFirst("Host")?.lowercase()
                val okHost = host == "127.0.0.1:$port" || host == "localhost:$port"
                val origin = ex.requestHeaders.getFirst("Origin")
                val remoteLoopback = ex.remoteAddress?.address?.isLoopbackAddress == true
                return okHost && origin == null && remoteLoopback
            }

            fun failed(why: String) {
                val n = failures.incrementAndGet()
                Logger.w(TAG, "Lemon handoff: refused a request ($why), $n of $MAX_FAILURES")
                if (n >= MAX_FAILURES) result.complete(null)
            }

            server.createContext(LemonHandoff.HELLO_PATH) { ex ->
                try {
                    if (!localOnly(ex) || ex.requestMethod != "GET") {
                        failed("not local or not GET")
                        refuse(ex, 403, "forbidden")
                        return@createContext
                    }
                    val n =
                        ex.requestURI.rawQuery
                            ?.split('&')
                            ?.firstOrNull { it.startsWith("n=") }
                            ?.removePrefix("n=")
                    if (n == null || n.length !in 16..64 || n.any { !(it.isLetterOrDigit() || it == '-' || it == '_') }) {
                        failed("bad hello")
                        refuse(ex, 400, "bad request")
                        return@createContext
                    }
                    if (helloSeen.compareAndSet(false, true)) {
                        deadline.set(maxOf(deadline.get(), System.currentTimeMillis() + SIGNIN_WINDOW_MS))
                        Logger.i(TAG, "Lemon handoff: Lemon connected")
                        onStatus(FixText.t("Lemon is open. Sign in to Google there, then press \"Send to SimpMusic\".", "لمون باز شد. آنجا وارد گوگل شوید و بعد «ارسال به SimpMusic» را بزنید."))
                    }
                    reply(ex, """{"v":1,"app":"SimpMusic Fix","proof":"${LemonHandoff.proof(keys, "hello", n)}"}""")
                } catch (e: Exception) {
                    Logger.w(TAG, "Lemon handoff: hello failed: ${e::class.simpleName}")
                } finally {
                    ex.close()
                }
            }

            server.createContext(LemonHandoff.HANDOFF_PATH) { ex ->
                try {
                    if (!localOnly(ex) || ex.requestMethod != "POST" ||
                        ex.requestHeaders.getFirst("Content-Type")?.lowercase()?.startsWith("application/json") != true
                    ) {
                        failed("not local, not POST or not JSON")
                        refuse(ex, 403, "forbidden")
                        return@createContext
                    }
                    if (result.isCompleted) {
                        refuse(ex, 410, "used")
                        return@createContext
                    }
                    val body = ex.requestBody.use { it.readNBytes(LemonHandoff.MAX_BODY + 1) }
                    if (body.size > LemonHandoff.MAX_BODY) {
                        failed("too large")
                        refuse(ex, 413, "too large")
                        return@createContext
                    }
                    val o = runCatching { json.parseToJsonElement(body.decodeToString()) as JsonObject }.getOrNull()
                    val nonceText = o?.get("n")?.jsonPrimitive?.contentOrNull
                    val ct = o?.get("ct")?.jsonPrimitive?.contentOrNull
                    if (o == null || o["v"]?.jsonPrimitive?.intOrNull != 1 || nonceText == null || ct == null) {
                        failed("bad envelope")
                        refuse(ex, 400, "bad request")
                        return@createContext
                    }
                    val cookies =
                        try {
                            val plain = LemonHandoff.open(keys, port, LemonHandoff.unb64u(nonceText), LemonHandoff.unb64u(ct))
                            try {
                                LemonHandoff.parsePayload(plain, System.currentTimeMillis() / 1000)
                            } finally {
                                plain.fill(0)
                            }
                        } catch (e: HandoffException) {
                            failed(e.message ?: "refused")
                            refuse(ex, 403, "refused")
                            return@createContext
                        }
                    reply(ex, """{"ok":true,"ack":"${LemonHandoff.proof(keys, "ack", nonceText)}"}""")
                    Logger.i(TAG, "Lemon handoff: sign-in received (${cookies.size} cookies; values not logged)")
                    result.complete(toBrowserCookies(cookies))
                } catch (e: Exception) {
                    Logger.w(TAG, "Lemon handoff: request failed: ${e::class.simpleName}")
                } finally {
                    ex.close()
                }
            }

            server.start()
            Logger.i(TAG, "Lemon handoff: one-time receiver open on loopback")
            val pairing = LemonHandoff.pairing(port, code)
            try {
                coroutineScope {
                    val watcher =
                        launch {
                            while (!result.isCompleted) {
                                if (System.currentTimeMillis() > deadline.get()) {
                                    Logger.i(TAG, "Lemon handoff: expired (${if (helloSeen.get()) "no sign-in sent" else "Lemon never connected"})")
                                    onStatus(FixText.t("The code expired. Press the button again for a new one.", "کد منقضی شد. برای کد تازه دوباره دکمه را بزنید."))
                                    result.complete(null)
                                }
                                delay(1_000)
                            }
                        }
                    val exe = lemonExe()
                    if (exe != null) {
                        runCatching {
                            ProcessBuilder(exe.absolutePath, "--simpmusic-signin", port.toString(), LemonHandoff.displayCode(code))
                                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                                .redirectError(ProcessBuilder.Redirect.DISCARD)
                                .start()
                            Logger.i(TAG, "Lemon handoff: started Lemon")
                            onStatus(FixText.t("Opening Lemon…", "در حال باز کردن لمون…"))
                        }.onFailure {
                            Logger.w(TAG, "Lemon handoff: could not start Lemon (${it::class.simpleName})")
                            onPairing(pairing)
                        }
                    } else {
                        onPairing(pairing)
                    }
                    try {
                        result.await()
                    } finally {
                        watcher.cancel()
                    }
                }
            } finally {
                server.stop(1)
                pool.shutdownNow()
                code.fill(0)
                keys.aes.fill(0)
                keys.mac.fill(0)
                if (active === result) active = null
                Logger.i(TAG, "Lemon handoff: receiver closed")
            }
        }
}

/*
 * SimpMusic Fix - a personal build of SimpMusic (GPL-3.0).
 *
 * Desktop "Sign in with Google in a private window": a separate Google session for this computer.
 *
 * 1. A brand-new, empty browser profile is made in ~/.simpmusic/signin-tmp/<random> and Microsoft Edge
 *    (or Chrome / Brave / Chromium) opens Google's sign-in page in it, through the app's own proxy.
 *    The user signs in there, in a real browser: Google sees a normal "Edge on Windows" sign-in, which
 *    then has its own entry in Google Account > Security > Your devices and can be signed out there
 *    without touching the phone.
 * 2. The browser was started with DevTools on 127.0.0.1 only, on a port the OS picks at random
 *    (--remote-debugging-port=0; the browser writes it to DevToolsActivePort in the temporary profile).
 *    Checked with Chrome 161: it listens on 127.0.0.1 only, refuses other interfaces, and refuses
 *    WebSocket connections that carry a web page's Origin, so a site can't use it. While the window is
 *    open the app asks it for its cookies every 2 s; once YouTube's sign-in cookies (SAPISID) are there
 *    it takes the youtube.com cookies, closes the browser at once (the port closes with it; checked and
 *    logged) and deletes the whole temporary profile.
 * 3. The cookies go to the app's normal sign-in (SettingsViewModel.addAccount), which stores them in
 *    the settings file, DPAPI-encrypted on Windows (core patch 09, DpapiSerializer).
 *
 * Nothing about the phone is involved. Device-bound session cookies (DBSC) are switched off for this
 * temporary profile, because cookies bound to the browser's key would stop working in the app within
 * minutes. The feature names in [DBSC_OFF] were checked against Chromium's source (Dec 2026):
 * DeviceBoundSessions (net/base/features.cc) and EnableBoundSessionCredentials
 * (components/signin/public/base/signin_switches.cc) are both ON by default on Windows. A command-line
 * --disable-features wins over field trials, but NOT over the enterprise policy
 * BoundSessionCredentialsEnabled. The app reads the browser's own command line back over DevTools
 * (SystemInfo.getInfo) and logs whether the flags arrived; 10 minutes after signing in it checks that
 * YouTube still accepts the cookies (Fix/SignIn log).
 */

package com.maxrave.simpmusic.fix.signin

import com.maxrave.common.Config
import com.maxrave.domain.repository.BrowserCookies
import com.maxrave.ktorext.network.AppNetwork
import com.maxrave.ktorext.network.ProxyKind
import com.maxrave.logger.Logger
import com.maxrave.simpmusic.fix.recognize.FixText
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.io.File
import java.net.Proxy
import java.util.UUID
import java.util.concurrent.TimeUnit

private const val TAG = "Fix/SignIn"
private const val SIGN_IN_TIMEOUT_MS = 15L * 60 * 1000

/** Chromium features that bind Google's cookies/tokens to the browser's device key: all switched off. */
internal val DBSC_OFF =
    listOf(
        "EnableBoundSessionCredentials",
        "DeviceBoundSessions",
        "EnableChromeRefreshTokenBinding",
        "EnableChromeRefreshTokenBindingUpgrade",
        "EnableCookieBindingCookieUpgrade",
    )

private data class CdpCookie(
    val name: String,
    val value: String,
    val domain: String,
    val path: String,
    val secure: Boolean,
    val expires: Long,
)

object PrivateWindowSignIn : DesktopSignIn {
    // Loopback only, never through the app's proxy.
    private val local =
        OkHttpClient
            .Builder()
            .proxy(Proxy.NO_PROXY)
            .connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .build()
    private val json = Json { ignoreUnknownKeys = true }

    @Volatile
    private var process: Process? = null

    @Volatile
    private var cancelled = false

    @Volatile
    private var devtoolsPort: Int? = null

    override fun proxyNotice(): String? {
        val p = AppNetwork.current.proxy ?: return null
        if (!p.hasCredentials) return null
        return if (p.kind == ProxyKind.SOCKS) {
            FixText.t(
                "Your proxy (Settings › Proxy) is SOCKS5 with a username and password. Browsers can't log in to that kind of proxy, " +
                    "so the sign-in window will most likely not load Google. To sign in: use an HTTP proxy, or a SOCKS5 proxy without a password, " +
                    "or a VPN on this computer. The window is never opened without your proxy.",
                "پروکسی شما (تنظیمات › پروکسی) از نوع SOCKS5 با نام کاربری و رمز است. مرورگرها نمی‌توانند به این نوع پروکسی وارد شوند، " +
                    "پس پنجره ورود به احتمال زیاد گوگل را باز نمی‌کند. برای ورود: از پروکسی HTTP، یا SOCKS5 بدون رمز، یا VPN روی همین کامپیوتر استفاده کنید. " +
                    "پنجره هیچ‌وقت بدون پروکسی شما باز نمی‌شود.",
            )
        } else {
            FixText.t(
                "Your HTTP proxy has a username and password: the browser will ask for them itself. Enter the same ones as in Settings › Proxy.",
                "پروکسی HTTP شما نام کاربری و رمز دارد: خود مرورگر آن‌ها را می‌پرسد. همان‌هایی را که در تنظیمات › پروکسی است وارد کنید.",
            )
        }
    }

    /**
     * Reads the browser's own command line over DevTools and checks the DBSC switches arrived (a browser
     * build or policy could drop them). Returns a warning for the screen when they did not.
     */
    private suspend fun checkFlags(ws: String): String? {
        val product = cdp(ws, "Browser.getVersion")?.get("product")?.jsonPrimitive?.contentOrNull
        val cmd = cdp(ws, "SystemInfo.getInfo")?.get("commandLine")?.jsonPrimitive?.contentOrNull
        if (cmd == null) {
            Logger.w(TAG, "browser $product: command line not readable, DBSC switches unverified")
            return null
        }
        val missing = DBSC_OFF.filterNot { cmd.contains(it) }
        if (missing.isEmpty()) {
            Logger.i(TAG, "browser $product: DBSC switches present on its command line")
            return null
        }
        Logger.w(TAG, "browser $product: DBSC switches missing from its command line: $missing")
        return FixText.t(
            "Warning: this browser did not take the switch that stops Google from binding the sign-in to the browser. If YouTube signs you out within minutes, try another browser (Chrome or Brave).",
            "هشدار: این مرورگر تنظیمی را که جلوی وابسته شدن ورود به مرورگر را می‌گیرد نپذیرفت. اگر یوتیوب چند دقیقه بعد خارج‌تان کرد، مرورگر دیگری (Chrome یا Brave) را امتحان کنید.",
        )
    }

    private fun portOpen(port: Int): Boolean =
        runCatching {
            java.net.Socket().use { it.connect(java.net.InetSocketAddress("127.0.0.1", port), 500) }
            true
        }.getOrDefault(false)

    fun install() {
        FixDesktopSignIn.impl = this
    }

    private fun browser(): Pair<String, File>? {
        val os = System.getProperty("os.name").orEmpty().lowercase()
        val candidates = mutableListOf<Pair<String, File>>()
        if (os.contains("win")) {
            val roots = listOfNotNull(System.getenv("ProgramFiles(x86)"), System.getenv("ProgramFiles"), System.getenv("LOCALAPPDATA"))
            for (root in roots) candidates += "Microsoft Edge" to File(root, "Microsoft\\Edge\\Application\\msedge.exe")
            for (root in roots) candidates += "Google Chrome" to File(root, "Google\\Chrome\\Application\\chrome.exe")
            for (root in roots) candidates += "Brave" to File(root, "BraveSoftware\\Brave-Browser\\Application\\brave.exe")
        } else if (os.contains("mac")) {
            candidates += "Google Chrome" to File("/Applications/Google Chrome.app/Contents/MacOS/Google Chrome")
            candidates += "Microsoft Edge" to File("/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge")
            candidates += "Brave" to File("/Applications/Brave Browser.app/Contents/MacOS/Brave Browser")
        } else {
            for (name in listOf("google-chrome", "google-chrome-stable", "chromium", "chromium-browser", "microsoft-edge", "brave-browser")) {
                System.getenv("PATH").orEmpty().split(File.pathSeparator).forEach { dir -> candidates += name to File(dir, name) }
            }
        }
        return candidates.firstOrNull { it.second.isFile && it.second.canExecute() }
    }

    override fun browserName(): String? = browser()?.first

    override fun cancel() {
        cancelled = true
        process?.let { kill(it) }
    }

    override suspend fun signIn(onStatus: (String) -> Unit): BrowserCookies? =
        withContext(Dispatchers.IO) {
            cancelled = false
            val (name, exe) = browser() ?: throw IllegalStateException("No Chromium-based browser (Edge, Chrome, Brave) found")
            val base = File(System.getProperty("user.home"), ".simpmusic/signin-tmp")
            // A profile left by a crash still holds a signed-in Google session: remove it first.
            base.listFiles()?.forEach { deleteTree(it) }
            val dir = File(base, UUID.randomUUID().toString()).apply { mkdirs() }
            try {
                val args =
                    mutableListOf(
                        exe.absolutePath,
                        "--user-data-dir=${dir.absolutePath}",
                        "--remote-debugging-port=0",
                        "--remote-debugging-address=127.0.0.1",
                        "--no-first-run",
                        "--no-default-browser-check",
                        "--disable-sync",
                        "--disable-background-mode",
                        "--disable-features=${DBSC_OFF.joinToString(",")}",
                        // Chromium's own emergency switch that turns the bound-session code off.
                        "--enable-features=BoundSessionCredentialsKillSwitch",
                        "--new-window",
                    )
                AppNetwork.current.proxy?.let { p ->
                    val scheme = if (p.kind == ProxyKind.SOCKS) "socks5" else "http"
                    args += "--proxy-server=$scheme://${p.host}:${p.port}"
                    proxyNotice()?.let { onStatus(it) }
                }
                args += Config.LOG_IN_URL
                Logger.i(TAG, "opening $name with a temporary profile (proxy=${AppNetwork.current.proxy?.kind})")
                val proc =
                    ProcessBuilder(args)
                        .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                        .redirectError(ProcessBuilder.Redirect.DISCARD)
                        .start()
                process = proc
                onStatus(FixText.t("Sign in to Google in the $name window that opened…", "در پنجره $name که باز شد وارد گوگل شوید…"))

                val port = waitForPort(dir, proc) ?: run {
                    Logger.e(TAG, "DevTools port never appeared")
                    return@withContext null
                }
                devtoolsPort = port
                val ws = browserSocket(port) ?: run {
                    Logger.e(TAG, "no DevTools browser socket")
                    return@withContext null
                }
                checkFlags(ws)?.let { onStatus(it) }
                val found =
                    withTimeoutOrNull(SIGN_IN_TIMEOUT_MS) {
                        var cookies: List<CdpCookie>? = null
                        while (proc.isAlive && !cancelled) {
                            val now = readCookies(ws)
                            if (now != null && now.any { it.name == "SAPISID" && it.domain.trimStart('.').endsWith("youtube.com") }) {
                                onStatus(FixText.t("Signed in. Finishing…", "وارد شدید. در حال تمام کردن…"))
                                // Let the redirects finish setting the rest of the cookies.
                                delay(3_000)
                                cookies = readCookies(ws) ?: now
                                break
                            }
                            delay(2_000)
                        }
                        cookies
                    }
                // Close the browser (and with it the DevTools port) right away.
                runCatching { cdp(ws, "Browser.close") }
                if (found == null) {
                    Logger.i(TAG, if (cancelled) "cancelled" else "window closed before sign-in finished")
                    return@withContext null
                }
                Logger.i(TAG, "signed in: ${found.size} cookies read (values not logged)")
                toBrowserCookies(found)
            } finally {
                process?.let { kill(it) }
                process = null
                devtoolsPort?.let { p -> Logger.i(TAG, if (portOpen(p)) "DevTools port $p still answers after closing the browser" else "DevTools port closed") }
                devtoolsPort = null
                deleteTree(dir)
                if (dir.exists()) Logger.e(TAG, "temporary profile could not be fully deleted; it is removed on the next sign-in")
            }
        }

    private suspend fun waitForPort(
        dir: File,
        proc: Process,
    ): Int? {
        val file = File(dir, "DevToolsActivePort")
        repeat(100) {
            if (!proc.isAlive) return null
            if (file.isFile) {
                file.readLines().firstOrNull()?.trim()?.toIntOrNull()?.let { return it }
            }
            delay(200)
        }
        return null
    }

    private fun browserSocket(port: Int): String? =
        runCatching {
            local.newCall(Request.Builder().url("http://127.0.0.1:$port/json/version").build()).execute().use { r ->
                json.parseToJsonElement((r.body?.string() ?: return@use null)).jsonObject["webSocketDebuggerUrl"]?.jsonPrimitive?.contentOrNull
            }
        }.getOrNull()

    private suspend fun readCookies(ws: String): List<CdpCookie>? {
        val result = cdp(ws, "Storage.getCookies") ?: return null
        val arr = result["cookies"] as? JsonArray ?: return null
        return arr.mapNotNull { el ->
            val o = el as? JsonObject ?: return@mapNotNull null
            CdpCookie(
                name = o["name"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null,
                value = o["value"]?.jsonPrimitive?.contentOrNull ?: "",
                domain = o["domain"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null,
                path = o["path"]?.jsonPrimitive?.contentOrNull ?: "/",
                secure = o["secure"]?.jsonPrimitive?.booleanOrNull ?: false,
                expires = (o["expires"]?.jsonPrimitive?.doubleOrNull ?: -1.0).toLong(),
            )
        }
    }

    /** One DevTools command on the browser target; null on any failure. */
    private suspend fun cdp(
        ws: String,
        method: String,
    ): JsonObject? {
        val result = CompletableDeferred<JsonObject?>()
        val socket =
            local.newWebSocket(
                Request.Builder().url(ws).build(),
                object : WebSocketListener() {
                    override fun onOpen(
                        webSocket: WebSocket,
                        response: Response,
                    ) {
                        webSocket.send(
                            buildJsonObject {
                                put("id", 1)
                                put("method", method)
                            }.toString(),
                        )
                    }

                    override fun onMessage(
                        webSocket: WebSocket,
                        text: String,
                    ) {
                        val o = runCatching { json.parseToJsonElement(text).jsonObject }.getOrNull() ?: return
                        if (o["id"]?.jsonPrimitive?.intOrNull == 1) {
                            result.complete(o["result"] as? JsonObject ?: JsonObject(emptyMap()))
                            webSocket.close(1000, null)
                        }
                    }

                    override fun onFailure(
                        webSocket: WebSocket,
                        t: Throwable,
                        response: Response?,
                    ) {
                        result.complete(null)
                    }

                    override fun onClosed(
                        webSocket: WebSocket,
                        code: Int,
                        reason: String,
                    ) {
                        result.complete(null)
                    }
                },
            )
        return try {
            withTimeoutOrNull(10_000) { result.await() }
        } finally {
            socket.cancel()
        }
    }

    private fun toBrowserCookies(all: List<CdpCookie>): BrowserCookies {
        fun host(c: CdpCookie) = c.domain.trimStart('.').lowercase()
        val youtube = all.filter { host(it) == "youtube.com" || host(it).endsWith(".youtube.com") }
        // music.youtube.com requests carry the .youtube.com cookies; a host-only cookie for another
        // subdomain (www.youtube.com) is left out, and the first of two same-named cookies wins.
        val header =
            youtube
                .filter { host(it) == "youtube.com" || host(it) == "music.youtube.com" }
                .distinctBy { it.name }
                .joinToString("; ") { "${it.name}=${it.value}" }
        val netscape =
            buildString {
                append("# Netscape HTTP Cookie File\n")
                all
                    .filter { val h = host(it); h.endsWith("youtube.com") || h.endsWith("google.com") }
                    .forEach { c ->
                        val sub = if (c.domain.startsWith(".")) "TRUE" else "FALSE"
                        val exp = if (c.expires > 0) c.expires else 0
                        append("${c.domain}\t$sub\t${c.path}\t${if (c.secure) "TRUE" else "FALSE"}\t$exp\t${c.name}\t${c.value}\n")
                    }
            }
        return BrowserCookies(cookie = header, netscapeCookie = netscape)
    }

    private fun kill(p: Process) {
        runCatching {
            p.descendants().forEach { it.destroy() }
            p.destroy()
            if (!p.waitFor(4, TimeUnit.SECONDS)) {
                p.descendants().forEach { it.destroyForcibly() }
                p.destroyForcibly()
                p.waitFor(3, TimeUnit.SECONDS)
            }
        }
    }

    /** Deletes a folder, retrying a few times: the browser can hold files for a moment after it exits. */
    private fun deleteTree(f: File) {
        repeat(6) {
            if (!f.exists() || f.deleteRecursively()) return
            Thread.sleep(500)
        }
    }
}

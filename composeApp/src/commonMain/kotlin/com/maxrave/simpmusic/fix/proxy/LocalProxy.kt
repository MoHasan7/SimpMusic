/*
 * SimpMusic Fix - a personal build of SimpMusic (GPL-3.0).
 *
 * The local proxy at 127.0.0.1:10810 (v2rayN / Lemon style "mixed" port that answers both SOCKS5 and
 * HTTP): one-tap preset in Settings › Proxy, auto-detection of which protocol the port speaks, and a
 * one-time suggestion at first start when the port is open and no proxy is set.
 */

package com.maxrave.simpmusic.fix.proxy

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import com.maxrave.domain.manager.DataStoreManager
import com.maxrave.logger.Logger
import com.maxrave.simpmusic.fix.recognize.FixText
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.koin.mp.KoinPlatform.getKoin

/** Asks [host]:[port] which protocols it speaks; null where the probe is not built (iOS). */
internal expect suspend fun probeProxyPort(
    host: String,
    port: Int,
    user: String = "",
    pass: String = "",
): ProxyProbe?

/** Whether anything listens on [host]:[port]; null where the probe is not built (iOS). */
internal expect suspend fun isProxyPortOpen(
    host: String,
    port: Int,
): Boolean?

object LocalProxy {
    const val HOST = "127.0.0.1"
    const val PORT = 10810
    private const val TAG = "Fix/Proxy"
    private const val SUGGESTED_KEY = "fix_local_proxy_suggested"

    val label get() = FixText.t("Local proxy $HOST:$PORT", "پروکسی محلی $HOST:$PORT")

    fun isLoopback(host: String): Boolean {
        val h = host.trim().trim('[', ']').lowercase()
        return h == "localhost" || h == "::1" || h == "0:0:0:0:0:0:0:1" || h.startsWith("127.")
    }

    /** "SOCKS5 ✓ · HTTP ✓" style summary of what the port answered. */
    fun describe(p: ProxyProbe): String {
        if (!p.open) return FixText.t("nothing is listening", "چیزی گوش نمی‌دهد")
        fun one(
            name: String,
            s: ProbeState,
        ) = when (s) {
            ProbeState.OK -> "$name ✓"
            ProbeState.FAILED -> FixText.t("$name: no route to YouTube", "$name: به یوتیوب نرسید")
            ProbeState.NEEDS_AUTH -> FixText.t("$name: wants a password", "$name: رمز می‌خواهد")
            ProbeState.NONE -> FixText.t("$name ✗", "$name ✗")
        }
        return "${one("SOCKS5", p.socks)} · ${one("HTTP", p.http)}"
    }

    private fun kindName(k: ProxyLinkKind) = if (k == ProxyLinkKind.SOCKS) "SOCKS5" else "HTTP"

    /** Saves the local proxy with [kind] and turns the proxy on. */
    suspend fun save(kind: ProxyLinkKind) {
        val ds = getKoin().get<DataStoreManager>()
        ds.setProxyType(if (kind == ProxyLinkKind.HTTP) DataStoreManager.ProxyType.PROXY_TYPE_HTTP else DataStoreManager.ProxyType.PROXY_TYPE_SOCKS)
        ds.setProxyHost(HOST)
        ds.setProxyPort(PORT)
        ds.setProxyUsername("")
        ds.setProxyPassword("")
        ds.setUsingProxy(true)
        Logger.i(TAG, "local proxy saved: ${kindName(kind)} $HOST:$PORT")
    }

    /**
     * The one-tap preset: detects the protocol, saves it, and returns a line for the settings row.
     * Does not save anything when nothing answers on the port.
     */
    suspend fun applyPreset(): Pair<Boolean, String> {
        val probe = probeProxyPort(HOST, PORT)
        if (probe == null) {
            // No probe on this platform: SOCKS5, the protocol every v2ray-style mixed port speaks.
            save(ProxyLinkKind.SOCKS)
            return true to FixText.t("Saved: SOCKS5 $HOST:$PORT (type not detected here)", "ذخیره شد: SOCKS5 $HOST:$PORT (نوع اینجا تشخیص داده نشد)")
        }
        Logger.i(TAG, "preset probe $HOST:$PORT: $probe")
        val kind =
            probe.best ?: return false to FixText.t(
                "Nothing answers on $HOST:$PORT. Start v2rayN (or your proxy app) and check its local port, then try again.",
                "روی $HOST:$PORT چیزی پاسخ نمی‌دهد. v2rayN (یا برنامه پروکسی‌تان) را روشن کنید و پورت محلی‌اش را بررسی کنید، بعد دوباره امتحان کنید.",
            )
        save(kind)
        return true to FixText.t(
            "Saved: ${kindName(kind)} $HOST:$PORT (${describe(probe)}). Tap Test connection to check YouTube.",
            "ذخیره شد: ${kindName(kind)} $HOST:$PORT (${describe(probe)}). برای بررسی یوتیوب «آزمایش اتصال» را بزنید.",
        )
    }

    internal suspend fun shouldSuggest(): Boolean {
        val ds = getKoin().get<DataStoreManager>()
        if (ds.getString(SUGGESTED_KEY).first() == DataStoreManager.TRUE) return false
        if (ds.usingProxy.first() == DataStoreManager.TRUE) return false
        return isProxyPortOpen(HOST, PORT) == true
    }

    internal suspend fun markSuggested() {
        getKoin().get<DataStoreManager>().putString(SUGGESTED_KEY, DataStoreManager.TRUE)
    }
}

/**
 * Once, when the app starts with no proxy set and something listens on 127.0.0.1:10810, offers to use
 * it. Asked once per install whatever the answer.
 */
@Composable
fun LocalProxySuggestionHost() {
    var show by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(Unit) {
        show = runCatching { LocalProxy.shouldSuggest() }.getOrDefault(false)
    }
    if (!show) return
    val close = {
        show = false
        scope.launch { LocalProxy.markSuggested() }
        Unit
    }
    AlertDialog(
        onDismissRequest = close,
        title = { Text(FixText.t("Use your local proxy?", "از پروکسی محلی استفاده شود؟")) },
        text = {
            Text(
                FixText.t(
                    "Something is listening on ${LocalProxy.HOST}:${LocalProxy.PORT} (v2rayN-style local proxy). " +
                        "Send all of SimpMusic's traffic through it? SOCKS5 or HTTP is detected automatically. " +
                        "You can change this any time in Settings › Proxy.",
                    "روی ${LocalProxy.HOST}:${LocalProxy.PORT} چیزی گوش می‌دهد (پروکسی محلی مثل v2rayN). " +
                        "همه ترافیک SimpMusic از آن عبور کند؟ نوع SOCKS5 یا HTTP خودکار تشخیص داده می‌شود. " +
                        "هر وقت خواستید در تنظیمات › پروکسی عوضش کنید.",
                ),
            )
        },
        confirmButton = {
            TextButton(enabled = !busy, onClick = {
                busy = true
                scope.launch {
                    val line = runCatching { LocalProxy.applyPreset().second }.getOrElse { it.message.orEmpty() }
                    Logger.i("Fix/Proxy", "first-start suggestion accepted: $line")
                    LocalProxy.markSuggested()
                    busy = false
                    show = false
                }
            }) { Text(FixText.t("Use it", "استفاده")) }
        },
        dismissButton = { TextButton(onClick = close) { Text(FixText.t("Not now", "فعلاً نه")) } },
    )
}

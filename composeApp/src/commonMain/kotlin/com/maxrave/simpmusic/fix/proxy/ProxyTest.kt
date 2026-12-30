/*
 * SimpMusic Fix - a personal build of SimpMusic (GPL-3.0).
 *
 * Settings › Proxy › "Test connection": opens YouTube through the app's own network stack
 * (getEngine() = AppOkHttp, which reads AppNetwork at connect time: the proxy, Secure DNS), so the
 * test goes exactly the way songs, lyrics and search go. Also asks Cloudflare's trace page which
 * country the connection leaves from, since YouTube decides by that.
 */

package com.maxrave.simpmusic.fix.proxy

import com.maxrave.ktorext.getEngine
import com.maxrave.ktorext.network.AppNetwork
import com.maxrave.logger.Logger
import com.maxrave.simpmusic.fix.recognize.FixText
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import kotlin.time.TimeSource

object ProxyTest {
    private const val TAG = "Fix/Proxy"
    private val client by lazy { HttpClient(getEngine()) }

    /** One line for the settings row, e.g. "Works · 412 ms · leaves from DE (via SOCKS 127.0.0.1:10808)". */
    suspend fun run(): String {
        AppNetwork.awaitLoaded()
        val proxy = AppNetwork.current.proxy
        val via =
            if (proxy == null) {
                FixText.t("without proxy", "بدون پروکسی")
            } else {
                FixText.t("via ${proxy.kind} ${proxy.host}:${proxy.port}", "از طریق ${proxy.kind} ${proxy.host}:${proxy.port}")
            }
        val start = TimeSource.Monotonic.markNow()
        return try {
            val code =
                withTimeout(15_000) {
                    client.get("https://www.youtube.com/generate_204").status.value
                }
            val ms = start.elapsedNow().inWholeMilliseconds
            val country =
                runCatching {
                    withTimeout(8_000) {
                        client
                            .get("https://www.cloudflare.com/cdn-cgi/trace")
                            .bodyAsText()
                            .lineSequence()
                            .firstOrNull { it.startsWith("loc=") }
                            ?.removePrefix("loc=")
                            ?.trim()
                    }
                }.getOrNull()
            Logger.i(TAG, "test: HTTP $code in $ms ms, country=$country, proxy=${proxy?.kind}")
            if (code in 200..399) {
                val where = country?.let { FixText.t(" · leaves from $it", " · خروج از $it") }.orEmpty()
                FixText.t("Works · $ms ms$where ($via)", "کار می‌کند · $ms میلی‌ثانیه$where ($via)")
            } else {
                FixText.t("YouTube answered HTTP $code ($via)", "YouTube پاسخ HTTP $code داد ($via)")
            }
        } catch (e: TimeoutCancellationException) {
            Logger.w(TAG, "test: timed out")
            FixText.t("No answer in 15 s ($via)", "در ۱۵ ثانیه پاسخی نیامد ($via)")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            val reason = listOfNotNull(e::class.simpleName, e.message).joinToString(": ").take(160)
            Logger.w(TAG, "test failed: $reason")
            FixText.t("Failed: $reason ($via)", "ناموفق: $reason ($via)")
        }
    }
}

/*
 * SimpMusic Fix - a personal build of SimpMusic (GPL-3.0).
 *
 * The desktop log-in screen's first card: "Sign in with Google in a private window" (see
 * FixDesktopSignIn / PrivateWindowSignIn), with the browser picker (Auto / found browsers / Browse…).
 * Shown only when the desktop registered an implementation.
 */

package com.maxrave.simpmusic.fix.signin

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import com.maxrave.domain.repository.BrowserCookies
import com.maxrave.logger.Logger
import com.maxrave.simpmusic.fix.recognize.FixText
import com.maxrave.simpmusic.ui.theme.typo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun FixPrivateSignInCard(
    modifier: Modifier = Modifier,
    /** Saves the account; true when YouTube accepted the cookies. */
    addAccount: suspend (BrowserCookies) -> Boolean,
    onSignedIn: suspend () -> Unit,
    onFailed: (String) -> Unit,
    /** True when YouTube still accepts the saved sign-in; checked once, 10 minutes after signing in. */
    stillSignedIn: (suspend () -> Boolean)? = null,
) {
    val impl = FixDesktopSignIn.impl ?: return
    val scope = rememberCoroutineScope()
    // Browser picker: Auto (Edge, then Chrome), any Chromium-based browser found, or Browse… for an .exe.
    var options by remember { mutableStateOf(listOf<SignInBrowserOption>()) }
    var choice by remember { mutableStateOf(impl.browserChoice()) }
    var browserLabel by remember { mutableStateOf<String?>(null) }
    var menuOpen by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) {
            options = impl.browserOptions()
            browserLabel = impl.browserName()
        }
    }
    val browser = browserLabel ?: FixText.t("the browser", "مرورگر")
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf<String?>(null) }
    val proxyNotice = remember { impl.proxyNotice() }

    Column(
        modifier =
            modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp)
                .clip(RoundedCornerShape(16.dp))
                .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = FixText.t("Sign in with Google in a private window (recommended)", "ورود با گوگل در پنجره خصوصی (پیشنهادی)"),
            style = typo().titleSmall,
        )
        Text(
            text =
                FixText.t(
                    "Opens $browser with an empty profile on Google's sign-in page, through this app's proxy. " +
                        "This computer gets its own Google session (nothing is copied from your phone). " +
                        "You can sign it out any time here or in Google Account › Security › Your devices. " +
                        "The temporary browser profile is deleted right after; the sign-in is stored encrypted for your Windows account.",
                    "$browser را با یک پروفایل خالی روی صفحه ورود گوگل باز می‌کند، از طریق پروکسی همین برنامه. " +
                        "این کامپیوتر نشست گوگل جداگانه خودش را می‌گیرد (چیزی از گوشی کپی نمی‌شود). " +
                        "هر وقت خواستید از همین‌جا یا از حساب گوگل › امنیت › دستگاه‌های شما خارجش کنید. " +
                        "پروفایل موقت مرورگر بلافاصله پاک می‌شود و ورود به‌صورت رمزگذاری‌شده برای حساب ویندوز شما ذخیره می‌شود.",
                ),
            style = typo().bodySmall,
        )
        Box {
            TextButton(onClick = { menuOpen = true }, enabled = !busy) {
                Text(
                    FixText.t("Browser: ", "مرورگر: ") + (browserLabel ?: FixText.t("none found — choose one", "پیدا نشد — یکی را انتخاب کنید")) + " ▾",
                    style = typo().bodySmall,
                )
            }
            DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                options.forEach { opt ->
                    DropdownMenuItem(
                        text = { Text((if (opt.id == choice) "✓ " else "   ") + opt.label, style = typo().bodySmall) },
                        onClick = {
                            menuOpen = false
                            if (impl.chooseBrowser(opt.id)) {
                                choice = impl.browserChoice()
                                scope.launch {
                                    withContext(Dispatchers.IO) {
                                        options = impl.browserOptions()
                                        browserLabel = impl.browserName()
                                    }
                                }
                            }
                        },
                    )
                }
            }
        }
        proxyNotice?.let { Text(text = it, style = typo().bodySmall, color = MaterialTheme.colorScheme.error) }
        status?.let { Text(text = it, style = typo().bodySmall, color = MaterialTheme.colorScheme.primary) }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (busy) {
                CircularProgressIndicator(Modifier.width(18.dp).height(18.dp), strokeWidth = 2.dp)
                TextButton(onClick = { impl.cancel() }) { Text(FixText.t("Cancel", "لغو")) }
            } else {
                Button(enabled = browserLabel != null, onClick = {
                    busy = true
                    status = null
                    scope.launch {
                        try {
                            val cookies = impl.signIn { status = it }
                            if (cookies == null) {
                                status = FixText.t("Sign-in window closed before signing in.", "پنجره ورود قبل از ورود بسته شد.")
                            } else if (addAccount(cookies)) {
                                status = null
                                stillSignedIn?.let { FixSignInWatch.start(it) }
                                onSignedIn()
                            } else {
                                status = FixText.t("YouTube did not accept this sign-in. Try again.", "یوتیوب این ورود را نپذیرفت. دوباره امتحان کنید.")
                                onFailed(status.orEmpty())
                            }
                        } catch (e: CancellationException) {
                            impl.cancel()
                            throw e
                        } catch (e: Exception) {
                            Logger.e("Fix/SignIn", "private-window sign-in failed", e)
                            status = FixText.t("Couldn't sign in: ${e.message}", "ورود ممکن نشد: ${e.message}")
                            onFailed(status.orEmpty())
                        } finally {
                            busy = false
                        }
                    }
                }) { Text(FixText.t("Sign in with Google", "ورود با گوگل")) }
            }
        }
    }
}

/**
 * One check, 10 minutes after a private-window sign-in, that YouTube still accepts the cookies: if
 * Google had bound them to the browser's device key (DBSC), they would stop working by then. Result
 * only in the log (Fix/SignIn), for diagnostics.
 */
private object FixSignInWatch {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var job: Job? = null

    fun start(check: suspend () -> Boolean) {
        job?.cancel()
        job =
            scope.launch {
                delay(10L * 60 * 1000)
                val ok = runCatching { check() }.getOrDefault(false)
                if (ok) {
                    Logger.i("Fix/SignIn", "10 min after the private-window sign-in: YouTube still accepts it")
                } else {
                    Logger.w("Fix/SignIn", "10 min after the private-window sign-in: YouTube no longer accepts it (bound session or signed out)")
                }
            }
    }
}

/*
 * SimpMusic Fix - a personal build of SimpMusic (GPL-3.0).
 *
 * The desktop log-in screen's "Sign in with Lemon" card (see LemonSignIn in FixDesktopSignIn.kt and
 * LemonHandoffReceiver on the desktop). Shown only when the desktop registered the receiver.
 */

package com.maxrave.simpmusic.fix.signin

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.maxrave.domain.repository.BrowserCookies
import com.maxrave.logger.Logger
import com.maxrave.simpmusic.fix.recognize.FixText
import com.maxrave.simpmusic.ui.theme.typo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun FixLemonSignInCard(
    modifier: Modifier = Modifier,
    /** Saves the account; true when YouTube accepted the cookies. */
    addAccount: suspend (BrowserCookies) -> Boolean,
    onSignedIn: suspend () -> Unit,
    onFailed: (String) -> Unit,
) {
    val lemon = FixDesktopSignIn.lemon ?: return
    val scope = rememberCoroutineScope()
    var found by remember { mutableStateOf(true) }
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf<String?>(null) }
    var pairing by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) { found = withContext(Dispatchers.IO) { lemon.lemonFound() } }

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
        Text(text = FixText.t("Sign in with Lemon", "ورود با لمون"), style = typo().titleSmall)
        Text(
            text =
                FixText.t(
                    "Lemon opens a private, temporary window through its own proxy. Sign in to Google there and press " +
                        "\"Send to SimpMusic\": Lemon encrypts the YouTube sign-in with a one-time code and hands it to this app " +
                        "on this computer only (127.0.0.1). The code works once and expires in minutes; nothing comes from your phone.",
                    "لمون یک پنجره خصوصی و موقت با پروکسی خودش باز می‌کند. آنجا وارد گوگل شوید و «ارسال به SimpMusic» را بزنید: " +
                        "لمون ورود یوتیوب را با یک کد یک‌بارمصرف رمزگذاری می‌کند و فقط روی همین کامپیوتر (127.0.0.1) به این برنامه می‌دهد. " +
                        "کد فقط یک بار کار می‌کند و چند دقیقه بعد باطل می‌شود؛ چیزی از گوشی نمی‌آید.",
                ),
            style = typo().bodySmall,
        )
        pairing?.let { text ->
            Text(
                text =
                    FixText.t(
                        "Lemon wasn't found on this computer. Open Lemon › Settings › SimpMusic › \"Sign in for SimpMusic\" and paste this:",
                        "لمون روی این کامپیوتر پیدا نشد. لمون را باز کنید › تنظیمات › SimpMusic › «ورود برای SimpMusic» و این را بچسبانید:",
                    ),
                style = typo().bodySmall,
            )
            SelectionContainer {
                Text(text = text, style = typo().bodySmall, fontFamily = FontFamily.Monospace, color = MaterialTheme.colorScheme.primary)
            }
            TextButton(onClick = { lemon.copy(text) }) { Text(FixText.t("Copy", "کپی"), style = typo().bodySmall) }
        }
        status?.let { Text(text = it, style = typo().bodySmall, color = MaterialTheme.colorScheme.primary) }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (busy) {
                CircularProgressIndicator(Modifier.width(18.dp).height(18.dp), strokeWidth = 2.dp)
                TextButton(onClick = { lemon.cancel() }) { Text(FixText.t("Cancel", "لغو")) }
            } else {
                Button(onClick = {
                    busy = true
                    status = null
                    pairing = null
                    scope.launch {
                        try {
                            val cookies = lemon.signIn(onStatus = { status = it }, onPairing = { pairing = it })
                            pairing = null
                            if (cookies == null) {
                                if (status == null) status = FixText.t("Stopped before Lemon sent a sign-in.", "قبل از اینکه لمون ورود را بفرستد متوقف شد.")
                            } else if (addAccount(cookies)) {
                                status = null
                                onSignedIn()
                            } else {
                                status = FixText.t("YouTube did not accept this sign-in. Try again.", "یوتیوب این ورود را نپذیرفت. دوباره امتحان کنید.")
                                onFailed(status.orEmpty())
                            }
                        } catch (e: CancellationException) {
                            lemon.cancel()
                            throw e
                        } catch (e: Exception) {
                            Logger.e("Fix/SignIn", "Lemon sign-in failed: ${e::class.simpleName}")
                            status = FixText.t("Couldn't sign in with Lemon: ${e.message}", "ورود با لمون ممکن نشد: ${e.message}")
                            onFailed(status.orEmpty())
                        } finally {
                            busy = false
                        }
                    }
                }) { Text(FixText.t("Sign in with Lemon", "ورود با لمون")) }
                if (!found) {
                    TextButton(onClick = { if (lemon.browseForLemon()) found = true }) {
                        Text(FixText.t("Find lemon.exe…", "پیدا کردن lemon.exe…"), style = typo().bodySmall)
                    }
                }
            }
        }
    }
}

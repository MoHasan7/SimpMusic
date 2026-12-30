/*
 * SimpMusic Fix - a personal build of SimpMusic (GPL-3.0).
 *
 * "Sign in with Google in a private window" on the desktop app: a separate Google session that
 * belongs to this computer only (it shows in Google Account > Security > Your devices and can be
 * signed out there), never a copy of the phone's. The desktop sets [impl] at startup
 * (composeApp/src/jvmMain/.../fix/signin/PrivateWindowSignIn.kt); elsewhere it stays null and the
 * button is not shown.
 */

package com.maxrave.simpmusic.fix.signin

import com.maxrave.domain.repository.BrowserCookies

/** A browser the private sign-in window can open (see SignInBrowsers on the desktop). */
data class SignInBrowserOption(
    /** "auto", "edge", "chrome", ..., "custom", or "browse" for the "Browse…" entry. */
    val id: String,
    val label: String,
)

interface DesktopSignIn {
    /** Name of the browser that will open, e.g. "Microsoft Edge"; null when none was found. */
    fun browserName(): String?

    /** "Auto (…)", every Chromium-based browser found, the picked program if any, and "Browse…". */
    fun browserOptions(): List<SignInBrowserOption> = emptyList()

    /** The saved choice's id ("auto" when none was made). */
    fun browserChoice(): String = "auto"

    /** Saves the choice; for "browse" opens a file dialog first. Returns false when nothing changed. */
    fun chooseBrowser(id: String): Boolean = false

    /**
     * Opens a fresh, empty browser profile on Google's sign-in page and returns the YouTube cookies
     * once the user is signed in (or null if they closed the window first). The temporary profile is
     * deleted before this returns. [onStatus] gets short progress lines for the screen.
     */
    suspend fun signIn(onStatus: (String) -> Unit): BrowserCookies?

    /** Closes the sign-in window and gives up. */
    fun cancel()

    /**
     * A warning to show on the sign-in card before the window opens, about the app's proxy (a SOCKS
     * proxy with a password, which browsers can't use; an HTTP proxy with a password, which the browser
     * asks for itself), or null when there is nothing to say.
     */
    fun proxyNotice(): String?
}

/**
 * "Sign in with Lemon": Lemon (the user's own browser, github.com/MoHasan7/lemon) signs in to Google in
 * a private profile and hands the YouTube cookies to this app over 127.0.0.1, encrypted with a one-time
 * code (protocol SMLH1, docs/lemon-handoff.md). Nothing comes from the phone; nothing leaves this computer.
 */
interface LemonSignIn {
    /** True when lemon.exe was found (installed or remembered), so the app can start it itself. */
    fun lemonFound(): Boolean

    /**
     * Opens the one-time receiver and starts Lemon with the port and code (or, without Lemon, leaves
     * it to the user: [onPairing] gets the "SMLH1:<port>:<code>" text to paste into Lemon). Returns the
     * cookies once Lemon sent them, or null on cancel / expiry / too many wrong attempts.
     */
    suspend fun signIn(
        onStatus: (String) -> Unit,
        onPairing: (String) -> Unit,
    ): BrowserCookies?

    fun cancel()

    /** Puts [text] on the clipboard. */
    fun copy(text: String)

    /** Lets the user pick lemon.exe; true when one was picked. */
    fun browseForLemon(): Boolean
}

object FixDesktopSignIn {
    var impl: DesktopSignIn? = null
    var lemon: LemonSignIn? = null
}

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

interface DesktopSignIn {
    /** Name of the browser that will open, e.g. "Microsoft Edge"; null when none was found. */
    fun browserName(): String?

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

object FixDesktopSignIn {
    var impl: DesktopSignIn? = null
}

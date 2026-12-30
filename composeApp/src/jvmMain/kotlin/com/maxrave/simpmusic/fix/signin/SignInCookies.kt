/*
 * SimpMusic Fix - a personal build of SimpMusic (GPL-3.0).
 *
 * Turns a cookie jar read from a sign-in browser (the private window over DevTools, or Lemon's
 * handoff) into what the app's normal sign-in stores: the Cookie header for music.youtube.com and a
 * Netscape cookie file (youtube.com + google.com) for yt-dlp-style consumers. Both end up DPAPI-sealed
 * by SettingsViewModel.addAccount (core patches 09/10).
 */

package com.maxrave.simpmusic.fix.signin

import com.maxrave.domain.repository.BrowserCookies

internal fun toBrowserCookies(all: List<HandoffCookie>): BrowserCookies {
    fun host(c: HandoffCookie) = c.domain.trimStart('.').lowercase()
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

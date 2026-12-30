/*
 * SimpMusic Fix - a personal build of SimpMusic (GPL-3.0).
 *
 * Platform side of the proxy probe (see ProxyProbeIo): not built for iOS yet, so the probe answers null and the
 * settings fall back to the type chosen by hand.
 */

package com.maxrave.simpmusic.fix.proxy

internal actual suspend fun probeProxyPort(
    host: String,
    port: Int,
    user: String,
    pass: String,
): ProxyProbe? = null

internal actual suspend fun isProxyPortOpen(
    host: String,
    port: Int,
): Boolean? = null

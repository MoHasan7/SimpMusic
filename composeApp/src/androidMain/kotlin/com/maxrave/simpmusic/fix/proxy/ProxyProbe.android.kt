/*
 * SimpMusic Fix - a personal build of SimpMusic (GPL-3.0).
 *
 * Platform side of the proxy probe (see ProxyProbeIo).
 */

package com.maxrave.simpmusic.fix.proxy

internal actual suspend fun probeProxyPort(
    host: String,
    port: Int,
    user: String,
    pass: String,
): ProxyProbe? = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { ProxyProbeIo.probe(host, port, user, pass) }

internal actual suspend fun isProxyPortOpen(
    host: String,
    port: Int,
): Boolean? = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { ProxyProbeIo.tcpOpen(host, port) }

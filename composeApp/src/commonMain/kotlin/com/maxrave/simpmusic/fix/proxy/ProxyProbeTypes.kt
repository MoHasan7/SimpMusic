/*
 * SimpMusic Fix - a personal build of SimpMusic (GPL-3.0).
 *
 * What a proxy port answered (ProxyProbeIo on Android / desktop). Pure Kotlin, no dependencies, so CI
 * compiles it together with ProxyProbeIo.kt and fix/ci/ProxyProbeCheck.kt.
 */

package com.maxrave.simpmusic.fix.proxy

enum class ProbeState {
    /** The port does not speak this protocol. */
    NONE,

    /** It speaks it but wants a (different) username and password. */
    NEEDS_AUTH,

    /** It speaks it and opened a tunnel to www.youtube.com:443. */
    OK,

    /** It speaks it, but could not reach YouTube (upstream down, blocked, timed out). */
    FAILED,
}

data class ProxyProbe(
    /** Something accepted a TCP connection on the port. */
    val open: Boolean,
    val socks: ProbeState,
    val http: ProbeState,
) {
    /**
     * The type to use: whichever reached YouTube (SOCKS5 first when both did: names are resolved by the
     * proxy, and every client in the app supports it), else whichever the port speaks; null when neither.
     */
    val best: ProxyLinkKind?
        get() =
            when {
                socks == ProbeState.OK -> ProxyLinkKind.SOCKS
                http == ProbeState.OK -> ProxyLinkKind.HTTP
                socks != ProbeState.NONE -> ProxyLinkKind.SOCKS
                http != ProbeState.NONE -> ProxyLinkKind.HTTP
                else -> null
            }
}

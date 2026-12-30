// SimpMusic Fix CI: checks ProxyProbeIo (composeApp/src/jvmMain/.../fix/proxy/ProxyProbeIo.kt) against real
// local proxy ports. Compiled with kotlinc together with ProxyProbeTypes.kt and ProxyProbeIo.kt.
//
// Usage: ProxyProbeCheck <port>:<expect> ...   expect = mixed | socks | http | closed
//   mixed  -> both SOCKS5 and HTTP spoken (OK or FAILED, i.e. not NONE), best = SOCKS
//   socks  -> SOCKS5 spoken, HTTP not;  http -> HTTP spoken, SOCKS5 not;  closed -> nothing listening
// Exits 1 on the first wrong answer. Reaching YouTube (OK vs FAILED) is printed, not required.

import com.maxrave.simpmusic.fix.proxy.ProbeState
import com.maxrave.simpmusic.fix.proxy.ProxyLinkKind
import com.maxrave.simpmusic.fix.proxy.ProxyProbeIo
import kotlin.system.exitProcess

fun main(args: Array<String>) {
    var failed = 0
    for (arg in args) {
        val port = arg.substringBefore(':').toInt()
        val expect = arg.substringAfter(':')
        val p = ProxyProbeIo.probe("127.0.0.1", port)
        val socks = p.socks != ProbeState.NONE
        val http = p.http != ProbeState.NONE
        val good =
            when (expect) {
                "mixed" -> p.open && socks && http && p.best == ProxyLinkKind.SOCKS
                "socks" -> p.open && socks && !http && p.best == ProxyLinkKind.SOCKS
                "http" -> p.open && !socks && http && p.best == ProxyLinkKind.HTTP
                "closed" -> !p.open && p.best == null
                else -> false
            }
        println("${if (good) "ok  " else "FAIL"} 127.0.0.1:$port want $expect -> $p best=${p.best}")
        if (!good) failed++
    }
    if (failed > 0) exitProcess(1)
    println("all proxy-probe cases passed")
}

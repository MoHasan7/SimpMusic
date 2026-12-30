// SimpMusic Fix CI: checks ProxyLink.parse (composeApp/.../fix/proxy/ProxyLink.kt) on fixed cases.
// Compiled with kotlinc together with ProxyLink.kt; exits 1 on the first wrong answer.

import com.maxrave.simpmusic.fix.proxy.ProxyLink
import com.maxrave.simpmusic.fix.proxy.ProxyLinkKind
import com.maxrave.simpmusic.fix.proxy.ProxyLinkResult
import kotlin.system.exitProcess

fun main() {
    var failed = 0

    fun ok(
        input: String,
        kind: ProxyLinkKind,
        host: String,
        port: Int,
        user: String = "",
        pass: String = "",
    ) {
        val r = ProxyLink.parse(input)
        val want = ProxyLinkResult.Ok(kind, host, port, user, pass)
        if (r != want) {
            println("FAIL $input -> $r (want $want)")
            failed++
        } else {
            println("ok   $input")
        }
    }

    fun mt(input: String) {
        val r = ProxyLink.parse(input)
        if (r != ProxyLinkResult.MtProto) {
            println("FAIL $input -> $r (want MtProto)")
            failed++
        } else {
            println("ok   $input (MTProto refused)")
        }
    }

    fun bad(input: String) {
        val r = ProxyLink.parse(input)
        if (r !is ProxyLinkResult.Invalid) {
            println("FAIL $input -> $r (want Invalid)")
            failed++
        } else {
            println("ok   $input (invalid: ${r.reason})")
        }
    }

    ok("tg://socks?server=1.2.3.4&port=1080", ProxyLinkKind.SOCKS, "1.2.3.4", 1080)
    ok("tg://socks?server=proxy.example.com&port=443&user=ali&pass=p%40ss", ProxyLinkKind.SOCKS, "proxy.example.com", 443, "ali", "p@ss")
    ok("https://t.me/socks?server=5.6.7.8&port=9050&user=u&pass=v", ProxyLinkKind.SOCKS, "5.6.7.8", 9050, "u", "v")
    ok("t.me/socks?server=5.6.7.8&port=9050", ProxyLinkKind.SOCKS, "5.6.7.8", 9050)
    ok("socks5://127.0.0.1:10808", ProxyLinkKind.SOCKS, "127.0.0.1", 10808)
    ok("socks5h://user:pa%3Ass@10.0.0.2:1080/", ProxyLinkKind.SOCKS, "10.0.0.2", 1080, "user", "pa:ss")
    ok("http://127.0.0.1:10809", ProxyLinkKind.HTTP, "127.0.0.1", 10809)
    ok("https://a:b@host.example:8443", ProxyLinkKind.HTTP, "host.example", 8443, "a", "b")
    ok("  127.0.0.1:2080  ", ProxyLinkKind.SOCKS, "127.0.0.1", 2080)
    ok("1.2.3.4:1080:ali:secret", ProxyLinkKind.SOCKS, "1.2.3.4", 1080, "ali", "secret")
    ok("socks5://[2001:db8::1]:1080", ProxyLinkKind.SOCKS, "2001:db8::1", 1080)
    ok("[::1]:1080", ProxyLinkKind.SOCKS, "::1", 1080)
    // Local (loopback) proxies such as v2rayN / Lemon's 127.0.0.1:10810 must be accepted.
    ok("127.0.0.1:10810", ProxyLinkKind.SOCKS, "127.0.0.1", 10810)
    ok("socks5://127.0.0.1:10810", ProxyLinkKind.SOCKS, "127.0.0.1", 10810)
    ok("http://127.0.0.1:10810", ProxyLinkKind.HTTP, "127.0.0.1", 10810)
    ok("localhost:10810", ProxyLinkKind.SOCKS, "localhost", 10810)
    ok("socks5h://localhost:10810/", ProxyLinkKind.SOCKS, "localhost", 10810)
    ok("http://[::1]:10810", ProxyLinkKind.HTTP, "::1", 10810)
    ok("tg://socks?server=127.0.0.1&port=10810", ProxyLinkKind.SOCKS, "127.0.0.1", 10810)
    mt("tg://proxy?server=1.2.3.4&port=443&secret=ee0123456789abcdef")
    mt("https://t.me/proxy?server=1.2.3.4&port=443&secret=dd00")
    bad("")
    bad("hello")
    bad("tg://socks?server=1.2.3.4")
    bad("socks5://1.2.3.4")
    bad("socks5://1.2.3.4:99999")
    bad("vmess://abc")
    bad("tg://resolve?domain=foo")

    if (failed > 0) {
        println("$failed case(s) failed")
        exitProcess(1)
    }
    println("all proxy-link cases passed")
}

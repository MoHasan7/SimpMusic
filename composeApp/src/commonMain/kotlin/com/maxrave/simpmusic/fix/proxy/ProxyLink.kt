/*
 * SimpMusic Fix - a personal build of SimpMusic (GPL-3.0).
 *
 * "Paste proxy link": turns the proxy links people share (Telegram's tg://socks and t.me/socks,
 * socks5://, http://, or plain host:port) into the app's own proxy settings.
 *
 * Pure Kotlin with no dependencies, so CI compiles it on its own and checks it with
 * fix/ci/ProxyLinkCheck.kt before every desktop build.
 *
 * MTProto links (tg://proxy?secret=..., t.me/proxy) are recognised and refused with a clear reason:
 * MTProto is Telegram's own protocol and only reaches Telegram's servers, so no other app can send
 * its traffic through one.
 */

package com.maxrave.simpmusic.fix.proxy

enum class ProxyLinkKind { HTTP, SOCKS }

sealed class ProxyLinkResult {
    data class Ok(
        val kind: ProxyLinkKind,
        val host: String,
        val port: Int,
        val username: String = "",
        val password: String = "",
    ) : ProxyLinkResult()

    /** A Telegram MTProto proxy: works only inside Telegram. */
    data object MtProto : ProxyLinkResult()

    data class Invalid(
        val reason: String,
    ) : ProxyLinkResult()
}

object ProxyLink {
    fun parse(input: String): ProxyLinkResult {
        val text = input.trim().trim('"', '\'', '<', '>')
        if (text.isEmpty()) return ProxyLinkResult.Invalid("empty")
        val lower = text.lowercase()

        // Telegram links: tg://socks?server=..&port=..&user=..&pass=..  /  https://t.me/socks?...
        val tgPrefixes = listOf("tg://", "https://t.me/", "http://t.me/", "t.me/", "https://telegram.me/", "http://telegram.me/")
        tgPrefixes.firstOrNull { lower.startsWith(it) }?.let { prefix ->
            val rest = text.substring(prefix.length)
            val kind = rest.substringBefore('?').trimEnd('/').lowercase()
            val q = query(rest.substringAfter('?', ""))
            return when (kind) {
                "proxy" -> ProxyLinkResult.MtProto
                "socks", "http" -> {
                    if (q.containsKey("secret")) return ProxyLinkResult.MtProto
                    val host = q["server"].orEmpty()
                    val port = q["port"]?.toIntOrNull()
                    build(
                        if (kind == "http") ProxyLinkKind.HTTP else ProxyLinkKind.SOCKS,
                        host,
                        port,
                        q["user"].orEmpty(),
                        q["pass"].orEmpty(),
                    )
                }
                else -> ProxyLinkResult.Invalid("unknown Telegram link")
            }
        }

        // scheme://[user[:pass]@]host:port[/...]
        val schemeEnd = text.indexOf("://")
        if (schemeEnd > 0) {
            val kind =
                when (text.substring(0, schemeEnd).lowercase()) {
                    "socks", "socks5", "socks5h", "socks4", "socks4a" -> ProxyLinkKind.SOCKS
                    "http", "https" -> ProxyLinkKind.HTTP
                    else -> return ProxyLinkResult.Invalid("unsupported scheme")
                }
            val authority = text.substring(schemeEnd + 3).substringBefore('/').substringBefore('?').substringBefore('#')
            val at = authority.lastIndexOf('@')
            val (user, pass) =
                if (at >= 0) {
                    val cred = authority.substring(0, at)
                    decode(cred.substringBefore(':')) to decode(cred.substringAfter(':', ""))
                } else {
                    "" to ""
                }
            val hostPort = if (at >= 0) authority.substring(at + 1) else authority
            val (host, port) = splitHostPort(hostPort) ?: return ProxyLinkResult.Invalid("missing port")
            return build(kind, host, port, user, pass)
        }

        // host:port or host:port:user:pass (SOCKS5, the usual meaning of a bare line)
        if (text.startsWith("[")) {
            val (host, port) = splitHostPort(text) ?: return ProxyLinkResult.Invalid("missing port")
            return build(ProxyLinkKind.SOCKS, host, port, "", "")
        }
        val parts = text.split(':')
        return when (parts.size) {
            2 -> build(ProxyLinkKind.SOCKS, parts[0], parts[1].toIntOrNull(), "", "")
            4 -> build(ProxyLinkKind.SOCKS, parts[0], parts[1].toIntOrNull(), parts[2], parts[3])
            else -> ProxyLinkResult.Invalid("not a proxy link")
        }
    }

    private fun build(
        kind: ProxyLinkKind,
        hostRaw: String,
        port: Int?,
        user: String,
        pass: String,
    ): ProxyLinkResult {
        val host = hostRaw.trim().trim('[', ']')
        if (host.isEmpty() || host.any { it.isWhitespace() || it == '/' || it == '@' }) return ProxyLinkResult.Invalid("bad host")
        if (port == null || port !in 1..65535) return ProxyLinkResult.Invalid("bad port")
        return ProxyLinkResult.Ok(kind, host, port, user, pass)
    }

    private fun splitHostPort(s: String): Pair<String, Int?>? {
        if (s.startsWith("[")) {
            val end = s.indexOf(']')
            if (end < 0) return null
            val host = s.substring(1, end)
            val port = s.substring(end + 1).removePrefix(":").toIntOrNull() ?: return null
            return host to port
        }
        val i = s.lastIndexOf(':')
        if (i <= 0) return null
        return s.substring(0, i) to s.substring(i + 1).toIntOrNull()
    }

    private fun query(q: String): Map<String, String> =
        q
            .split('&')
            .filter { it.isNotEmpty() }
            .associate { decode(it.substringBefore('=')).lowercase() to decode(it.substringAfter('=', "")) }

    /** Percent-decoding (UTF-8) and '+' as space, enough for proxy links. */
    private fun decode(s: String): String {
        if ('%' !in s && '+' !in s) return s
        val out = ArrayList<Byte>(s.length)
        var i = 0
        while (i < s.length) {
            val c = s[i]
            when {
                c == '+' -> {
                    out.add(' '.code.toByte())
                    i++
                }
                c == '%' && i + 2 < s.length -> {
                    val v = s.substring(i + 1, i + 3).toIntOrNull(16)
                    if (v != null) {
                        out.add(v.toByte())
                        i += 3
                    } else {
                        out.add(c.code.toByte())
                        i++
                    }
                }
                else -> {
                    c.toString().encodeToByteArray().forEach { out.add(it) }
                    i++
                }
            }
        }
        return out.toByteArray().decodeToString()
    }
}

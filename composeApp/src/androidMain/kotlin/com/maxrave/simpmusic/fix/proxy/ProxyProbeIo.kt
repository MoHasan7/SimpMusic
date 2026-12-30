/*
 * SimpMusic Fix - a personal build of SimpMusic (GPL-3.0).
 *
 * Asks a proxy port which protocols it speaks, the way v2rayN / v2rayNG / Lemon "mixed" local ports
 * answer both: a SOCKS5 greeting + CONNECT, and an HTTP CONNECT, each to www.youtube.com:443 on its
 * own connection. Only the tunnel is opened (no TLS, nothing sent through it), so this says whether
 * the proxy reached YouTube, not how fast.
 *
 * Plain JVM (java.net only, never through any proxy), so CI compiles it alone and checks it against a
 * real Xray mixed port (fix/ci/ProxyProbeCheck.kt). Identical copy of composeApp/src/jvmMain/.../fix/proxy/ProxyProbeIo.kt (keep both the same).
 */

package com.maxrave.simpmusic.fix.proxy

import java.io.DataInputStream
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.util.Base64

internal object ProxyProbeIo {
    private const val TARGET_HOST = "www.youtube.com"
    private const val TARGET_PORT = 443
    private const val CONNECT_MS = 1500
    private const val READ_MS = 6000

    fun probe(
        host: String,
        port: Int,
        user: String = "",
        pass: String = "",
    ): ProxyProbe {
        if (!tcpOpen(host, port)) return ProxyProbe(open = false, socks = ProbeState.NONE, http = ProbeState.NONE)
        return ProxyProbe(open = true, socks = socks5(host, port, user, pass), http = httpConnect(host, port, user, pass))
    }

    fun tcpOpen(
        host: String,
        port: Int,
    ): Boolean =
        try {
            open(host, port).close()
            true
        } catch (e: Exception) {
            false
        }

    private fun open(
        host: String,
        port: Int,
    ): Socket =
        Socket(Proxy.NO_PROXY).apply {
            soTimeout = READ_MS
            tcpNoDelay = true
            connect(InetSocketAddress(host, port), CONNECT_MS)
        }

    private fun socks5(
        host: String,
        port: Int,
        user: String,
        pass: String,
    ): ProbeState {
        val s =
            try {
                open(host, port)
            } catch (e: Exception) {
                return ProbeState.NONE
            }
        s.use {
            val out = s.getOutputStream()
            val input = DataInputStream(s.getInputStream())
            val creds = user.isNotEmpty() || pass.isNotEmpty()
            // Phase 1: greeting. Anything but a SOCKS5 answer means the port does not speak SOCKS5.
            val method =
                try {
                    out.write(if (creds) byteArrayOf(5, 2, 0, 2) else byteArrayOf(5, 1, 0))
                    out.flush()
                    val reply = ByteArray(2)
                    input.readFully(reply)
                    if (reply[0].toInt() != 5) return ProbeState.NONE
                    reply[1].toInt() and 0xff
                } catch (e: Exception) {
                    return ProbeState.NONE
                }
            try {
                when (method) {
                    0 -> Unit
                    2 -> {
                        if (!creds) return ProbeState.NEEDS_AUTH
                        val u = user.encodeToByteArray()
                        val p = pass.encodeToByteArray()
                        out.write(byteArrayOf(1, u.size.toByte()) + u + byteArrayOf(p.size.toByte()) + p)
                        out.flush()
                        val auth = ByteArray(2)
                        input.readFully(auth)
                        if (auth[1].toInt() != 0) return ProbeState.NEEDS_AUTH
                    }
                    else -> return ProbeState.NEEDS_AUTH
                }
                // Phase 2: CONNECT www.youtube.com:443 by name (the proxy resolves it).
                val name = TARGET_HOST.encodeToByteArray()
                out.write(
                    byteArrayOf(5, 1, 0, 3, name.size.toByte()) + name +
                        byteArrayOf((TARGET_PORT shr 8).toByte(), (TARGET_PORT and 0xff).toByte()),
                )
                out.flush()
                val head = ByteArray(2)
                input.readFully(head)
                return if (head[0].toInt() == 5 && head[1].toInt() == 0) ProbeState.OK else ProbeState.FAILED
            } catch (e: Exception) {
                return ProbeState.FAILED
            }
        }
    }

    private fun httpConnect(
        host: String,
        port: Int,
        user: String,
        pass: String,
    ): ProbeState {
        val s =
            try {
                open(host, port)
            } catch (e: Exception) {
                return ProbeState.NONE
            }
        s.use {
            val request =
                buildString {
                    append("CONNECT $TARGET_HOST:$TARGET_PORT HTTP/1.1\r\n")
                    append("Host: $TARGET_HOST:$TARGET_PORT\r\n")
                    if (user.isNotEmpty() || pass.isNotEmpty()) {
                        val token = Base64.getEncoder().encodeToString("$user:$pass".encodeToByteArray())
                        append("Proxy-Authorization: Basic $token\r\n")
                    }
                    append("\r\n")
                }
            val line =
                try {
                    s.getOutputStream().apply {
                        write(request.encodeToByteArray())
                        flush()
                    }
                    readLine(s.getInputStream())
                } catch (e: Exception) {
                    null
                } ?: return ProbeState.NONE
            if (!line.startsWith("HTTP/")) return ProbeState.NONE
            val code = line.split(' ').getOrNull(1)?.toIntOrNull() ?: return ProbeState.FAILED
            return when (code) {
                in 200..299 -> ProbeState.OK
                407 -> ProbeState.NEEDS_AUTH
                else -> ProbeState.FAILED
            }
        }
    }

    /** First line of the answer (up to 256 bytes), without the line break; null when nothing came. */
    private fun readLine(input: InputStream): String? {
        val sb = StringBuilder()
        while (sb.length < 256) {
            val b = input.read()
            if (b < 0) break
            if (b == '\n'.code) break
            if (b != '\r'.code) sb.append(b.toChar())
        }
        return sb.toString().takeIf { it.isNotEmpty() }
    }
}

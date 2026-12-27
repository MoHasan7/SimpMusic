/*
 * SimpMusic Fix - a personal build of SimpMusic (GPL-3.0).
 *
 * Applies a SimpMusic Fix delta patch (made by fix/ci/make_delta.py) to the installed base.apk.
 * Plain Kotlin/JVM (java.io + java.util.zip only, nothing from Android), so CI compiles this very
 * file with kotlinc and replays every published patch with it before a release goes out.
 *
 * Format 1, b"SMFXDLT1": 0x01 COPY <u64 off> <u64 len>, 0x02 DATA <u64 len> <bytes>, 0x00 END.
 * Format 2, b"SMFXDLT2", adds:
 *   0x03 ZDATA   <u64 raw len> <u64 zlib len> <zlib stream>
 *   0x04 INFLATE <u64 old data off> <u64 old compressed size> <u64 raw size>
 *   0x05 BSDIFF  <u64 src off> <u64 src csize> <u8 src method 0|8> <u64 src raw size>
 *                <u64 new len> <u64 ctrl zlen> <u64 diff zlen> <u64 extra zlen> <ctrl> <diff> <extra>
 * All numbers big-endian; bsdiff control triples use bsdiff's own int64 coding (little-endian
 * magnitude, sign in the top bit of the last byte).
 */

package com.maxrave.simpmusic.fix.update

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream

object FixDeltaApplier {
    class Stats(
        var ops: Int = 0,
        var copied: Long = 0,
        var shipped: Long = 0,
        var inflated: Long = 0,
        var bsdiffed: Long = 0,
    ) {
        override fun toString() =
            "ops=$ops copied=$copied shipped=$shipped inflated=$inflated bsdiff=$bsdiffed"
    }

    /** Rebuilds [out] from [base] and [patch]. [check] is called often; throw from it to stop. */
    fun apply(
        base: File,
        patch: File,
        out: File,
        check: () -> Unit = {},
    ): Stats {
        val st = Stats()
        RandomAccessFile(base, "r").use { old ->
            DataInputStream(BufferedInputStream(patch.inputStream(), 256 * 1024)).use { input ->
                BufferedOutputStream(out.outputStream(), 256 * 1024).use { output ->
                    val magic = ByteArray(8)
                    input.readFully(magic)
                    val v2 =
                        when (String(magic, Charsets.US_ASCII)) {
                            "SMFXDLT1" -> false
                            "SMFXDLT2" -> true
                            else -> error("not a SimpMusic Fix delta")
                        }
                    val buf = ByteArray(256 * 1024)
                    loop@ while (true) {
                        check()
                        val op = input.readUnsignedByte()
                        st.ops++
                        when {
                            op == 0 -> break@loop
                            op == 1 -> {
                                val off = input.readLong()
                                val len = input.readLong()
                                copyFrom(old, off, len, output, buf)
                                st.copied += len
                            }
                            op == 2 -> {
                                val len = input.readLong()
                                copyStream(input, len, output, buf)
                                st.shipped += len
                            }
                            v2 && op == 3 -> {
                                val raw = input.readLong()
                                val zlen = input.readLong()
                                val z = readBytes(input, zlen)
                                val n = InflaterInputStream(ByteArrayInputStream(z)).use { copyAll(it, output, buf) }
                                if (n != raw) error("ZDATA gave $n bytes, expected $raw")
                                st.shipped += raw
                            }
                            v2 && op == 4 -> {
                                val off = input.readLong()
                                val csize = input.readLong()
                                val raw = input.readLong()
                                val n = inflateEntry(old, off, csize).use { copyAll(it, output, buf) }
                                if (n != raw) error("INFLATE gave $n bytes, expected $raw")
                                st.inflated += raw
                            }
                            v2 && op == 5 -> {
                                val off = input.readLong()
                                val csize = input.readLong()
                                val method = input.readUnsignedByte()
                                val raw = input.readLong()
                                val src = readEntry(old, off, csize, method, raw)
                                val newLen = input.readLong()
                                val cl = input.readLong()
                                val dl = input.readLong()
                                val el = input.readLong()
                                val ctrl = inflate(readBytes(input, cl))
                                val dz = readBytes(input, dl)
                                val ez = readBytes(input, el)
                                bspatch(src, ctrl, dz, ez, newLen, output, check)
                                st.bsdiffed += newLen
                            }
                            else -> error("bad op $op")
                        }
                    }
                }
            }
        }
        return st
    }

    private fun readBytes(
        input: DataInputStream,
        len: Long,
    ): ByteArray {
        if (len < 0 || len > Int.MAX_VALUE) error("bad length $len")
        val b = ByteArray(len.toInt())
        input.readFully(b)
        return b
    }

    private fun inflate(z: ByteArray): ByteArray = InflaterInputStream(ByteArrayInputStream(z)).use { it.readBytes() }

    private fun copyFrom(
        old: RandomAccessFile,
        off: Long,
        len: Long,
        output: OutputStream,
        buf: ByteArray,
    ) {
        old.seek(off)
        var left = len
        while (left > 0) {
            val n = old.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
            if (n < 0) error("base APK ended early")
            output.write(buf, 0, n)
            left -= n
        }
    }

    private fun copyStream(
        input: InputStream,
        len: Long,
        output: OutputStream,
        buf: ByteArray,
    ) {
        var left = len
        while (left > 0) {
            val n = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
            if (n < 0) error("patch ended early")
            output.write(buf, 0, n)
            left -= n
        }
    }

    private fun copyAll(
        input: InputStream,
        output: OutputStream,
        buf: ByteArray,
    ): Long {
        var total = 0L
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            output.write(buf, 0, n)
            total += n
        }
        return total
    }

    /** The old APK's raw deflate data for one entry, as an inflating stream. */
    private fun inflateEntry(
        old: RandomAccessFile,
        off: Long,
        csize: Long,
    ): InputStream {
        val bytes = ByteArray(csize.toInt())
        old.seek(off)
        old.readFully(bytes)
        // A raw deflate stream (nowrap) needs one dummy byte at the end for java.util.zip.Inflater.
        val padded = bytes.copyOf(bytes.size + 1)
        val inf = Inflater(true)
        // A stream given its own Inflater does not end() it on close: done here, so the native
        // zlib state is freed at once instead of whenever the GC gets to it.
        return object : InflaterInputStream(ByteArrayInputStream(padded), inf, 64 * 1024) {
            override fun close() {
                try {
                    super.close()
                } finally {
                    inf.end()
                }
            }
        }
    }

    /** Inflates one raw-deflate entry of the old APK into a new array of exactly [raw] bytes. */
    private fun inflateExact(
        old: RandomAccessFile,
        off: Long,
        csize: Long,
        raw: Int,
    ): ByteArray {
        if (csize < 0 || csize > Int.MAX_VALUE) error("bad compressed size $csize")
        val comp = ByteArray(csize.toInt())
        old.seek(off)
        old.readFully(comp)
        val out = ByteArray(raw)
        val inf = Inflater(true)
        try {
            inf.setInput(comp)
            var n = 0
            var padded = false
            while (n < raw) {
                val r = inf.inflate(out, n, raw - n)
                n += r
                if (r == 0) {
                    when {
                        inf.finished() || inf.needsDictionary() -> break
                        // A raw deflate stream wants one dummy byte at its end (java.util.zip.Inflater).
                        inf.needsInput() && !padded -> {
                            padded = true
                            inf.setInput(ByteArray(1))
                        }
                        else -> break
                    }
                }
            }
            if (n != raw) error("source entry inflated to $n bytes, expected $raw")
        } finally {
            inf.end()
        }
        return out
    }

    /** One old entry's raw bytes (inflated when it was deflated). */
    private fun readEntry(
        old: RandomAccessFile,
        off: Long,
        csize: Long,
        method: Int,
        raw: Long,
    ): ByteArray {
        if (raw > Int.MAX_VALUE) error("entry too big")
        val out: ByteArray
        when (method) {
            0 -> {
                out = ByteArray(csize.toInt())
                old.seek(off)
                old.readFully(out)
            }
            // Straight into a buffer of the exact size (no growing copy, no padded copy): a 13 MB
            // classes.dex used to need ~45 MB at once here, on a phone's limited app heap.
            8 -> out = inflateExact(old, off, csize, raw.toInt())
            else -> error("method $method")
        }
        if (out.size.toLong() != raw) error("source entry is ${out.size} bytes, expected $raw")
        return out
    }

    private fun i64(
        b: ByteArray,
        at: Int,
    ): Long {
        var v = 0L
        for (k in 6 downTo 0) v = (v shl 8) or (b[at + k].toLong() and 0xFF)
        v = v or ((b[at + 7].toLong() and 0x7F) shl 56)
        return if (b[at + 7].toInt() and 0x80 != 0) -v else v
    }

    private fun bspatch(
        src: ByteArray,
        ctrl: ByteArray,
        diffZ: ByteArray,
        extraZ: ByteArray,
        newLen: Long,
        output: OutputStream,
        check: () -> Unit,
    ) {
        if (ctrl.size % 24 != 0) error("bad bsdiff control block")
        val diff = DataInputStream(BufferedInputStream(InflaterInputStream(ByteArrayInputStream(diffZ)), 64 * 1024))
        val extra = DataInputStream(BufferedInputStream(InflaterInputStream(ByteArrayInputStream(extraZ)), 64 * 1024))
        val buf = ByteArray(64 * 1024)
        var oldPos = 0L
        var written = 0L
        var i = 0
        while (i < ctrl.size) {
            check()
            val x = i64(ctrl, i)
            val y = i64(ctrl, i + 8)
            val z = i64(ctrl, i + 16)
            i += 24
            if (x < 0 || y < 0) error("bad bsdiff triple")
            var left = x
            while (left > 0) {
                val n = minOf(buf.size.toLong(), left).toInt()
                diff.readFully(buf, 0, n)
                for (k in 0 until n) {
                    val p = oldPos + k
                    if (p >= 0 && p < src.size) buf[k] = (buf[k] + src[p.toInt()]).toByte()
                }
                output.write(buf, 0, n)
                oldPos += n
                left -= n
            }
            left = y
            while (left > 0) {
                val n = minOf(buf.size.toLong(), left).toInt()
                extra.readFully(buf, 0, n)
                output.write(buf, 0, n)
                left -= n
            }
            oldPos += z
            written += x + y
        }
        if (written != newLen) error("bsdiff gave $written bytes, expected $newLen")
    }
}

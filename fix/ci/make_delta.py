#!/usr/bin/env python3
"""SimpMusic Fix: make an APK delta patch against an older APK (the phone's installed base.apk).

usage: make_delta.py [--format 1|2] OLD.apk NEW.apk OUT.patch
       make_delta.py --apply OLD.apk PATCH OUT.apk      (independent applier, for the CI round trip)

An APK is a zip. The phone rebuilds the exact new APK by replaying the patch's ops over its
installed base.apk, then checks the SHA-256 against the release's manifest.

Format 1 (b"SMFXDLT1", big-endian; understood by every updater since fix-18):
  0x01 COPY <u64 old offset> <u64 length>     bytes copied from the old APK
  0x02 DATA <u64 length> <bytes>              bytes shipped in the patch
  0x00 END
  Entries whose compressed bytes are identical are COPYed; everything else is DATA.

Format 2 (b"SMFXDLT2", big-endian; updater from fix-25 on) adds byte-level diffs inside entries:
  0x01 COPY    <u64 old offset> <u64 length>
  0x02 DATA    <u64 length> <bytes>
  0x03 ZDATA   <u64 raw length> <u64 zlib length> <zlib stream>
  0x04 INFLATE <u64 old data offset> <u64 old compressed size> <u64 raw size>
               the old entry's deflate data, inflated (a file that was compressed in the old APK and
               is stored in the new one, such as the .so files from fix-23 on)
  0x05 BSDIFF  <u64 src offset> <u64 src compressed size> <u8 src method 0|8> <u64 src raw size>
               <u64 new length> <u64 ctrl zlen> <u64 diff zlen> <u64 extra zlen> <3 zlib streams>
               bsdiff (Colin Percival's algorithm, via bsdiff4) of the old entry's raw bytes (inflated
               if it was deflated) to the new entry's raw bytes. New entries this is used for are
               STORED in the new APK (dex and .so from fix-25 on), so nothing ever has to be
               re-compressed on the phone and the result is byte-identical by construction.
               ctrl: 24-byte triples (x, y, z) of bsdiff int64s (8 bytes little-endian magnitude, top
               bit of the last byte = sign): add x bytes (diff[i] + old[pos+i]), copy y bytes of extra,
               then move the old position by z.
  0x00 END
"""
import hashlib
import struct
import sys
import zipfile
import zlib


def entries(path):
    """name -> dict(hdr, start, csize, usize, method, crc), from the central directory + local headers."""
    out = {}
    with zipfile.ZipFile(path) as z, open(path, "rb") as f:
        for info in z.infolist():
            f.seek(info.header_offset)
            h = f.read(30)
            if h[:4] != b"PK\x03\x04":
                raise SystemExit(f"bad local header for {info.filename}")
            n, e = struct.unpack("<HH", h[26:30])
            out[info.filename] = dict(
                hdr=info.header_offset,
                start=info.header_offset + 30 + n + e,
                csize=info.compress_size,
                usize=info.file_size,
                method=info.compress_type,
                crc=info.CRC,
            )
    return out


def raw_of(buf, ent):
    data = buf[ent["start"]:ent["start"] + ent["csize"]]
    if ent["method"] == 0:
        return data
    if ent["method"] == 8:
        return zlib.decompress(data, -15)
    raise ValueError(f"method {ent['method']}")


class Ops:
    def __init__(self, fmt):
        self.fmt = fmt
        self.ops = []

    def data(self, b):
        if not b:
            return
        if self.ops and self.ops[-1][0] == "D":
            self.ops[-1] = ("D", self.ops[-1][1] + b)
        else:
            self.ops.append(("D", b))

    def copy(self, off, ln):
        last = self.ops[-1] if self.ops else None
        if last and last[0] == "C" and last[1] + last[2] == off:
            self.ops[-1] = ("C", last[1], last[2] + ln)
        else:
            self.ops.append(("C", off, ln))

    def other(self, op):
        self.ops.append(op)

    def write(self, path):
        with open(path, "wb") as w:
            w.write(b"SMFXDLT1" if self.fmt == 1 else b"SMFXDLT2")
            for op in self.ops:
                k = op[0]
                if k == "C":
                    w.write(struct.pack(">BQQ", 1, op[1], op[2]))
                elif k == "D":
                    b = op[1]
                    z = zlib.compress(b, 9) if self.fmt == 2 and len(b) >= 512 else None
                    if z is not None and len(z) + 8 < len(b):
                        w.write(struct.pack(">BQQ", 3, len(b), len(z)))
                        w.write(z)
                    else:
                        w.write(struct.pack(">BQ", 2, len(b)))
                        w.write(b)
                elif k == "I":
                    w.write(struct.pack(">BQQQ", 4, op[1], op[2], op[3]))
                elif k == "B":
                    _, src, new_len, zc, zd, ze = op
                    w.write(struct.pack(">BQQBQ", 5, src["start"], src["csize"], src["method"], src["usize"]))
                    w.write(struct.pack(">QQQQ", new_len, len(zc), len(zd), len(ze)))
                    w.write(zc)
                    w.write(zd)
                    w.write(ze)
            w.write(b"\x00")


def make(old_path, new_path, out_path, fmt):
    old = entries(old_path)
    new = entries(new_path)
    old_bytes = open(old_path, "rb").read()
    new_bytes = open(new_path, "rb").read()
    # Identical compressed bytes may sit under another name (files moved between dex/asset paths).
    by_key = {}
    for name, o in old.items():
        by_key.setdefault((o["crc"], o["csize"], o["method"]), []).append(o)
    ops = Ops(fmt)
    stats = {"copy": 0, "inflate": 0, "bsdiff": 0, "bsdiff_patch": 0, "data": 0}
    cursor = 0
    for name, ent in sorted(new.items(), key=lambda kv: kv[1]["hdr"]):
        ops.data(new_bytes[cursor:ent["start"]])
        start, size = ent["start"], ent["csize"]
        chunk = new_bytes[start:start + size]
        cursor = start + size
        if size == 0:
            continue
        cands = [old[name]] if name in old else []
        cands += by_key.get((ent["crc"], size, ent["method"]), [])
        done = False
        for o in cands:
            if o["csize"] == size and o["method"] == ent["method"] and o["crc"] == ent["crc"] \
                    and old_bytes[o["start"]:o["start"] + size] == chunk:
                ops.copy(o["start"], size)
                stats["copy"] += size
                done = True
                break
        if done:
            continue
        o = old.get(name)
        if fmt == 2 and o is not None and ent["method"] == 0:
            if o["method"] == 8 and o["crc"] == ent["crc"] and o["usize"] == ent["usize"] \
                    and raw_of(old_bytes, o) == chunk:
                ops.other(("I", o["start"], o["csize"], o["usize"]))
                stats["inflate"] += size
                continue
            if size >= 4096 and o["method"] in (0, 8):
                import bsdiff4.core as bscore
                src = raw_of(old_bytes, o)
                ctrl, diff, extra = bscore.diff(src, chunk)
                zc, zd, ze = zlib.compress(ctrl, 9), zlib.compress(diff, 9), zlib.compress(extra, 9)
                cost = len(zc) + len(zd) + len(ze) + 70
                plain = len(zlib.compress(chunk, 9))
                if cost < plain:
                    ops.other(("B", o, size, zc, zd, ze))
                    stats["bsdiff"] += size
                    stats["bsdiff_patch"] += cost
                    print(f"  bsdiff {name}: {size} bytes -> {cost} (plain zlib {plain})", flush=True)
                    continue
        ops.data(chunk)
        stats["data"] += size
    ops.data(new_bytes[cursor:])
    ops.write(out_path)
    rebuilt = apply_patch(old_path, out_path)
    if rebuilt != new_bytes:
        raise SystemExit("rebuilt APK differs from the new APK")
    print(f"format {fmt}: {stats}, new APK {len(new_bytes)} bytes")


# ---------- independent applier (mirrors FixDeltaApplier.kt) ----------

def _i64(b):
    v = int.from_bytes(b[:7], "little") | ((b[7] & 0x7F) << 56)
    return -v if b[7] & 0x80 else v


def apply_patch(old_path, patch_path):
    old = open(old_path, "rb").read()
    p = open(patch_path, "rb").read()
    magic = p[:8]
    if magic not in (b"SMFXDLT1", b"SMFXDLT2"):
        raise SystemExit("not a SimpMusic Fix delta")
    v2 = magic == b"SMFXDLT2"
    i = 8
    out = bytearray()

    def u64():
        nonlocal i
        v = struct.unpack(">Q", p[i:i + 8])[0]
        i += 8
        return v

    while True:
        op = p[i]
        i += 1
        if op == 0:
            break
        if op == 1:
            off, ln = u64(), u64()
            out += old[off:off + ln]
        elif op == 2:
            ln = u64()
            out += p[i:i + ln]
            i += ln
        elif v2 and op == 3:
            raw, zl = u64(), u64()
            b = zlib.decompress(p[i:i + zl])
            i += zl
            if len(b) != raw:
                raise SystemExit("ZDATA length")
            out += b
        elif v2 and op == 4:
            off, cs, us = u64(), u64(), u64()
            b = zlib.decompress(old[off:off + cs], -15)
            if len(b) != us:
                raise SystemExit("INFLATE length")
            out += b
        elif v2 and op == 5:
            off, cs = u64(), u64()
            method = p[i]
            i += 1
            us = u64()
            src = old[off:off + cs] if method == 0 else zlib.decompress(old[off:off + cs], -15)
            if len(src) != us:
                raise SystemExit("BSDIFF source length")
            new_len, lc, ld, le = u64(), u64(), u64(), u64()
            ctrl = zlib.decompress(p[i:i + lc]); i += lc
            diff = zlib.decompress(p[i:i + ld]); i += ld
            extra = zlib.decompress(p[i:i + le]); i += le
            res = bytearray()
            opos = dpos = epos = 0
            for k in range(0, len(ctrl), 24):
                x, y, z = _i64(ctrl[k:k + 8]), _i64(ctrl[k + 8:k + 16]), _i64(ctrl[k + 16:k + 24])
                d = diff[dpos:dpos + x]
                o = src[opos:opos + x]
                if len(o) < x:
                    o = o + bytes(x - len(o))
                res += bytes((a + b) & 0xFF for a, b in zip(d, o)) if x < 4096 else _add(d, o)
                dpos += x
                opos += x
                res += extra[epos:epos + y]
                epos += y
                opos += z
            if len(res) != new_len:
                raise SystemExit("BSDIFF output length")
            out += res
        else:
            raise SystemExit(f"bad op {op}")
    return bytes(out)


def _add(d, o):
    """Byte-wise (d + o) mod 256 on big ints: even and odd bytes in separate lanes so carries are dropped."""
    n = len(d)
    m = int.from_bytes(b"\xff\x00" * (n // 2) + b"\xff" * (n % 2), "big")
    a, b = int.from_bytes(d, "big"), int.from_bytes(o, "big")
    r = (((a & m) + (b & m)) & m) | (((a & ~m) + (b & ~m)) & (~m & ((1 << (8 * n)) - 1)))
    return r.to_bytes(n, "big")


def main():
    args = sys.argv[1:]
    if args and args[0] == "--apply":
        old, patch, out = args[1:4]
        data = apply_patch(old, patch)
        open(out, "wb").write(data)
        print(f"applied: {len(data)} bytes, sha256 {hashlib.sha256(data).hexdigest()}")
        return
    fmt = 1
    if args and args[0] == "--format":
        fmt = int(args[1])
        args = args[2:]
    make(args[0], args[1], args[2], fmt)


if __name__ == "__main__":
    main()

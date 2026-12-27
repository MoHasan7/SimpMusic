#!/usr/bin/env python3
"""SimpMusic Fix: make an APK delta patch (COPY/DATA ops against the installed base APK).

usage: make_delta.py OLD.apk NEW.apk OUT.patch

An APK is a zip. Every entry whose compressed bytes are identical in the old APK (same name, method,
CRC and size, verified byte for byte) is COPYed from the old file; everything else (changed entries,
local headers, the signing block, the central directory) is shipped as DATA. The phone rebuilds the
exact new APK by replaying the ops over its installed base.apk, then checks the SHA-256.

Format (big-endian): b"SMFXDLT1", then ops: 0x01 COPY <u64 old offset> <u64 length>,
0x02 DATA <u64 length> <bytes>, 0x00 END.
"""
import struct
import sys
import zipfile


def entries(path):
    """name -> (data offset, compressed size, method, crc), plus the sorted list of regions."""
    out = {}
    with zipfile.ZipFile(path) as z, open(path, "rb") as f:
        for info in z.infolist():
            f.seek(info.header_offset)
            h = f.read(30)
            if h[:4] != b"PK\x03\x04":
                raise SystemExit(f"bad local header for {info.filename}")
            n, e = struct.unpack("<HH", h[26:30])
            start = info.header_offset + 30 + n + e
            out[info.filename] = (info.header_offset, start, info.compress_size, info.compress_type, info.CRC)
    return out


def main():
    old_path, new_path, out_path = sys.argv[1:4]
    old = entries(old_path)
    new = entries(new_path)
    old_f = open(old_path, "rb")
    new_bytes = open(new_path, "rb").read()
    ops = []  # ("C", off, len) or ("D", bytes)

    def data(b):
        if not b:
            return
        if ops and ops[-1][0] == "D":
            ops[-1] = ("D", ops[-1][1] + b)
        else:
            ops.append(("D", b))

    def copy(off, ln):
        if ops and ops[-1][0] == "C" and ops[-1][1] + ops[-1][2] == off:
            ops[-1] = ("C", ops[-1][1], ops[-1][2] + ln)
        else:
            ops.append(("C", off, ln))

    cursor = 0
    copied = 0
    for name, (hdr, start, size, method, crc) in sorted(new.items(), key=lambda kv: kv[1][0]):
        data(new_bytes[cursor:start])
        o = old.get(name)
        chunk = new_bytes[start:start + size]
        if o and o[2] == size and o[3] == method and o[4] == crc and size > 0:
            old_f.seek(o[1])
            if old_f.read(size) == chunk:
                copy(o[1], size)
                copied += size
                cursor = start + size
                continue
        data(chunk)
        cursor = start + size
    data(new_bytes[cursor:])

    with open(out_path, "wb") as w:
        w.write(b"SMFXDLT1")
        for op in ops:
            if op[0] == "C":
                w.write(struct.pack(">BQQ", 1, op[1], op[2]))
            else:
                w.write(struct.pack(">BQ", 2, len(op[1])))
                w.write(op[1])
        w.write(b"\x00")

    # Check: replaying the ops gives the new APK exactly.
    rebuilt = bytearray()
    for op in ops:
        if op[0] == "C":
            old_f.seek(op[1])
            rebuilt += old_f.read(op[2])
        else:
            rebuilt += op[1]
    if bytes(rebuilt) != new_bytes:
        raise SystemExit("rebuilt APK differs from the new APK")
    print(f"copied {copied} of {len(new_bytes)} bytes from the old APK, {len(ops)} ops")


if __name__ == "__main__":
    main()

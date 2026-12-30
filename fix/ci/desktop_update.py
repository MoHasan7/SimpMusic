#!/usr/bin/env python3
"""SimpMusic Fix desktop updates: deltas between two app folders, the signed manifest.

  desktop_update.py delta OLD_DIR NEW_DIR FROM TO OUT.smfxd
  desktop_update.py manifest NEW_DIR NUMBER COMMIT ZIP MSI OUT.json [--delta FROM FILE OLD_DIR ...]
  desktop_update.py sign MANIFEST OUT.sig            (private key, base64 raw 32 bytes, in env DESKTOP_UPDATE_KEY)
  desktop_update.py verify MANIFEST SIG PUBKEY_B64

Delta archive (.smfxd) = a stored zip:
  delta.json  {"format":1,"from":M,"to":N,"ops":[...]} with ops
     {"op":"patch","path":P,"base":B,"baseSha256":..,"entry":"p/7","sha256":..,"size":..}
     {"op":"copy","path":P,"base":B,"baseSha256":..,"sha256":..,"size":..}      same bytes under another name
     {"op":"add","path":P,"entry":"p/8","sha256":..,"size":..}                    patch applied to an empty file
     {"op":"delete","path":P}
  p/<n>       SMFXDLT2 patches (make_delta.py's format, applied by the app's FixDeltaApplier.kt)
Files not named by any op are unchanged and must match the manifest on the user's computer.
Every patch is replayed here with make_delta.apply_patch before the archive is written.
"""
import base64
import hashlib
import json
import os
import re
import struct
import sys
import zipfile
import zlib

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import make_delta  # noqa: E402

BSDIFF_MAX = 48 * 1024 * 1024
BSDIFF_ZIP_MAX = 16 * 1024 * 1024


def sha256_file(p):
    h = hashlib.sha256()
    with open(p, "rb") as f:
        for b in iter(lambda: f.read(1 << 20), b""):
            h.update(b)
    return h.hexdigest()


def tree(root):
    out = {}
    for d, _, files in os.walk(root):
        for n in files:
            full = os.path.join(d, n)
            rel = os.path.relpath(full, root).replace(os.sep, "/")
            out[rel] = (os.path.getsize(full), sha256_file(full), full)
    return out


def raw_patch(old_bytes, new_bytes, out_path):
    """SMFXDLT2 for a plain file: whole-file bsdiff when it pays, else the file zlib-compressed."""
    ops = make_delta.Ops(2)
    best = None
    if old_bytes and len(old_bytes) <= BSDIFF_MAX and len(new_bytes) <= BSDIFF_MAX:
        import bsdiff4.core as bscore
        ctrl, diff, extra = bscore.diff(old_bytes, new_bytes)
        zc, zd, ze = zlib.compress(ctrl, 9), zlib.compress(diff, 9), zlib.compress(extra, 9)
        best = (len(zc) + len(zd) + len(ze) + 70, ("B", dict(start=0, csize=len(old_bytes), method=0, usize=len(old_bytes)), len(new_bytes), zc, zd, ze))
    plain = len(zlib.compress(new_bytes, 9)) + 20
    if best and best[0] < plain:
        ops.other(best[1])
    else:
        ops.data(new_bytes)
    ops.write(out_path)


def is_zip(p):
    try:
        return zipfile.is_zipfile(p)
    except Exception:
        return False


def make_file_patch(old_path, new_path, out_path, empty):
    """Smallest correct SMFXDLT2 patch from old_path (or nothing) to new_path; replayed before returning."""
    new_bytes = open(new_path, "rb").read()
    old_bytes = open(old_path, "rb").read() if old_path else b""
    cands = []
    if old_path and is_zip(old_path) and is_zip(new_path):
        try:
            make_delta.make(old_path, new_path, out_path + ".zip", 2)
            cands.append(out_path + ".zip")
        except BaseException as e:  # make() exits on anything it can't rebuild
            print(f"  entry-level patch not possible for {os.path.basename(new_path)}: {e}", flush=True)
    if not cands or (len(old_bytes) <= BSDIFF_ZIP_MAX and len(new_bytes) <= BSDIFF_ZIP_MAX) or not is_zip(new_path):
        raw_patch(old_bytes, new_bytes, out_path + ".raw")
        cands.append(out_path + ".raw")
    best = min(cands, key=os.path.getsize)
    base_for_check = old_path or empty
    if make_delta.apply_patch(base_for_check, best) != new_bytes:
        raise SystemExit(f"patch for {new_path} does not rebuild it")
    os.replace(best, out_path)
    for c in cands:
        if os.path.exists(c):
            os.remove(c)
    return os.path.getsize(out_path)


_HASHED = re.compile(r"-[0-9a-f]{24,40}(\.[A-Za-z0-9]+)$")


def stem(p):
    """Compose Desktop names jars <artifact>-<content hash>.jar, so a changed jar also changes its name:
    match old and new files by the name without the hash."""
    return _HASHED.sub(r"\1", p)


def cmd_delta(old_dir, new_dir, frm, to, out):
    old, new = tree(old_dir), tree(new_dir)
    by_sha = {}
    for p, (s, h, _) in old.items():
        by_sha.setdefault(h, p)
    # old files that vanished, by name-without-hash: the base for a renamed (re-hashed) jar
    gone_by_stem = {}
    for p in old:
        if p not in new:
            gone_by_stem.setdefault(stem(p), []).append(p)
    work = out + ".work"
    os.makedirs(work, exist_ok=True)
    empty = os.path.join(work, "empty")
    open(empty, "wb").close()
    ops, entries, n = [], [], 0
    stats = {"unchanged": 0, "copy": 0, "patch": 0, "add": 0, "delete": 0, "patch_bytes": 0}
    for p in sorted(new):
        size, h, full = new[p]
        if p in old and old[p][1] == h:
            stats["unchanged"] += 1
            continue
        if h in by_sha:
            b = by_sha[h]
            ops.append({"op": "copy", "path": p, "base": b, "baseSha256": h, "sha256": h, "size": size})
            stats["copy"] += 1
            continue
        name = f"p/{n}"
        n += 1
        tmp = os.path.join(work, str(n))
        base = p if p in old else None
        if base is None:
            same = gone_by_stem.get(stem(p), [])
            if len(same) == 1:
                base = same[0]
        if base is not None:
            psize = make_file_patch(old[base][2], full, tmp, empty)
            ops.append({"op": "patch", "path": p, "base": base, "baseSha256": old[base][1], "entry": name, "sha256": h, "size": size})
            stats["patch"] += 1
        else:
            psize = make_file_patch(None, full, tmp, empty)
            ops.append({"op": "add", "path": p, "entry": name, "sha256": h, "size": size})
            stats["add"] += 1
        stats["patch_bytes"] += psize
        entries.append((name, tmp))
        print(f"  {ops[-1]['op']:5} {p}: {size} -> {psize}", flush=True)
    for p in sorted(set(old) - set(new)):
        ops.append({"op": "delete", "path": p})
        stats["delete"] += 1
    with zipfile.ZipFile(out, "w", zipfile.ZIP_STORED) as z:
        z.writestr("delta.json", json.dumps({"format": 1, "from": int(frm), "to": int(to), "ops": ops}, indent=1))
        for name, tmp in entries:
            z.write(tmp, name)
    for _, tmp in entries:
        os.remove(tmp)
    os.remove(empty)
    os.rmdir(work)
    print(json.dumps({"delta": os.path.basename(out), "from": int(frm), "to": int(to), "size": os.path.getsize(out), **stats}))


def file_list(root):
    return [{"path": p, "size": s, "sha256": h} for p, (s, h, _) in sorted(tree(root).items())]


def tree_sha(files):
    h = hashlib.sha256()
    for f in sorted(files, key=lambda f: f["path"]):
        h.update(f"{f['path']}\t{f['size']}\t{f['sha256']}\n".encode())
    return h.hexdigest()


def asset(p):
    return {"name": os.path.basename(p), "size": os.path.getsize(p), "sha256": sha256_file(p)} if p and os.path.exists(p) else None


def cmd_manifest(new_dir, number, commit, zip_path, msi_path, out, deltas):
    files = file_list(new_dir)
    m = {
        "format": 1,
        "app": "SimpMusic Fix Desktop (Windows x64)",
        "number": int(number),
        "tag": f"desktop-v{number}",
        "commit": commit,
        "root": os.path.basename(os.path.normpath(new_dir)),
        "treeSha256": tree_sha(files),
        "files": files,
        "full": {"zip": asset(zip_path), "msi": asset(msi_path)},
        "deltas": [],
    }
    for frm, path, old_dir in deltas:
        d = asset(path)
        d["from"] = int(frm)
        if old_dir:
            d["fromTreeSha256"] = tree_sha(file_list(old_dir))
        m["deltas"].append(d)
    data = json.dumps(m, indent=1).encode()
    open(out, "wb").write(data)
    print(f"manifest: {len(files)} files, tree {m['treeSha256'][:16]}…, {len(m['deltas'])} deltas")


def cmd_sign(manifest, out):
    from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey
    raw = base64.b64decode(os.environ["DESKTOP_UPDATE_KEY"].strip())
    k = Ed25519PrivateKey.from_private_bytes(raw)
    sig = k.sign(open(manifest, "rb").read())
    open(out, "w").write(base64.b64encode(sig).decode() + "\n")
    print("signed")


def cmd_verify(manifest, sig, pub):
    from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PublicKey
    k = Ed25519PublicKey.from_public_bytes(base64.b64decode(pub.strip()))
    s = open(sig).read().strip() if os.path.exists(sig) else sig
    k.verify(base64.b64decode(s), open(manifest, "rb").read())
    print("signature ok")


def main():
    a = sys.argv[1:]
    if a[0] == "delta":
        cmd_delta(*a[1:6])
    elif a[0] == "manifest":
        rest = a[7:]
        deltas = [tuple(rest[i + 1:i + 4]) for i in range(len(rest)) if rest[i] == "--delta"]
        cmd_manifest(a[1], a[2], a[3], a[4], a[5], a[6], deltas)
    elif a[0] == "sign":
        cmd_sign(a[1], a[2])
    elif a[0] == "verify":
        cmd_verify(a[1], a[2], a[3])
    else:
        raise SystemExit(__doc__)


if __name__ == "__main__":
    main()

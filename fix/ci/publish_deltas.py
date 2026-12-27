#!/usr/bin/env python3
"""SimpMusic Fix CI: delta patches from the last few published releases to the new APK.

usage: publish_deltas.py NEW.apk RUN DIST_DIR [CHECK_JAR]

For each of the last 5 published fix-* releases (newest first) whose arm64 APK downloads, makes
SimpMusic-Fix-<base>-to-<RUN>.patch (format 2, byte-level), plus one format-1 patch from the
newest of them for updaters older than fix-25, replays every patch with the Python applier and
with the app's own Kotlin applier (CHECK_JAR, built from FixDeltaApplier.kt) and requires both to
give the new APK's exact sha256. Writes SimpMusic-Fix-<RUN>-delta.json listing every patch, and
SimpMusic-Fix-<RUN>.dm (the APK's baseline profile as dex metadata). Exits non-zero when any
round trip fails.
"""
import concurrent.futures as cf
import hashlib
import json
import os
import subprocess
import sys
import zipfile

HERE = os.path.dirname(os.path.abspath(__file__))
REPO = os.environ.get("GITHUB_REPOSITORY", "MoHasan7/SimpMusic")
MAX_BASES = 5


def sha(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for b in iter(lambda: f.read(1 << 20), b""):
            h.update(b)
    return h.hexdigest()


def sh(*args, check=True):
    r = subprocess.run(args, capture_output=True, text=True)
    if check and r.returncode != 0:
        raise RuntimeError(f"{' '.join(args)}: {r.stderr.strip()[-400:]}")
    return r


def published_bases(run):
    out = sh("gh", "release", "list", "--repo", REPO, "--limit", "40",
             "--json", "tagName,isDraft,isPrerelease").stdout
    tags = []
    for r in json.loads(out):
        t = r["tagName"]
        if r["isDraft"] or not t.startswith("fix-"):
            continue
        try:
            n = int(t[4:])
        except ValueError:
            continue
        if n < run:
            tags.append(n)
    return sorted(set(tags), reverse=True)


def make_one(base_apk, new_apk, out, fmt):
    r = sh(sys.executable, os.path.join(HERE, "make_delta.py"), "--format", str(fmt), base_apk, new_apk, out, check=False)
    return r.returncode == 0, (r.stdout + r.stderr).strip()


def make_dm(new_apk, out):
    with zipfile.ZipFile(new_apk) as z:
        names = set(z.namelist())
        if "assets/dexopt/baseline.prof" not in names:
            return False
        with zipfile.ZipFile(out, "w", zipfile.ZIP_STORED) as dm:
            dm.writestr("primary.prof", z.read("assets/dexopt/baseline.prof"))
            if "assets/dexopt/baseline.profm" in names:
                dm.writestr("primary.profm", z.read("assets/dexopt/baseline.profm"))
    return True


def main():
    new_apk, run, dist = sys.argv[1], int(sys.argv[2]), sys.argv[3]
    jar = sys.argv[4] if len(sys.argv) > 4 else None
    new_sha, new_size = sha(new_apk), os.path.getsize(new_apk)
    os.makedirs("prev", exist_ok=True)

    bases = []
    for n in published_bases(run):
        if len(bases) >= MAX_BASES:
            break
        d = os.path.join("prev", f"fix-{n}")
        os.makedirs(d, exist_ok=True)
        r = sh("gh", "release", "download", f"fix-{n}", "--repo", REPO, "--pattern", "*-arm64.apk", "--dir", d, "--clobber", check=False)
        apks = [f for f in os.listdir(d) if f.endswith(".apk")]
        if r.returncode != 0 or not apks:
            print(f"::warning::skipping fix-{n}: its APK could not be downloaded ({r.stderr.strip()[-200:]})")
            continue
        bases.append((n, os.path.join(d, apks[0])))
    print("bases:", ", ".join(f"fix-{n}" for n, _ in bases) or "none")

    jobs = {}
    with cf.ProcessPoolExecutor(max_workers=max(1, min(4, os.cpu_count() or 2))) as ex:
        for n, apk in bases:
            out = os.path.join(dist, f"SimpMusic-Fix-{n}-to-{run}.patch")
            jobs[ex.submit(make_one, apk, new_apk, out, 2)] = (n, apk, out, "SMFXDLT2")
        if bases:
            n, apk = bases[0]
            out = os.path.join(dist, f"SimpMusic-Fix-{n}-to-{run}-legacy.patch")
            jobs[ex.submit(make_one, apk, new_apk, out, 1)] = (n, apk, out, "SMFXDLT1")
        results = []
        for fut in cf.as_completed(jobs):
            n, apk, out, fmt = jobs[fut]
            ok, log = fut.result()
            print(f"--- fix-{n} -> fix-{run} ({fmt}): {'ok' if ok else 'FAILED'}\n{log}")
            if not ok:
                if os.path.exists(out):
                    os.remove(out)
                continue
            results.append((n, apk, out, fmt))

    failed = False
    patches, legacy = [], None
    for n, apk, out, fmt in sorted(results, key=lambda r: (-r[0], r[3])):
        size = os.path.getsize(out)
        if size >= new_size:
            print(f"fix-{n} ({fmt}): patch {size} bytes is not smaller than the APK; dropped")
            os.remove(out)
            continue
        # Round trip 1: the independent Python applier.
        rebuilt = out + ".rebuilt"
        sh(sys.executable, os.path.join(HERE, "make_delta.py"), "--apply", apk, out, rebuilt)
        py_ok = sha(rebuilt) == new_sha
        os.remove(rebuilt)
        # Round trip 2: the app's own applier (FixDeltaApplier.kt), compiled with kotlinc.
        kt_ok, kt_line = None, ""
        if jar:
            r = sh("java", "-jar", jar, apk, out, rebuilt, check=False)
            kt_line = (r.stdout + r.stderr).strip()
            kt_ok = r.returncode == 0 and kt_line.split(" ")[0] == new_sha
            if os.path.exists(rebuilt):
                os.remove(rebuilt)
        status = "PASS" if py_ok and kt_ok is not False else "FAIL"
        print(f"round trip fix-{n} -> fix-{run} ({fmt}, {size} bytes): python={'ok' if py_ok else 'MISMATCH'} "
              f"kotlin={'skipped' if kt_ok is None else ('ok' if kt_ok else 'MISMATCH')} {kt_line}  => {status}")
        if status != "PASS":
            failed = True
            continue
        entry = {
            "format": fmt,
            "base_run": n, "base_tag": f"fix-{n}",
            "base_sha256": sha(apk), "base_size": os.path.getsize(apk),
            "patch": os.path.basename(out), "patch_sha256": sha(out), "patch_size": size,
            "target_sha256": new_sha, "target_size": new_size,
            "round_trip": "python+kotlin" if kt_ok else "python",
        }
        if fmt == "SMFXDLT1":
            legacy = entry
        else:
            patches.append(entry)

    manifest = {"target_run": run, "target_sha256": new_sha, "target_size": new_size, "patches": patches}
    # Updaters older than fix-25 read only these top-level fields (one format-1 patch).
    if legacy:
        manifest.update({k: legacy[k] for k in ("format", "base_run", "base_sha256", "base_size", "patch", "patch_sha256", "patch_size")})
    dm = os.path.join(dist, f"SimpMusic-Fix-{run}.dm")
    if make_dm(new_apk, dm):
        manifest["dm"] = {"name": os.path.basename(dm), "sha256": sha(dm), "size": os.path.getsize(dm)}
    else:
        print("::warning::the APK has no assets/dexopt/baseline.prof; no .dm")
    path = os.path.join(dist, f"SimpMusic-Fix-{run}-delta.json")
    with open(path, "w") as f:
        json.dump(manifest, f, indent=1)
    print(json.dumps(manifest, indent=1))
    print("SUMMARY: full APK %d bytes; %s" % (new_size, "; ".join(
        f"{p['base_tag']}->fix-{run} {p['patch_size']} bytes" for p in patches) or "no patches"))
    if failed:
        print("::error::a delta patch failed its round trip")
        sys.exit(1)


if __name__ == "__main__":
    main()

# In-app updates for SimpMusic Fix Desktop (Windows), from desktop-v8

## What the app does

* At start (Settings › Auto check for update, on by default) and on Settings › Check for update, it
  lists the releases of MoHasan7/SimpMusic and takes the highest `desktop-v<N>` tag (desktop releases
  are never "Latest"; Latest stays the Android `fix-*` release the phone updater reads).
* It downloads `desktop-update.json` and `desktop-update.json.sig` and checks the Ed25519 signature
  with the public key built into the app (`DesktopUpdateCore.PUBLIC_KEY_B64`, same as
  `fix/desktop-update-public-key.txt`). An unsigned or wrongly signed release is never used.
* The update dialog shows the download size: the patch made from exactly the installed number
  (`SimpMusic-Fix-Desktop-<N>-from-<M>.smfxd`), or the full portable zip with the reason.
* Download (through Settings › Proxy) → SHA-256 checked against the manifest → the changed and new
  files are built into `<app folder>\.update\stage` and each is checked against the manifest; every
  file the patch doesn't touch must already match the manifest too. Any mismatch → the full zip is
  downloaded instead (the reason is shown in the next update dialog).
* Then the app writes `plan.txt` and `apply-update.ps1` into `.update`, starts the helper
  (Windows PowerShell, hidden) and exits. The helper waits for the app to end, moves each replaced
  file to `.update\rollback`, moves the new one in, re-checks its SHA-256, removes files the release
  dropped (also kept in rollback), and starts the new version. If a step fails, or the new version
  exits within 90 s without writing `.update\started-<N>.txt`, everything is moved back and the old
  version starts. `.update\result.txt` and `helper.log` say what happened (also copied into the app
  log under Fix/Update at the next start). The rollback copy stays until the next update.
* Same for the per-user MSI install and the portable folder: both are the same app folder
  (`SimpMusic Fix.exe`, `app\`, `runtime\`). The app folder must be writable by the user.

desktop-v7 and older have no updater: desktop-v8 has to be installed once by hand.

## Release files (build-desktop.yml)

* `desktop-update.json`:
  `{"format":1,"number":N,"tag":"desktop-vN","commit":…,"root":"SimpMusic Fix","treeSha256":…,
  "files":[{"path","size","sha256"}…],"full":{"zip":{name,size,sha256},"msi":{…}},
  "deltas":[{"from":M,"name","size","sha256","fromTreeSha256"}…]}`
* `desktop-update.json.sig`: base64 Ed25519 signature of the exact manifest bytes.
* `.smfxd` (stored zip): `delta.json` with ops `patch` (base file + SMFXDLT2 patch, the Android
  updater's format, applied by the same `FixDeltaApplier.kt`), `copy` (same bytes under a new name),
  `add` (patch over an empty file), `delete`. Compose Desktop puts a content hash in every jar's name,
  so a changed jar is matched to its old version by the name without the hash. Jars are patched per
  zip entry, other files with whole-file bsdiff (≤ 48 MB) or zlib, whichever is smaller.
* CI replays every patch three ways before publishing: Python (`make_delta.apply_patch`), the app's
  own Kotlin code (`fix/ci/DesktopUpdateCheck.kt`: stage + apply on a copy of the old folder, also the
  full-zip path and a refusal of a changed install), and the real helper under Windows PowerShell
  5.1 on a copy of the newest previous release (a good swap and a failed swap that must roll back).

## Signing key

The private key is not in GitHub. If the repo secret `DESKTOP_UPDATE_KEY` (base64 of the raw 32-byte
Ed25519 private key) exists, the workflow signs by itself. Otherwise the release is published
unsigned and the signature is attached afterwards with `desktop-sign.yml` (inputs: tag, signature,
SHA-256 of the signed manifest; the workflow verifies it against the public key before uploading).
Losing the private key means a new key has to ship in a build that is installed by hand.

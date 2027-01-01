# SimpMusic Fix Desktop: data folder (from desktop-v9)

Where the Windows app keeps settings, the library database, sign-ins, caches, logs, downloads,
sign-in browser profiles and temp files:

1. The folder picked in Settings › SimpMusic Fix › Storage › Data folder (saved in
   `<app folder>\data-location.txt`; "Use the default data folder" removes the choice).
2. Otherwise `<app folder>\data` when the app is not on the system drive (C:).
3. Otherwise, when the app is on C: and C: has less than 2 GB free, the local NTFS/ReFS drive with the
   most room (over 5 GB): `<drive>\SimpMusic Fix data` (chosen once, remembered like a pick).
4. Otherwise the user profile (`%USERPROFILE%\.simpmusic`), as before.

Temp files: always `<app folder>\.tmp` (the launcher sets `java.io.tmpdir=$APPDIR/../.tmp`). The old
image cache in `%TEMP%\image_cache` is deleted at start to give C: its space back.

Move: on the first start with a new place, before anything opens the files, `.simpmusic` is moved file
by file: copy to the new drive, check size (and SHA-256 up to 256 MB), rename into place, delete the
old file at once — C: only gets emptier, no second copy is kept. The new drive must have room for all
of it first; a failed file puts back what was moved; an interrupted move continues at the next start
(`.moving-from.txt`); skipped while another SimpMusic Fix runs. The place in use is in
`<app folder>\data-active.txt`. Logged under Fix/Storage.

Disk full: a settings save that fails for lack of space is kept in memory, shown as saved, and retried
every minute (core patch 14, DiskFullSafeDataStore); any other "disk full" error is caught instead of
crashing (CrashDialog); a red banner names the folder whose drive is full.

Updates (docs/desktop-updates.md) download and stage in `<app folder>\.update`; the PowerShell helper
gets TEMP/TMP = `<app folder>\.update\tmp`. Full-zip updates only ever remove files under `app\` and
`runtime\`, so `data\`, `.tmp\` and the location files survive updates.

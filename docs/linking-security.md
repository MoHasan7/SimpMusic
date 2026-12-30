# SimpMusic Fix: desktop sign-in, linked phone and secrets at rest (policy and threat model)

Status: 30 December 2026, `dev` branch of MoHasan7/SimpMusic. Code: core patches
`fix/core/09-linked-sessions.patch` and `fix/core/10-desktop-secrets-at-rest.patch`, app code in
`composeApp/.../fix/linked/` and `composeApp/.../fix/signin/`.

## Policy (what the user chose)

1. **Every device signs in on its own.** The Windows app gets its **own** Google sign-in, made on the
   computer in a private browser window. It is a separate Google session: it appears in
   Google Account › Security › **Your devices** as a Windows browser and can be signed out there
   without touching the phone.
2. **No sign-in ever moves between devices.** No YouTube cookie, Spotify `sp_dc` or Last.fm session
   key is sent from the phone to the computer or back. Upstream's "Login sync" entry is hidden in
   Settings, and in code every receiving path goes through `LoginSyncStore.restore`, which drops any
   bundle while `FIX_ALLOW_SIGN_IN_TRANSFER = false` (also the paired channel never asks the user).
3. **QR pairing stays only for the session list and remote sign-out** (and upstream's library sync):
   the phone shows the linked computer (linked since, last active, LAN address) and can sign it out;
   the computer shows the phone.

## What is stored where (Windows app)

All under `%USERPROFILE%\.simpmusic\`.

| What | File | At rest |
| --- | --- | --- |
| Active YouTube cookie, Spotify `sp_dc` + tokens, Last.fm session, proxy username/password, all settings | `settings.preferences_pb` | DPAPI (CurrentUser), whole file (`SMFXDPAPI1` header). Patch 09. |
| Per-phone pairing keys (library sync, linked session) | `library_sync.preferences_pb` | DPAPI (CurrentUser), whole file. Patch 09. |
| Google account rows (name, e-mail, picture, page id; each row also held two copies of the cookie: `cache` = request header, `netscapeCookie` = cookie-file form) | `db\<database>` (SQLite, Room) | The two cookie columns are DPAPI-sealed per value (`smfx-dpapi1:` + base64; CurrentUser + an app-specific entropy). Rows written in plaintext by desktop-v4 or earlier are sealed in place the first time the app opens the database, with SQLite `secure_delete` on and the write-ahead log truncated afterwards. Patch 10. |
| `ytdlp-cookie.txt` (plaintext cookie file upstream writes; nothing in the app reads it) | — | **No longer written** on the desktop; an existing copy is deleted at startup and after every sign-out. Patch 10. |
| Temporary browser profile of the private-window sign-in | `signin-tmp\<random>\` | Exists only while the sign-in window is open; deleted right after (retried), and any leftover is deleted before the next sign-in, at startup and at every sign-out. |
| Library, history, playlists, etc. | database | Not encrypted (not secret). |

Android keeps its data in the app's private storage (sandboxed by Android); nothing above changes the
phone.

### What a sign-out removes

* **On the computer, Settings › sign out of YouTube**: the account rows (both cookie copies) are
  deleted from the database (bytes overwritten by `secure_delete`, WAL truncated), the active cookie
  and account name are cleared from the settings file, the cookie file and any temporary sign-in
  profile are deleted. Spotify / Last.fm sign-out clears their keys from the settings file.
  (On the phone, "sign out" keeps upstream's behaviour of keeping the rows for a quick switch back.)
* **From the phone, Sign out this computer** (`POST /v2/signout`, sealed with the phone's key): the
  computer signs out of **everything** — every Google account row, the cookie, the cookie file,
  temporary profiles, Spotify and Last.fm — then answers sealed and forgets the phone's key. If the
  computer is away, the order waits on the phone and runs first when both are on the same network
  with SimpMusic open (Cancel possible until then).
* **Neither ends the Google session at Google.** SimpMusic deletes its copy; the session itself is
  ended only at Google: **Google Account › Security › Your devices** › the Windows entry › Sign out.
  Do that too whenever the computer may be lost, stolen or used by someone else. Spotify: "Sign out
  everywhere". Last.fm: Settings › Applications.

## DPAPI: what it does and does not protect

DPAPI (CryptProtectData, CurrentUser scope) encrypts with a key derived from the Windows account's
credentials, kept by Windows.

Protects against:
* someone copying the files (backup, USB stick, cloud sync, another Windows account on the same PC,
  the disk in another computer without the user's Windows password);
* casual reading of the files.

Does **not** protect against:
* **malware or any program running as the same Windows user** — it can call CryptUnprotectData
  just like the app (the entropy value only stops tools that blindly decrypt every DPAPI blob), or
  read the cookie from the app's memory;
* someone who knows or resets-and-recovers the Windows password, or a domain admin with the
  domain backup key;
* an unlocked computer left with the user logged in.

Side effects:
* A SimpMusic backup (zip of the settings file + database) restored on **another** Windows account or
  computer cannot open the encrypted settings: the app starts with default settings and signed out,
  and the sealed account rows read as signed out. Library data in the database is unaffected.
* If DPAPI fails (very rare), the settings file is saved in plaintext once and the log says so; the
  account rows stay as they are rather than losing the sign-in.
* Other OSes (macOS / Linux builds): no DPAPI; files are plaintext as upstream, but the cookie file is
  still not written.

## The private-window sign-in and its risks

How it works (`PrivateWindowSignIn.kt`): a new empty profile in `signin-tmp\<random>`; Edge (or
Chrome / Brave / Chromium) opens Google's sign-in page in it **through the app's own proxy**; the app
watches the profile over Chrome DevTools until YouTube's sign-in cookies exist, takes the
youtube.com cookies, closes the browser and deletes the profile.

Measures and what was verified:
* **DevTools port**: `--remote-debugging-port=0 --remote-debugging-address=127.0.0.1`. Tested with
  Chrome 161 (Linux): random port, listens on `127.0.0.1` only, connections from another interface are
  refused, a WebSocket carrying a web page's `Origin` is refused (403), and after `Browser.close` the
  browser exits in about 0.1 s and the port is closed. The app also logs whether the port still
  answers after closing. **Risk while the window is open** (up to 15 minutes): any program running
  as the same Windows user could connect to that port and read the profile's cookies — the same
  attacker DPAPI cannot stop either.
* **Device Bound Session Credentials (DBSC) switched off** for that profile, because cookies bound to
  the browser's device key would stop working in the app within minutes:
  `--disable-features=EnableBoundSessionCredentials,DeviceBoundSessions,EnableChromeRefreshTokenBinding,EnableChromeRefreshTokenBindingUpgrade,EnableCookieBindingCookieUpgrade`
  and `--enable-features=BoundSessionCredentialsKillSwitch`.
  * Names checked against Chromium's source (Dec 2026): `DeviceBoundSessions`
    (net/base/features.cc) and `EnableBoundSessionCredentials`
    (components/signin/public/base/signin_switches.cc) are **on by default on Windows**; feature names
    come from the C++ identifier without the `k`.
  * A command-line `--disable-features` beats Finch field trials, but the enterprise policy
    `BoundSessionCredentialsEnabled` beats the flag (managed / work computers).
  * At every sign-in the app reads the browser's own command line back over DevTools
    (`SystemInfo.getInfo`) and logs whether the switches arrived (warning on screen if not), and
    10 minutes after signing in it checks once that YouTube still accepts the cookies (log
    `Fix/SignIn`).
  * Not verified: that Microsoft Edge honours every one of these names the same way (Edge is Chromium
    but has its own builds); no end-to-end test against Google's DBSC was possible outside Windows.
* **Proxy**: the window uses the app's proxy (`--proxy-server`). The usual setup is a **local proxy at
  `127.0.0.1:10810`** (v2rayN / Lemon "mixed" port, no password): Settings › Proxy › "Local proxy
  127.0.0.1:10810" detects whether the port speaks SOCKS5 or HTTP (it tries a SOCKS5 CONNECT and an
  HTTP CONNECT to www.youtube.com:443 on separate connections, SOCKS5 preferred when both work) and the
  browser then uses the same type; this works for the sign-in window. The app offers it once at first
  start when that port is open and no proxy is set. Test connection shows what the port answered
  ("SOCKS5 ✓ · HTTP ✓"). Checked against a real Xray socks/mixed + http inbound in the sandbox and in
  desktop CI. Browsers cannot log in to a
  **SOCKS5 proxy with a username and password**; the sign-in card then says so in red before you
  start (use an HTTP proxy, a SOCKS5 proxy without a password, or a VPN). The window is never opened
  without the proxy. With an **HTTP proxy with a password** the browser asks for it itself. The
  browser does not use the app's Secure DNS setting (through a proxy, names are resolved by the
  proxy).
* **What Google sees**: a normal sign-in from that browser on Windows at the proxy's IP; it may ask
  for 2-step verification. A new-device sign-in can trigger a Google security e-mail — expected.
* **What could leak**: the temporary profile holds a full Google session (google.com cookies too)
  while it exists; if the app is killed mid-sign-in it stays on disk until the next start / sign-in /
  sign-out deletes it. The app keeps only the youtube.com cookies.

## Linked phone (QR pairing) — unchanged parts

Upstream's LAN design is kept: the computer shows a QR with its addresses, port and a one-time
256-bit key; pairing gives the phone a per-phone long-lived key (sealed under the QR key); every later
request is AES-256-GCM sealed with that key, AAD = kind/direction/phoneId, with a fresh nonce the
computer must echo. The key never crosses the network in the clear. The LAN server listens on
TCP/UDP 48517 while a phone is paired; allow it in Windows Firewall for **Private networks only**.
"Location" in the session list is only the LAN address (no geolocation lookup).

## Threat model

| Threat | Mitigation | Residual |
| --- | --- | --- |
| Someone on the same Wi-Fi during pairing | Key only in the QR (camera); everything sealed | Someone who photographs the QR within 5 minutes **and** is on the LAN could pair; it shows in the computer's phone list and can be removed. Since no sign-ins travel, a rogue pairing gets library sync and can only sign the computer **out**. |
| Fake computer on the LAN | Reply must open with the key and echo the nonce | none known |
| Stolen phone | Can no longer push any sign-in (transfer off); can sign the computer out (denial of service only) | acceptable |
| Lost / stolen computer, files copied | DPAPI on settings, pairing keys and cookie columns; no plaintext cookie file | With the Windows password, files open. Revoke at Google › Security › Your devices; Sign out this computer from the phone when it is back on the LAN |
| Malware running as the Windows user | none effective (DPAPI is not a boundary against it) | can read sessions; revoke at Google |
| Leftover plaintext from older builds | Rows sealed in place at first start, `secure_delete`, WAL truncated, cookie file deleted | Old database pages may survive in Windows file-system history (Volume Shadow Copies, File History, backups) made before the upgrade; signing out at Google › Your devices ends those sessions |
| Replay of a captured sign-out | Phone key forgotten after it runs | — |
| Sign-in window abused | DevTools on 127.0.0.1, random port, web Origins refused, browser closed immediately, profile deleted | Same-user programs during the sign-in window |
| Iran filtering | No server involved; sign-in goes through the app's proxy | SOCKS5 with password cannot be used by the browser |

## Why not something else

| Option | Verdict |
| --- | --- |
| Copy the phone's sign-in to the computer (upstream Login sync) | Turned off: the computer would hold the **same** Google session as the phone, which can only be revoked at Google by signing out everywhere (the phone too). |
| Relay server | Needs hosting, becomes a target, easily filtered in Iran. |
| PAKE / Noise with a typed code | Adds nothing while the QR is scanned with the camera; worth it only for a typed short code. |
| Passkeys / WebAuthn | Need a relying-party server; cannot carry a YouTube cookie. |
| Keep DBSC on in the sign-in window | The cookies would be bound to that browser profile's key and stop working in the app. |

References: OWASP MASVS (STORAGE, CRYPTO, AUTH, NETWORK), OWASP ASVS v5 (V7 session management,
V11 cryptography), Microsoft DPAPI documentation, Chromium DBSC explainer and source
(net/base/features.cc, components/signin/public/base/signin_switches.cc), Chrome DevTools Protocol.

## Next steps (not built)

1. Optional lease: the computer signs itself out if its phone has not been seen for N days.
2. Per-phone keys wrapped by Android Keystore (phone) and TPM (computer).
3. Typed pairing code (SPAKE2, RFC 9382) when the camera cannot be used.
4. A local relay so the sign-in window can use a SOCKS5 proxy with a password.

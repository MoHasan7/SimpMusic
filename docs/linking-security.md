# SimpMusic Fix: linking the desktop app to the phone (design and threat model)

Status: December 2026. Applies to the `dev` branch of MoHasan7/SimpMusic (core patch
`fix/core/09-linked-sessions.patch` plus the app code in `composeApp/.../fix/linked/`).

## What the user wanted

1. Use the Windows app without signing in to YouTube / Spotify / Last.fm again.
2. The link should feel like Telegram: scan a QR on the phone, see the linked computer in a
   list (name, platform, last active, where from), end that session from the phone at any time,
   and sign out on the computer itself too.
3. No third-party server if possible (Iran: filtered internet, relays get blocked or become a
   target), strongest practical security.

## What already existed upstream (and was kept)

Upstream SimpMusic (maxrave-dev, GPL-3.0) is Kotlin Multiplatform. Its desktop app is Compose
Desktop on the JVM (`desktopApp` + `composeApp/src/jvmMain`), with a newer Rust (GPUI) front end
in `desktopRust` talking to a headless Kotlin server. The fork builds the Compose Desktop app.

Upstream already ships two LAN features in `core/service/loginSync`:

* **Login sync (v1, one-shot)**: the computer shows a QR `simpmusic://login-sync?h=<ips>&p=<port>&k=<32-byte key>`.
  The phone scans it, proves it holds the key by sealing a hello, the computer answers sealed
  with the same key, then the phone sends the sign-in bundle. AES-256-GCM, message kind and
  direction bound as associated data. The key never touches the network: it travels on the screen.
* **Library sync (v2, paired)**: same QR bootstrap, but pairing hands the phone a **per-phone
  long-lived 256-bit key** (sealed under the one-time QR key). Every later request names the phone
  (`X-SimpMusic-Phone`), is sealed with that phone's key, AAD = kind/direction/phoneId, every knock
  carries a fresh nonce and the computer must answer with it (proves it is the paired computer,
  whatever its IP today). Sign-ins can be sent over this channel and **are only applied after the
  user clicks Accept on the computer** (a stolen phone cannot silently switch the computer's account).
  The computer can remove a phone; a removed phone is told so under its own key.

This is a sound design for a LAN: authentication comes from the out-of-band QR (the camera is the
trusted channel), so there is no trust-on-first-use, and no server.

## What the fork adds (linked sessions)

* **Session details** on both sides: linked since, last active (time + the LAN address the other
  device used), and which sign-ins went over this link and when.
  * "Location" is only the local IP. No geolocation lookup is done: that would send the address
    to a third party and would be meaningless on a home LAN.
* **Sign out this computer** (phone → computer), new sealed message `POST /v2/signout`
  (`PairedSyncWire.SIGNOUT`), body `SignOutOrder{nonce, issuedAt}` sealed with the phone's key:
  1. The computer removes exactly the sign-ins it received from that phone:
     * YouTube: every Google account row whose e-mail came in a bundle from this phone (each row
       holds a cookie copy), and the active cookie when its account is one of those (or the cookie
       itself matches a stored fingerprint); the yt-dlp cookie file is blanked.
     * Spotify `sp_dc` and Last.fm session: only if the stored value is still the one received
       (compared by SHA-256 fingerprint), so a sign-in the user later made on the computer itself
       is not touched.
     * Only fingerprints (SHA-256) and e-mails are stored for this; never a second copy of a secret.
  2. It answers `SignOutAck{wiped}` sealed, then forgets the phone's key.
  3. The phone forgets the pairing once the computer confirms.
  4. **Replay**: after step 2 nothing opens under that key any more, so a captured order cannot be
     replayed. A replay before it runs only does what the user asked anyway.
  5. **Computer away** (off, asleep, other network): the order is stored on the phone
     (`signOutPendingSince`) and sent first in the next round, before any library data; the phone
     shows "Sign-out is waiting for …" with Cancel. The pairing stays until then.
* The computer shows a notice "<phone> ended this computer's linked session: signed out of …".
* The computer can still sign out by itself (Settings › account sign-out, as before) and can remove
  a phone (upstream).

## Honest limits

* **A YouTube sign-in copied to the computer is the same Google session**, not a new device
  session. Google sees one session (the phone's cookies). Consequences:
  * "Sign out this computer" deletes our copy on the computer. It cannot revoke anything at
    Google. If the computer is lost/stolen and still holds the copy, the only real revocation is
    Google Account › Security › "Sign out of all other sessions"/password change, which also signs
    the phone out (then sign in again on the phone).
  * Cookie rotation: Google may rotate some cookies; both copies keep working from the same
    session until Google expires it.
  * A truly independent desktop session needs a Google sign-in on the desktop itself (upstream's
    desktop sign-in / import from a browser), which then appears as its own entry in Google's
    device list and can be revoked there separately.
* Spotify `sp_dc` and Last.fm session keys are likewise bearer tokens of the same account
  session; Spotify's "Sign out everywhere" and Last.fm's application access page are the only
  server-side revocation.
* **Offline revocation is not instant**: a computer that never comes back on the same network
  never receives the order. There is no way around this without either a server (which the
  computer would have to poll, and which an attacker holding the computer can block) or a lease.
  A lease (computer wipes phone-sent sign-ins itself if the phone has not been seen for N days)
  is listed under next steps; it only limits exposure, it does not stop someone who already has
  the files.
* **Storage at rest on Windows**: like upstream, settings (cookies) and the pairing keys live in
  `%USERPROFILE%\.simpmusic\*.preferences_pb` unencrypted. Anyone with the Windows account (or
  malware running as the user) can read them. Next step: wrap these files with Windows DPAPI
  (CurrentUser scope, via JNA `Crypt32Util.cryptProtectData`, already a dependency) with a
  one-time migration. DPAPI does not stop malware running as the same user, so it is defence in
  depth, not a boundary. Android keeps them in the app's private storage (sandboxed).
  The data folder is shared with upstream SimpMusic Desktop if that is ever installed too.
* The LAN server listens on TCP/UDP 48517 while a phone is paired. Every route except pairing is
  sealed per phone, bodies are length-capped before authentication, and nothing is answered to a
  request that does not open. Windows Firewall will ask once; allow **Private networks only**.

## Why not something else

| Option | Verdict |
| --- | --- |
| Relay server (Telegram-style login via our own server) | Needs hosting, becomes a single target, and is easily filtered in Iran. Gives instant revocation only if the desktop can reach it. Not chosen. |
| QR with a public key + PAKE/SPAKE2 or Noise XX + short authentication string | Same security as the existing scheme *when the QR is scanned with the camera*: the QR already is an authenticated channel carrying a fresh 256-bit secret, so a PAKE adds nothing. PAKE/SAS becomes worth it for a **typed short code** (no camera); see next steps. |
| Passkeys / WebAuthn | Authenticate a user to a relying-party server; there is no server here and they cannot carry a Google cookie. |
| Device Bound Session Credentials (DBSC) / token binding | Chrome↔Google feature binding Google's own cookies to a TPM key; third-party apps cannot use it for YouTube cookies. Our own per-phone keys are already per-device; binding them to TPM/Keystore is a next step. |
| Copy Google OAuth tokens instead of cookies | SimpMusic uses web cookies (InnerTube); there is no OAuth client to mint a desktop-specific token. |

References: OWASP MASVS (MASVS-STORAGE, MASVS-CRYPTO, MASVS-AUTH, MASVS-NETWORK), OWASP ASVS
v5 (session management V7, cryptography V11), RFC 9382 (SPAKE2), the Noise Protocol Framework,
W3C/Chromium DBSC explainer, Microsoft DPAPI docs, Android Keystore docs.

## Threat model (summary)

| Threat | Mitigation | Residual |
| --- | --- | --- |
| Someone on the same Wi-Fi intercepts pairing | Key only in the QR (camera); everything AES-256-GCM | Someone who photographs the QR within its 5-minute window **and** is on the LAN could pair instead; it then shows up in the computer's phone list (name, last active, address) and can be removed there. Sign-ins still need Accept on the computer. |
| Fake computer on the LAN | Reply must open with the QR key / phone key and echo the nonce | none known |
| Stolen phone pushes sign-ins to the computer | Computer user must click Accept | — |
| Stolen phone ends the computer's session | Only removes what that phone sent (denial of service at worst) | acceptable |
| Lost / stolen computer | Sign out this computer (runs when it is next on the LAN) + Google "sign out everywhere" | see limits |
| Replay of a captured sign-out | Key forgotten after it runs | — |
| Malware on Windows as the user | none (files readable) | DPAPI planned, still readable by same-user malware |
| Iran filtering | No server involved; proxy settings do not apply to LAN addresses (local hosts bypass the proxy) | — |

## Next steps (not built yet)

1. DPAPI-wrapped desktop storage (settings + library_sync) with migration and fallback.
2. Optional lease on the computer (auto sign-out of phone-sent sign-ins after N days unseen).
3. Typed 8-character pairing code for when the camera cannot be used: SPAKE2 (RFC 9382) over the
   LAN with key confirmation, then the same per-phone key.
4. Per-phone keys wrapped by Android Keystore (phone) and DPAPI/TPM (computer).
5. Phone-side list of several computers (upstream pairs a phone with one computer).

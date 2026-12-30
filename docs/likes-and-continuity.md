# SimpMusic Fix: likes sync and continuity (phone ↔ Windows)

Android fix-34 and Windows desktop-v7. Code: `composeApp/.../fix/likes/`, `composeApp/.../fix/continuity/`,
core patches `fix/core/11-fix-account-likes.patch` and `fix/core/12-fix-continuity.patch`.

## 1. Likes synced with YouTube / YouTube Music

Settings › SimpMusic Fix › **Sync likes with YouTube** (on), **Sync likes now** (+ last result),
**Like both versions** (off), **Include YouTube liked videos** (off).

- **Heart = local favourite OR account like of the playing id OR account like of its counterpart**
  (song ATV ↔ music video OMV). Room `song.liked` stays the heart every screen reads; account likes are
  mirrored into it (`mirrorAccountLike`, no echo back to YouTube).
- **On play**: the `next` request the app already made (like glyph) is parsed as JSON (`FixLikeParser`):
  the player overlay's like for the playing id, the queue row's `playlistPanelVideoWrapperRenderer.counterpart`
  and the like toggle in each row menu. If YouTube names a counterpart without its like state, one extra
  `next` for that id. If it names no counterpart, the song's title/artist is matched against the liked ids
  from the last sync (brackets like "(Official Video)", " - Topic", "VEVO" folded) — no request.
- **Heart pressed here** (player, notification, island, song sheet, Android Auto, desktop): queued
  `like/like`, or `like/removelike` on the playing id **and** on the counterpart when that is what is liked
  (otherwise the heart would come back). Last op per id wins, sent 1.5 s apart, retried with backoff
  (30 s … 6 h, max 8 tries); HTTP 401/403 stops sending until "Resume sending likes".
- **Sync**: Liked music (`VLLM`, signed in, continuations followed) quickly on app start / while playing
  (at most every 30 min, additions only) and fully every 6 h (with removals). Android: WorkManager
  (6 h periodic + one-time retry, network required). Windows: the app's own ticker (every 5 min while it
  runs; AccountLikes decides what is due).
- **Removal guards**: only from a complete full sync, only hearts the sync itself turned on, never an id
  waiting in the queue or still liked through its counterpart, and more than 25 at once are held (Settings
  shows "Remove N hearts unliked elsewhere?").
- **Liked videos (LL)**, optional: read through YouTube Music; kept to songs/music videos/music uploads.
  Needed only when YouTube Music's "Show your liked music from YouTube" is off. If YouTube Music returns
  nothing for LL, Settings says so and only Liked music is used.
- Logs `Fix/Likes`; Android diagnostics report has a "Likes sync" section (counts only).

**Windows**: same code path (common `AccountLikes`, `SongRepository`, `FixLikeHook` in core); it uses the
desktop's own Google sign-in (separate, made in its private sign-in window). Nothing is shared between devices.

### Verified without a cookie (CI probe `fix/ci/likes_probe.py`, Dec 30 2026)
- Signed-out WEB_REMIX `next` (with visitor data) answers 200 with `likeButtonRenderer` (INDIFFERENT) and
  **no** wrapper/counterpart rows, in all variants (app body, radio body with musicVideoType). So the
  counterpart-in-`next` path can only be confirmed signed in; upstream already parses `counterpart` from
  signed-in queues, and the title match + extra `next` cover the case where it is missing.
- `browse VLLM` signed out: "Sign in to listen to your liked tracks". `browse VLLL` signed out on YouTube Music:
  only `microformat` (no content); on www.youtube.com WEB: "The playlist does not exist." So LL through
  YouTube Music is **unverified** (needs a cookie); the app reports it in Settings if it comes back empty.
- CI check `fix/ci/LikesParserCheck.kt` runs the parser on saved signed-in-shaped fixtures (new `isToggled`
  and old action-style menus, video/song roles swapped) and on the live signed-out responses, plus the
  queue/removal/title-match rules.

## 2. Continuity (Spotify-Connect-like)

Settings › SimpMusic Fix › **Continue & remote with your other device** (on), **Devices**,
**Continue from YouTube history on other networks** (on).

- **Transport**: the existing library-sync pairing (QR once). Core patch 12 adds one route, `/v2/remote`, on
  the computer's paired server (port 48517): sealed with AES-GCM under that phone's own pairing key, AAD
  binding kind + direction + phone id (same cipher as library sync). The app's message adds:
  - phone → computer: strictly increasing sequence number (computer stores the last per phone on disk) and
    send time within 10 min of the computer's clock → a recorded request cannot be replayed, also after a restart;
  - computer → phone: the reply echoes the request's random nonce → old replies cannot be replayed;
  - command ids run once; unknown kinds, out-of-range values and commands older than 60 s are dropped.
  No Google cookie, token or account detail is in any message — only what is playing.
- **The phone drives** (the computer cannot reach the phone): while SimpMusic is open on the phone or plays,
  it long-polls the computer (held up to 25 s, answered at once when something changes on either side).
  When the phone app is in the background and paused it sends one last state and stops (no battery use).
- **Now playing / remote**: Devices dialog shows the other device's song, position (runs on), queue; controls
  play/pause, previous/next, seek, volume, pick a queue row; **Play here** (load its queue + position here,
  pause it there) and **Play there** (hand this queue + position over, pause here).
- **Continue where you left off**: each side keeps the other's last state on disk; when this device is idle,
  a card offers "Continue from <device>" (or "Playing on <device>" → Play here / Remote).
- **Other network**: one read of the account's YouTube Music history (`FEmusic_history`) when the app opens
  and the other device isn't reachable; offers its newest song if it isn't what this device last had
  (song only, from the start). Needs "Send back listening data to Google" on the other device.
- Rejected on purpose: a private/unlisted playlist (or its description) as a "now playing mailbox". It would
  write to the account every few seconds/minutes (bot-like pattern on an account that already meets YouTube's
  bot checks), edits are rate-limited, it shows up in the library on every device, and positions would still
  be stale. No third-party server is used.
- Logs `Fix/Continuity`; Android diagnostics report has a "Continuity" section.

### Limits
- Remote control and live now-playing work only on the same network, with the two paired, and SimpMusic
  running on the computer; the computer can control the phone only while SimpMusic is open or playing on the
  phone. Guest/isolated Wi-Fi, VPNs that block LAN, or Windows "Public" network profile stop it.
- One paired computer per phone (library sync's model); the computer can have several phones.
- Clocks more than 10 min apart → requests refused (shown in Devices).
- The history fallback has no position and depends on the other device reporting plays to Google.
- Transfer reloads the stream on the receiving device (a short gap, not gapless).

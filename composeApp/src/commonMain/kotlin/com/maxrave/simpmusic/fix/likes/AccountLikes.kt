/*
 * SimpMusic Fix - a personal build of SimpMusic (GPL-3.0).
 *
 * One heart for SimpMusic, YouTube and YouTube Music:
 *   heart = local favourite  OR  account like of the playing id  OR  account like of its counterpart
 *   (song <-> music video). Room's `song.liked` stays the heart every screen, the notification, the
 *   island and "Liked songs" read, so account likes are MIRRORED into it (mirrorAccountLike, which
 *   does not echo back); a heart pressed here is queued and sent to the account (like/removelike).
 *
 * Needs core patch fix/core/11-fix-account-likes.patch (FixLikeHook, getAccountLike, mirrorAccountLike).
 * Shared by Android and the Windows app (common code); each platform only supplies the scheduler:
 * Android WorkManager (androidApp LikesSyncWorker), desktop a coroutine ticker (DesktopLikesScheduler).
 */

package com.maxrave.simpmusic.fix.likes

import com.maxrave.domain.data.model.browse.album.Track
import com.maxrave.domain.manager.DataStoreManager
import com.maxrave.domain.mediaservice.handler.MediaPlayerHandler
import com.maxrave.domain.repository.PlaylistRepository
import com.maxrave.domain.repository.SongRepository
import com.maxrave.domain.utils.FixAccountLike
import com.maxrave.domain.utils.FixLikeHook
import com.maxrave.domain.utils.Resource
import com.maxrave.domain.utils.YouTubeLikeStatus
import com.maxrave.domain.utils.toSongEntity
import com.maxrave.logger.Logger
import com.maxrave.simpmusic.fix.recognize.FixText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.lastOrNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

const val LIKES_SYNC_KEY = "fix_likes_sync" // default on (anything but "FALSE")
const val LIKES_BOTH_VERSIONS_KEY = "fix_likes_both_versions" // "TRUE" = like the counterpart too; default off
const val LIKES_INCLUDE_LL_KEY = "fix_likes_include_ll" // "TRUE" = also read YouTube "Liked videos"; default off
private const val STATE_KEY = "fix_likes_state_v1"
const val LIKES_TAG = "Fix/Likes"

object AccountLikes : KoinComponent {
    private const val TAG = LIKES_TAG

    private val dataStore: DataStoreManager by inject()
    private val songRepository: SongRepository by inject()
    private val playlistRepository: PlaylistRepository by inject()
    private val player: MediaPlayerHandler by inject()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Mutex()
    private val syncLock = Mutex()
    private val json = Json { ignoreUnknownKeys = true }
    private var flushJob: Job? = null

    /** Settings: the saved state (counts, last result, errors). */
    private val _state = MutableStateFlow(LikesState())
    val state: StateFlow<LikesState> = _state.asStateFlow()

    private val _syncing = MutableStateFlow(false)
    val syncing: StateFlow<Boolean> = _syncing.asStateFlow()

    /** Set by the platform: asks for a retry later on a network (Android: one-time WorkManager job). */
    var retryLater: (() -> Unit)? = null

    @kotlin.concurrent.Volatile
    private var installed = false

    fun install() {
        if (installed) return
        installed = true
        FixLikeHook.onLocalLikeChanged = { id, liked -> onLocalLikeChanged(id, liked) }
        scope.launch {
            _state.value = load()
            // App start: send what is still queued, then a quick sync (at most every 30 min).
            delay(20_000)
            runCatching { tick() }.onFailure { Logger.e(TAG, "start sync: ${it.message}") }
        }
        Logger.i(TAG, "installed")
    }

    private suspend fun signedIn(): Boolean = dataStore.loggedIn.first() == DataStoreManager.TRUE

    suspend fun enabled(): Boolean = signedIn() && dataStore.getString(LIKES_SYNC_KEY).first() != "FALSE"

    private suspend fun load(): LikesState =
        dataStore.getString(STATE_KEY).first()?.let { runCatching { json.decodeFromString(LikesState.serializer(), it) }.getOrNull() }
            ?: LikesState()

    private suspend fun edit(f: (LikesState) -> LikesState): LikesState =
        lock.withLock {
            val next = f(load())
            dataStore.putString(STATE_KEY, json.encodeToString(LikesState.serializer(), next))
            _state.value = next
            next
        }

    private fun now() = kotlin.time.Clock.System.now().toEpochMilliseconds()

    private fun bare(mediaId: String) = mediaId.removePrefix("Video")

    // ---------------------------------------------------------------- 1. on play (one `next`)

    /**
     * Called by SharedViewModel.getLikeStatus instead of songRepository.getLikeStatus, so a track
     * still costs ONE `next` request (two only when YouTube names a counterpart without its like
     * state). Returns the account info (the playing id's own status drives the YouTube-liked glyph),
     * or null when signed out / on error (the caller then falls back to the old path).
     */
    suspend fun onTrackPlaying(mediaId: String): FixAccountLike? {
        val videoId = bare(mediaId)
        val info = songRepository.getAccountLike(videoId) ?: return null
        if (!enabled()) return info
        scope.launch { runCatching { tick() } } // quick sync if due, queued ops
        var cid = info.counterpartId
        var likedIds = info.likedIds
        val st0 = load()
        // No counterpart in the response: the music video (or song) may still be liked on the
        // account under another id. Match the playing track's title/artist against liked ids.
        if (cid == null) {
            val meta = player.nowPlaying.value?.takeIf { bare(it.mediaId) == videoId }?.metadata
            val key = LikesLogic.titleKey(meta?.title, meta?.artist)
            val other = key?.let { st0.titleKeys[it] }?.takeIf { it != videoId }
            if (other != null) {
                cid = other
                if (other in st0.accountLiked) likedIds = likedIds + other
                Logger.d(TAG, "title match $videoId <-> $other")
            }
        }
        val st =
            edit { s ->
                var cp = s.counterpart
                if (cid != null) cp = cp + (videoId to cid) + (cid to videoId)
                var acc = s.accountLiked
                // Keep the snapshot honest for the ids `next` answered for, between full syncs.
                if (info.status != null) acc = if (videoId in likedIds) acc + videoId else acc - videoId
                if (info.counterpartId != null && info.counterpartStatus != null) {
                    acc = if (info.counterpartId in likedIds) acc + info.counterpartId!! else acc - info.counterpartId!!
                }
                s.copy(counterpart = cp, accountLiked = acc)
            }
        val pending = st.queue.any { it.videoId == videoId || it.videoId == cid }
        val local = songRepository.getSongById(videoId).first()?.liked == true
        when (LikesLogic.onPlay(likedIds.isNotEmpty(), local, videoId in st.mirrored, pending)) {
            HeartAction.MIRROR_ON -> {
                songRepository.mirrorAccountLike(videoId, true)
                edit { it.copy(mirrored = it.mirrored + videoId) }
                refreshHeart(videoId, true)
                Logger.i(TAG, "heart on from the account: $videoId (liked: $likedIds)")
            }
            HeartAction.MIRROR_OFF -> {
                songRepository.mirrorAccountLike(videoId, false)
                edit { it.copy(mirrored = it.mirrored - videoId) }
                refreshHeart(videoId, false)
                Logger.i(TAG, "heart off, unliked on the account: $videoId")
            }
            HeartAction.NONE -> Unit
        }
        return info
    }

    private fun refreshHeart(
        videoId: String,
        liked: Boolean,
    ) {
        val playing = player.nowPlaying.value?.mediaId?.let(::bare)
        if (playing == videoId) runCatching { player.like(liked) }
    }

    // ---------------------------------------------------------------- 2. heart pressed in the app

    private suspend fun onLocalLikeChanged(
        videoId: String,
        liked: Boolean,
    ) {
        if (!enabled()) return
        val st = load()
        val cid = st.counterpart[videoId]
        val bothVersions = dataStore.getString(LIKES_BOTH_VERSIONS_KEY).first() == "TRUE"
        val ops =
            LikesLogic.opsForLocalChange(
                videoId = videoId,
                liked = liked,
                counterpartId = cid,
                counterpartLikedOnAccount = cid != null && cid in st.accountLiked,
                bothVersions = bothVersions,
                now = now(),
            )
        edit { s ->
            s.copy(
                queue = LikesLogic.enqueue(s.queue, ops),
                mirrored = s.mirrored - videoId, // the user owns this heart now
                signInNeeded = false,
            )
        }
        Logger.i(TAG, "heart ${if (liked) "on" else "off"} in the app: queued ${ops.joinToString { (if (it.like) "like " else "removelike ") + it.videoId }}")
        flush()
    }

    /** Sends queued ops oldest first, 1.5 s apart; a failure spaces that op out and asks for a retry later. */
    fun flush(): Job {
        flushJob?.takeIf { it.isActive }?.let { return it }
        return scope
            .launch {
                if (!enabled()) return@launch
                while (true) {
                    val st = load()
                    if (st.signInNeeded) return@launch
                    val op = LikesLogic.nextDue(st.queue, now()) ?: break
                    val code =
                        runCatching {
                            withTimeoutOrNull(30_000) {
                                (if (op.like) songRepository.addToYouTubeLiked(op.videoId) else songRepository.removeFromYouTubeLiked(op.videoId))
                                    .first()
                            } ?: 0
                        }.getOrDefault(0)
                    when (code) {
                        200 -> {
                            edit { s ->
                                s.copy(
                                    queue = s.queue.filterNot { it.videoId == op.videoId && it.at == op.at },
                                    accountLiked = if (op.like) s.accountLiked + op.videoId else s.accountLiked - op.videoId,
                                    lastError = null,
                                )
                            }
                            Logger.i(TAG, "${if (op.like) "liked" else "unliked"} ${op.videoId} on the account")
                        }
                        401, 403 -> {
                            edit { it.copy(lastError = FixText.t("YouTube asks to sign in again ($code)", "یوتیوب ورود دوباره می‌خواهد ($code)"), signInNeeded = true) }
                            Logger.e(TAG, "like ${op.videoId}: HTTP $code, sending stopped until signed in again")
                            return@launch
                        }
                        else -> {
                            edit { s -> s.copy(queue = LikesLogic.afterFailure(s.queue, op, now()), lastError = FixText.t("Send failed ($code), will retry", "ارسال نشد ($code)، دوباره تلاش می‌شود")) }
                            Logger.w(TAG, "like ${op.videoId} failed ($code); retry ${op.tries + 1}/${LikesLogic.MAX_TRIES} later")
                            retryLater?.invoke()
                            return@launch
                        }
                    }
                    delay(LikesLogic.SEND_GAP_MS)
                }
            }.also { flushJob = it }
    }

    // ---------------------------------------------------------------- 3. periodic playlist sync

    /** Scheduler entry: queued ops, then a sync when one is due (quick ≤ every 30 min, full every 6 h). */
    suspend fun tick() {
        if (!enabled()) return
        flush().join()
        sync(force = false)
    }

    /** Settings › Sync now: a full sync right away. */
    fun syncNow() {
        scope.launch {
            runCatching {
                flush().join()
                sync(force = true)
            }.onFailure { e ->
                Logger.e(TAG, "sync now failed: ${e.message}")
                edit { it.copy(lastError = e.message ?: "sync failed") }
            }
        }
    }

    private suspend fun sync(force: Boolean) {
        if (!enabled()) return
        if (!syncLock.tryLock()) return
        try {
            val st = load()
            val t = now()
            val full = force || t - st.lastFullSync > LikesLogic.FULL_SYNC_MS
            if (!full && t - st.lastQuickSync < LikesLogic.QUICK_SYNC_MS) return
            _syncing.value = true
            val fetched = LinkedHashMap<String, Track>()
            var complete = true
            when (val r = readPlaylist("LM")) {
                null -> complete = false
                else -> r.forEach { fetched[it.videoId] = it }
            }
            var llUnavailable = st.llUnavailable
            if (dataStore.getString(LIKES_INCLUDE_LL_KEY).first() == "TRUE") {
                val ll = readPlaylist("LL")
                when {
                    ll == null -> complete = false
                    ll.isEmpty() -> llUnavailable = true // YouTube Music gave nothing for LL (see Settings)
                    else -> {
                        llUnavailable = false
                        ll.filter { LikesLogic.isMusic(it.videoType) }.forEach { if (it.videoId !in fetched) fetched[it.videoId] = it }
                    }
                }
            }
            if (fetched.isEmpty() && !complete) {
                edit { it.copy(lastError = FixText.t("Couldn't read Liked music", "خواندن آهنگ‌های پسندیده ممکن نشد"), lastQuickSync = t) }
                return
            }
            val pending = load().queue.map { it.videoId }.toSet()
            var added = 0
            for ((id, track) in fetched) {
                if (id in pending) continue
                val song = songRepository.getSongById(id).first()
                if (song?.liked == true) continue
                if (song == null) runCatching { songRepository.insertSong(track.toSongEntity()).first() }
                songRepository.mirrorAccountLike(id, true)
                edit { it.copy(mirrored = it.mirrored + id) }
                refreshHeart(id, true)
                added++
            }
            var removed = 0
            var held = emptyList<String>()
            if (full && complete) {
                val s = load()
                val candidates = LikesLogic.removalCandidates(s.accountLiked, fetched.keys, s.mirrored, pending, s.counterpart)
                if (LikesLogic.holdRemovals(candidates)) {
                    held = candidates
                    Logger.w(TAG, "holding ${candidates.size} unlikes (more than ${LikesLogic.MAX_AUTO_REMOVALS} at once)")
                } else {
                    candidates.forEach { id ->
                        songRepository.mirrorAccountLike(id, false)
                        refreshHeart(id, false)
                        removed++
                    }
                    edit { it.copy(mirrored = it.mirrored - candidates.toSet()) }
                }
            }
            val keys =
                fetched.values
                    .mapNotNull { tr -> LikesLogic.titleKey(tr.title, tr.artists?.firstOrNull()?.name)?.let { it to tr.videoId } }
                    .take(LikesLogic.MAX_TITLE_KEYS)
                    .toMap()
            edit {
                it.copy(
                    accountLiked = if (full && complete) fetched.keys.toSet() else it.accountLiked + fetched.keys,
                    titleKeys = if (full && complete) keys else (it.titleKeys + keys).entries.take(LikesLogic.MAX_TITLE_KEYS).associate { e -> e.key to e.value },
                    lastQuickSync = t,
                    lastFullSync = if (full && complete) t else it.lastFullSync,
                    lastResult = LikesLogic.summary(fetched.size, added, removed, held.size, FixText.fa),
                    lastResultAt = t,
                    lastError = if (complete) null else FixText.t("Partly synced", "همگام‌سازی ناقص"),
                    heldRemovals = held,
                    llUnavailable = llUnavailable,
                )
            }
            Logger.i(TAG, "sync ${if (full) "full" else "quick"}: ${fetched.size} liked on the account, +$added, -$removed, held ${held.size}, complete=$complete")
        } finally {
            _syncing.value = false
            syncLock.unlock()
        }
    }

    /** All tracks of LM/LL through YouTube Music (signed in, continuations followed); null on error. */
    private suspend fun readPlaylist(id: String): List<Track>? =
        runCatching {
            when (val r = withTimeoutOrNull(120_000) { playlistRepository.getFullPlaylistData(id, "").lastOrNull() }) {
                is Resource.Success -> r.data?.tracks.orEmpty()
                else -> {
                    Logger.w(TAG, "read $id failed: ${(r as? Resource.Error)?.message ?: "timeout"}")
                    null
                }
            }
        }.getOrElse {
            Logger.e(TAG, "read $id: ${it.message}")
            null
        }

    /** Settings: lets held unlikes through (the user checked them). */
    fun applyHeldRemovals() {
        scope.launch {
            val ids = load().heldRemovals
            ids.forEach { id ->
                songRepository.mirrorAccountLike(id, false)
                refreshHeart(id, false)
            }
            edit { it.copy(mirrored = it.mirrored - ids.toSet(), accountLiked = it.accountLiked - ids.toSet(), heldRemovals = emptyList()) }
            Logger.i(TAG, "applied ${ids.size} held unlikes")
        }
    }

    fun clearSignInNeeded() {
        scope.launch {
            edit { it.copy(signInNeeded = false, lastError = null) }
            flush()
        }
    }

    /** For diagnostics: counts only, no ids. */
    suspend fun diagnostics(): String {
        val s = load()
        return buildString {
            appendLine("on=${enabled()} signedIn=${signedIn()} bothVersions=${dataStore.getString(LIKES_BOTH_VERSIONS_KEY).first() == "TRUE"} includeLL=${dataStore.getString(LIKES_INCLUDE_LL_KEY).first() == "TRUE"}")
            appendLine("accountLiked=${s.accountLiked.size} mirrored=${s.mirrored.size} counterparts=${s.counterpart.size / 2} titleKeys=${s.titleKeys.size}")
            appendLine("queued=${s.queue.size} (max tries ${s.queue.maxOfOrNull { it.tries } ?: 0}) signInNeeded=${s.signInNeeded} heldUnlikes=${s.heldRemovals.size} llUnavailable=${s.llUnavailable}")
            appendLine("lastFull=${s.lastFullSync} lastQuick=${s.lastQuickSync} lastResult=${s.lastResult} lastError=${s.lastError}")
        }
    }

    /** The playing id's own account status for the glyph, from [info]. */
    fun glyphStatus(info: FixAccountLike): YouTubeLikeStatus = info.status ?: YouTubeLikeStatus.INDIFFERENT
}

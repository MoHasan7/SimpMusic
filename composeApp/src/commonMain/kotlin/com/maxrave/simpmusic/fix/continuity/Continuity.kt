/*
 * SimpMusic Fix - a personal build of SimpMusic (GPL-3.0).
 *
 * Spotify-Connect-like continuity between the phone and the paired computer:
 *  - "continue where you left off": each side keeps the other's last state (song, queue, position)
 *    and offers to continue it here;
 *  - now playing + remote control: see what plays on the other device and control it
 *    (play/pause, next/previous, seek, volume, pick a queue row);
 *  - transfer: "Play here" (take the other device's queue and position, pause it there) and
 *    "Play there" (hand this queue to the other device, pause here).
 *
 * Transport: core's paired LAN channel (fix/core/12, sealed per phone; see RemoteWire for the replay
 * protection). The computer serves, the phone drives: while SimpMusic is open on the phone (or plays)
 * the phone long-polls the computer, which answers at once when something changes there. When the two
 * are not on the same network, "continue" falls back to the account's YouTube Music history (song only,
 * no position), if the other device reports plays to Google.
 */

package com.maxrave.simpmusic.fix.continuity

import com.maxrave.common.Config
import com.maxrave.domain.data.model.browse.album.Track
import com.maxrave.domain.data.model.searchResult.songs.Album
import com.maxrave.domain.data.model.searchResult.songs.Artist
import com.maxrave.domain.data.model.searchResult.songs.Thumbnail
import com.maxrave.domain.extension.isVideo
import com.maxrave.domain.manager.DataStoreManager
import com.maxrave.domain.mediaservice.handler.MediaPlayerHandler
import com.maxrave.domain.mediaservice.handler.PlayerEvent
import com.maxrave.domain.mediaservice.handler.PlaylistType
import com.maxrave.domain.mediaservice.handler.QueueData
import com.maxrave.domain.repository.SongRepository
import com.maxrave.domain.utils.FixPlayGuard
import com.maxrave.domain.utils.FixRemoteHook
import com.maxrave.domain.utils.FixRemoteResult
import com.maxrave.logger.Logger
import com.maxrave.simpmusic.fix.recognize.FixText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import kotlin.random.Random

const val CONTINUITY_KEY = "fix_continuity" // default on
const val CONTINUITY_HISTORY_KEY = "fix_continuity_history" // default on: account history when not on the same Wi-Fi
const val CONTINUITY_TAG = "Fix/Continuity"
private const val OTHER_STATE_KEY = "fix_cont_state_other"
private const val OTHER_STATE_AT_KEY = "fix_cont_state_other_at"
private const val DISMISSED_KEY = "fix_cont_dismissed"
private const val SEQ_KEY_PREFIX = "fix_cont_seq_"

/** The other device as this one sees it. */
data class PeerView(
    val id: String,
    val name: String,
    /** Its last known state; [stateAt] is when it arrived here (this device's clock). */
    val state: RemoteState?,
    val stateAt: Long,
    /** A message went through within the last minute. */
    val connected: Boolean,
    val lastContactAt: Long,
    /** Why it can't be reached / was refused, worded for the user; null when fine. */
    val problem: String? = null,
    /** Offset to add to this device's clock to get the other's (for positions). */
    val clockOffsetMs: Long = 0,
) {
    /** Heard from within the last 90 s: its state is live (it can be controlled, positions run on). */
    fun live(now: Long): Boolean = connected && now - lastContactAt < 90_000
}

/** A "continue" offer from the account's history (other network). */
data class HistoryOffer(
    val track: Track,
)

object Continuity : KoinComponent {
    private const val TAG = CONTINUITY_TAG
    private val dataStore: DataStoreManager by inject()
    private val handler: MediaPlayerHandler by inject()
    private val songRepository: SongRepository by inject()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    var isComputer: Boolean = false
        private set

    @kotlin.concurrent.Volatile
    private var installed = false

    /** Set by the UI host while a SimpMusic screen is visible (phone: keeps the link alive). */
    val uiVisible = MutableStateFlow(false)

    /** The devices dialog (Settings, the continue card, ...). */
    val showDevices = MutableStateFlow(false)

    private val _peers = MutableStateFlow<List<PeerView>>(emptyList())
    val peers: StateFlow<List<PeerView>> = _peers.asStateFlow()

    private val _historyOffer = MutableStateFlow<HistoryOffer?>(null)
    val historyOffer: StateFlow<HistoryOffer?> = _historyOffer.asStateFlow()

    /** Last few events for diagnostics (no ids of the account, only song ids/titles and outcomes). */
    @kotlin.concurrent.Volatile
    private var events: List<String> = emptyList()

    private fun event(s: String) {
        events = (events + "${now()} $s").takeLast(30)
        Logger.i(TAG, s)
    }

    private fun now() = kotlin.time.Clock.System.now().toEpochMilliseconds()

    private fun newId(): String = Random.nextLong().toULong().toString(16) + Random.nextLong().toULong().toString(16)

    suspend fun enabled(): Boolean = dataStore.getString(CONTINUITY_KEY).first() != "FALSE"

    fun install(isComputer: Boolean) {
        if (installed) return
        installed = true
        this.isComputer = isComputer
        LocalWatcher.start(scope)
        if (isComputer) {
            FixRemoteHook.onRequest = { phoneId, phoneName, body -> onPhoneRequest(phoneId, phoneName, body) }
        } else {
            PhoneLink.start(scope)
        }
        scope.launch {
            // The other device's last state, kept across restarts for "continue where you left off".
            val saved = dataStore.getString(OTHER_STATE_KEY).first()?.let { runCatching { RemoteWire.json.decodeFromString(RemoteState.serializer(), it) }.getOrNull() }
            val at = dataStore.getString(OTHER_STATE_AT_KEY).first()?.toLongOrNull() ?: 0
            if (saved != null && _peers.value.isEmpty()) {
                _peers.value = listOf(PeerView("saved", saved.deviceName, saved, at, connected = false, lastContactAt = at))
            }
        }
        // A fresh sign-in (e.g. the computer's first Google sign-in after the app was opened signed out):
        // read the account history once then too, not only at app open. Reads only; nothing is written.
        scope.launch {
            var first = true
            dataStore.loggedIn
                .kotlinFlowMapCombine(dataStore.cookie)
                .collect { (logged, cookieHash) ->
                    if (first) {
                        first = false
                        lastSignIn = if (logged) cookieHash else null
                        return@collect
                    }
                    if (logged && cookieHash != lastSignIn) {
                        lastSignIn = cookieHash
                        event("signed in: checking the account history once")
                        checkAccountHistory(afterSignIn = true)
                    } else if (!logged) {
                        lastSignIn = null
                    }
                }
        }
        Logger.i(TAG, "installed (${if (isComputer) "computer" else "phone"})")
    }

    @kotlin.concurrent.Volatile
    private var lastSignIn: Int? = null

    private fun kotlinx.coroutines.flow.Flow<String>.kotlinFlowMapCombine(cookie: kotlinx.coroutines.flow.Flow<String>) =
        kotlinx.coroutines.flow
            .combine(this, cookie) { l, c -> (l == com.maxrave.domain.manager.DataStoreManager.TRUE && c.isNotEmpty()) to c.hashCode() }
            .distinctUntilChanged()

    // =================================================================== local player

    /** What this device plays, for the other one. Player calls happen on the main thread (Media3 needs it). */
    suspend fun snapshot(): RemoteState =
        withContext(Dispatchers.Main) {
            val item = handler.nowPlaying.value?.takeIf { it.mediaId.isNotEmpty() }
            val queueData = handler.queueData.value?.data
            val list = queueData?.listTracks.orEmpty()
            val index = handler.currentSongIndex.value
            val id = item?.mediaId?.removePrefix("Video")
            val currentTrack =
                handler.nowPlayingState.value.track?.takeIf { it.videoId == id }
                    ?: list.getOrNull(index)?.takeIf { it.videoId == id }
                    ?: list.firstOrNull { it.videoId == id }
            val current =
                when {
                    item == null || id.isNullOrEmpty() -> null
                    currentTrack != null -> currentTrack.toRemote(isVideo = item.isVideo())
                    else ->
                        RemoteTrack(
                            videoId = id,
                            title = item.metadata.title ?: "",
                            artists = listOfNotNull(item.metadata.artist),
                            artworkUrl = item.metadata.artworkUri,
                            isVideo = item.isVideo(),
                        )
                }
            // Up to MAX_QUEUE rows around the current one, so the other side can load the same queue.
            val from = (index - 10).coerceAtLeast(0)
            val window = list.drop(from).take(RemoteWire.MAX_QUEUE)
            val control = handler.controlState.value
            RemoteState(
                deviceName = if (isComputer) "Computer" else "Phone",
                current = current,
                positionMs = runCatching { handler.getProgress() }.getOrDefault(0L).coerceAtLeast(0),
                durationMs = runCatching { handler.getPlayerDuration() }.getOrDefault(0L).coerceAtLeast(0),
                playing = control.isPlaying,
                volume = control.volume,
                liked = control.isLiked,
                queue = window.map { it.toRemote(isVideo = false) },
                queueIndex = if (index >= from && index - from < window.size) index - from else -1,
                queueOffset = from,
                queueName = queueData?.playlistName,
                sampledAt = now(),
            )
        }

    private fun Track.toRemote(isVideo: Boolean) =
        RemoteTrack(
            videoId = videoId,
            title = title,
            artists = artists.orEmpty().map { it.name },
            artworkUrl = thumbnails?.lastOrNull()?.url,
            durationSec = durationSeconds,
            videoType = videoType,
            albumId = album?.id?.ifEmpty { null },
            albumName = album?.name?.ifEmpty { null },
            isVideo = isVideo,
        )

    private fun RemoteTrack.toTrack() =
        Track(
            album = albumId?.let { Album(it, albumName ?: "") },
            artists = artists.map { Artist(id = null, name = it) },
            duration = durationSec?.let { "${it / 60}:${(it % 60).toString().padStart(2, '0')}" },
            durationSeconds = durationSec,
            isAvailable = true,
            isExplicit = false,
            likeStatus = null,
            thumbnails = artworkUrl?.let { listOf(Thumbnail(544, it, 544)) },
            title = title,
            videoId = videoId,
            videoType = videoType,
            category = null,
            feedbackTokens = null,
            resultType = null,
        )

    /** Runs one command from the other device on this player. Remote presses count as the user's own. */
    private suspend fun execute(
        c: RemoteCommand,
        fromName: String,
    ) {
        event("run ${c.kind} from $fromName")
        withContext(Dispatchers.Main) {
            val playing = handler.controlState.value.isPlaying
            when (c.kind) {
                Cmd.PLAY ->
                    if (!playing) {
                        FixPlayGuard.recordPlay("remote play pressed on $fromName")
                        handler.onPlayerEvent(PlayerEvent.PlayPause)
                    }
                Cmd.PAUSE -> if (playing) handler.onPlayerEvent(PlayerEvent.PlayPause)
                Cmd.TOGGLE -> {
                    if (!playing) FixPlayGuard.recordPlay("remote play/pause pressed on $fromName")
                    handler.onPlayerEvent(PlayerEvent.PlayPause)
                }
                Cmd.NEXT -> handler.onPlayerEvent(PlayerEvent.Next)
                Cmd.PREV -> handler.onPlayerEvent(PlayerEvent.Previous)
                Cmd.SEEK -> c.positionMs?.let { handler.player.seekTo(it) }
                Cmd.VOLUME -> c.volume?.let { handler.onPlayerEvent(PlayerEvent.UpdateVolume(it)) }
                Cmd.PLAY_INDEX -> {
                    val list = handler.queueData.value?.data?.listTracks.orEmpty()
                    val i = c.index ?: -1
                    if (i in list.indices && (c.videoId == null || list[i].videoId == c.videoId)) {
                        FixPlayGuard.recordPlay("remote pick (row $i) on $fromName")
                        handler.playMediaItemInMediaSource(i)
                    } else {
                        Logger.w(TAG, "pick ignored: row $i is not ${c.videoId} here")
                    }
                }
                Cmd.TAKE_OVER -> Unit // below, off the main thread (it waits for the song to load)
            }
        }
        if (c.kind == Cmd.TAKE_OVER) c.state?.let { load(it, fromName) }
    }

    /**
     * Loads [s]'s queue here at its position and plays it ("Play here", "Continue", or the other
     * device's "Play there"). Every caller is a press by the user on one of the two devices.
     */
    suspend fun load(
        s: RemoteState,
        fromName: String,
        clockOffsetMs: Long = 0,
    ) {
        val cur = s.current ?: return
        val tracks = s.queue.ifEmpty { listOf(cur) }.map { it.toTrack() }
        val index =
            s.queueIndex.takeIf { it in tracks.indices && tracks[it].videoId == cur.videoId }
                ?: tracks.indexOfFirst { it.videoId == cur.videoId }.takeIf { it >= 0 }
                ?: 0
        val list = if (tracks.getOrNull(index)?.videoId == cur.videoId) tracks else listOf(cur.toTrack())
        val i = if (list === tracks) index else 0
        val position = s.positionAt(now() + clockOffsetMs)
        event("load ${cur.videoId} at ${position / 1000}s from $fromName (${list.size} in queue)")
        FixPlayGuard.recordPlay("continue/transfer from $fromName")
        withContext(Dispatchers.Main) {
            handler.reset()
            handler.setQueueData(
                QueueData.Data(
                    listTracks = ArrayList(list),
                    firstPlayedTrack = list[i],
                    playlistId = null,
                    playlistName = s.queueName ?: FixText.t("From $fromName", "از $fromName"),
                    playlistType = PlaylistType.PLAYLIST,
                    continuation = null,
                ),
            )
        }
        withContext(Dispatchers.Main) { handler.loadMediaItem(list[i], Config.PLAYLIST_CLICK, i) }
        if (position > 3_000) {
            // Seek once the song is the one loaded and the player knows its length.
            withTimeoutOrNull(20_000) {
                handler.nowPlaying.first { it?.mediaId?.removePrefix("Video") == cur.videoId }
                while (withContext(Dispatchers.Main) { handler.getPlayerDuration() } <= 0) delay(200)
            }
            withContext(Dispatchers.Main) { handler.player.seekTo(position) }
        }
    }

    // =================================================================== user actions (UI)

    /** Remote control of [peerId]: sends [kind] (with its values) to that device. */
    fun control(
        peerId: String,
        kind: String,
        positionMs: Long? = null,
        volume: Float? = null,
        index: Int? = null,
        videoId: String? = null,
    ) {
        val c = RemoteCommand(newId(), kind, positionMs, volume, index, videoId, issuedAt = now(), from = if (isComputer) "computer" else "phone")
        send(peerId, c)
    }

    /** Picks row [row] of the queue window [s] shows (the other device's full-queue index is offset + row). */
    fun controlPick(
        peerId: String,
        s: RemoteState,
        row: Int,
    ) {
        val t = s.queue.getOrNull(row) ?: return
        control(peerId, Cmd.PLAY_INDEX, index = s.queueOffset + row, videoId = t.videoId)
    }

    /** "Play here": take the other device's queue and position, and pause it there. */
    fun playHere(peerId: String) {
        val peer = _peers.value.firstOrNull { it.id == peerId } ?: return
        val s = peer.state ?: return
        scope.launch {
            val live = peer.live(now())
            if (live && s.playing) send(peerId, RemoteCommand(newId(), Cmd.PAUSE, issuedAt = now()))
            // A state that is not live is where it stopped: no running on from its sample time.
            load(if (live) s else s.copy(playing = false), peer.name, if (live) peer.clockOffsetMs else 0L)
            dismissOffer()
        }
    }

    /** "Play there": hand this device's queue and position to the other device, and pause here. */
    fun playThere(peerId: String) {
        scope.launch {
            val s = snapshot()
            if (s.current == null) return@launch
            send(peerId, RemoteCommand(newId(), Cmd.TAKE_OVER, state = s, issuedAt = now()))
            if (s.playing) withContext(Dispatchers.Main) { handler.onPlayerEvent(PlayerEvent.PlayPause) }
            event("handed ${s.current?.videoId} to the other device")
        }
    }

    private fun send(
        peerId: String,
        c: RemoteCommand,
    ) {
        if (isComputer) {
            ComputerSide.queueFor(peerId, c)
        } else {
            PhoneLink.queue(c)
        }
    }

    /** Hides the continue card until there is something new ([key] = the card's own key). */
    suspend fun dismissOffer(key: String? = null) {
        val k = key ?: _peers.value.firstOrNull()?.state?.let { ContinueRule.offerKey(it) } ?: return
        dataStore.putString(DISMISSED_KEY, k)
        dismissed.value = k
    }

    /** The dismissed card key, live for the UI. */
    val dismissed = MutableStateFlow<String?>(null)

    suspend fun dismissedKey(): String? = dismissed.value ?: dataStore.getString(DISMISSED_KEY).first().also { dismissed.value = it }

    /** For the continue card: is this device busy, and what is loaded here. */
    suspend fun localBrief(): Triple<Boolean, String?, Long> =
        withContext(Dispatchers.Main) {
            Triple(
                handler.controlState.value.isPlaying,
                handler.nowPlaying.value?.mediaId?.removePrefix("Video"),
                runCatching { handler.getProgress() }.getOrDefault(0L),
            )
        }

    fun nowMs(): Long = now()

    /** Continue from the account history (other network): the song from its start. */
    fun playHistoryOffer() {
        val offer = _historyOffer.value ?: return
        _historyOffer.value = null
        scope.launch {
            FixPlayGuard.recordPlay("continue from account history")
            event("continue ${offer.track.videoId} from the account history")
            withContext(Dispatchers.Main) {
                handler.reset()
                handler.setQueueData(
                    QueueData.Data(
                        listTracks = arrayListOf(offer.track),
                        firstPlayedTrack = offer.track,
                        playlistId = null,
                        playlistName = FixText.t("From your YouTube history", "از تاریخچه یوتیوب شما"),
                        playlistType = PlaylistType.PLAYLIST,
                        continuation = null,
                    ),
                )
            }
            withContext(Dispatchers.Main) { handler.loadMediaItem(offer.track, Config.SONG_CLICK, null) }
        }
    }

    /**
     * App opened with nothing playing and no fresh state from the other device over the LAN: the
     * account's newest YouTube Music history entry, when it is not what this device played last.
     */
    fun checkAccountHistory(afterSignIn: Boolean = false) {
        scope.launch {
            if (!enabled() || dataStore.getString(CONTINUITY_HISTORY_KEY).first() == "FALSE") return@launch
            // let the LAN link answer first; after a sign-in, also let the new cookie reach the client
            delay(if (afterSignIn) 6_000 else 4_000)
            val peer = _peers.value.firstOrNull()
            if (peer != null && peer.live(now())) return@launch
            if (withContext(Dispatchers.Main) { handler.controlState.value.isPlaying }) return@launch
            var history = songRepository.fixAccountHistory(1)
            if (history == null && afterSignIn) {
                // The first read right after signing in can still go out signed out: one more try.
                delay(10_000)
                history = songRepository.fixAccountHistory(1)
            }
            event("account history read (${if (afterSignIn) "after sign-in" else "app open"}): ${if (history == null) "signed out or failed" else "${history.size} song"}")
            val top = history?.firstOrNull() ?: return@launch
            val local = withContext(Dispatchers.Main) { handler.nowPlaying.value?.mediaId?.removePrefix("Video") }
            // The restored queue (paused at start) is this device's own last song.
            if (top.videoId == local) return@launch
            if (dismissedKey() == "history|${top.videoId}") return@launch
            _historyOffer.value = HistoryOffer(top)
            event("account history offers ${top.videoId}")
        }
    }

    suspend fun dismissHistoryOffer() {
        _historyOffer.value?.let {
            dataStore.putString(DISMISSED_KEY, "history|${it.track.videoId}")
            dismissed.value = "history|${it.track.videoId}"
        }
        _historyOffer.value = null
    }

    // =================================================================== shared peer bookkeeping

    internal suspend fun rememberOther(
        id: String,
        name: String,
        state: RemoteState?,
        problem: String?,
        connected: Boolean,
        clockOffsetMs: Long,
    ) {
        val t = now()
        val old = _peers.value.firstOrNull { it.id == id } ?: _peers.value.firstOrNull { it.id == "saved" }
        val view =
            PeerView(
                id = id,
                name = name,
                state = state ?: old?.state,
                stateAt = if (state != null) t else old?.stateAt ?: 0L,
                connected = connected,
                lastContactAt = if (connected) t else old?.lastContactAt ?: 0L,
                problem = problem,
                clockOffsetMs = if (connected) clockOffsetMs else old?.clockOffsetMs ?: 0L,
            )
        _peers.value = listOf(view) + _peers.value.filterNot { it.id == id || it.id == "saved" }
        // Kept on disk for "continue" after a restart; written only when the song/place changes.
        val key = state?.let { "$name|${it.changeKey()}" }
        if (state?.current != null && key != lastSavedKey) {
            lastSavedKey = key
            dataStore.putString(OTHER_STATE_KEY, RemoteWire.json.encodeToString(RemoteState.serializer(), state.copy(deviceName = name)))
            dataStore.putString(OTHER_STATE_AT_KEY, t.toString())
        }
    }

    @kotlin.concurrent.Volatile
    private var lastSavedKey: String? = null

    internal suspend fun markUnreachable(problem: String) {
        val list = _peers.value
        if (list.isEmpty()) return
        _peers.value = list.map { it.copy(connected = false, problem = problem) }
    }

    internal suspend fun runCommands(
        commands: List<RemoteCommand>,
        fromName: String,
    ) = commands.forEach { c ->
        runCatching { execute(c, fromName) }.onFailure { Logger.e(TAG, "command ${c.kind} failed: ${it.message}") }
    }

    // =================================================================== computer side

    private suspend fun onPhoneRequest(
        phoneId: String,
        phoneName: String,
        body: ByteArray,
    ): ByteArray = ComputerSide.handle(phoneId, phoneName, body)

    internal object ComputerSide {
        private class Session(
            val outgoing: MutableList<RemoteCommand> = mutableListOf(),
            val ran: ArrayDeque<String> = ArrayDeque(),
            var lastSeq: Long = 0,
        )

        private val sessions = mutableMapOf<String, Session>()
        private val lock = Mutex()
        private val wake = MutableStateFlow(0L)

        fun bump() {
            wake.value = wake.value + 1
        }

        fun queueFor(
            phoneId: String,
            c: RemoteCommand,
        ) {
            Continuity.scope.launch {
                lock.withLock { sessions.getOrPut(phoneId) { Session() }.outgoing += c }
                bump()
            }
        }

        suspend fun handle(
            phoneId: String,
            phoneName: String,
            body: ByteArray,
        ): ByteArray {
            val req = RemoteWire.decodeRequest(body) ?: return RemoteWire.encodeReply(ComputerReply(nonce = "", accepted = false, refused = "unreadable message"))
            if (!Continuity.enabled()) {
                return RemoteWire.encodeReply(ComputerReply(nonce = req.nonce, accepted = false, refused = "continuity is off on the computer", now = Continuity.now()))
            }
            val t = Continuity.now()
            val (accepted, toRun) =
                lock.withLock {
                    val s = sessions.getOrPut(phoneId) { Session() }
                    if (s.lastSeq == 0L) s.lastSeq = Continuity.dataStore.getString(SEQ_KEY_PREFIX + phoneId).first()?.toLongOrNull() ?: 0
                    val why = ReplayGuard.check(s.lastSeq, req.seq, req.sentAt, t)
                    if (why != null) {
                        Logger.w(TAG, "request from $phoneName refused: $why")
                        return RemoteWire.encodeReply(ComputerReply(nonce = req.nonce, accepted = false, refused = why, now = t))
                    }
                    s.lastSeq = req.seq
                    // Acked commands are done; stale ones are dropped.
                    s.outgoing.removeAll { it.id in req.acks || t - it.issuedAt > RemoteWire.COMMAND_TTL_MS }
                    val run = CommandFilter.collapse(CommandFilter.runnable(req.commands, s.ran.toSet(), req.sentAt))
                    run.forEach { s.ran.addLast(it.id) }
                    while (s.ran.size > 200) s.ran.removeFirst()
                    true to run
                }
            Continuity.dataStore.putString(SEQ_KEY_PREFIX + phoneId, req.seq.toString())
            Continuity.rememberOther(phoneId, phoneName, req.state, null, connected = true, clockOffsetMs = req.sentAt - t)
            if (toRun.isNotEmpty()) Continuity.runCommands(toRun, phoneName)
            // Long poll: hold the answer until this computer's playback changes or a command waits.
            val start = wake.value
            val hasOut = lock.withLock { sessions[phoneId]?.outgoing?.isNotEmpty() == true }
            if (req.waitMs > 0 && !hasOut && req.knownRev == LocalWatcher.rev.value && toRun.isEmpty()) {
                withTimeoutOrNull(req.waitMs.coerceAtMost(RemoteWire.MAX_WAIT_MS)) { wake.first { it != start } }
            }
            val out = lock.withLock { sessions[phoneId]?.outgoing?.toList().orEmpty() }
            return RemoteWire.encodeReply(
                ComputerReply(
                    nonce = req.nonce,
                    accepted = accepted,
                    state = Continuity.snapshot(),
                    rev = LocalWatcher.rev.value,
                    commands = out,
                    done = req.commands.map { it.id },
                    now = Continuity.now(),
                ),
            )
        }

        fun describe(): String =
            sessions.entries.joinToString("; ") { (id, s) -> "${id.take(6)}…: lastSeq=${s.lastSeq} waiting=${s.outgoing.size}" }.ifEmpty { "no phone has called" }
    }

    // =================================================================== phone side

    internal object PhoneLink {
        private val outgoing = mutableListOf<RemoteCommand>()
        private val acks = mutableListOf<String>()
        private val ran = ArrayDeque<String>()
        private val lock = Mutex()
        private val kick = Channel<Unit>(Channel.CONFLATED)
        private var lastSeq = 0L
        private var knownRev = -1L
        private var job: Job? = null

        @kotlin.concurrent.Volatile
        var status: String = "not started"

        fun queue(c: RemoteCommand) {
            Continuity.scope.launch {
                lock.withLock { outgoing += c }
                kick.trySend(Unit)
            }
        }

        fun poke() {
            kick.trySend(Unit)
        }

        fun start(scope: CoroutineScope) {
            if (job != null) return
            job = scope.launch { loop() }
        }

        private suspend fun loop() {
            var failures = 0
            var lastSent = 0L
            var idleSent = false
            while (currentCoroutineContextActive()) {
                val peer = runCatching { FixRemoteHook.pairedPeer?.invoke() }.getOrNull()
                val call = FixRemoteHook.phoneCall
                if (peer == null || call == null || !Continuity.enabled()) {
                    status = if (peer == null) "not paired with a computer" else "off"
                    waitOrKick(30_000)
                    continue
                }
                val playing = withContext(Dispatchers.Main) { Continuity.handler.controlState.value.isPlaying }
                val hasOut = lock.withLock { outgoing.isNotEmpty() }
                val active = Continuity.uiVisible.value || playing || hasOut
                if (active) {
                    idleSent = false
                } else {
                    // Idle in the background: one last state when it went idle (and after any change),
                    // then nothing (no battery use; the computer keeps it for "continue").
                    status = "idle (app in background, nothing playing)"
                    if (idleSent && !LocalWatcher.changedSince(lastSent)) {
                        waitOrKick(60_000)
                        continue
                    }
                    idleSent = true
                }
                val t = Continuity.now()
                lastSeq = ReplayGuard.nextSeq(lastSeq, t)
                val nonce = Continuity.newId()
                val (cmds, ackList) = lock.withLock { outgoing.toList() to acks.toList() }
                val wait = if (cmds.isNotEmpty() || !active || LocalWatcher.changedSince(lastSent)) 0L else RemoteWire.MAX_WAIT_MS
                val req =
                    PhoneRequest(
                        seq = lastSeq,
                        nonce = nonce,
                        sentAt = t,
                        state = Continuity.snapshot(),
                        commands = cmds,
                        acks = ackList,
                        waitMs = wait,
                        knownRev = knownRev,
                    )
                lastSent = t
                val result: FixRemoteResult? =
                    coroutineScopeSelect(wait) {
                        call(RemoteWire.encodeRequest(req), wait + 15_000)
                    }
                if (result == null) continue // kicked: something changed here, send again now
                val reply = result.reply?.let { RemoteWire.decodeReply(it) }
                if (reply == null || reply.nonce != nonce) {
                    failures++
                    val why = problemText(result.error, reply)
                    status = "failed: ${result.error ?: "bad reply"}"
                    Continuity.markUnreachable(why)
                    waitOrKick(backoff(failures))
                    continue
                }
                if (!reply.accepted) {
                    failures++
                    status = "refused: ${reply.refused}"
                    Continuity.markUnreachable(FixText.t("The computer refused: ${reply.refused}", "رایانه نپذیرفت: ${reply.refused}"))
                    waitOrKick(backoff(failures).coerceAtLeast(30_000))
                    continue
                }
                failures = 0
                status = "connected"
                knownRev = reply.rev
                lock.withLock {
                    outgoing.removeAll { it.id in reply.done }
                    acks.removeAll { it in ackList }
                }
                val toRun = CommandFilter.collapse(CommandFilter.runnable(reply.commands, ran.toSet(), reply.now))
                toRun.forEach {
                    ran.addLast(it.id)
                    if (ran.size > 200) ran.removeFirst()
                }
                lock.withLock { acks += reply.commands.map { it.id } }
                val name = peer.name
                Continuity.rememberOther(peer.desktopId, name, reply.state, null, connected = true, clockOffsetMs = reply.now - Continuity.now())
                if (toRun.isNotEmpty()) Continuity.runCommands(toRun, name)
                if (lock.withLock { acks.isNotEmpty() }) continue // tell the computer at once
                if (!active) waitOrKick(60_000)
            }
        }

        private fun backoff(failures: Int): Long =
            when {
                failures <= 1 -> 5_000L
                failures == 2 -> 15_000L
                failures == 3 -> 30_000L
                else -> if (Continuity.uiVisible.value) 60_000L else 120_000L
            }

        private fun problemText(
            error: String?,
            reply: ComputerReply?,
        ): String =
            when (error) {
                FixRemoteResult.NOT_PAIRED -> FixText.t("Not paired with a computer", "با رایانه‌ای جفت نشده")
                FixRemoteResult.NO_PERMISSION -> FixText.t("Allow \"Nearby devices / local network\" for SimpMusic", "دسترسی «دستگاه‌های نزدیک / شبکه محلی» را به SimpMusic بدهید")
                FixRemoteResult.UNREACHABLE -> FixText.t("Computer not found on this network (same Wi-Fi? SimpMusic open there?)", "رایانه در این شبکه پیدا نشد (همان وای‌فای؟ SimpMusic آنجا باز است؟)")
                FixRemoteResult.REFUSED, FixRemoteResult.REVOKED -> FixText.t("The computer no longer knows this phone: pair again", "رایانه این گوشی را نمی‌شناسد: دوباره جفت کنید")
                else -> if (reply == null) FixText.t("No valid answer from the computer", "پاسخ معتبری از رایانه نیامد") else FixText.t("Answer did not match the request (ignored)", "پاسخ با درخواست نمی‌خواند (نادیده گرفته شد)")
            }

        /** Waits up to [ms] or until something here changes / a command is queued. */
        private suspend fun waitOrKick(ms: Long) {
            withTimeoutOrNull(ms) { kick.receive() }
        }

        /**
         * Runs [block] (one request); a kick (local change, command queued) cancels a long poll so
         * the phone can send at once. Returns null when kicked.
         */
        private suspend fun coroutineScopeSelect(
            wait: Long,
            block: suspend () -> FixRemoteResult,
        ): FixRemoteResult? =
            kotlinx.coroutines.coroutineScope {
                val request = async { block() }
                if (wait == 0L) return@coroutineScope request.await()
                // Drain a stale kick first, so only changes from now on cancel the poll.
                kick.tryReceive()
                select<FixRemoteResult?> {
                    request.onAwait { it }
                    kick.onReceive {
                        request.cancel()
                        null
                    }
                }
            }

        private suspend fun currentCoroutineContextActive(): Boolean = kotlinx.coroutines.currentCoroutineContext().isActive
    }

    // =================================================================== diagnostics

    suspend fun diagnostics(): String =
        buildString {
            appendLine("role=${if (isComputer) "computer" else "phone"} on=${enabled()} historyFallback=${dataStore.getString(CONTINUITY_HISTORY_KEY).first() != "FALSE"} uiVisible=${uiVisible.value}")
            if (isComputer) appendLine("phones: ${ComputerSide.describe()}") else appendLine("link: ${PhoneLink.status}")
            _peers.value.forEach { p ->
                appendLine("peer ${p.name}: connected=${p.connected} lastContact=${p.lastContactAt} problem=${p.problem} state=${p.state?.current?.videoId} playing=${p.state?.playing} pos=${p.state?.positionMs}")
            }
            appendLine("history offer: ${_historyOffer.value?.track?.videoId}")
            events.forEach { appendLine(it) }
        }

    /** Watches this device's player and bumps [rev] when what the other side shows would change. */
    internal object LocalWatcher {
        val rev = MutableStateFlow(0L)
        private var lastKey: String? = null
        private var lastPos = 0L
        private var lastAt = 0L

        @kotlin.concurrent.Volatile
        private var changedAt = 0L

        fun changedSince(t: Long) = changedAt > t

        fun start(scope: CoroutineScope) {
            scope.launch {
                delay(5_000) // after the app (and its player) has started
                while (isActive) {
                    delay(1_000)
                    val snap =
                        runCatching {
                            withContext(Dispatchers.Main) {
                                val c = Continuity.handler.controlState.value
                                Triple(
                                    "${Continuity.handler.nowPlaying.value?.mediaId}|${c.isPlaying}|${c.volume}|${c.isLiked}|${Continuity.handler.currentSongIndex.value}|${Continuity.handler.queueData.value?.data?.listTracks?.size}",
                                    Continuity.handler.getProgress(),
                                    c.isPlaying,
                                )
                            }
                        }.getOrNull() ?: continue
                    val t = Continuity.now()
                    val (key, pos, playing) = snap
                    val expected = lastPos + if (playing) t - lastAt else 0
                    val seeked = lastAt != 0L && kotlin.math.abs(pos - expected) > 3_000
                    if (key != lastKey || seeked) {
                        if (lastKey != null) {
                            rev.value = rev.value + 1
                            changedAt = t
                            if (Continuity.isComputer) ComputerSide.bump() else PhoneLink.poke()
                        }
                        lastKey = key
                    }
                    lastPos = pos
                    lastAt = t
                }
            }
        }
    }
}

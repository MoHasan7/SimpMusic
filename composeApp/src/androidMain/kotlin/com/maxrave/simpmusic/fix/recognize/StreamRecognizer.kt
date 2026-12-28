/*
 * SimpMusic Fix - a personal build of SimpMusic (GPL-3.0).
 *
 * Identifies the songs inside a YouTube live stream from the player's own audio (no microphone):
 * the players hand their decoded audio to FixAudioTap (first in the processor chain, before the
 * equaliser and effects); the last 20 s are kept here, mono 16 kHz. On a live, Shazam is asked
 * when a new song is likely - a quiet gap, the identified song's remaining time running out, or
 * every ~90 s otherwise - and a result is shown only after two consistent hits or when its artist
 * is in the stream's title/channel. The identified song's lyrics come from the user's lyric
 * sources and are synced with Shazam's match offset. Normal songs are left alone (on demand only,
 * from the Search sheet). Logs: Fix/Recognize.
 */

package com.maxrave.simpmusic.fix.recognize

import android.app.Activity
import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Bundle
import android.os.SystemClock
import com.maxrave.domain.data.player.LiveStreamRegistry
import com.maxrave.domain.data.player.PlayerConstants
import com.maxrave.domain.data.player.PlayerError
import com.maxrave.domain.manager.DataStoreManager
import com.maxrave.domain.mediaservice.handler.MediaPlayerHandler
import com.maxrave.domain.mediaservice.handler.NowPlayingTrackState
import com.maxrave.domain.mediaservice.player.MediaPlayerListener
import com.maxrave.domain.utils.FixAudioTap
import com.maxrave.domain.utils.FixLiveInfo
import com.maxrave.domain.utils.toListName
import com.maxrave.ktorext.getEngine
import com.maxrave.logger.Logger
import com.maxrave.simpmusic.recognition.ShazamAnswer
import com.maxrave.simpmusic.recognition.SongRecognizer
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.statement.bodyAsText
import io.ktor.http.isSuccess
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import java.io.File
import java.text.Normalizer
import kotlin.math.abs
import kotlin.math.sqrt

internal object StreamRecognizer : KoinComponent {
    private const val TAG = RECOGNIZE_TAG
    private const val RATE = FixAudioTap.SAMPLE_RATE
    private const val RING_SECONDS = 20
    private const val ID_SECONDS = 12
    private const val MIN_SECONDS = 6
    private const val AUTO_MIN_SECONDS = 10

    /** The tap sees audio before it is heard: the sink's buffer (~0.25-0.75 s). */
    private const val LATENCY_MS = 500L
    private const val FALLBACK_MS = 90_000L
    private const val NO_MATCH_MS = 45_000L
    private const val RATE_LIMIT_MS = 5 * 60_000L
    private const val UNREACHABLE_MS = 3 * 60_000L
    private const val OFFLINE_MS = 60_000L
    private const val CHECK_MS = 12_000L
    private const val GAP_MIN_SINCE_ID_MS = 30_000L
    private const val MAX_CHECKS = 3
    private const val BLOCK = RATE / 10

    private val handler: MediaPlayerHandler by inject()
    private val dataStore: DataStoreManager by inject()
    private val scope =
        CoroutineScope(
            SupervisorJob() + Dispatchers.Default +
                CoroutineExceptionHandler { _, e -> Logger.e(TAG, "recognizer error: ${e::class.simpleName}: ${e.message}") },
        )
    private val json = Json { ignoreUnknownKeys = true }

    // ---- The last 20 s of the player's audio (mono 16 kHz) ----
    private val lock = Any()
    private val ring = ShortArray(RATE * RING_SECONDS)

    /** Samples taken in since install; the ring holds the last [ring].size of them. */
    @Volatile var totalSamples = 0L
        private set
    private var mediaStart = 0L

    @Volatile private var acceptId: String? = null
    private var blockSum = 0.0
    private var blockN = 0
    private var loudEma = 0.0
    private var quietBlocks = 0

    /** Where the last quiet gap (>= 0.5 s well below the running loudness) ended. */
    @Volatile private var gapEndSample = -1L
    @Volatile private var firstPcmLogged = false
    @Volatile private var lastPcmAt = 0L

    private var app: Application? = null
    private var installed = false
    private var observing = false

    private class Candidate(
        val answer: ShazamAnswer.Match,
        val trackMsAtEnd: Long,
        val endSample: Long,
    )

    private class Session(
        val videoId: String,
        val title: String,
        val channel: String,
    ) {
        var autoJob: Job? = null
        var lyricsJob: Job? = null
        var anchorSample = -1L
        var anchorTrackMs = 0L
        var lastIdAt = 0L
        var lastIdEndSample = 0L
        var nextAt = 0L
        var candidate: Candidate? = null
        var checks = 0
        var inFlight = false
        var unreachableShown = false
        var identifications = 0
    }

    @Volatile private var session: Session? = null
    private val seenLive = mutableSetOf<String>()
    private var playing = false

    /** Called once from Application.onCreate, after Koin has started. */
    fun install(application: Application) {
        if (installed) return
        installed = true
        app = application
        FixAudioTap.sink = ::onPcm
        FixAudioTap.enabled = true
        StreamRecognition.positionProvider = ::positionOf
        StreamRecognition.identifyAction = { id, manual ->
            val s = session
            if (s != null && s.videoId == id) {
                scope.launch { identify(s, manual, if (manual) "asked" else "auto") }
            } else {
                Logger.i(TAG, "identify asked for $id, which is not the stream playing now")
            }
        }
        load()
        RecognizedSave.init()
        application.registerActivityLifecycleCallbacks(
            object : Application.ActivityLifecycleCallbacks {
                override fun onActivityStarted(activity: Activity) {
                    if (!observing) {
                        observing = true
                        observe()
                    }
                }

                override fun onActivityCreated(
                    activity: Activity,
                    savedInstanceState: Bundle?,
                ) {}

                override fun onActivityResumed(activity: Activity) {}

                override fun onActivityPaused(activity: Activity) {}

                override fun onActivityStopped(activity: Activity) {}

                override fun onActivitySaveInstanceState(
                    activity: Activity,
                    outState: Bundle,
                ) {}

                override fun onActivityDestroyed(activity: Activity) {
                    // SimpMusic Fix: backed out of / swiped away - nothing may start playing on its own.
                    if (activity.isFinishing && !activity.isChangingConfigurations) {
                        com.maxrave.domain.utils.FixPlayGuard.cancelResume("SimpMusic closed (${activity::class.java.simpleName} finished)")
                        Logger.i("Fix/Player", "app closed (${activity::class.java.simpleName}); playing=${runCatching { handler.controlState.value.isPlaying }.getOrNull()}")
                    }
                }
            },
        )
    }

    // ---- Audio in (playback thread) ----

    private fun onPcm(
        samples: ShortArray,
        count: Int,
        mediaId: String?,
    ) {
        val want = acceptId ?: return
        // During a crossfade the outgoing track's deck still plays: only the current item counts.
        if (mediaId != null && !mediaId.contains(want) && !want.contains(mediaId)) return
        synchronized(lock) {
            var t = totalSamples
            for (i in 0 until count) {
                val v = samples[i]
                ring[(t % ring.size).toInt()] = v
                t++
                val d = v.toDouble()
                blockSum += d * d
                blockN++
                if (blockN == BLOCK) {
                    val rms = sqrt(blockSum / BLOCK)
                    if (loudEma <= 0.0) loudEma = rms
                    val quiet = rms < maxOf(60.0, loudEma * 0.12)
                    if (quiet) {
                        quietBlocks++
                    } else {
                        if (quietBlocks >= 5) gapEndSample = t
                        quietBlocks = 0
                        loudEma = loudEma * 0.98 + rms * 0.02
                    }
                    blockSum = 0.0
                    blockN = 0
                }
            }
            totalSamples = t
        }
        lastPcmAt = SystemClock.elapsedRealtime()
        if (!firstPcmLogged) {
            firstPcmLogged = true
            Logger.i(TAG, "player audio tap is delivering audio (mono $RATE Hz), mediaId=${mediaId ?: "-"}")
        }
    }

    private fun availableSamples(): Long = synchronized(lock) { minOf(totalSamples - mediaStart, ring.size.toLong()) }

    /** The last [seconds] of the current item's audio and the sample index it ends at. */
    private fun lastAudio(seconds: Int): Pair<ShortArray, Long> =
        synchronized(lock) {
            val n = minOf(totalSamples - mediaStart, ring.size.toLong(), seconds.toLong() * RATE).toInt().coerceAtLeast(0)
            val out = ShortArray(n)
            val from = totalSamples - n
            for (i in 0 until n) out[i] = ring[((from + i) % ring.size).toInt()]
            out to totalSamples
        }

    /**
     * The [seconds] of the current item's audio that END [skip] samples before the newest one (an
     * earlier window that does not overlap the last [skip] samples), and the sample index it ends at.
     */
    private fun earlierAudio(
        skip: Int,
        seconds: Int,
    ): Pair<ShortArray, Long> =
        synchronized(lock) {
            val have = minOf(totalSamples - mediaStart, ring.size.toLong())
            val n = minOf(have - skip, seconds.toLong() * RATE).toInt().coerceAtLeast(0)
            val end = totalSamples - skip
            val out = ShortArray(n)
            val from = end - n
            for (i in 0 until n) out[i] = ring[((from + i) % ring.size).toInt()]
            out to end
        }

    /** The current item's samples after index [from] (for the speech recognizer's pipe), and the index after them. */
    fun readSince(from: Long): Pair<ShortArray, Long> =
        synchronized(lock) {
            val start = maxOf(from, totalSamples - ring.size, mediaStart)
            val n = (totalSamples - start).toInt().coerceAtLeast(0)
            val out = ShortArray(n)
            for (i in 0 until n) out[i] = ring[((start + i) % ring.size).toInt()]
            out to totalSamples
        }

    private fun resetForNewItem() =
        synchronized(lock) {
            mediaStart = totalSamples
            quietBlocks = 0
            gapEndSample = -1L
            blockN = 0
            blockSum = 0.0
        }

    private fun positionOf(videoId: String): Long? {
        val s = session ?: return null
        if (s.videoId != videoId || s.anchorSample < 0) return null
        return s.anchorTrackMs + (totalSamples - s.anchorSample) * 1000L / RATE - LATENCY_MS
    }

    // ---- What is playing ----

    private fun idOf(st: NowPlayingTrackState): String? =
        (st.songEntity?.videoId ?: st.track?.videoId ?: st.mediaItem.mediaId.takeIf { it.isNotEmpty() })

    private fun observe() {
        scope.launch {
            combine(handler.nowPlayingState, LiveStreamRegistry.liveVideoIds) { st, live -> st to live }
                .collect { (st, live) -> onNowPlaying(st, live) }
        }
        scope.launch {
            handler.controlState.map { it.isPlaying }.distinctUntilChanged().collect { p -> onPlaying(p) }
        }
        scope.launch {
            withContext(Dispatchers.Main) {
                runCatching { handler.player.addListener(playerListener) }
                    .onFailure { Logger.w(TAG, "player listener not added: ${it::class.simpleName}") }
            }
        }
        Logger.i(TAG, "recognizer started (player tap ${if (FixAudioTap.enabled) "on" else "off"})")
    }

    private val playerListener =
        object : MediaPlayerListener {
            override fun onPlayerError(error: PlayerError) {
                val id = session?.videoId ?: return
                Logger.i(TAG, "player error on live $id: ${error.errorCodeName} (http ${error.httpCode ?: "-"}); checking whether it ended")
                scope.launch { checkEnded(id, "player error ${error.errorCodeName}") }
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState != PlayerConstants.STATE_ENDED) return
                val id = session?.videoId ?: return
                Logger.i(TAG, "playback ended on live $id; checking whether the broadcast ended")
                scope.launch { checkEnded(id, "end of stream") }
            }
        }

    private fun onNowPlaying(
        st: NowPlayingTrackState,
        live: Set<String>,
    ) {
        // A stream YouTube stopped calling live: its broadcast has ended.
        val gone = seenLive.filter { it !in live }
        gone.forEach { id ->
            seenLive.remove(id)
            markEnded(id, "YouTube no longer reports it as live")
        }
        seenLive.addAll(live)

        val id = if (st.isNotEmpty()) idOf(st) else null
        if (id != acceptId) {
            acceptId = id
            resetForNewItem()
        }
        val current = session
        val isLive = id != null && id in live
        if (current != null && current.videoId != id) endSession(current)
        if (!isLive || id == null) return
        if (session?.videoId == id) return
        val title = st.songEntity?.title ?: st.track?.title ?: ""
        val channel = (st.songEntity?.artistName ?: st.track?.artists.toListName()).joinToString(", ")
        startSession(Session(id, title, channel))
    }

    private fun onPlaying(p: Boolean) {
        playing = p
        val s = session ?: return
        val now = System.currentTimeMillis()
        StreamRecognition.update(s.videoId, s.title) {
            when {
                p && it.listeningSinceMs == 0L -> it.copy(listeningSinceMs = now)
                !p && it.listeningSinceMs > 0L -> it.copy(listenedMs = it.listenedMs + (now - it.listeningSinceMs), listeningSinceMs = 0L)
                else -> it
            }
        }
    }

    private fun startSession(s: Session) {
        session = s
        val now = System.currentTimeMillis()
        StreamRecognition.update(s.videoId, s.title) {
            it.copy(
                streamTitle = s.title.ifBlank { it.streamTitle },
                // Playing again while YouTube calls it live: not ended (any more).
                ended = null,
                listeningSinceMs = if (playing) now else 0L,
                status = StreamStatus.WAITING_AUDIO,
                message = null,
            )
        }
        Logger.i(TAG, "live stream ${s.videoId}: \"${s.title}\" by ${s.channel}")
        s.autoJob =
            scope.launch {
                dataStore
                    .getString(RECOGNIZE_AUTO_KEY)
                    .map { it != "FALSE" }
                    .distinctUntilChanged()
                    .collectLatest { on ->
                        Logger.i(TAG, "automatic identification on lives: ${if (on) "on" else "off"}")
                        if (on) autoLoop(s) else StreamRecognition.update(s.videoId, s.title) { it.copy(status = StreamStatus.IDLE) }
                    }
            }
    }

    private fun endSession(s: Session) {
        s.autoJob?.cancel()
        s.lyricsJob?.cancel()
        StreamTranscriber.stop("left the stream")
        if (session === s) session = null
        val now = System.currentTimeMillis()
        StreamRecognition.update(s.videoId, s.title) {
            val listened = if (it.listeningSinceMs > 0) it.listenedMs + (now - it.listeningSinceMs) else it.listenedMs
            it.copy(listenedMs = listened, listeningSinceMs = 0L, status = StreamStatus.IDLE)
        }
        Logger.i(TAG, "left live ${s.videoId} after ${s.identifications} identifications")
        save()
    }

    // ---- When to ask ----

    private suspend fun autoLoop(s: Session) {
        if (s.nextAt == 0L) s.nextAt = SystemClock.elapsedRealtime()
        while (true) {
            delay(1_000)
            if (session !== s) return
            if (!playing || s.inFlight) continue
            val have = availableSamples()
            if (have < AUTO_MIN_SECONDS * RATE) continue
            val now = SystemClock.elapsedRealtime()
            val gap = gapEndSample
            val gapTrigger =
                gap > s.lastIdEndSample && totalSamples - gap >= AUTO_MIN_SECONDS * RATE && now - s.lastIdAt >= GAP_MIN_SINCE_ID_MS
            if (now >= s.nextAt || gapTrigger) {
                identify(s, manual = false, reason = if (gapTrigger && now < s.nextAt) "quiet gap" else "timer")
            }
        }
    }

    private fun online(): Boolean {
        val cm = app?.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return true
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    private fun setStatus(
        s: Session,
        status: StreamStatus,
        message: String? = null,
        keepMessage: Boolean = false,
    ) = StreamRecognition.update(s.videoId, s.title) { it.copy(status = status, message = if (keepMessage) it.message else message) }

    private suspend fun identify(
        s: Session,
        manual: Boolean,
        reason: String,
    ) {
        if (s.inFlight) return
        s.inFlight = true
        if (manual) StreamRecognition.update(s.videoId, s.title) { it.copy(askedByUser = true, flash = null) }
        try {
            if (!online()) {
                Logger.i(TAG, "no network, not asking Shazam ($reason)")
                s.nextAt = SystemClock.elapsedRealtime() + OFFLINE_MS
                setStatus(s, StreamStatus.IDLE, FixText.noNetwork)
                return
            }
            if (manual) {
                // Asked by hand right after the stream started: wait a few seconds for audio.
                var waited = 0
                while (availableSamples() < MIN_SECONDS * RATE && waited < 8) {
                    setStatus(s, StreamStatus.WAITING_AUDIO, keepMessage = true)
                    delay(1_000)
                    waited++
                }
            }
            val (pcm, endSample) = lastAudio(ID_SECONDS)
            if (pcm.size < MIN_SECONDS * RATE) {
                Logger.i(TAG, "not enough audio yet (${pcm.size / RATE} s) for $reason")
                setStatus(s, StreamStatus.IDLE, if (manual) FixText.notEnoughAudio else null, keepMessage = !manual)
                return
            }
            setStatus(s, if (s.candidate != null) StreamStatus.CHECKING else StreamStatus.IDENTIFYING, keepMessage = true)
            val started = SystemClock.elapsedRealtime()
            var answer = SongRecognizer.identifyPcm(pcm, RATE)
            val took = SystemClock.elapsedRealtime() - started
            var usedSamples = pcm.size
            var usedEnd = endSample
            s.identifications++
            s.lastIdAt = SystemClock.elapsedRealtime()
            s.lastIdEndSample = endSample
            Logger.i(
                TAG,
                "Shazam ($reason, ${pcm.size / RATE} s of player audio, ${took} ms): " +
                    when (answer) {
                        is ShazamAnswer.Match -> "\"${answer.title}\" - ${answer.artist}, offset ${answer.offsetSec ?: "-"} s"
                        is ShazamAnswer.NoMatch -> "no match"
                        is ShazamAnswer.RateLimited -> "rate limited"
                        is ShazamAnswer.Unreachable -> "unreachable (${answer.reason})"
                        is ShazamAnswer.Failed -> "failed (${answer.reason})"
                    },
            )
            // No match on the newest seconds (talk over the music, a jingle): try once more with the
            // earlier, non-overlapping seconds still in the 20 s buffer before waiting for the timer.
            if (answer is ShazamAnswer.NoMatch && pcm.size >= ID_SECONDS * RATE) {
                val (older, olderEnd) = earlierAudio(pcm.size, RING_SECONDS - ID_SECONDS)
                if (older.size >= MIN_SECONDS * RATE && session === s) {
                    val t0 = SystemClock.elapsedRealtime()
                    val second = SongRecognizer.identifyPcm(older, RATE)
                    Logger.i(
                        TAG,
                        "Shazam ($reason, earlier ${older.size / RATE} s window, ${SystemClock.elapsedRealtime() - t0} ms): " +
                            when (second) {
                                is ShazamAnswer.Match -> "\"${second.title}\" - ${second.artist}, offset ${second.offsetSec ?: "-"} s"
                                is ShazamAnswer.NoMatch -> "no match"
                                is ShazamAnswer.RateLimited -> "rate limited"
                                is ShazamAnswer.Unreachable -> "unreachable (${second.reason})"
                                is ShazamAnswer.Failed -> "failed (${second.reason})"
                            },
                    )
                    if (second is ShazamAnswer.Match || second is ShazamAnswer.RateLimited) {
                        answer = second
                        usedSamples = older.size
                        usedEnd = olderEnd
                    }
                }
            }
            val now = SystemClock.elapsedRealtime()
            when (val ans = answer) {
                is ShazamAnswer.Match -> onMatch(s, ans, usedSamples * 1000L / RATE, usedEnd, manual)
                is ShazamAnswer.NoMatch -> {
                    s.nextAt = now + maxOf(NO_MATCH_MS, ans.retryMs ?: 0L)
                    if (s.candidate != null) s.checks++
                    setStatus(s, StreamStatus.IDLE, if (manual) FixText.noMatch else null, keepMessage = !manual)
                }
                is ShazamAnswer.RateLimited -> {
                    s.nextAt = now + RATE_LIMIT_MS
                    setStatus(s, StreamStatus.IDLE, FixText.rateLimited((RATE_LIMIT_MS / 60_000).toInt()))
                }
                is ShazamAnswer.Unreachable -> {
                    s.nextAt = now + UNREACHABLE_MS
                    if (!s.unreachableShown) Logger.w(TAG, "Shazam is unreachable from this network: ${ans.reason}")
                    s.unreachableShown = true
                    setStatus(s, StreamStatus.IDLE, FixText.shazamUnreachable)
                }
                is ShazamAnswer.Failed -> {
                    s.nextAt = now + FALLBACK_MS
                    setStatus(s, StreamStatus.IDLE, if (manual) FixText.failed else null, keepMessage = !manual)
                }
            }
        } finally {
            s.inFlight = false
            if (manual) {
                StreamRecognition.update(s.videoId, s.title) {
                    // Found songs show themselves; anything else is said for a few seconds.
                    val note = if (it.status == StreamStatus.CHECKING) FixText.checking else it.message
                    it.copy(askedByUser = false, flash = note, flashUntilMs = System.currentTimeMillis() + 6_000)
                }
            }
        }
    }

    private fun norm(s: String): String =
        Normalizer
            .normalize(s, Normalizer.Form.NFD)
            .replace(Regex("\\p{M}+"), "")
            .lowercase()

    /** Whether one of the identified artists is named in the stream's title or channel. */
    private fun artistMatches(
        artist: String,
        s: Session,
    ): Boolean {
        val hay = norm("${s.title} ${s.channel}")
        val names = norm(artist).split(Regex("\\s*(,|&|\\bfeat\\.?|\\bft\\.?|\\bx\\b|\\by\\b|\\band\\b)\\s*")).map { it.trim() }.filter { it.length >= 3 }
        return names.any { hay.contains(it) }
    }

    private val LIVE_WORDS = Regex("\\b(live|en vivo|en directo|unplugged|ao vivo|in concert|concierto|acustico|acoustic live)\\b", RegexOption.IGNORE_CASE)

    private fun onMatch(
        s: Session,
        a: ShazamAnswer.Match,
        sampleMs: Long,
        endSample: Long,
        manual: Boolean,
    ) {
        val now = SystemClock.elapsedRealtime()
        val trackMsAtEnd = a.offsetSec?.let { (it * 1000).toLong() + sampleMs } ?: -1L
        val current = StreamRecognition.state(s.videoId)?.current
        if (current != null && current.key == a.key) {
            // The same song again: re-sync its lyrics to this hit.
            if (trackMsAtEnd >= 0) {
                s.anchorSample = endSample
                s.anchorTrackMs = trackMsAtEnd
            }
            s.candidate = null
            s.checks = 0
            s.nextAt = now + remainingMs(current.durationMs, trackMsAtEnd)
            setStatus(s, StreamStatus.IDLE)
            return
        }
        val c = s.candidate
        val consistent =
            c != null && c.answer.key == a.key && trackMsAtEnd >= 0 && c.trackMsAtEnd >= 0 &&
                abs((trackMsAtEnd - c.trackMsAtEnd) - (endSample - c.endSample) * 1000L / RATE) < 4_000
        val artistOk = artistMatches(a.artist, s)
        if (artistOk || consistent) {
            accept(s, a, trackMsAtEnd, endSample, if (consistent) "2 consistent hits" else "artist matches the stream")
            return
        }
        s.checks++
        if (s.checks > MAX_CHECKS) {
            Logger.i(TAG, "no two hits agree after $MAX_CHECKS checks; waiting ${FALLBACK_MS / 1000} s")
            s.candidate = null
            s.checks = 0
            s.nextAt = now + FALLBACK_MS
            setStatus(s, StreamStatus.IDLE)
            return
        }
        Logger.i(TAG, "candidate \"${a.title}\" - ${a.artist} (artist not in the stream's title); checking again in ${CHECK_MS / 1000} s")
        s.candidate = Candidate(a, trackMsAtEnd, endSample)
        s.nextAt = now + CHECK_MS + 30_000
        setStatus(s, StreamStatus.CHECKING, if (manual) FixText.checking else null, keepMessage = !manual)
        scope.launch {
            delay(CHECK_MS)
            if (session === s && s.candidate != null) identify(s, manual = false, reason = "check")
        }
    }

    private fun remainingMs(
        durationMs: Long?,
        trackMsAtEnd: Long,
    ): Long {
        if (durationMs == null || trackMsAtEnd < 0) return FALLBACK_MS
        // Ask again once the song should be over and ~10 s of the next one has played.
        return (durationMs - trackMsAtEnd + LATENCY_MS + AUTO_MIN_SECONDS * 1000L).coerceIn(20_000L, 8 * 60_000L)
    }

    private fun accept(
        s: Session,
        a: ShazamAnswer.Match,
        trackMsAtEnd: Long,
        endSample: Long,
        why: String,
    ) {
        val nowWall = System.currentTimeMillis()
        s.anchorSample = if (trackMsAtEnd >= 0) endSample else -1L
        s.anchorTrackMs = trackMsAtEnd.coerceAtLeast(0)
        s.candidate = null
        s.checks = 0
        s.nextAt = SystemClock.elapsedRealtime() + FALLBACK_MS
        val live = LIVE_WORDS.containsMatchIn(a.title) || (a.album?.let { LIVE_WORDS.containsMatchIn(it) } == true)
        val track =
            StreamTrack(
                key = a.key,
                title = a.title,
                artist = a.artist,
                cover = a.coverArt,
                album = a.album,
                live = live,
                confirmedBy = why,
                identifiedAtMs = nowWall,
                durationMs = null,
            )
        StreamRecognition.update(s.videoId, s.title) {
            it.copy(
                current = track,
                history = (listOf(StreamHistoryEntry(nowWall, a.title, a.artist, a.coverArt, live, a.key)) + it.history).take(200),
                status = StreamStatus.IDLE,
                message = null,
            )
        }
        Logger.i(TAG, "now in ${s.videoId}: \"${a.title}\" - ${a.artist} (${if (live) "live" else "studio"} version, $why)")
        StreamTranscriber.stop("new song identified")
        save()
        // Also in the Search sheet's "Recognized songs", tagged with this stream.
        RecognizedSave.addFromStream(a.title, a.artist, a.coverArt, s.title.ifBlank { StreamRecognition.state(s.videoId)?.streamTitle.orEmpty() }, nowWall)
        s.lyricsJob?.cancel()
        s.lyricsJob = scope.launch { loadLyrics(s, track, a) }
    }

    private suspend fun loadLyrics(
        s: Session,
        track: StreamTrack,
        a: ShazamAnswer.Match,
    ) {
        val durationSec = lrclibDuration(a.title, a.artist)
        val found = runCatching { StreamLyrics.fetch(a.title, a.artist, durationSec) }.getOrNull()
        val shazamLines = a.shazamLyrics?.filter { it.isNotBlank() }
        val kind =
            when {
                found?.synced == true -> StreamLyricsKind.SYNCED
                found != null -> StreamLyricsKind.PLAIN
                !shazamLines.isNullOrEmpty() -> StreamLyricsKind.PLAIN
                else -> StreamLyricsKind.NONE
            }
        val lines =
            found?.lyrics?.lines
                ?: shazamLines?.map { com.maxrave.domain.data.model.metadata.Line(endTimeMs = "0", startTimeMs = "0", words = it) }
        val durationMs = durationSec?.let { it * 1000L }
        var applied = false
        StreamRecognition.update(s.videoId, s.title) { st ->
            val cur = st.current
            if (cur == null || cur.key != track.key) {
                st
            } else {
                applied = true
                st.copy(
                    current =
                        cur.copy(
                            durationMs = durationMs,
                            lyricsKind = kind,
                            lyrics = lines,
                            lyricsSource = found?.source ?: if (!shazamLines.isNullOrEmpty()) "shazam" else null,
                        ),
                )
            }
        }
        if (!applied) return
        Logger.i(
            TAG,
            "lyrics for \"${a.title}\": $kind${found?.let { " from ${it.source}" } ?: if (kind == StreamLyricsKind.PLAIN) " from Shazam" else ""}, " +
                "length ${durationSec ?: "unknown"} s, synced by Shazam offset ${if (s.anchorSample >= 0) "yes" else "no (Shazam gave none)"}",
        )
        if (durationMs != null && s.anchorSample >= 0) {
            val pos = positionOf(s.videoId) ?: 0L
            s.nextAt = SystemClock.elapsedRealtime() + remainingMs(durationMs, pos)
            Logger.i(TAG, "next check when the song should end, in ${(s.nextAt - SystemClock.elapsedRealtime()) / 1000} s")
        }
        if (kind == StreamLyricsKind.NONE && dataStore.getString(RECOGNIZE_TRANSCRIBE_KEY).first() == "TRUE") {
            val lang = a.language?.takeIf { it.isNotBlank() } ?: "es-ES"
            withContext(Dispatchers.Main) { StreamTranscriber.start(app ?: return@withContext, s.videoId, s.title, track.key, lang) }
        }
    }

    /** The song's length from LRCLIB's search (for "ask again when it ends"); null when not found. */
    private suspend fun lrclibDuration(
        title: String,
        artist: String,
    ): Int? =
        runCatching {
            withTimeoutOrNull(10_000) {
                val client = HttpClient(getEngine()) { install(HttpTimeout) { requestTimeoutMillis = 10_000 } }
                try {
                    val r =
                        client.get("https://lrclib.net/api/search") {
                            parameter("track_name", title)
                            parameter("artist_name", artist)
                            header("User-Agent", "SimpMusic Fix (https://github.com/MoHasan7/SimpMusic)")
                        }
                    if (!r.status.isSuccess()) return@withTimeoutOrNull null
                    val arr = json.parseToJsonElement(r.bodyAsText()) as? JsonArray ?: return@withTimeoutOrNull null
                    val a = norm(artist)
                    val items = arr.mapNotNull { it as? JsonObject }
                    val best =
                        items.firstOrNull { norm(it["artistName"]?.jsonPrimitive?.contentOrNull.orEmpty()).let { n -> n.contains(a) || a.contains(n) } }
                            ?: items.firstOrNull()
                    best?.get("duration")?.jsonPrimitive?.contentOrNull?.toDoubleOrNull()?.toInt()?.takeIf { it > 0 }
                } finally {
                    client.close()
                }
            }
        }.getOrNull()

    // ---- Live ended ----

    private suspend fun checkEnded(
        id: String,
        why: String,
    ) {
        withTimeoutOrNull(15_000) { runCatching { FixLiveInfo.refresher?.invoke(id) } }
        val yt = FixLiveInfo.info.value[id]
        if (yt != null && !yt.isLive) {
            markEnded(id, "$why; YouTube says it is no longer live")
        } else {
            Logger.i(TAG, "$id: $why, but YouTube ${if (yt == null) "gave no answer" else "still says it is live"}; not marked ended")
        }
    }

    private fun markEnded(
        id: String,
        why: String,
    ) {
        val existing = StreamRecognition.state(id)
        if (existing?.ended != null) return
        val now = System.currentTimeMillis()
        val listened =
            existing?.let { if (it.listeningSinceMs > 0) it.listenedMs + (now - it.listeningSinceMs) else it.listenedMs } ?: 0L
        scope.launch {
            // Ask YouTube for the broadcast's own times, now that it is over.
            if (FixLiveInfo.info.value[id]?.isLive != false) withTimeoutOrNull(15_000) { runCatching { FixLiveInfo.refresher?.invoke(id) } }
            val yt = FixLiveInfo.info.value[id]
            val start = yt?.startEpochMs
            val end = yt?.endEpochMs
            val (streamed, fromYouTube) =
                when {
                    start != null && end != null && end > start -> (end - start) to true
                    yt != null && yt.lengthSeconds != null && !yt.isLive -> (yt.lengthSeconds ?: 0L) * 1000 to true
                    start != null && now > start -> (now - start) to false
                    else -> null to false
                }
            StreamRecognition.update(id, existing?.streamTitle ?: "") {
                it.copy(ended = LiveEnded(now, streamed, fromYouTube, listened), listenedMs = listened, listeningSinceMs = 0L, status = StreamStatus.IDLE)
            }
            Logger.i(
                TAG,
                "live $id ended ($why): streamed ${streamed?.let { "${it / 60_000} min" } ?: "unknown"} " +
                    "(${if (fromYouTube) "YouTube's times" else if (streamed != null) "estimated from its start" else "no times from YouTube"}), listened here ${listened / 60_000} min",
            )
            save()
        }
    }

    // ---- For the Search sheet: what is playing in SimpMusic right now ----

    /** Seconds of the current item's audio available to identify. */
    fun secondsAvailable(): Int = (availableSamples() / RATE).toInt()

    /** Whether the player tap delivered audio in the last few seconds. */
    fun tapActive(): Boolean = SystemClock.elapsedRealtime() - lastPcmAt < 3_000

    suspend fun identifyPlayback(): ShazamAnswer {
        val (pcm, _) = lastAudio(ID_SECONDS)
        if (pcm.size < MIN_SECONDS * RATE) return ShazamAnswer.Failed("not enough audio (${pcm.size / RATE} s)")
        val a = SongRecognizer.identifyPcm(pcm, RATE)
        Logger.i(TAG, "Search sheet, player audio (${pcm.size / RATE} s): ${if (a is ShazamAnswer.Match) "\"${a.title}\" - ${a.artist}" else a::class.simpleName}")
        return a
    }

    // ---- Kept across restarts: each stream's song history and how long it ran ----

    @Serializable
    private data class Saved(
        val title: String,
        val history: List<StreamHistoryEntry> = emptyList(),
        val ended: LiveEnded? = null,
        val listenedMs: Long = 0L,
        val savedAt: Long = 0L,
    )

    private val savedSerializer = MapSerializer(String.serializer(), Saved.serializer())

    private fun file(): File? = app?.filesDir?.let { File(it, "fix/streams.json") }

    private fun load() {
        runCatching {
            val f = file() ?: return
            if (!f.exists()) return
            val map = json.decodeFromString(savedSerializer, f.readText())
            StreamRecognition.replaceAll(
                map.mapValues { (id, v) -> StreamState(id, v.title, history = v.history, ended = v.ended, listenedMs = v.listenedMs) },
            )
            Logger.i(TAG, "loaded ${map.size} streams' history")
            RecognizedSave.backfillOnce(StreamRecognition.states.value.values.toList())
        }.onFailure { Logger.w(TAG, "stream history not loaded: ${it::class.simpleName}") }
    }

    private fun save() {
        val snapshot = StreamRecognition.states.value
        scope.launch(Dispatchers.IO) {
            runCatching {
                val f = file() ?: return@launch
                f.parentFile?.mkdirs()
                val now = System.currentTimeMillis()
                val map =
                    snapshot.values
                        .filter { it.history.isNotEmpty() || it.ended != null || it.listenedMs > 0 }
                        .sortedByDescending { it.history.firstOrNull()?.atMs ?: it.ended?.endedAtMs ?: 0L }
                        .take(40)
                        .associate { it.videoId to Saved(it.streamTitle, it.history, it.ended, it.listenedMs, now) }
                val tmp = File(f.parentFile, "streams.json.tmp")
                tmp.writeText(json.encodeToString(savedSerializer, map))
                tmp.renameTo(f)
            }.onFailure { Logger.w(TAG, "stream history not saved: ${it::class.simpleName}") }
        }
    }

    /** For the diagnostics report. */
    fun describe(): String {
        val s = session
        val st = StreamRecognition.state(s?.videoId)
        return buildString {
            append("tap ${if (FixAudioTap.enabled) "on" else "off"}, delivering=${tapActive()}, buffered ${secondsAvailable()} s")
            if (FixAudioTap.unsupportedEncoding != 0) append(", unsupported PCM encoding ${FixAudioTap.unsupportedEncoding}")
            append("; live session ${s?.videoId ?: "none"}")
            if (s != null) {
                append(" (\"${s.title}\", ${s.identifications} identifications, status ${st?.status}, now ${st?.current?.let { "\"${it.title}\" - ${it.artist}, lyrics ${it.lyricsKind}" } ?: "-"}")
                append(", position ${positionOf(s.videoId) ?: "-"} ms, next ask in ${((s.nextAt - SystemClock.elapsedRealtime()) / 1000).coerceAtLeast(0)} s, message ${st?.message ?: "-"})")
            }
            append("; transcriber: ${StreamTranscriber.describe()}")
            append("; streams kept: ${StreamRecognition.states.value.size}")
            val matches = RecognizedSave.cache.value
            append("; YouTube Music matches kept: ${matches.size} (${matches.values.count { it.needsConfirm }} weak), stream tags ${RecognizedSave.tags.value.size}")
            st?.current?.let { c -> RecognizedSave.cached(c.toQuery())?.let { m -> append("; current song matched to ${m.videoId} \"${m.track.title}\" score ${(m.score * 100).toInt()}${if (m.needsConfirm) " weak" else ""}") } }
        }
    }
}

/** Public entry for the Application (the recognizer itself is internal to this module). */
object StreamRecognizerInstall {
    fun install(application: Application) = StreamRecognizer.install(application)

    fun describe(): String = StreamRecognizer.describe()
}

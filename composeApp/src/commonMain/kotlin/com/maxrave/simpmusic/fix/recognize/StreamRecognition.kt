/*
 * SimpMusic Fix - a personal build of SimpMusic (GPL-3.0).
 *
 * Song recognition inside YouTube live streams (24/7 "radio" stations, concerts): what the
 * player screen and the island show about the song playing in the stream right now, the
 * stream's song history, and "Live ended · streamed for …". The Android side
 * (fix/recognize/StreamRecognizer.kt) listens to the player's own audio and fills this in.
 */

package com.maxrave.simpmusic.fix.recognize

import com.maxrave.domain.data.model.metadata.Line
import com.maxrave.domain.utils.FixLiveInfo
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.Serializable

const val RECOGNIZE_TAG = "Fix/Recognize"

/** "TRUE"/"FALSE"; unset = on. Identify songs in live streams on their own. */
const val RECOGNIZE_AUTO_KEY = "fix_recognize_auto_lives"

/** "TRUE"/"FALSE"; unset = off. Transcribed lyrics when no lyrics are found for a song in a live. */
const val RECOGNIZE_TRANSCRIBE_KEY = "fix_recognize_transcribe"

enum class StreamLyricsKind { NONE, SEARCHING, SYNCED, PLAIN, TRANSCRIBED }

enum class StreamStatus { IDLE, WAITING_AUDIO, IDENTIFYING, CHECKING }

/** The song identified in a stream right now. */
data class StreamTrack(
    val key: String,
    val title: String,
    val artist: String,
    val cover: String?,
    val album: String?,
    /** A live recording (title/album says live, unplugged, en vivo…); a plain match is the studio track. */
    val live: Boolean,
    /** "2 hits" or "artist matches the stream". */
    val confirmedBy: String,
    val identifiedAtMs: Long,
    val durationMs: Long?,
    val lyricsKind: StreamLyricsKind = StreamLyricsKind.SEARCHING,
    val lyrics: List<Line>? = null,
    val lyricsSource: String? = null,
    /** Lines the speech recognizer heard (newest last), when transcription runs. */
    val transcript: List<String> = emptyList(),
)

@Serializable
data class StreamHistoryEntry(
    val atMs: Long,
    val title: String,
    val artist: String,
    val cover: String? = null,
    val live: Boolean = false,
    /** Shazam's track key (from fix-30; older entries have none). */
    val key: String? = null,
)

/** What saving this song (like / add to playlist / play) matches on YouTube Music. */
fun StreamTrack.toQuery() = RecognizedQuery(title, artist, cover, live, durationMs, key)

fun StreamHistoryEntry.toQuery() = RecognizedQuery(title, artist, cover, live, null, key)

@Serializable
data class LiveEnded(
    val endedAtMs: Long,
    /** How long the broadcast ran, when known. */
    val streamedMs: Long?,
    /** True when [streamedMs] comes from YouTube (start/end or the recording's length). */
    val fromYouTube: Boolean,
    /** How long it played here, measured. */
    val listenedMs: Long,
)

data class StreamState(
    val videoId: String,
    val streamTitle: String,
    val status: StreamStatus = StreamStatus.IDLE,
    val current: StreamTrack? = null,
    val history: List<StreamHistoryEntry> = emptyList(),
    /** One clear line when something is wrong (Shazam unreachable, rate limited, no network). */
    val message: String? = null,
    val listeningSinceMs: Long = 0L,
    val listenedMs: Long = 0L,
    val ended: LiveEnded? = null,
    /** An identification the user asked for is running (the island says "Identifying…"). */
    val askedByUser: Boolean = false,
    /** A short note after an identification the user asked for (no match, unreachable…), shown until [flashUntilMs]. */
    val flash: String? = null,
    val flashUntilMs: Long = 0L,
)

/** A line of the identified song's lyrics at the stream's position. */
data class StreamLine(
    val index: Int,
    val text: String,
    val startMs: Long,
    val endMs: Long,
    val raw: String,
    val transcribed: Boolean,
)

object StreamRecognition {
    private val _states = MutableStateFlow<Map<String, StreamState>>(emptyMap())
    val states: StateFlow<Map<String, StreamState>> = _states.asStateFlow()

    /** Set by the Android recognizer. */
    var positionProvider: (videoId: String) -> Long? = { null }
    var identifyAction: (videoId: String, manual: Boolean) -> Unit = { _, _ -> }

    /** A search the player screen asks the Search screen to run (a song from a stream's history). */
    val pendingSearch = MutableStateFlow<String?>(null)

    fun state(videoId: String?): StreamState? = videoId?.let { _states.value[it] }

    fun update(
        videoId: String,
        streamTitle: String,
        block: (StreamState) -> StreamState,
    ) = _states.update { m -> m + (videoId to block(m[videoId] ?: StreamState(videoId, streamTitle))) }

    fun replaceAll(map: Map<String, StreamState>) {
        _states.value = map
    }

    /** Where the identified song is now (ms into the track), or null. */
    fun positionMs(videoId: String?): Long? = videoId?.let { runCatching { positionProvider(it) }.getOrNull() }

    fun identify(
        videoId: String,
        manual: Boolean = true,
    ) = identifyAction(videoId, manual)

    /** The lyric line at [positionMs] of the identified song (synced lyrics), or the last transcribed line. */
    fun lineAt(
        track: StreamTrack?,
        positionMs: Long?,
    ): StreamLine? {
        track ?: return null
        if (track.lyricsKind == StreamLyricsKind.TRANSCRIBED) {
            val t = track.transcript.lastOrNull() ?: return null
            return StreamLine(track.transcript.size, t, 0, 0, t, transcribed = true)
        }
        if (track.lyricsKind != StreamLyricsKind.SYNCED) return null
        val lines = track.lyrics ?: return null
        val pos = positionMs ?: return null
        // Past the song's end: the next song has probably started; no stale line.
        if (track.durationMs != null && pos > track.durationMs + 5_000) return null
        val i = lines.indexOfLast { (it.startTimeMs.toLongOrNull() ?: Long.MAX_VALUE) <= pos }
        val l = lines.getOrNull(i) ?: return null
        val start = l.startTimeMs.toLongOrNull() ?: 0L
        val next = lines.getOrNull(i + 1)?.startTimeMs?.toLongOrNull()
        val end = l.endTimeMs.toLongOrNull()?.takeIf { it > start } ?: next ?: (start + 4_000)
        val text = com.maxrave.simpmusic.fix.lyrics.parseTimedLine(l.words, start, end).text
        if (text.isBlank() || pos > end + 400 && (next == null || next - pos > 2_500)) return null
        return StreamLine(i, text, start, end, l.words, transcribed = false)
    }

    /**
     * "Live · 1 h 05 m" while on air (from the broadcast's start when YouTube gives it, else
     * "Live · listening 25 m"), "Live ended · streamed for 2 h 13 m" once it has ended.
     */
    fun liveCaption(
        videoId: String?,
        isLiveNow: Boolean,
        nowMs: Long,
    ): String? {
        videoId ?: return null
        val st = _states.value[videoId]
        val yt = FixLiveInfo.info.value[videoId]
        st?.ended?.let { e ->
            return when {
                e.streamedMs != null -> FixText.liveEnded(FixText.duration(e.streamedMs), measured = !e.fromYouTube)
                else -> FixText.liveEndedListened(FixText.duration(e.listenedMs))
            }
        }
        if (!isLiveNow) return null
        val start = yt?.startEpochMs
        if (start != null && start < nowMs) return FixText.liveFor(FixText.duration(nowMs - start))
        val s = st ?: return null
        if (s.listeningSinceMs <= 0) return null
        return FixText.liveListening(FixText.duration(s.listenedMs + (nowMs - s.listeningSinceMs)))
    }

    /** Queue / history caption for a stream that has ended: "Streamed live · 2 h". */
    fun streamedCaption(videoId: String?): String? {
        val e = state(videoId)?.ended ?: return null
        return FixText.streamedLive(FixText.durationShort(e.streamedMs ?: e.listenedMs), measured = e.streamedMs == null || !e.fromYouTube)
    }
}

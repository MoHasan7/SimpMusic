/*
 * SimpMusic Fix - a personal build of SimpMusic (GPL-3.0).
 *
 * Continuity messages between the phone and the paired computer ("continue where you left off",
 * now playing, remote control, transfer playback). Pure Kotlin + serialization, checked in CI
 * (fix/ci/RemoteWireCheck.kt).
 *
 * Transport and security: core's paired LAN channel (library sync, QR pairing). Every message is
 * sealed with AES-GCM under the key that one phone got at pairing; the associated data binds it to
 * the kind ("remote"), the direction and the phone id, so nobody without the key can read, forge or
 * redirect one. On top of that, here:
 *  - phone -> computer: a strictly increasing sequence number (the computer keeps the last one per
 *    phone on disk) and the send time (within [RemoteWire.MAX_SKEW_MS] of the computer's clock), so a
 *    recorded request (e.g. "play") cannot be replayed, not even after the computer restarts;
 *  - computer -> phone: the reply echoes the request's fresh random nonce, so an old reply (with old
 *    commands) cannot be fed to the phone; commands also carry ids the receiver runs only once.
 * No Google cookie, token or account detail is ever in a message: only what is playing.
 */

package com.maxrave.simpmusic.fix.continuity

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.math.abs
import kotlin.math.max

object RemoteWire {
    const val VERSION = 1

    /** Longest the computer holds a phone's request waiting for a change (long poll). */
    const val MAX_WAIT_MS = 25_000L

    /** Phone and computer clocks may differ by this much; more and requests are refused (and the reason shown). */
    const val MAX_SKEW_MS = 10 * 60_000L

    /** A queued command older than this is dropped instead of run. */
    const val COMMAND_TTL_MS = 60_000L

    const val MAX_QUEUE = 60

    val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    fun encodeRequest(r: PhoneRequest): ByteArray = json.encodeToString(PhoneRequest.serializer(), r).encodeToByteArray()

    fun decodeRequest(b: ByteArray): PhoneRequest? = runCatching { json.decodeFromString(PhoneRequest.serializer(), b.decodeToString()) }.getOrNull()

    fun encodeReply(r: ComputerReply): ByteArray = json.encodeToString(ComputerReply.serializer(), r).encodeToByteArray()

    fun decodeReply(b: ByteArray): ComputerReply? = runCatching { json.decodeFromString(ComputerReply.serializer(), b.decodeToString()) }.getOrNull()
}

/** One queue row, enough to load it on the other device (the stream is resolved there, by id). */
@Serializable
data class RemoteTrack(
    val videoId: String,
    val title: String,
    val artists: List<String> = emptyList(),
    val artworkUrl: String? = null,
    val durationSec: Int? = null,
    val videoType: String? = null,
    val albumId: String? = null,
    val albumName: String? = null,
    val isVideo: Boolean = false,
)

/** What a device plays (or last played), sampled at [sampledAt] on the sender's clock. */
@Serializable
data class RemoteState(
    val deviceName: String,
    val current: RemoteTrack? = null,
    val positionMs: Long = 0,
    val durationMs: Long = 0,
    val playing: Boolean = false,
    val volume: Float = 1f,
    val liked: Boolean = false,
    val queue: List<RemoteTrack> = emptyList(),
    val queueIndex: Int = -1,
    /** Index of [queue]'s first row in the sender's full queue (the window is up to MAX_QUEUE rows). */
    val queueOffset: Int = 0,
    val queueName: String? = null,
    val sampledAt: Long = 0,
) {
    /** Where the playhead is now, assuming it kept playing since [sampledAt] (receiver's view of the sender clock). */
    fun positionAt(senderNow: Long): Long {
        if (!playing) return positionMs
        val p = positionMs + (senderNow - sampledAt).coerceAtLeast(0)
        return if (durationMs > 0) p.coerceAtMost(durationMs) else p
    }

    /** The parts a remote view shows; position drift alone is not a change. */
    fun changeKey(): String = "${current?.videoId}|$playing|${positionMs / 5_000}|$volume|$liked|${queue.size}|$queueIndex"
}

object Cmd {
    const val PLAY = "play"
    const val PAUSE = "pause"
    const val TOGGLE = "toggle"
    const val NEXT = "next"
    const val PREV = "prev"
    const val SEEK = "seek"
    const val VOLUME = "volume"

    /** Play row [RemoteCommand.index] of the receiver's queue (checked against [RemoteCommand.videoId]). */
    const val PLAY_INDEX = "play_index"

    /** "Play on that device": the receiver loads [RemoteCommand.state] (queue + position) and plays it. */
    const val TAKE_OVER = "take_over"

    val ALL = setOf(PLAY, PAUSE, TOGGLE, NEXT, PREV, SEEK, VOLUME, PLAY_INDEX, TAKE_OVER)
}

@Serializable
data class RemoteCommand(
    val id: String,
    val kind: String,
    val positionMs: Long? = null,
    val volume: Float? = null,
    val index: Int? = null,
    val videoId: String? = null,
    val state: RemoteState? = null,
    /** On the sender's clock. */
    val issuedAt: Long = 0,
    val from: String = "",
)

@Serializable
data class PhoneRequest(
    val v: Int = RemoteWire.VERSION,
    val seq: Long,
    val nonce: String,
    val sentAt: Long,
    val state: RemoteState? = null,
    val commands: List<RemoteCommand> = emptyList(),
    /** Ids of computer -> phone commands the phone has run. */
    val acks: List<String> = emptyList(),
    /** 0 = answer now; otherwise hold the reply up to this long until something changes. */
    val waitMs: Long = 0,
    /** The computer state revision the phone already has (long poll returns when it moves). */
    val knownRev: Long = -1,
)

@Serializable
data class ComputerReply(
    val v: Int = RemoteWire.VERSION,
    /** The request's nonce, echoed: proves this reply answers that request. */
    val nonce: String,
    val accepted: Boolean,
    /** Why the request was refused (replay, clock), for the phone's status line. */
    val refused: String? = null,
    val state: RemoteState? = null,
    val rev: Long = 0,
    val commands: List<RemoteCommand> = emptyList(),
    /** Ids of phone -> computer commands the computer ran or dropped. */
    val done: List<String> = emptyList(),
    /** The computer's clock when replying (so the phone can show "x s ago" and extrapolate positions). */
    val now: Long = 0,
)

/** Replay protection for phone -> computer requests. */
object ReplayGuard {
    /** Null when [seq]/[sentAt] are acceptable after [lastSeq]; otherwise the reason. */
    fun check(
        lastSeq: Long,
        seq: Long,
        sentAt: Long,
        now: Long,
    ): String? =
        when {
            seq <= lastSeq -> "replayed or out-of-order request (seq $seq <= $lastSeq)"
            abs(now - sentAt) > RemoteWire.MAX_SKEW_MS -> "clocks differ by ${abs(now - sentAt) / 60_000} min (max ${RemoteWire.MAX_SKEW_MS / 60_000})"
            else -> null
        }

    /**
     * The phone's next sequence number: strictly above the last one sent and never below the
     * clock in microseconds, so it keeps rising across app restarts without being stored.
     */
    fun nextSeq(
        last: Long,
        nowMs: Long,
    ): Long = max(last + 1, nowMs * 1_000)
}

/** Which commands to run: known kind, sane values, not seen before, not stale. */
object CommandFilter {
    fun runnable(
        commands: List<RemoteCommand>,
        alreadyRun: Set<String>,
        senderNow: Long,
    ): List<RemoteCommand> =
        commands
            .asSequence()
            .filter { it.id.isNotBlank() && it.id !in alreadyRun }
            .filter { it.kind in Cmd.ALL }
            .filter { senderNow - it.issuedAt <= RemoteWire.COMMAND_TTL_MS }
            .filter { c ->
                when (c.kind) {
                    Cmd.SEEK -> (c.positionMs ?: -1) >= 0
                    Cmd.VOLUME -> c.volume != null && c.volume in 0f..1f
                    Cmd.PLAY_INDEX -> (c.index ?: -1) >= 0
                    Cmd.TAKE_OVER -> c.state?.current != null
                    else -> true
                }
            }.distinctBy { it.id }
            .toList()

    /** Several seeks/volumes in one batch: only the last of each counts. */
    fun collapse(commands: List<RemoteCommand>): List<RemoteCommand> {
        val lastSeek = commands.lastOrNull { it.kind == Cmd.SEEK }
        val lastVolume = commands.lastOrNull { it.kind == Cmd.VOLUME }
        return commands.filter { (it.kind != Cmd.SEEK || it === lastSeek) && (it.kind != Cmd.VOLUME || it === lastVolume) }
    }
}

/** "Continue where you left off": is the other device's last state worth offering here? */
object ContinueRule {
    const val MAX_AGE_MS = 3 * 24 * 3_600_000L

    fun shouldOffer(
        other: RemoteState?,
        otherReceivedAt: Long,
        now: Long,
        localPlaying: Boolean,
        localVideoId: String?,
        localPositionMs: Long,
        dismissedKey: String?,
    ): Boolean {
        val cur = other?.current ?: return false
        if (localPlaying) return false
        if (now - otherReceivedAt > MAX_AGE_MS) return false
        if (offerKey(other) == dismissedKey) return false
        // Same song already loaded here at about the same place: nothing to continue.
        if (cur.videoId == localVideoId && abs(other.positionMs - localPositionMs) < 15_000) return false
        return true
    }

    fun offerKey(s: RemoteState): String = "${s.deviceName}|${s.current?.videoId}|${s.positionMs / 10_000}"
}

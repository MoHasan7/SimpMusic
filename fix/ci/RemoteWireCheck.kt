// SimpMusic Fix CI check: continuity messages (composeApp fix/continuity/RemoteWire.kt): round trips,
// replay protection, command filtering, the continue rule.
import com.maxrave.simpmusic.fix.continuity.Cmd
import com.maxrave.simpmusic.fix.continuity.CommandFilter
import com.maxrave.simpmusic.fix.continuity.ComputerReply
import com.maxrave.simpmusic.fix.continuity.ContinueRule
import com.maxrave.simpmusic.fix.continuity.PhoneRequest
import com.maxrave.simpmusic.fix.continuity.RemoteCommand
import com.maxrave.simpmusic.fix.continuity.RemoteState
import com.maxrave.simpmusic.fix.continuity.RemoteTrack
import com.maxrave.simpmusic.fix.continuity.RemoteWire
import com.maxrave.simpmusic.fix.continuity.ReplayGuard
import kotlin.system.exitProcess

private var failed = 0
private var total = 0

private fun check(
    what: String,
    ok: Boolean,
    detail: () -> String = { "" },
) {
    total++
    if (ok) println("ok   $what") else {
        failed++
        println("FAIL $what ${detail()}")
    }
}

fun main() {
    val now = 1_767_000_000_000L
    val track = RemoteTrack("SONG0000001", "Amiga Mía", listOf("Alejandro Sanz"), "https://i.ytimg.com/x.jpg", 250)
    val state =
        RemoteState(
            deviceName = "Phone",
            current = track,
            positionMs = 60_000,
            durationMs = 250_000,
            playing = true,
            volume = 0.7f,
            queue = listOf(track, track.copy(videoId = "NEXT0000001", title = "Corazón Partío")),
            queueIndex = 0,
            queueOffset = 12,
            sampledAt = now,
        )
    // Round trips, and unknown fields from a newer build are ignored.
    val req = PhoneRequest(seq = ReplayGuard.nextSeq(0, now), nonce = "n1", sentAt = now, state = state, commands = listOf(RemoteCommand("c1", Cmd.PAUSE, issuedAt = now)), waitMs = 25_000, knownRev = 3)
    val back = RemoteWire.decodeRequest(RemoteWire.encodeRequest(req))
    check("request round trip", back == req) { "$back" }
    val reply = ComputerReply(nonce = "n1", accepted = true, state = state, rev = 4, commands = listOf(RemoteCommand("d1", Cmd.SEEK, positionMs = 5_000, issuedAt = now)), done = listOf("c1"), now = now)
    check("reply round trip", RemoteWire.decodeReply(RemoteWire.encodeReply(reply)) == reply)
    val newer = RemoteWire.encodeReply(reply).decodeToString().replaceFirst("{", "{\"futureField\":[1,2],")
    check("unknown fields ignored", RemoteWire.decodeReply(newer.encodeToByteArray())?.nonce == "n1")
    check("garbage -> null", RemoteWire.decodeRequest("nope".encodeToByteArray()) == null)

    // Replay protection.
    val s1 = ReplayGuard.nextSeq(0, now)
    val s2 = ReplayGuard.nextSeq(s1, now) // same millisecond
    check("seq strictly rises within one ms", s2 > s1)
    check("seq rises across restarts (clock based)", ReplayGuard.nextSeq(0, now + 1) > s2)
    check("fresh request accepted", ReplayGuard.check(lastSeq = s1, seq = s2, sentAt = now, now = now + 500) == null)
    check("replayed request refused", ReplayGuard.check(lastSeq = s2, seq = s2, sentAt = now, now = now + 500) != null)
    check("older request refused", ReplayGuard.check(lastSeq = s2, seq = s1, sentAt = now, now = now) != null)
    check("request from 11 min ago refused", ReplayGuard.check(lastSeq = 0, seq = s1, sentAt = now - 11 * 60_000, now = now) != null)
    check("5 min clock skew tolerated", ReplayGuard.check(lastSeq = 0, seq = s1, sentAt = now + 5 * 60_000, now = now) == null)

    // Commands.
    val cmds =
        listOf(
            RemoteCommand("a", Cmd.PLAY, issuedAt = now),
            RemoteCommand("a", Cmd.PLAY, issuedAt = now), // duplicate id
            RemoteCommand("b", "format_disk", issuedAt = now), // unknown kind
            RemoteCommand("c", Cmd.VOLUME, volume = 1.5f, issuedAt = now), // out of range
            RemoteCommand("d", Cmd.SEEK, positionMs = 10_000, issuedAt = now),
            RemoteCommand("e", Cmd.SEEK, positionMs = 20_000, issuedAt = now),
            RemoteCommand("f", Cmd.NEXT, issuedAt = now - 2 * 60_000), // stale
            RemoteCommand("g", Cmd.TAKE_OVER, issuedAt = now), // no state
            RemoteCommand("h", Cmd.PAUSE, issuedAt = now),
        )
    val run = CommandFilter.collapse(CommandFilter.runnable(cmds, alreadyRun = setOf("h"), senderNow = now))
    check("filter: dedupe, unknown, range, stale, already run; last seek only", run.map { it.id } == listOf("a", "e")) { run.map { it.id }.toString() }

    // Positions and continue.
    check("position runs on while playing", state.positionAt(now + 10_000) == 70_000L)
    check("position capped at duration", state.positionAt(now + 1_000_000) == 250_000L)
    check("paused position stays", state.copy(playing = false).positionAt(now + 10_000) == 60_000L)
    check("offer when idle here", ContinueRule.shouldOffer(state, now, now + 1_000, localPlaying = false, localVideoId = null, localPositionMs = 0, dismissedKey = null))
    check("no offer while playing here", !ContinueRule.shouldOffer(state, now, now, localPlaying = true, localVideoId = null, localPositionMs = 0, dismissedKey = null))
    check("no offer when same song at same place", !ContinueRule.shouldOffer(state, now, now, false, "SONG0000001", 65_000, null))
    check("no offer after dismiss", !ContinueRule.shouldOffer(state, now, now, false, null, 0, ContinueRule.offerKey(state)))
    check("no offer when 4 days old", !ContinueRule.shouldOffer(state, now, now + 4 * 24 * 3_600_000L, false, null, 0, null))

    println("$total checks, $failed failed")
    if (failed > 0) exitProcess(1)
}

// SimpMusic Fix CI check: the likes sync's parser (core FixLikeParser, from fix/core/11) and its
// decisions (composeApp fix/likes/LikesLogic.kt), on saved signed-in-shaped fixtures and on the live
// signed-out responses fix/ci/likes_probe.py just fetched (args[1], optional).
// Run: kotlinc FixLikeParser.kt LikesLogic.kt LikesParserCheck.kt (+ serialization plugin/jars).
import com.maxrave.kotlinytmusicscraper.FixLikeParser
import com.maxrave.simpmusic.fix.likes.HeartAction
import com.maxrave.simpmusic.fix.likes.LikeOp
import com.maxrave.simpmusic.fix.likes.LikesLogic
import java.io.File
import kotlin.system.exitProcess

private var failures = 0
private var checks = 0

private fun check(
    what: String,
    ok: Boolean,
    detail: () -> String = { "" },
) {
    checks++
    if (ok) {
        println("ok   $what")
    } else {
        failures++
        println("FAIL $what ${detail()}")
    }
}

fun main(args: Array<String>) {
    val fixtures = File(args.getOrElse(0) { "fix/ci/fixtures" })
    fun fx(name: String) = File(fixtures, name).readText()

    // 1) Playing the song; its music video is liked (YouTube app). New-style isToggled.
    run {
        val i = FixLikeParser.parse("SONG0000001", fx("next_wrapper_counterpart_liked.json"))
        check("song: own status from the overlay", i.status == "INDIFFERENT") { "$i" }
        check("song: own type ATV", i.musicVideoType == "MUSIC_VIDEO_TYPE_ATV") { "$i" }
        check("song: counterpart id", i.counterpartId == "VIDEO000001") { "$i" }
        check("song: counterpart type OMV", i.counterpartType == "MUSIC_VIDEO_TYPE_OMV") { "$i" }
        check("song: counterpart liked (isToggled)", i.counterpartStatus == "LIKE") { "$i" }
    }
    // Same response, asked about the video id (the counterpart row): roles swap.
    run {
        val i = FixLikeParser.parse("VIDEO000001", fx("next_wrapper_counterpart_liked.json"))
        check("video id: counterpart is the song", i.counterpartId == "SONG0000001") { "$i" }
        check("video id: song not liked", i.counterpartStatus == "INDIFFERENT") { "$i" }
        check("video id: type OMV", i.musicVideoType == "MUSIC_VIDEO_TYPE_OMV") { "$i" }
    }
    // 2) Old-style menu (status is the action), no player overlay: own status from the row menu.
    run {
        val i = FixLikeParser.parse("VIDEO000001", fx("next_wrapper_oldstyle_playing_video.json"))
        check("old style: own (video) not liked from menu", i.status == "INDIFFERENT") { "$i" }
        check("old style: counterpart song liked", i.counterpartId == "SONG0000001" && i.counterpartStatus == "LIKE") { "$i" }
    }
    // 3) Plain row, no counterpart.
    run {
        val i = FixLikeParser.parse("SOLO0000001", fx("next_plain_liked.json"))
        check("plain: liked from overlay", i.status == "LIKE") { "$i" }
        check("plain: no counterpart", i.counterpartId == null && i.counterpartStatus == null) { "$i" }
    }
    // 4) Garbage never throws.
    run {
        val i = FixLikeParser.parse("X", "{\"contents\": 3}")
        check("garbage: nulls, no exception", i.status == null && i.counterpartId == null) { "$i" }
        val j = FixLikeParser.parse("X", "not json at all")
        check("not json: nulls, no exception", j.status == null) { "$j" }
    }
    // 5) Live signed-out responses (shape only): must parse without throwing; signed out, YouTube
    //    reports INDIFFERENT and (as of Dec 2026) no counterpart wrapper.
    val live = args.getOrNull(1)?.let(::File)
    if (live != null && File(live, "ids.txt").exists()) {
        val (atv, omv) = File(live, "ids.txt").readText().trim().split(" ")
        for ((name, id) in listOf("atv" to atv, "omv" to omv, "atv_radio" to atv, "omv_radio" to omv)) {
            val f = File(live, "next_$name.json")
            if (!f.exists()) continue
            val i = FixLikeParser.parse(id, f.readText())
            println("live $name $id -> $i")
            check("live $name: parsed, signed-out status not LIKE", i.status != "LIKE") { "$i" }
        }
    } else {
        println("live responses not available (probe blocked); saved fixtures only")
    }

    // ---- decisions ----
    val now = 1_000_000L
    run {
        val q = LikesLogic.enqueue(listOf(LikeOp("a", true, 1), LikeOp("b", true, 2)), listOf(LikeOp("a", false, 3)))
        check("queue: last op per id wins, order kept", q.map { it.videoId to it.like } == listOf("b" to true, "a" to false)) { "$q" }
    }
    run {
        val ops = LikesLogic.opsForLocalChange("S", liked = false, counterpartId = "V", counterpartLikedOnAccount = true, bothVersions = false, now = now)
        check("unlike removes the liked counterpart too", ops.map { it.videoId to it.like } == listOf("S" to false, "V" to false)) { "$ops" }
        val ops2 = LikesLogic.opsForLocalChange("S", liked = true, counterpartId = "V", counterpartLikedOnAccount = false, bothVersions = false, now = now)
        check("like: playing id only by default", ops2.map { it.videoId } == listOf("S")) { "$ops2" }
        val ops3 = LikesLogic.opsForLocalChange("S", liked = true, counterpartId = "V", counterpartLikedOnAccount = false, bothVersions = true, now = now)
        check("like both versions", ops3.map { it.videoId } == listOf("S", "V")) { "$ops3" }
    }
    run {
        var q = listOf(LikeOp("a", true, 1))
        repeat(LikesLogic.MAX_TRIES) { q = LikesLogic.afterFailure(q, q.first(), now) }
        check("op dropped after MAX_TRIES", q.isEmpty()) { "$q" }
        val q2 = LikesLogic.afterFailure(listOf(LikeOp("a", true, 1)), LikeOp("a", true, 1), now)
        check("failure spaces the next try", q2.single().nextAt == now + 60_000L && LikesLogic.nextDue(q2, now) == null) { "$q2" }
    }
    check("play: account like lights heart", LikesLogic.onPlay(true, false, false, false) == HeartAction.MIRROR_ON)
    check("play: local favourite untouched", LikesLogic.onPlay(false, true, false, false) == HeartAction.NONE)
    check("play: mirrored heart follows an unlike", LikesLogic.onPlay(false, true, true, false) == HeartAction.MIRROR_OFF)
    check("play: pending change wins", LikesLogic.onPlay(false, true, true, true) == HeartAction.NONE)
    run {
        val r =
            LikesLogic.removalCandidates(
                previousAccountLiked = setOf("a", "b", "c", "d"),
                fetched = setOf("a", "V"),
                mirrored = setOf("b", "c", "d"),
                pending = setOf("d"),
                counterpart = mapOf("c" to "V"),
            )
        check("removals: only mirrored, not pending, not liked via counterpart", r == listOf("b")) { "$r" }
        check("removals: >25 held", LikesLogic.holdRemovals((1..26).map { "$it" }) && !LikesLogic.holdRemovals((1..25).map { "$it" }))
    }
    run {
        val a = LikesLogic.titleKey("Amiga Mía", "Alejandro Sanz")
        val b = LikesLogic.titleKey("Amiga Mía (Videoclip)", "AlejandroSanzVEVO")
        val c = LikesLogic.titleKey("Amiga Mia - Official Video", "Alejandro Sanz - Topic")
        val d = LikesLogic.titleKey("Corazón Partío", "Alejandro Sanz")
        check("title key: song == video (brackets, VEVO)", a != null && a == b) { "$a / $b" }
        check("title key: song == ' - Official Video' / Topic", a == c) { "$a / $c" }
        check("title key: other song differs", a != d) { "$a / $d" }
        check("title key: empty -> null", LikesLogic.titleKey("", "x") == null)
    }
    check("isMusic", LikesLogic.isMusic("MUSIC_VIDEO_TYPE_OMV") && !LikesLogic.isMusic(null) && !LikesLogic.isMusic("MUSIC_VIDEO_TYPE_PODCAST_EPISODE"))

    println("$checks checks, $failures failed")
    if (failures > 0) exitProcess(1)
}

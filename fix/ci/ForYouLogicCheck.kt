// CI: the "For you" hub's pure logic (ForYouLogic.kt): time per genre/artist, shared genres, de-dup.
import com.maxrave.simpmusic.fix.foryou.Candidate
import com.maxrave.simpmusic.fix.foryou.ForYouLogic
import com.maxrave.simpmusic.fix.foryou.ForYouSource
import com.maxrave.simpmusic.fix.foryou.Listen

private var failures = 0

private fun check(
    what: String,
    ok: Boolean,
) {
    println((if (ok) "ok   " else "FAIL ") + what)
    if (!ok) failures++
}

private fun c(
    id: String,
    t: String,
    a: String,
) = Candidate(id, t, listOf(a), 200, null, ForYouSource.YOUTUBE)

fun main() {
    val listens =
        listOf(
            Listen("a", "Qué es", listOf("Laura Pausini"), listOf("Latin pop", "Pop"), 3 * 3600),
            Listen("b", "Amiga Mía", listOf("Alejandro Sanz"), listOf("Latin pop"), 1800),
            Listen("c", "Song", listOf("Various Artists"), listOf("Rock"), 600),
        )
    val t = ForYouLogic.taste(listens)
    check("top genre is Latin pop (${t.genres.firstOrNull()})", t.genres.first().first == "Latin pop" && t.genres.first().second == 3 * 3600L + 1800)
    check("top artist is Laura Pausini", t.artists.first().first == "Laura Pausini")
    check("Various Artists is not an artist", t.artists.none { it.first.contains("Various") })
    check("total time", t.totalSeconds == 3 * 3600L + 1800 + 600)
    val shared = ForYouLogic.sharedGenres(listens)
    check("Latin pop shared by 2 recent songs", shared.firstOrNull()?.genre == "Latin pop" && shared.first().songs == listOf("Qué es", "Amiga Mía"))
    check("a genre of one song is not shared", shared.none { it.genre == "Rock" })
    check("same song across sources has one key", ForYouLogic.songKey("Amiga Mía (Official Video)", listOf("Alejandro Sanz")) == ForYouLogic.songKey("Amiga mía feat. X", listOf("Alejandro Sanz")))
    val out =
        ForYouLogic.dedupe(
            listOf(
                listOf(c("1", "One", "X"), c("2", "Two", "Y"), c("a", "Qué es", "Laura Pausini")),
                listOf(c("1", "One", "X"), c("3", "Two (Live)", "Y"), c("4", "Four", "Z")),
            ),
            exclude = setOf("a"),
        )
    check("excluded and repeated songs dropped (${out.map { l -> l.map { it.videoId } }})", out[0].map { it.videoId } == listOf("1", "2") && out[1].map { it.videoId } == listOf("4"))
    val boosted = ForYouLogic.boostAgreement(listOf(c("5", "Five", "Q"), c("4", "Four", "Z")), listOf(listOf(c("9", "Four", "Z"))))
    check("a song two sources agree on goes first", boosted.first().videoId == "4")
    if (failures > 0) {
        println("$failures check(s) failed")
        kotlin.system.exitProcess(1)
    }
    println("for you logic: all good")
}

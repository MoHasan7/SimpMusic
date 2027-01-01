// SimpMusic Fix CI check: the lyrics matcher (LyricsMatch.kt) on fixed cases, including the fix-34
// report ("Qué es" answered with "¿Qué historia es?" by LyricsPlus) and the <5% fallback.
// Optional argument: a LyricsPlus answer saved by CI (lp-que-es.json) to judge a live response too.
// Run: kotlinc LyricsMatch.kt LyricsMatchCheck.kt -include-runtime -d check.jar && java -jar check.jar [lp.json]

import com.maxrave.simpmusic.fix.lyrics.LyricsMatch
import com.maxrave.simpmusic.fix.lyrics.LyricsMatch.Tier
import java.io.File
import kotlin.system.exitProcess

private var failed = 0

private fun check(
    name: String,
    ok: Boolean,
    detail: String = "",
) {
    println((if (ok) "ok   " else "FAIL ") + name + if (detail.isNotEmpty()) "  ($detail)" else "")
    if (!ok) failed++
}

private fun tier(
    title: String,
    artists: List<String>,
    dur: Int?,
    cTitle: String?,
    cArtist: String?,
    cDur: Double?,
): LyricsMatch.Verdict = LyricsMatch.judge(title, artists, dur, cTitle, cArtist, cDur)

private data class Cand(val source: String, val order: Int, val v: LyricsMatch.Verdict)

fun main(args: Array<String>) {
    val lp = listOf("Laura Pausini")

    // --- The reported case -------------------------------------------------------------
    val wrong = tier("Qué es", lp, 201, "Que historia es?", "Laura Pausini", 251.907)
    check("Qué es vs Que historia es? (LyricsPlus, 251.9 s) rejected", wrong.tier == Tier.REJECT, wrong.reason)
    val wrong2 = tier("Qué es", lp, 201, "¿Qué historia es?", "Laura Pausini", null)
    check("Qué es vs ¿Qué historia es? without a length rejected", wrong2.tier == Tier.REJECT, wrong2.reason)
    val wrong3 = tier("Qué es", lp, 201, "¿Qué historia es?", "Laura Pausini", 202.0)
    check("Qué es vs ¿Qué historia es? even at the same length is not strict", !wrong3.isStrict, wrong3.reason)
    val right = tier("Qué es", lp, 201, "Que Es", "Laura Pausini", 200.5)
    check("Qué es vs Que Es (accents, case) 200.5 s strict", right.tier == Tier.STRICT, right.reason)
    val right2 = tier("Qué es", lp, 200, "¡Qué es!", "Laura Pausini, Someone", 203.0)
    check("punctuation and a co-artist still strict (3 s)", right2.tier == Tier.STRICT, right2.reason)

    // --- Normalization -------------------------------------------------------------------
    check("feat. in brackets dropped", LyricsMatch.normalizeTitle("Amiga Mía (feat. Someone)") == "amiga mia")
    check("feat. tail dropped", LyricsMatch.normalizeTitle("Song ft. X & Y") == "song")
    check("Official Video dropped", LyricsMatch.normalizeTitle("Despacito (Official Video)") == "despacito")
    check("Remastered 2011 bracket dropped", LyricsMatch.normalizeTitle("Let It Be [Remastered 2011]") == "let it be")
    check("- 2009 Remaster dropped", LyricsMatch.normalizeTitle("Come Together - 2009 Remaster") == "come together")
    check("- Remastered dropped", LyricsMatch.normalizeTitle("Come Together - Remastered") == "come together")
    check("(Live) kept", LyricsMatch.normalizeTitle("Aprendiz (Live)") == "aprendiz live")
    check(
        "Artist - Title reduced when left part is the artist",
        LyricsMatch.normalizeTitle("Laura Pausini - Qué es (Official Video)", lp) == "que es",
        LyricsMatch.normalizeTitle("Laura Pausini - Qué es (Official Video)", lp),
    )
    check("decomposed accent folded", LyricsMatch.normalizeTitle("Que\u0301 es") == "que es")
    check("artist split", LyricsMatch.splitArtists("Laura Pausini & Alejandro Sanz feat. Someone") == listOf("laura pausini", "alejandro sanz", "someone"))
    check("artist - Topic", LyricsMatch.splitArtists("Laura Pausini - Topic") == listOf("laura pausini"))

    // --- Strict rule details ---------------------------------------------------------------
    check("substring title not strict", !tier("Love", listOf("A"), 200, "Love Story", "A", 200.0).isStrict)
    check("Live vs studio not strict", !tier("Aprendiz", listOf("Alejandro Sanz"), 250, "Aprendiz (Live)", "Alejandro Sanz", 250.0).isStrict)
    check("other artist same title rejected", tier("Hello", listOf("Adele"), 295, "Hello", "Lionel Richie", 250.0).tier == Tier.REJECT)
    check("exact but 4 s off is not strict", !tier("Hello", listOf("Adele"), 295, "Hello", "Adele", 299.5).isStrict)
    check("exact, 4 s off on 295 s is a fallback (<5%)", tier("Hello", listOf("Adele"), 295, "Hello", "Adele", 299.5).tier == Tier.FALLBACK)
    check("any of the track's artists", tier("Song", listOf("A", "Laura Pausini"), 200, "Song", "Laura Pausini", 201.0).isStrict)
    check("no length from source -> STRICT_NO_DURATION", tier("Song", listOf("A"), 200, "Song", "A", null).tier == Tier.STRICT_NO_DURATION)
    check("our length unknown + exact -> STRICT", tier("Song", listOf("A"), null, "Song", "A", 180.0).tier == Tier.STRICT)
    check("no title (BetterLyrics) within 5% -> FALLBACK", tier("Song", listOf("A"), 229, null, null, 229.4).tier == Tier.FALLBACK)
    check("no title (BetterLyrics) 10% off -> REJECT", tier("Song", listOf("A"), 229, null, null, 252.0).tier == Tier.REJECT)
    check("fallback needs a similar title", tier("Qué es", lp, 201, "Otra cosa distinta", "Laura Pausini", 201.0).tier == Tier.REJECT)

    // --- Fallback pick (< 5 %) -------------------------------------------------------------
    // Track 240 s. No strict match anywhere: NetEase 248 s (3.3 %, exact title) and LRCLIB 246 s
    // (2.5 %, exact title) are fallbacks, KuGou 254 s (5.8 %) is not. Same title share: closer
    // length wins -> LRCLIB, though NetEase is earlier in the user's order.
    val track = listOf("Artist")
    val cands =
        listOf(
            Cand("netease", 0, tier("Canción", track, 240, "Cancion", "Artist", 248.0)),
            Cand("kugou", 1, tier("Canción", track, 240, "Canción", "Artist", 254.0)),
            Cand("lrclib", 2, tier("Canción", track, 240, "Canción", "Artist", 246.0)),
        )
    check("5.8 % off is not a fallback", cands[1].v.tier == Tier.REJECT, cands[1].v.reason)
    check("none strict", cands.none { it.v.isStrict })
    val pick = LyricsMatch.bestFallback(cands, { it.v }, { it.order })
    check("fallback picks the closest length under 5 %", pick?.source == "lrclib", "${pick?.source}")
    // Tie: same title share and same whole second -> earliest source.
    val tie =
        listOf(
            Cand("lyrics_plus", 0, tier("Canción", track, 240, "Cancion", "Artist", 246.2)),
            Cand("lrclib", 1, tier("Canción", track, 240, "Canción", "Artist", 246.4)),
        )
    check("tie -> earliest source in the user's order", LyricsMatch.bestFallback(tie, { it.v }, { it.order })?.source == "lyrics_plus")
    check("nothing within 5 % -> no lyrics", LyricsMatch.bestFallback(listOf(cands[1]), { it.v }, { it.order }) == null)

    // --- Durations ---------------------------------------------------------------------------
    check("duration 00:03:34.650", LyricsMatch.parseDuration("00:03:34.650") == 214.65)
    check("duration 3:49.387", LyricsMatch.parseDuration("3:49.387") == 229.387)
    check("duration 214650ms", LyricsMatch.parseDuration("214650ms") == 214.65)

    // --- A live LyricsPlus answer saved by CI, when present ----------------------------------
    args.firstOrNull()?.let { File(it) }?.takeIf { it.isFile && it.length() > 0 }?.let { f ->
        val text = f.readText()
        val title = Regex("\"selectedSongMetadata\"\\s*:\\s*\\{[^}]*\"title\"\\s*:\\s*\"([^\"]*)\"").find(text)?.groupValues?.get(1)
            ?: Regex("\"title\"\\s*:\\s*\"([^\"]*)\"").find(text)?.groupValues?.get(1)
        val artist = Regex("\"artist\"\\s*:\\s*\"([^\"]*)\"").find(text)?.groupValues?.get(1)
        val dur = Regex("\"duration\"\\s*:\\s*([0-9.]+)\\s*,\\s*\"songISRC\"").find(text)?.groupValues?.get(1)?.toDoubleOrNull()
        val v = tier("Qué es", lp, 201, title, artist, dur)
        println("live LyricsPlus answer for Qué es: \"$title\" - $artist (${dur ?: "?"} s) -> ${v.tier}: ${v.reason}")
        val isQueEs = title != null && LyricsMatch.normalizeTitle(title) == "que es"
        check("live LyricsPlus answer judged correctly", if (isQueEs) v.usable else v.tier == Tier.REJECT, v.reason)
    }

    println(if (failed == 0) "all lyrics-match checks passed" else "$failed lyrics-match check(s) FAILED")
    if (failed != 0) exitProcess(1)
}

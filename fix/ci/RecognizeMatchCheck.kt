// SimpMusic Fix CI check: the recognized-song matcher (RecognizedMatch.kt) on fixed cases and, when
// fix/ci/ytm_probe.py could reach YouTube Music, on the real search results it wrote (ytm.tsv).
// Run: kotlinc RecognizedMatch.kt RecognizeMatchCheck.kt -include-runtime -d check.jar && java -jar check.jar ytm.tsv

import com.maxrave.simpmusic.fix.recognize.CandidateKind
import com.maxrave.simpmusic.fix.recognize.RecognizedMatch
import com.maxrave.simpmusic.fix.recognize.RecognizedMatch.Cand
import com.maxrave.simpmusic.fix.recognize.RecognizedMatch.Want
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

private fun atv(
    title: String,
    artist: String,
    album: String?,
    secs: Int,
    rank: Int = 0,
) = Cand(title, listOf(artist), album, "MUSIC_VIDEO_TYPE_ATV", secs, false, rank)

private fun best(
    w: Want,
    cs: List<Cand>,
) = cs.mapNotNull { c -> RecognizedMatch.score(w, c)?.let { c to it } }.sortedByDescending { it.second.score }

fun main(args: Array<String>) {
    // Text folding: composed and decomposed accents, case.
    check("fold composed í", RecognizedMatch.norm("Amiga Mía") == "amiga mia", RecognizedMatch.norm("Amiga Mía"))
    check("fold decomposed i+U+0301", RecognizedMatch.norm("Amiga Mi\u0301a") == "amiga mia", RecognizedMatch.norm("Amiga Mi\u0301a"))
    check("fold Malú", RecognizedMatch.norm("MALÚ") == "malu")

    // Title cleaning.
    val clean =
        mapOf(
            "Aprendiz (Live)" to "Aprendiz",
            "Aprendiz [Live]" to "Aprendiz",
            "Aprendiz - Live" to "Aprendiz",
            "Aprendiz (En Directo)" to "Aprendiz",
            "Aprendiz (En Vivo)" to "Aprendiz",
            "Corazón Partío (Remastered 2021)" to "Corazón Partío",
            "Looking For Paradise (feat. Alicia Keys)" to "Looking For Paradise",
            "Amiga Mía" to "Amiga Mía",
            "(I Can't Get No) Satisfaction" to "(I Can't Get No) Satisfaction",
        )
    clean.forEach { (i, o) -> check("clean \"$i\"", RecognizedMatch.cleanTitle(i) == o, RecognizedMatch.cleanTitle(i)) }
    check("featured", RecognizedMatch.featuredOf("Looking For Paradise (feat. Alicia Keys)") == "Alicia Keys")
    val qs = RecognizedMatch.queriesFor("Aprendiz (Live)", "Alejandro Sanz")
    check("queries for Aprendiz (Live)", qs == listOf("Aprendiz Alejandro Sanz", "Aprendiz"), qs.toString())

    // Amiga Mía (studio), the results YouTube Music gave on 2026-12-27.
    val amiga =
        listOf(
            atv("Amiga mía", "Alejandro Sanz", "Más", 291, 0),
            atv("Corazón partío", "Alejandro Sanz", "Más", 344, 1),
            atv("Amiga Mía", "Ramiro y su banda", "Dame tu Amor", 249, 2),
            atv("Amiga mía", "Alejandro Sanz", "MTV Unplugged", 305, 4),
            atv("Amiga Mía (Primera Fila) (En Vivo)", "Yuri", "Primera Fila (En Vivo)", 226, 7),
        )
    for (title in listOf("Amiga Mía", "Amiga Mi\u0301a", "AMIGA MIA")) {
        val r = best(Want(title, "Alejandro Sanz", false, 291), amiga)
        val top = r.firstOrNull()
        check(
            "\"$title\" - Alejandro Sanz -> confident studio track",
            top != null && top.second.confident && top.first.album == "Más" && top.first.title == "Amiga mía",
            r.take(3).joinToString { "${it.first.title}/${it.first.artists}/${it.first.album} ${it.second}" },
        )
    }
    val ramiro = best(Want("Amiga Mía", "Alejandro Sanz", false), amiga).first { it.first.artists == listOf("Ramiro y su banda") }
    check("other artist kept as a candidate, labelled By", ramiro.second.kind == CandidateKind.OTHER_ARTIST && !ramiro.second.confident)

    // Aprendiz (Live): Shazam says live.
    val aprendiz =
        listOf(
            atv("Aprendiz (Unplugged)", "Alejandro Sanz", "Grandes exitos 1997-2004", 301, 0),
            atv("Aprendiz (Directo Mexico)", "Malú", "Intima Guerra Fria", 302, 1),
            atv("Aprendiz", "Malú", "Aprendiz", 300, 2),
            Cand("Aprendiz (letra) -Alejandro Sanz-", listOf("Gaby Ordoñez"), null, "MUSIC_VIDEO_TYPE_UGC", 291, true, 3),
        )
    val ra = best(Want("Aprendiz (Live)", "Alejandro Sanz", true), aprendiz)
    check("Aprendiz (Live) -> never empty", ra.size >= 3, ra.size.toString())
    check("Aprendiz (Live) -> Alejandro Sanz live version first", ra.first().first.artists == listOf("Alejandro Sanz"), ra.first().toString())
    val malu = ra.first { it.first.title == "Aprendiz" }
    check("Aprendiz - Malú listed as By Malú", malu.second.kind == CandidateKind.OTHER_ARTIST && malu.second.artists == listOf("Malú"))
    val studioOnly = best(Want("Aprendiz (Live)", "Alejandro Sanz", true), listOf(atv("Aprendiz", "Alejandro Sanz", "X", 290)))
    check("live wanted, studio found -> candidate (picker), not rejected", studioOnly.size == 1 && !studioOnly[0].second.confident)
    check("row labels are not artists", RecognizedMatch.cleanArtists(listOf("Song", "Alejandro Sanz", "4:51", "686M views")) == listOf("Alejandro Sanz"))

    // Real results from the probe (skipped when the runner could not reach YouTube Music).
    val f = args.firstOrNull()?.let { File(it) }
    if (f == null || !f.exists() || f.length() == 0L) {
        println("note: no live search results (probe could not reach YouTube Music) - live check skipped")
    } else {
        val rows =
            f.readLines().mapNotNull { l ->
                val p = l.split('\t')
                if (p.size < 7) null else p[0] to Cand(p[1], p[2].split('|').filter { it.isNotBlank() }, p[3].ifBlank { null }, p[4].ifBlank { null }, p[5].toIntOrNull(), p[6] == "1", 0)
            }
        println("live rows: ${rows.size}")
        val songsAmiga = rows.filter { it.first == "Amiga Mía Alejandro Sanz" && !it.second.fromVideos }.mapIndexed { i, r -> r.second.copy(rank = i) }
        check("live: songs search for Amiga Mía returned results", songsAmiga.isNotEmpty(), songsAmiga.size.toString())
        if (songsAmiga.isNotEmpty()) {
            val r = best(Want("Amiga Mía", "Alejandro Sanz", false), songsAmiga)
            check("live: Amiga Mía matched confidently", r.firstOrNull()?.second?.confident == true, r.take(3).joinToString { "${it.first.title}/${it.first.artists} ${it.second.score}" })
        }
        val songsAprendiz = rows.filter { it.first.startsWith("Aprendiz") && !it.second.fromVideos }.map { it.second }
        val rap = best(Want("Aprendiz (Live)", "Alejandro Sanz", true), songsAprendiz)
        check("live: Aprendiz (Live) gives picker candidates", rap.isNotEmpty(), rap.take(4).joinToString { "${it.first.title}/${it.first.artists} ${it.second.kind}" })
    }

    if (failed > 0) {
        println("$failed check(s) failed")
        exitProcess(1)
    }
    println("all recognized-song matcher checks passed")
}

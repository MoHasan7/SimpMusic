/*
 * SimpMusic Fix - a personal build of SimpMusic (GPL-3.0).
 *
 * How a song Shazam recognized is compared with YouTube Music results. Pure Kotlin (stdlib only),
 * so CI compiles it with fix/ci/RecognizeMatchCheck.kt and checks it on real search results before
 * every build. RecognizedSave runs the searches and keeps the choices.
 *
 * - Text is folded before any comparison: lower case, accents dropped ("Mía" = "Mia", composed or
 *   decomposed), punctuation to spaces.
 * - Titles are cleaned first: "(Live)", "[Live]", "- Live", "(En Directo)", "(En Vivo)",
 *   "(Remastered 2011)", "(feat. X)" ... are not part of the song's name.
 * - Artist names that are row labels ("Song", "Video", "Single" ...) or numbers are ignored.
 * - A result is never thrown away for its artist or version: it gets a lower score and a label
 *   (Original / Live / Cover / By <artist>) and the picker shows it. Only a clear title match by the
 *   same artist, same live/studio kind, an official track, is "confident" and used without asking.
 */

package com.maxrave.simpmusic.fix.recognize

import kotlin.math.abs

enum class CandidateKind { ORIGINAL, COVER, LIVE, OTHER_ARTIST }

object RecognizedMatch {
    /** The recognized song. */
    data class Want(
        val title: String,
        val artist: String,
        val live: Boolean,
        val durationSec: Long? = null,
    )

    /** One search result. */
    data class Cand(
        val title: String,
        val artists: List<String>,
        val album: String?,
        val videoType: String?,
        val durationSec: Int?,
        val fromVideos: Boolean,
        val rank: Int,
    )

    data class Scored(
        val score: Float,
        val kind: CandidateKind,
        val confident: Boolean,
        val titleSim: Float,
        val artistOk: Boolean,
        /** A live recording (title or album says so). */
        val live: Boolean,
        /** The candidate's artists without row labels. */
        val artists: List<String>,
    )

    // ---- Text ----

    private const val FROM = "áàâäãåāăąǎçćčĉċďđéèêëēĕėęěíìîïĩīĭįıñńňņóòôöõøōŏőǒšśşșťţțúùûüũūŭůűųǔýÿžźż"
    private const val TO = "aaaaaaaaaacccccddeeeeeeeeeiiiiiiiiinnnnoooooooooosssstttuuuuuuuuuuuyyzzz"

    /** Lower case without accents: composed (í) and decomposed (i + U+0301) both give "i". */
    fun fold(s: String): String {
        val sb = StringBuilder(s.length)
        for (ch in s.lowercase()) {
            if (ch.code in 0x0300..0x036F) continue // combining accents
            val i = FROM.indexOf(ch)
            sb.append(if (i >= 0 && i < TO.length) TO[i] else ch)
        }
        return sb.toString()
    }

    /** Folded, punctuation to single spaces. */
    fun norm(s: String): String =
        fold(s)
            .map { if (it.isLetterOrDigit()) it else ' ' }
            .joinToString("")
            .split(' ')
            .filter { it.isNotEmpty() }
            .joinToString(" ")

    private fun wordSet(s: String): Set<String> = norm(s).split(' ').filter { it.isNotEmpty() }.toSet()

    private fun dice(
        a: Set<String>,
        b: Set<String>,
    ): Float = if (a.isEmpty() || b.isEmpty()) 0f else 2f * a.intersect(b).size / (a.size + b.size)

    private val OPT = setOf(RegexOption.IGNORE_CASE)
    val LIVE_WORDS = Regex("\\b(live|en vivo|en directo|ao vivo|dal vivo|en concierto|unplugged|in concert|concierto|directo)\\b", OPT)
    val COVER_WORDS =
        Regex("\\b(cover|karaoke|instrumental|tribute|tributo|8d|nightcore|slowed|sped up|reverb|piano version|lofi|lo fi|lo-fi)\\b", OPT)
    private val ARTIST_SPLIT =
        Regex("\\s*(?:,|&|/|\\+|;|\\bfeat\\.?|\\bft\\.?|\\bfeaturing\\b|\\bwith\\b|\\bx\\b|\\by\\b|\\band\\b|\\bcon\\b)\\s*", OPT)

    /** Words that mark a bracket / dash part as "which recording", not part of the song's name. */
    private val VERSION_PART =
        Regex(
            "\\b(live|en vivo|en directo|directo|ao vivo|dal vivo|en concierto|unplugged|in concert|concierto|remaster(ed)?|remasterizado|remasterizada|" +
                "remix|version|versión|versao|versão|edit|mix|mono|stereo|deluxe|bonus|demo|acoustic|acústico|acustico|radio|single|" +
                "official|oficial|audio|video|vídeo|lyric(s)?|letra|visualizer|explicit|clean|feat\\.?|ft\\.?|featuring|with|con|\\d{4})\\b",
            OPT,
        )
    private val FEAT_IN_TITLE = Regex("[(\\[]\\s*(?:feat\\.?|ft\\.?|featuring|with|con)\\s+([^)\\]]+)[)\\]]", OPT)
    private val FEAT_TAIL = Regex("\\s+(?:feat\\.?|ft\\.?|featuring)\\s+(.+)$", OPT)
    private val BRACKETS = Regex("\\s*[(\\[]([^)\\]]*)[)\\]]")
    private val DASH_PART = Regex("\\s+[-–—]\\s+(.+)$")

    /** Row labels YouTube Music puts where an artist would be, and other non-names. */
    private val NOT_ARTIST = setOf("song", "video", "single", "ep", "album", "episode", "podcast", "artist", "playlist", "canción", "cancion", "vídeo")
    private val NUMBERISH = Regex("^[\\d:.,]+\\s*[a-z]?$|^[\\d.,]+\\s*[kmb]?\\s+(views?|plays?|reproducciones|visualizaciones)$", OPT)

    /** "Aprendiz (Live)" -> "Aprendiz"; "Song - Remastered 2011" -> "Song"; "X (feat. Y)" -> "X" (Y is [featuredOf]). */
    fun cleanTitle(title: String): String {
        var t = title.trim()
        t = FEAT_IN_TITLE.replace(t, "")
        t = FEAT_TAIL.replace(t, "")
        t = BRACKETS.replace(t) { m -> if (VERSION_PART.containsMatchIn(m.groupValues[1])) "" else m.value }
        DASH_PART.find(t)?.let { m -> if (VERSION_PART.containsMatchIn(m.groupValues[1])) t = t.substring(0, m.range.first) }
        t = t.trim().trimEnd('-', '–', '—', ',', ' ')
        return t.ifBlank { title.trim() }
    }

    fun featuredOf(title: String): String? =
        (FEAT_IN_TITLE.find(title)?.groupValues?.get(1) ?: FEAT_TAIL.find(title)?.groupValues?.get(1))?.trim()?.takeIf { it.isNotBlank() }

    /** The whole artist line first, then each name in it. */
    fun artistsOf(artist: String): List<String> {
        val parts = artist.split(ARTIST_SPLIT).map { it.trim() }.filter { it.isNotEmpty() }
        return (listOf(artist.trim()) + parts).distinct().filter { it.isNotEmpty() }
    }

    fun cleanArtists(list: List<String>): List<String> =
        list.map { it.trim() }.filter { a -> a.isNotEmpty() && norm(a) !in NOT_ARTIST && !NUMBERISH.containsMatchIn(a.trim()) }

    /** The queries, in order: "title artist", "title full-artist-line", "title", title + featured artist. */
    fun queriesFor(
        title: String,
        artist: String,
    ): List<String> {
        val clean = cleanTitle(title)
        val artists = artistsOf(artist)
        val main = artists.drop(1).firstOrNull() ?: artists.firstOrNull().orEmpty()
        val feat = featuredOf(title) ?: artists.drop(2).firstOrNull()
        return listOfNotNull(
            "$clean $main",
            if (artist.isNotBlank() && norm(artist) != norm(main)) "$clean $artist" else null,
            clean,
            feat?.let { "$clean $it" },
        ).map { it.trim() }.filter { it.isNotBlank() }.distinctBy { norm(it) }
    }

    /** Title closeness after cleaning and folding both (1 = same words). */
    fun titleSim(
        a: String,
        b: String,
    ): Float {
        val ca = norm(cleanTitle(a))
        val cb = norm(cleanTitle(b))
        if (ca.isEmpty() || cb.isEmpty()) return 0f
        if (ca == cb) return 1f
        val d = dice(wordSet(ca), wordSet(cb))
        val inside = (cb.startsWith("$ca ") || ca.startsWith("$cb ")) && minOf(ca.length, cb.length) >= 4
        return if (inside) maxOf(d, 0.8f) else d
    }

    fun sameArtist(
        want: List<String>,
        cand: List<String>,
    ): Boolean =
        want.any { a ->
            val wa = wordSet(a)
            val na = norm(a)
            cand.any { b ->
                val wb = wordSet(b)
                val nb = norm(b)
                wa.isNotEmpty() && wb.isNotEmpty() && (na == nb || dice(wa, wb) >= 0.6f || (na.length >= 4 && (nb.contains(na) || na.contains(nb) && nb.length >= 4)))
            }
        }

    /** Null only when the title is not close (it is then not the same song at all). */
    fun score(
        want: Want,
        c: Cand,
    ): Scored? {
        val sim = titleSim(want.title, c.title)
        if (sim < 0.5f) return null
        val wantArtists = artistsOf(want.artist) + listOfNotNull(featuredOf(want.title))
        val candArtists = cleanArtists(c.artists)
        // A video's channel can be "Alejandro Sanz - Topic" / "AlejandroSanzVEVO": the name inside counts.
        val artistOk =
            candArtists.isNotEmpty() && sameArtist(wantArtists, candArtists) ||
                (candArtists.isEmpty() && c.album != null && sameArtist(wantArtists, listOf(c.album)))
        val queryCover = COVER_WORDS.containsMatchIn(fold(want.title))
        val candLive = LIVE_WORDS.containsMatchIn(fold(c.title)) || (c.album?.let { LIVE_WORDS.containsMatchIn(fold(it)) } == true)
        val candCover = !queryCover && COVER_WORDS.containsMatchIn(fold(c.title))
        var score = sim * 0.6f + (if (artistOk) 0.3f else 0f)
        if (candCover) score -= 0.35f
        if (candLive != want.live) score -= 0.06f else score += 0.04f
        when (c.videoType) {
            "MUSIC_VIDEO_TYPE_ATV" -> score += 0.08f
            "MUSIC_VIDEO_TYPE_OMV" -> score += 0.04f
            "MUSIC_VIDEO_TYPE_UGC" -> score -= 0.08f
        }
        if (c.fromVideos) score -= 0.04f
        val secs = c.durationSec
        var lengthOk = true
        if (secs != null && secs > 0) {
            if (secs < 45 || secs > 15 * 60) {
                score -= 0.3f
                lengthOk = false
            } else if (want.durationSec != null && want.durationSec > 0) {
                val diff = abs(secs - want.durationSec)
                if (diff <= 4) score += 0.04f else if (diff > 40) score -= 0.08f
            }
        }
        score -= c.rank * 0.005f
        val kind =
            when {
                candCover || (c.videoType == "MUSIC_VIDEO_TYPE_UGC" && !artistOk) -> CandidateKind.COVER
                !artistOk -> CandidateKind.OTHER_ARTIST
                candLive -> CandidateKind.LIVE
                else -> CandidateKind.ORIGINAL
            }
        val confident =
            sim >= 0.85f && artistOk && !candCover && candLive == want.live && lengthOk && !c.fromVideos &&
                (c.videoType == "MUSIC_VIDEO_TYPE_ATV" || c.videoType == "MUSIC_VIDEO_TYPE_OMV")
        return Scored(score, kind, confident, sim, artistOk, candLive, candArtists)
    }
}

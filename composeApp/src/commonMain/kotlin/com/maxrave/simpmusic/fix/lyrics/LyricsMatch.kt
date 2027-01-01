/*
 * SimpMusic Fix - a personal build of SimpMusic (GPL-3.0).
 *
 * Whether lyrics a source found belong to the song being played. Pure Kotlin (stdlib only), so CI
 * compiles it with fix/ci/LyricsMatchCheck.kt and checks it before every build.
 *
 * Observed (fix-34): LyricsPlus answered "Qué es" (Laura Pausini, 3:21) with "Que historia es?"
 * (1996, 4:12). The old rule (title word share >= 0.6, no duration check on LyricsPlus) took it.
 *
 * Tiers:
 *  - STRICT: the normalized titles are equal, one of the track's artists is one of the source's
 *    artists, and the lengths are within [STRICT_SECONDS] (or our own length is unknown).
 *  - STRICT_NO_DURATION: as STRICT, but the source gave no length. Used only when no source at
 *    all gave a STRICT match (the "nothing contradicts" case), before any fallback.
 *  - FALLBACK: not strict, but the length differs by less than [FALLBACK_FRACTION] of the track's,
 *    the title is reasonably similar (word share >= [FALLBACK_TITLE]) and the artist does not
 *    disagree. Used only when no source gave a strict match.
 *  - REJECT: anything else. Never shown.
 *
 * Normalizing a title: lower case, accents folded (composed or decomposed), "¿?¡!" and other
 * punctuation to spaces, "(feat. X)" / "feat. X", "(Official Video)", "(Lyrics)", "(Remastered 2011)",
 * "- 2011 Remaster", "- Topic" dropped, and "Artist - Title" reduced to "Title" when the left part is
 * one of the artists. Version words ("Live", "Remix", "Acoustic" ...) stay, so "Song (Live)" is not
 * "Song". Never substring or fuzzy for STRICT.
 */

package com.maxrave.simpmusic.fix.lyrics

import kotlin.math.abs

object LyricsMatch {
    const val STRICT_SECONDS = 3.0
    const val FALLBACK_FRACTION = 0.05
    const val FALLBACK_TITLE = 0.5f

    enum class Tier { STRICT, STRICT_NO_DURATION, FALLBACK, REJECT }

    data class Verdict(
        val tier: Tier,
        /** Word share of the normalized titles, 0..1 (0.5 when the source named no title). */
        val titleSimilarity: Float,
        /** Seconds between the two lengths, null when one is unknown. */
        val durationGap: Double?,
        val reason: String,
    ) {
        val isStrict: Boolean get() = tier == Tier.STRICT
        val usable: Boolean get() = tier != Tier.REJECT
    }

    private const val FROM = "áàâäãåāăąǎçćčĉċďđéèêëēĕėęěíìîïĩīĭįıñńňņóòôöõøōŏőǒšśşșťţțúùûüũūŭůűųǔýÿžźżł"
    private const val TO = "aaaaaaaaaacccccddeeeeeeeeeiiiiiiiiinnnnoooooooooosssstttuuuuuuuuuuuyyzzzl"

    /** Lower case without accents. */
    fun fold(s: String): String {
        val sb = StringBuilder(s.length)
        for (ch in s.lowercase()) {
            if (ch.code in 0x0300..0x036F) continue
            when (ch) {
                'ß' -> sb.append("ss")
                'æ' -> sb.append("ae")
                'œ' -> sb.append("oe")
                else -> {
                    val i = FROM.indexOf(ch)
                    sb.append(if (i >= 0 && i < TO.length) TO[i] else ch)
                }
            }
        }
        return sb.toString()
    }

    /** Folded, every non letter/digit to a single space, trimmed. */
    fun plain(s: String): String =
        fold(s)
            .map { if (it.isLetterOrDigit()) it else ' ' }
            .joinToString("")
            .split(' ')
            .filter { it.isNotEmpty() }
            .joinToString(" ")

    private val OPT = setOf(RegexOption.IGNORE_CASE)
    private val BRACKET = Regex("[(\\[（【]([^)\\]）】]*)[)\\]）】]")
    private val DECORATION =
        Regex(
            "^\\s*(feat\\.?|ft\\.?|featuring|with|prod\\.?|produced by)\\s.*$" +
                "|\\b(official|video|audio|lyrics?|letra|visuali[sz]er|mv|m/v|hd|4k|hq|explicit|clean)\\b" +
                "|\\bremaster(ed)?\\b",
            OPT,
        )
    private val DASH_SUFFIX =
        Regex("\\s+[-–—]\\s+(\\d{4}\\s+)?(remaster(ed)?|digital(ly)? remaster(ed)?)(\\s+(version|\\d{4}))?\\s*$", OPT)
    private val TOPIC = Regex("\\s+[-–—]\\s+topic\\s*$", OPT)
    private val FEAT_TAIL = Regex("\\s+(feat\\.?|ft\\.?|featuring)\\s+.*$", OPT)
    private val ARTIST_SPLIT = Regex("\\s*(,|&|/|;|、|\\+|\\band\\b|\\by\\b|\\bx\\b|\\bvs\\.?|\\bfeat\\.?|\\bft\\.?|\\bfeaturing\\b|\\bwith\\b|\\bcon\\b)\\s*", OPT)

    /** "A, B & C feat. D" -> [a, b, c, d], each normalized; "- Topic" dropped. */
    fun splitArtists(artist: String?): List<String> =
        if (artist.isNullOrBlank()) {
            emptyList()
        } else {
            TOPIC.replace(artist, "").split(ARTIST_SPLIT).map { plain(it) }.filter { it.isNotEmpty() }.distinct()
        }

    /** The normalized title, see the file comment. */
    fun normalizeTitle(
        title: String,
        artists: List<String> = emptyList(),
    ): String {
        var t = TOPIC.replace(title, "")
        t = DASH_SUFFIX.replace(t, "")
        // Bracketed parts: decorations go, anything else (a version like "Live") stays as words.
        t =
            BRACKET.replace(t) { m ->
                val inner = m.groupValues[1]
                if (DECORATION.containsMatchIn(inner)) " " else " $inner "
            }
        t = FEAT_TAIL.replace(t, "")
        // "Artist - Title": the left part names one of the artists.
        val dash = Regex("\\s+[-–—]\\s+").find(t)
        if (dash != null && artists.isNotEmpty()) {
            val left = plain(t.substring(0, dash.range.first))
            val normArtists = artists.map { plain(it) }
            if (left.isNotEmpty() && (left in normArtists || splitArtists(left).any { it in normArtists })) {
                t = t.substring(dash.range.last + 1)
            }
        }
        return plain(t)
    }

    private fun words(s: String): Set<String> = s.split(' ').filter { it.isNotEmpty() }.toSet()

    fun titleSimilarity(
        a: String,
        b: String,
    ): Float {
        val x = words(a)
        val y = words(b)
        return if (x.isEmpty() || y.isEmpty()) 0f else 2f * x.intersect(y).size / (x.size + y.size)
    }

    private fun artistLoose(
        a: String,
        b: String,
    ): Boolean = a == b || titleSimilarity(a, b) >= 0.5f || (a.length >= 4 && b.contains(a)) || (b.length >= 4 && a.contains(b))

    /**
     * [trackArtists] are the artists of the song being played (any may match); [candidateTitle] /
     * [candidateArtist] / [candidateDuration] are what the source says it found (null = not given).
     */
    fun judge(
        trackTitle: String,
        trackArtists: List<String>,
        trackDuration: Int?,
        candidateTitle: String?,
        candidateArtist: String?,
        candidateDuration: Double?,
    ): Verdict {
        val mine = trackArtists.flatMap { splitArtists(it) }.distinct()
        val theirs = splitArtists(candidateArtist)
        val wanted = trackDuration?.takeIf { it > 0 }?.toDouble()
        val got = candidateDuration?.takeIf { it > 0 }
        val gap = if (wanted != null && got != null) abs(wanted - got) else null
        val gapText = gap?.let { "gap ${(it * 10).toLong() / 10.0}s" } ?: "no length"
        val withinFallback = gap != null && wanted != null && gap < wanted * FALLBACK_FRACTION

        if (candidateTitle.isNullOrBlank()) {
            // The source names no song (BetterLyrics gives only a length): never strict.
            return if (withinFallback) {
                Verdict(Tier.FALLBACK, 0.5f, gap, "no title from source, $gapText")
            } else {
                Verdict(Tier.REJECT, 0f, gap, "no title from source, $gapText")
            }
        }
        val a = normalizeTitle(trackTitle, trackArtists)
        val b = normalizeTitle(candidateTitle, listOfNotNull(candidateArtist) + trackArtists)
        val sim = if (a.isNotEmpty() && a == b) 1f else titleSimilarity(a, b)
        val titleExact = a.isNotEmpty() && a == b
        val artistExact = mine.isNotEmpty() && theirs.isNotEmpty() && mine.any { it in theirs }
        val artistDisagrees = mine.isNotEmpty() && theirs.isNotEmpty() && mine.none { m -> theirs.any { artistLoose(m, it) } }

        if (titleExact && artistExact) {
            when {
                wanted == null -> return Verdict(Tier.STRICT, sim, gap, "title+artist exact, our length unknown")
                got == null -> return Verdict(Tier.STRICT_NO_DURATION, sim, null, "title+artist exact, source gave no length")
                gap!! <= STRICT_SECONDS -> return Verdict(Tier.STRICT, sim, gap, "title+artist exact, $gapText")
            }
        }
        if (withinFallback && sim >= FALLBACK_TITLE && !artistDisagrees) {
            return Verdict(Tier.FALLBACK, sim, gap, "title ${(sim * 100).toInt()}%, artist ${if (artistExact) "same" else if (theirs.isEmpty()) "unknown" else "close"}, $gapText")
        }
        val why =
            buildString {
                append(if (titleExact) "title exact" else "title ${(sim * 100).toInt()}% (\"$a\" vs \"$b\")")
                append(if (artistExact) ", artist same" else if (artistDisagrees) ", artist differs" else ", artist not exact")
                append(", ").append(gapText)
            }
        return Verdict(Tier.REJECT, sim, gap, why)
    }

    /**
     * The fallback to use among candidates that passed no strict check: the most similar title,
     * then the closest length (to the second), then the earliest source in the user's order.
     * [order] is the candidate's position in the user's list.
     */
    fun <T> bestFallback(
        candidates: List<T>,
        verdict: (T) -> Verdict,
        order: (T) -> Int,
    ): T? =
        candidates
            .filter { verdict(it).tier == Tier.FALLBACK }
            .sortedWith(
                compareByDescending<T> { (verdict(it).titleSimilarity * 20).toInt() }
                    .thenBy { (verdict(it).durationGap ?: 1e9).toLong() }
                    .thenBy { order(it) },
            ).firstOrNull()

    /** "00:03:34.650", "3:34.65", "214.65", "214650ms" -> seconds. */
    fun parseDuration(text: String?): Double? {
        val s = text?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (s.endsWith("ms")) return s.dropLast(2).toDoubleOrNull()?.div(1000.0)
        if (s.endsWith("s") && ':' !in s) return s.dropLast(1).toDoubleOrNull()
        val parts = s.split(':')
        var total = 0.0
        for (p in parts) {
            val v = p.toDoubleOrNull() ?: return null
            total = total * 60 + v
        }
        return total.takeIf { it > 0 }
    }
}

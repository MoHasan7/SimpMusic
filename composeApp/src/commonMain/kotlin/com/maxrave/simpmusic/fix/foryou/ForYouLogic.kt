/*
 * SimpMusic Fix - a personal build of SimpMusic (GPL-3.0).
 *
 * The "For you" hub's pure part (no app classes, so CI checks it: fix/ci/ForYouLogicCheck.kt):
 * listening time per genre and per artist from local history, genres shared by recently played
 * songs, and de-duplication of candidates across sections and sources. Nothing here leaves the device.
 */

package com.maxrave.simpmusic.fix.foryou

/** One song of local history with the time spent on it (seconds) in the period looked at. */
data class Listen(
    val videoId: String,
    val title: String,
    val artists: List<String>,
    val genres: List<String>,
    val seconds: Long,
)

enum class ForYouSource { YOUTUBE, SPOTIFY, CHARTS }

/** A suggested song, with the source it came from. */
data class Candidate(
    val videoId: String,
    val title: String,
    val artists: List<String>,
    val durationSeconds: Int,
    val thumbnail: String?,
    val source: ForYouSource,
)

object ForYouLogic {
    data class Taste(
        /** Genre label -> seconds, most first. A song's time counts once for each of its genres. */
        val genres: List<Pair<String, Long>>,
        /** Artist name -> seconds, most first. A song's time counts in full for each credited artist. */
        val artists: List<Pair<String, Long>>,
        val totalSeconds: Long,
    )

    fun taste(listens: List<Listen>): Taste {
        val g = LinkedHashMap<String, Long>()
        val a = LinkedHashMap<String, Long>()
        var total = 0L
        for (l in listens) {
            if (l.seconds <= 0) continue
            total += l.seconds
            l.genres.map { it.trim() }.filter { it.isNotEmpty() }.distinctBy { it.lowercase() }.forEach { g[it] = (g[it] ?: 0) + l.seconds }
            l.artists.map { it.trim() }.filter { usableArtist(it) }.distinctBy { it.lowercase() }.forEach { a[it] = (a[it] ?: 0) + l.seconds }
        }
        return Taste(
            g.entries.sortedByDescending { it.value }.map { it.key to it.value },
            a.entries.sortedByDescending { it.value }.map { it.key to it.value },
            total,
        )
    }

    private fun usableArtist(s: String) = s.isNotEmpty() && !s.contains("Various Artists", ignoreCase = true)

    data class Shared(
        val genre: String,
        /** Titles of the recent songs that have it, newest first. */
        val songs: List<String>,
        /** videoIds of those songs, newest first. */
        val ids: List<String>,
    )

    /** Genres that at least [min] different recent songs share, the most shared first (ties: newest). */
    fun sharedGenres(
        recentNewestFirst: List<Listen>,
        min: Int = 2,
    ): List<Shared> {
        val byGenre = LinkedHashMap<String, MutableList<Listen>>()
        val seen = HashSet<String>()
        for (l in recentNewestFirst) {
            if (!seen.add(l.videoId)) continue
            for (gName in l.genres.map { it.trim() }.filter { it.isNotEmpty() }.distinctBy { it.lowercase() }) {
                val key = byGenre.keys.firstOrNull { it.equals(gName, ignoreCase = true) } ?: gName
                byGenre.getOrPut(key) { ArrayList() }.add(l)
            }
        }
        return byGenre.entries
            .filter { it.value.size >= min }
            .sortedByDescending { it.value.size }
            .map { (k, v) -> Shared(k, v.map { it.title }, v.map { it.videoId }) }
    }

    private val BRACKETS = Regex("""\s*[(\[][^)\]]*[)\]]""")
    private val FEAT = Regex("""\s+(feat\.?|ft\.?|featuring|with)\s+.*$""", RegexOption.IGNORE_CASE)
    private val NON_WORD = Regex("""[^\p{L}\p{N}]+""")

    /** Same song across sources: title without brackets/feat., plus the first artist, folded. */
    fun songKey(
        title: String,
        artists: List<String>,
    ): String {
        val t = FEAT.replace(BRACKETS.replace(title, ""), "").lowercase().replace(NON_WORD, " ").trim()
        val a = artists.firstOrNull().orEmpty().lowercase().replace(NON_WORD, " ").trim()
        return "$t|$a"
    }

    /**
     * Each song only once across [sections] (earlier sections keep it), none of [exclude] (ids the user
     * plays a lot already, and the one playing), at most [perSection] each. Keeps section order.
     */
    fun dedupe(
        sections: List<List<Candidate>>,
        exclude: Set<String>,
        perSection: Int = 20,
    ): List<List<Candidate>> {
        val ids = HashSet(exclude)
        val keys = HashSet<String>()
        return sections.map { list ->
            val out = ArrayList<Candidate>()
            for (c in list) {
                if (out.size >= perSection) break
                if (c.videoId.isBlank()) continue
                val k = songKey(c.title, c.artists)
                if (c.videoId in ids || k in keys) continue
                ids += c.videoId
                keys += k
                out += c
            }
            out
        }
    }

    /** Songs found by more than one source rank first inside a section (stable otherwise). */
    fun boostAgreement(
        list: List<Candidate>,
        others: List<List<Candidate>>,
    ): List<Candidate> {
        val elsewhere = others.flatten().map { songKey(it.title, it.artists) }.toHashSet()
        return list.withIndex().sortedWith(compareBy({ if (songKey(it.value.title, it.value.artists) in elsewhere) 0 else 1 }, { it.index })).map { it.value }
    }
}

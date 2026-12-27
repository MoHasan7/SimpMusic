/*
 * SimpMusic Fix - a personal build of SimpMusic (GPL-3.0).
 *
 * Word-timed lyric lines come in several shapes depending on the source: enhanced LRC
 * ("<02:53.94>así"), inline LRC stamps ("[02:53.94]así"), TTML spans
 * (<span begin="2:53.940" end="2:54.300">así</span>), and text before the first stamp ("ser <02:53.94>así").
 * [parseTimedLine] turns any of them into plain text plus per-word times, so no view ever shows a
 * tag, and [normalizeTimedLine] rewrites a line into the one form SimpMusic's own word-synced views
 * read ("<mm:ss.xx> word <mm:ss.xx> word").
 */

package com.maxrave.simpmusic.fix.lyrics

class TimedWord(
    val text: String,
    val start: Long,
    val end: Long,
)

class TimedLine(
    /** The line as plain text, with every tag removed. */
    val text: String,
    /** Per-word times, or null when the line carries no word timing. */
    val words: List<TimedWord>?,
)

private val STAMP = Regex("""[<\[](\d{1,3}):(\d{1,2})(?:[.:](\d{1,3}))?[>\]]""")
private val SPAN = Regex("""<span\b[^>]*?\bbegin\s*=\s*"([^"]+)"[^>]*>(.*?)</span>""", RegexOption.IGNORE_CASE)
private val ANY_TAG = Regex("""<[^<>]{1,200}>""")
private val SPACES = Regex("""\s+""")

/** True when [words] has any timing or markup tag in it. */
fun hasLyricTags(words: String): Boolean = STAMP.containsMatchIn(words) || SPAN.containsMatchIn(words) || ANY_TAG.containsMatchIn(words)

private fun stampMs(
    min: String,
    sec: String,
    frac: String?,
): Long {
    val f = frac.orEmpty()
    val fracMs =
        when (f.length) {
            0 -> 0L
            1 -> f.toLong() * 100
            2 -> f.toLong() * 10
            else -> f.take(3).toLong()
        }
    return (min.toLongOrNull() ?: 0L) * 60_000L + (sec.toLongOrNull() ?: 0L) * 1000L + fracMs
}

/** TTML clock values: "2:53.940", "00:02:53.940", "173.94s", "173940ms". */
private fun ttmlMs(v: String): Long? {
    val s = v.trim()
    return when {
        s.endsWith("ms") -> s.dropLast(2).toDoubleOrNull()?.toLong()
        s.endsWith("s") -> s.dropLast(1).toDoubleOrNull()?.let { (it * 1000).toLong() }
        else -> {
            val parts = s.split(':')
            when (parts.size) {
                1 -> parts[0].toDoubleOrNull()?.let { (it * 1000).toLong() }
                2 -> {
                    val m = parts[0].toLongOrNull() ?: return null
                    val sec = parts[1].toDoubleOrNull() ?: return null
                    m * 60_000 + (sec * 1000).toLong()
                }
                else -> {
                    val h = parts[0].toLongOrNull() ?: return null
                    val m = parts[1].toLongOrNull() ?: return null
                    val sec = parts[2].toDoubleOrNull() ?: return null
                    h * 3_600_000 + m * 60_000 + (sec * 1000).toLong()
                }
            }
        }
    }
}

private fun clean(s: String): String = s.replace(ANY_TAG, "").replace(SPACES, " ").trim()

fun parseTimedLine(
    raw: String,
    lineStart: Long,
    lineEnd: Long,
): TimedLine {
    val pieces = ArrayList<Pair<Long, String>>()
    val spans = SPAN.findAll(raw).toList()
    if (spans.isNotEmpty()) {
        val lead = clean(raw.substring(0, spans.first().range.first))
        if (lead.isNotEmpty()) pieces += lineStart to lead
        spans.forEachIndexed { i, m ->
            val t = ttmlMs(m.groupValues[1]) ?: lineStart
            // Spaces between spans belong to the word before them.
            val gapEnd = spans.getOrNull(i + 1)?.range?.first ?: raw.length
            val text = clean(m.groupValues[2])
            val trailing = raw.substring(m.range.last + 1, gapEnd)
            if (text.isNotEmpty()) pieces += t to (text + if (trailing.isNotEmpty() && trailing.isBlank()) " " else "")
        }
    } else {
        val stamps = STAMP.findAll(raw).toList()
        if (stamps.isEmpty()) return TimedLine(clean(raw), null)
        val lead = clean(raw.substring(0, stamps.first().range.first))
        if (lead.isNotEmpty()) pieces += lineStart to lead
        stamps.forEachIndexed { i, m ->
            val (mi, se, fr) = m.destructured
            val t = stampMs(mi, se, fr.ifEmpty { null })
            val to = stamps.getOrNull(i + 1)?.range?.first ?: raw.length
            val text = clean(raw.substring(m.range.last + 1, to))
            if (text.isNotEmpty()) pieces += t to text
        }
    }
    if (pieces.isEmpty()) return TimedLine(clean(raw), null)
    // A stamp at the very start equal to the line's own start is just the line stamp: still words.
    val words =
        pieces.mapIndexed { i, (t, w) ->
            val next = pieces.getOrNull(i + 1)?.first ?: lineEnd
            TimedWord(w.trim(), t, maxOf(next, t + 1))
        }.filter { it.text.isNotEmpty() }
    val text = clean(pieces.joinToString(" ") { it.second })
    return TimedLine(text, words.takeIf { it.size > 1 || pieces.size > 1 })
}

private fun two(n: Long) = n.toString().padStart(2, '0')

private fun fmt(ms: Long): String {
    val m = ms / 60_000
    val s = (ms / 1000) % 60
    val cs = (ms % 1000) / 10
    return "${two(m)}:${two(s)}.${two(cs)}"
}

/**
 * [raw] in the form SimpMusic's word-synced views parse, or null when the line has no tags.
 * Lines with tags but no word timing come back as plain text.
 */
fun normalizeTimedLine(
    raw: String,
    lineStart: Long,
    lineEnd: Long,
): String? {
    if (!hasLyricTags(raw)) return null
    val parsed = parseTimedLine(raw, lineStart, lineEnd)
    val words = parsed.words ?: return parsed.text
    return words.joinToString(" ") { "<${fmt(it.start)}> ${it.text}" }
}

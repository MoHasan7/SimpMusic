/*
 * SimpMusic Fix - a personal build of SimpMusic (GPL-3.0).
 *
 * The lyrics sources this build adds to SimpMusic's own list (Settings › Lyrics sources):
 *  - LyricsPlus (KPoe v2), word-synced, aggregating Apple Music, Musixmatch word, the LyricsPlus
 *    community, Spotify, QQ Music and Deezer, from several servers with failover. Request and parsing ported from Square by Lelonio
 *    (https://github.com/Lelonio/Square, GPL-3.0, backend/lyrics/LyricsPlus.kt).
 *  - lossless.wtf's TTML archive (lyrics-api.binimum.org), word-synced where it has a track. Ported
 *    from Square (backend/lyrics/Lossless.kt); the TTML reading here is SimpMusic Fix's own.
 *  - lyrics.ovh, plain text (Square, backend/lyrics/LyricsOvh.kt).
 * Answers are kept in memory for the run of the app; SimpMusic stores the chosen lyrics per song.
 * The log (Fix/Lyrics) records which source answered and how many lines, never the words.
 */

package com.maxrave.simpmusic.fix.lyrics

import com.maxrave.domain.data.model.lyrics.LyricsSource
import com.maxrave.domain.data.model.metadata.Line
import com.maxrave.domain.data.model.metadata.Lyrics
import com.maxrave.domain.data.model.metadata.LyricsTrackInfo
import com.maxrave.domain.utils.FixLyricsHook
import com.maxrave.ktorext.getEngine
import com.maxrave.logger.Logger
import com.maxrave.domain.manager.DataStoreManager
import io.ktor.client.HttpClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.encodeURLPathPart
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlin.math.abs
import kotlin.time.TimeSource

const val LYRICS_TAG = "Fix/Lyrics"

object FixLyricsSources {
    /**
     * LyricsPlus (KPoe) servers, asked in this order; one that answers 5xx or cannot be reached is
     * skipped for [HOST_DOWN_MS]. prjktla.my.id answered Cloudflare 530 (error 1033, tunnel down) in
     * Dec 2026; binimum.org answered. The others are community mirrors that come and go.
     */
    private val LYRICS_PLUS_HOSTS =
        listOf(
            "https://lyricsplus.binimum.org",
            "https://lyricsplus.prjktla.my.id",
            "https://lyricsplus.prjktla.workers.dev",
            "https://lyricsplus.atomix.one",
        )
    private const val HOST_DOWN_MS = 30 * 60_000L
    private val hostDownUntil = HashMap<String, Long>()
    private var lastGoodHost: String? = null
    private const val LYRICS_PLUS_SOURCES = "apple,lyricsplus,musixmatch-word,musixmatch,spotify,qq,deezer"
    private const val LOSSLESS_SEARCH = "https://lyrics-api.binimum.org/"
    private const val LOSSLESS_PLAYER = "https://lossless.wtf"
    private const val LYRICS_OVH = "https://api.lyrics.ovh/v1"
    private const val BROWSER_UA =
        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/139.0.0.0 Mobile Safari/537.36"
    private const val TIMEOUT_MS = 14_000L
    private const val LYRICS_PLUS_HOST_TIMEOUT_MS = 6_000L

    private val client by lazy { HttpClient(getEngine()) }
    private val json = Json { ignoreUnknownKeys = true }
    private val cache = LinkedHashMap<String, Lyrics?>()
    private val cacheLock = kotlinx.coroutines.sync.Mutex()

    fun install() {
        FixLyricsHook.provider = { source, title, artist, duration -> fetch(source, title, artist, duration) }
        migrateOrderOnce()
    }

    private const val ORDER_MIGRATION_KEY = "fix_lyrics_order_version"

    /**
     * Once: NetEase (word timing from its yrc) and KuGou (krc) go right after the word-synced
     * sources (LyricsPlus / lossless.wtf) and before LRCLIB, and are switched on, so a song that
     * LRCLIB has only as plain text still gets timed lyrics. The user's own order is kept otherwise.
     */
    private fun migrateOrderOnce() {
        CoroutineScope(SupervisorJob() + Dispatchers.Default).launch {
            runCatching {
                val ds = org.koin.mp.KoinPlatform.getKoin().get<DataStoreManager>()
                if (ds.getString(ORDER_MIGRATION_KEY).first() == "2") return@runCatching
                val list = ds.lyricsSources.first()
                val moved = listOf(LyricsSource.NETEASE, LyricsSource.KUGOU)
                val rest = list.filter { it.source !in moved }
                val rows = moved.mapNotNull { m -> list.firstOrNull { it.source == m } }.map { it.copy(enabled = true) }
                val lrclib = rest.indexOfFirst { it.source == LyricsSource.LRCLIB }.let { if (it < 0) rest.size else it }
                val lossless = rest.indexOfFirst { it.source == LyricsSource.LOSSLESS }
                val at = if (lossless >= lrclib) lossless + 1 else lrclib
                val out = rest.take(at) + rows + rest.drop(at)
                ds.setLyricsSources(out)
                ds.putString(ORDER_MIGRATION_KEY, "2")
                Logger.i(LYRICS_TAG, "lyrics sources reordered once: ${out.joinToString { "${it.source.id}${if (it.enabled) "" else "(off)"}" }}")
            }.onFailure { Logger.w(LYRICS_TAG, "could not reorder the lyrics sources: ${it.message}") }
        }
    }

    suspend fun fetch(
        source: LyricsSource,
        title: String,
        artist: String,
        durationSeconds: Int?,
    ): Lyrics? {
        val key = "${source.id}|${title.lowercase()}|${artist.lowercase()}|${durationSeconds ?: 0}"
        cacheLock.lock()
        try {
            if (cache.containsKey(key)) return cache[key]
        } finally {
            cacheLock.unlock()
        }
        val answer =
            withTimeoutOrNull(TIMEOUT_MS) {
                runCatching {
                    when (source) {
                        LyricsSource.LYRICS_PLUS -> lyricsPlus(title, artist, durationSeconds)
                        LyricsSource.LOSSLESS -> lossless(title, artist, durationSeconds)
                        LyricsSource.LYRICS_OVH -> lyricsOvh(title, artist)
                        else -> null
                    }
                }.onFailure { Logger.w(LYRICS_TAG, "${source.id} failed for \"$title\" - $artist: ${it::class.simpleName}: ${it.message}") }
                    .getOrNull()
            }?.let(LyricsPromoFilter::clean)
                ?.takeIf { !it.lines.isNullOrEmpty() }
        Logger.i(
            LYRICS_TAG,
            "${source.id} for \"$title\" - $artist (${durationSeconds ?: "?"}s): " + (answer?.let { "${it.lines?.size} lines, ${it.syncType}" } ?: "nothing"),
        )
        cacheLock.lock()
        try {
            if (cache.size > 200) cache.remove(cache.keys.first())
            cache[key] = answer
        } finally {
            cacheLock.unlock()
        }
        return answer
    }

    // ---- helpers ----------------------------------------------------------------

    /** "Song (Official Video) [Remastered]" -> "Song". */
    private fun cleanTitle(title: String): String =
        title
            .replace(Regex("\\s*[(\\[][^)\\]]*(official|video|audio|lyrics?|visuali[sz]er|remaster|mv|m/v|hd|4k)[^)\\]]*[)\\]]", RegexOption.IGNORE_CASE), "")
            .replace(Regex("\\s+-\\s+Topic$"), "")
            .trim()

    private fun primaryArtist(artist: String): String =
        artist.split(Regex("\\s*(,|&| feat\\.? | ft\\.? | x )\\s*", RegexOption.IGNORE_CASE)).firstOrNull()?.trim().orEmpty()

    private fun lrcTime(ms: Long): String {
        val m = ms / 60_000
        val s = (ms % 60_000) / 1000
        val cs = (ms % 1000) / 10
        return "${m.toString().padStart(2, '0')}:${s.toString().padStart(2, '0')}.${cs.toString().padStart(2, '0')}"
    }

    /** SimpMusic's word-timed line: "<mm:ss.xx>word <mm:ss.xx>word". */
    private fun richWords(words: List<Pair<Long, String>>): String =
        words
            .filter { it.second.isNotBlank() }
            .joinToString(" ") { (start, word) -> "<${lrcTime(start)}>${word.trim()}" }

    private fun JsonElement?.obj(): JsonObject? = this as? JsonObject

    private fun JsonObject.str(key: String): String? = (this[key] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull

    private fun JsonObject.long(key: String): Long? = (this[key] as? kotlinx.serialization.json.JsonPrimitive)?.longOrNull

    private fun JsonObject.double(key: String): Double? =
        (this[key] as? kotlinx.serialization.json.JsonPrimitive)?.let { it.doubleOrNull ?: it.contentOrNull?.toDoubleOrNull() }

    // ---- LyricsPlus ---------------------------------------------------------------

    private val clock = TimeSource.Monotonic.markNow()

    private fun nowMs(): Long = clock.elapsedNow().inWholeMilliseconds

    /**
     * The first LyricsPlus server that answers: the last one that worked first, then the rest in
     * order, skipping any marked down. 200 = the body; 404 = this song is not there (a real answer,
     * no other server asked); 5xx or no connection = server marked down for 30 minutes, next one.
     */
    private suspend fun lyricsPlusGet(
        title: String,
        artist: String,
        durationSeconds: Int?,
    ): String? {
        val now = nowMs()
        val order = (listOfNotNull(lastGoodHost) + LYRICS_PLUS_HOSTS).distinct()
        val up = order.filter { (hostDownUntil[it] ?: 0L) <= now }
        if (up.isEmpty()) {
            Logger.i(LYRICS_TAG, "lyrics_plus: every server is marked down, skipped")
            return null
        }
        for (host in up) {
            val name = host.removePrefix("https://")
            val answer =
                runCatching {
                    withTimeoutOrNull(LYRICS_PLUS_HOST_TIMEOUT_MS) {
                        client.get("$host/v2/lyrics/get") {
                            parameter("title", title)
                            parameter("artist", artist)
                            if (durationSeconds != null && durationSeconds > 0) parameter("duration", durationSeconds)
                            parameter("source", LYRICS_PLUS_SOURCES)
                            header(HttpHeaders.UserAgent, "Lyricify-Android/2.0 (Android; Cloud-Music-Sync)")
                            header("X-Client-Package", "Lyricify-Android")
                            header(HttpHeaders.Accept, "application/json")
                        }.let { it.status.value to it.bodyAsText() }
                    }
                }
            // The whole lookup timing out (or the song changing) is not this server's fault.
            answer.exceptionOrNull()?.let { if (it is kotlinx.coroutines.CancellationException) throw it }
            val (code, text) = answer.getOrNull() ?: (-1 to "")
            when {
                code == 200 -> {
                    lastGoodHost = host
                    return text
                }
                code == 404 || code == 400 -> {
                    lastGoodHost = host
                    Logger.i(LYRICS_TAG, "lyrics_plus ($name): not found")
                    return null
                }
                else -> {
                    hostDownUntil[host] = nowMs() + HOST_DOWN_MS
                    if (lastGoodHost == host) lastGoodHost = null
                    val why =
                        answer.exceptionOrNull()?.let { "${it::class.simpleName}" }
                            ?: if (code == -1) "timed out" else "HTTP $code"
                    Logger.i(LYRICS_TAG, "lyrics_plus ($name) answered $why: marked down for ${HOST_DOWN_MS / 60_000} min, trying the next server")
                }
            }
        }
        return null
    }

    private suspend fun lyricsPlus(
        title: String,
        artist: String,
        durationSeconds: Int?,
    ): Lyrics? {
        val t = cleanTitle(title)
        if (t.isBlank()) return null
        val body = lyricsPlusGet(t, primaryArtist(artist), durationSeconds) ?: return null
        val root = json.parseToJsonElement(body).jsonObject
        val raw = (root["lyrics"] as? JsonArray).orEmpty().mapNotNull { it.obj() }
        if (raw.isEmpty()) return null
        val matched = lyricsPlusTrack(root)
        Logger.i(LYRICS_TAG, "lyrics_plus answered with \"${matched?.title}\" - ${matched?.artist} (${matched?.durationSeconds ?: "?"} s)")
        val type = root.str("type").orEmpty()
        val wordType = type.equals("Word", true) || type.equals("Syllable", true)
        val lines = ArrayList<Line>()
        var anyWords = false
        for (line in raw) {
            val start = line.long("time") ?: 0L
            val dur = line.long("duration") ?: 0L
            val end = if (dur > 0) start + dur else start + 3_000
            val syllabus = (line["syllabus"] as? JsonArray).orEmpty().mapNotNull { it.obj() }
            // Background vocals are left out of the main line, as Apple Music shows them apart.
            val lead = syllabus.filter { it["isBackground"]?.jsonPrimitive?.contentOrNull != "true" }
            if (wordType && lead.isNotEmpty()) {
                // Syllables of one word come without a space between them: join them back.
                val words = ArrayList<Pair<Long, StringBuilder>>()
                var joinNext = false
                for (s in lead) {
                    val text = s.str("text") ?: continue
                    val sStart = s.long("time") ?: start
                    if (joinNext && words.isNotEmpty() && text.isNotEmpty() && !text.first().isWhitespace()) {
                        words.last().second.append(text.trim())
                    } else if (text.isNotBlank()) {
                        words.add(sStart to StringBuilder(text.trim()))
                    }
                    joinNext = text.isNotEmpty() && !text.last().isWhitespace()
                }
                if (words.isNotEmpty()) {
                    anyWords = true
                    lines += Line(endTimeMs = end.toString(), startTimeMs = start.toString(), syllables = emptyList(), words = richWords(words.map { it.first to it.second.toString() }))
                    continue
                }
            }
            val text = line.str("text")?.trim().orEmpty()
            if (text.isNotEmpty()) {
                lines += Line(endTimeMs = end.toString(), startTimeMs = start.toString(), syllables = emptyList(), words = text)
            }
        }
        if (lines.isEmpty()) return null
        val synced = raw.any { (it.long("time") ?: 0L) > 0L }
        // A mix of word-timed and plain lines: keep every line word-timed (one word for a plain line).
        val fixed =
            if (anyWords) {
                lines.map { l ->
                    if (l.words.startsWith("<")) l else l.copy(words = richWords(listOf((l.startTimeMs.toLongOrNull() ?: 0L) to l.words)))
                }
            } else {
                lines
            }
        return Lyrics(
            lines = fixed,
            syncType = if (anyWords) "RICH_SYNCED" else if (synced) "LINE_SYNCED" else "UNSYNCED",
            matchedTrack = matched,
        )
    }

    /**
     * The song LyricsPlus picked, as it names it. It searches by itself and answers with its best guess:
     * "Qué es" (Laura Pausini) came back as "Que historia es?" (251.9 s, via lrc.red), so the app checks
     * this against the song being played (LyricsMatch). processingTime.selectedSongMetadata has the
     * song's length; metadata.totalDuration is where the lyrics end, not the song's length, so it is not used.
     */
    private fun lyricsPlusTrack(root: JsonObject): LyricsTrackInfo? {
        val meta = root["metadata"].obj()
        val selected = root["processingTime"].obj()?.get("selectedSongMetadata").obj()
        val title = selected?.str("title") ?: meta?.str("title")
        val artist = selected?.str("artist") ?: meta?.str("artist")
        val length =
            selected?.double("duration")
                ?: meta?.double("durationMs")?.div(1000.0)
                ?: meta?.double("duration")
        if (title == null && artist == null && length == null) return null
        return LyricsTrackInfo(title = title, artist = artist, durationSeconds = length?.takeIf { it > 0 })
    }

    // ---- lossless.wtf (TTML) ------------------------------------------------------------

    private suspend fun losslessGet(url: String): String? {
        val response =
            client.get(url) {
                header(HttpHeaders.Accept, "application/ttml+xml, application/xml, application/json")
                header(HttpHeaders.UserAgent, BROWSER_UA)
                header(HttpHeaders.Referrer, "$LOSSLESS_PLAYER/")
                header(HttpHeaders.Origin, LOSSLESS_PLAYER)
            }
        return if (response.status.value == 200) response.bodyAsText().takeIf { it.isNotBlank() } else null
    }

    private suspend fun lossless(
        title: String,
        artist: String,
        durationSeconds: Int?,
    ): Lyrics? {
        val t = cleanTitle(title)
        if (t.isBlank()) return null
        val url =
            buildString {
                append(LOSSLESS_SEARCH)
                append("?track=").append(t.encodeURLPathPart())
                append("&artist=").append(primaryArtist(artist).encodeURLPathPart())
                if (durationSeconds != null && durationSeconds > 0) append("&duration=").append(durationSeconds)
            }
        val body = losslessGet(url) ?: return null
        val results =
            (json.parseToJsonElement(body).jsonObject["results"] as? JsonArray)
                .orEmpty()
                .mapNotNull { it.obj() }
                .filter { it.str("lyricsUrl")?.startsWith("http") == true }
        fun name(r: JsonObject) = r.str("track_name") ?: r.str("trackName") ?: r.str("title") ?: r.str("name")
        fun who(r: JsonObject) = r.str("artist_name") ?: r.str("artistName") ?: r.str("artist")
        // The song itself first (LyricsMatch tier), then word timing, then the closest length.
        val pick =
            results.minByOrNull { r ->
                val tier = LyricsMatch.judge(title, listOf(artist), durationSeconds, name(r), who(r), r.double("duration")).tier.ordinal
                val byWord = if (r.str("timing_type") == "word") 0 else 1
                val drift = if (durationSeconds != null && durationSeconds > 0) abs((r.double("duration") ?: 0.0) - durationSeconds).toLong() else 0L
                tier * 100_000_000L + byWord * 1_000_000L + drift
            } ?: return null
        val ttml = losslessGet(pick.str("lyricsUrl")!!) ?: return null
        return Ttml.parse(ttml)?.copy(
            matchedTrack = LyricsTrackInfo(title = name(pick), artist = who(pick), durationSeconds = pick.double("duration")?.takeIf { it > 0 }),
        )
    }

    // ---- lyrics.ovh -------------------------------------------------------------------------

    private suspend fun lyricsOvh(
        title: String,
        artist: String,
    ): Lyrics? {
        val t = cleanTitle(title)
        val a = primaryArtist(artist)
        if (t.isBlank() || a.isBlank()) return null
        val response = client.get("$LYRICS_OVH/${a.encodeURLPathPart()}/${t.encodeURLPathPart()}")
        if (response.status.value != 200) return null
        val text =
            json
                .parseToJsonElement(response.bodyAsText())
                .jsonObject
                .str("lyrics")
                ?.takeIf { it.isNotBlank() } ?: return null
        val lines =
            text
                .replace("\r\n", "\n")
                .split('\n')
                .map { it.trim() }
                .dropWhile { it.isEmpty() || it.startsWith("Paroles de la chanson", true) }
                .map { Line(endTimeMs = "0", startTimeMs = "0", syllables = emptyList(), words = it) }
        if (lines.count { it.words.isNotEmpty() } < 2) return null
        // lyrics.ovh looks up exactly /artist/title and gives no length: the song is the one asked for.
        return Lyrics(lines = lines, syncType = "UNSYNCED", matchedTrack = LyricsTrackInfo(title = t, artist = a))
    }

    /** A small reader for the TTML Apple Music ships: <p begin end> lines of <span begin end> words. */
    internal object Ttml {
        private val P = Regex("<p\\b([^>]*)>(.*?)</p>", setOf(RegexOption.DOT_MATCHES_ALL))
        private val SPAN = Regex("<span\\b([^>]*)>(.*?)</span>(\\s?)", setOf(RegexOption.DOT_MATCHES_ALL))
        private val ATTR_BEGIN = Regex("\\bbegin=\"([^\"]+)\"")
        private val ATTR_END = Regex("\\bend=\"([^\"]+)\"")
        private val TAG = Regex("<[^>]+>")
        private val BG_SPAN = Regex("<span\\b[^>]*ttm:role=\"x-bg\"[^>]*>.*?</span>\\s*</span>|<span\\b[^>]*ttm:role=\"x-(bg|translation|roman)\"[^>]*>.*?</span>", setOf(RegexOption.DOT_MATCHES_ALL))

        private fun unescape(s: String) =
            s.replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'").replace("&#39;", "'")

        /** "1:02.345", "62.345", "00:01:02.345", "62345ms" -> ms. */
        fun time(t: String): Long? {
            val s = t.trim()
            if (s.endsWith("ms")) return s.dropLast(2).toDoubleOrNull()?.toLong()
            if (s.endsWith("s") && ':' !in s) return s.dropLast(1).toDoubleOrNull()?.times(1000)?.toLong()
            val parts = s.split(':')
            return when (parts.size) {
                1 -> parts[0].toDoubleOrNull()?.times(1000)?.toLong()
                2 -> {
                    val m = parts[0].toLongOrNull() ?: return null
                    val sec = parts[1].toDoubleOrNull() ?: return null
                    (m * 60_000 + sec * 1000).toLong()
                }
                3 -> {
                    val h = parts[0].toLongOrNull() ?: return null
                    val m = parts[1].toLongOrNull() ?: return null
                    val sec = parts[2].toDoubleOrNull() ?: return null
                    (h * 3_600_000 + m * 60_000 + sec * 1000).toLong()
                }
                else -> null
            }
        }

        fun parse(doc: String): Lyrics? {
            val lines = ArrayList<Line>()
            var anyWords = false
            for (p in P.findAll(doc)) {
                val attrs = p.groupValues[1]
                val start = ATTR_BEGIN.find(attrs)?.groupValues?.get(1)?.let(::time) ?: continue
                val end = ATTR_END.find(attrs)?.groupValues?.get(1)?.let(::time) ?: (start + 3_000)
                val inner = p.groupValues[2].replace(BG_SPAN, "")
                val spans =
                    SPAN.findAll(inner).mapNotNull { m ->
                        val b = ATTR_BEGIN.find(m.groupValues[1])?.groupValues?.get(1)?.let(::time) ?: return@mapNotNull null
                        val text = unescape(TAG.replace(m.groupValues[2], ""))
                        Triple(b, text, m.groupValues[3].isNotEmpty())
                    }.toList()
                if (spans.isNotEmpty()) {
                    val words = ArrayList<Pair<Long, StringBuilder>>()
                    var join = false
                    for ((b, text, spaceAfter) in spans) {
                        if (text.isBlank()) {
                            join = false
                            continue
                        }
                        if (join && words.isNotEmpty()) words.last().second.append(text.trim()) else words.add(b to StringBuilder(text.trim()))
                        join = !spaceAfter && !text.last().isWhitespace()
                    }
                    if (words.isNotEmpty()) {
                        anyWords = true
                        lines += Line(endTimeMs = end.toString(), startTimeMs = start.toString(), syllables = emptyList(), words = richWords(words.map { it.first to it.second.toString() }))
                        continue
                    }
                }
                val text = unescape(TAG.replace(inner, "")).trim()
                if (text.isNotEmpty()) lines += Line(endTimeMs = end.toString(), startTimeMs = start.toString(), syllables = emptyList(), words = text)
            }
            if (lines.isEmpty()) return null
            val fixed =
                if (anyWords) {
                    lines.map { l -> if (l.words.startsWith("<")) l else l.copy(words = richWords(listOf((l.startTimeMs.toLongOrNull() ?: 0L) to l.words))) }
                } else {
                    lines
                }
            return Lyrics(lines = fixed, syncType = if (anyWords) "RICH_SYNCED" else "LINE_SYNCED")
        }
    }
}

/**
 * Lines that are an upsell rather than lyrics ("Try Premium …", "… days for free", "Try it now"),
 * dropped from every source's answer. The log names the provider, never the line.
 */
object LyricsPromoFilter {
    private val PROMO =
        listOf(
            Regex("\\btry\\s+premium\\b", RegexOption.IGNORE_CASE),
            Regex("\\bpremium\\b.*\\b(free|trial|days?)\\b", RegexOption.IGNORE_CASE),
            Regex("\\b\\d+\\s+days?\\s+(for\\s+)?free\\b", RegexOption.IGNORE_CASE),
            Regex("^\\s*try\\s+it\\s+(now|free)\\s*$", RegexOption.IGNORE_CASE),
            Regex("\\b(get|upgrade\\s+to)\\s+spotify\\s+premium\\b", RegexOption.IGNORE_CASE),
            Regex("\\blyrics\\s+(are\\s+)?(only\\s+)?(available\\s+)?(on|with)\\s+premium\\b", RegexOption.IGNORE_CASE),
        )

    private fun isPromo(text: String): Boolean {
        val plain = text.replace(Regex("<\\d{2}:\\d{2}\\.\\d{2,3}>"), "")
        return PROMO.any { it.containsMatchIn(plain) }
    }

    fun clean(
        lyrics: Lyrics,
        provider: String = "a Fix source",
    ): Lyrics {
        val lines = lyrics.lines ?: return lyrics
        val kept = lines.filterNot { isPromo(it.words) }
        if (kept.size != lines.size) {
            Logger.w(LYRICS_TAG, "dropped ${lines.size - kept.size} promo line(s) from $provider")
        }
        return if (kept.size == lines.size) lyrics else lyrics.copy(lines = kept)
    }
}

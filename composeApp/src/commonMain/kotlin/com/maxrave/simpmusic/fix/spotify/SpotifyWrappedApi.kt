/*
 * SimpMusic Fix - a personal build of SimpMusic (GPL-3.0).
 *
 * Spotify's own Wrapped, read the way Spotify's app reads it. The request and the protobuf reader
 * are ported from Square by Lelonio (https://github.com/Lelonio/Square, GPL-3.0,
 * app/.../data/SpotifyWrapped.kt), rewritten for Kotlin Multiplatform and ktor. Each story also
 * carries Spotify's Rive background (with the pictures it asks for by name) and the stretch of
 * music Spotify plays under it, as Square reads them.
 */

package com.maxrave.simpmusic.fix.spotify

import com.maxrave.ktorext.getEngine
import com.maxrave.logger.Logger
import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsBytes
import io.ktor.http.HttpHeaders

object SpotifyWrappedApi {
    const val TAG = "Fix/Wrapped"
    private const val FEED_URL = "https://spclient.wg.spotify.com/watch-feed-view/v1/feed"
    private const val USER_AGENT = "Spotify/9.0.34.593 iOS/18.4 (iPhone15,3)"

    /** One story, as SimpMusic Fix shows it. */
    data class Story(
        val id: String,
        val title: String,
        val accent: Long?,
        val blocks: List<Block>,
        val song: Song?,
        val ground: Long? = null,
        /** Spotify's animated background for it, when it has one. */
        val background: Animation? = null,
        /** What plays under it: the song's 30 s preview, or a sound of the Wrapped's own. */
        val audio: String? = null,
    )

    /** A Rive file and the pictures it asks for by name (grain, map, avatars). */
    data class Animation(
        val url: String,
        val images: Map<String, String>,
    )

    sealed interface Block {
        /** [style] is Spotify's: 1 the largest, 9 the smallest; [weight] its font weight. */
        data class Line(
            val text: String,
            val style: Int,
            val color: Long?,
            val weight: Int = 400,
            val centered: Boolean = true,
            val box: Pill? = null,
            /** The variable font's width axis: 100 normal, 150 wide. */
            val width: Int = 100,
        ) : Block

        data class Row(
            val rank: String,
            val name: String,
            val detail: String?,
            val box: Pill? = null,
        ) : Block

        data class Count(
            val value: Long,
        ) : Block

        data class Covers(
            val urls: List<String>,
        ) : Block
    }

    data class Pill(
        val color: Long,
        val radius: Int,
        val horizontal: Int,
        val vertical: Int,
    )

    data class Song(
        val uri: String,
        val name: String,
        val artist: String,
        val cover: String?,
    )

    /** What one call to the feed answered: [status] and the raw [body]. */
    class FeedAnswer(
        val status: Int,
        val body: ByteArray,
    )

    private val client by lazy { HttpClient(getEngine()) }

    /** POSTs the Wrapped feed request. Throws only on a network failure. */
    suspend fun fetch(
        webToken: String,
        clientToken: String,
        languageTag: String,
    ): FeedAnswer {
        val response =
            client.post(FEED_URL) {
                header(HttpHeaders.Authorization, "Bearer $webToken")
                header("Client-Token", clientToken)
                header(HttpHeaders.ContentType, "application/protobuf")
                header(HttpHeaders.Accept, "application/protobuf")
                header(HttpHeaders.AcceptLanguage, languageTag)
                header(HttpHeaders.UserAgent, USER_AGENT)
                setBody(request())
            }
        return FeedAnswer(response.status.value, response.bodyAsBytes())
    }

    /** A short, secret-free description of a body for the log: its size and first bytes. */
    fun describeBody(bytes: ByteArray): String {
        val head = bytes.take(48)
        val printable =
            head
                .map { b -> val c = (b.toInt() and 0xff).toChar(); if (c in ' '..'~') c else '.' }
                .joinToString("")
        val hex = head.take(16).joinToString(" ") { b -> (b.toInt() and 0xff).toString(16).padStart(2, '0') }
        return "${bytes.size} bytes, first bytes: [$hex] \"$printable\""
    }

    /**
     * The request Spotify's app sends for the start of its Wrapped: the feed's id ("wrapped"), the
     * story to open at ("itemId" = "intro-1") and an empty page token. Without the page the feed
     * answers 400.
     */
    private fun request(): ByteArray {
        val out = Bytes()

        fun field(
            number: Int,
            bytes: ByteArray,
        ) {
            out.varint(number shl 3 or 2)
            out.varint(bytes.size)
            out.write(bytes)
        }

        fun entry(
            key: String,
            value: String,
        ): ByteArray {
            val inner = Bytes()
            for ((n, text) in listOf(1 to key, 2 to value)) {
                val bytes = text.encodeToByteArray()
                inner.varint(n shl 3 or 2)
                inner.varint(bytes.size)
                inner.write(bytes)
            }
            return inner.toByteArray()
        }
        field(1, "wrapped".encodeToByteArray())
        field(99, entry("itemId", "intro-1"))
        field(101, ByteArray(0))
        return out.toByteArray()
    }

    private class Bytes {
        private var data = ByteArray(64)
        private var size = 0

        fun write(b: Int) {
            if (size == data.size) data = data.copyOf(data.size * 2)
            data[size++] = b.toByte()
        }

        fun write(bytes: ByteArray) = bytes.forEach { write(it.toInt()) }

        fun varint(value: Int) {
            var v = value
            while (v >= 0x80) {
                write((v and 0x7f) or 0x80)
                v = v ushr 7
            }
            write(v)
        }

        fun toByteArray(): ByteArray = data.copyOf(size)
    }

    // ---- reading the answer -------------------------------------------------

    private class Field(
        val number: Int,
        val varint: Long,
        val bytes: ByteArray?,
    )

    private class Malformed : Exception()

    /** The message's fields, or null when [bytes] is not one. */
    private fun fields(bytes: ByteArray): List<Field>? {
        val out = ArrayList<Field>()
        var i = 0

        fun varint(): Long {
            var result = 0L
            var shift = 0
            while (true) {
                if (i >= bytes.size || shift > 63) throw Malformed()
                val b = bytes[i++].toInt() and 0xff
                result = result or ((b and 0x7f).toLong() shl shift)
                if (b < 0x80) return result
                shift += 7
            }
        }
        return try {
            while (i < bytes.size) {
                val key = varint()
                val number = (key ushr 3).toInt()
                if (number <= 0) return null
                when ((key and 7).toInt()) {
                    0 -> {
                        out += Field(number, varint(), null)
                    }

                    1 -> {
                        i += 8
                        if (i > bytes.size) return null
                    }

                    5 -> {
                        i += 4
                        if (i > bytes.size) return null
                    }

                    2 -> {
                        val length = varint().toInt()
                        if (length < 0 || i + length > bytes.size) return null
                        out += Field(number, 0, bytes.copyOfRange(i, i + length))
                        i += length
                    }

                    else -> {
                        return null
                    }
                }
            }
            out
        } catch (_: Malformed) {
            null
        }
    }

    private fun text(bytes: ByteArray?): String? {
        if (bytes == null) return null
        val decoded = runCatching { bytes.decodeToString(throwOnInvalidSequence = true) }.getOrNull() ?: return null
        return decoded.takeIf { s -> s.all { !it.isISOControl() || it == '\n' } }
    }

    private fun color(hex: String?): Long? {
        if (hex == null || !hex.startsWith('#')) return null
        val digits = hex.drop(1)
        val value = digits.toLongOrNull(16) ?: return null
        return when (digits.length) {
            6 -> 0xFF000000L or value
            8 -> value
            else -> null
        }
    }

    private data class Run(
        val text: String,
        val style: Int,
        val color: Long?,
        val weight: Int,
        val centered: Boolean = true,
        val box: Pill? = null,
        val width: Int = 100,
    )

    private fun run(message: List<Field>): Run? {
        val string = text(message.firstOrNull { it.number == 1 }?.bytes) ?: return null
        val style = message.firstOrNull { it.number == 9 && it.bytes == null } ?: return null
        val hex = text(message.firstOrNull { it.number == 2 }?.bytes)
        val font = message.firstOrNull { it.number == 5 }?.bytes?.let(::fields).orEmpty()
        val weight = font.firstOrNull { it.number == 4 && it.bytes == null }?.varint?.toInt() ?: 400
        val width = font.firstOrNull { it.number == 5 && it.bytes == null }?.varint?.toInt() ?: 100
        return Run(string, style.varint.toInt(), color(hex), weight, width = width)
    }

    private fun pill(message: List<Field>): Pill? {
        val fill = color(text(message.firstOrNull { it.number == 1 }?.bytes)) ?: return null

        fun n(number: Int) = message.firstOrNull { it.number == number && it.bytes == null }?.varint?.toInt() ?: 0
        return Pill(fill, n(3), n(4), n(5))
    }

    /** Parts of a scene that are a game in Spotify's app, or its "couldn't load" text (from Square). */
    private val SKIPPED: Set<String> = setOf("30/1", "14/3/6", "33/10", "33/11", "33/12", "21/3", "29/3")

    /** Scenes that are only a game, told again plainly in the next one (from Square). */
    private val SKIPPED_SCENES = setOf(16, 2)

    /** Counts of what [parse] saw, for the log. */
    data class ParseStats(
        val items: Int,
        val layouts: Int,
        val stories: Int,
    )

    fun parse(bytes: ByteArray): Pair<List<Story>, ParseStats> {
        val stories = ArrayList<Story>()
        var items = 0
        var layouts = 0
        for (item in fields(bytes).orEmpty()) {
            if (item.number != 2) continue
            items++
            val wrapper = fields(item.bytes ?: continue) ?: continue
            val type = text(wrapper.firstOrNull { it.number == 1 }?.bytes)
            if (type != "type.googleapis.com/spotify.wrapped.v1.WrappedLayout") continue
            layouts++
            val layout = fields(wrapper.firstOrNull { it.number == 2 }?.bytes ?: continue) ?: continue
            runCatching { story(layout) }
                .onFailure { Logger.w(TAG, "story skipped: ${it::class.simpleName}") }
                .getOrNull()
                ?.let { stories += it }
        }
        return stories to ParseStats(items, layouts, stories.size)
    }

    private fun story(layout: List<Field>): Story? {
        val id = text(layout.firstOrNull { it.number == 1 }?.bytes) ?: return null
        val scene = layout.firstOrNull { it.number == 6 }?.bytes?.let(::fields) ?: return null
        val title = text(scene.firstOrNull { it.number == 3 }?.bytes).orEmpty()
        val background = color(text(scene.firstOrNull { it.number == 4 }?.bytes))
        val body = scene.firstOrNull { it.number == 2026 }?.bytes?.let(::fields) ?: return null
        val kind = body.firstOrNull()?.takeIf { it.bytes != null } ?: return null
        if (kind.number in SKIPPED_SCENES) return null

        val runs = ArrayList<Run>()
        val covers = LinkedHashSet<String>()
        var count: Long? = null
        val content = fields(kind.bytes!!) ?: return null
        if (kind.number == 21) count = content.firstOrNull { it.number == 1 && it.bytes == null }?.varint
        for (field in content) walk(field, "${kind.number}", runs, covers, 0)

        val seen = HashSet<String>()
        val lines =
            runs.filter { run ->
                val c = run.color
                run.style != 0 &&
                    c != 0xFFFFFFFFL &&
                    c != background &&
                    c != 0xFF1F1F1FL &&
                    c != 0xFF121212L &&
                    !(run.style <= 3 && run.text.trim().length <= 2) &&
                    run.text.isNotBlank() &&
                    seen.add(run.text)
            }
        if (lines.isEmpty() && count == null) return null

        val blocks = ArrayList<Block>()
        count?.let { blocks += Block.Count(it) }
        var place = 1
        var i = 0
        while (i < lines.size) {
            val run = lines[i]
            val next = lines.getOrNull(i + 1)
            if (rankOf(run.text) != null && next != null && rankOf(next.text) != null) {
                i++
                continue
            }
            if (run.text.trim() == place.toString() && next != null && rankOf(next.text) == null) {
                val after = lines.getOrNull(i + 2)
                val detail =
                    after?.takeIf {
                        it.style >= next.style && rankOf(it.text) == null && it.text.length < 60
                    }
                blocks += Block.Row(place.toString(), next.text, detail?.text, next.box)
                place++
                i += if (detail != null) 3 else 2
                continue
            }
            blocks += Block.Line(run.text, run.style, run.color, run.weight, run.centered, run.box, run.width)
            i++
        }
        if (covers.size in 1..6) blocks += Block.Covers(covers.toList())

        return Story(
            id = id,
            title = title,
            accent = lines.firstNotNullOfOrNull { it.color },
            blocks = blocks,
            song = song(layout),
            ground = background,
            background = runCatching { animation(kind.bytes!!) }.getOrNull(),
            audio =
                layout
                    .firstOrNull { it.number == 7 }
                    ?.bytes
                    ?.let(::fields)
                    ?.firstOrNull { it.number == 1 }
                    ?.bytes
                    ?.let(::text)
                    ?.takeIf { it.startsWith("https://") },
        )
    }

    /**
     * The scene's background animation (from Square): the first Rive file under it named a
     * background, or failing that the first at all. An animation is a message with the file's URL
     * in field 1 and its pictures in field 3, each a name in 1 and, in 2, a message with the URL in 7.
     */
    private fun animation(scene: ByteArray): Animation? {
        val found = ArrayList<Animation>()

        fun look(
            bytes: ByteArray,
            depth: Int,
        ) {
            if (depth > 12) return
            val message = fields(bytes) ?: return
            val url = text(message.firstOrNull { it.number == 1 }?.bytes)
            if (url != null && url.startsWith("https://") && url.endsWith(".riv")) {
                val images =
                    message
                        .filter { it.number == 3 }
                        .mapNotNull { entry ->
                            val pair = entry.bytes?.let(::fields) ?: return@mapNotNull null
                            val name = text(pair.firstOrNull { it.number == 1 }?.bytes) ?: return@mapNotNull null
                            val holder = pair.firstOrNull { it.number == 2 }?.bytes?.let(::fields)
                            val image =
                                text(holder?.firstOrNull { it.number == 7 }?.bytes)
                                    ?.takeIf { it.startsWith("https://") } ?: return@mapNotNull null
                            name to image
                        }.toMap()
                found += Animation(url, images)
                return
            }
            for (field in message) {
                val child = field.bytes ?: continue
                if (text(child)?.startsWith("http") == true) continue
                look(child, depth + 1)
            }
        }
        look(scene, 0)
        return found.firstOrNull { "background" in it.url } ?: found.firstOrNull()
    }

    private val RANK = Regex("^(?:#|[nN]\\.\\s?)?(\\d{1,2})$")

    private fun rankOf(text: String): Int? = RANK.find(text.trim())?.groupValues?.get(1)?.toIntOrNull()

    private fun walk(
        field: Field,
        parent: String,
        runs: MutableList<Run>,
        covers: MutableSet<String>,
        depth: Int,
    ) {
        if (depth > 40) return
        val path = "$parent/${field.number}"
        if (path in SKIPPED) return
        val bytes = field.bytes ?: return
        text(bytes)?.let { string ->
            if (string.startsWith("https://i.scdn.co/image/")) {
                covers += string
                return
            }
            if (fields(bytes) == null || string.length > 3 && string.contains(' ')) return
        }
        val message = fields(bytes) ?: return
        if (message.isEmpty()) return
        val template = message.firstOrNull { it.number == 1 }?.bytes?.let(::fields)?.let(::run)
        if (template != null && template.text.contains("$1")) {
            var sentence = template.text
            message
                .filter { it.number == 2 }
                .mapNotNull { it.bytes?.let(::fields)?.let(::run) }
                .forEachIndexed { n, part -> sentence = sentence.replace("$${n + 1}", part.text) }
            val align = message.firstOrNull { it.number == 3 && it.bytes == null }?.varint
            runs += template.copy(text = sentence, centered = align == null || align == 3L)
            return
        }
        if (template != null) {
            val align = message.firstOrNull { it.number == 4 && it.bytes == null }?.varint
            val box = message.firstOrNull { it.number == 7 }?.bytes?.let(::fields)?.let(::pill)
            runs += template.copy(centered = align != 1L, box = box)
            return
        }
        run(message)?.let {
            runs += it
            return
        }
        for (child in message) walk(child, path, runs, covers, depth + 1)
    }

    private fun song(layout: List<Field>): Song? {
        val playback = layout.firstOrNull { it.number == 7 }?.bytes?.let(::fields) ?: return null
        val track = playback.firstOrNull { it.number == 7 }?.bytes?.let(::fields) ?: return null
        val uri = text(track.firstOrNull { it.number == 3 }?.bytes) ?: return null
        if (!uri.startsWith("spotify:track:")) return null
        return Song(
            uri = uri,
            name = text(track.firstOrNull { it.number == 1 }?.bytes).orEmpty(),
            artist = text(track.firstOrNull { it.number == 2 }?.bytes).orEmpty(),
            cover = text(track.firstOrNull { it.number == 4 }?.bytes),
        )
    }
}

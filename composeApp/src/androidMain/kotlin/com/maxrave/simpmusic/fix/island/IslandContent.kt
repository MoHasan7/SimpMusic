/*
 * SimpMusic Fix - a personal build of SimpMusic (GPL-3.0).
 *
 * The island's look: an opaque, pure-black pill (OLED black, nothing shows through) with only a
 * hairline edge in the album's colour. Compact: crisp round cover and bright equaliser bars, and
 * the current lyric line (word sweep, fade between lines) widening the pill when there is one. A
 * tap morphs it into a card with a blurred cover wash, a glowing seek bar and controls. It scales
 * and fades in from the camera hole and back into it. Drag the pill to move it; the card has like,
 * previous / play / next and Open app.
 */

package com.maxrave.simpmusic.fix.island

import android.graphics.RectF
import android.os.Build
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.MarqueeSpacing
import androidx.compose.animation.Crossfade
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import com.maxrave.domain.mediaservice.handler.MediaPlayerHandler
import com.maxrave.domain.mediaservice.handler.PlayerEvent
import com.maxrave.domain.utils.toListName
import com.maxrave.logger.Logger
import com.maxrave.simpmusic.fix.recognize.toQuery
import com.maxrave.simpmusic.fix.lyrics.TimedWord
import com.maxrave.simpmusic.fix.lyrics.parseTimedLine
import com.maxrave.simpmusic.ui.component.rememberNowPlayingGlowTint
import com.maxrave.simpmusic.ui.icon.Pause
import com.maxrave.simpmusic.ui.icon.PlayArrow
import com.maxrave.simpmusic.ui.icon.SimpIcons
import com.maxrave.simpmusic.ui.icon.SkipNext
import com.maxrave.simpmusic.ui.icon.SkipPrevious
import com.maxrave.simpmusic.viewModel.SharedViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.koin.mp.KoinPlatform.getKoin
import kotlin.math.roundToInt
import androidx.compose.animation.core.LinearEasing
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.style.ResolvedTextDirection
import androidx.compose.ui.unit.Constraints
import com.maxrave.simpmusic.ui.icon.Favorite
import com.maxrave.simpmusic.ui.icon.FavoriteBorder
import com.maxrave.simpmusic.ui.icon.OpenInNew
import com.maxrave.simpmusic.ui.icon.Close
import com.maxrave.simpmusic.ui.icon.MusicNote
import com.maxrave.simpmusic.ui.icon.KeyboardArrowDown
import com.maxrave.simpmusic.ui.icon.Settings
import kotlin.math.max

private val FALLBACK_TINT = Color(0xFF8AB4F8)
private val CALIBRATION_RED = Color(0xFFFF3B30)
private val LIKED_RED = Color(0xFFFF4D6D)
private val LYRIC_STYLE = TextStyle(fontSize = 13.5.sp, fontWeight = FontWeight.Medium)

private fun clock(ms: Long): String {
    val total = (ms / 1000).coerceAtLeast(0)
    return "${total / 60}:${(total % 60).toString().padStart(2, '0')}"
}

/** The album colour, bright enough to glow on black. */
private fun luminous(c: Color): Color {
    val lifted = if (c.luminance() < 0.35f) lerp(c, Color.White, 0.45f) else c
    return lerp(lifted, Color.White, 0.12f)
}

/** The lyric line under the playhead: plain text and, when the source has it, word times. */
private class LyricNow(
    val key: String,
    val text: String,
    val start: Long,
    val end: Long,
    val words: List<TimedWord>?,
)

/** How much of [lyric] has been sung at [position], 0..1, word by word when it can. */
private fun sweep(
    lyric: LyricNow,
    position: Long,
): Float {
    val words = lyric.words
    if (words.isNullOrEmpty()) {
        return ((position - lyric.start).toFloat() / (lyric.end - lyric.start).coerceAtLeast(1L)).coerceIn(0f, 1f)
    }
    val total = words.sumOf { it.text.length + 1 }.coerceAtLeast(1)
    var done = 0f
    for (w in words) {
        val len = w.text.length + 1
        when {
            position >= w.end -> done += len
            position > w.start -> {
                done += len * ((position - w.start).toFloat() / (w.end - w.start).coerceAtLeast(1L))
                break
            }
            else -> break
        }
    }
    return (done / total).coerceIn(0f, 1f)
}

private fun RectF.toKey() = "${left.roundToInt()},${top.roundToInt()},${right.roundToInt()},${bottom.roundToInt()}"

/** How the pill shows its line of text. */
private enum class TextMode {
    /** The whole line fits: shown as it is, with the word sweep. */
    FIT,

    /** Two-line lyrics on and the line fits in two lines: the pill grows taller. */
    TWO_LINES,

    /** Word-timed line too wide: a window that scrolls with the word being sung. */
    WINDOW,

    /** Line-timed line too wide: pieces that fit, one after another across the line's time. */
    CHUNKS,

    /** No synced lyrics (only plain text): title — artist. */
    INFO,
}

private class Chunk(
    val text: String,
    val start: Long,
    val end: Long,
)

private class PillText(
    val key: String,
    val mode: TextMode,
    /** The width (px) the pill keeps for the text. */
    val width: Float,
    /** The text's height (px) when it is taller than one line, else 0. */
    val height: Float,
    val text: String,
    val single: TextLayoutResult? = null,
    val wordStarts: IntArray? = null,
    val lines: Pair<String, String>? = null,
    val chunks: List<Chunk>? = null,
)

private fun layoutPillText(
    measurer: TextMeasurer,
    lyric: LyricNow?,
    info: String?,
    maxW: Float,
    minW: Float,
    twoLine: Boolean,
): PillText? {
    val text = lyric?.text ?: info ?: return null
    val single = measurer.measure(text, LYRIC_STYLE, maxLines = 1, softWrap = false)
    // 2 dp of slack (minW is 40 dp): rounding between this measure and the Text's own never makes
    // a line that fits start scrolling.
    val w = single.size.width.toFloat() + minW / 20f
    if (lyric == null) return PillText("info:$text", TextMode.INFO, w.coerceIn(minW, maxW), 0f, text)
    if (w <= maxW) return PillText(lyric.key, TextMode.FIT, w.coerceAtLeast(minW), 0f, text)
    if (twoLine) {
        val two =
            measurer.measure(
                text,
                LYRIC_STYLE,
                maxLines = 2,
                softWrap = true,
                constraints = Constraints(maxWidth = maxW.toInt().coerceAtLeast(1)),
            )
        if (!two.hasVisualOverflow && two.lineCount == 2) {
            val l1 = text.substring(0, two.getLineEnd(0, visibleEnd = true)).trim()
            val l2 = text.substring(two.getLineStart(1)).trim()
            val lw = max(two.getLineRight(0) - two.getLineLeft(0), two.getLineRight(1) - two.getLineLeft(1))
            return PillText(lyric.key, TextMode.TWO_LINES, lw.coerceAtLeast(minW), two.size.height.toFloat(), text, lines = l1 to l2)
        }
    }
    val words = lyric.words
    val rtl = single.getParagraphDirection(0) == ResolvedTextDirection.Rtl
    if (!rtl && words != null && words.size > 1) {
        var cursor = 0
        val starts =
            IntArray(words.size) { i ->
                val at = text.indexOf(words[i].text, cursor).let { if (it < 0) cursor else it }
                cursor = (at + words[i].text.length).coerceAtMost(text.length)
                at
            }
        return PillText(lyric.key, TextMode.WINDOW, maxW, 0f, text, single = single, wordStarts = starts)
    }
    // Pieces that fit, each shown for a share of the line's time in proportion to its letters.
    val pieces = ArrayList<String>()
    var cur = ""
    for (t in text.split(' ').filter { it.isNotEmpty() }) {
        val cand = if (cur.isEmpty()) t else "$cur $t"
        if (cur.isNotEmpty() && measurer.measure(cand, LYRIC_STYLE, maxLines = 1, softWrap = false).size.width > maxW) {
            pieces += cur
            cur = t
        } else {
            cur = cand
        }
    }
    if (cur.isNotEmpty()) pieces += cur
    if (pieces.isEmpty()) return PillText(lyric.key, TextMode.FIT, maxW, 0f, text)
    val total = pieces.sumOf { it.length }.coerceAtLeast(1)
    val dur = (lyric.end - lyric.start).coerceAtLeast(1L)
    var t0 = lyric.start
    val chunks =
        pieces.mapIndexed { i, c ->
            val s = t0
            t0 += dur * c.length / total
            Chunk(c, s, if (i == pieces.lastIndex) lyric.end else t0)
        }
    val widest =
        pieces.maxOf { measurer.measure(it, LYRIC_STYLE, maxLines = 1, softWrap = false).size.width.toFloat() }
    return PillText(lyric.key, TextMode.CHUNKS, widest.coerceIn(minW, maxW), 0f, text, chunks = chunks)
}

/** Where the singing is, in px along the line, from the word times. */
private fun sungX(
    layout: TextLayoutResult,
    lyric: LyricNow,
    starts: IntArray,
    position: Long,
): Float {
    val words = lyric.words ?: return 0f
    val len = lyric.text.length

    fun xAt(o: Int) = layout.getHorizontalPosition(o.coerceIn(0, len), usePrimaryDirection = true)
    if (words.isEmpty() || position <= words.first().start) return 0f
    for (i in words.indices) {
        val w = words[i]
        if (position < w.end) {
            val s = starts[i]
            val e = s + w.text.length
            val frac = ((position - w.start).toFloat() / (w.end - w.start).coerceAtLeast(1L)).coerceIn(0f, 1f)
            return xAt(s) + (xAt(e) - xAt(s)) * frac
        }
    }
    return layout.size.width.toFloat()
}

@Composable
internal fun IslandContent(
    handler: MediaPlayerHandler,
    geometry: IslandGeometry,
    /** The window's real top-left on screen (px), read back from the window after each layout/draw. */
    origin: () -> IntOffset,
    /** The window's top-left as asked (px): the first fallback when [origin] puts the island outside. */
    askedOrigin: () -> IntOffset = origin,
    /** Self-check line after each layout, and whether the island was inside the window. */
    onDrawCheck: (String, Boolean) -> Unit = { _, _ -> },
    expanded: Boolean,
    hidden: Boolean,
    leaving: Boolean,
    ready: Boolean,
    dragging: Boolean,
    lyricsOn: Boolean,
    twoLine: Boolean,
    calibrating: Boolean,
    scope: CoroutineScope,
    cover: (RectF) -> Unit,
    /** True right after a drop: the pill lands where it was dropped (or snapped) without a spring. */
    justDropped: () -> Boolean = { false },
    onTap: () -> Unit,
    onCollapse: () -> Unit,
    onOpenApp: () -> Unit,
    onOpenSettings: () -> Unit = {},
    onHide: () -> Unit = {},
) {
    val now by handler.nowPlayingState.collectAsState()
    val control by handler.controlState.collectAsState()
    var position by remember { mutableLongStateOf(runCatching { handler.getProgress() }.getOrDefault(0L)) }
    LaunchedEffect(Unit) {
        while (true) {
            position = runCatching { handler.getProgress() }.getOrDefault(position)
            delay(if (lyricsOn) 120 else 500)
        }
    }
    val song = now.songEntity
    val track = now.track
    val title = song?.title ?: track?.title ?: ""
    val artist = (song?.artistName ?: track?.artists?.toListName()).orEmpty().joinToString(", ")
    val coverUrl = song?.thumbnails ?: track?.thumbnails?.lastOrNull()?.url
    val durationMs = ((track?.durationSeconds ?: song?.durationSeconds ?: 0) * 1000L)
    val videoId = song?.videoId ?: track?.videoId

    // SimpMusic Fix: on a live stream, the song identified in it (title, artist, its own lyrics).
    val streams by com.maxrave.simpmusic.fix.recognize.StreamRecognition.states.collectAsState()
    val liveIds by com.maxrave.domain.data.player.LiveStreamRegistry.liveVideoIds.collectAsState()
    val isLiveNow = videoId != null && videoId in liveIds
    val stream = videoId?.let { streams[it] }
    val streamTrack = stream?.current?.takeIf { isLiveNow }
    var streamPos by remember { mutableStateOf<Long?>(null) }
    LaunchedEffect(videoId, streamTrack?.key) {
        if (streamTrack == null) {
            streamPos = null
            return@LaunchedEffect
        }
        while (true) {
            streamPos = com.maxrave.simpmusic.fix.recognize.StreamRecognition.positionMs(videoId)
            delay(if (lyricsOn) 120 else 500)
        }
    }
    var flashNow by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(stream?.flashUntilMs) {
        val until = stream?.flashUntilMs ?: 0L
        flashNow = System.currentTimeMillis()
        if (until > flashNow) {
            delay(until - flashNow)
            flashNow = System.currentTimeMillis()
        }
    }
    val shownTitle = streamTrack?.title ?: title
    val shownArtist = streamTrack?.let { "${it.artist} · ${com.maxrave.simpmusic.fix.recognize.FixText.inStream}" } ?: artist

    val rawTint = rememberNowPlayingGlowTint(coverUrl)
    val tint by animateColorAsState(luminous(rawTint ?: FALLBACK_TINT), tween(600), label = "islandTint")

    // The synced line under the playhead. The lyrics are the ones the app fetches for every song as
    // it starts (the lyrics screen need not be open); their tags are parsed, never shown.
    val shared = remember { runCatching { getKoin().get<SharedViewModel>() }.getOrNull() }
    val screen = shared?.nowPlayingScreenData?.collectAsState()?.value
    val data = screen?.lyricsData?.takeIf { it.videoId == videoId }
    val unsynced = data != null && (data.lyrics.syncType == "UNSYNCED" || data.lyrics.syncType.isNullOrEmpty())
    val lines = data?.lyrics?.lines?.takeIf { !unsynced }
    val streamLine = if (streamTrack != null) com.maxrave.simpmusic.fix.recognize.StreamRecognition.lineAt(streamTrack, streamPos) else null
    val lyric: LyricNow? =
        if (streamTrack != null) {
            // The identified song's synced line at the stream's position (Shazam's offset).
            if (!lyricsOn || streamLine == null || streamLine.transcribed) {
                null
            } else {
                val parsed = parseTimedLine(streamLine.raw, streamLine.startMs, streamLine.endMs)
                LyricNow("s${streamTrack.key}:${streamLine.index}:${streamLine.startMs}", parsed.text, streamLine.startMs, streamLine.endMs, parsed.words)
            }
        } else if (!lyricsOn || lines.isNullOrEmpty()) {
            null
        } else {
            val i = lines.indexOfLast { (it.startTimeMs.toLongOrNull() ?: Long.MAX_VALUE) <= position }
            lines.getOrNull(i)?.let { l ->
                val start = l.startTimeMs.toLongOrNull() ?: 0L
                val nextStart = lines.getOrNull(i + 1)?.startTimeMs?.toLongOrNull()
                val end = l.endTimeMs.toLongOrNull()?.takeIf { it > start } ?: nextStart ?: (start + 4_000)
                val parsed = parseTimedLine(l.words, start, end)
                val lastWordEnd = parsed.words?.lastOrNull()?.end ?: end
                // An instrumental stretch: the line is over and the next one is a while off.
                val over = position > maxOf(end, lastWordEnd) + 400 && (nextStart == null || nextStart - position > 2_500)
                if (parsed.text.isBlank() || over || parsed.text.all { !it.isLetterOrDigit() }) {
                    null
                } else {
                    LyricNow("$i:$start", parsed.text, start, maxOf(end, lastWordEnd), parsed.words)
                }
            }
        }
    // Only plain lyrics: the pill says what is playing instead of nothing.
    val streamInfo: String? =
        if (!lyricsOn || stream == null) {
            null
        } else {
            val st = stream
            val asking =
                st.askedByUser && st.status != com.maxrave.simpmusic.fix.recognize.StreamStatus.IDLE
            when {
                st.ended != null && !isLiveNow -> com.maxrave.simpmusic.fix.recognize.StreamRecognition.liveCaption(videoId, false, System.currentTimeMillis())
                !isLiveNow -> null
                asking -> com.maxrave.simpmusic.fix.recognize.FixText.identifying
                st.flash != null && st.flashUntilMs > flashNow -> st.flash
                streamLine != null && streamLine.transcribed -> "≈ ${streamLine.text}"
                streamTrack != null && lyric == null -> "${streamTrack.title} — ${streamTrack.artist}"
                else -> null
            }
        }
    val info =
        if (streamInfo != null) {
            streamInfo
        } else if (streamTrack == null && lyricsOn && unsynced && title.isNotBlank()) {
            if (artist.isNotBlank()) "$title — $artist" else title
        } else {
            null
        }

    // Why no lyrics, once per song, in the App log (Settings › Developer option › App log).
    LaunchedEffect(videoId, lyricsOn) {
        if (videoId == null) return@LaunchedEffect
        if (!lyricsOn) {
            Logger.i(ISLAND_TAG, "lyrics: the Live lyrics in island switch is off")
            return@LaunchedEffect
        }
        delay(10_000)
        val s = shared?.nowPlayingScreenData?.value
        val d = s?.lyricsData?.takeIf { it.videoId == videoId }
        Logger.i(
            ISLAND_TAG,
            when {
                shared == null -> "lyrics: the app's player screen state is not available"
                d != null && (d.lyrics.syncType == "UNSYNCED" || d.lyrics.syncType.isNullOrEmpty()) ->
                    "lyrics: only unsynced lyrics found for $videoId, showing title - artist"
                d != null -> "lyrics: ${d.lyrics.lines?.size ?: 0} ${d.lyrics.syncType} lines for $videoId"
                s?.lyricsNotFound == true -> "lyrics: no source had lyrics for $videoId"
                else -> "lyrics: not fetched yet for $videoId (still searching the sources)"
            },
        )
    }

    // How the line fits the pill.
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val minTextW = with(density) { 40.dp.toPx() }
    val pillText =
        remember(lyric?.key, lyric?.text, info, geometry.maxTextW, twoLine) {
            layoutPillText(measurer, lyric, info, geometry.maxTextW, minTextW, twoLine)
        }

    // The shape it is heading for, in screen px.
    val target: RectF =
        when {
            calibrating -> geometry.resting()
            expanded -> geometry.expanded()
            pillText != null -> geometry.compact(pillText.width, pillText.height)
            else -> geometry.compact(0f)
        }
    val targetKey = target.toKey()

    // One spring each for the edges. They start at the first shape, so the island never slides in
    // from somewhere else: it only scales and fades out of the camera hole.
    val left = remember { Animatable(target.left) }
    val top = remember { Animatable(target.top) }
    val right = remember { Animatable(target.right) }
    val bottom = remember { Animatable(target.bottom) }
    LaunchedEffect(targetKey) {
        IslandLog.verbose("target", "shape -> $targetKey (expanded=$expanded, text=${pillText?.mode}, calibrating=$calibrating, dragging=$dragging)")
        if (dragging || (!expanded && justDropped())) {
            // Follows the finger exactly; after a drop it stays exactly where it was put.
            cover(target)
            left.snapTo(target.left)
            top.snapTo(target.top)
            right.snapTo(target.right)
            bottom.snapTo(target.bottom)
            return@LaunchedEffect
        }
        // First cover both shapes, then animate inside that window, then shrink it to the result.
        cover(
            RectF(
                minOf(left.value, target.left),
                minOf(top.value, target.top),
                maxOf(right.value, target.right),
                maxOf(bottom.value, target.bottom),
            ),
        )
        val spec = spring<Float>(dampingRatio = if (expanded) 0.8f else 0.86f, stiffness = Spring.StiffnessMediumLow)
        val jobs =
            listOf(
                launch { left.animateTo(target.left, spec) },
                launch { top.animateTo(target.top, spec) },
                launch { right.animateTo(target.right, spec) },
                launch { bottom.animateTo(target.bottom, spec) },
            )
        jobs.forEach { it.join() }
        cover(target)
    }

    // In from the camera hole, out into it: only once the window is where it belongs.
    val appear = remember { Animatable(0f) }
    LaunchedEffect(leaving, ready) {
        if (!leaving && !ready) return@LaunchedEffect
        appear.animateTo(
            if (leaving) 0f else 1f,
            if (leaving) tween(DynamicIsland.LEAVE_MS.toInt() - 20) else spring(dampingRatio = 0.8f, stiffness = Spring.StiffnessMediumLow),
        )
    }
    val shown by animateFloatAsState(if (hidden) 0f else 1f, tween(250), label = "islandShown")

    // A ring from the cover each time the song changes.
    val ripple = remember { Animatable(1f) }
    LaunchedEffect(shownTitle) {
        if (shownTitle.isNotEmpty()) {
            ripple.snapTo(0f)
            ripple.animateTo(1f, tween(900))
        }
    }

    val w = right.value - left.value
    val h = bottom.value - top.value
    val compactH = geometry.compact(pillText?.width ?: 0f, pillText?.height ?: 0f).height()
    val cardH = geometry.expanded().height()
    // 0 = compact, 1 = card; read from the height, so it follows the spring.
    val t = ((h - compactH) / (cardH - compactH).coerceAtLeast(1f)).coerceIn(0f, 1f)
    val cornerPx = geometry.corner(compactH) + (geometry.cardCorner - geometry.corner(compactH)) * t
    val holeX = geometry.hole?.takeIf { geometry.aroundHole }?.cx ?: (left.value + w / 2f)
    val holeY = geometry.hole?.takeIf { geometry.aroundHole }?.cy ?: top.value

    with(density) {
        val shape = RoundedCornerShape(cornerPx.coerceAtMost(h / 2f).coerceAtLeast(0f).toDp())
        Box(
            Modifier
                .layout { measurable, constraints ->
                    // Drawn local to the window: shape (screen px) - the window's real origin.
                    // Unbounded, so requiredSize gives exactly the shape's size (never centred in the window).
                    val placeable = measurable.measure(Constraints())
                    val winW = if (constraints.hasBoundedWidth) constraints.maxWidth else placeable.width
                    val winH = if (constraints.hasBoundedHeight) constraints.maxHeight else placeable.height
                    val o = origin()
                    val sw = right.value - left.value
                    val sh = bottom.value - top.value
                    var p = IslandMath.local(left.value, top.value, o.x, o.y)
                    val inside = IslandMath.inside(p[0], p[1], sw, sh, winW, winH)
                    var how = ""
                    if (!inside && !dragging) {
                        val a = askedOrigin()
                        val q = IslandMath.local(left.value, top.value, a.x, a.y)
                        if (IslandMath.inside(q[0], q[1], sw, sh, winW, winH)) {
                            p = q
                            how = " -> fallback: asked origin (${a.x},${a.y}) -> local ${q[0]},${q[1]}"
                        } else {
                            p = IslandMath.clampInside(p[0], p[1], sw, sh, winW, winH)
                            how = " -> fallback: clamped to local ${p[0]},${p[1]}"
                        }
                    }
                    onDrawCheck(
                        "shape on-screen ${left.value.roundToInt()},${top.value.roundToInt()} (${sw.roundToInt()}x${sh.roundToInt()}) vs window origin " +
                            "${o.x},${o.y} (${winW}x$winH) -> local ${(left.value - o.x).roundToInt()},${(top.value - o.y).roundToInt()} (inside=$inside)$how",
                        inside || dragging,
                    )
                    layout(winW, winH) { placeable.place(p[0], p[1]) }
                }
                .requiredSize(w.coerceAtLeast(1f).toDp(), h.coerceAtLeast(1f).toDp())
                .graphicsLayer {
                    alpha = shown * appear.value
                    val s = 0.35f + 0.65f * appear.value
                    scaleX = s
                    scaleY = s
                    // Grows out of the camera hole (or the pill's own top centre).
                    transformOrigin =
                        TransformOrigin(
                            ((holeX - left.value) / w.coerceAtLeast(1f)).coerceIn(0f, 1f),
                            ((holeY - top.value) / h.coerceAtLeast(1f)).coerceIn(0f, 1f),
                        )
                }.clip(shape)
                .background(Color.Black)
                .border(0.6.dp, if (calibrating) CALIBRATION_RED else tint.copy(alpha = 0.55f), shape)
                .pointerInput(Unit) {
                    detectTapGestures(onTap = { onTap() })
                }.pointerInput(expanded) {
                    if (expanded) {
                        var drag = 0f
                        detectVerticalDragGestures(
                            onDragStart = { drag = 0f },
                            onVerticalDrag = { _, dy -> drag += dy },
                            onDragEnd = { if (drag < -40f) onCollapse() },
                        )
                    }
                },
        ) {
            if (calibrating) {
                CalibrationRing(geometry, left.value, top.value)
            } else {
                if (t > 0.02f) {
                    ExpandedCard(
                        width = geometry.expanded().width().toDp().value,
                        height = cardH.toDp().value,
                        alpha = ((t - 0.35f) / 0.65f).coerceIn(0f, 1f),
                        scale = 0.9f + 0.1f * t,
                        title = shownTitle,
                        artist = shownArtist,
                        cover = streamTrack?.cover ?: coverUrl,
                        tint = tint,
                        playing = control.isPlaying,
                        liked = control.isLiked,
                        position = position,
                        durationMs = durationMs,
                        ripple = ripple.value,
                        onLike = {
                            Logger.i(ISLAND_TAG, "like toggled from the island (was ${control.isLiked})")
                            scope.launch { handler.onPlayerEvent(PlayerEvent.ToggleLike) }
                        },
                        onPrevious = { scope.launch { handler.onPlayerEvent(PlayerEvent.Previous) } },
                        onPlayPause = {
                            if (!control.isPlaying) Logger.i("Fix/Player", "play requested by the island card's play button (user tap)")
                            scope.launch { handler.onPlayerEvent(PlayerEvent.PlayPause) }
                        },
                        onNext = { scope.launch { handler.onPlayerEvent(PlayerEvent.Next) } },
                        onOpenApp = onOpenApp,
                        onOpenSettings = onOpenSettings,
                        onHide = onHide,
                        streamSong = streamTrack?.toQuery(),
                        onIdentify =
                            if (isLiveNow && videoId != null) {
                                {
                                    Logger.i(ISLAND_TAG, "identify song asked from the island")
                                    com.maxrave.simpmusic.fix.recognize.StreamRecognition.identify(videoId, manual = true)
                                    onCollapse()
                                }
                            } else {
                                null
                            },
                    )
                }
                if (t < 0.6f) {
                    CompactRow(
                        geometry = geometry,
                        pillHeight = h,
                        aroundHole = geometry.aroundHole && kotlin.math.abs(top.value - geometry.pillTop) < 2f,
                        alpha = (1f - t / 0.4f).coerceIn(0f, 1f),
                        cover = coverUrl,
                        tint = tint,
                        playing = control.isPlaying,
                        pillText = pillText,
                        lyric = lyric,
                        position = if (streamTrack != null) (streamPos ?: 0L) else position,
                        ripple = ripple.value,
                    )
                }
            }
        }
    }
}

/** Calibration: the detected hole as a red ring, drawn where the island thinks the camera is. */
@Composable
private fun CalibrationRing(
    geometry: IslandGeometry,
    pillLeft: Float,
    pillTop: Float,
) {
    val hole = geometry.hole
    Box(
        Modifier
            .fillMaxSize()
            .drawBehind {
                if (hole != null) {
                    drawCircle(
                        CALIBRATION_RED,
                        radius = hole.r,
                        center = Offset(hole.cx - pillLeft, hole.cy - pillTop),
                        style = Stroke(width = 1.5.dp.toPx()),
                    )
                }
            },
    )
}

@Composable
private fun CompactRow(
    geometry: IslandGeometry,
    pillHeight: Float,
    aroundHole: Boolean,
    alpha: Float,
    cover: String?,
    tint: Color,
    playing: Boolean,
    pillText: PillText?,
    lyric: LyricNow?,
    position: Long,
    ripple: Float,
) {
    val density = LocalDensity.current
    val h = with(density) { pillHeight.toDp() }
    val baseH = with(density) { geometry.pillH.toDp() }
    val art = minOf(h, baseH) * 0.72f
    // Around camera, the left cap is the hole: the content starts right of it.
    val startPad = if (aroundHole) baseH + 2.dp else (minOf(h, baseH) - art) / 2
    Row(
        Modifier
            .fillMaxSize()
            .graphicsLayer { this.alpha = alpha }
            .padding(start = startPad, end = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(art), contentAlignment = Alignment.Center) {
            AsyncImage(
                model = cover,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier =
                    Modifier
                        .size(art)
                        .drawBehind { rippleRing(ripple, tint) }
                        .clip(CircleShape),
            )
        }
        Spacer(Modifier.width(8.dp))
        if (pillText != null) {
            // One text slot, as wide as the pill keeps for it: the new line crossfades over the old
            // (lyric line, chunk or the title — artist line), the old one is gone once it has faded,
            // and anything wider than the slot scrolls (marquee) instead of being clipped.
            Box(
                Modifier
                    .weight(1f)
                    .clipToBounds(),
                contentAlignment = Alignment.CenterStart,
            ) {
                Crossfade(
                    targetState = pillText,
                    animationSpec = tween(220),
                    label = "islandLyric",
                ) { pt ->
                    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterStart) {
                        PillTextView(pt, lyric?.takeIf { it.key == pt.key }, position)
                    }
                }
            }
            Spacer(Modifier.width(8.dp))
        } else {
            Spacer(Modifier.weight(1f))
        }
        // The play-state glyph always takes exactly the width the pill's size reserves for it, so the
        // text slot is never squeezed by a few dp (fix-26: the pause icon was 2 dp wider than that,
        // and a title that just fitted started a marquee with a big gap in the middle).
        val glyph = (minOf(h, baseH).value * 0.5f).coerceIn(10f, 16f)
        Box(Modifier.width(with(density) { geometry.eqWidth.toDp() }), contentAlignment = Alignment.Center) {
            if (playing) {
                Equalizer(playing = true, tint = tint, height = glyph)
            } else {
                Icon(SimpIcons.Pause, contentDescription = "Paused", tint = tint, modifier = Modifier.size(minOf(glyph + 2f, 18f).dp))
            }
        }
    }
}

private fun sweptStyle(f: Float): TextStyle =
    LYRIC_STYLE.copy(
        brush =
            Brush.horizontalGradient(
                0f to Color.White,
                f to Color.White,
                (f + 0.06f).coerceAtMost(1f) to Color.White.copy(alpha = 0.5f),
                1f to Color.White.copy(alpha = 0.5f),
            ),
    )

/** The pill's text in the way [pt] says; [lyric] is null for the title — artist line or a line already gone. */
@Composable
private fun PillTextView(
    pt: PillText,
    lyric: LyricNow?,
    position: Long,
) {
    when (pt.mode) {
        TextMode.INFO -> MarqueeLine(pt.text, LYRIC_STYLE.copy(color = Color.White.copy(alpha = 0.85f)))

        TextMode.FIT -> MarqueeLine(pt.text, sweptStyle(if (lyric != null) sweep(lyric, position) else 1f))

        TextMode.TWO_LINES -> {
            val (l1, l2) = pt.lines!!
            val f = if (lyric != null) sweep(lyric, position) else 1f
            val sung = f * (l1.length + l2.length + 1)
            Column {
                Text(l1, maxLines = 1, softWrap = false, style = sweptStyle((sung / l1.length.coerceAtLeast(1)).coerceIn(0f, 1f)))
                Text(l2, maxLines = 1, softWrap = false, style = sweptStyle(((sung - l1.length - 1) / l2.length.coerceAtLeast(1)).coerceIn(0f, 1f)))
            }
        }

        TextMode.CHUNKS -> {
            val chunks = pt.chunks!!
            val i = chunks.indexOfLast { it.start <= position }.coerceAtLeast(0)
            AnimatedContent(
                targetState = i,
                transitionSpec = { fadeIn(tween(200)) togetherWith fadeOut(tween(160)) },
                label = "islandChunk",
            ) { idx ->
                val c = chunks[idx.coerceIn(0, chunks.lastIndex)]
                val f = if (lyric == null) 1f else ((position - c.start).toFloat() / (c.end - c.start).coerceAtLeast(1L)).coerceIn(0f, 1f)
                MarqueeLine(c.text, sweptStyle(f))
            }
        }

        TextMode.WINDOW -> WindowedLine(pt, lyric, position)
    }
}

/**
 * One line that scrolls slowly (marquee) when it is wider than its slot, with soft edges, and sits
 * still when it fits. Never clipped mid-letter at a fixed spot.
 */
@Composable
private fun MarqueeLine(
    text: String,
    style: TextStyle,
) {
    BoxWithConstraints(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterStart) {
        val measurer = rememberTextMeasurer()
        val avail = constraints.maxWidth
        val needed = remember(text, style.fontSize, style.fontWeight) { measurer.measure(text, style, maxLines = 1, softWrap = false).size.width }
        if (needed <= avail + 1) {
            Text(text, maxLines = 1, softWrap = false, style = style)
        } else {
            val fade = 10.dp
            Text(
                text,
                maxLines = 1,
                softWrap = false,
                style = style,
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .graphicsLayer { compositingStrategy = androidx.compose.ui.graphics.CompositingStrategy.Offscreen }
                        .drawWithContent {
                            drawContent()
                            val f = fade.toPx()
                            drawRect(
                                Brush.horizontalGradient(0f to Color.Transparent, f / size.width to Color.Black, startX = 0f, endX = size.width),
                                blendMode = androidx.compose.ui.graphics.BlendMode.DstIn,
                            )
                            drawRect(
                                Brush.horizontalGradient(
                                    (1f - f / size.width) to Color.Black,
                                    1f to Color.Transparent,
                                    startX = 0f,
                                    endX = size.width,
                                ),
                                blendMode = androidx.compose.ui.graphics.BlendMode.DstIn,
                            )
                        }.basicMarquee(
                            iterations = Int.MAX_VALUE,
                            initialDelayMillis = 1_500,
                            repeatDelayMillis = 1_500,
                            spacing = MarqueeSpacing(28.dp),
                            velocity = 26.dp,
                        ),
            )
        }
    }
}

/** A long word-timed line: the text slides along under a fixed window, keeping the sung word in view. */
@Composable
private fun WindowedLine(
    pt: PillText,
    lyric: LyricNow?,
    position: Long,
) {
    val layout = pt.single!!
    val fullW = layout.size.width.toFloat()
    BoxWithConstraints(Modifier.fillMaxWidth().clipToBounds()) {
        val avail = constraints.maxWidth.toFloat()
        val x = if (lyric != null) sungX(layout, lyric, pt.wordStarts!!, position) else fullW
        val maxScroll = max(0f, fullW - avail)
        val target = (x - avail * 0.4f).coerceIn(0f, maxScroll)
        val scroll = remember { Animatable(target) }
        LaunchedEffect(target) { scroll.animateTo(target, tween(320, easing = LinearEasing)) }
        Text(
            pt.text,
            maxLines = 1,
            softWrap = false,
            style = sweptStyle((x / fullW.coerceAtLeast(1f)).coerceIn(0f, 1f)),
            modifier =
                Modifier
                    .wrapContentWidth(Alignment.Start, unbounded = true)
                    .graphicsLayer { translationX = -scroll.value },
        )
        // Soft edges where text is hidden (the pill is pure black, so a black fade works).
        val fade = 12.dp
        if (scroll.value > 1f) {
            Box(
                Modifier
                    .align(Alignment.CenterStart)
                    .width(fade)
                    .height(with(LocalDensity.current) { layout.size.height.toDp() })
                    .background(Brush.horizontalGradient(listOf(Color.Black, Color.Transparent))),
            )
        }
        if (scroll.value < maxScroll - 1f) {
            Box(
                Modifier
                    .align(Alignment.CenterEnd)
                    .width(fade)
                    .height(with(LocalDensity.current) { layout.size.height.toDp() })
                    .background(Brush.horizontalGradient(listOf(Color.Transparent, Color.Black))),
            )
        }
    }
}

/** A thin ring that grows out of the cover and fades. */
private fun androidx.compose.ui.graphics.drawscope.DrawScope.rippleRing(
    ripple: Float,
    tint: Color,
) {
    if (ripple >= 1f) return
    val r = size.minDimension / 2f * (1f + ripple * 1.6f)
    drawCircle(tint.copy(alpha = (1f - ripple) * 0.8f), radius = r, style = Stroke(width = 2.dp.toPx() * (1f - ripple) + 0.5f))
}

@Composable
private fun ExpandedCard(
    width: Float,
    height: Float,
    alpha: Float,
    scale: Float,
    title: String,
    artist: String,
    cover: String?,
    tint: Color,
    playing: Boolean,
    liked: Boolean,
    position: Long,
    durationMs: Long,
    ripple: Float,
    onLike: () -> Unit,
    onPrevious: () -> Unit,
    onPlayPause: () -> Unit,
    onNext: () -> Unit,
    onOpenApp: () -> Unit,
    onOpenSettings: () -> Unit = {},
    onHide: () -> Unit = {},
    /** On a live stream: identify the song playing in it (from the last seconds of its audio). */
    onIdentify: (() -> Unit)? = null,
    /** On a live stream with an identified song: "Like current song" likes its original track, not the stream. */
    streamSong: com.maxrave.simpmusic.fix.recognize.RecognizedQuery? = null,
) {
    // The ••• menu, drawn inside the card (no popup window: the island is an overlay window).
    var menuOpen by remember { mutableStateOf(false) }
    // SimpMusic Fix: the card is composed (invisible) while it fades in/out; its buttons only take a
    // tap once it is fully shown, so a tap on the pill while it opens/closes can't press play.
    val shownFully = alpha >= 0.95f
    fun guarded(
        name: String,
        action: () -> Unit,
    ): () -> Unit =
        {
            if (shownFully) {
                action()
            } else {
                Logger.i(ISLAND_TAG, "card $name ignored: card not fully shown (alpha ${(alpha * 100).toInt()}%)")
            }
        }
    LaunchedEffect(alpha < 0.5f) { if (alpha < 0.5f) menuOpen = false }
    Box(
        Modifier
            .requiredSize(width.dp, height.dp)
            .graphicsLayer {
                this.alpha = alpha
                scaleX = scale
                scaleY = scale
            },
    ) {
        // The cover, blurred, as a wash of its colour (Android 12+ blurs; older shows it dimmed).
        AsyncImage(
            model = cover,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier =
                Modifier
                    .fillMaxSize()
                    .graphicsLayer { this.alpha = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) 0.5f else 0.2f }
                    .blur(48.dp),
        )
        Box(
            Modifier
                .fillMaxSize()
                .background(Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.35f), Color.Black.copy(alpha = 0.65f)))),
        )
        Column(Modifier.fillMaxSize().padding(horizontal = 18.dp, vertical = 14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(52.dp), contentAlignment = Alignment.Center) {
                    AsyncImage(
                        model = cover,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier =
                            Modifier
                                .size(52.dp)
                                .drawBehind { rippleRing(ripple, tint) }
                                .clip(RoundedCornerShape(12.dp)),
                    )
                }
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        title,
                        color = Color.White,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        modifier = Modifier.basicMarquee(iterations = Int.MAX_VALUE, initialDelayMillis = 1200),
                    )
                    Text(
                        artist,
                        color = Color.White.copy(alpha = 0.68f),
                        fontSize = 13.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Spacer(Modifier.width(8.dp))
                // ••• : opens the card's menu (Hide island, Open app, Island settings).
                Box(
                    Modifier
                        .size(36.dp)
                        .clip(CircleShape)
                        .pointerInput(Unit) { detectTapGestures(onTap = { menuOpen = !menuOpen }) },
                    contentAlignment = Alignment.Center,
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(3.dp), verticalAlignment = Alignment.CenterVertically) {
                        repeat(3) {
                            Box(Modifier.size(4.dp).clip(CircleShape).background(Color.White.copy(alpha = 0.85f)))
                        }
                    }
                }
            }
            Spacer(Modifier.height(14.dp))
            GlowBar(
                fraction = if (durationMs > 0) (position.toFloat() / durationMs).coerceIn(0f, 1f) else 0f,
                tint = tint,
            )
            Spacer(Modifier.height(4.dp))
            Row(Modifier.fillMaxWidth()) {
                Text(clock(position), color = Color.White.copy(alpha = 0.6f), fontSize = 11.sp)
                Spacer(Modifier.weight(1f))
                Text(if (durationMs > 0) clock(durationMs) else "", color = Color.White.copy(alpha = 0.6f), fontSize = 11.sp)
            }
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // The same like as the player's heart (synced both ways through the player).
                IconButton(onClick = guarded("like", onLike)) {
                    Icon(
                        if (liked) SimpIcons.Favorite else SimpIcons.FavoriteBorder,
                        contentDescription = if (liked) "Unlike" else "Like",
                        tint = if (liked) LIKED_RED else Color.White.copy(alpha = 0.85f),
                    )
                }
                IconButton(onClick = guarded("previous", onPrevious)) {
                    Icon(SimpIcons.SkipPrevious, contentDescription = "Previous", tint = Color.White)
                }
                IconButton(
                    onClick = guarded("play/pause", onPlayPause),
                    modifier =
                        Modifier
                            .size(50.dp)
                            .clip(CircleShape)
                            .background(Color.White),
                ) {
                    Icon(
                        if (playing) SimpIcons.Pause else SimpIcons.PlayArrow,
                        contentDescription = if (playing) "Pause" else "Play",
                        tint = Color.Black,
                    )
                }
                IconButton(onClick = guarded("next", onNext)) {
                    Icon(SimpIcons.SkipNext, contentDescription = "Next", tint = Color.White)
                }
                IconButton(onClick = guarded("open app", onOpenApp)) {
                    Icon(SimpIcons.OpenInNew, contentDescription = "Open SimpMusic", tint = Color.White.copy(alpha = 0.85f))
                }
            }
        }
        if (menuOpen) {
            // SimpMusic Fix (fix-32): the menu covers the card and is laid out to fit it (rows share
            // the card's height, max 44 dp each, 8 dp apart), so no item can fall outside the card
            // (fix-31's list started 50 dp down and its last rows were cut off). The card itself
            // is already kept on screen by the island's placement, so the menu is too.
            CardMenu(
                streamSong = streamSong,
                onClose = { menuOpen = false },
                onIdentify =
                    onIdentify?.let { f ->
                        {
                            menuOpen = false
                            f()
                        }
                    },
                onHide = {
                    menuOpen = false
                    onHide()
                },
                onOpenApp = {
                    menuOpen = false
                    onOpenApp()
                },
                onOpenSettings = {
                    menuOpen = false
                    onOpenSettings()
                },
                onMoreOptions = { q ->
                    menuOpen = false
                    com.maxrave.simpmusic.fix.recognize.RecognizedPicker
                        .open(q)
                    onOpenApp()
                },
            )
        }
    }
}

private class MenuTile(
    val icon: androidx.compose.ui.graphics.vector.ImageVector,
    val label: String,
    val onClick: () -> Unit,
)

@Composable
private fun CardMenu(
    streamSong: com.maxrave.simpmusic.fix.recognize.RecognizedQuery?,
    onClose: () -> Unit,
    onIdentify: (() -> Unit)?,
    onHide: () -> Unit,
    onOpenApp: () -> Unit,
    onOpenSettings: () -> Unit,
    onMoreOptions: (com.maxrave.simpmusic.fix.recognize.RecognizedQuery) -> Unit,
) {
    val text = com.maxrave.simpmusic.fix.recognize.FixText
    val tiles =
        listOfNotNull(
            onIdentify?.let { MenuTile(SimpIcons.MusicNote, text.identify, it) },
            MenuTile(SimpIcons.Close, text.hideIsland, onHide),
            MenuTile(SimpIcons.OpenInNew, text.openApp, onOpenApp),
            MenuTile(SimpIcons.Settings, text.islandSettings, onOpenSettings),
        )
    val tileRows = tiles.chunked(2)
    Box(Modifier.fillMaxSize().clip(RoundedCornerShape(28.dp))) {
        // A tap on the menu's empty space closes it.
        Box(
            Modifier
                .fillMaxSize()
                .background(Color(0xF2161618))
                .pointerInput(Unit) { detectTapGestures(onTap = { onClose() }) },
        )
        BoxWithConstraints(Modifier.fillMaxSize().padding(12.dp)) {
            val gap = 8.dp
            val rows = 1 + tileRows.size
            val rowH = minOf(44.dp, (maxHeight - gap * (rows - 1)) / rows)
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(gap)) {
                Row(Modifier.fillMaxWidth().height(rowH), horizontalArrangement = Arrangement.spacedBy(gap)) {
                    Box(Modifier.weight(1f).fillMaxHeight()) {
                        if (streamSong != null) {
                            StreamSongLikeItem(streamSong, rowH, onDone = onClose, onMoreOptions = onMoreOptions)
                        } else {
                            Box(Modifier.fillMaxSize().padding(horizontal = 6.dp), contentAlignment = Alignment.CenterStart) {
                                Text("SimpMusic Fix", color = Color.White.copy(alpha = 0.5f), fontSize = 13.sp, maxLines = 1)
                            }
                        }
                    }
                    MenuSurface(Modifier.size(rowH), onClick = onClose) {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            Icon(SimpIcons.KeyboardArrowDown, contentDescription = text.close, tint = Color.White.copy(alpha = 0.9f), modifier = Modifier.size(20.dp))
                        }
                    }
                }
                tileRows.forEach { row ->
                    Row(Modifier.fillMaxWidth().height(rowH), horizontalArrangement = Arrangement.spacedBy(gap)) {
                        row.forEach { t -> CardMenuItem(t.icon, t.label, Modifier.weight(1f).fillMaxHeight(), t.onClick) }
                        if (row.size == 1) Spacer(Modifier.weight(1f))
                    }
                }
            }
        }
    }
}

@Composable
private fun MenuSurface(
    modifier: Modifier,
    onClick: () -> Unit,
    content: @Composable () -> Unit,
) {
    // Menu rows keep their tap handler current (pointerInput(Unit) would keep the first one).
    val click by rememberUpdatedState(onClick)
    Box(
        modifier
            .clip(RoundedCornerShape(12.dp))
            .background(Color.White.copy(alpha = 0.08f))
            .pointerInput(Unit) { detectTapGestures(onTap = { click() }) },
    ) { content() }
}

/**
 * "Like current song" for the song identified in a live - the same StreamTrack the card shows
 * (StreamRecognition.states[videoId].current, passed down as [query]); it never identifies again.
 * The song is matched to its original track on YouTube Music and liked in Liked songs (never the
 * stream). No confident match: the top candidate is shown in the row (tap = like it) with
 * "More options…" (the full picker, in the app). Only a failed search shows a message, with its reason.
 */
@Composable
private fun StreamSongLikeItem(
    query: com.maxrave.simpmusic.fix.recognize.RecognizedQuery,
    rowH: androidx.compose.ui.unit.Dp,
    onDone: () -> Unit,
    onMoreOptions: (com.maxrave.simpmusic.fix.recognize.RecognizedQuery) -> Unit,
) {
    val save = com.maxrave.simpmusic.fix.recognize.RecognizedSave
    val text = com.maxrave.simpmusic.fix.recognize.FixText
    val scope = rememberCoroutineScope()
    val current by rememberUpdatedState(query)
    val cache by save.cache.collectAsState()
    val match = save.cachedIn(cache, query)
    LaunchedEffect(query.nameKey, query.shazamKey) { if (save.cached(query) == null) save.lookup(query) }
    val liked by remember(match?.videoId) {
        match?.let { save.likedFlow(it.videoId) } ?: kotlinx.coroutines.flow.flowOf(false)
    }.collectAsState(false)
    var pending by remember(query.nameKey) { mutableStateOf<com.maxrave.simpmusic.fix.recognize.MatchLookup?>(null) }
    var note by remember(query.nameKey) { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }

    fun likeIt(
        m: com.maxrave.simpmusic.fix.recognize.SavedMatch,
        picked: Boolean,
    ) {
        scope.launch {
            val now = if (picked) true else !save.isLiked(m.videoId)
            Logger.i(com.maxrave.simpmusic.fix.recognize.RECOGNIZE_TAG, "island: ${if (now) "like" else "unlike"} ${current.label} -> ${m.videoId} \"${m.track.title}\" - ${m.artistText}")
            note = if (save.setLiked(m, now)) (if (now) text.likedShort(m.track.title) else text.unlikedShort(m.track.title)) else text.saveFailed
            delay(1_400)
            note = null
            onDone()
        }
    }

    val p = pending
    val n = note
    when {
        n != null ->
            MenuSurface(Modifier.fillMaxSize(), onClick = {}) {
                Box(Modifier.fillMaxSize().padding(horizontal = 12.dp), contentAlignment = Alignment.CenterStart) {
                    Text(n, color = Color.White, fontSize = 12.5.sp, maxLines = 2, overflow = TextOverflow.Ellipsis, lineHeight = 15.sp)
                }
            }
        p != null -> {
            val top = p.candidates.firstOrNull()
            Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                MenuSurface(
                    Modifier.weight(1f).fillMaxHeight(),
                    onClick = {
                        if (top == null) {
                            onMoreOptions(current)
                        } else {
                            save.confirm(current, top.match)
                            pending = null
                            likeIt(top.match, picked = true)
                        }
                    },
                ) {
                    Row(Modifier.fillMaxSize().padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                        if (top != null) {
                            AsyncImage(
                                model = top.match.cover,
                                contentDescription = null,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.size((rowH - 12.dp).coerceAtLeast(20.dp)).clip(RoundedCornerShape(6.dp)),
                            )
                            Spacer(Modifier.width(8.dp))
                            Column(Modifier.weight(1f)) {
                                Text(
                                    top.match.track.title + " · " + com.maxrave.simpmusic.fix.recognize.kindLabel(top),
                                    color = Color.White,
                                    fontSize = 12.5.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    "${top.artistText} · ${text.tapToLike}",
                                    color = Color.White.copy(alpha = 0.6f),
                                    fontSize = 11.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        } else {
                            Text(text.noCloseMatch, color = Color.White.copy(alpha = 0.8f), fontSize = 12.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
                MenuSurface(Modifier.fillMaxHeight(), onClick = { onMoreOptions(current) }) {
                    Box(Modifier.fillMaxHeight().padding(horizontal = 10.dp), contentAlignment = Alignment.Center) {
                        Text(text.moreOptions, color = Color.White, fontSize = 12.5.sp, maxLines = 1)
                    }
                }
            }
        }
        else ->
            CardMenuItem(
                if (liked) SimpIcons.Favorite else SimpIcons.FavoriteBorder,
                if (busy) text.matching else if (liked) text.unlikeCurrentSong else text.likeCurrentSong,
                Modifier.fillMaxSize(),
            ) {
                if (busy) return@CardMenuItem
                val q = current
                Logger.i(
                    com.maxrave.simpmusic.fix.recognize.RECOGNIZE_TAG,
                    "island Like current song: using the identified song ${q.label} (key ${q.key ?: "-"}, live=${q.live})",
                )
                scope.launch {
                    busy = true
                    val l = save.cached(q)?.let { com.maxrave.simpmusic.fix.recognize.MatchLookup(it, emptyList(), null) } ?: save.lookup(q)
                    busy = false
                    val m = l.match
                    when {
                        m != null -> likeIt(m, picked = false)
                        l.failure != null -> {
                            Logger.i(com.maxrave.simpmusic.fix.recognize.RECOGNIZE_TAG, "island like: search failed for ${q.label}: ${l.failure}")
                            note = text.networkFailed(l.failure.take(80))
                            delay(2_600)
                            note = null
                        }
                        else -> {
                            Logger.i(com.maxrave.simpmusic.fix.recognize.RECOGNIZE_TAG, "island like: no confident match for ${q.label}, showing top of ${l.candidates.size} candidates")
                            pending = l
                        }
                    }
                }
            }
    }
}

@Composable
private fun CardMenuItem(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    modifier: Modifier,
    onClick: () -> Unit,
) {
    MenuSurface(modifier, onClick = onClick) {
        Row(
            Modifier.fillMaxSize().padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(icon, contentDescription = null, tint = Color.White.copy(alpha = 0.9f), modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(10.dp))
            Text(label, color = Color.White, fontSize = 13.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

/** A seek bar that glows in the album's colour. */
@Composable
private fun GlowBar(
    fraction: Float,
    tint: Color,
) {
    val shown by animateFloatAsState(fraction, tween(450), label = "islandBar")
    Box(
        Modifier
            .fillMaxWidth()
            .height(10.dp)
            .drawBehind {
                val y = size.height / 2f
                val h = 4.dp.toPx()
                val w = size.width * shown
                drawRoundRect(
                    Color.White.copy(alpha = 0.18f),
                    topLeft = Offset(0f, y - h / 2),
                    size = Size(size.width, h),
                    cornerRadius = CornerRadius(h / 2),
                )
                for ((grow, a) in listOf(8.dp.toPx() to 0.10f, 5.dp.toPx() to 0.18f, 2.dp.toPx() to 0.30f)) {
                    drawRoundRect(
                        tint.copy(alpha = a),
                        topLeft = Offset(-grow / 4, y - (h + grow) / 2),
                        size = Size(w + grow / 2, h + grow),
                        cornerRadius = CornerRadius((h + grow) / 2),
                    )
                }
                drawRoundRect(
                    Brush.horizontalGradient(listOf(tint.copy(alpha = 0.85f), lerp(tint, Color.White, 0.35f)), endX = w.coerceAtLeast(1f)),
                    topLeft = Offset(0f, y - h / 2),
                    size = Size(w, h),
                    cornerRadius = CornerRadius(h / 2),
                )
                drawCircle(Color.White, radius = 4.5.dp.toPx(), center = Offset(w, y))
            },
    )
}

/** Three bars in the album's colour that bounce while music plays and rest low when paused. */
@Composable
private fun Equalizer(
    playing: Boolean,
    tint: Color,
    height: Float,
) {
    val transition = rememberInfiniteTransition(label = "islandEq")
    val bars =
        listOf(420, 300, 520).map { period ->
            transition.animateFloat(
                initialValue = 0.25f,
                targetValue = 1f,
                animationSpec = infiniteRepeatable(tween(period), RepeatMode.Reverse),
                label = "bar$period",
            )
        }
    Row(
        Modifier.height(height.dp),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
        verticalAlignment = Alignment.Bottom,
    ) {
        bars.forEach { bar ->
            val h = if (playing) bar.value else 0.25f
            Box(
                Modifier
                    .width(3.dp)
                    .fillMaxHeight(h)
                    .clip(RoundedCornerShape(2.dp))
                    .background(tint),
            )
        }
    }
}

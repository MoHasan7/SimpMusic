/*
 * SimpMusic Fix - a personal build of SimpMusic (GPL-3.0).
 *
 * The island's look: an opaque, pure-black pill (OLED black, nothing shows through) with only a
 * hairline edge in the album's colour. Compact: crisp round cover and bright equaliser bars, and
 * the current lyric line (word sweep, fade between lines) widening the pill when there is one. A
 * tap morphs it into a card with a blurred cover wash, a glowing seek bar and controls. It scales
 * and fades in from the camera hole and back into it.
 */

package com.maxrave.simpmusic.fix.island

import android.graphics.Rect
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

private val FALLBACK_TINT = Color(0xFF8AB4F8)
private val CALIBRATION_RED = Color(0xFFFF3B30)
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

@Composable
internal fun IslandContent(
    handler: MediaPlayerHandler,
    geometry: IslandGeometry,
    window: Rect,
    expanded: Boolean,
    hidden: Boolean,
    leaving: Boolean,
    lyricsOn: Boolean,
    calibrating: Boolean,
    scope: CoroutineScope,
    cover: (RectF) -> Unit,
    onTap: () -> Unit,
    onCollapse: () -> Unit,
    onLongPress: () -> Unit,
) {
    val now by handler.nowPlayingState.collectAsState()
    val control by handler.controlState.collectAsState()
    var position by remember { mutableLongStateOf(0L) }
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

    val rawTint = rememberNowPlayingGlowTint(coverUrl)
    val tint by animateColorAsState(luminous(rawTint ?: FALLBACK_TINT), tween(600), label = "islandTint")

    // The synced line under the playhead. The lyrics are the ones the app fetches for every song as
    // it starts (the lyrics screen need not be open); their tags are parsed, never shown.
    val shared = remember { runCatching { getKoin().get<SharedViewModel>() }.getOrNull() }
    val screen = shared?.nowPlayingScreenData?.collectAsState()?.value
    val data = screen?.lyricsData?.takeIf { it.videoId == videoId }
    val lines = data?.lyrics?.lines?.takeIf { data.lyrics.syncType != "UNSYNCED" }
    val lyric: LyricNow? =
        if (!lyricsOn || lines.isNullOrEmpty()) {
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
                d != null && d.lyrics.syncType == "UNSYNCED" -> "lyrics: only unsynced lyrics found for $videoId, nothing to time"
                d != null -> "lyrics: ${d.lyrics.lines?.size ?: 0} ${d.lyrics.syncType} lines for $videoId"
                s?.lyricsNotFound == true -> "lyrics: no source had lyrics for $videoId"
                else -> "lyrics: not fetched yet for $videoId (still searching the sources)"
            },
        )
    }

    // Text width for the lyric pill.
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val textW =
        if (lyric == null) {
            0f
        } else {
            val w = measurer.measure(lyric.text, LYRIC_STYLE, maxLines = 1, softWrap = false).size.width.toFloat()
            w.coerceAtMost(geometry.maxLyricWidth - geometry.fixedW).coerceAtLeast(with(density) { 40.dp.toPx() })
        }

    // The shape it is heading for, in screen px.
    val target: RectF =
        when {
            calibrating -> geometry.resting()
            expanded -> geometry.expanded()
            lyric != null -> geometry.compact(textW)
            else -> geometry.compact(0f)
        }
    val targetKey = target.toKey()

    // One spring each for the edges, so the pill grows to the right from the camera.
    val left = remember { Animatable(geometry.resting().left) }
    val top = remember { Animatable(geometry.resting().top) }
    val right = remember { Animatable(geometry.resting().right) }
    val bottom = remember { Animatable(geometry.resting().bottom) }
    LaunchedEffect(targetKey) {
        IslandLog.verbose("target", "shape -> $targetKey (expanded=$expanded, lyric=${lyric != null}, calibrating=$calibrating)")
        // First cover both shapes, then animate inside that window, then shrink it to the result.
        cover(
            RectF(
                minOf(left.value, target.left),
                minOf(top.value, target.top),
                maxOf(right.value, target.right),
                maxOf(bottom.value, target.bottom),
            ),
        )
        val spec = spring<Float>(dampingRatio = if (expanded) 0.74f else 0.86f, stiffness = Spring.StiffnessMediumLow)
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

    // In from the camera hole, out into it.
    val appear = remember { Animatable(0f) }
    LaunchedEffect(leaving) {
        appear.animateTo(
            if (leaving) 0f else 1f,
            if (leaving) tween(DynamicIsland.LEAVE_MS.toInt() - 20) else spring(dampingRatio = 0.7f, stiffness = Spring.StiffnessMediumLow),
        )
    }
    val shown by animateFloatAsState(if (hidden) 0f else 1f, tween(250), label = "islandShown")

    // A ring from the cover each time the song changes.
    val ripple = remember { Animatable(1f) }
    LaunchedEffect(title) {
        if (title.isNotEmpty()) {
            ripple.snapTo(0f)
            ripple.animateTo(1f, tween(900))
        }
    }

    val w = right.value - left.value
    val h = bottom.value - top.value
    val compactH = geometry.compact(0f).height()
    // 0 = compact, 1 = card; read from the height, so it follows the spring.
    val t = ((h - compactH) / (geometry.expanded().height() - compactH)).coerceIn(0f, 1f)
    val cornerPx = geometry.corner(compactH) + (with(density) { 26.dp.toPx() } - geometry.corner(compactH)) * t
    val holeX = geometry.hole?.cx ?: (window.left + window.width() / 2f)
    val holeY = geometry.hole?.cy ?: geometry.pillTop

    with(density) {
        val shape = RoundedCornerShape(cornerPx.toDp())
        Box(
            Modifier
                .offset { IntOffset((left.value - window.left).roundToInt(), (top.value - window.top).roundToInt()) }
                .requiredSize(w.coerceAtLeast(1f).toDp(), h.coerceAtLeast(1f).toDp())
                .graphicsLayer {
                    alpha = shown * appear.value
                    val s = 0.35f + 0.65f * appear.value
                    scaleX = s
                    scaleY = s
                    // Grows out of the camera hole (or the pill's top centre without one).
                    transformOrigin =
                        TransformOrigin(
                            ((holeX - left.value) / w.coerceAtLeast(1f)).coerceIn(0f, 1f),
                            ((holeY - top.value) / h.coerceAtLeast(1f)).coerceIn(0f, 1f),
                        )
                }.clip(shape)
                .background(Color.Black)
                .border(0.6.dp, if (calibrating) CALIBRATION_RED else tint.copy(alpha = 0.55f), shape)
                .pointerInput(Unit) {
                    detectTapGestures(
                        onTap = { onTap() },
                        onLongPress = { onLongPress() },
                    )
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
                        height = geometry.expanded().height().toDp().value,
                        alpha = ((t - 0.35f) / 0.65f).coerceIn(0f, 1f),
                        scale = 0.9f + 0.1f * t,
                        title = title,
                        artist = artist,
                        cover = coverUrl,
                        tint = tint,
                        playing = control.isPlaying,
                        position = position,
                        durationMs = durationMs,
                        ripple = ripple.value,
                        onPrevious = { scope.launch { handler.onPlayerEvent(PlayerEvent.Previous) } },
                        onPlayPause = { scope.launch { handler.onPlayerEvent(PlayerEvent.PlayPause) } },
                        onNext = { scope.launch { handler.onPlayerEvent(PlayerEvent.Next) } },
                    )
                }
                if (t < 0.6f) {
                    CompactRow(
                        geometry = geometry,
                        pillHeight = h,
                        aroundHole = geometry.position == IslandPos.CAMERA && kotlin.math.abs(top.value - geometry.pillTop) < 2f,
                        alpha = (1f - t / 0.4f).coerceIn(0f, 1f),
                        cover = coverUrl,
                        tint = tint,
                        playing = control.isPlaying,
                        lyric = lyric,
                        position = position,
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
    lyric: LyricNow?,
    position: Long,
    ripple: Float,
) {
    val density = LocalDensity.current
    val h = with(density) { pillHeight.toDp() }
    val art = h * 0.72f
    // Around camera, the left cap is the hole: the content starts right of it.
    val startPad = if (aroundHole) with(density) { geometry.pillH.toDp() } + 2.dp else (h - art) / 2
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
        if (lyric != null) {
            AnimatedContent(
                targetState = lyric,
                contentKey = { it.key },
                transitionSpec = { fadeIn(tween(240)) togetherWith fadeOut(tween(180)) },
                label = "islandLyric",
                modifier = Modifier.weight(1f),
            ) { line ->
                val f = sweep(line, position)
                Text(
                    line.text,
                    maxLines = 1,
                    softWrap = false,
                    style =
                        LYRIC_STYLE.copy(
                            brush =
                                Brush.horizontalGradient(
                                    0f to Color.White,
                                    f to Color.White,
                                    (f + 0.06f).coerceAtMost(1f) to Color.White.copy(alpha = 0.5f),
                                    1f to Color.White.copy(alpha = 0.5f),
                                ),
                        ),
                    modifier = Modifier.basicMarquee(iterations = Int.MAX_VALUE, initialDelayMillis = 900),
                )
            }
            Spacer(Modifier.width(8.dp))
        } else {
            Spacer(Modifier.weight(1f))
        }
        Equalizer(playing = playing, tint = tint, height = (h.value * 0.5f).coerceIn(10f, 16f))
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
    position: Long,
    durationMs: Long,
    ripple: Float,
    onPrevious: () -> Unit,
    onPlayPause: () -> Unit,
    onNext: () -> Unit,
) {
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
                Equalizer(playing = playing, tint = tint, height = 16f)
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
                IconButton(onClick = onPrevious) {
                    Icon(SimpIcons.SkipPrevious, contentDescription = "Previous", tint = Color.White)
                }
                IconButton(
                    onClick = onPlayPause,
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
                IconButton(onClick = onNext) {
                    Icon(SimpIcons.SkipNext, contentDescription = "Next", tint = Color.White)
                }
            }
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

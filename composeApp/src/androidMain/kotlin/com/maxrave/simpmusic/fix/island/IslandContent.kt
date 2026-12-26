/*
 * SimpMusic Fix - a personal build of SimpMusic (GPL-3.0).
 *
 * The island's look: a translucent, softly lit capsule (thin edge highlight, glow in the album's
 * colour on touch) that morphs into a card with a blurred cover, a glowing seek bar and controls.
 */

package com.maxrave.simpmusic.fix.island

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
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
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
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import com.maxrave.domain.mediaservice.handler.MediaPlayerHandler
import com.maxrave.domain.mediaservice.handler.PlayerEvent
import com.maxrave.domain.utils.toListName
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

private val FALLBACK_TINT = Color(0xFF8AB4F8)
private val GLASS_TOP = Color(0xF2141418)
private val GLASS_BOTTOM = Color(0xF20A0A0D)

private fun clock(ms: Long): String {
    val total = (ms / 1000).coerceAtLeast(0)
    return "${total / 60}:${(total % 60).toString().padStart(2, '0')}"
}

/** The album colour, lifted so it reads on the dark glass. */
private fun luminous(c: Color): Color = if (c.luminance() < 0.35f) lerp(c, Color.White, 0.45f) else c

private data class LyricNow(
    val text: String,
    val start: Long,
    val end: Long,
)

@Composable
internal fun IslandContent(
    handler: MediaPlayerHandler,
    geometry: IslandGeometry,
    expanded: Boolean,
    hidden: Boolean,
    lyricsOn: Boolean,
    scope: CoroutineScope,
    place: (Float, Boolean) -> Unit,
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
            delay(if (lyricsOn) 200 else 500)
        }
    }
    val song = now.songEntity
    val track = now.track
    val title = song?.title ?: track?.title ?: ""
    val artist = (song?.artistName ?: track?.artists?.toListName()).orEmpty().joinToString(", ")
    val cover = song?.thumbnails ?: track?.thumbnails?.lastOrNull()?.url
    val durationMs = ((track?.durationSeconds ?: song?.durationSeconds ?: 0) * 1000L)
    val videoId = song?.videoId ?: track?.videoId

    val rawTint = rememberNowPlayingGlowTint(cover)
    val tint by animateColorAsState(luminous(rawTint ?: FALLBACK_TINT), tween(600), label = "islandTint")

    // The synced line under the playhead, when lyrics in the island are on.
    val lyric: LyricNow? =
        if (!lyricsOn) {
            null
        } else {
            val shared = remember { runCatching { getKoin().get<SharedViewModel>() }.getOrNull() }
            val screen = shared?.nowPlayingScreenData?.collectAsState()?.value
            val data = screen?.lyricsData?.takeIf { it.videoId == videoId }
            val lines = data?.lyrics?.lines?.takeIf { data.lyrics.syncType != "UNSYNCED" }
            lines
                ?.lastOrNull { (it.startTimeMs.toLongOrNull() ?: Long.MAX_VALUE) <= position }
                ?.takeIf { it.words.isNotBlank() }
                ?.let { l ->
                    val start = l.startTimeMs.toLongOrNull() ?: 0L
                    LyricNow(l.words.trim(), start, l.endTimeMs.toLongOrNull()?.takeIf { it > start } ?: (start + 4_000))
                }
        }
    val showLyric = lyric != null

    // The morph: one spring drives the window's size and the capsule's shape.
    val morph = remember { Animatable(0f) }
    LaunchedEffect(expanded) {
        morph.animateTo(
            if (expanded) 1f else 0f,
            spring(dampingRatio = if (expanded) 0.72f else 0.9f, stiffness = Spring.StiffnessMediumLow),
        )
    }
    LaunchedEffect(showLyric) {
        snapshotFlow { morph.value }.collect { place(it, showLyric) }
    }

    // Glow on touch.
    var pressed by remember { androidx.compose.runtime.mutableStateOf(false) }
    val glow by animateFloatAsState(if (pressed || expanded) 1f else 0.35f, tween(350), label = "islandGlow")
    val shown by animateFloatAsState(if (hidden) 0f else 1f, tween(250), label = "islandShown")

    // A ring from the cover each time the song changes.
    val ripple = remember { Animatable(1f) }
    LaunchedEffect(title) {
        if (title.isNotEmpty()) {
            ripple.snapTo(0f)
            ripple.animateTo(1f, tween(900))
        }
    }

    val t = morph.value.coerceIn(0f, 1f)
    BoxWithConstraints(
        Modifier
            .fillMaxSize()
            .graphicsLayer { alpha = shown }
            .padding(geometry.marginDp.dp),
    ) {
        val capsuleH = geometry.capsuleHeightDp
        val corner = (capsuleH / 2f + (26f - capsuleH / 2f) * t).dp
        val shape = RoundedCornerShape(corner)
        Box(
            Modifier
                .fillMaxSize()
                .shadow((4f + 10f * glow).dp, shape, ambientColor = tint, spotColor = tint)
                .clip(shape)
                .background(Brush.verticalGradient(listOf(GLASS_TOP, GLASS_BOTTOM)))
                .border(
                    0.8.dp,
                    Brush.verticalGradient(
                        listOf(Color.White.copy(alpha = 0.30f + 0.15f * glow), tint.copy(alpha = 0.18f), Color.White.copy(alpha = 0.04f)),
                    ),
                    shape,
                ).pointerInput(Unit) {
                    detectTapGestures(
                        onPress = {
                            pressed = true
                            tryAwaitRelease()
                            pressed = false
                        },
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
            // The expanded card, laid out at its final size and revealed as the capsule grows.
            if (t > 0.02f) {
                ExpandedCard(
                    geometry = geometry,
                    alpha = ((t - 0.35f) / 0.65f).coerceIn(0f, 1f),
                    scale = 0.9f + 0.1f * t,
                    title = title,
                    artist = artist,
                    cover = cover,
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
                    alpha = (1f - t / 0.4f).coerceIn(0f, 1f),
                    cover = cover,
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

@Composable
private fun CompactRow(
    geometry: IslandGeometry,
    alpha: Float,
    cover: String?,
    tint: Color,
    playing: Boolean,
    lyric: LyricNow?,
    position: Long,
    ripple: Float,
) {
    val h = geometry.capsuleHeightDp
    val art = (h - 8f).coerceIn(14f, 24f)
    Row(
        Modifier
            .fillMaxSize()
            .graphicsLayer { this.alpha = alpha }
            .padding(start = if (geometry.useCamera) geometry.blankDp.dp else 4.dp, end = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(art.dp), contentAlignment = Alignment.Center) {
            AsyncImage(
                model = cover,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier =
                    Modifier
                        .size(art.dp)
                        .drawBehind { rippleRing(ripple, tint) }
                        .clip(CircleShape),
            )
        }
        Spacer(Modifier.width(6.dp))
        if (lyric != null) {
            AnimatedContent(
                targetState = lyric.text,
                transitionSpec = {
                    (fadeIn(tween(260)) + slideInVertically(tween(260)) { it / 2 }) togetherWith
                        (fadeOut(tween(200)) + slideOutVertically(tween(200)) { -it / 2 })
                },
                label = "islandLyric",
                modifier = Modifier.weight(1f),
            ) { text ->
                // A sweep across the line in time with it (the line's own timing, not per word).
                val span = (lyric.end - lyric.start).coerceAtLeast(1)
                val f = ((position - lyric.start).toFloat() / span).coerceIn(0f, 1f)
                Text(
                    text,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    style =
                        androidx.compose.ui.text.TextStyle(
                            brush =
                                Brush.horizontalGradient(
                                    0f to Color.White,
                                    f to Color.White,
                                    (f + 0.08f).coerceAtMost(1f) to Color.White.copy(alpha = 0.55f),
                                    1f to Color.White.copy(alpha = 0.55f),
                                ),
                        ),
                    modifier = Modifier.basicMarquee(iterations = Int.MAX_VALUE, initialDelayMillis = 600),
                )
            }
            Spacer(Modifier.width(6.dp))
        } else {
            Spacer(Modifier.weight(1f))
        }
        Equalizer(playing = playing, tint = tint, height = (h * 0.5f).coerceIn(9f, 14f))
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
    geometry: IslandGeometry,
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
            .requiredSize(geometry.expandedWidthDp.dp, geometry.expandedHeightDp.dp)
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
                    .graphicsLayer { this.alpha = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) 0.55f else 0.22f }
                    .blur(48.dp),
        )
        Box(
            Modifier
                .fillMaxSize()
                .background(Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.35f), Color.Black.copy(alpha = 0.6f)))),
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
                            .shadow(10.dp, CircleShape, ambientColor = tint, spotColor = tint)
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
                // The glow: wider, fainter copies under the fill.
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

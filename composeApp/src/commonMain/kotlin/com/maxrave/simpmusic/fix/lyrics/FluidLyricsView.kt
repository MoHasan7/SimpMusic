/*
 * SimpMusic Fix - a personal build of SimpMusic (GPL-3.0).
 *
 * "Fluid lyrics": SimpMusic Fix's own lyrics view. Big bold lines; the sung word lights up and
 * glows word by word (line by line for line-synced lyrics); lines before and after are dimmed and
 * softly blurred by their distance; the list follows the song with a spring; a slow wash of the
 * album's colours moves behind it; a tap on a line seeks there; the translation sits under each
 * line. Written for this build (not a port).
 */

package com.maxrave.simpmusic.fix.lyrics

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.maxrave.domain.data.model.streams.TimeLine
import com.maxrave.domain.manager.DataStoreManager
import com.maxrave.simpmusic.expect.ui.isLyricsBlurSupported
import com.maxrave.simpmusic.extension.parseRichSyncWords
import com.maxrave.simpmusic.ui.component.rememberNowPlayingGlowTint
import com.maxrave.simpmusic.viewModel.NowPlayingScreenData
import com.maxrave.simpmusic.viewModel.SharedViewModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import org.koin.compose.koinInject
import kotlin.math.abs

/** The DataStore key of the Settings switch ("FALSE" turns Fluid lyrics off; on when unset). */
const val FLUID_LYRICS_KEY = "fix_fluid_lyrics"

private class FluidWord(
    val text: String,
    val start: Long,
    val end: Long,
)

private class FluidLine(
    val start: Long,
    val end: Long,
    val text: String,
    val words: List<FluidWord>?,
    val translation: String?,
)

private val TIMESTAMP = Regex("<\\d{2}:\\d{2}\\.\\d{2,3}>")

private fun buildLines(data: NowPlayingScreenData.LyricsData): List<FluidLine> {
    val lines = data.lyrics.lines.orEmpty()
    val rich = data.lyrics.syncType == "RICH_SYNCED"
    val translated = data.translatedLyrics?.first?.lines.orEmpty()
    return lines.mapIndexedNotNull { i, line ->
        val start = line.startTimeMs.toLongOrNull() ?: 0L
        val nextStart = lines.getOrNull(i + 1)?.startTimeMs?.toLongOrNull()
        val end = line.endTimeMs.toLongOrNull()?.takeIf { it > start } ?: nextStart ?: (start + 4_000)
        val words =
            if (rich) {
                parseRichSyncWords(line.words, line.startTimeMs, end.toString())?.words?.let { timed ->
                    timed.mapIndexed { w, t ->
                        FluidWord(t.text.trim(), t.startTimeMs, timed.getOrNull(w + 1)?.startTimeMs ?: end)
                    }.filter { it.text.isNotEmpty() }
                }
            } else {
                null
            }
        // Never a raw tag on screen, whatever form the source used.
        val text = parseTimedLine(line.words, start, end).text
        val translation =
            (translated.firstOrNull { it.startTimeMs == line.startTimeMs } ?: translated.getOrNull(i))
                ?.words
                ?.replace(TIMESTAMP, "")
                ?.trim()
                ?.takeIf { it.isNotEmpty() && it != text }
        FluidLine(start, end, text, words?.takeIf { it.isNotEmpty() }, translation)
    }
}

/**
 * Draws [lyricsData] the Fluid way. [compact] sizes it for the Now Playing card; full size is for
 * the fullscreen lyrics page. [onLineClick] takes the line's start as a percentage of the song, as
 * SimpMusic's own lyrics views do.
 */
@Composable
fun FluidLyricsView(
    lyricsData: NowPlayingScreenData.LyricsData,
    timeLine: StateFlow<TimeLine>,
    onLineClick: (Float) -> Unit,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
    footerContent: (@Composable () -> Unit)? = null,
    dataStoreManager: DataStoreManager = koinInject(),
    sharedViewModel: SharedViewModel = koinInject(),
) {
    val lines = remember(lyricsData.lyrics, lyricsData.translatedLyrics) { buildLines(lyricsData) }
    val synced = lyricsData.lyrics.syncType == "LINE_SYNCED" || lyricsData.lyrics.syncType == "RICH_SYNCED"
    val time by timeLine.collectAsStateWithLifecycle()
    val offset by dataStoreManager.lyricsOffsetMs.collectAsStateWithLifecycle(0)
    val now = time.current - offset
    val current by remember(lines) {
        derivedStateOf {
            if (!synced || now <= 0L) -1 else lines.indexOfLast { it.start <= now }
        }
    }

    val thumbnail by remember(sharedViewModel) { sharedViewModel.nowPlayingScreenData.map { it.thumbnailURL } }
        .collectAsStateWithLifecycle(null)
    val tint = rememberNowPlayingGlowTint(thumbnail) ?: Color(0xFF7A6CF0)
    val glowColor by animateColorAsState(lerp(tint, Color.White, 0.55f), tween(800), label = "fluidGlow")

    val listState = rememberLazyListState()
    val dragged by listState.interactionSource.collectIsDraggedAsState()
    var lastDrag by remember { mutableLongStateOf(0L) }
    var resumeTick by remember { mutableStateOf(0) }
    LaunchedEffect(dragged) {
        if (dragged) {
            lastDrag = time.current
        } else if (lastDrag != 0L) {
            // Back to following the song a moment after the finger lets go.
            delay(2_500)
            lastDrag = 0L
            resumeTick++
        }
    }
    val blurOk = remember { isLyricsBlurSupported() }
    val density = LocalDensity.current

    BoxWithConstraints(modifier.fillMaxSize()) {
        val anchorPx = with(density) { (maxHeight * if (compact) 0.30f else 0.32f).toPx() }
        LaunchedEffect(current, resumeTick) {
            if (current < 0 || dragged || lastDrag != 0L) return@LaunchedEffect
            val info = listState.layoutInfo.visibleItemsInfo.firstOrNull { it.index == current }
            if (info != null) {
                listState.animateScrollBy(
                    info.offset - anchorPx,
                    spring(dampingRatio = 0.86f, stiffness = Spring.StiffnessLow),
                )
            } else {
                listState.scrollToItem(current, -anchorPx.toInt())
            }
        }

        // The album's colours, drifting slowly behind the words.
        AlbumWash(tint, Modifier.fillMaxSize())

        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(top = maxHeight * 0.30f, bottom = maxHeight * 0.55f),
        ) {
            itemsIndexed(lines, key = { i, l -> "$i-${l.start}" }) { index, line ->
                val distance = if (current < 0) 0 else abs(index - current)
                val active = index == current || !synced
                val past = synced && current >= 0 && index < current
                FluidLineItem(
                    line = line,
                    active = active,
                    past = past,
                    distance = distance,
                    now = now,
                    compact = compact,
                    glow = glowColor,
                    blur = blurOk && synced && !dragged && lastDrag == 0L,
                    onClick =
                        if (synced && time.total > 0) {
                            { onLineClick(line.start.toFloat() * 100 / time.total) }
                        } else {
                            null
                        },
                )
            }
            footerContent?.let { footer -> item { footer() } }
        }
    }
}

@Composable
private fun FluidLineItem(
    line: FluidLine,
    active: Boolean,
    past: Boolean,
    distance: Int,
    now: Long,
    compact: Boolean,
    glow: Color,
    blur: Boolean,
    onClick: (() -> Unit)?,
) {
    val size = if (compact) 22.sp else 32.sp
    val alpha by animateFloatAsState(
        when {
            active -> 1f
            past -> 0.42f
            else -> (0.55f - 0.07f * (distance - 1)).coerceAtLeast(0.22f)
        },
        tween(380),
        label = "fluidAlpha",
    )
    val scale by animateFloatAsState(if (active) 1f else 0.95f, spring(dampingRatio = 0.7f, stiffness = Spring.StiffnessMediumLow), label = "fluidScale")
    val blurDp by animateFloatAsState(if (blur && !active) (distance * 1.1f).coerceAtMost(4.5f) else 0f, tween(420), label = "fluidBlur")
    Column(
        Modifier
            .fillMaxWidth()
            .then(
                if (onClick != null) {
                    Modifier.clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onClick)
                } else {
                    Modifier
                },
            ).padding(horizontal = if (compact) 4.dp else 24.dp, vertical = if (compact) 7.dp else 10.dp)
            .graphicsLayer {
                this.alpha = alpha
                scaleX = scale
                scaleY = scale
                transformOrigin = TransformOrigin(0f, 0.5f)
            }.then(if (blurDp > 0.05f) Modifier.blur(blurDp.dp) else Modifier),
    ) {
        val style =
            TextStyle(
                fontSize = size,
                lineHeight = size * 1.18f,
                fontWeight = FontWeight.ExtraBold,
                letterSpacing = (-0.4).sp,
            )
        val words = line.words
        if (active && words != null) {
            Text(
                buildAnnotatedString {
                    words.forEachIndexed { i, w ->
                        val f =
                            when {
                                now >= w.end -> 1f
                                now <= w.start -> 0f
                                else -> ((now - w.start).toFloat() / (w.end - w.start).coerceAtLeast(1)).coerceIn(0f, 1f)
                            }
                        val singing = now in w.start until w.end
                        withStyle(
                            SpanStyle(
                                color = lerp(Color.White.copy(alpha = 0.38f), Color.White, f),
                                shadow = if (singing || (f > 0f && f < 1f)) Shadow(glow.copy(alpha = 0.85f), Offset.Zero, 22f) else null,
                            ),
                        ) { append(w.text) }
                        if (i < words.lastIndex) append(' ')
                    }
                },
                style = style,
            )
        } else {
            Text(
                line.text,
                color = Color.White,
                style = style.copy(shadow = if (active && line.words == null) Shadow(glow.copy(alpha = 0.6f), Offset.Zero, 18f) else null),
            )
        }
        line.translation?.let {
            Text(
                it,
                color = Color.White.copy(alpha = 0.72f),
                fontSize = if (compact) 14.sp else 18.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(top = 4.dp),
            )
        }
    }
}

/** Two soft blobs of the album colour that drift in slow loops. */
@Composable
private fun AlbumWash(
    tint: Color,
    modifier: Modifier,
) {
    val transition = rememberInfiniteTransition(label = "fluidWash")
    val a by transition.animateFloat(0f, 1f, infiniteRepeatable(tween(14_000, easing = LinearEasing), RepeatMode.Reverse), label = "washA")
    val b by transition.animateFloat(0f, 1f, infiniteRepeatable(tween(19_000, easing = LinearEasing), RepeatMode.Reverse), label = "washB")
    val second = lerp(tint, Color(0xFF000000), 0.35f)
    Box(
        modifier.drawBehind {
            drawRect(
                Brush.radialGradient(
                    listOf(tint.copy(alpha = 0.38f), Color.Transparent),
                    center = Offset(size.width * (0.15f + 0.7f * a), size.height * (0.2f + 0.25f * b)),
                    radius = size.maxDimension * 0.6f,
                ),
            )
            drawRect(
                Brush.radialGradient(
                    listOf(second.copy(alpha = 0.34f), Color.Transparent),
                    center = Offset(size.width * (0.85f - 0.6f * b), size.height * (0.75f - 0.3f * a)),
                    radius = size.maxDimension * 0.55f,
                ),
            )
        },
    )
}

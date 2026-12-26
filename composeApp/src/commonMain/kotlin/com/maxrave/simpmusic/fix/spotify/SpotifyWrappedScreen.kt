/*
 * SimpMusic Fix - a personal build of SimpMusic (GPL-3.0).
 *
 * The story viewer follows the shape of Square's WrappedStories by Lelonio
 * (https://github.com/Lelonio/Square, GPL-3.0), drawn here with plain Compose: no Rive, no custom font.
 */

package com.maxrave.simpmusic.fix.spotify

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavController
import coil3.compose.AsyncImage
import com.maxrave.simpmusic.ui.icon.Close
import com.maxrave.simpmusic.ui.icon.SimpIcons
import kotlinx.coroutines.launch
import org.koin.compose.viewmodel.koinViewModel

private const val STORY_MS = 7_000
private val STORY_GROUND = Color(0xFF121212)
private val SPOTIFY_GREEN = Color(0xFF1ED760)

@Composable
fun SpotifyWrappedScreen(
    navController: NavController,
    hideNavBar: () -> Unit,
    showNavBar: () -> Unit,
    viewModel: SpotifyWrappedViewModel = koinViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { com.maxrave.simpmusic.fix.FixNew.markSeen(com.maxrave.simpmusic.fix.FixNew.WRAPPED) }
    DisposableEffect(Unit) {
        hideNavBar()
        onDispose { showNavBar() }
    }
    Box(Modifier.fillMaxSize().background(STORY_GROUND)) {
        when (val s = state) {
            SpotifyWrappedUiState.Loading -> {
                Column(
                    Modifier.align(Alignment.Center),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    CircularProgressIndicator(color = SPOTIFY_GREEN)
                    Spacer(Modifier.height(16.dp))
                    Text("Asking Spotify for your Wrapped…", color = Color.White.copy(alpha = 0.8f), fontSize = 14.sp)
                }
            }

            SpotifyWrappedUiState.NotSignedIn -> {
                WrappedMessage(
                    title = "Not signed in to Spotify",
                    detail = "Sign in under Settings › Spotify › Log in to Spotify, then open Spotify Wrapped again.",
                    onRetry = null,
                    onClose = { navController.navigateUp() },
                )
            }

            is SpotifyWrappedUiState.Failed -> {
                WrappedMessage(
                    title = s.reason,
                    detail =
                        listOfNotNull(s.detail, "Details are in Settings › Developer option › App log (tag Fix/Wrapped).")
                            .joinToString("\n\n"),
                    onRetry = { viewModel.load() },
                    onClose = { navController.navigateUp() },
                )
            }

            is SpotifyWrappedUiState.Ready -> {
                WrappedStories(stories = s.stories, onClose = { navController.navigateUp() })
            }
        }
    }
}

@Composable
private fun WrappedMessage(
    title: String,
    detail: String,
    onRetry: (() -> Unit)?,
    onClose: () -> Unit,
) {
    Column(
        Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .navigationBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text("Spotify Wrapped", color = SPOTIFY_GREEN, fontSize = 14.sp, fontWeight = FontWeight.Bold)
        Text(title, color = Color.White, fontSize = 24.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
        Text(detail, color = Color.White.copy(alpha = 0.75f), fontSize = 14.sp, textAlign = TextAlign.Center)
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            OutlinedButton(onClick = onClose) { Text("Close", color = Color.White) }
            if (onRetry != null) {
                Button(onClick = onRetry) { Text("Try again") }
            }
        }
    }
}

@Composable
private fun WrappedStories(
    stories: List<SpotifyWrappedApi.Story>,
    onClose: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var index by remember { mutableIntStateOf(0) }
    var held by remember { mutableStateOf(false) }
    val progress = remember { Animatable(0f) }
    val story = stories[index.coerceIn(0, stories.lastIndex)]
    val accent = story.accent?.let { Color(it) } ?: Color(0xFFA1A2F7)
    val glow by animateColorAsState(accent, tween(600), label = "wrappedGlow")
    val ground by animateColorAsState(story.ground?.let { Color(it) } ?: STORY_GROUND, tween(600), label = "wrappedGround")

    LaunchedEffect(index, held) {
        if (held) {
            progress.stop()
            return@LaunchedEffect
        }
        val left = ((1f - progress.value) * STORY_MS).toInt().coerceAtLeast(1)
        progress.animateTo(1f, tween(left, easing = LinearEasing))
        if (index < stories.lastIndex) {
            progress.snapTo(0f)
            index++
        } else {
            onClose()
        }
    }

    suspend fun go(to: Int) {
        if (to < 0) {
            progress.snapTo(0f)
            return
        }
        if (to > stories.lastIndex) {
            onClose()
            return
        }
        progress.snapTo(0f)
        index = to
    }

    Box(
        Modifier
            .fillMaxSize()
            .background(ground)
            .drawBehind {
                drawRect(
                    Brush.radialGradient(
                        listOf(glow.copy(alpha = 0.45f), glow.copy(alpha = 0.10f), Color.Transparent),
                        center = Offset(size.width * 0.5f, size.height * 1.05f),
                        radius = size.height * 0.85f,
                    ),
                )
                drawRect(
                    Brush.radialGradient(
                        listOf(glow.copy(alpha = 0.18f), Color.Transparent),
                        center = Offset(size.width * 0.1f, 0f),
                        radius = size.width,
                    ),
                )
            }.pointerInput(stories) {
                detectTapGestures(
                    onPress = {
                        held = true
                        tryAwaitRelease()
                        held = false
                    },
                    onTap = { at ->
                        val forward = at.x > size.width / 3f
                        scope.launch { go(if (forward) index + 1 else index - 1) }
                    },
                )
            },
    ) {
        Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
            Row(
                Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                stories.indices.forEach { n ->
                    val fill =
                        when {
                            n < index -> 1f
                            n == index -> progress.value
                            else -> 0f
                        }
                    Box(
                        Modifier
                            .weight(1f)
                            .height(3.dp)
                            .clip(CircleShape)
                            .background(Color.White.copy(alpha = 0.25f)),
                    ) {
                        Box(Modifier.fillMaxWidth(fill).height(3.dp).background(Color.White))
                    }
                }
            }
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "Spotify Wrapped",
                    color = Color.White,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.weight(1f),
                )
                Icon(
                    SimpIcons.Close,
                    contentDescription = "Close",
                    tint = Color.White,
                    modifier =
                        Modifier
                            .size(36.dp)
                            .clip(CircleShape)
                            .clickable(onClick = onClose)
                            .padding(8.dp),
                )
            }
            AnimatedContent(
                targetState = index,
                transitionSpec = {
                    (fadeIn(tween(320)) + slideInVertically(tween(420)) { it / 12 }) togetherWith fadeOut(tween(180))
                },
                label = "wrappedStory",
                modifier = Modifier.weight(1f),
            ) { shown ->
                val page = stories[shown.coerceIn(0, stories.lastIndex)]
                StoryPage(page, accent = page.accent?.let { Color(it) } ?: accent)
            }
            story.song?.let { SongPill(it) }
        }
    }
}

@Composable
private fun StoryPage(
    story: SpotifyWrappedApi.Story,
    accent: Color,
) {
    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp, vertical = 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
    ) {
        for (block in story.blocks) {
            when (block) {
                is SpotifyWrappedApi.Block.Count -> {
                    CountUp(block.value, accent, Modifier.align(Alignment.CenterHorizontally))
                }

                is SpotifyWrappedApi.Block.Line -> {
                    StoryLine(
                        block,
                        accent,
                        Modifier.align(if (block.centered) Alignment.CenterHorizontally else Alignment.Start),
                    )
                }

                is SpotifyWrappedApi.Block.Row -> {
                    StoryRow(block, accent)
                }

                is SpotifyWrappedApi.Block.Covers -> {
                    StoryCovers(block.urls, Modifier.align(Alignment.CenterHorizontally))
                }
            }
        }
    }
}

private fun sizeOf(style: Int) =
    when (style) {
        1 -> 52.sp
        2 -> 44.sp
        3 -> 36.sp
        4 -> 28.sp
        5 -> 22.sp
        6 -> 19.sp
        7 -> 16.sp
        8 -> 15.sp
        else -> 13.sp
    }

@Composable
private fun StoryLine(
    line: SpotifyWrappedApi.Block.Line,
    accent: Color,
    modifier: Modifier = Modifier,
) {
    val color = line.color?.let { Color(it) } ?: accent
    val size = sizeOf(line.style)
    val box = line.box
    Text(
        line.text,
        color = color,
        fontSize = size,
        lineHeight = size * 1.1f,
        fontWeight = FontWeight(line.weight.coerceIn(100, 900)),
        textAlign = if (line.centered) TextAlign.Center else TextAlign.Start,
        style =
            TextStyle(
                shadow = if (box == null) Shadow(Color.Black.copy(alpha = 0.55f), blurRadius = 18f) else null,
            ),
        modifier =
            modifier.then(
                if (box != null) {
                    Modifier
                        .clip(RoundedCornerShape(box.radius.dp))
                        .background(Color(box.color))
                        .padding(horizontal = box.horizontal.dp, vertical = box.vertical.dp)
                } else {
                    Modifier
                },
            ),
    )
}

@Composable
private fun StoryRow(
    row: SpotifyWrappedApi.Block.Row,
    accent: Color,
) {
    val box = row.box
    Row(
        Modifier
            .fillMaxWidth()
            .then(
                if (box != null) {
                    Modifier
                        .clip(RoundedCornerShape(box.radius.dp))
                        .background(Color(box.color))
                        .padding(horizontal = box.horizontal.dp, vertical = (box.vertical + 4).dp)
                } else {
                    Modifier
                },
            ),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(row.rank, color = accent, fontSize = 22.sp, textAlign = TextAlign.Center, modifier = Modifier.width(32.dp))
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(
                row.name,
                color = accent,
                fontSize = 19.sp,
                lineHeight = 21.sp,
                fontWeight = FontWeight.ExtraBold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            row.detail?.let {
                Text(it, color = accent, fontSize = 15.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
private fun StoryCovers(
    urls: List<String>,
    modifier: Modifier = Modifier,
) {
    if (urls.size == 1) {
        AsyncImage(
            model = urls.first(),
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = modifier.size(220.dp).clip(RoundedCornerShape(12.dp)),
        )
        return
    }
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        urls.take(4).forEach { url ->
            AsyncImage(
                model = url,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.size(72.dp).clip(RoundedCornerShape(8.dp)),
            )
        }
    }
}

/** Groups thousands with commas: 12345 -> "12,345". */
internal fun groupDigits(value: Long): String {
    val digits = kotlin.math.abs(value).toString()
    val grouped = digits.reversed().chunked(3).joinToString(",").reversed()
    return if (value < 0) "-$grouped" else grouped
}

@Composable
private fun CountUp(
    value: Long,
    accent: Color,
    modifier: Modifier = Modifier,
) {
    val shown = remember(value) { Animatable(0f) }
    LaunchedEffect(value) {
        shown.animateTo(value.toFloat(), tween(1_800, easing = FastOutSlowInEasing))
    }
    Text(
        groupDigits(shown.value.toLong()),
        color = accent,
        fontSize = 68.sp,
        lineHeight = 72.sp,
        fontWeight = FontWeight.ExtraBold,
        modifier = modifier,
    )
}

@Composable
private fun SongPill(song: SpotifyWrappedApi.Song) {
    Row(
        Modifier
            .padding(horizontal = 16.dp, vertical = 12.dp)
            .fillMaxWidth()
            .clip(RoundedCornerShape(50))
            .background(Color.White.copy(alpha = 0.12f))
            .padding(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AsyncImage(
            model = song.cover,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier.size(40.dp).clip(CircleShape),
        )
        Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
            Text(
                song.name,
                color = Color.White,
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                song.artist,
                color = Color.White.copy(alpha = 0.7f),
                fontSize = 13.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

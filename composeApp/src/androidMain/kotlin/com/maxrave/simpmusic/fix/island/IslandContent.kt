/*
 * SimpMusic Fix - a personal build of SimpMusic (GPL-3.0).
 */

package com.maxrave.simpmusic.fix.island

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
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
import com.maxrave.simpmusic.ui.icon.Pause
import com.maxrave.simpmusic.ui.icon.PlayArrow
import com.maxrave.simpmusic.ui.icon.SimpIcons
import com.maxrave.simpmusic.ui.icon.SkipNext
import com.maxrave.simpmusic.ui.icon.SkipPrevious
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private val ACCENT = Color(0xFF8AB4F8)

private fun clock(ms: Long): String {
    val total = (ms / 1000).coerceAtLeast(0)
    val m = total / 60
    val s = total % 60
    return "$m:${s.toString().padStart(2, '0')}"
}

@Composable
internal fun IslandContent(
    handler: MediaPlayerHandler,
    geometry: IslandGeometry,
    expanded: Boolean,
    scope: CoroutineScope,
    onTap: () -> Unit,
    onLongPress: () -> Unit,
) {
    val now by handler.nowPlayingState.collectAsState()
    val control by handler.controlState.collectAsState()
    var position by remember { mutableLongStateOf(0L) }
    LaunchedEffect(Unit) {
        while (true) {
            position = runCatching { handler.getProgress() }.getOrDefault(position)
            delay(500)
        }
    }
    val song = now.songEntity
    val track = now.track
    val title = song?.title ?: track?.title ?: ""
    val artist = (song?.artistName ?: track?.artists?.toListName()).orEmpty().joinToString(", ")
    val cover = song?.thumbnails ?: track?.thumbnails?.lastOrNull()?.url
    val durationMs = ((track?.durationSeconds ?: song?.durationSeconds ?: 0) * 1000L)

    val gestures =
        Modifier.pointerInput(Unit) {
            detectTapGestures(onTap = { onTap() }, onLongPress = { onLongPress() })
        }

    if (!expanded) {
        Row(
            modifier =
                Modifier
                    .width(geometry.compactWidthDp.dp)
                    .height(geometry.compactHeightDp.dp)
                    .clip(RoundedCornerShape(50))
                    .background(Color.Black)
                    .then(gestures),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // Left side: the cover.
            Box(Modifier.width(IslandGeometry.SIDE_DP.dp).fillMaxHeight().padding(start = 6.dp), contentAlignment = Alignment.CenterStart) {
                AsyncImage(
                    model = cover,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.size((geometry.compactHeightDp - 10f).coerceAtMost(26f).dp).clip(CircleShape),
                )
            }
            // The camera hole sits here.
            Spacer(Modifier.width(geometry.gapDp.dp))
            // Right side: equaliser and elapsed time.
            Row(
                Modifier.width(IslandGeometry.SIDE_DP.dp).fillMaxHeight().padding(end = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.End,
            ) {
                Equalizer(playing = control.isPlaying)
                Spacer(Modifier.width(6.dp))
                Text(clock(position), color = Color.White, fontSize = 11.sp, maxLines = 1)
            }
        }
    } else {
        Column(
            modifier =
                Modifier
                    .width(geometry.expandedWidthDp.dp)
                    .clip(RoundedCornerShape(28.dp))
                    .background(Color.Black)
                    .then(gestures)
                    .padding(horizontal = 16.dp, vertical = 14.dp),
        ) {
            // Leave room for the camera hole above the content.
            Spacer(Modifier.height((geometry.holeHeightDp * 0.6f).coerceAtLeast(0f).dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                AsyncImage(
                    model = cover,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.size(48.dp).clip(RoundedCornerShape(10.dp)),
                )
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        title,
                        color = Color.White,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        artist,
                        color = Color.White.copy(alpha = 0.65f),
                        fontSize = 13.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Equalizer(playing = control.isPlaying)
            }
            Spacer(Modifier.height(12.dp))
            val fraction = if (durationMs > 0) (position.toFloat() / durationMs).coerceIn(0f, 1f) else 0f
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(4.dp)
                    .clip(CircleShape)
                    .background(Color.White.copy(alpha = 0.2f)),
            ) {
                Box(Modifier.fillMaxWidth(fraction).height(4.dp).background(Color.White))
            }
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
                IconButton(onClick = { scope.launch { handler.onPlayerEvent(PlayerEvent.Previous) } }) {
                    Icon(SimpIcons.SkipPrevious, contentDescription = "Previous", tint = Color.White)
                }
                IconButton(
                    onClick = { scope.launch { handler.onPlayerEvent(PlayerEvent.PlayPause) } },
                    modifier = Modifier.size(52.dp).clip(CircleShape).background(Color.White),
                ) {
                    Icon(
                        if (control.isPlaying) SimpIcons.Pause else SimpIcons.PlayArrow,
                        contentDescription = if (control.isPlaying) "Pause" else "Play",
                        tint = Color.Black,
                    )
                }
                IconButton(onClick = { scope.launch { handler.onPlayerEvent(PlayerEvent.Next) } }) {
                    Icon(SimpIcons.SkipNext, contentDescription = "Next", tint = Color.White)
                }
            }
        }
    }
}

/** Three bars that bounce while music plays and rest low when paused. */
@Composable
private fun Equalizer(playing: Boolean) {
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
        Modifier.height(14.dp),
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
                    .background(ACCENT),
            )
        }
    }
}

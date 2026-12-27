/*
 * SimpMusic Fix - a personal build of SimpMusic (GPL-3.0).
 *
 * On the Now Playing screen of a live stream: "Now in stream: <song> — <artist>" with a
 * Studio/Live badge, its current lyric line (synced to the stream with Shazam's offset), an
 * Identify song button, and the songs identified in this stream so far (tap one to search for it).
 * Each song has a heart, Add to playlist (and Play in the history) for the original track.
 * The stream stays the item that plays.
 */

package com.maxrave.simpmusic.fix.recognize

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import com.maxrave.domain.data.player.LiveStreamRegistry
import kotlinx.coroutines.delay
import kotlinx.datetime.toLocalDateTime

private val BADGE_STUDIO = Color(0xFF5B8DEF)
private val BADGE_LIVE = Color(0xFFE5484D)
private val BADGE_TRANSCRIBED = Color(0xFFB58CFF)

/** The live-stream line under the artist: "Live · 1 h 05 m" or "Live ended · streamed for 2 h 13 m". */
@Composable
fun LiveCaptionLine(
    videoId: String?,
    color: Color,
    modifier: Modifier = Modifier,
) {
    val liveIds by LiveStreamRegistry.liveVideoIds.collectAsState()
    val states by StreamRecognition.states.collectAsState()
    val info by com.maxrave.domain.utils.FixLiveInfo.info.collectAsState()
    var now by remember { mutableLongStateOf(currentMs()) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(30_000)
            now = currentMs()
        }
    }
    val live = videoId != null && videoId in liveIds
    // Read so the line updates as these change.
    states.size
    info.size
    val caption = StreamRecognition.liveCaption(videoId, live, now) ?: return
    Text(
        caption,
        color = color,
        fontSize = 12.sp,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier,
    )
}

/** "Streamed live · 2 h" for a queue or history row whose broadcast has ended, else null. */
@Composable
fun rememberStreamedCaption(videoId: String?): String? {
    if (videoId == null) return null
    val states by StreamRecognition.states.collectAsState()
    return states[videoId]?.ended?.let { StreamRecognition.streamedCaption(videoId) }
}

internal fun currentMs(): Long = kotlin.time.Clock.System.now().toEpochMilliseconds()

@Composable
private fun Badge(
    text: String,
    color: Color,
) {
    Box(
        Modifier
            .clip(RoundedCornerShape(6.dp))
            .background(color.copy(alpha = 0.22f))
            .padding(horizontal = 6.dp, vertical = 1.dp),
    ) {
        Text(text, color = color, fontSize = 10.5.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
    }
}

@Composable
private fun SmallButton(
    text: String,
    onClick: () -> Unit,
) {
    Box(
        Modifier
            .clip(RoundedCornerShape(50))
            .background(Color.White.copy(alpha = 0.14f))
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 6.dp),
    ) {
        Text(text, color = Color.White, fontSize = 12.5.sp, fontWeight = FontWeight.Medium, maxLines = 1)
    }
}

/** Local wall time of an identification, HH:mm. */
private fun clockOf(ms: Long): String {
    val at = kotlin.time.Instant.fromEpochMilliseconds(ms).toLocalDateTime(kotlinx.datetime.TimeZone.currentSystemDefault())
    return "${at.hour.toString().padStart(2, '0')}:${at.minute.toString().padStart(2, '0')}"
}

@Composable
fun StreamNowCard(
    videoId: String?,
    onSearch: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    videoId ?: return
    val liveIds by LiveStreamRegistry.liveVideoIds.collectAsState()
    val states by StreamRecognition.states.collectAsState()
    val live = videoId in liveIds
    val st = states[videoId]
    if (!live && st?.ended == null) return
    var pos by remember { mutableStateOf<Long?>(null) }
    val track = st?.current?.takeIf { live }
    LaunchedEffect(videoId, track?.key) {
        if (track == null) return@LaunchedEffect
        while (true) {
            pos = StreamRecognition.positionMs(videoId)
            delay(200)
        }
    }
    var showHistory by remember { mutableStateOf(false) }
    var showPlain by remember { mutableStateOf(false) }
    Column(
        modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(Color.White.copy(alpha = 0.07f))
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (!live) {
            // The broadcast has ended: only its length and what was heard.
            LiveCaptionLine(videoId, Color.White.copy(alpha = 0.85f))
        } else {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    FixText.nowInStream,
                    color = Color.White.copy(alpha = 0.6f),
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.weight(1f),
                )
                when {
                    track == null -> {}
                    track.lyricsKind == StreamLyricsKind.TRANSCRIBED -> Badge(FixText.transcribed, BADGE_TRANSCRIBED)
                    track.live -> Badge(FixText.liveVersion, BADGE_LIVE)
                    else -> Badge(FixText.studio, BADGE_STUDIO)
                }
            }
            if (track != null) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    AsyncImage(
                        model = track.cover,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.size(40.dp).clip(RoundedCornerShape(8.dp)).background(Color.White.copy(alpha = 0.1f)),
                    )
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            track.title,
                            color = Color.White,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            track.artist,
                            color = Color.White.copy(alpha = 0.7f),
                            fontSize = 13.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    // Like / add the ORIGINAL track (matched on YouTube Music), not the stream.
                    RecognizedSaveButtons(
                        query = track.toQuery(),
                        tint = Color.White.copy(alpha = 0.85f),
                        eager = true,
                        onSearch = onSearch,
                    )
                }
                val line = StreamRecognition.lineAt(track, pos)
                when {
                    line != null ->
                        Crossfade(targetState = line.text, animationSpec = tween(250), label = "streamLine") { text ->
                            Text(
                                if (line.transcribed) "≈ $text" else text,
                                color = Color.White,
                                fontSize = 15.sp,
                                fontWeight = FontWeight.Medium,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    track.lyricsKind == StreamLyricsKind.SEARCHING ->
                        Text(FixText.searchingLyrics, color = Color.White.copy(alpha = 0.5f), fontSize = 12.5.sp)
                    track.lyricsKind == StreamLyricsKind.PLAIN ->
                        Text(
                            FixText.plainLyrics + if (showPlain) " ▲" else " ▼",
                            color = Color.White.copy(alpha = 0.7f),
                            fontSize = 12.5.sp,
                            modifier = Modifier.clickable { showPlain = !showPlain },
                        )
                    track.lyricsKind == StreamLyricsKind.NONE ->
                        Text(FixText.noLyrics, color = Color.White.copy(alpha = 0.5f), fontSize = 12.5.sp)
                    else -> {}
                }
                if (track.lyricsKind == StreamLyricsKind.TRANSCRIBED) {
                    Text(FixText.transcribedHint, color = BADGE_TRANSCRIBED.copy(alpha = 0.8f), fontSize = 11.sp)
                }
                AnimatedVisibility(showPlain && track.lyricsKind == StreamLyricsKind.PLAIN) {
                    Text(
                        track.lyrics.orEmpty().joinToString("\n") { com.maxrave.simpmusic.fix.lyrics.parseTimedLine(it.words, 0, 0).text },
                        color = Color.White.copy(alpha = 0.85f),
                        fontSize = 13.sp,
                    )
                }
            } else {
                Text(
                    when (st?.status) {
                        StreamStatus.IDENTIFYING -> FixText.identifying
                        StreamStatus.CHECKING -> FixText.checking
                        StreamStatus.WAITING_AUDIO -> FixText.waitingAudio
                        else -> FixText.noSongYet
                    },
                    color = Color.White.copy(alpha = 0.7f),
                    fontSize = 13.sp,
                )
            }
            st?.message?.let { Text(it, color = Color(0xFFFFB86B), fontSize = 12.sp) }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val busy = st?.status == StreamStatus.IDENTIFYING || st?.status == StreamStatus.CHECKING
                SmallButton(if (busy) FixText.identifying else FixText.identify) {
                    if (!busy) StreamRecognition.identify(videoId, manual = true)
                }
                val n = st?.history?.size ?: 0
                if (n > 0) {
                    SmallButton("${FixText.history} ($n)" + if (showHistory) " ▲" else " ▼") { showHistory = !showHistory }
                }
                Spacer(Modifier.weight(1f))
                LiveCaptionLine(videoId, Color.White.copy(alpha = 0.55f))
            }
        }
        val history = st?.history.orEmpty()
        AnimatedVisibility(showHistory && history.isNotEmpty() || (!live && history.isNotEmpty())) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                if (!live) Text(FixText.history, color = Color.White.copy(alpha = 0.6f), fontSize = 11.5.sp)
                Text(FixText.tapToSearch, color = Color.White.copy(alpha = 0.4f), fontSize = 11.sp)
                history.take(50).forEach { h ->
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .clickable { onSearch("${h.title} ${h.artist}".trim()) }
                            .padding(vertical = 1.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(clockOf(h.atMs), color = Color.White.copy(alpha = 0.5f), fontSize = 12.sp, modifier = Modifier.width(44.dp))
                        Text(
                            "${h.title} — ${h.artist}",
                            color = Color.White,
                            fontSize = 13.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        if (h.live) {
                            Spacer(Modifier.width(6.dp))
                            Badge(FixText.liveVersion, BADGE_LIVE)
                        }
                        RecognizedSaveButtons(
                            query = h.toQuery(),
                            tint = Color.White.copy(alpha = 0.75f),
                            showPlay = true,
                            iconSize = 17.dp,
                            buttonSize = 30.dp,
                            onSearch = onSearch,
                        )
                    }
                }
            }
        }
        Spacer(Modifier.height(2.dp))
    }
}

/*
 * SimpMusic Fix - a personal build of SimpMusic (GPL-3.0).
 */

package com.maxrave.simpmusic.fix.genre

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.maxrave.domain.data.model.genre.SongGenre
import com.maxrave.domain.repository.SongRepository
import com.maxrave.logger.Logger
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import org.koin.compose.koinInject

const val GENRE_TAG = "Fix/Genres"

/** One genre as a small coloured hashtag pill. */
@Composable
fun GenreHashtagChip(
    genre: SongGenre,
    selected: Boolean = false,
    count: Int? = null,
    onClick: (() -> Unit)? = null,
) {
    val color = GenreColors.of(genre.id)
    Text(
        text = GenreColors.hashtag(genre.label) + (count?.let { "  $it" } ?: ""),
        color = if (selected) Color(0xFF121212) else color,
        fontSize = 12.sp,
        fontWeight = FontWeight.SemiBold,
        maxLines = 1,
        modifier =
            Modifier
                .clip(RoundedCornerShape(50))
                .background(if (selected) color else color.copy(alpha = 0.16f))
                .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
                .padding(horizontal = 10.dp, vertical = 4.dp),
    )
}

/**
 * The genres of [videoId] as hashtags, for the Now Playing screen. Looks them up from YouTube when
 * the song has none stored yet (as the song's Info sheet does), so it works with local tracking off.
 */
@Composable
fun NowPlayingGenreHashtags(
    videoId: String?,
    onOpenGenre: (SongGenre) -> Unit,
    modifier: Modifier = Modifier,
) {
    val songRepository = koinInject<SongRepository>()
    val genres by remember(videoId) {
        videoId?.takeIf { it.isNotBlank() }?.let { songRepository.getSongGenres(it) } ?: flowOf(null)
    }.collectAsState(null)
    var failed by remember(videoId) { mutableStateOf(false) }
    // null: not tried yet, true: looking in Spotify/MusicBrainz/Deezer, false: done.
    var searching by remember(videoId) { mutableStateOf<Boolean?>(null) }
    LaunchedEffect(videoId) {
        if (videoId.isNullOrBlank()) return@LaunchedEffect
        val ok = runCatching { songRepository.lookUpGenres(videoId) }.getOrDefault(false)
        failed = !ok
        if (!ok) Logger.w(GENRE_TAG, "lookup for $videoId gave nothing (no song row yet, offline, or YouTube refused)")
        val stored = runCatching { songRepository.getSongGenres(videoId).first() }.getOrNull()
        if (stored.isNullOrEmpty()) {
            Logger.i(GENRE_TAG, "YouTube has no genres for $videoId; asking Spotify, MusicBrainz, Deezer")
            searching = true
            runCatching { GenreFallback.fill(videoId) }
                .onFailure { Logger.w(GENRE_TAG, "fallback failed: ${it::class.simpleName}: ${it.message}") }
            searching = false
        }
    }
    LaunchedEffect(videoId, genres) {
        genres?.let { Logger.i(GENRE_TAG, "$videoId has ${it.size} genres") }
    }
    val shown = genres
    Row(
        modifier = modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 20.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        when {
            !shown.isNullOrEmpty() -> {
                shown.forEach { genre -> GenreHashtagChip(genre, onClick = { onOpenGenre(genre) }) }
            }

            searching == true -> {
                Text("Looking for genre tags…", color = Color.White.copy(alpha = 0.5f), fontSize = 11.sp)
            }

            shown != null && searching == false -> {
                Text("No genre tags found for this song", color = Color.White.copy(alpha = 0.5f), fontSize = 11.sp)
            }

            failed && searching == false -> {
                Text("Genre tags unavailable right now", color = Color.White.copy(alpha = 0.5f), fontSize = 11.sp)
            }

            else -> {}
        }
    }
}

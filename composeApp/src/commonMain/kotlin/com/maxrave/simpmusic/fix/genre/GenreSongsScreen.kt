/*
 * SimpMusic Fix - a personal build of SimpMusic (GPL-3.0).
 */

package com.maxrave.simpmusic.fix.genre

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavController
import coil3.compose.AsyncImage
import com.maxrave.domain.data.entities.SongEntity
import com.maxrave.simpmusic.ui.component.RippleIconButton
import com.maxrave.simpmusic.ui.icon.ArrowBackIosNew
import com.maxrave.simpmusic.ui.icon.SimpIcons
import com.maxrave.simpmusic.ui.theme.typo
import org.koin.compose.viewmodel.koinViewModel

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GenreSongsScreen(
    genreId: String?,
    paddingValues: PaddingValues,
    navController: NavController,
    viewModel: GenreSongsViewModel = koinViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val onSurface = MaterialTheme.colorScheme.onSurface
    LaunchedEffect(genreId) { viewModel.start(genreId) }
    LaunchedEffect(Unit) { com.maxrave.simpmusic.fix.FixNew.markSeen(com.maxrave.simpmusic.fix.FixNew.GENRES) }

    Column(Modifier.fillMaxSize()) {
        TopAppBar(
            title = {
                val selected = state.genres.find { it.genre.id == state.selectedId }?.genre
                Column {
                    Text(
                        text = selected?.let { GenreColors.hashtag(it.label) } ?: "Genre tags",
                        style = typo().titleMedium,
                    )
                    selected?.let {
                        Text(
                            text = "source: ${GenreFallback.sourceOf(it)}",
                            style = typo().bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            },
            navigationIcon = {
                Box(Modifier.padding(horizontal = 5.dp)) {
                    RippleIconButton(SimpIcons.ArrowBackIosNew, Modifier.size(32.dp), true, tint = onSurface) {
                        navController.navigateUp()
                    }
                }
            },
        )
        OutlinedTextField(
            value = state.query,
            onValueChange = viewModel::search,
            singleLine = true,
            placeholder = { Text("Search #tags, songs or artists") },
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
        )
        Spacer(Modifier.height(10.dp))
        if (state.genres.isNotEmpty()) {
            LazyRow(
                contentPadding = PaddingValues(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                items(state.genres, key = { it.genre.id }) { item ->
                    GenreHashtagChip(
                        genre = item.genre,
                        selected = item.genre.id == state.selectedId,
                        count = item.songs,
                        onClick = { viewModel.select(item.genre.id) },
                    )
                }
            }
        }
        Text(
            text =
                buildString {
                    append("${state.songsWithGenres} of ${state.totalSongs} saved songs have genre tags")
                    if (!state.localTracking) append(" · Local tracking is off")
                },
            style = typo().bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
        )
        Row(Modifier.padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = viewModel::fillMissing, enabled = state.filling == null) {
                Text(state.filling?.let { "Looking up… $it left" } ?: "Fill in missing tags (50 recent songs)")
            }
        }
        if (!state.loading && state.songs.isEmpty()) {
            Text(
                text =
                    if (state.songsWithGenres == 0) {
                        "No genre tags yet. Tags are saved for a song when you open it in Now Playing, when " +
                            "Local tracking is on (Settings › Listening history › Local tracking listening history), " +
                            "or with \"Fill in missing tags\" above."
                    } else {
                        "No songs match this filter."
                    },
                style = typo().bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(24.dp),
            )
        }
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(bottom = paddingValues.calculateBottomPadding() + 16.dp),
        ) {
            items(state.songs, key = { it.videoId }) { song ->
                GenreSongRow(song, onClick = { viewModel.play(song.videoId) }, onGenre = { viewModel.select(it) })
            }
        }
    }
}

@Composable
private fun GenreSongRow(
    song: SongEntity,
    onClick: () -> Unit,
    onGenre: (String) -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AsyncImage(
            model = song.thumbnails,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier =
                Modifier
                    .size(48.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant),
        )
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(song.title, style = typo().titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                song.artistName.orEmpty().joinToString(", "),
                style = typo().bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val genres = song.genres.orEmpty()
            if (genres.isNotEmpty()) {
                Spacer(Modifier.height(4.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    genres.take(3).forEach { g -> GenreHashtagChip(g, onClick = { onGenre(g.id) }) }
                }
            }
        }
    }
}

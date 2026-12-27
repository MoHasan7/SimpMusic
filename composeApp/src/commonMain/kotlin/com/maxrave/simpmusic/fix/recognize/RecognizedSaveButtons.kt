/*
 * SimpMusic Fix - a personal build of SimpMusic (GPL-3.0).
 *
 * Heart (Like -> Liked songs), Add to playlist (the app's own add-to-playlist sheet, YouTube
 * playlists included when signed in) and optional Play for a song Shazam recognized. They act on
 * the original track matched on YouTube Music (RecognizedSave), never on the live stream. A weak
 * match is shown first (cover + title) and used only after "Use this song".
 */

package com.maxrave.simpmusic.fix.recognize

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import com.maxrave.domain.data.entities.SongEntity
import com.maxrave.domain.data.model.searchResult.playlists.PlaylistsResult
import com.maxrave.domain.repository.LocalPlaylistRepository
import com.maxrave.domain.repository.PlaylistRepository
import com.maxrave.domain.utils.collectLatestResource
import com.maxrave.logger.Logger
import com.maxrave.simpmusic.ui.component.AddToPlaylistModalBottomSheet
import com.maxrave.simpmusic.ui.icon.Favorite
import com.maxrave.simpmusic.ui.icon.FavoriteBorder
import com.maxrave.simpmusic.ui.icon.PlayArrow
import com.maxrave.simpmusic.ui.icon.PlaylistAdd
import com.maxrave.simpmusic.ui.icon.SimpIcons
import kotlinx.coroutines.launch
import multiplatform.network.cmptoast.ToastDuration
import multiplatform.network.cmptoast.ToastGravity
import multiplatform.network.cmptoast.showToast
import org.koin.compose.koinInject
import simpmusic.composeapp.generated.resources.Res
import simpmusic.composeapp.generated.resources.added_to_playlist
import simpmusic.composeapp.generated.resources.added_to_youtube_playlist
import simpmusic.composeapp.generated.resources.error

private val HEART_RED = Color(0xFFFF4D6D)

internal fun fixToast(message: String) {
    runCatching { showToast(message = message, duration = ToastDuration.Short, gravity = ToastGravity.Bottom) }
}

private enum class SaveAction { LIKE, PLAYLIST, PLAY }

@Composable
fun RecognizedSaveButtons(
    query: RecognizedQuery,
    tint: Color,
    modifier: Modifier = Modifier,
    /** Match right away (the song on screen now); rows only use a match made before, until tapped. */
    eager: Boolean = false,
    showPlay: Boolean = false,
    iconSize: Dp = 20.dp,
    buttonSize: Dp = 36.dp,
    /** "Search instead" in the weak-match dialog. */
    onSearch: ((String) -> Unit)? = null,
    /** After Play started (the Search sheet closes itself). */
    onPlayed: () -> Unit = {},
) {
    val scope = rememberCoroutineScope()
    val cache by RecognizedSave.cache.collectAsState()
    val match = RecognizedSave.cachedIn(cache, query)
    var busy by remember { mutableStateOf<SaveAction?>(null) }
    var confirm by remember { mutableStateOf<Pair<SaveAction, SavedMatch>?>(null) }
    var sheetFor by remember { mutableStateOf<SongEntity?>(null) }

    if (eager) {
        LaunchedEffect(query.nameKey, query.shazamKey) {
            if (RecognizedSave.cached(query) == null) RecognizedSave.resolve(query)
        }
    }
    val liked by remember(match?.videoId) {
        match?.let { RecognizedSave.likedFlow(it.videoId) } ?: kotlinx.coroutines.flow.flowOf(false)
    }.collectAsState(false)

    fun perform(
        action: SaveAction,
        m: SavedMatch,
    ) {
        scope.launch {
            when (action) {
                SaveAction.LIKE -> {
                    val now = !RecognizedSave.isLiked(m.videoId)
                    if (RecognizedSave.setLiked(m, now)) {
                        fixToast(if (now) FixText.addedToLiked(m.track.title) else FixText.removedFromLiked(m.track.title))
                    } else {
                        fixToast(FixText.saveFailed)
                    }
                }
                SaveAction.PLAYLIST -> {
                    val song = RecognizedSave.ensureSong(m.track)
                    if (song == null) fixToast(FixText.saveFailed) else sheetFor = song
                }
                SaveAction.PLAY -> {
                    RecognizedSave.play(m)
                    onPlayed()
                }
            }
        }
    }

    fun tap(action: SaveAction) {
        if (busy != null) return
        scope.launch {
            busy = action
            val m = RecognizedSave.resolve(query)
            busy = null
            when {
                m == null -> {
                    Logger.i(RECOGNIZE_TAG, "${action.name.lowercase()} tapped for ${query.label}: no YouTube Music match")
                    fixToast(FixText.noYtMatch)
                }
                m.needsConfirm -> confirm = action to m
                else -> perform(action, m)
            }
        }
    }

    Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(0.dp)) {
        IconButton(onClick = { tap(SaveAction.LIKE) }, modifier = Modifier.size(buttonSize)) {
            if (busy == SaveAction.LIKE) {
                CircularProgressIndicator(Modifier.size(iconSize - 4.dp), color = tint, strokeWidth = 2.dp)
            } else {
                Icon(
                    if (liked) SimpIcons.Favorite else SimpIcons.FavoriteBorder,
                    contentDescription = if (liked) FixText.unlikeSong else FixText.likeSong,
                    tint = if (liked) HEART_RED else tint,
                    modifier = Modifier.size(iconSize),
                )
            }
        }
        IconButton(onClick = { tap(SaveAction.PLAYLIST) }, modifier = Modifier.size(buttonSize)) {
            if (busy == SaveAction.PLAYLIST) {
                CircularProgressIndicator(Modifier.size(iconSize - 4.dp), color = tint, strokeWidth = 2.dp)
            } else {
                Icon(SimpIcons.PlaylistAdd, contentDescription = FixText.addToPlaylist, tint = tint, modifier = Modifier.size(iconSize))
            }
        }
        if (showPlay) {
            IconButton(onClick = { tap(SaveAction.PLAY) }, modifier = Modifier.size(buttonSize)) {
                if (busy == SaveAction.PLAY) {
                    CircularProgressIndicator(Modifier.size(iconSize - 4.dp), color = tint, strokeWidth = 2.dp)
                } else {
                    Icon(SimpIcons.PlayArrow, contentDescription = FixText.playSong, tint = tint, modifier = Modifier.size(iconSize))
                }
            }
        }
    }

    confirm?.let { (action, m) ->
        MatchConfirmDialog(
            query = query,
            match = m,
            onUse = {
                confirm = null
                RecognizedSave.confirm(query, m)
                perform(action, m)
            },
            onSearch =
                onSearch?.let { s ->
                    {
                        confirm = null
                        s("${query.title} ${query.artist}".trim())
                    }
                },
            onDismiss = { confirm = null },
        )
    }

    sheetFor?.let { song ->
        RecognizedPlaylistSheet(song = song, onDismiss = { sheetFor = null })
    }
}

@Composable
fun MatchConfirmDialog(
    query: RecognizedQuery,
    match: SavedMatch,
    onUse: () -> Unit,
    onSearch: (() -> Unit)?,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(FixText.confirmTitle, fontSize = 18.sp) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(FixText.confirmBody(query.title, query.artist), fontSize = 13.5.sp)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    AsyncImage(
                        model = match.cover,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.size(56.dp).clip(RoundedCornerShape(8.dp)).background(Color.Gray.copy(alpha = 0.2f)),
                    )
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(match.track.title, fontWeight = FontWeight.SemiBold, fontSize = 15.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Text(match.artistText, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        val extra = listOfNotNull(match.track.album?.name?.takeIf { it.isNotBlank() }, match.track.duration?.takeIf { it.isNotBlank() })
                        if (extra.isNotEmpty()) Text(extra.joinToString(" · "), fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onUse) { Text(FixText.useThisSong) } },
        dismissButton = {
            Row {
                if (onSearch != null) TextButton(onClick = onSearch) { Text(FixText.searchInstead) }
                TextButton(onClick = onDismiss) { Text(FixText.cancel) }
            }
        },
    )
}

/** The app's own add-to-playlist sheet for the matched track (local playlists + YouTube playlists when signed in). */
@Composable
fun RecognizedPlaylistSheet(
    song: SongEntity,
    onDismiss: () -> Unit,
) {
    val localRepo = koinInject<LocalPlaylistRepository>()
    val playlistRepo = koinInject<PlaylistRepository>()
    val scope = rememberCoroutineScope()
    val local by remember { localRepo.getAllLocalPlaylists() }.collectAsState(emptyList())
    var youtube by remember { mutableStateOf<List<PlaylistsResult>>(emptyList()) }
    LaunchedEffect(Unit) {
        runCatching {
            playlistRepo.getLibraryPlaylist().collect { data -> youtube = data?.filter { it.browseId != "VLLM" }.orEmpty() }
        }.onFailure { Logger.w(RECOGNIZE_TAG, "YouTube playlists not loaded: ${it::class.simpleName}") }
    }
    AddToPlaylistModalBottomSheet(
        isBottomSheetVisible = true,
        listLocalPlaylist = local,
        listYouTubePlaylist = youtube,
        videoId = song.videoId,
        onClick = { playlist ->
            scope.launch {
                if (playlist.tracks?.contains(song.videoId) == true) {
                    fixToast(FixText.alreadyInPlaylist)
                    return@launch
                }
                val ok = org.jetbrains.compose.resources.getString(Res.string.added_to_playlist)
                val yt = org.jetbrains.compose.resources.getString(Res.string.added_to_youtube_playlist)
                val err = org.jetbrains.compose.resources.getString(Res.string.error)
                Logger.i(RECOGNIZE_TAG, "adding recognized song ${song.videoId} to local playlist ${playlist.id}")
                localRepo
                    .addTrackToLocalPlaylist(id = playlist.id, song = song, successMessage = ok, updatedYtMessage = yt, errorMessage = err)
                    .collectLatestResource(onSuccess = { fixToast(it ?: ok) }, onError = { fixToast(it) })
            }
        },
        onYTPlaylistClick = { playlist ->
            scope.launch {
                Logger.i(RECOGNIZE_TAG, "adding recognized song ${song.videoId} to YouTube playlist ${playlist.browseId}")
                val ok = org.jetbrains.compose.resources.getString(Res.string.added_to_youtube_playlist)
                localRepo
                    .addYouTubePlaylistItem(youtubePlaylistId = playlist.browseId, videoId = song.videoId)
                    .collectLatestResource(onSuccess = { fixToast(it ?: ok) }, onError = { fixToast(it) })
            }
        },
        onDismiss = onDismiss,
    )
}

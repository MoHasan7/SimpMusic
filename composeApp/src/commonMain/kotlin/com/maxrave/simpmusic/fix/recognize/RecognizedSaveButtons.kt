/*
 * SimpMusic Fix - a personal build of SimpMusic (GPL-3.0).
 *
 * Heart (Like -> Liked songs), Add to playlist (the app's own add-to-playlist sheet, YouTube
 * playlists included when signed in) and optional Play for a song Shazam recognized. They act on
 * the original track matched on YouTube Music (RecognizedSave), never on the live stream. Without a
 * confident match the picker ("Pick the song to save") lists the nearest results; only a failed
 * search is a toast, with its reason.
 */

package com.maxrave.simpmusic.fix.recognize

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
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
import com.maxrave.simpmusic.ui.icon.Search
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

internal enum class SaveAction { LIKE, PLAYLIST, PLAY }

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
    /** "Search instead" in the picker. */
    onSearch: ((String) -> Unit)? = null,
    /** After Play started (the Search sheet closes itself). */
    onPlayed: () -> Unit = {},
) {
    val scope = rememberCoroutineScope()
    val cache by RecognizedSave.cache.collectAsState()
    val match = RecognizedSave.cachedIn(cache, query)
    var busy by remember { mutableStateOf<SaveAction?>(null) }
    var picker by remember { mutableStateOf<Pair<SaveAction, MatchLookup>?>(null) }
    var sheetFor by remember { mutableStateOf<SongEntity?>(null) }

    if (eager) {
        LaunchedEffect(query.nameKey, query.shazamKey) {
            if (RecognizedSave.cached(query) == null) RecognizedSave.lookup(query)
        }
    }
    val liked by remember(match?.videoId) {
        match?.let { RecognizedSave.likedFlow(it.videoId) } ?: kotlinx.coroutines.flow.flowOf(false)
    }.collectAsState(false)

    fun perform(
        action: SaveAction,
        m: SavedMatch,
        fromPicker: Boolean,
    ) {
        scope.launch {
            when (action) {
                SaveAction.LIKE -> {
                    // From the picker the user asked to save this one: like it (never unlike).
                    val wasLiked = RecognizedSave.isLiked(m.videoId)
                    val now = if (fromPicker) true else !wasLiked
                    if (fromPicker && wasLiked) {
                        fixToast(FixText.alreadyLiked(m.track.title))
                    } else if (RecognizedSave.setLiked(m, now)) {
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
            val cachedNow = RecognizedSave.cached(query)
            val l = if (cachedNow != null) MatchLookup(cachedNow, emptyList(), null) else RecognizedSave.lookup(query)
            busy = null
            val m = l.match
            when {
                m != null -> perform(action, m, fromPicker = false)
                // Only a failed search is a toast, with its reason.
                l.failure != null -> {
                    Logger.i(RECOGNIZE_TAG, "${action.name.lowercase()} tapped for ${query.label}: search failed (${l.failure})")
                    fixToast(FixText.networkFailed(l.failure.take(120)))
                }
                else -> {
                    Logger.i(RECOGNIZE_TAG, "${action.name.lowercase()} tapped for ${query.label}: picker with ${l.candidates.size} candidates")
                    picker = action to l
                }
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

    picker?.let { (action, l) ->
        RecognizedPickerSheet(
            query = query,
            action = action,
            lookup = l,
            onPick = { m ->
                picker = null
                RecognizedSave.confirm(query, m)
                perform(action, m, fromPicker = true)
            },
            onSearch =
                onSearch?.let { s ->
                    {
                        picker = null
                        s(RecognizedSave.queriesFor(query).firstOrNull() ?: "${query.title} ${query.artist}".trim())
                    }
                },
            onDismiss = { picker = null },
        )
    }

    sheetFor?.let { song ->
        RecognizedPlaylistSheet(song = song, onDismiss = { sheetFor = null })
    }
}

/**
 * "Pick the song to save": the nearest YouTube Music results for a recognized song when none is a
 * sure match. Each row: cover, title, artist, length and a label (Original / Live / Cover / By X).
 * The pick is remembered for this Shazam result.
 */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
internal fun RecognizedPickerSheet(
    query: RecognizedQuery,
    action: SaveAction,
    lookup: MatchLookup,
    onPick: (SavedMatch) -> Unit,
    onSearch: (() -> Unit)?,
    onDismiss: () -> Unit,
) {
    val sheetState = androidx.compose.material3.rememberModalBottomSheetState(skipPartiallyExpanded = true)
    androidx.compose.material3.ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = Color(0xFF1C1C1E),
        contentColor = Color.White,
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 18.dp)
                .padding(bottom = 16.dp),
        ) {
            Text(
                if (action == SaveAction.PLAY) FixText.pickTitlePlay else FixText.pickTitle,
                color = Color.White,
                fontSize = 18.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(Modifier.height(6.dp))
            Text(FixText.pickBody(query.title, query.artist), color = Color.White.copy(alpha = 0.75f), fontSize = 13.5.sp)
            Spacer(Modifier.height(2.dp))
            Text(
                when (action) {
                    SaveAction.LIKE -> FixText.pickForLike
                    SaveAction.PLAYLIST -> FixText.pickForPlaylist
                    SaveAction.PLAY -> FixText.pickForPlay
                },
                color = Color.White.copy(alpha = 0.55f),
                fontSize = 12.sp,
            )
            Spacer(Modifier.height(10.dp))
            if (lookup.candidates.isEmpty()) {
                Text(FixText.noCandidates, color = Color.White.copy(alpha = 0.8f), fontSize = 14.sp, modifier = Modifier.padding(vertical = 14.dp))
            } else {
                androidx.compose.foundation.lazy.LazyColumn(
                    Modifier.fillMaxWidth().heightIn(max = 480.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    items(lookup.candidates.size) { i ->
                        val c = lookup.candidates[i]
                        CandidateRow(c, onClick = { onPick(c.match) })
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
                if (onSearch != null) {
                    TextButton(onClick = onSearch) {
                        Icon(SimpIcons.Search, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(FixText.searchInstead)
                    }
                }
                TextButton(onClick = onDismiss) { Text(FixText.cancel) }
            }
        }
    }
}

internal fun kindLabel(c: MatchCandidate): String =
    when (c.kind) {
        CandidateKind.ORIGINAL -> FixText.kindOriginal
        CandidateKind.LIVE -> FixText.kindLive
        CandidateKind.COVER -> FixText.kindCover
        CandidateKind.OTHER_ARTIST -> FixText.kindBy(c.artistText.ifBlank { c.match.artistText }) + if (c.live) " · " + FixText.kindLive else ""
    }

private fun kindColor(k: CandidateKind): Color =
    when (k) {
        CandidateKind.ORIGINAL -> Color(0xFF34C759)
        CandidateKind.LIVE -> Color(0xFFE5484D)
        CandidateKind.COVER -> Color(0xFFFF9F0A)
        CandidateKind.OTHER_ARTIST -> Color(0xFF64A8FF)
    }

@Composable
private fun CandidateRow(
    c: MatchCandidate,
    onClick: () -> Unit,
) {
    val m = c.match
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AsyncImage(
            model = m.cover,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier.size(52.dp).clip(RoundedCornerShape(8.dp)).background(Color.Gray.copy(alpha = 0.2f)),
        )
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(m.track.title, color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                listOfNotNull(
                    c.artistText.ifBlank { m.artistText }.takeIf { it.isNotBlank() },
                    m.track.duration?.takeIf { it.isNotBlank() },
                    if (m.track.album == null && m.track.videoType == "MUSIC_VIDEO_TYPE_OMV" || m.track.videoType == "MUSIC_VIDEO_TYPE_UGC") FixText.videoResult else null,
                ).joinToString(" · "),
                color = Color.White.copy(alpha = 0.7f),
                fontSize = 13.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.width(8.dp))
        val col = kindColor(c.kind)
        Text(
            kindLabel(c),
            color = col,
            fontSize = 11.5.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier =
                Modifier
                    .widthIn(max = 110.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(col.copy(alpha = 0.16f))
                    .padding(horizontal = 7.dp, vertical = 3.dp),
        )
    }
}

/**
 * The picker asked for from outside the app's screens (the island's "More options…"): the app's
 * root shows it as soon as SimpMusic is open (App.kt -> RecognizedPickerHost).
 */
object RecognizedPicker {
    data class Request(
        val query: RecognizedQuery,
        val like: Boolean = true,
    )

    val request = kotlinx.coroutines.flow.MutableStateFlow<Request?>(null)

    fun open(query: RecognizedQuery) {
        Logger.i(RECOGNIZE_TAG, "picker requested from the island for ${query.label}")
        request.value = Request(query)
    }
}

/** Shows [RecognizedPicker.request] (like). Lives at the app's root. */
@Composable
fun RecognizedPickerHost(onSearch: (String) -> Unit) {
    val req by RecognizedPicker.request.collectAsState()
    val r = req ?: return
    var lookup by remember(r) { mutableStateOf<MatchLookup?>(null) }
    LaunchedEffect(r) {
        val l = RecognizedSave.lookup(r.query)
        if (l.failure != null) {
            fixToast(FixText.networkFailed(l.failure.take(120)))
            RecognizedPicker.request.value = null
        } else {
            lookup = l
        }
    }
    val l = lookup ?: return
    val scope = rememberCoroutineScope()
    RecognizedPickerSheet(
        query = r.query,
        action = SaveAction.LIKE,
        lookup = if (l.match != null && l.candidates.isEmpty()) l.copy(candidates = listOf(MatchCandidate(l.match, CandidateKind.ORIGINAL, l.match.artistText, true))) else l,
        onPick = { m ->
            RecognizedPicker.request.value = null
            RecognizedSave.confirm(r.query, m)
            scope.launch {
                if (RecognizedSave.isLiked(m.videoId)) {
                    fixToast(FixText.alreadyLiked(m.track.title))
                } else if (RecognizedSave.setLiked(m, true)) {
                    fixToast(FixText.addedToLiked(m.track.title))
                } else {
                    fixToast(FixText.saveFailed)
                }
            }
        },
        onSearch = {
            RecognizedPicker.request.value = null
            onSearch(RecognizedSave.queriesFor(r.query).firstOrNull() ?: "${r.query.title} ${r.query.artist}".trim())
        },
        onDismiss = { RecognizedPicker.request.value = null },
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

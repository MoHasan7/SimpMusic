/*
 * SimpMusic Fix - a personal build of SimpMusic (GPL-3.0).
 */

package com.maxrave.simpmusic.fix.genre

import androidx.lifecycle.viewModelScope
import com.maxrave.common.Config
import com.maxrave.domain.data.entities.SongEntity
import com.maxrave.domain.data.model.genre.SongGenre
import com.maxrave.domain.manager.DataStoreManager
import com.maxrave.domain.mediaservice.handler.PlaylistType
import com.maxrave.domain.mediaservice.handler.QueueData
import com.maxrave.domain.repository.SongRepository
import com.maxrave.domain.utils.toArrayListTrack
import com.maxrave.domain.utils.toTrack
import com.maxrave.logger.Logger
import com.maxrave.simpmusic.viewModel.base.BaseViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class GenreCount(
    val genre: SongGenre,
    val songs: Int,
)

data class GenreSongsUiState(
    val loading: Boolean = true,
    /** Every genre found on the user's songs, most songs first. */
    val genres: List<GenreCount> = emptyList(),
    val selectedId: String? = null,
    val query: String = "",
    val songs: List<SongEntity> = emptyList(),
    val totalSongs: Int = 0,
    val songsWithGenres: Int = 0,
    val localTracking: Boolean = false,
    /** Songs still being looked up by "Fill in missing tags"; null when not running. */
    val filling: Int? = null,
)

/** The user's songs (every song the app has stored: played, liked, downloaded) filtered by a hashtag. */
class GenreSongsViewModel(
    private val songRepository: SongRepository,
    private val dataStoreManager: DataStoreManager,
) : BaseViewModel() {
    private val _state = MutableStateFlow(GenreSongsUiState())
    val state: StateFlow<GenreSongsUiState> = _state.asStateFlow()
    private var all: List<SongEntity> = emptyList()

    fun start(
        genreId: String?,
    ) {
        _state.update { it.copy(selectedId = genreId) }
        reload()
    }

    fun reload() {
        viewModelScope.launch {
            _state.update { it.copy(loading = true) }
            all = runCatching { songRepository.getAllSongs(SONG_LIMIT).first() }.getOrElse {
                Logger.e(GENRE_TAG, "reading songs failed: ${it.message}")
                emptyList()
            }
            val tracking = runCatching { dataStoreManager.localTrackingEnabled.first() == DataStoreManager.TRUE }.getOrDefault(false)
            val counts =
                all
                    .flatMap { song -> song.genres.orEmpty().distinctBy { it.id } }
                    .groupBy { it.id }
                    .map { (_, list) -> GenreCount(list.first(), list.size) }
                    .sortedByDescending { it.songs }
            Logger.i(
                GENRE_TAG,
                "library: ${all.size} songs, ${all.count { !it.genres.isNullOrEmpty() }} with genres, " +
                    "${all.count { it.genres == null }} never looked up, ${counts.size} distinct genres, tracking=$tracking",
            )
            _state.update {
                it.copy(
                    loading = false,
                    genres = counts,
                    totalSongs = all.size,
                    songsWithGenres = all.count { s -> !s.genres.isNullOrEmpty() },
                    localTracking = tracking,
                )
            }
            applyFilter()
        }
    }

    fun select(genreId: String?) {
        _state.update { it.copy(selectedId = if (it.selectedId == genreId) null else genreId) }
        applyFilter()
    }

    fun search(query: String) {
        _state.update { it.copy(query = query) }
        applyFilter()
    }

    private fun applyFilter() {
        val s = _state.value
        val q = s.query.trim().removePrefix("#").lowercase()
        val filtered =
            all.filter { song ->
                val genres = song.genres.orEmpty()
                val genreOk = s.selectedId == null || genres.any { it.id == s.selectedId }
                val queryOk =
                    q.isEmpty() ||
                        genres.any { g -> GenreColors.hashtag(g.label).removePrefix("#").contains(q) || g.label.lowercase().contains(q) } ||
                        song.title.lowercase().contains(q) ||
                        song.artistName.orEmpty().any { it.lowercase().contains(q) }
                genreOk && queryOk && (s.selectedId != null || q.isNotEmpty() || genres.isNotEmpty())
            }
        _state.update { it.copy(songs = filtered) }
    }

    /** Looks up genres for up to [FILL_LIMIT] recent songs that never had them looked up. */
    fun fillMissing() {
        if (_state.value.filling != null) return
        viewModelScope.launch {
            val missing = all.filter { it.genres.isNullOrEmpty() }.take(FILL_LIMIT)
            Logger.i(GENRE_TAG, "filling genres for ${missing.size} songs")
            var left = missing.size
            var ok = 0
            _state.update { it.copy(filling = left) }
            for (song in missing) {
                var found = runCatching { songRepository.lookUpGenres(song.videoId) }.getOrDefault(false)
                if (runCatching { songRepository.getSongGenres(song.videoId).first() }.getOrNull().isNullOrEmpty()) {
                    found = runCatching { GenreFallback.fill(song.videoId) }.getOrDefault(false)
                }
                if (found) ok++
                left--
                _state.update { it.copy(filling = left) }
            }
            Logger.i(GENRE_TAG, "fill done: $ok of ${missing.size} looked up")
            _state.update { it.copy(filling = null) }
            reload()
        }
    }

    fun play(videoId: String) {
        val list = _state.value.songs
        val song = list.find { it.videoId == videoId } ?: return
        val label =
            _state.value.genres
                .find { it.genre.id == _state.value.selectedId }
                ?.genre
                ?.label
        setQueueData(
            QueueData.Data(
                listTracks = list.toArrayListTrack(),
                firstPlayedTrack = song.toTrack(),
                playlistId = null,
                playlistName = label?.let { GenreColors.hashtag(it) } ?: "Genre tags",
                playlistType = PlaylistType.RADIO,
                continuation = null,
            ),
        )
        loadMediaItem(song.toTrack(), Config.PLAYLIST_CLICK, list.indexOf(song).coerceAtLeast(0))
    }

    companion object {
        private const val SONG_LIMIT = 5000
        private const val FILL_LIMIT = 50
    }
}

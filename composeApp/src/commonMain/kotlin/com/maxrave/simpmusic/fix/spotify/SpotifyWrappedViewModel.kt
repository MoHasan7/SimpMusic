@file:OptIn(kotlinx.coroutines.DelicateCoroutinesApi::class)

/*
 * SimpMusic Fix - a personal build of SimpMusic (GPL-3.0).
 */

package com.maxrave.simpmusic.fix.spotify

import androidx.compose.ui.text.intl.Locale
import androidx.lifecycle.viewModelScope
import com.maxrave.domain.manager.DataStoreManager
import com.maxrave.domain.mediaservice.handler.MediaPlayerHandler
import com.maxrave.domain.mediaservice.handler.PlayerEvent
import com.maxrave.domain.repository.LyricsCanvasRepository
import com.maxrave.logger.Logger
import com.maxrave.simpmusic.viewModel.base.BaseViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

sealed interface SpotifyWrappedUiState {
    data object Loading : SpotifyWrappedUiState

    data object NotSignedIn : SpotifyWrappedUiState

    /** [reason] is shown as the headline, [detail] under it (the same text goes to the log). */
    data class Failed(
        val reason: String,
        val detail: String? = null,
    ) : SpotifyWrappedUiState

    data class Ready(
        val stories: List<SpotifyWrappedApi.Story>,
    ) : SpotifyWrappedUiState
}

class SpotifyWrappedViewModel(
    private val lyricsCanvasRepository: LyricsCanvasRepository,
    private val dataStoreManager: DataStoreManager,
    private val mediaPlayerHandler: MediaPlayerHandler,
) : BaseViewModel() {
    /** Whether the app's own music was playing when the stories opened (it resumes on close). */
    private var pausedAppPlayback = false

    /** Pauses SimpMusic's player while the stories (and their music) are on screen. */
    fun pauseAppPlayback() {
        if (pausedAppPlayback) return
        viewModelScope.launch {
            runCatching {
                if (mediaPlayerHandler.controlState.value.isPlaying) {
                    mediaPlayerHandler.onPlayerEvent(PlayerEvent.PlayPause)
                    pausedAppPlayback = true
                    Logger.i(TAG, "app playback paused for the stories")
                }
            }.onFailure { Logger.w(TAG, "could not pause app playback: ${it.message}") }
        }
    }

    /** Resumes SimpMusic's player if [pauseAppPlayback] paused it. */
    fun resumeAppPlayback() {
        if (!pausedAppPlayback) return
        pausedAppPlayback = false
        kotlinx.coroutines.GlobalScope.launch {
            runCatching {
                if (!mediaPlayerHandler.controlState.value.isPlaying) {
                    mediaPlayerHandler.onPlayerEvent(PlayerEvent.PlayPause)
                    Logger.i(TAG, "app playback resumed after the stories")
                }
            }.onFailure { Logger.w(TAG, "could not resume app playback: ${it.message}") }
        }
    }

    override fun onCleared() {
        resumeAppPlayback()
        super.onCleared()
    }

    private val _state = MutableStateFlow<SpotifyWrappedUiState>(SpotifyWrappedUiState.Loading)
    val state: StateFlow<SpotifyWrappedUiState> = _state.asStateFlow()

    init {
        load()
    }

    fun load() {
        viewModelScope.launch {
            _state.value = SpotifyWrappedUiState.Loading
            _state.value =
                try {
                    fetch()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    Logger.e(TAG, "Wrapped failed: ${e::class.simpleName}: ${e.message}")
                    SpotifyWrappedUiState.Failed("Could not reach Spotify", "${e::class.simpleName}: ${e.message}")
                }
        }
    }

    private suspend fun fetch(): SpotifyWrappedUiState {
        if (dataStoreManager.spdc.first().isEmpty()) {
            Logger.i(TAG, "not signed in to Spotify (no sp_dc)")
            return SpotifyWrappedUiState.NotSignedIn
        }
        val language = runCatching { Locale.current.toLanguageTag() }.getOrDefault("en")
        var forced = false
        while (true) {
            val tokens =
                lyricsCanvasRepository.getFreshSpotifyTokens(dataStoreManager, forceRefresh = forced).getOrElse {
                    Logger.e(TAG, "token step failed: ${it.message}")
                    return SpotifyWrappedUiState.Failed("Could not get a Spotify token", it.message)
                }
            Logger.i(
                TAG,
                "requesting feed with web-player token + client token (" +
                    (if (tokens.refreshed) "freshly refreshed" else "reused from storage") + "), lang=$language",
            )
            val answer = SpotifyWrappedApi.fetch(tokens.personal, tokens.client, language)
            Logger.i(TAG, "feed answered HTTP ${answer.status}, ${SpotifyWrappedApi.describeBody(answer.body)}")
            if (answer.status == 401 && !tokens.refreshed && !forced) {
                Logger.i(TAG, "401 with stored token, refreshing tokens and retrying once")
                forced = true
                continue
            }
            if (answer.status != 200) {
                return SpotifyWrappedUiState.Failed(
                    "Spotify answered HTTP ${answer.status}",
                    when (answer.status) {
                        400 -> "Spotify rejected the request format."
                        401 -> "Spotify did not accept the web-player token for this feed."
                        403 -> "Spotify refused the web-player token for Wrapped (it may need the mobile app's token)."
                        404 -> "No Wrapped feed for this account."
                        429 -> "Too many requests; try again later."
                        else -> null
                    }.let { hint ->
                        listOfNotNull(hint, "Response: ${SpotifyWrappedApi.describeBody(answer.body)}").joinToString("\n")
                    },
                )
            }
            val (stories, stats) = SpotifyWrappedApi.parse(answer.body)
            Logger.i(TAG, "parsed: ${stats.items} feed items, ${stats.layouts} Wrapped layouts, ${stats.stories} stories")
            Logger.i(
                TAG,
                "stories with a Rive background: ${stories.count { it.background != null }}, " +
                    "with story audio: ${stories.count { it.audio != null }}",
            )
            return if (stories.isEmpty()) {
                SpotifyWrappedUiState.Failed(
                    "Spotify answered, but sent no Wrapped stories",
                    "HTTP 200, ${answer.body.size} bytes, ${stats.items} feed items, ${stats.layouts} Wrapped layouts. " +
                        "This account may have no Wrapped this year, or the format changed.",
                )
            } else {
                SpotifyWrappedUiState.Ready(stories)
            }
        }
    }

    companion object {
        private const val TAG = SpotifyWrappedApi.TAG
    }
}

/*
 * SimpMusic Fix - a personal build of SimpMusic (GPL-3.0).
 *
 * The platform side of Spotify Wrapped: Spotify's Rive backgrounds, the story's own music and the
 * stories' variable type (Roboto Flex, OFL). Ported from Square by Lelonio
 * (https://github.com/Lelonio/Square, GPL-3.0, app/.../ui/home/WrappedStories.kt). Only Android
 * plays Rive and story audio; elsewhere the plain Compose stories are shown.
 */

package com.maxrave.simpmusic.fix.spotify

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily

expect object WrappedPlatform {
    /** Whether this platform can play Spotify's Rive backgrounds. */
    val riveAvailable: Boolean

    /** Fetches a background (and its pictures) ahead of drawing it; false when it will not come. */
    suspend fun prefetch(animation: SpotifyWrappedApi.Animation): Boolean

    /** Fetches Roboto Flex once (kept in app storage); false when it could not be had. */
    suspend fun loadStoryFont(): Boolean

    /** Roboto Flex at Spotify's weight and width axes, or null until [loadStoryFont] succeeded. */
    fun storyFont(
        weight: Int,
        width: Int,
    ): FontFamily?
}

/**
 * Spotify's animated background for a story. Calls [onFailed] when the file can't be fetched or
 * played, so the caller keeps its plain background.
 */
@Composable
expect fun WrappedRiveBackground(
    animation: SpotifyWrappedApi.Animation,
    modifier: Modifier,
    onFailed: () -> Unit,
)

/**
 * Plays [url] (looped) while the stories are open, fading between stories, holding audio focus
 * while open. [muted] silences it without losing its place.
 */
@Composable
expect fun WrappedStoryAudio(
    url: String?,
    muted: Boolean,
)

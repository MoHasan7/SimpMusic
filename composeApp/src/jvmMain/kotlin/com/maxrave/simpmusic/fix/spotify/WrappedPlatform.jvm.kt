/*
 * SimpMusic Fix - a personal build of SimpMusic (GPL-3.0).
 */

package com.maxrave.simpmusic.fix.spotify

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily

actual object WrappedPlatform {
    actual val riveAvailable: Boolean = false

    actual suspend fun prefetch(animation: SpotifyWrappedApi.Animation): Boolean = false

    actual suspend fun loadStoryFont(): Boolean = false

    actual fun storyFont(
        weight: Int,
        width: Int,
    ): FontFamily? = null
}

@Composable
actual fun WrappedRiveBackground(
    animation: SpotifyWrappedApi.Animation,
    modifier: Modifier,
    onFailed: () -> Unit,
) {
    LaunchedEffect(animation) { onFailed() }
}

@Composable
actual fun WrappedStoryAudio(
    url: String?,
    muted: Boolean,
) {
}

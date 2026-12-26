/*
 * SimpMusic Fix - a personal build of SimpMusic (GPL-3.0).
 */

package com.maxrave.simpmusic.fix.spotify

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.maxrave.simpmusic.ui.component.EntryCard
import com.maxrave.simpmusic.ui.icon.GraphicEq
import com.maxrave.simpmusic.ui.icon.PlayArrow
import com.maxrave.simpmusic.ui.icon.SimpIcons

/** SimpMusic Fix: the way into Spotify's own Wrapped, in the same card family as the local one. */
@Composable
fun SpotifyWrappedEntryCard(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(modifier) {
        EntryCard(
            title = "Spotify Wrapped",
            subtitle = "Your real Wrapped, straight from Spotify",
            discIcon = SimpIcons.PlayArrow,
            onClick = {
                com.maxrave.simpmusic.fix.FixNew.markSeen(com.maxrave.simpmusic.fix.FixNew.WRAPPED)
                onClick()
            },
        ) {
            Box(Modifier.fillMaxSize().background(Color(0xFF1ED760)), contentAlignment = Alignment.Center) {
                Icon(SimpIcons.GraphicEq, contentDescription = null, tint = Color.Black, modifier = Modifier.size(28.dp))
            }
        }
        com.maxrave.simpmusic.fix.NewBadgeFor(
            com.maxrave.simpmusic.fix.FixNew.WRAPPED,
            Modifier.align(Alignment.TopEnd).padding(top = 8.dp, end = 10.dp),
        )
    }
}

/*
 * SimpMusic Fix - a personal build of SimpMusic (GPL-3.0).
 */

package com.maxrave.simpmusic.fix

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavController
import com.maxrave.domain.manager.DataStoreManager
import com.maxrave.logger.Logger
import com.maxrave.simpmusic.fix.island.ISLAND_LYRICS_KEY
import com.maxrave.simpmusic.fix.island.ISLAND_POSITION_CAMERA
import com.maxrave.simpmusic.fix.island.ISLAND_POSITION_CENTRE
import com.maxrave.simpmusic.fix.island.ISLAND_POSITION_KEY
import com.maxrave.simpmusic.fix.island.ISLAND_PREF_KEY
import com.maxrave.simpmusic.fix.island.IslandSupport
import com.maxrave.simpmusic.ui.component.SettingGroup
import com.maxrave.simpmusic.ui.component.SettingItem
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import org.koin.compose.koinInject

/** SimpMusic Fix: the settings this build adds, in one group of their own. */
@Composable
fun FixSettingsGroup(navController: NavController) {
    val dataStore = koinInject<DataStoreManager>()
    val scope = rememberCoroutineScope()
    val islandOn by remember(dataStore) { dataStore.getString(ISLAND_PREF_KEY).map { it == "TRUE" } }
        .collectAsStateWithLifecycle(false)
    // Re-read the permission each time Settings comes back, e.g. from the system permission screen.
    var resumes by remember { mutableIntStateOf(0) }
    LifecycleResumeEffect(Unit) {
        resumes++
        onPauseOrDispose { }
    }
    val canDraw = remember(resumes, islandOn) { IslandSupport.canDrawOverlays() }
    val islandCamera by remember(dataStore) { dataStore.getString(ISLAND_POSITION_KEY).map { it == ISLAND_POSITION_CAMERA } }
        .collectAsStateWithLifecycle(false)
    val islandLyrics by remember(dataStore) { dataStore.getString(ISLAND_LYRICS_KEY).map { it == "TRUE" } }
        .collectAsStateWithLifecycle(false)

    val recoSource by remember(dataStore) {
        dataStore.getString(com.maxrave.simpmusic.fix.spotify.RECO_PREF_KEY).map { it ?: com.maxrave.simpmusic.fix.spotify.RECO_YOUTUBE }
    }.collectAsStateWithLifecycle(com.maxrave.simpmusic.fix.spotify.RECO_YOUTUBE)
    val fluidLyrics by remember(dataStore) { dataStore.getString(com.maxrave.simpmusic.fix.lyrics.FLUID_LYRICS_KEY).map { it != "FALSE" } }
        .collectAsStateWithLifecycle(true)
    val spotifySignedIn by remember(dataStore) { dataStore.spdc.map { it.isNotEmpty() } }.collectAsStateWithLifecycle(false)

    SettingGroup(title = "SimpMusic Fix") {
        val spotifyReco = recoSource == com.maxrave.simpmusic.fix.spotify.RECO_SPOTIFY
        SettingItem(
            title = "Recommendations",
            subtitle =
                when {
                    !spotifyReco -> "YouTube Music (tap to use Spotify's radio for the next songs)"
                    spotifySignedIn -> "Spotify: next songs come from Spotify's radio, matched to YouTube Music"
                    else -> "Spotify, but you are not signed in to Spotify, so YouTube Music is used"
                },
            badge = { NewBadgeFor(FixNew.RECOMMENDATIONS) },
            onClick = {
                FixNew.markSeen(FixNew.RECOMMENDATIONS)
                scope.launch {
                    val next =
                        if (spotifyReco) com.maxrave.simpmusic.fix.spotify.RECO_YOUTUBE else com.maxrave.simpmusic.fix.spotify.RECO_SPOTIFY
                    dataStore.putString(com.maxrave.simpmusic.fix.spotify.RECO_PREF_KEY, next)
                    Logger.i("Fix/Radio", "recommendations source set to $next")
                }
            },
        )
        SettingItem(
            title = "Fluid lyrics",
            subtitle = "Big bold lines, word-by-word glow, soft blur and album colours, in the Now Playing card and full screen. Off: SimpMusic's own lyrics styles",
            switch = (
                fluidLyrics to { on: Boolean ->
                    scope.launch {
                        dataStore.putString(com.maxrave.simpmusic.fix.lyrics.FLUID_LYRICS_KEY, if (on) "TRUE" else "FALSE")
                        Logger.i("Fix/Lyrics", "Fluid lyrics ${if (on) "on" else "off"}")
                    }
                    Unit
                }
            ),
        )
        if (IslandSupport.available) {
            SettingItem(
                title = "Dynamic Island",
                subtitle =
                    when {
                        islandOn && !canDraw -> "Needs \"Display over other apps\". Tap here to allow it"
                        else -> "A small capsule at the top with the song playing, while SimpMusic is in the background. Tap it for controls, hold it to open the app"
                    },
                badge = { NewBadgeFor(FixNew.ISLAND) },
                onClick =
                    if (islandOn && !canDraw) {
                        { IslandSupport.requestOverlayPermission() }
                    } else {
                        null
                    },
                switch = (
                    islandOn to { on: Boolean ->
                        FixNew.markSeen(FixNew.ISLAND)
                        scope.launch {
                            dataStore.putString(ISLAND_PREF_KEY, if (on) "TRUE" else "FALSE")
                            Logger.i("Fix/Island", "setting turned ${if (on) "on" else "off"}, overlay granted=${IslandSupport.canDrawOverlays()}")
                            if (on && !IslandSupport.canDrawOverlays()) IslandSupport.requestOverlayPermission()
                        }
                        Unit
                    }
                ),
            )
            if (islandOn) {
                SettingItem(
                    title = "Dynamic Island › Position",
                    subtitle =
                        if (islandCamera) {
                            "Around camera: hugs the punch-hole, song on its right (tap for Centre)"
                        } else {
                            "Centre: top middle of the status bar, clear of the clock and icons (tap for Around camera)"
                        },
                    onClick = {
                        scope.launch {
                            val next = if (islandCamera) ISLAND_POSITION_CENTRE else ISLAND_POSITION_CAMERA
                            dataStore.putString(ISLAND_POSITION_KEY, next)
                            Logger.i("Fix/Island", "position set to $next")
                        }
                    },
                )
                SettingItem(
                    title = "Live lyrics in island",
                    subtitle = "Shows the current synced lyric line in the capsule (it gets wider while a line is shown)",
                    switch = (
                        islandLyrics to { on: Boolean ->
                            scope.launch {
                                dataStore.putString(ISLAND_LYRICS_KEY, if (on) "TRUE" else "FALSE")
                                Logger.i("Fix/Island", "live lyrics ${if (on) "on" else "off"}")
                            }
                            Unit
                        }
                    ),
                )
            }
        }
    }
}

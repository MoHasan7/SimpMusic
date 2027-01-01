/*
 * SimpMusic Fix - a personal build of SimpMusic (GPL-3.0).
 */

package com.maxrave.simpmusic.fix

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavController
import com.maxrave.domain.manager.DataStoreManager
import com.maxrave.logger.Logger
import com.maxrave.simpmusic.fix.island.ISLAND_ANCHOR_KEY
import com.maxrave.simpmusic.fix.island.ISLAND_LYRICS_KEY
import com.maxrave.simpmusic.fix.island.ISLAND_OFFSET_X_KEY
import com.maxrave.simpmusic.fix.island.ISLAND_OFFSET_Y_KEY
import com.maxrave.simpmusic.fix.island.ISLAND_TWO_LINE_KEY
import com.maxrave.simpmusic.fix.island.ISLAND_POSITION_BELOW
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
    val islandPosition by remember(dataStore) { dataStore.getString(ISLAND_POSITION_KEY) }
        .collectAsStateWithLifecycle(null)
    val islandLyrics by remember(dataStore) { dataStore.getString(ISLAND_LYRICS_KEY).map { it != "FALSE" } }
        .collectAsStateWithLifecycle(true)
    val islandTwoLine by remember(dataStore) { dataStore.getString(ISLAND_TWO_LINE_KEY).map { it == "TRUE" } }
        .collectAsStateWithLifecycle(false)
    val islandMoved by remember(dataStore) {
        kotlinx.coroutines.flow.combine(
            dataStore.getString(ISLAND_OFFSET_X_KEY),
            dataStore.getString(ISLAND_OFFSET_Y_KEY),
            dataStore.getString(ISLAND_ANCHOR_KEY),
        ) { x, y, a -> (x?.toIntOrNull() ?: 0) != 0 || (y?.toIntOrNull() ?: 0) != 0 || !a.isNullOrEmpty() }
    }.collectAsStateWithLifecycle(false)
    val accessibilityOn = remember(resumes, islandOn) { IslandSupport.accessibilityHostOn() }
    var showCalibration by remember { mutableStateOf(false) }

    val recoSource by remember(dataStore) {
        dataStore.getString(com.maxrave.simpmusic.fix.spotify.RECO_PREF_KEY).map { it ?: com.maxrave.simpmusic.fix.spotify.RECO_YOUTUBE }
    }.collectAsStateWithLifecycle(com.maxrave.simpmusic.fix.spotify.RECO_YOUTUBE)
    val fluidLyrics by remember(dataStore) { dataStore.getString(com.maxrave.simpmusic.fix.lyrics.FLUID_LYRICS_KEY).map { it != "FALSE" } }
        .collectAsStateWithLifecycle(true)
    val spotifySignedIn by remember(dataStore) { dataStore.spdc.map { it.isNotEmpty() } }.collectAsStateWithLifecycle(false)
    val recordingLeft by FixDiagnostics.recordingSecondsLeft.collectAsStateWithLifecycle()
    val buildingReport by FixDiagnostics.building.collectAsStateWithLifecycle()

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
        // Song recognition in live streams.
        val recoAuto by remember(dataStore) {
            dataStore.getString(com.maxrave.simpmusic.fix.recognize.RECOGNIZE_AUTO_KEY).map { it != "FALSE" }
        }.collectAsStateWithLifecycle(true)
        val fxt = com.maxrave.simpmusic.fix.recognize.FixText
        SettingItem(
            title = fxt.t("Identify songs in lives", "شناسایی آهنگ‌ها در پخش زنده"),
            subtitle =
                fxt.t(
                    "On a YouTube live stream (24/7 radio, concert), find the song playing from the app's own audio with Shazam: shown in the player and the island, with its lyrics and the stream's song history. Asks again when a song should end, at a quiet gap, or every ~90 s. Normal songs are unchanged",
                    "در پخش زنده یوتیوب (رادیوی ۲۴ ساعته، کنسرت)، آهنگ در حال پخش را از صدای خود برنامه با Shazam پیدا می‌کند: در پخش‌کننده و جزیره، با متن آهنگ و فهرست آهنگ‌های همان پخش. وقتی آهنگ باید تمام شود، در مکث‌ها یا هر ~۹۰ ثانیه دوباره می‌پرسد. آهنگ‌های عادی تغییری نمی‌کنند",
                ),
            badge = { NewBadgeFor(FixNew.RECOGNIZE) },
            switch = (
                recoAuto to { on: Boolean ->
                    FixNew.markSeen(FixNew.RECOGNIZE)
                    scope.launch {
                        dataStore.putString(com.maxrave.simpmusic.fix.recognize.RECOGNIZE_AUTO_KEY, if (on) "TRUE" else "FALSE")
                        Logger.i(com.maxrave.simpmusic.fix.recognize.RECOGNIZE_TAG, "automatic identification on lives turned ${if (on) "on" else "off"}")
                    }
                    Unit
                }
            ),
        )
        com.maxrave.simpmusic.fix.recognize.FixTranscribeSetting()
        // Likes synced with YouTube / YouTube Music, and continuity with the paired device.
        com.maxrave.simpmusic.fix.likes.FixLikesAndDevicesSettings(dataStore)
        // "For you" hub: local stats + YouTube Music + Spotify + public charts.
        SettingItem(
            title = fxt.t("For you", "پیشنهادها"),
            subtitle =
                fxt.t(
                    "Suggestions from your listening on this device (time per genre and artist, moods shared by recent songs), YouTube Music, Spotify (when signed in) and Apple Music's public chart, each with its reason. Also on Home as a chip",
                    "پیشنهاد از شنیده‌های همین دستگاه (زمان هر ژانر و خواننده، حال‌وهوای مشترک آهنگ‌های اخیر)، یوتیوب موزیک، اسپاتیفای (اگر وارد شده باشی) و جدول عمومی اپل موزیک، هرکدام با دلیلش. در خانه هم به‌صورت دکمه هست",
                ),
            onClick = { navController.navigate(com.maxrave.simpmusic.ui.navigation.destination.home.ForYouDestination) },
        )
        if (com.maxrave.simpmusic.getPlatform() == com.maxrave.simpmusic.Platform.Desktop) {
            com.maxrave.simpmusic.fix.storage.FixDesktopSettings(dataStore, scope)
        }
        if (IslandSupport.available) {
            SettingItem(
                title = "Dynamic Island",
                subtitle =
                    when {
                        islandOn && !canDraw && !accessibilityOn -> "Needs \"Display over other apps\". Tap here to allow it"
                        else -> "A black pill at the top with the song and its lyrics while SimpMusic is in the background (and for 10 minutes while paused). Tap for controls, drag to move it"
                    },
                badge = { NewBadgeFor(FixNew.ISLAND) },
                onClick =
                    if (islandOn && !canDraw && !accessibilityOn) {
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
                    title = "Dynamic Island › Draw above the status bar",
                    subtitle =
                        if (accessibilityOn) {
                            "On: the black pill covers the clock and icons like the iPhone's island"
                        } else {
                            "Off: turn on \"SimpMusic Fix island\" in Accessibility (tap) so the pill can cover the status bar; it reads no screen content"
                        },
                    onClick = {
                        Logger.i("Fix/Island", "opening Accessibility settings (host on=$accessibilityOn)")
                        IslandSupport.openAccessibilitySettings()
                    },
                )
                SettingItem(
                    title = "Dynamic Island › Position",
                    subtitle =
                        when (islandPosition) {
                            ISLAND_POSITION_CAMERA -> "Around camera: wraps the punch-hole, lyrics grow to the right (tap for Centre)"
                            ISLAND_POSITION_CENTRE -> "Centre: top middle (tap for Below status bar)"
                            ISLAND_POSITION_BELOW -> "Below status bar: floats just under it, centred (tap for Automatic)"
                            else -> "Automatic: around the camera on punch-hole phones like the OnePlus 8, centre otherwise (tap for Around camera)"
                        },
                    onClick = {
                        scope.launch {
                            val next =
                                when (islandPosition) {
                                    ISLAND_POSITION_CAMERA -> ISLAND_POSITION_CENTRE
                                    ISLAND_POSITION_CENTRE -> ISLAND_POSITION_BELOW
                                    ISLAND_POSITION_BELOW -> null
                                    else -> ISLAND_POSITION_CAMERA
                                }
                            if (next == null) dataStore.putString(ISLAND_POSITION_KEY, "AUTO") else dataStore.putString(ISLAND_POSITION_KEY, next)
                            Logger.i("Fix/Island", "position set to ${next ?: "automatic"}")
                        }
                    },
                )
                SettingItem(
                    title = "Dynamic Island › Calibrate",
                    subtitle = "Line the pill up with your camera hole: a red ring shows where the island thinks it is",
                    onClick = { showCalibration = true },
                )
                SettingItem(
                    title = "Dynamic Island › Reset position",
                    subtitle =
                        if (islandMoved) {
                            "You moved the island by dragging it. Tap to put it back at its spot"
                        } else {
                            "At its spot. Drag the pill to move it; it snaps to the camera or the top centre when close"
                        },
                    onClick = {
                        scope.launch {
                            dataStore.putString(ISLAND_OFFSET_X_KEY, "0")
                            dataStore.putString(ISLAND_OFFSET_Y_KEY, "0")
                            dataStore.putString(ISLAND_ANCHOR_KEY, "")
                            Logger.i("Fix/Island", "position reset")
                        }
                    },
                )
                SettingItem(
                    title = "Live lyrics in island",
                    subtitle = "The current synced line, word by word, in the pill (it widens while a line is sung and shrinks back in instrumentals)",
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
                SettingItem(
                    title = "Dynamic Island › Two-line lyrics",
                    subtitle = "A line too long for the pill wraps onto a second line and the pill grows taller. Off: long lines scroll along with the words",
                    switch = (
                        islandTwoLine to { on: Boolean ->
                            scope.launch {
                                dataStore.putString(ISLAND_TWO_LINE_KEY, if (on) "TRUE" else "FALSE")
                                Logger.i("Fix/Island", "two-line lyrics ${if (on) "on" else "off"}")
                            }
                            Unit
                        }
                    ),
                )
            }
        }
        if (FixDiagnostics.available) {
            SettingItem(
                title = "Send diagnostics report",
                subtitle =
                    if (buildingReport) {
                        "Putting the report together…"
                    } else {
                        "One file with the build, phone, screen and camera hole, island state and settings, recent Fix logs, crashes and the island/update/lyrics timeline (no cookies, tokens or account IDs), shared through Android's share sheet: pick Hark. Saved in ${FixDiagnostics.location}"
                    },
                onClick = { if (!buildingReport) FixDiagnostics.sendReport() },
            )
            SettingItem(
                title = "Record 60 s",
                subtitle =
                    if (recordingLeft > 0) {
                        "Recording detailed island logs: ${recordingLeft}s left. Reproduce the problem now; tap to stop and send early"
                    } else {
                        "Turns on detailed island logging for 60 seconds while you reproduce a bug (like the island flickering), then opens the share sheet with the report"
                    },
                onClick = {
                    if (recordingLeft > 0) FixDiagnostics.stopRecordingAndSend() else FixDiagnostics.startRecording()
                },
            )
        }
    }
    if (showCalibration) {
        IslandCalibrationDialog(dataStore = dataStore, onClose = { showCalibration = false })
    }
}

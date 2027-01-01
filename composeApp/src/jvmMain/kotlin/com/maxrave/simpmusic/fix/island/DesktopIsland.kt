/*
 * SimpMusic Fix - a personal build of SimpMusic (GPL-3.0).
 *
 * Desktop "Dynamic Island" (Windows): a small always-on-top, frameless, transparent window at the top
 * of the screen with a black pill: cover, title/artist or the current synced lyric line, play/pause.
 * Hover (or click) expands it to a card with seek, previous/play/next, like, volume and "open app".
 * Drag it anywhere (snaps to the top centre of a screen); the screen and place are remembered. Never
 * takes focus (non-focusable + WS_EX_NOACTIVATE, no taskbar button). Hidden while a full-screen app or
 * game is in front (Windows' own "busy / D3D full screen / presentation" state, plus a foreground
 * window covering its whole monitor). Settings › SimpMusic Fix › Desktop island (on/off, lyrics, reset).
 *
 * Ideas from the Android island in this fork and from open-source Windows island projects (e.g.
 * "DynamicIsland"/"Dynamic Island for Windows" style overlays on GitHub); no code copied.
 *
 * CPU: nothing polls while the island is hidden or paused; the playhead is read every 200 ms only while
 * playing with lyrics on, the full-screen check every 1.5 s only while the island is on. The window's
 * size changes only from a state change (expand/collapse, with a short delay before shrinking), never
 * from a measurement, so there is no layout ↔ window re-entrancy loop (the lesson from Lemon's float
 * window).
 */

package com.maxrave.simpmusic.fix.island

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.rememberWindowState
import coil3.compose.AsyncImage
import com.maxrave.domain.manager.DataStoreManager
import com.maxrave.domain.mediaservice.handler.MediaPlayerHandler
import com.maxrave.domain.utils.toListName
import com.maxrave.logger.Logger
import com.maxrave.simpmusic.fix.lyrics.parseTimedLine
import com.maxrave.simpmusic.fix.recognize.FixText
import com.maxrave.simpmusic.fix.ui.AnimatedVolumeIcon
import com.maxrave.simpmusic.ui.icon.Close
import com.maxrave.simpmusic.ui.icon.Favorite
import com.maxrave.simpmusic.ui.icon.FavoriteBorder
import com.maxrave.simpmusic.ui.icon.Pause
import com.maxrave.simpmusic.ui.icon.PlayArrow
import com.maxrave.simpmusic.ui.icon.SimpIcons
import com.maxrave.simpmusic.ui.icon.SkipNext
import com.maxrave.simpmusic.ui.icon.SkipPrevious
import com.maxrave.simpmusic.viewModel.SharedViewModel
import com.maxrave.simpmusic.viewModel.UIEvent
import com.sun.jna.Native
import com.sun.jna.platform.win32.User32
import com.sun.jna.platform.win32.WinDef
import com.sun.jna.platform.win32.WinUser
import com.sun.jna.ptr.IntByReference
import com.sun.jna.win32.StdCallLibrary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.compose.koinInject
import java.awt.GraphicsEnvironment
import java.awt.MouseInfo
import java.awt.Rectangle

const val DESKTOP_ISLAND_KEY = "fix_desktop_island" // "FALSE" = off; on when unset
const val DESKTOP_ISLAND_LYRICS_KEY = "fix_desktop_island_lyrics" // "FALSE" = off
const val DESKTOP_ISLAND_SCREEN_KEY = "fix_desktop_island_screen"
const val DESKTOP_ISLAND_X_KEY = "fix_desktop_island_x" // pill centre as 1/10000 of the screen width
const val DESKTOP_ISLAND_Y_KEY = "fix_desktop_island_y" // top gap in tenths of a dp

private const val TAG = "Fix/DesktopIsland"
private val COMPACT = DpSize(380.dp, 52.dp)
private val EXPANDED = DpSize(440.dp, 196.dp)

object DesktopIsland {
    /** Settings › Reset position bumps this; the window moves back to the top centre at once. */
    val resetRequests = MutableStateFlow(0)

    /** Hidden with its × until the next song or until the app window is opened again. */
    val hiddenForSong = MutableStateFlow<String?>(null)

    val isWindows: Boolean = System.getProperty("os.name").orEmpty().lowercase().contains("win")
}

internal interface Shell32Ex : StdCallLibrary {
    fun SHQueryUserNotificationState(state: IntByReference): Int

    companion object {
        val INSTANCE: Shell32Ex? = runCatching { Native.load("shell32", Shell32Ex::class.java) }.getOrNull()
    }
}

/** Whether a full-screen app, game or presentation is in front (Windows). */
private fun fullscreenInFront(own: List<java.awt.Window>): Boolean {
    if (!DesktopIsland.isWindows) return false
    runCatching {
        val r = IntByReference()
        if (Shell32Ex.INSTANCE?.SHQueryUserNotificationState(r) == 0) {
            // 2 QUNS_BUSY (full-screen app), 3 QUNS_RUNNING_D3D_FULL_SCREEN, 4 QUNS_PRESENTATION_MODE
            if (r.value in 2..4) return true
        }
    }
    return runCatching {
        val u = User32.INSTANCE
        val fg = u.GetForegroundWindow() ?: return false
        val ownHwnds = own.mapNotNull { w -> runCatching { Native.getWindowPointer(w) }.getOrNull() }
        if (ownHwnds.any { it == fg.pointer }) return false
        val cls = CharArray(128)
        u.GetClassName(fg, cls, cls.size)
        val name = Native.toString(cls)
        if (name == "Progman" || name == "WorkerW" || name == "Shell_TrayWnd" || name == "Shell_SecondaryTrayWnd") return false
        val rect = WinDef.RECT()
        if (!u.GetWindowRect(fg, rect)) return false
        val mon = u.MonitorFromWindow(fg, WinUser.MONITOR_DEFAULTTONEAREST) ?: return false
        val info = WinUser.MONITORINFO()
        if (!u.GetMonitorInfo(mon, info).booleanValue()) return false
        val m = info.rcMonitor
        rect.left <= m.left && rect.top <= m.top && rect.right >= m.right && rect.bottom >= m.bottom
    }.getOrDefault(false)
}

/** No focus on click, no taskbar button (Windows extended styles on the AWT frame). */
private fun makeNoActivate(w: java.awt.Window) {
    if (!DesktopIsland.isWindows) return
    runCatching {
        val hwnd = WinDef.HWND(Native.getWindowPointer(w))
        val u = User32.INSTANCE
        val ex = u.GetWindowLong(hwnd, WinUser.GWL_EXSTYLE)
        val want = ex or 0x08000000 or 0x00000080 // WS_EX_NOACTIVATE | WS_EX_TOOLWINDOW
        if (want != ex) u.SetWindowLong(hwnd, WinUser.GWL_EXSTYLE, want)
    }.onFailure { Logger.w(TAG, "no-activate style failed: ${it.message}") }
}

private data class Spot(
    val screenId: String?,
    val xFrac: Float,
    val topDp: Float,
)

private fun screens(): List<Pair<String, Rectangle>> =
    runCatching {
        GraphicsEnvironment.getLocalGraphicsEnvironment().screenDevices.map { it.iDstring to it.defaultConfiguration.bounds }
    }.getOrDefault(emptyList())

/** Top-left (AWT user-space units, i.e. dp at the screen's scale) of a window of [size] for [spot]. */
private fun placeFor(
    spot: Spot,
    size: DpSize,
): Pair<Float, Float> {
    val all = screens()
    val b = all.firstOrNull { it.first == spot.screenId }?.second ?: all.firstOrNull()?.second ?: Rectangle(0, 0, 1920, 1080)
    val w = size.width.value
    val h = size.height.value
    val cx = b.x + spot.xFrac * b.width
    val x = (cx - w / 2f).coerceIn(b.x.toFloat(), (b.x + b.width - w).coerceAtLeast(b.x.toFloat()))
    val y = (b.y + spot.topDp).coerceIn(b.y.toFloat(), (b.y + b.height - h).coerceAtLeast(b.y.toFloat()))
    return x to y
}

/** Where a window dropped at ([x], [y]) with [size] stays; snaps to the top centre of its screen when near. */
private fun spotFor(
    x: Float,
    y: Float,
    size: DpSize,
): Spot {
    val cx = x + size.width.value / 2f
    val all = screens()
    val (id, b) = all.firstOrNull { it.second.contains(cx.toInt(), (y + 4).toInt()) } ?: all.firstOrNull() ?: ("" to Rectangle(0, 0, 1920, 1080))
    var frac = ((cx - b.x) / b.width).coerceIn(0f, 1f)
    var top = (y - b.y).coerceAtLeast(0f)
    if (kotlin.math.abs(frac - 0.5f) * b.width < 48) frac = 0.5f
    if (top < 28) top = 8f
    return Spot(id.ifEmpty { null }, frac, top)
}

/**
 * The island window. Put it inside governedApplication { }, next to the main Window.
 * [mainWindowVisible] hides the island's "open app" need and clears the × when the app comes back.
 */
@Composable
fun DesktopIslandHost(
    sharedViewModel: SharedViewModel,
    onOpenApp: () -> Unit,
) {
    if (!DesktopIsland.isWindows) return
    val dataStore = koinInject<DataStoreManager>()
    val handler = koinInject<MediaPlayerHandler>()
    val on by remember(dataStore) { dataStore.getString(DESKTOP_ISLAND_KEY).map { it != "FALSE" } }.collectAsState(false)
    val lyricsOn by remember(dataStore) { dataStore.getString(DESKTOP_ISLAND_LYRICS_KEY).map { it != "FALSE" } }.collectAsState(true)
    val now by handler.nowPlayingState.collectAsState()
    val control by handler.controlState.collectAsState()
    val hiddenFor by DesktopIsland.hiddenForSong.collectAsState()
    val videoId = now.songEntity?.videoId ?: now.track?.videoId
    val hasTrack = now.isNotEmpty() && videoId != null
    var fullscreen by remember { mutableStateOf(false) }
    var spot by remember { mutableStateOf(Spot(null, 0.5f, 8f)) }
    val resets by DesktopIsland.resetRequests.collectAsState()
    LaunchedEffect(resets) {
        spot =
            Spot(
                dataStore.getString(DESKTOP_ISLAND_SCREEN_KEY).first()?.ifBlank { null },
                (dataStore.getString(DESKTOP_ISLAND_X_KEY).first()?.toIntOrNull()?.div(10000f) ?: 0.5f).coerceIn(0f, 1f),
                (dataStore.getString(DESKTOP_ISLAND_Y_KEY).first()?.toIntOrNull()?.div(10f) ?: 8f).coerceAtLeast(0f),
            )
    }
    LaunchedEffect(videoId) {
        val h = DesktopIsland.hiddenForSong.value
        if (videoId != null && h != null && h != videoId) DesktopIsland.hiddenForSong.value = null
    }
    val wanted = on && hasTrack && hiddenFor != videoId
    // Full-screen check only while the island would show.
    val ownWindows = remember { ArrayList<java.awt.Window>() }
    LaunchedEffect(wanted) {
        if (!wanted) {
            fullscreen = false
            return@LaunchedEffect
        }
        while (true) {
            val fs = withContext(Dispatchers.IO) { fullscreenInFront(ownWindows) }
            if (fs != fullscreen) {
                fullscreen = fs
                Logger.i(TAG, if (fs) "full-screen app in front: hidden" else "full screen left: shown")
            }
            delay(1_500)
        }
    }
    if (!wanted) return

    var expanded by remember { mutableStateOf(false) }
    var windowExpanded by remember { mutableStateOf(false) }
    val state = rememberWindowState(size = COMPACT, position = WindowPosition(0.dp, 0.dp))
    var dragging by remember { mutableStateOf(false) }
    var placed by remember { mutableStateOf(false) }
    // Window size follows `expanded`: grow at once, shrink after the card has faded out.
    LaunchedEffect(expanded) {
        if (expanded) {
            windowExpanded = true
        } else {
            delay(220)
            windowExpanded = false
        }
    }
    LaunchedEffect(windowExpanded, spot) {
        if (dragging) return@LaunchedEffect
        val size = if (windowExpanded) EXPANDED else COMPACT
        val (x, y) = placeFor(spot, size)
        state.size = size
        state.position = WindowPosition(x.dp, y.dp)
        placed = true
    }

    Window(
        onCloseRequest = { DesktopIsland.hiddenForSong.value = videoId },
        state = state,
        visible = placed && !fullscreen,
        title = "SimpMusic Fix island",
        undecorated = true,
        transparent = true,
        resizable = false,
        focusable = false,
        alwaysOnTop = true,
    ) {
        DisposableEffect(window) {
            ownWindows += window
            window.isAutoRequestFocus = false
            makeNoActivate(window)
            onDispose { ownWindows -= window }
        }
        LaunchedEffect(window, fullscreen) { if (!fullscreen) makeNoActivate(window) }
        val scope = androidx.compose.runtime.rememberCoroutineScope()
        val hover = remember { MutableInteractionSource() }
        val hovered by hover.collectIsHoveredAsState()
        LaunchedEffect(hovered) {
            if (hovered) {
                delay(250)
                expanded = true
            } else if (!dragging) {
                delay(600)
                expanded = false
            }
        }
        var dragStart by remember { mutableStateOf<Pair<java.awt.Point, Pair<Float, Float>>?>(null) }
        Box(
            Modifier
                .fillMaxSize()
                .hoverable(hover),
            contentAlignment = Alignment.TopCenter,
        ) {
            IslandPill(
                expanded = expanded,
                handler = handler,
                sharedViewModel = sharedViewModel,
                lyricsOn = lyricsOn,
                playing = control.isPlaying,
                liked = control.isLiked,
                volume = control.volume,
                onTap = { expanded = !expanded },
                onOpenApp = onOpenApp,
                onHide = {
                    expanded = false
                    DesktopIsland.hiddenForSong.value = videoId
                    Logger.i(TAG, "hidden until the next song")
                },
                modifier =
                    Modifier.pointerInput(Unit) {
                        detectDragGestures(
                            onDragStart = {
                                dragging = true
                                val p = MouseInfo.getPointerInfo()?.location ?: java.awt.Point(0, 0)
                                dragStart = p to (state.position.x.value to state.position.y.value)
                            },
                            onDragEnd = {
                                dragging = false
                                val size = state.size
                                val s = spotFor(state.position.x.value, state.position.y.value, if (windowExpanded) EXPANDED else COMPACT)
                                spot = s
                                Logger.i(TAG, "moved to screen=${s.screenId} x=${s.xFrac} top=${s.topDp}dp (size $size)")
                                scope.launch {
                                    dataStore.putString(DESKTOP_ISLAND_SCREEN_KEY, s.screenId.orEmpty())
                                    dataStore.putString(DESKTOP_ISLAND_X_KEY, (s.xFrac * 10000).toInt().toString())
                                    dataStore.putString(DESKTOP_ISLAND_Y_KEY, (s.topDp * 10).toInt().toString())
                                }
                            },
                            onDragCancel = { dragging = false },
                        ) { change, _ ->
                            change.consume()
                            // Absolute mouse position: moving the window under the pointer can't feed back.
                            val start = dragStart ?: return@detectDragGestures
                            val p = MouseInfo.getPointerInfo()?.location ?: return@detectDragGestures
                            state.position = WindowPosition((start.second.first + (p.x - start.first.x)).dp, (start.second.second + (p.y - start.first.y)).dp)
                        }
                    },
            )
        }
    }
}

@Composable
private fun IslandPill(
    expanded: Boolean,
    handler: MediaPlayerHandler,
    sharedViewModel: SharedViewModel,
    lyricsOn: Boolean,
    playing: Boolean,
    liked: Boolean,
    volume: Float,
    onTap: () -> Unit,
    onOpenApp: () -> Unit,
    onHide: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val now by handler.nowPlayingState.collectAsState()
    val song = now.songEntity
    val track = now.track
    val title = song?.title ?: track?.title ?: ""
    val artist = (song?.artistName ?: track?.artists?.toListName()).orEmpty().joinToString(", ")
    val cover = song?.thumbnails ?: track?.thumbnails?.lastOrNull()?.url
    val videoId = song?.videoId ?: track?.videoId
    val durationMs = ((track?.durationSeconds ?: song?.durationSeconds ?: 0) * 1000L)
    var position by remember { mutableLongStateOf(runCatching { handler.getProgress() }.getOrDefault(0L)) }
    // Playhead: only while playing, and fast only when a lyric line or the card needs it.
    LaunchedEffect(playing, lyricsOn, expanded) {
        position = runCatching { handler.getProgress() }.getOrDefault(position)
        if (!playing) return@LaunchedEffect
        while (true) {
            delay(if (lyricsOn || expanded) 200 else 1_000)
            position = runCatching { handler.getProgress() }.getOrDefault(position)
        }
    }
    val screen by sharedViewModel.nowPlayingScreenData.collectAsState()
    val data = screen.lyricsData?.takeIf { it.videoId == videoId }
    val synced = data != null && !(data.lyrics.syncType == "UNSYNCED" || data.lyrics.syncType.isNullOrEmpty())
    val lines = if (synced) data?.lyrics?.lines else null
    val line: Pair<String, String>? =
        if (!lyricsOn || lines.isNullOrEmpty()) {
            null
        } else {
            val i = lines.indexOfLast { (it.startTimeMs.toLongOrNull() ?: Long.MAX_VALUE) <= position }
            lines.getOrNull(i)?.let { l ->
                val start = l.startTimeMs.toLongOrNull() ?: 0L
                val next = lines.getOrNull(i + 1)?.startTimeMs?.toLongOrNull()
                val end = l.endTimeMs.toLongOrNull()?.takeIf { it > start } ?: next ?: (start + 4_000)
                val text = parseTimedLine(l.words, start, end).text
                val over = position > end + 400 && (next == null || next - position > 2_500)
                if (text.isBlank() || over || text.all { !it.isLetterOrDigit() }) null else "$i:$start" to text
            }
        }
    val shape = RoundedCornerShape(if (expanded) 28.dp else 26.dp)
    Column(
        modifier
            .padding(top = 2.dp)
            .width(if (expanded) EXPANDED.width - 8.dp else COMPACT.width - 8.dp)
            .clip(shape)
            .background(Color.Black)
            .clickable { onTap() }
            .padding(horizontal = 10.dp, vertical = 8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            AsyncImage(
                model = cover,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier =
                    Modifier
                        .size(if (expanded) 52.dp else 32.dp)
                        .clip(RoundedCornerShape(if (expanded) 12.dp else 16.dp))
                        .background(Color(0xFF222222))
                        .clickable { onOpenApp() },
            )
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                if (expanded || line == null) {
                    Text(title, color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (artist.isNotBlank()) Text(artist, color = Color(0xFFBBBBBB), fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                if (line != null) {
                    AnimatedContent(
                        targetState = line,
                        transitionSpec = { fadeIn(tween(220)) togetherWith fadeOut(tween(160)) },
                        label = "islandLine",
                    ) { (_, text) ->
                        Text(
                            text,
                            color = Color.White,
                            fontSize = if (expanded) 12.sp else 13.sp,
                            fontWeight = if (expanded) FontWeight.Normal else FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
            Spacer(Modifier.width(8.dp))
            Icon(
                if (playing) SimpIcons.Pause else SimpIcons.PlayArrow,
                contentDescription = if (playing) "Pause" else "Play",
                tint = Color.White,
                modifier = Modifier.size(30.dp).clip(RoundedCornerShape(15.dp)).clickable { sharedViewModel.onUIEvent(UIEvent.PlayPause) }.padding(4.dp),
            )
        }
        if (expanded) {
            Spacer(Modifier.height(6.dp))
            var seeking by remember { mutableStateOf(false) }
            var seekValue by remember { mutableFloatStateOf(0f) }
            val frac = if (durationMs > 0) (position.toFloat() / durationMs).coerceIn(0f, 1f) else 0f
            Slider(
                value = if (seeking) seekValue else frac,
                onValueChange = {
                    seeking = true
                    seekValue = it
                },
                onValueChangeFinished = {
                    sharedViewModel.onUIEvent(UIEvent.UpdateProgress(seekValue * 100f))
                    seeking = false
                },
                colors = SliderDefaults.colors(thumbColor = Color.White, activeTrackColor = Color.White, inactiveTrackColor = Color(0xFF555555)),
                modifier = Modifier.fillMaxWidth().height(20.dp),
            )
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                IslandButton(if (liked) SimpIcons.Favorite else SimpIcons.FavoriteBorder, if (liked) Color(0xFFFF4D6D) else Color.White) {
                    sharedViewModel.onUIEvent(UIEvent.ToggleLike)
                }
                IslandButton(SimpIcons.SkipPrevious) { sharedViewModel.onUIEvent(UIEvent.Previous) }
                IslandButton(if (playing) SimpIcons.Pause else SimpIcons.PlayArrow) { sharedViewModel.onUIEvent(UIEvent.PlayPause) }
                IslandButton(SimpIcons.SkipNext) { sharedViewModel.onUIEvent(UIEvent.Next) }
                Spacer(Modifier.width(6.dp))
                Box(
                    Modifier.size(28.dp).clip(RoundedCornerShape(14.dp)).clickable {
                        sharedViewModel.onUIEvent(UIEvent.UpdateVolume(if (volume > 0f) 0f else 0.6f))
                    },
                    contentAlignment = Alignment.Center,
                ) { AnimatedVolumeIcon(volume = volume, tint = Color.White, size = 20.dp) }
                var vol by remember { mutableFloatStateOf(volume) }
                var volDrag by remember { mutableStateOf(false) }
                Slider(
                    value = if (volDrag) vol else volume,
                    onValueChange = {
                        volDrag = true
                        vol = it
                        sharedViewModel.onUIEvent(UIEvent.UpdateVolume(it))
                    },
                    onValueChangeFinished = { volDrag = false },
                    colors = SliderDefaults.colors(thumbColor = Color.White, activeTrackColor = Color.White, inactiveTrackColor = Color(0xFF555555)),
                    modifier = Modifier.weight(1f).height(20.dp),
                )
                IslandButton(SimpIcons.Close, Color(0xFFAAAAAA)) { onHide() }
            }
            Text(
                FixText.t("Drag to move · click the cover to open SimpMusic", "برای جابه‌جایی بکش · برای باز کردن برنامه روی کاور بزن"),
                color = Color(0xFF888888),
                fontSize = 10.sp,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun IslandButton(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    tint: Color = Color.White,
    onClick: () -> Unit,
) {
    Icon(
        icon,
        contentDescription = null,
        tint = tint,
        modifier = Modifier.size(32.dp).clip(RoundedCornerShape(16.dp)).clickable { onClick() }.padding(5.dp),
    )
}

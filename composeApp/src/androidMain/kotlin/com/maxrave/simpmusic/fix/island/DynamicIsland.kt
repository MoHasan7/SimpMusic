/*
 * SimpMusic Fix - a personal build of SimpMusic (GPL-3.0).
 *
 * The in-app Dynamic Island: a small luminous capsule drawn over other apps at the top of the
 * screen while music plays and SimpMusic is in the background. By default it sits at the top
 * centre inside the status bar (clear of the clock and the icons); "Around camera" hugs the
 * punch-hole instead. A tap morphs it into a card with controls.
 * It reads the app's own playback state (MediaPlayerHandler) and needs no service of its own: the
 * playback service already keeps the process alive while music plays.
 */

package com.maxrave.simpmusic.fix.island

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.ComposeView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.maxrave.domain.manager.DataStoreManager
import com.maxrave.domain.mediaservice.handler.MediaPlayerHandler
import com.maxrave.logger.Logger
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

object DynamicIsland : KoinComponent {
    private val handler: MediaPlayerHandler by inject()
    private val dataStore: DataStoreManager by inject()
    private val scope =
        CoroutineScope(
            SupervisorJob() + Dispatchers.Main.immediate +
                CoroutineExceptionHandler { _, e -> Logger.e(ISLAND_TAG, "island error: ${e::class.simpleName}: ${e.message}") },
        )

    private val foreground = MutableStateFlow(false)
    private val recheck = MutableStateFlow(0)
    private var startedActivities = 0
    private var installed = false
    private var observing = false
    private var app: Application? = null
    private var host: IslandHost? = null
    private var shownWith: Want? = null

    /** The top cutout an activity's window last reported, for phones whose Display has none. */
    internal var activityCutout: Rect? = null

    private data class Want(
        val enabled: Boolean,
        val aroundCamera: Boolean,
        val lyrics: Boolean,
        val foreground: Boolean,
        val playing: Boolean,
        val hasTrack: Boolean,
    )

    /** Called once from Application.onCreate, after Koin has started. */
    fun install(application: Application) {
        if (installed) return
        installed = true
        app = application
        application.registerActivityLifecycleCallbacks(
            object : Application.ActivityLifecycleCallbacks {
                override fun onActivityStarted(activity: Activity) {
                    startedActivities++
                    foreground.value = true
                    // Started only once the first screen is up, so the player handler is built
                    // the way the app normally builds it, never earlier from here.
                    if (!observing) {
                        observing = true
                        observe()
                    }
                }

                override fun onActivityResumed(activity: Activity) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        runCatching {
                            activity.window
                                ?.decorView
                                ?.rootWindowInsets
                                ?.displayCutout
                                ?.boundingRects
                                ?.firstOrNull { it.top < it.bottom && it.top < 200 }
                                ?.let { activityCutout = Rect(it) }
                        }
                    }
                }

                override fun onActivityStopped(activity: Activity) {
                    startedActivities = (startedActivities - 1).coerceAtLeast(0)
                    if (startedActivities == 0) {
                        recheck.value++
                        foreground.value = false
                    }
                }

                override fun onActivityCreated(
                    activity: Activity,
                    savedInstanceState: Bundle?,
                ) {}

                override fun onActivityPaused(activity: Activity) {}

                override fun onActivitySaveInstanceState(
                    activity: Activity,
                    outState: Bundle,
                ) {}

                override fun onActivityDestroyed(activity: Activity) {}
            },
        )
    }

    private fun observe() {
        scope.launch {
            val settings =
                combine(
                    dataStore.getString(ISLAND_PREF_KEY).map { it == "TRUE" },
                    dataStore.getString(ISLAND_POSITION_KEY).map { it == ISLAND_POSITION_CAMERA },
                    dataStore.getString(ISLAND_LYRICS_KEY).map { it == "TRUE" },
                ) { on, camera, lyrics -> Triple(on, camera, lyrics) }
            combine(
                settings,
                foreground,
                handler.controlState.map { it.isPlaying },
                handler.nowPlayingState.map { it.isNotEmpty() },
                recheck,
            ) { set, fg, playing, hasTrack, _ -> Want(set.first, set.second, set.third, fg, playing, hasTrack) }
                .distinctUntilChanged()
                .collectLatest { want ->
                    val show = want.enabled && !want.foreground && want.playing && want.hasTrack
                    if (show) {
                        // A changed position or lyrics setting rebuilds the window.
                        if (host != null && (shownWith?.aroundCamera != want.aroundCamera || shownWith?.lyrics != want.lyrics)) {
                            detach(want)
                        }
                        attach(want)
                    } else {
                        // Paused from the island itself: keep it a moment so play can be pressed again.
                        if (host != null && want.enabled && !want.foreground && want.hasTrack) delay(PAUSE_GRACE_MS)
                        detach(want)
                    }
                }
        }
    }

    private fun attach(want: Want) {
        val context = app ?: return
        if (host != null) return
        if (!Settings.canDrawOverlays(context)) {
            Logger.w(ISLAND_TAG, "not shown: \"Display over other apps\" is not granted")
            return
        }
        runCatching {
            host = IslandHost(context, handler, scope, want.aroundCamera, want.lyrics).also { it.show() }
            shownWith = want
            Logger.i(ISLAND_TAG, "shown ($want)")
        }.onFailure {
            host = null
            Logger.e(ISLAND_TAG, "could not show the island: ${it::class.simpleName}: ${it.message}")
        }
    }

    private fun detach(want: Want) {
        val current = host ?: return
        host = null
        runCatching { current.dismiss() }
            .onFailure { Logger.e(ISLAND_TAG, "could not remove the island: ${it.message}") }
        Logger.i(ISLAND_TAG, "hidden ($want)")
    }

    internal fun openApp(context: Context) {
        runCatching {
            context.packageManager.getLaunchIntentForPackage(context.packageName)?.let {
                it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                context.startActivity(it)
            }
        }.onFailure { Logger.e(ISLAND_TAG, "could not open the app: ${it.message}") }
    }

    private const val PAUSE_GRACE_MS = 6_000L
}

/** Where the island goes. All sizes in px unless named Dp. */
internal class IslandGeometry(
    val screenWidth: Int,
    val screenHeight: Int,
    val density: Float,
    val statusBar: Int,
    val hole: Rect?,
    val aroundCamera: Boolean,
) {
    private fun dp(v: Float): Int = (v * density).toInt()

    val screenWidthDp: Float get() = screenWidth / density

    /** Room round the capsule for its glow. */
    val marginDp: Float = 8f
    val margin: Int get() = dp(marginDp)

    /** "Around camera" only when there really is a small hole near the top. */
    val useCamera: Boolean
        get() = aroundCamera && hole != null && hole.width() < screenWidth / 3 && hole.top < statusBar * 2

    /** The capsule's height: about the status bar's, or the hole plus a thin rim. */
    val capsuleHeightDp: Float
        get() =
            if (useCamera) {
                (hole!!.height() / density + 6f).coerceIn(20f, 40f)
            } else {
                (statusBar / density - 4f).coerceIn(20f, 30f)
            }

    /** The blank stretch the camera sits in ("Around camera" only), from the capsule's left edge. */
    val blankDp: Float get() = if (useCamera) hole!!.width() / density + 6f else 0f

    /** Compact width: art + equaliser, or the lyric line when [lyric] is on. */
    fun compactWidthDp(lyric: Boolean): Float {
        val h = capsuleHeightDp
        val content = if (lyric) LYRIC_WIDTH_DP else h + 28f
        return if (useCamera) {
            (blankDp + content + 8f).coerceAtMost(screenWidthDp * (if (lyric) 0.55f else 0.30f))
        } else {
            (content + 12f).coerceAtMost(screenWidthDp * 0.48f)
        }
    }

    val expandedWidthDp: Float get() = minOf(screenWidthDp - 16f, 400f)
    val expandedHeightDp: Float get() = 176f

    /** The window (capsule + glow margin) for [expanded] 0..1, as x, y, width, height. */
    fun window(
        expanded: Float,
        lyric: Boolean,
    ): IntArray {
        val ch = dp(capsuleHeightDp)
        val cw = dp(compactWidthDp(lyric))
        val cx: Int
        val cy: Int
        if (useCamera) {
            cx = (hole!!.left - dp(3f)).coerceAtLeast(0)
            cy = hole.top - dp(3f)
        } else {
            cx = (screenWidth - cw) / 2
            cy = ((statusBar - ch) / 2).coerceAtLeast(dp(2f))
        }
        val ew = dp(expandedWidthDp)
        val eh = dp(expandedHeightDp)
        val ex = (screenWidth - ew) / 2
        val ey = cy
        val t = expanded.coerceIn(0f, 1.05f)
        fun lerp(a: Int, b: Int) = (a + (b - a) * t).toInt()
        return intArrayOf(
            lerp(cx, ex) - margin,
            lerp(cy, ey) - margin,
            lerp(cw, ew) + margin * 2,
            lerp(ch, eh) + margin * 2,
        )
    }

    companion object {
        const val LYRIC_WIDTH_DP = 188f

        fun measure(
            context: Context,
            aroundCamera: Boolean,
        ): IslandGeometry {
            val metrics = context.resources.displayMetrics
            val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val bounds =
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    wm.currentWindowMetrics.bounds
                } else {
                    Rect(0, 0, metrics.widthPixels, metrics.heightPixels)
                }
            var statusBar = 0
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                statusBar =
                    runCatching {
                        wm.currentWindowMetrics.windowInsets
                            .getInsetsIgnoringVisibility(android.view.WindowInsets.Type.statusBars())
                            .top
                    }.getOrDefault(0)
            }
            if (statusBar <= 0) {
                val id = context.resources.getIdentifier("status_bar_height", "dimen", "android")
                if (id > 0) statusBar = context.resources.getDimensionPixelSize(id)
            }
            if (statusBar <= 0) statusBar = (24 * metrics.density).toInt()
            var hole: Rect? = null
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                hole =
                    runCatching {
                        (context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager)
                            .getDisplay(Display.DEFAULT_DISPLAY)
                            ?.cutout
                            ?.boundingRects
                            ?.firstOrNull { it.top < it.bottom && it.top < 200 }
                    }.getOrNull()
            }
            if (hole == null) hole = DynamicIsland.activityCutout
            val g = IslandGeometry(bounds.width(), bounds.height(), metrics.density, statusBar, hole?.let { Rect(it) }, aroundCamera)
            Logger.i(
                ISLAND_TAG,
                "geometry: screen ${bounds.width()}x${bounds.height()}px, density ${metrics.density}, status bar ${statusBar}px, " +
                    "cutout ${hole?.toShortString() ?: "none"}, position ${if (g.useCamera) "around camera" else "centre"}" +
                    (if (aroundCamera && !g.useCamera) " (no usable hole, centre used)" else ""),
            )
            return g
        }
    }
}

/** One overlay window holding the island's Compose content, with the owners Compose needs. */
internal class IslandHost(
    private val context: Context,
    private val playerHandler: MediaPlayerHandler,
    private val scope: CoroutineScope,
    private val aroundCamera: Boolean,
    private val lyricsOn: Boolean,
) : LifecycleOwner,
    SavedStateRegistryOwner {
    private val lifecycleRegistry = LifecycleRegistry(this)
    private val savedStateController = SavedStateRegistryController.create(this)
    override val lifecycle: Lifecycle get() = lifecycleRegistry
    override val savedStateRegistry: SavedStateRegistry get() = savedStateController.savedStateRegistry

    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val geometry = mutableStateOf(IslandGeometry.measure(context, aroundCamera))
    private val expanded = mutableStateOf(false)

    /** Hidden while the status bar is hidden (fullscreen video, games) or in landscape. */
    private val hidden = mutableStateOf(false)
    private var statusBarVisible = true
    private var root: FrameLayout? = null
    private var lastWindow = IntArray(4)

    private val params =
        WindowManager
            .LayoutParams(
                1,
                1,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                    WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
                    WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
                title = "SimpMusic Fix island"
            }

    /** Moves and sizes the window to the capsule's current shape (called each animation frame). */
    fun place(
        expandedFraction: Float,
        lyric: Boolean,
    ) {
        val w = geometry.value.window(expandedFraction, lyric)
        if (w.contentEquals(lastWindow)) return
        lastWindow = w
        params.x = w[0]
        params.y = w[1]
        params.width = w[2]
        params.height = w[3]
        root?.let { runCatching { windowManager.updateViewLayout(it, params) } }
    }

    private fun updateHidden() {
        val landscape = context.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        val hide = landscape || !statusBarVisible
        if (hide != hidden.value) {
            hidden.value = hide
            Logger.i(ISLAND_TAG, if (hide) "hidden: ${if (landscape) "landscape" else "status bar hidden"}" else "visible again")
            if (hide) expanded.value = false
            params.flags =
                if (hide) {
                    params.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                } else {
                    params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
                }
            root?.let { runCatching { windowManager.updateViewLayout(it, params) } }
        }
    }

    fun show() {
        savedStateController.performRestore(null)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
        val compose =
            ComposeView(context).apply {
                setContent {
                    IslandContent(
                        handler = playerHandler,
                        geometry = geometry.value,
                        expanded = expanded.value,
                        hidden = hidden.value,
                        lyricsOn = lyricsOn,
                        scope = scope,
                        place = ::place,
                        onTap = { expanded.value = !expanded.value },
                        onCollapse = { expanded.value = false },
                        onLongPress = {
                            expanded.value = false
                            DynamicIsland.openApp(context)
                        },
                    )
                }
            }
        val frame =
            object : FrameLayout(context) {
                override fun dispatchTouchEvent(event: MotionEvent): Boolean {
                    if (event.actionMasked == MotionEvent.ACTION_OUTSIDE) {
                        if (expanded.value) expanded.value = false
                        return false
                    }
                    return super.dispatchTouchEvent(event)
                }

                override fun onConfigurationChanged(newConfig: Configuration?) {
                    super.onConfigurationChanged(newConfig)
                    geometry.value = IslandGeometry.measure(context, aroundCamera)
                    updateHidden()
                }
            }
        frame.setOnApplyWindowInsetsListener { view, insets ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val visible = insets.isVisible(android.view.WindowInsets.Type.statusBars())
                if (visible != statusBarVisible) {
                    statusBarVisible = visible
                    updateHidden()
                }
            }
            view.onApplyWindowInsets(insets)
        }
        frame.setViewTreeLifecycleOwner(this)
        frame.setViewTreeSavedStateRegistryOwner(this)
        frame.addView(compose)
        root = frame
        val w = geometry.value.window(0f, false)
        lastWindow = w
        params.x = w[0]
        params.y = w[1]
        params.width = w[2]
        params.height = w[3]
        windowManager.addView(frame, params)
        updateHidden()
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_START)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
    }

    fun dismiss() {
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
        root?.let { windowManager.removeViewImmediate(it) }
        root = null
    }
}

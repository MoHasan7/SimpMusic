/*
 * SimpMusic Fix - a personal build of SimpMusic (GPL-3.0).
 *
 * The in-app Dynamic Island: a pill drawn over other apps at the top of the screen, around the
 * display cutout (the punch-hole camera), while music plays and SimpMusic is in the background.
 * It reads the app's own playback state (MediaPlayerHandler) and needs no service of its own: the
 * playback service already keeps the process alive while music plays.
 */

package com.maxrave.simpmusic.fix.island

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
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

    /** The top cutout an activity's window last reported, for phones whose Display has none. */
    internal var activityCutout: Rect? = null

    private data class Want(
        val enabled: Boolean,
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
            combine(
                dataStore.getString(ISLAND_PREF_KEY).map { it == "TRUE" },
                foreground,
                handler.controlState.map { it.isPlaying },
                handler.nowPlayingState.map { it.isNotEmpty() },
                recheck,
            ) { enabled, fg, playing, hasTrack, _ -> Want(enabled, fg, playing, hasTrack) }
                .distinctUntilChanged()
                .collectLatest { want ->
                    val show = want.enabled && !want.foreground && want.playing && want.hasTrack
                    if (show) {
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
            host = IslandHost(context, handler, scope).also { it.show() }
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

/** Where the pill goes: around the top cutout when there is one, else top centre. All in px. */
internal class IslandGeometry(
    val screenWidth: Int,
    val density: Float,
    val hole: Rect?,
) {
    val holeCenterX: Int get() = hole?.centerX() ?: (screenWidth / 2)
    val holeCenterY: Int get() = hole?.centerY() ?: (statusMargin + compactHeight / 2)
    val holeWidthDp: Float get() = (hole?.width() ?: 0) / density
    val holeHeightDp: Float get() = (hole?.height() ?: 0) / density

    private val statusMargin: Int get() = (8 * density).toInt()

    /** The pill's compact size in dp (see IslandContent, which draws exactly this). */
    val compactHeightDp: Float get() = maxOf(holeHeightDp + 10f, 34f)
    val compactWidthDp: Float get() = SIDE_DP * 2 + gapDp
    val gapDp: Float get() = if (hole != null) holeWidthDp + 10f else 10f
    val expandedWidthDp: Float get() = minOf(screenWidth / density - 16f, 420f)

    val compactHeight: Int get() = (compactHeightDp * density).toInt()

    fun x(expanded: Boolean): Int {
        val margin = (6 * density).toInt()
        return if (expanded) {
            ((screenWidth - expandedWidthDp * density) / 2).toInt().coerceAtLeast(0)
        } else {
            val width = (compactWidthDp * density).toInt()
            (holeCenterX - width / 2).coerceIn(margin, (screenWidth - width - margin).coerceAtLeast(margin))
        }
    }

    fun y(): Int = (holeCenterY - compactHeight / 2).coerceAtLeast(0)

    companion object {
        const val SIDE_DP = 62f

        fun measure(context: Context): IslandGeometry {
            val metrics = context.resources.displayMetrics
            val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val width =
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    wm.currentWindowMetrics.bounds.width()
                } else {
                    metrics.widthPixels
                }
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
            // A cutout wider than half the screen is a notch bar, not a hole; centre on it all the same.
            Logger.i(
                ISLAND_TAG,
                "geometry: screen ${width}px wide, density ${metrics.density}, cutout ${hole?.toShortString() ?: "none (top centre)"}",
            )
            return IslandGeometry(width, metrics.density, hole?.let { Rect(it) })
        }
    }
}

/** One overlay window holding the island's Compose content, with the owners Compose needs. */
internal class IslandHost(
    private val context: Context,
    private val playerHandler: MediaPlayerHandler,
    private val scope: CoroutineScope,
) : LifecycleOwner,
    SavedStateRegistryOwner {
    private val lifecycleRegistry = LifecycleRegistry(this)
    private val savedStateController = SavedStateRegistryController.create(this)
    override val lifecycle: Lifecycle get() = lifecycleRegistry
    override val savedStateRegistry: SavedStateRegistry get() = savedStateController.savedStateRegistry

    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val geometry = IslandGeometry.measure(context)
    private val expanded = mutableStateOf(false)
    private var root: FrameLayout? = null

    private val params =
        WindowManager
            .LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                    WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = geometry.x(false)
                y = geometry.y()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
                title = "SimpMusic Fix island"
            }

    fun show() {
        savedStateController.performRestore(null)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
        val compose =
            ComposeView(context).apply {
                setContent {
                    IslandContent(
                        handler = playerHandler,
                        geometry = geometry,
                        expanded = expanded.value,
                        scope = scope,
                        onTap = { setExpanded(!expanded.value) },
                        onLongPress = { DynamicIsland.openApp(context) },
                    )
                }
            }
        val frame =
            object : FrameLayout(context) {
                override fun dispatchTouchEvent(event: MotionEvent): Boolean {
                    if (event.actionMasked == MotionEvent.ACTION_OUTSIDE) {
                        if (expanded.value) setExpanded(false)
                        return false
                    }
                    return super.dispatchTouchEvent(event)
                }
            }
        frame.setViewTreeLifecycleOwner(this)
        frame.setViewTreeSavedStateRegistryOwner(this)
        frame.addView(compose)
        root = frame
        windowManager.addView(frame, params)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_START)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
    }

    private fun setExpanded(value: Boolean) {
        expanded.value = value
        params.x = geometry.x(value)
        root?.let { runCatching { windowManager.updateViewLayout(it, params) } }
    }

    fun dismiss() {
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
        root?.let { windowManager.removeViewImmediate(it) }
        root = null
    }
}

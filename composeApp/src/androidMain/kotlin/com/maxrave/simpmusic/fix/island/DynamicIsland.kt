/*
 * SimpMusic Fix - a personal build of SimpMusic (GPL-3.0).
 *
 * The in-app Dynamic Island: an opaque black pill at the top of the screen while music plays and
 * SimpMusic is in the background.
 *  - Around camera (automatic on phones with a small punch-hole, such as the OnePlus 8): the pill's
 *    left cap is concentric with the camera hole; the cover, the live lyric line and the equaliser
 *    grow to the right of it, over the clock, the way the iPhone's island covers what is under it.
 *  - Centre: top middle. Below status bar: a floating pill just under the status bar.
 * A tap opens a card with controls below; holding opens the app.
 *
 * Two hosts: with the optional accessibility service on (Settings › Dynamic Island), the island is a
 * TYPE_ACCESSIBILITY_OVERLAY window, drawn above the status bar; otherwise a "Display over other
 * apps" window, which Android always keeps under the status bar, so then the lyric pill and the card
 * drop below the status bar instead of fighting its icons.
 *
 * Ideas borrowed (code written anew here):
 *  - ajitpal/dynamic-island-android (MIT, (c) 2026 Ajit Kumar Pal): accessibility-overlay host;
 *    camera hole from Display.getCutout() sanity-checked against the status-bar height; resting
 *    island == the hole; a window that does not move sideways while the island animates.
 *  - DevSaif16/Notchify: the hole from DisplayCutout.getCutoutPath() bounds rather than the bounding
 *    rect, which OEMs stretch to the top edge; the compact pill grows to the right of the camera with
 *    the camera in its left cap; calibration offsets and a ring.
 *  - jooossshhhhh/ocaps (Apache-2.0): a top-attached bounding rect taller than wide is a round hole
 *    at its bottom (diameter = width); Oplus/ColorOS "ro.oplus.display.screenhole.positon" property
 *    as a hardware hole rect (OnePlus runs ColorOS underneath).
 *  - dylanneve1/islet (Apache-2.0): re-measure on every configuration change.
 */

package com.maxrave.simpmusic.fix.island

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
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
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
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
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

internal enum class IslandPos { CAMERA, CENTRE, BELOW }

/** Calibration, in dp (offsets, hole size) and percent of fully round (corner). */
internal data class IslandCal(
    val dx: Float = 0f,
    val dy: Float = 0f,
    val dSize: Float = 0f,
    val corner: Float = 100f,
)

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
    internal val calibrating = MutableStateFlow(false)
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
        val position: String?,
        val lyrics: Boolean,
        val cal: IslandCal,
        val accessibility: Boolean,
        val calibrating: Boolean,
        val foreground: Boolean,
        val playing: Boolean,
        val hasTrack: Boolean,
    ) {
        /** What the window is built from: a change here rebuilds it. */
        val build get() = listOf(position, lyrics, cal, accessibility, calibrating)

        fun describe() =
            "enabled=$enabled, in app=$foreground, playing=$playing, hasTrack=$hasTrack, accessibility=$accessibility, " +
                "position=${position ?: "auto"}, lyrics=$lyrics, cal=$cal, calibrating=$calibrating"
    }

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

    private fun tenths(v: String?): Float = (v?.toIntOrNull() ?: 0) / 10f

    private fun observe() {
        scope.launch {
            val cal =
                combine(
                    dataStore.getString(ISLAND_CAL_X_KEY),
                    dataStore.getString(ISLAND_CAL_Y_KEY),
                    dataStore.getString(ISLAND_CAL_SIZE_KEY),
                    dataStore.getString(ISLAND_CAL_CORNER_KEY),
                ) { x, y, size, corner ->
                    IslandCal(tenths(x), tenths(y), tenths(size), (corner?.toFloatOrNull() ?: 100f).coerceIn(20f, 100f))
                }
            val settings =
                combine(
                    dataStore.getString(ISLAND_PREF_KEY).map { it == "TRUE" },
                    dataStore.getString(ISLAND_POSITION_KEY),
                    dataStore.getString(ISLAND_LYRICS_KEY).map { it != "FALSE" },
                    cal,
                    IslandAccessibilityService.connected,
                ) { on, pos, lyrics, c, acc -> Want(on, pos, lyrics, c, acc, false, false, false, false) }
            combine(
                settings,
                calibrating,
                foreground,
                handler.controlState.map { it.isPlaying },
                combine(handler.nowPlayingState.map { it.isNotEmpty() }, recheck) { has, _ -> has },
            ) { set, cali, fg, playing, hasTrack ->
                set.copy(calibrating = cali, foreground = fg, playing = playing, hasTrack = hasTrack)
            }.distinctUntilChanged()
                .collectLatest { want ->
                    // collectLatest cancels the delays below when the inputs change again, so a
                    // value that flaps (buffering, a re-emitting flow, the service reconnecting)
                    // never gets to attach or detach the window: only a state that holds does.
                    IslandLog.verbose("inputs", "inputs: ${want.describe()}")
                    val show = want.calibrating || (want.enabled && !want.foreground && want.playing && want.hasTrack)
                    if (show) {
                        val rebuild = host != null && shownWith?.build != want.build
                        if (host == null || rebuild) delay(SHOW_STABLE_MS)
                        if (rebuild) {
                            IslandLog.event("rebuild", "rebuild #${++rebuilds}: settings changed ${shownWith?.build} -> ${want.build}")
                            detach(want, animate = false, reason = "rebuild")
                        }
                        attach(want)
                    } else {
                        if (host != null) {
                            // Turned off, opened the app, or calibration ended: go at once.
                            val explicit = !want.enabled || want.foreground || (shownWith?.calibrating == true && !want.calibrating)
                            when {
                                explicit -> {}
                                // Paused from the island itself: keep it a moment so play can be pressed again.
                                want.hasTrack && !want.playing -> delay(PAUSE_GRACE_MS)
                                else -> delay(HIDE_STABLE_MS)
                            }
                        }
                        detach(want, animate = true, reason = hideReason(want))
                    }
                }
        }
        // Which app is in front, as the accessibility service sees it: never used for visibility
        // (SimpMusic's own screens are known from its activities), only recorded while recording.
        scope.launch {
            IslandAccessibilityService.foregroundPackage.collect { pkg ->
                if (pkg != null) IslandLog.verbose("fgpkg", "window in front: $pkg")
            }
        }
    }

    private fun hideReason(want: Want): String =
        when {
            !want.enabled && !want.calibrating -> "setting off"
            want.foreground -> "SimpMusic is open"
            !want.hasTrack -> "nothing queued"
            !want.playing -> "paused (after ${PAUSE_GRACE_MS / 1000}s grace)"
            else -> "?"
        }

    /** One line for the diagnostics report: what the island is doing right now. */
    internal fun describeState(): String =
        buildString {
            append("window ${if (host != null) "attached" else "not attached"}")
            shownWith?.let { append(", built with ${it.describe()}") }
            host?.let { append(", ${it.describe()}") }
            append(", attaches=$attaches detaches=$detaches rebuilds=$rebuilds, in app=${foreground.value}, calibrating=${calibrating.value}")
        }

    /** Whether a SimpMusic screen is in front. */
    internal val inApp: Boolean get() = foreground.value

    private var attaches = 0
    private var detaches = 0
    private var rebuilds = 0

    private fun attach(want: Want) {
        val context = app ?: return
        if (host != null) return
        val service = IslandAccessibilityService.instance
        val useService = want.accessibility && service != null
        if (!useService && !Settings.canDrawOverlays(context)) {
            IslandLog.event("noperm", "not shown: neither the island accessibility service nor \"Display over other apps\" is on", minGapMs = 60_000)
            return
        }
        runCatching {
            host =
                IslandHost(
                    context = if (useService) service!! else context,
                    windowType =
                        if (useService) {
                            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
                        } else {
                            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                        },
                    playerHandler = handler,
                    scope = scope,
                    positionSetting = want.position,
                    cal = want.cal,
                    lyricsOn = want.lyrics,
                    calibrating = want.calibrating,
                ).also { it.show() }
            shownWith = want
            IslandLog.event(
                "attach",
                "attach #${++attaches}: shown via ${if (useService) "accessibility overlay (above the status bar)" else "display over other apps (under the status bar)"}; ${want.describe()}; ${host?.describe()}",
            )
        }.onFailure {
            host = null
            Logger.e(ISLAND_TAG, "could not show the island: ${it::class.simpleName}: ${it.message}")
        }
    }

    private fun detach(
        want: Want,
        animate: Boolean,
        reason: String,
    ) {
        val current = host ?: return
        host = null
        shownWith = null
        IslandLog.event("detach", "detach #${++detaches}: $reason; ${want.describe()}; ${current.describe()}")
        // Removed on the island's own scope, never in the collector: a newer input cancels the
        // collector, and a window left half-removed would stay on screen (invisible but there).
        if (animate) current.leaving.value = true
        scope.launch {
            if (animate) delay(LEAVE_MS)
            runCatching { current.dismiss() }
                .onFailure { Logger.e(ISLAND_TAG, "could not remove the island: ${it.message}") }
        }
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
    private const val SHOW_STABLE_MS = 250L
    private const val HIDE_STABLE_MS = 1_500L
    internal const val LEAVE_MS = 260L
}

/** The camera hole as a circle, in screen px. */
internal class IslandHole(
    val cx: Float,
    val cy: Float,
    val r: Float,
    val source: String,
)

/** Where everything goes, in screen px. */
internal class IslandGeometry(
    val screenWidth: Int,
    val screenHeight: Int,
    val density: Float,
    val statusBar: Int,
    /** The detected hole with calibration applied, or null. */
    val hole: IslandHole?,
    val position: IslandPos,
    val cal: IslandCal,
    /** True when drawn above the status bar (accessibility host). */
    val aboveStatusBar: Boolean,
) {
    fun dp(v: Float): Float = v * density

    /** The pill's height. */
    val pillH: Float =
        when (position) {
            IslandPos.CAMERA -> hole!!.r * 2 + dp(RIM_DP) * 2
            IslandPos.CENTRE -> statusBar + dp(4f)
            IslandPos.BELOW -> dp(32f)
        }

    val pillTop: Float =
        when (position) {
            IslandPos.CAMERA -> max(0f, hole!!.cy - pillH / 2)
            IslandPos.CENTRE -> 0f
            IslandPos.BELOW -> statusBar + dp(6f)
        }

    /** Corner radius for a shape of height [h]. */
    fun corner(h: Float): Float = h / 2f * (cal.corner / 100f)

    val coverSize: Float get() = pillH * 0.72f
    val eqWidth: Float get() = dp(18f)
    val maxLyricWidth: Float get() = screenWidth * 0.60f

    /** Room for the hole in the pill's left cap (Around camera). */
    private val capW: Float get() = if (position == IslandPos.CAMERA) pillH else 0f

    /** Fixed parts of the compact pill (everything but the lyric text). */
    val fixedW: Float get() = capW + (if (position == IslandPos.CAMERA) dp(2f) else dp(6f)) + coverSize + dp(8f) + eqWidth + dp(10f)

    private fun pillAt(
        w: Float,
        h: Float = pillH,
        top: Float = pillTop,
    ): RectF =
        if (position == IslandPos.CAMERA) {
            val left = hole!!.cx - pillH / 2
            RectF(left, top, left + w, top + h)
        } else {
            val left = (screenWidth - w) / 2
            RectF(left, top, left + w, top + h)
        }

    /** Just around the hole (Around camera), a small capsule otherwise. */
    fun resting(): RectF = if (position == IslandPos.CAMERA) pillAt(pillH + dp(22f)) else pillAt(max(dp(110f), fixedW))

    /** Cover + equaliser, plus [textW] of lyric when one shows. */
    fun compact(textW: Float): RectF {
        val w = min(if (textW > 0) fixedW + textW + dp(8f) else fixedW, max(maxLyricWidth, fixedW))
        // Under the status bar ("Display over other apps"), a lyric pill drops below it.
        if (textW > 0 && !aboveStatusBar && position != IslandPos.BELOW) {
            val h = dp(32f)
            val top = statusBar + dp(6f)
            return if (position == IslandPos.CAMERA) {
                val left = max(dp(8f), hole!!.cx - pillH / 2)
                RectF(left, top, left + w, top + h)
            } else {
                val left = (screenWidth - w) / 2
                RectF(left, top, left + w, top + h)
            }
        }
        return pillAt(w)
    }

    fun expanded(): RectF {
        val w = min(screenWidth - dp(16f), dp(400f))
        val left = (screenWidth - w) / 2
        val top = if (aboveStatusBar) max(dp(4f), pillTop) else statusBar + dp(6f)
        return RectF(left, top, left + w, top + dp(176f))
    }

    companion object {
        const val RIM_DP = 4f

        fun measure(
            context: Context,
            positionSetting: String?,
            cal: IslandCal,
            aboveStatusBar: Boolean,
        ): IslandGeometry {
            val metrics = context.resources.displayMetrics
            val density = metrics.density
            val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val bounds =
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    wm.maximumWindowMetrics.bounds
                } else {
                    Rect(0, 0, metrics.widthPixels, metrics.heightPixels)
                }
            val sw = bounds.width()
            val statusBar = statusBarHeight(context, wm, density)
            val raw = detectHole(context, sw, statusBar, density)
            val hole =
                raw?.let {
                    IslandHole(
                        cx = it.cx + cal.dx * density,
                        cy = it.cy + cal.dy * density,
                        r = (it.r + cal.dSize * density / 2f).coerceAtLeast(3f * density),
                        source = it.source,
                    )
                }
            // Automatic: around the camera on a phone with a small off-centre hole (OnePlus 8).
            val auto = if (hole != null && abs(hole.cx - sw / 2f) > sw * 0.15f) IslandPos.CAMERA else IslandPos.CENTRE
            val position =
                when (positionSetting) {
                    ISLAND_POSITION_CAMERA -> if (hole != null) IslandPos.CAMERA else IslandPos.CENTRE
                    ISLAND_POSITION_CENTRE -> IslandPos.CENTRE
                    ISLAND_POSITION_BELOW -> IslandPos.BELOW
                    else -> auto
                }
            val g = IslandGeometry(sw, bounds.height(), density, statusBar, hole, position, cal, aboveStatusBar)
            IslandLog.event(
                "geometry",
                "geometry: screen ${sw}x${bounds.height()}px, density $density, status bar ${statusBar}px, " +
                    "hole ${raw?.let { "(${it.cx.toInt()},${it.cy.toInt()}) r=${it.r.toInt()} from ${it.source}" } ?: "none"}, " +
                    "calibration $cal, position $position (setting ${positionSetting ?: "auto"}), pill h=${g.pillH.toInt()}px top=${g.pillTop.toInt()}px, " +
                    "host ${if (aboveStatusBar) "accessibility" else "overlay"}",
            )
            return g
        }

        fun statusBarHeight(
            context: Context,
            wm: WindowManager,
            density: Float,
        ): Int {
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
            if (statusBar !in (16 * density).toInt()..(64 * density).toInt()) statusBar = (28 * density).toInt()
            return statusBar
        }

        /**
         * The camera hole: the cutout path's bounds first (OEMs stretch the bounding rect to the top
         * edge), then OnePlus/OPPO's hardware hole property, then the bounding rect read as a round
         * hole at its bottom when it hangs from the top edge. Anything bigger than a hole is ignored.
         */
        fun detectHole(
            context: Context,
            screenWidth: Int,
            statusBar: Int,
            density: Float,
        ): IslandHole? {
            val display =
                runCatching {
                    (context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager).getDisplay(Display.DEFAULT_DISPLAY)
                }.getOrNull()
            fun plausible(r: RectF) = !r.isEmpty && r.top < statusBar * 2 && r.width() < screenWidth / 4f && r.height() < statusBar * 2.5f

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                runCatching {
                    val path = display?.cutout?.cutoutPath
                    if (path != null && !path.isEmpty) {
                        val b = RectF()
                        @Suppress("DEPRECATION")
                        path.computeBounds(b, true)
                        // A path can hold several shapes; only a small top one is a punch-hole.
                        if (plausible(b) && b.height() <= b.width() * 1.4f) {
                            return IslandHole(b.centerX(), b.centerY(), min(b.width(), b.height()) / 2f, "cutout path")
                        }
                    }
                }
            }
            oplusHole()?.let { r ->
                if (plausible(r)) return IslandHole(r.centerX(), r.centerY(), min(r.width(), r.height()) / 2f, "oplus screenhole property")
            }
            val rect =
                (
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        runCatching { display?.cutout?.boundingRects?.firstOrNull { it.top < statusBar * 2 && it.top < it.bottom } }.getOrNull()
                    } else {
                        null
                    }
                ) ?: DynamicIsland.activityCutout
            if (rect != null) {
                val r = RectF(rect)
                if (plausible(r)) {
                    return if (r.top <= 1f && r.height() > r.width() * 1.2f) {
                        val rad = r.width() / 2f
                        IslandHole(r.centerX(), r.bottom - rad, rad, "bounding rect (top-attached)")
                    } else {
                        IslandHole(r.centerX(), r.centerY(), min(r.width(), r.height()) / 2f, "bounding rect")
                    }
                }
            }
            return null
        }

        /** OnePlus/OPPO (ColorOS) report the hole as "left,top:right,bottom" in a system property. */
        @SuppressLint("PrivateApi")
        private fun oplusHole(): RectF? =
            runCatching {
                val sp = Class.forName("android.os.SystemProperties")
                val get = sp.getMethod("get", String::class.java, String::class.java)
                val raw =
                    listOf("ro.oplus.display.screenhole.positon", "ro.oppo.screenhole.positon")
                        .firstNotNullOfOrNull { (get.invoke(null, it, "") as? String)?.trim()?.takeIf { v -> v.isNotEmpty() } }
                        ?: return@runCatching null
                val parts = raw.split(':')
                if (parts.size < 2) return@runCatching null
                val n = (parts[0].split(',') + parts[1].split(',')).mapNotNull { it.trim().toFloatOrNull() }
                if (n.size != 4 || n[2] <= n[0] || n[3] <= n[1]) null else RectF(n[0], n[1], n[2], n[3])
            }.getOrNull()
    }
}

/** One overlay window holding the island's Compose content, with the owners Compose needs. */
internal class IslandHost(
    private val context: Context,
    private val windowType: Int,
    private val playerHandler: MediaPlayerHandler,
    private val scope: CoroutineScope,
    private val positionSetting: String?,
    private val cal: IslandCal,
    private val lyricsOn: Boolean,
    private val calibrating: Boolean,
) : LifecycleOwner,
    SavedStateRegistryOwner {
    private val lifecycleRegistry = LifecycleRegistry(this)
    private val savedStateController = SavedStateRegistryController.create(this)
    override val lifecycle: Lifecycle get() = lifecycleRegistry
    override val savedStateRegistry: SavedStateRegistry get() = savedStateController.savedStateRegistry

    private val aboveStatusBar = windowType == WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val geometry = mutableStateOf(IslandGeometry.measure(context, positionSetting, cal, aboveStatusBar))
    private val expanded = mutableStateOf(false)
    val leaving = mutableStateOf(false)

    /** The window's rect in screen px; the content draws the island inside it at an offset. */
    private val windowRect = mutableStateOf(Rect())

    /** Hidden while the status bar is hidden (fullscreen video, games) or in landscape. */
    private val hidden = mutableStateOf(false)
    private var statusBarVisible = true
    private var root: FrameLayout? = null

    private val params =
        WindowManager
            .LayoutParams(
                1,
                1,
                windowType,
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

    private val mainHandler = Handler(Looper.getMainLooper())
    private var pendingShrink: Runnable? = null
    private var sampler: Job? = null
    private var resizes = 0
    private var hides = 0
    private var shows = 0
    private var lastTarget: RectF? = null

    private fun padded(rect: RectF): Rect {
        val m = (6 * geometry.value.density).toInt()
        return Rect(
            (rect.left.toInt() - m).coerceAtLeast(0),
            (rect.top.toInt() - m).coerceAtLeast(0),
            rect.right.toInt() + m,
            rect.bottom.toInt() + m,
        )
    }

    private fun applyWindow(
        r: Rect,
        why: String,
    ) {
        if (r == windowRect.value) return
        windowRect.value = r
        params.x = r.left
        params.y = r.top
        params.width = r.width().coerceAtLeast(1)
        params.height = r.height().coerceAtLeast(1)
        resizes++
        IslandLog.verbose("resize", "window $why #$resizes -> ${r.toShortString()}")
        root?.let { runCatching { windowManager.updateViewLayout(it, params) } }
    }

    /**
     * Makes the window cover [rect] (screen px) plus a small margin. Idempotent, with hysteresis:
     * it grows at once to hold both what it holds now and [rect], and shrinks to [rect] only once
     * no other shape has been asked for in [SHRINK_SETTLE_MS], so a lyric line that changes, or a
     * spring that settles, never makes Android re-lay the window out twice in a row. The target
     * shape never depends on the window rect, so this cannot feed back into itself.
     */
    fun cover(rect: RectF) {
        lastTarget = RectF(rect)
        val want = padded(rect)
        pendingShrink?.let { mainHandler.removeCallbacks(it) }
        pendingShrink = null
        val cur = windowRect.value
        if (cur.isEmpty || !cur.contains(want)) {
            val grown = if (cur.isEmpty) Rect(want) else Rect(cur).apply { union(want) }
            applyWindow(grown, "grow")
        }
        if (windowRect.value != want) {
            pendingShrink =
                Runnable {
                    pendingShrink = null
                    if (root != null) applyWindow(want, "settle")
                }.also { mainHandler.postDelayed(it, SHRINK_SETTLE_MS) }
        }
    }

    /**
     * Whether the status bar is showing, read from the display's own insets state
     * (WindowManager.currentWindowMetrics), not from this window's insets: a small
     * TYPE_ACCESSIBILITY_OVERLAY window above the status bar is not given the status bar's insets
     * the way an app window is, and OxygenOS reported them differently on every resize, which hid
     * and showed the island over and over. Null when Android cannot tell (before Android 11).
     */
    private fun readStatusBarVisible(): Boolean? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        return runCatching {
            val insets = windowManager.currentWindowMetrics.windowInsets
            val type = android.view.WindowInsets.Type.statusBars()
            insets.isVisible(type) || insets.getInsets(type).top > 0
        }.getOrNull()
    }

    /** Polls [readStatusBarVisible] and debounces it: hidden only after [HIDE_AFTER_MS] hidden, back after [SHOW_AFTER_MS] showing. */
    private fun startSampler() {
        sampler =
            scope.launch {
                var raw: Boolean? = statusBarVisible
                var rawSince = SystemClock.elapsedRealtime()
                while (isActive) {
                    delay(SAMPLE_MS)
                    val v = withContext(Dispatchers.Default) { readStatusBarVisible() } ?: true
                    val now = SystemClock.elapsedRealtime()
                    if (v != raw) {
                        IslandLog.verbose("sbraw", "status bar ${if (v) "showing" else "hidden"} (display insets, raw)")
                        raw = v
                        rawSince = now
                    }
                    val held = now - rawSince
                    if (v != statusBarVisible && held >= (if (v) SHOW_AFTER_MS else HIDE_AFTER_MS)) {
                        statusBarVisible = v
                        updateHidden("status bar ${if (v) "showing" else "hidden"} for ${held}ms")
                    }
                }
            }
    }

    private fun updateHidden(cause: String) {
        val landscape = context.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        val hide = !calibrating && (landscape || !statusBarVisible)
        if (hide != hidden.value) {
            hidden.value = hide
            if (hide) hides++ else shows++
            IslandLog.event(
                "hidden",
                if (hide) {
                    "hidden #$hides: ${if (landscape) "landscape" else "status bar hidden (fullscreen app)"} ($cause); ${describe()}"
                } else {
                    "visible again #$shows ($cause); ${describe()}"
                },
            )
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

    /** The window and island state, for the logs and the diagnostics report. */
    fun describe(): String =
        "host ${if (aboveStatusBar) "accessibility" else "overlay"}, window ${windowRect.value.toShortString()}, " +
            "shape ${lastTarget?.let { "[${it.left.toInt()},${it.top.toInt()}][${it.right.toInt()},${it.bottom.toInt()}]" } ?: "-"}, " +
            "statusBarVisible=$statusBarVisible, hidden=${hidden.value}, expanded=${expanded.value}, position=${geometry.value.position}, " +
            "resizes=$resizes hides=$hides shows=$shows"

    fun show() {
        savedStateController.performRestore(null)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
        val compose =
            ComposeView(context).apply {
                setContent {
                    IslandContent(
                        handler = playerHandler,
                        geometry = geometry.value,
                        window = windowRect.value,
                        expanded = expanded.value,
                        hidden = hidden.value,
                        leaving = leaving.value,
                        lyricsOn = lyricsOn,
                        calibrating = calibrating,
                        scope = scope,
                        cover = ::cover,
                        onTap = { if (!calibrating) expanded.value = !expanded.value },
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
                    geometry.value = IslandGeometry.measure(context, positionSetting, cal, aboveStatusBar)
                    updateHidden("configuration changed")
                }
            }
        frame.setOnApplyWindowInsetsListener { view, insets ->
            // Recorded only: this small window's own insets are not trusted (see readStatusBarVisible).
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                IslandLog.verbose("ownInsets", "own window insets say status bar visible=${insets.isVisible(android.view.WindowInsets.Type.statusBars())} (ignored)")
            }
            view.onApplyWindowInsets(insets)
        }
        frame.setViewTreeLifecycleOwner(this)
        frame.setViewTreeSavedStateRegistryOwner(this)
        frame.addView(compose)
        root = frame
        // Starts at the resting shape; the content covers whatever it grows into.
        val start = geometry.value.resting()
        val m = (6 * geometry.value.density).toInt()
        val r = Rect((start.left.toInt() - m).coerceAtLeast(0), (start.top.toInt() - m).coerceAtLeast(0), start.right.toInt() + m, start.bottom.toInt() + m)
        windowRect.value = r
        params.x = r.left
        params.y = r.top
        params.width = r.width()
        params.height = r.height()
        statusBarVisible = readStatusBarVisible() ?: true
        windowManager.addView(frame, params)
        updateHidden("shown")
        startSampler()
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_START)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
    }

    fun dismiss() {
        sampler?.cancel()
        sampler = null
        pendingShrink?.let { mainHandler.removeCallbacks(it) }
        pendingShrink = null
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
        root?.let { windowManager.removeViewImmediate(it) }
        root = null
    }

    private companion object {
        const val SHRINK_SETTLE_MS = 500L
        const val SAMPLE_MS = 250L
        const val HIDE_AFTER_MS = 700L
        const val SHOW_AFTER_MS = 300L
    }
}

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
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.Toast
import android.widget.FrameLayout
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.unit.IntOffset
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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

internal enum class IslandPos { CAMERA, CENTRE, BELOW }

/** Calibration, in dp (offsets, hole size) and percent of fully round (corner). */
internal data class IslandCal(
    val dx: Float = 0f,
    val dy: Float = 0f,
    val dSize: Float = 0f,
    val corner: Float = 100f,
)

/** Where the user dragged the island, in dp from its home spot; [centred] anchors it at the top centre. */
internal data class IslandOffset(
    val dx: Float = 0f,
    val dy: Float = 0f,
    val centred: Boolean = false,
) {
    val isHome: Boolean get() = !centred && abs(dx) < 0.05f && abs(dy) < 0.05f
}

/** Everything the window draws from that can change while it stays attached. */
internal data class IslandLook(
    val position: String?,
    val lyrics: Boolean,
    val cal: IslandCal,
    val offset: IslandOffset,
    val twoLine: Boolean,
    val calibrating: Boolean,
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

    /**
     * Hidden by the user (dropped on the close target, flicked up, or "Hide island" in the card's
     * menu). It stays hidden until SimpMusic is opened, or playback starts again after being paused
     * or stopped for a moment ([RESUME_AFTER_PAUSE_MS], so a track change's short buffering does
     * not count).
     */
    internal val userHidden = MutableStateFlow(false)
    private var pausedSince = 0L
    private var hideToastShown = false

    /** Set when the media notification was swiped away while paused; cleared when music plays again. */
    private val notificationGone = MutableStateFlow(false)
    private var startedActivities = 0
    private var installed = false
    private var observing = false
    private var app: Application? = null
    private var host: IslandHost? = null
    private var shownWith: Want? = null

    /** When music last played (elapsedRealtime); a paused island stays [PAUSED_KEEP_MS] after it. */
    private var lastPlayingAt = 0L
    private var wasPlaying = false

    /** The top cutout an activity's window last reported, for phones whose Display has none. */
    internal var activityCutout: Rect? = null

    private data class Want(
        val enabled: Boolean,
        val look: IslandLook,
        val accessibility: Boolean,
        val foreground: Boolean,
        val playing: Boolean,
        val hasTrack: Boolean,
        val notificationGone: Boolean,
        val userHidden: Boolean,
    ) {
        /** What the window itself is made of: only a change here makes a new window. */
        val build get() = listOf(accessibility)
        val calibrating get() = look.calibrating

        fun describe() =
            "enabled=$enabled, in app=$foreground, playing=$playing, hasTrack=$hasTrack, accessibility=$accessibility, " +
                "position=${look.position ?: "auto"}, lyrics=${look.lyrics}, cal=${look.cal}, offset=${look.offset}, twoLine=${look.twoLine}, " +
                "calibrating=${look.calibrating}, notificationGone=$notificationGone, userHidden=$userHidden"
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

    private fun pausedLeftMs(): Long = PAUSED_KEEP_MS - (SystemClock.elapsedRealtime() - lastPlayingAt)

    private fun observe() {
        scope.launch {
            // One-time (fix-26): fix-25 drew the island off-window, so a position dragged then may
            // be anywhere; put it back at its home spot (the camera hole). Calibration is kept.
            if (dataStore.getString(ISLAND_OFFSET_RESET_KEY).first() != "1") {
                dataStore.putString(ISLAND_OFFSET_X_KEY, "0")
                dataStore.putString(ISLAND_OFFSET_Y_KEY, "0")
                dataStore.putString(ISLAND_ANCHOR_KEY, "")
                dataStore.putString(ISLAND_OFFSET_RESET_KEY, "1")
                IslandLog.event("moved", "saved island position reset to home once (fix-26); calibration kept")
            }
            val cal =
                combine(
                    dataStore.getString(ISLAND_CAL_X_KEY),
                    dataStore.getString(ISLAND_CAL_Y_KEY),
                    dataStore.getString(ISLAND_CAL_SIZE_KEY),
                    dataStore.getString(ISLAND_CAL_CORNER_KEY),
                ) { x, y, size, corner ->
                    IslandCal(tenths(x), tenths(y), tenths(size), (corner?.toFloatOrNull() ?: 100f).coerceIn(20f, 100f))
                }
            val offset =
                combine(
                    dataStore.getString(ISLAND_OFFSET_X_KEY),
                    dataStore.getString(ISLAND_OFFSET_Y_KEY),
                    dataStore.getString(ISLAND_ANCHOR_KEY),
                ) { x, y, a -> IslandOffset(tenths(x), tenths(y), a == ISLAND_ANCHOR_CENTRE) }
            val look =
                combine(
                    dataStore.getString(ISLAND_POSITION_KEY),
                    dataStore.getString(ISLAND_LYRICS_KEY).map { it != "FALSE" },
                    cal,
                    offset,
                    combine(dataStore.getString(ISLAND_TWO_LINE_KEY).map { it == "TRUE" }, calibrating) { two, cali -> two to cali },
                ) { pos, lyrics, c, off, (two, cali) -> IslandLook(pos, lyrics, c, off, two, cali) }
            combine(
                combine(dataStore.getString(ISLAND_PREF_KEY).map { it == "TRUE" }, look, IslandAccessibilityService.connected) { on, l, acc -> Triple(on, l, acc) },
                foreground,
                handler.controlState.map { it.isPlaying },
                combine(handler.nowPlayingState.map { it.isNotEmpty() }, recheck) { has, _ -> has },
                combine(notificationGone, userHidden) { gone, hid -> gone to hid },
            ) { (on, l, acc), fg, playing, hasTrack, (gone, hid) ->
                Want(on, l, acc, fg, playing, hasTrack, gone, hid)
            }.distinctUntilChanged()
                .collectLatest { want ->
                    // collectLatest cancels the delays below when the inputs change again, so a
                    // value that flaps (buffering, a re-emitting flow, the service reconnecting)
                    // never gets to attach or detach the window: only a state that holds does.
                    IslandLog.verbose("inputs", "inputs: ${want.describe()}")
                    val now = SystemClock.elapsedRealtime()
                    // Hidden by hand: back when the app is opened, or when playback starts again
                    // after a real pause/stop (not a track change's moment of buffering).
                    if (want.userHidden) {
                        val resumed = want.playing && !wasPlaying && pausedSince > 0 && now - pausedSince >= RESUME_AFTER_PAUSE_MS
                        if (want.foreground || resumed) {
                            IslandLog.event("undismissed", "island shown again: ${if (want.foreground) "SimpMusic opened" else "playback started after a pause"}")
                            userHidden.value = false
                        }
                    }
                    if (!want.playing && wasPlaying) pausedSince = now
                    if (want.playing) pausedSince = 0L
                    if (want.playing || wasPlaying) lastPlayingAt = now
                    wasPlaying = want.playing
                    if (want.playing && notificationGone.value) notificationGone.value = false
                    val outside = want.enabled && !want.foreground && want.hasTrack
                    // Paused: the island stays (cover + pause sign) for 10 minutes, unless the queue
                    // is cleared or the media notification is swiped away.
                    val pausedKeep = outside && !want.playing && !want.notificationGone && pausedLeftMs() > 0
                    val show = want.calibrating || (!want.userHidden && ((outside && want.playing) || pausedKeep))
                    if (show) {
                        val current = host
                        when {
                            current == null -> {
                                delay(SHOW_STABLE_MS)
                                attach(want)
                            }
                            shownWith?.build != want.build -> {
                                delay(SHOW_STABLE_MS)
                                IslandLog.event("rebuild", "rebuild #${++rebuilds}: window type changed ${shownWith?.build} -> ${want.build}")
                                detach(want, animate = false, reason = "rebuild")
                                attach(want)
                            }
                            else -> {
                                // Settings, calibration, play/pause: the same window, updated in place.
                                current.update(want.look)
                                shownWith = want
                            }
                        }
                        if (!want.calibrating && !want.playing && pausedKeep) {
                            delay(pausedLeftMs().coerceAtLeast(0L))
                            detach(want, animate = true, reason = "paused for ${PAUSED_KEEP_MS / 60_000} minutes")
                        }
                    } else {
                        if (host != null) {
                            // Turned off, opened the app, calibration ended, queue cleared or the
                            // notification swiped away: go at once. Anything else must hold first.
                            // (A song still loaded but not shown any more = paused for the full 10 minutes.)
                            val immediate =
                                !want.enabled || want.foreground || want.notificationGone || want.userHidden ||
                                    (want.hasTrack && !want.playing) ||
                                    (shownWith?.calibrating == true && !want.calibrating)
                            if (!immediate) delay(HIDE_STABLE_MS)
                        }
                        detach(want, animate = true, reason = hideReason(want))
                    }
                }
        }
        // The media notification, while the island shows a paused song: swiped away = gone.
        scope.launch {
            var seen = false
            while (isActive) {
                delay(NOTIFICATION_POLL_MS)
                val ctx = app ?: continue
                if (host == null || calibrating.value) {
                    seen = false
                    continue
                }
                val has = hasMediaNotification(ctx) ?: continue
                if (has) {
                    seen = true
                } else if (seen && !handler.controlState.value.isPlaying) {
                    seen = false
                    IslandLog.event("notif", "media notification dismissed while paused: hiding the island")
                    notificationGone.value = true
                    com.maxrave.domain.utils.FixPlayGuard.cancelResume("media notification swiped away")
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

    /** Whether this app shows a media-style notification now, or null when Android cannot say. */
    private fun hasMediaNotification(context: Context): Boolean? =
        runCatching {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
            nm.activeNotifications.any { sbn ->
                val n = sbn.notification
                n.extras?.containsKey(android.app.Notification.EXTRA_MEDIA_SESSION) == true ||
                    n.category == android.app.Notification.CATEGORY_TRANSPORT
            }
        }.getOrNull()

    private fun hideReason(want: Want): String =
        when {
            want.userHidden -> "hidden by the user"
            !want.enabled && !want.calibrating -> "setting off"
            want.foreground -> "SimpMusic is open"
            !want.hasTrack -> "nothing queued"
            want.notificationGone -> "notification dismissed"
            !want.playing -> "paused for ${PAUSED_KEEP_MS / 60_000} minutes"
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
                    initialLook = want.look,
                    onOffsetChosen = ::saveOffset,
                    onDismiss = ::dismissByUser,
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

    /** Saves where the user dropped the island (dp from home, tenths as text). */
    private fun saveOffset(offset: IslandOffset) {
        scope.launch {
            dataStore.putString(ISLAND_OFFSET_X_KEY, (offset.dx * 10).roundToInt().toString())
            dataStore.putString(ISLAND_OFFSET_Y_KEY, (offset.dy * 10).roundToInt().toString())
            dataStore.putString(ISLAND_ANCHOR_KEY, if (offset.centred) ISLAND_ANCHOR_CENTRE else "")
            IslandLog.event("moved", "island moved by hand: $offset${if (offset.isHome) " (home)" else ""}")
        }
    }

    /** The user hid the island ([how]: "×", "fling" or "menu"): gone until the app opens or playback restarts. */
    internal fun dismissByUser(how: String) {
        if (userHidden.value) return
        IslandLog.event("dismissed", "dismissed by $how")
        userHidden.value = true
        // Hiding the island never starts anything, and nothing may start on its own after it.
        com.maxrave.domain.utils.FixPlayGuard.cancelResume("island hidden by the user ($how)")
        if (!hideToastShown) {
            hideToastShown = true
            app?.let { ctx ->
                runCatching { Toast.makeText(ctx, "Island hidden — opens again when you open SimpMusic", Toast.LENGTH_LONG).show() }
            }
        }
    }

    /** Opens SimpMusic on its Settings screen (the island's settings are under SimpMusic Fix there). */
    internal fun openIslandSettings(context: Context) {
        runCatching {
            context.packageManager.getLaunchIntentForPackage(context.packageName)?.let {
                it.data = android.net.Uri.parse("simpmusic://island-settings")
                it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                context.startActivity(it)
            }
        }.onFailure { Logger.e(ISLAND_TAG, "could not open the island settings: ${it.message}") }
    }

    internal fun openApp(context: Context) {
        runCatching {
            context.packageManager.getLaunchIntentForPackage(context.packageName)?.let {
                it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                context.startActivity(it)
            }
        }.onFailure { Logger.e(ISLAND_TAG, "could not open the app: ${it.message}") }
    }

    private const val PAUSED_KEEP_MS = 10 * 60_000L
    private const val NOTIFICATION_POLL_MS = 3_000L
    private const val SHOW_STABLE_MS = 250L
    private const val HIDE_STABLE_MS = 1_500L
    private const val RESUME_AFTER_PAUSE_MS = 1_500L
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
    /** Where the user dragged the pill. */
    val offset: IslandOffset = IslandOffset(),
    /** The navigation bar's height at the bottom (px), which the card stays above. */
    val navBar: Int = 0,
) {
    fun dp(v: Float): Float = v * density

    /** The same geometry with the pill moved to [o]; nothing is measured again. */
    fun withOffset(o: IslandOffset): IslandGeometry =
        if (o == offset) this else IslandGeometry(screenWidth, screenHeight, density, statusBar, hole, position, cal, aboveStatusBar, o, navBar)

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

    /** True when the pill's left cap is the camera hole (Around camera, not moved). */
    val aroundHole: Boolean get() = position == IslandPos.CAMERA && offset.isHome

    /** Corner radius for a shape of height [h]. */
    fun corner(h: Float): Float = h / 2f * (cal.corner / 100f)

    /** The card's corner radius. */
    val cardCorner: Float get() = dp(28f)

    val coverSize: Float get() = pillH * 0.72f
    val eqWidth: Float get() = dp(18f)
    val maxLyricWidth: Float get() = screenWidth * 0.60f

    /** Room for the hole in the pill's left cap (Around camera, at home). */
    private val capW: Float get() = if (aroundHole) pillH else 0f

    /** Fixed parts of the compact pill (everything but the lyric text). */
    val fixedW: Float get() = capW + (if (aroundHole) dp(2f) else (pillH - coverSize) / 2f) + coverSize + dp(8f) + eqWidth + dp(10f)

    /** The widest a lyric line may be inside the pill. */
    val maxTextW: Float get() = max(dp(40f), maxLyricWidth - fixedW - dp(8f))

    /** A pill [w] x [h] at [top], placed at home or where the user dragged it, kept on screen. */
    private fun place(
        w: Float,
        h: Float,
        top: Float,
        holeAnchored: Boolean,
    ): RectF {
        val dx = dp(offset.dx)
        val dy = dp(offset.dy)
        var left =
            if (holeAnchored && hole != null && !offset.centred) {
                hole.cx - pillH / 2 + dx
            } else {
                (screenWidth - w) / 2 + dx
            }
        var t = top + dy
        // Kept >= 12 dp from the screen edges once dragged (a widening pill near the right edge
        // grows leftwards); at home it hugs its anchor and is only kept off the right edge.
        left = IslandMath.pillLeft(left, w, screenWidth, dp(IslandMath.EDGE_MARGIN_DP), offset.isHome)
        if (!offset.isHome) {
            // Anywhere down to 12 dp above the navigation bar / dock (fix-26 stopped at half the screen).
            t = IslandMath.clampTop(t, h, screenHeight, navBar, dp(IslandMath.EDGE_MARGIN_DP))
        }
        return RectF(left, t, left + w, t + h)
    }

    private fun pillAt(
        w: Float,
        h: Float = pillH,
    ): RectF = place(w, h, pillTop, holeAnchored = position == IslandPos.CAMERA)

    /** Just around the hole (Around camera), a small capsule otherwise. */
    fun resting(): RectF = if (aroundHole) pillAt(pillH + dp(22f)) else pillAt(max(dp(110f), fixedW))

    /** Cover + equaliser, plus [textW] x [textH] of lyric when one shows (two lines make it taller). */
    fun compact(
        textW: Float,
        textH: Float = 0f,
    ): RectF {
        val w = min(if (textW > 0) fixedW + textW + dp(8f) else fixedW, max(maxLyricWidth, fixedW))
        // Under the status bar ("Display over other apps"), a lyric pill drops below it, centred.
        if (textW > 0 && !aboveStatusBar && position != IslandPos.BELOW) {
            val h = max(dp(32f), textH + dp(10f))
            return place(w, h, statusBar + dp(6f), holeAnchored = false)
        }
        val h = max(pillH, if (textH > 0) textH + dp(12f) else 0f)
        return pillAt(w, h)
    }

    /**
     * The card: centred on the screen with exactly [CARD_MARGIN_DP] on both sides (at most 420dp
     * wide), just below the pill (wherever it was dragged), and kept inside the screen: never above
     * the status bar, never closer than [CARD_MARGIN_DP] to the bottom or the navigation bar.
     */
    fun expanded(): RectF {
        val margin = dp(CARD_MARGIN_DP)
        val w = min(screenWidth - 2 * margin, dp(420f))
        val left = ((screenWidth - w) / 2f).roundToInt().toFloat()
        val right = screenWidth - left
        val h = dp(CARD_H_DP)
        val pill = pillAt(fixedW)
        // Below the pill as before; above it when the pill was dragged too low for the card to fit.
        val top = IslandMath.cardTop(pill.top, pill.bottom, h, statusBar, screenHeight, navBar, margin, dp(6f))
        return RectF(left, top, right, top + h)
    }

    companion object {
        const val RIM_DP = 4f
        const val CARD_H_DP = 188f
        const val CARD_MARGIN_DP = 12f

        fun measure(
            context: Context,
            positionSetting: String?,
            cal: IslandCal,
            aboveStatusBar: Boolean,
            offset: IslandOffset = IslandOffset(),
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
            val navBar =
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    runCatching {
                        wm.currentWindowMetrics.windowInsets
                            .getInsetsIgnoringVisibility(android.view.WindowInsets.Type.navigationBars())
                            .bottom
                    }.getOrDefault(0)
                } else {
                    0
                }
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
            val g = IslandGeometry(sw, bounds.height(), density, statusBar, hole, position, cal, aboveStatusBar, offset, navBar)
            IslandLog.event(
                "geometry",
                "geometry: screen ${sw}x${bounds.height()}px, density $density, status bar ${statusBar}px, nav bar ${navBar}px, " +
                    "hole ${raw?.let { "(${it.cx.toInt()},${it.cy.toInt()}) r=${it.r.toInt()} from ${it.source}" } ?: "none"}, " +
                    "calibration $cal, position $position (setting ${positionSetting ?: "auto"}), pill h=${g.pillH.toInt()}px top=${g.pillTop.toInt()}px, offset $offset, " +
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
    initialLook: IslandLook,
    private val onOffsetChosen: (IslandOffset) -> Unit,
    /** The user hid the island: "×" (dropped on the close target), "fling" (flicked up) or "menu". */
    private val onDismiss: (String) -> Unit = {},
) : LifecycleOwner,
    SavedStateRegistryOwner {
    private val lifecycleRegistry = LifecycleRegistry(this)
    private val savedStateController = SavedStateRegistryController.create(this)
    override val lifecycle: Lifecycle get() = lifecycleRegistry
    override val savedStateRegistry: SavedStateRegistry get() = savedStateController.savedStateRegistry

    private val aboveStatusBar = windowType == WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val look = mutableStateOf(initialLook)

    /** Measured before the window is added: the first frame is already in the right place. */
    private val geometry =
        mutableStateOf(IslandGeometry.measure(context, initialLook.position, initialLook.cal, aboveStatusBar, initialLook.offset))
    private val expanded = mutableStateOf(false)
    private val dragging = mutableStateOf(false)
    val leaving = mutableStateOf(false)

    /** False until the window has been laid out where it was asked to be; the island stays invisible till then. */
    private val ready = mutableStateOf(false)

    /** The window's rect in screen px, as asked; the content draws the island inside it at an offset. */
    private val windowRect = mutableStateOf(Rect())

    /** Where the window really is on screen (top-left, px), read back after each layout. */
    private val origin = mutableStateOf(IntOffset(0, 0))

    /** A shift the system applied to the window that is corrected for (asked minus got). */
    private var shiftX = 0
    private var shiftY = 0
    private var corrections = 0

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
                // No system window animation: the island animates itself (scale/fade from the hole),
                // and a system "move" animation would slide it in from elsewhere.
                windowAnimations = 0
                runCatching {
                    val f = WindowManager.LayoutParams::class.java.getField("privateFlags")
                    // PRIVATE_FLAG_NO_MOVE_ANIMATION = 0x40
                    f.setInt(this, f.getInt(this) or 0x40)
                }
                title = "SimpMusic Fix island"
            }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var pendingShrink: Runnable? = null
    private var pendingCheck: Runnable? = null
    private var revealTimeout: Runnable? = null
    private var sampler: Job? = null
    private var resizes = 0
    private var hides = 0
    private var shows = 0
    private var lastTarget: RectF? = null

    private fun padded(
        rect: RectF,
        marginDp: Float = 6f,
    ): Rect {
        val g = geometry.value
        val m = (marginDp * g.density).toInt()
        val w = IslandMath.windowFor(rect.left, rect.top, rect.right, rect.bottom, m, g.screenWidth, g.screenHeight)
        return Rect(w[0], w[1], w[2], w[3])
    }

    private fun setParams(r: Rect) {
        params.x = r.left + shiftX
        params.y = r.top + shiftY
        params.width = r.width().coerceAtLeast(1)
        params.height = r.height().coerceAtLeast(1)
    }

    private fun applyWindow(
        r: Rect,
        why: String,
    ) {
        if (r == windowRect.value) return
        windowRect.value = r
        setParams(r)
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
    /** The window is the card's (grown for it); [collapseStart] = when the pill was asked for again. */
    private var cardWindow = false
    private var collapseStart = 0L

    fun cover(rect: RectF) {
        lastTarget = RectF(rect)
        val want = padded(rect)
        pendingShrink?.let { mainHandler.removeCallbacks(it) }
        pendingShrink = null
        if (dragging.value) {
            // Being dragged: the window simply follows the pill (touches are read in screen
            // coordinates, so moving the window under the finger does not disturb the drag).
            applyWindow(want, "drag")
            return
        }
        val cur = windowRect.value
        if (expanded.value) {
            // The card, or a morph to/from it: one window that holds the pill, the card and room for
            // the spring's overshoot and the border, grown once and never shrunk or moved while the
            // card shows. It settles only after the collapse animation has ended (the content asks
            // for the final pill shape then, with expanded already false).
            val roomy = padded(rect, CARD_ROOM_DP)
            if (cur.isEmpty || !cur.contains(roomy)) {
                val grown = if (cur.isEmpty) Rect(roomy) else Rect(cur).apply { union(roomy) }
                grown.left = grown.left.coerceAtLeast(0)
                grown.top = grown.top.coerceAtLeast(0)
                grown.right = grown.right.coerceAtMost(geometry.value.screenWidth)
                applyWindow(grown, "card")
            }
            cardWindow = true
            collapseStart = 0L
            return
        }
        if (cur.isEmpty || !cur.contains(want)) {
            val grown = if (cur.isEmpty) Rect(want) else Rect(cur).apply { union(want) }
            applyWindow(grown, "grow")
        }
        if (windowRect.value != want) {
            // After the card: not before the collapse animation has surely ended.
            var wait = SHRINK_SETTLE_MS
            if (cardWindow) {
                val now = SystemClock.elapsedRealtime()
                if (collapseStart == 0L) collapseStart = now
                wait = max(wait, COLLAPSE_MS - (now - collapseStart))
            }
            pendingShrink =
                Runnable {
                    pendingShrink = null
                    if (root != null && !dragging.value && !expanded.value) {
                        cardWindow = false
                        collapseStart = 0L
                        applyWindow(want, "settle")
                    }
                }.also { mainHandler.postDelayed(it, wait) }
        }
    }

    /**
     * Reads where the window really landed. The content always draws relative to that, and when
     * the system put the window somewhere else than asked (and it stays there), the window is
     * moved by the difference, so the card can never end up off-centre or cut off at an edge.
     */
    private fun checkPlacement() {
        val f = root ?: return
        val loc = IntArray(2)
        f.getLocationOnScreen(loc)
        val got = IntOffset(loc[0], loc[1])
        syncContent(got)
        val asked = windowRect.value
        val sized = f.width == params.width && f.height == params.height
        val dx = loc[0] - asked.left
        val dy = loc[1] - asked.top
        if (sized && abs(dx) <= 1 && abs(dy) <= 1) {
            reveal("placed")
            return
        }
        if (!sized) return
        // Possibly a stale read during a relayout: look again shortly, correct only if it holds.
        pendingCheck?.let { mainHandler.removeCallbacks(it) }
        pendingCheck =
            Runnable {
                pendingCheck = null
                val r = root ?: return@Runnable
                val l2 = IntArray(2)
                r.getLocationOnScreen(l2)
                val a2 = windowRect.value
                val dx2 = l2[0] - a2.left
                val dy2 = l2[1] - a2.top
                if ((abs(dx2) > 1 || abs(dy2) > 1) && r.width == params.width && r.height == params.height) {
                    IslandLog.event(
                        "placement",
                        "window placed at (${l2[0]},${l2[1]}) but asked for (${a2.left},${a2.top}): shift ($dx2,$dy2), correction #${corrections + 1}",
                        minGapMs = 2_000,
                    )
                    if (corrections < MAX_CORRECTIONS) {
                        corrections++
                        shiftX -= dx2
                        shiftY -= dy2
                        setParams(a2)
                        runCatching { windowManager.updateViewLayout(r, params) }
                    }
                }
                reveal("placement checked")
            }.also { mainHandler.postDelayed(it, PLACEMENT_RECHECK_MS) }
    }

    /** The content view: exactly the window's size; the island is drawn in it at shape - origin. */
    private var content: ComposeView? = null
    private var lastPlaceLog: String? = null
    private var lastDrawLog: String? = null

    /**
     * Records where the window really is (read back with getLocationOnScreen after each layout and
     * before each draw, so also after an updateViewLayout that only moved it). The content reads
     * it in its layout phase and draws the island at shape - origin, local to the window.
     * (fix-25 drew on a screen-sized layer shifted by -origin instead; on his OnePlus 8 that layer
     * never showed, in any position, so fix-26 is back to fix-24's window-local drawing.)
     */
    private fun syncContent(got: IntOffset) {
        if (got != origin.value) origin.value = got
        val f = root ?: return
        val asked = windowRect.value
        val line = "requested ${asked.toShortString()} vs actual [${got.x},${got.y}][${got.x + f.width},${got.y + f.height}]"
        if (line != lastPlaceLog) {
            lastPlaceLog = line
            IslandLog.verbose("place", line)
        }
    }

    /**
     * The content's self-check after each layout: where the island's shape is on screen, the
     * window's origin, and the local position it was drawn at. [inside] false means it would have
     * been clipped away; the content then fell back (see IslandContent) and this logs a warning.
     */
    private fun onDrawCheck(
        line: String,
        inside: Boolean,
    ) {
        if (line == lastDrawLog) return
        lastDrawLog = line
        IslandLog.verbose("draw", line)
        if (!inside) IslandLog.event("drawOutside", "warning: island drawn outside its window, fell back: $line", minGapMs = 5_000)
    }

    private fun reveal(why: String) {
        if (ready.value) return
        revealTimeout?.let { mainHandler.removeCallbacks(it) }
        revealTimeout = null
        root?.alpha = 1f
        ready.value = true
        IslandLog.verbose("reveal", "revealed ($why) at ${origin.value}, window ${windowRect.value.toShortString()}")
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
        val hide = !look.value.calibrating && (landscape || !statusBarVisible)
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

    /** Settings, calibration or the saved position changed: the same window takes them. */
    /** The offset just chosen by a drop, until the saved settings echo it back (all three keys). */
    private var committedOffset: IslandOffset? = null
    private var committedAt = 0L

    private fun sameOffset(
        a: IslandOffset,
        b: IslandOffset,
    ): Boolean {
        val px = 1f / geometry.value.density
        return a.centred == b.centred && abs(a.dx - b.dx) <= px && abs(a.dy - b.dy) <= px
    }

    fun update(incoming: IslandLook) {
        var l = incoming
        // One source of truth for the position: while dragging, the finger; after a drop, the
        // offset chosen then. The settings store saves x, y and anchor one after another, so it
        // re-emits half-saved offsets (new x with the old y) for a few ms; those are ignored until
        // it reports the chosen one (within 1 px), or for at most 3 s.
        if (dragging.value) {
            l = l.copy(offset = geometry.value.offset)
        } else {
            committedOffset?.let { c ->
                when {
                    sameOffset(l.offset, c) -> {
                        committedOffset = null
                        l = l.copy(offset = c)
                    }
                    SystemClock.elapsedRealtime() - committedAt < COMMIT_ECHO_MS -> {
                        IslandLog.verbose("echo", "ignored saved offset ${l.offset} while ${c} is being saved")
                        l = l.copy(offset = c)
                    }
                    else -> committedOffset = null
                }
            }
        }
        val old = look.value
        if (l == old) return
        look.value = l
        if (old.position != l.position || old.cal != l.cal) {
            geometry.value = IslandGeometry.measure(context, l.position, l.cal, aboveStatusBar, l.offset)
        } else if (!dragging.value) {
            geometry.value = geometry.value.withOffset(l.offset)
        }
        if (l.calibrating) expanded.value = false
        updateHidden("settings changed")
    }

    /** Where the finger has taken the pill (dp offset), before the close target's magnet pulls it. */
    private var fingerOffset: IslandOffset? = null

    /** The saved position when the drag began: kept when the island is hidden by a drag. */
    private var dragStartOffset: IslandOffset? = null

    /** The pill is held by the close target's magnet. */
    private var magnetized = false
    private var closeTarget: CloseTargetWindow? = null

    private fun onDrag(
        dxPx: Float,
        dyPx: Float,
        fromStartY: Float,
    ) {
        val g = geometry.value
        if (!dragging.value) {
            dragging.value = true
            expanded.value = false
            dragStartOffset = g.offset
            fingerOffset = g.offset
            magnetized = false
        }
        val f = (fingerOffset ?: g.offset).let { it.copy(dx = it.dx + dxPx / g.density, dy = it.dy + dyPx / g.density) }
        fingerOffset = f
        // Musixmatch-style close target: shown once the pill was pulled far enough down.
        if (closeTarget == null && IslandMath.revealsClose(fromStartY, g.density)) {
            closeTarget =
                runCatching { CloseTargetWindow(context, windowType, g).also { it.show() } }
                    .onFailure { IslandLog.event("closeTarget", "close target could not be shown: ${it.message}") }
                    .getOrNull()
            IslandLog.verbose("close", "close target shown")
        }
        var shown = f
        val ct = closeTarget
        if (ct != null) {
            // Where the pill would be at the finger's offset, and whether the magnet takes it.
            val r = g.withOffset(f).let { if (it.aroundHole) it.resting() else it.compact(textW()) }
            val c = IslandMath.closeTarget(g.screenWidth, g.screenHeight, g.navBar, g.density)
            val held = IslandMath.inMagnet(r.centerX(), r.centerY(), c[0], c[1], g.density)
            if (held) {
                // Centre the pill on the target.
                shown = f.copy(dx = f.dx + (c[0] - r.centerX()) / g.density, dy = f.dy + (c[1] - r.centerY()) / g.density)
            }
            if (held != magnetized) {
                magnetized = held
                ct.setActive(held)
                if (held) {
                    root?.performHapticFeedback(
                        android.view.HapticFeedbackConstants.CLOCK_TICK,
                        android.view.HapticFeedbackConstants.FLAG_IGNORE_VIEW_SETTING,
                    )
                }
            }
        }
        geometry.value = g.withOffset(shown)
    }

    /** The lyric width the pill had at the last cover (so the magnet centres the pill as drawn). */
    private fun textW(): Float {
        val r = lastTarget ?: return 0f
        val g = geometry.value
        return max(0f, r.width() - g.fixedW - g.dp(8f))
    }

    private fun removeCloseTarget() {
        closeTarget?.let { ct -> runCatching { ct.dismiss() } }
        closeTarget = null
        magnetized = false
    }

    /** Hidden by a drag (dropped on ×) or a flick: the saved position stays what it was before the drag. */
    private fun dismissFromDrag(how: String) {
        // Nothing is saved: the stored position is still the one from before the drag, and this
        // window leaves from where the pill is now (into the × or upwards), without jumping back.
        IslandLog.verbose("dismiss", "hidden by $how; saved position stays ${dragStartOffset ?: IslandOffset()}")
        removeCloseTarget()
        fingerOffset = null
        dragging.value = false
        onDismiss(how)
    }

    /** Dropped at [rect] (screen px): snaps to the camera hole or the top centre when near, then saves. */
    private fun onDragEnd(rect: RectF) {
        if (!dragging.value) return
        if (magnetized) {
            dismissFromDrag("×")
            return
        }
        removeCloseTarget()
        fingerOffset = null
        val g = geometry.value
        val near = g.dp(SNAP_DP)
        val hole = g.hole
        val sw = g.screenWidth.toFloat()
        val chosen =
            when {
                g.position == IslandPos.CAMERA && hole != null &&
                    abs(rect.left + g.pillH / 2 - hole.cx) < near && abs(rect.top - g.pillTop) < near -> IslandOffset()
                abs(rect.centerX() - sw / 2) < near && abs(rect.top - g.pillTop) < near ->
                    if (g.position == IslandPos.CAMERA) IslandOffset(centred = true) else IslandOffset()
                else -> {
                    val dyPx = (rect.top - g.pillTop).let { if (abs(it) < g.dp(10f)) 0f else it }
                    if (g.position == IslandPos.CAMERA && hole != null && !g.offset.centred) {
                        IslandOffset(dx = (rect.left - (hole.cx - g.pillH / 2)) / g.density, dy = dyPx / g.density)
                    } else {
                        IslandOffset(dx = (rect.centerX() - sw / 2) / g.density, dy = dyPx / g.density, centred = g.offset.centred)
                    }
                }
            }
        committedOffset = chosen
        committedAt = SystemClock.elapsedRealtime()
        geometry.value = g.withOffset(chosen)
        dragging.value = false
        look.value = look.value.copy(offset = chosen)
        IslandLog.verbose("drop", "dropped: offset $chosen, shape ${geometry.value.let { if (it.aroundHole) it.resting() else it.compact(0f) }.toShortString()}")
        onOffsetChosen(chosen)
    }

    /** The window and island state, for the logs and the diagnostics report. */
    fun describe(): String =
        "host ${if (aboveStatusBar) "accessibility" else "overlay"}, window ${windowRect.value.toShortString()}, origin ${origin.value}, " +
            "shift ($shiftX,$shiftY), shape ${lastTarget?.let { "[${it.left.toInt()},${it.top.toInt()}][${it.right.toInt()},${it.bottom.toInt()}]" } ?: "-"}, " +
            "statusBarVisible=$statusBarVisible, hidden=${hidden.value}, expanded=${expanded.value}, position=${geometry.value.position}, " +
            "offset=${geometry.value.offset}, ready=${ready.value}, resizes=$resizes hides=$hides shows=$shows"

    fun show() {
        savedStateController.performRestore(null)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
        val compose =
            ComposeView(context).apply {
                setContent {
                    val l = look.value
                    IslandContent(
                        handler = playerHandler,
                        geometry = geometry.value,
                        // Local to the window: drawn at shape - the window's real top-left.
                        origin = { origin.value },
                        askedOrigin = { windowRect.value.let { IntOffset(it.left, it.top) } },
                        onDrawCheck = ::onDrawCheck,
                        expanded = expanded.value,
                        hidden = hidden.value,
                        leaving = leaving.value,
                        ready = ready.value,
                        dragging = dragging.value,
                        lyricsOn = l.lyrics,
                        twoLine = l.twoLine,
                        calibrating = l.calibrating,
                        scope = scope,
                        cover = ::cover,
                        justDropped = { SystemClock.elapsedRealtime() - committedAt < DROP_INSTANT_MS },
                        onTap = {
                            if (!look.value.calibrating && !dragging.value) {
                                expanded.value = !expanded.value
                                if (expanded.value) {
                                    val g = geometry.value
                                    val c = g.expanded()
                                    IslandLog.event(
                                        "card",
                                        "card l=${c.left.roundToInt()} r=${c.right.roundToInt()} t=${c.top.roundToInt()} b=${c.bottom.roundToInt()} " +
                                            "(screen ${g.screenWidth}x${g.screenHeight}, margins ${c.left.roundToInt()}/${(g.screenWidth - c.right).roundToInt()} px, nav bar ${g.navBar}px)",
                                    )
                                }
                            }
                        },
                        onCollapse = { expanded.value = false },
                        onOpenApp = {
                            expanded.value = false
                            DynamicIsland.openApp(context)
                        },
                        onOpenSettings = {
                            expanded.value = false
                            DynamicIsland.openIslandSettings(context)
                        },
                        onHide = {
                            expanded.value = false
                            onDismiss("menu")
                        },
                    )
                }
            }
        val frame =
            object : FrameLayout(context) {
                private val slop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
                private var tracking = false
                private var moving = false
                private var downX = 0f
                private var downY = 0f
                private var lastX = 0f
                private var lastY = 0f
                private var velocity: android.view.VelocityTracker? = null

                /** Velocity in screen coordinates: the window moves under the finger, so its local x/y would not do. */
                private fun track(e: MotionEvent) {
                    val vt = velocity ?: return
                    val c = MotionEvent.obtain(e)
                    c.setLocation(e.rawX, e.rawY)
                    vt.addMovement(c)
                    c.recycle()
                }

                /** Whether a touch at screen ([x], [y]) is on the compact pill itself. */
                private fun onPill(
                    x: Float,
                    y: Float,
                ): Boolean {
                    val r = lastTarget ?: return false
                    val m = geometry.value.dp(6f)
                    return x >= r.left - m && x <= r.right + m && y >= r.top - m && y <= r.bottom + m
                }

                // Dragging the pill moves it (in screen coordinates, read here, before Compose);
                // a touch that does not move is passed on to Compose as a tap (expand).
                override fun dispatchTouchEvent(event: MotionEvent): Boolean {
                    when (event.actionMasked) {
                        MotionEvent.ACTION_OUTSIDE -> {
                            if (expanded.value) expanded.value = false
                            return false
                        }
                        MotionEvent.ACTION_DOWN -> {
                            tracking = !expanded.value && !look.value.calibrating && !hidden.value && onPill(event.rawX, event.rawY)
                            moving = false
                            downX = event.rawX
                            downY = event.rawY
                            lastX = downX
                            lastY = downY
                            velocity?.recycle()
                            velocity = if (tracking) android.view.VelocityTracker.obtain() else null
                            track(event)
                        }
                        MotionEvent.ACTION_MOVE -> {
                            if (tracking) track(event)
                            if (tracking && !moving && kotlin.math.hypot(event.rawX - downX, event.rawY - downY) > slop) {
                                moving = true
                                // Compose's tap is cancelled: this touch is a drag now.
                                val cancel = MotionEvent.obtain(event).apply { action = MotionEvent.ACTION_CANCEL }
                                super.dispatchTouchEvent(cancel)
                                cancel.recycle()
                                IslandLog.verbose("drag", "drag started at (${downX.toInt()},${downY.toInt()})")
                            }
                            if (moving) {
                                onDrag(event.rawX - lastX, event.rawY - lastY, event.rawY - downY)
                                lastX = event.rawX
                                lastY = event.rawY
                                return true
                            }
                        }
                        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                            val wasMoving = moving
                            tracking = false
                            moving = false
                            track(event)
                            val vt = velocity
                            velocity = null
                            var vx = 0f
                            var vy = 0f
                            if (vt != null) {
                                vt.computeCurrentVelocity(1000)
                                vx = vt.xVelocity
                                vy = vt.yVelocity
                                vt.recycle()
                            }
                            if (wasMoving) {
                                val flick = event.actionMasked == MotionEvent.ACTION_UP && IslandMath.isFlingUp(vx, vy, geometry.value.density)
                                when {
                                    flick -> {
                                        IslandLog.verbose("fling", "flicked up at ${vy.toInt()} px/s (vx ${vx.toInt()})")
                                        dismissFromDrag("fling")
                                    }
                                    else -> lastTarget?.let { onDragEnd(RectF(it)) } ?: run {
                                        removeCloseTarget()
                                        dragging.value = false
                                    }
                                }
                                return true
                            }
                        }
                    }
                    return super.dispatchTouchEvent(event)
                }

                override fun onLayout(
                    changed: Boolean,
                    left: Int,
                    top: Int,
                    right: Int,
                    bottom: Int,
                ) {
                    super.onLayout(changed, left, top, right, bottom)
                    checkPlacement()
                }

                override fun onConfigurationChanged(newConfig: Configuration?) {
                    super.onConfigurationChanged(newConfig)
                    val l = look.value
                    geometry.value = IslandGeometry.measure(context, l.position, l.cal, aboveStatusBar, l.offset)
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
        // Exactly the window's size; the island is drawn inside it at shape - origin.
        frame.addView(compose, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        content = compose
        // A window moved without a new size gets no layout pass: read its position before each draw too.
        frame.viewTreeObserver.addOnPreDrawListener {
            val loc = IntArray(2)
            frame.getLocationOnScreen(loc)
            syncContent(IntOffset(loc[0], loc[1]))
            true
        }
        // Invisible until the first layout lands where it was asked (see checkPlacement).
        frame.alpha = 0f
        root = frame
        // Starts at the resting shape; the content covers whatever it grows into.
        val r = padded(geometry.value.resting())
        windowRect.value = r
        origin.value = IntOffset(r.left, r.top)
        setParams(r)
        statusBarVisible = readStatusBarVisible() ?: true
        windowManager.addView(frame, params)
        revealTimeout = Runnable { reveal("timeout") }.also { mainHandler.postDelayed(it, REVEAL_TIMEOUT_MS) }
        updateHidden("shown")
        startSampler()
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_START)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
    }

    fun dismiss() {
        removeCloseTarget()
        sampler?.cancel()
        sampler = null
        listOfNotNull(pendingShrink, pendingCheck, revealTimeout).forEach { mainHandler.removeCallbacks(it) }
        pendingShrink = null
        pendingCheck = null
        revealTimeout = null
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
        root?.let { windowManager.removeViewImmediate(it) }
        root = null
    }

    private companion object {
        const val SHRINK_SETTLE_MS = 500L
        const val SAMPLE_MS = 250L
        const val HIDE_AFTER_MS = 700L
        const val SHOW_AFTER_MS = 300L
        const val PLACEMENT_RECHECK_MS = 300L
        const val REVEAL_TIMEOUT_MS = 600L
        const val MAX_CORRECTIONS = 4
        const val SNAP_DP = 22f
        const val COMMIT_ECHO_MS = 3_000L
        const val DROP_INSTANT_MS = 400L

        /** The card's collapse spring is over well within this. */
        const val COLLAPSE_MS = 1_100L

        /** Room around the card for the spring's overshoot and the border. */
        const val CARD_ROOM_DP = 16f
    }
}

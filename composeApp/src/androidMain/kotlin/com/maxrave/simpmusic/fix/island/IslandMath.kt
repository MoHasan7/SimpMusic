/*
 * SimpMusic Fix - a personal build of SimpMusic (GPL-3.0).
 */

package com.maxrave.simpmusic.fix.island

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * The island's placement math, in plain Kotlin (no Android types) so CI compiles and checks it on
 * the JVM (fix/ci/IslandMathCheck.kt): where the pill goes, which window holds it, and where the
 * pill is drawn inside that window. Everything is in screen px.
 *
 * Drawing model (fix-26, same as fix-24): the content view is exactly the window's size, and the
 * pill is drawn at local = shape - window origin, where the origin is read back from the window
 * itself (getLocationOnScreen) after every layout and before every draw.
 */
internal object IslandMath {
    /** The pill's distance to the left/right screen edge once it was dragged away from home. */
    const val EDGE_MARGIN_DP = 12f

    /**
     * The left edge of a pill [w] wide whose anchor puts it at [anchorLeft]. Away from home it
     * keeps [marginPx] from both screen edges, so a pill that widens near the right edge grows
     * leftwards. At home it hugs its anchor (the camera hole), only kept off the right edge.
     */
    fun pillLeft(
        anchorLeft: Float,
        w: Float,
        screenW: Int,
        marginPx: Float,
        home: Boolean,
    ): Float {
        val maxLeft = screenW - w - marginPx
        return when {
            home -> min(anchorLeft, maxLeft).coerceAtLeast(0f)
            // Wider than the screen allows with margins: centred.
            maxLeft < marginPx -> ((screenW - w) / 2f).coerceAtLeast(0f)
            else -> anchorLeft.coerceIn(marginPx, maxLeft)
        }
    }

    /** The window around a shape: [padPx] on every side, kept inside the screen. Returns l, t, r, b. */
    fun windowFor(
        l: Float,
        t: Float,
        r: Float,
        b: Float,
        padPx: Int,
        screenW: Int,
        screenH: Int,
    ): IntArray =
        intArrayOf(
            (l.toInt() - padPx).coerceIn(0, max(0, screenW - 1)),
            (t.toInt() - padPx).coerceIn(0, max(0, screenH - 1)),
            (r.toInt() + padPx).coerceAtMost(screenW),
            (b.toInt() + padPx).coerceAtMost(screenH),
        )

    /** Where a shape whose top-left is ([shapeL], [shapeT]) on screen is drawn in a window at ([originX], [originY]). */
    fun local(
        shapeL: Float,
        shapeT: Float,
        originX: Int,
        originY: Int,
    ): IntArray = intArrayOf((shapeL - originX).roundToInt(), (shapeT - originY).roundToInt())

    /** Whether a [w] x [h] shape drawn at local ([x], [y]) lies inside a [winW] x [winH] window (1 px slack). */
    fun inside(
        x: Int,
        y: Int,
        w: Float,
        h: Float,
        winW: Int,
        winH: Int,
    ): Boolean = x >= -1 && y >= -1 && x + w <= winW + 1 && y + h <= winH + 1

    /** The nearest local position that keeps the shape inside the window (the last-resort fallback). */
    fun clampInside(
        x: Int,
        y: Int,
        w: Float,
        h: Float,
        winW: Int,
        winH: Int,
    ): IntArray =
        intArrayOf(
            x.coerceIn(0, max(0, winW - w.roundToInt())),
            y.coerceIn(0, max(0, winH - h.roundToInt())),
        )

    /**
     * The top of a dragged pill [h] tall: anywhere from the top of the screen down to [marginPx]
     * above the navigation bar / dock (fix-26 stopped it at half the screen).
     */
    fun clampTop(
        t: Float,
        h: Float,
        screenH: Int,
        navBar: Int,
        marginPx: Float,
    ): Float = t.coerceIn(0f, max(0f, screenH - navBar - marginPx - h))

    /**
     * The card's top: [gapPx] below the pill when it fits above the navigation bar (with
     * [marginPx]), otherwise [gapPx] above the pill (a pill dragged low), and never above
     * [statusBar] or below the bottom limit.
     */
    fun cardTop(
        pillTop: Float,
        pillBottom: Float,
        cardH: Float,
        statusBar: Int,
        screenH: Int,
        navBar: Int,
        marginPx: Float,
        gapPx: Float,
    ): Float {
        val maxTop = screenH - navBar - marginPx - cardH
        val below = max(statusBar.toFloat(), pillBottom) + gapPx
        if (below <= maxTop) return below
        val above = pillTop - gapPx - cardH
        if (above >= statusBar) return above
        return below.coerceAtMost(maxTop).coerceAtLeast(statusBar.toFloat())
    }

    /** How far (dp) the pill must be dragged down from where the drag began before the close target shows. */
    const val CLOSE_REVEAL_DP = 120f

    /** The close target's radius, its centre's height above the nav bar, and the magnet's reach (dp). */
    const val CLOSE_RADIUS_DP = 30f
    const val CLOSE_ABOVE_NAV_DP = 96f
    const val CLOSE_MAGNET_DP = 72f

    /** The close target's centre (x, y) in screen px: bottom centre, above the nav bar / dock. */
    fun closeTarget(
        screenW: Int,
        screenH: Int,
        navBar: Int,
        density: Float,
    ): FloatArray = floatArrayOf(screenW / 2f, screenH - navBar - CLOSE_ABOVE_NAV_DP * density)

    /** Whether a pill whose centre is at ([x], [y]) is pulled onto the close target at ([cx], [cy]). */
    fun inMagnet(
        x: Float,
        y: Float,
        cx: Float,
        cy: Float,
        density: Float,
    ): Boolean {
        val r = CLOSE_MAGNET_DP * density
        val dx = x - cx
        val dy = y - cy
        return dx * dx + dy * dy <= r * r
    }

    /** Whether a finger [dyPx] below where the drag began has gone far enough to show the close target. */
    fun revealsClose(
        dyPx: Float,
        density: Float,
    ): Boolean = dyPx > CLOSE_REVEAL_DP * density

    /** A quick upward flick: faster than [minVelocityDp] dp/s upwards, and more up than sideways. */
    fun isFlingUp(
        vx: Float,
        vy: Float,
        density: Float,
        minVelocityDp: Float = 900f,
    ): Boolean = vy < -minVelocityDp * density && -vy > kotlin.math.abs(vx) * 1.2f
}


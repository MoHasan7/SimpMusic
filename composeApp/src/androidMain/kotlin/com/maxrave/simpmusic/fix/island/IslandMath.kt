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
}

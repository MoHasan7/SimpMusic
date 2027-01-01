/*
 * SimpMusic Fix - a personal build of SimpMusic (GPL-3.0).
 *
 * Where the Desktop capsule player ("pill") sits in the window. Pure math, no Compose, so CI can
 * check it (fix/ci/PillPlacementCheck.kt). Stored as text in DataStore:
 *   anchor  CENTRE (default) | LEFT | RIGHT | FREE
 *   x       FREE only: the pill's centre as 1/10000 of the window width
 *   bottom  gap between the pill and the window's bottom edge, in tenths of a dp
 * Fractions and dp (not pixels) so a remembered spot survives a window resize, another monitor
 * and another DPI; every placement is clamped into the window, so it never leaves the screen.
 */

package com.maxrave.simpmusic.fix.pill

const val PILL_ANCHOR_KEY = "fix_desktop_pill_anchor"
const val PILL_X_KEY = "fix_desktop_pill_x"
const val PILL_BOTTOM_KEY = "fix_desktop_pill_bottom"

object PillPlacement {
    enum class Anchor { CENTRE, LEFT, RIGHT, FREE }

    data class Spot(
        val anchor: Anchor,
        /** FREE: the pill's centre as a fraction of the window width (0..1). */
        val xFrac: Float,
        /** Gap to the bottom edge, dp. */
        val bottomDp: Float,
    )

    /**
     * The capsule's old fixed place: centred on the bottom edge. The capsule carries its own 20 dp bottom
     * padding, so a gap of 0 is where it always was, and the bottom needs no extra margin.
     */
    const val DEFAULT_BOTTOM_DP = 0f
    const val MARGIN_DP = 8f
    const val SNAP_DP = 28f
    val DEFAULT = Spot(Anchor.CENTRE, 0.5f, DEFAULT_BOTTOM_DP)

    fun parse(
        anchor: String?,
        x: String?,
        bottom: String?,
    ): Spot {
        val a = Anchor.entries.firstOrNull { it.name == anchor } ?: Anchor.CENTRE
        val xf = (x?.toIntOrNull()?.div(10000f) ?: 0.5f).coerceIn(0f, 1f)
        val b = (bottom?.toIntOrNull()?.div(10f) ?: DEFAULT_BOTTOM_DP).coerceIn(0f, 4000f)
        return Spot(a, xf, b)
    }

    fun encode(s: Spot): Triple<String, String, String> =
        Triple(s.anchor.name, (s.xFrac * 10000f).toInt().toString(), (s.bottomDp * 10f).toInt().toString())

    /**
     * Top-left of the pill (px) for [spot] in a [w]×[h] window, the pill being [pw]×[ph]. Always inside
     * the window with [MARGIN_DP] around it; a window narrower than the pill centres it.
     */
    fun place(
        spot: Spot,
        w: Int,
        h: Int,
        pw: Int,
        ph: Int,
        density: Float,
    ): Pair<Int, Int> {
        val m = (MARGIN_DP * density).toInt()
        val minX = m
        val maxX = w - pw - m
        val x =
            if (maxX < minX) {
                (w - pw) / 2
            } else {
                val raw =
                    when (spot.anchor) {
                        Anchor.CENTRE -> (w - pw) / 2
                        Anchor.LEFT -> minX
                        Anchor.RIGHT -> maxX
                        Anchor.FREE -> (spot.xFrac * w - pw / 2f).toInt()
                    }
                raw.coerceIn(minX, maxX)
            }
        val minY = m
        val maxY = h - ph
        val y =
            if (maxY < minY) {
                (h - ph) / 2
            } else {
                (h - ph - (spot.bottomDp * density).toInt()).coerceIn(minY, maxY)
            }
        return x to y
    }

    /**
     * Where a pill dropped with its top-left at ([left], [top]) stays: snapped to the centre, the left
     * or the right edge when it is within [SNAP_DP] of one, otherwise exactly there (FREE). The bottom gap
     * snaps back to the default when close to it.
     */
    fun drop(
        left: Int,
        top: Int,
        w: Int,
        h: Int,
        pw: Int,
        ph: Int,
        density: Float,
    ): Spot {
        val m = MARGIN_DP * density
        val snap = SNAP_DP * density
        val cx = left + pw / 2f
        val anchor =
            when {
                kotlin.math.abs(cx - w / 2f) <= snap -> Anchor.CENTRE
                left <= m + snap -> Anchor.LEFT
                left + pw >= w - m - snap -> Anchor.RIGHT
                else -> Anchor.FREE
            }
        val xFrac = if (w > 0) (cx / w).coerceIn(0f, 1f) else 0.5f
        var bottomDp = ((h - top - ph) / density).coerceAtLeast(0f)
        if (kotlin.math.abs(bottomDp - DEFAULT_BOTTOM_DP) <= SNAP_DP / 2) bottomDp = DEFAULT_BOTTOM_DP
        return Spot(anchor, if (anchor == Anchor.FREE) xFrac else 0.5f, bottomDp)
    }
}

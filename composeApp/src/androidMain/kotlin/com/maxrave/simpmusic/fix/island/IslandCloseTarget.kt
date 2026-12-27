/*
 * SimpMusic Fix - a personal build of SimpMusic (GPL-3.0).
 */

package com.maxrave.simpmusic.fix.island

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PixelFormat
import android.os.Build
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator

/**
 * The round "×" close target at the bottom centre of the screen (Musixmatch style), shown only while
 * the pill is dragged far down: its own small window (same type as the island's, so above the
 * status bar / other apps alike), added when the drag reaches it and removed after the drop.
 * It never takes touches: the island's window keeps the drag.
 */
internal class CloseTargetWindow(
    context: Context,
    windowType: Int,
    geometry: IslandGeometry,
) {
    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val density = geometry.density
    private val radius = IslandMath.CLOSE_RADIUS_DP * density

    /** Room for the target growing when the pill is on it, plus its shadow ring. */
    private val size = (radius * 2 * 1.5f).toInt()
    private val centre = IslandMath.closeTarget(geometry.screenWidth, geometry.screenHeight, geometry.navBar, density)

    private var appear = 0f
    private var active = 0f
    private var appearAnim: ValueAnimator? = null
    private var activeAnim: ValueAnimator? = null
    private var removed = false

    private val view =
        object : View(context) {
            private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
            private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
            private val cross =
                Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.STROKE
                    strokeCap = Paint.Cap.ROUND
                    color = 0xFFFFFFFF.toInt()
                }

            override fun onDraw(canvas: Canvas) {
                val cx = width / 2f
                val cy = height / 2f
                val s = (0.6f + 0.4f * appear) * (1f + 0.22f * active)
                val r = radius * s
                val a = (255 * appear).toInt().coerceIn(0, 255)
                // Dark disc, turning red-tinted when the pill is held by it.
                val base = blend(0xE6202124.toInt(), 0xF0E53935.toInt(), active)
                fill.color = base
                // This window sits above the island's, so while the pill is held the disc turns
                // see-through and the red ring + × mark the spot over it.
                fill.alpha = (((base ushr 24) and 0xFF) * appear * (1f - 0.6f * active)).toInt().coerceIn(0, 255)
                canvas.drawCircle(cx, cy, r, fill)
                ring.strokeWidth = (1.5f + 1.5f * active) * density
                ring.color = blend(0x66FFFFFF, 0xFFFF5252.toInt(), active)
                ring.alpha = (((ring.color ushr 24) and 0xFF) * appear).toInt().coerceIn(0, 255)
                canvas.drawCircle(cx, cy, r, ring)
                cross.strokeWidth = 2.5f * density
                cross.alpha = a
                val k = r * 0.32f
                canvas.drawLine(cx - k, cy - k, cx + k, cy + k, cross)
                canvas.drawLine(cx - k, cy + k, cx + k, cy - k, cross)
            }
        }

    private val params =
        WindowManager
            .LayoutParams(
                size,
                size,
                windowType,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                    WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = (centre[0] - size / 2f).toInt()
                y = (centre[1] - size / 2f).toInt()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
                windowAnimations = 0
                title = "SimpMusic Fix island close"
            }

    fun show() {
        windowManager.addView(view, params)
        IslandLog.verbose("close", "close target window at (${params.x},${params.y}) ${size}px, centre (${centre[0].toInt()},${centre[1].toInt()})")
        appearAnim =
            ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 220
                interpolator = OvershootInterpolator(1.4f)
                addUpdateListener {
                    appear = (it.animatedValue as Float).coerceIn(0f, 1.2f)
                    view.invalidate()
                }
                start()
            }
    }

    /** The pill is on the target (magnet): it grows and turns red. */
    fun setActive(on: Boolean) {
        activeAnim?.cancel()
        activeAnim =
            ValueAnimator.ofFloat(active, if (on) 1f else 0f).apply {
                duration = 160
                interpolator = DecelerateInterpolator()
                addUpdateListener {
                    active = it.animatedValue as Float
                    view.invalidate()
                }
                start()
            }
    }

    /** Fades out, then the window goes. */
    fun dismiss() {
        if (removed) return
        removed = true
        appearAnim?.cancel()
        activeAnim?.cancel()
        ValueAnimator.ofFloat(appear.coerceAtMost(1f), 0f).apply {
            duration = 160
            addUpdateListener {
                appear = it.animatedValue as Float
                view.invalidate()
            }
            addListener(
                object : android.animation.AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: android.animation.Animator) {
                        runCatching { windowManager.removeViewImmediate(view) }
                    }
                },
            )
            start()
        }
    }

    private fun blend(
        a: Int,
        b: Int,
        t: Float,
    ): Int {
        fun ch(
            c: Int,
            sh: Int,
        ) = (c ushr sh) and 0xFF
        fun mix(sh: Int) = (ch(a, sh) + (ch(b, sh) - ch(a, sh)) * t).toInt().coerceIn(0, 255)
        return (mix(24) shl 24) or (mix(16) shl 16) or (mix(8) shl 8) or mix(0)
    }
}

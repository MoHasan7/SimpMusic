/*
 * SimpMusic Fix - a personal build of SimpMusic (GPL-3.0).
 *
 * A speaker whose sound waves follow the volume: 3 waves above 2/3, 2 above 1/3, 1 above 0, then a
 * muted cross; each wave fades and grows in/out with an eased spring-free tween, the outer ones a beat
 * after the inner ones, so 3 → 2 → 1 → muted (and back) reads as one smooth motion. Drawn on a Canvas
 * (no icon swapping), so it never jumps, and it only animates while a level actually changes.
 */

package com.maxrave.simpmusic.fix.ui

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** How many waves a volume (0..1) shows: 0 = muted. */
fun volumeWaves(volume: Float): Int =
    when {
        volume <= 0.001f -> 0
        volume <= 0.34f -> 1
        volume <= 0.67f -> 2
        else -> 3
    }

@Composable
fun AnimatedVolumeIcon(
    volume: Float,
    tint: Color,
    modifier: Modifier = Modifier,
    size: Dp = 24.dp,
) {
    val level = volumeWaves(volume)
    val spec = { delay: Int -> tween<Float>(durationMillis = 260, delayMillis = delay, easing = FastOutSlowInEasing) }
    // Growing: inner wave first. Shrinking: outer wave first. (delay by distance from the change)
    val w1 by animateFloatAsState(if (level >= 1) 1f else 0f, spec(if (level >= 1) 0 else 120), label = "vw1")
    val w2 by animateFloatAsState(if (level >= 2) 1f else 0f, spec(60), label = "vw2")
    val w3 by animateFloatAsState(if (level >= 3) 1f else 0f, spec(if (level >= 3) 120 else 0), label = "vw3")
    val mute by animateFloatAsState(if (level == 0) 1f else 0f, spec(if (level == 0) 140 else 0), label = "vmute")
    Canvas(modifier.size(size)) {
        val s = this.size.minDimension
        val u = s / 24f
        val stroke = 2f * u
        // Speaker body (Material's volume icon proportions on a 24-unit grid).
        val body =
            Path().apply {
                moveTo(3f * u, 9f * u)
                lineTo(7f * u, 9f * u)
                lineTo(12f * u, 4.5f * u)
                lineTo(12f * u, 19.5f * u)
                lineTo(7f * u, 15f * u)
                lineTo(3f * u, 15f * u)
                close()
            }
        drawPath(body, tint)
        val cy = 12f * u
        val cx = 11f * u
        fun wave(
            r: Float,
            t: Float,
        ) {
            if (t <= 0.01f) return
            val rr = r * u * (0.75f + 0.25f * t)
            drawArc(
                color = tint.copy(alpha = tint.alpha * t),
                startAngle = -48f,
                sweepAngle = 96f,
                useCenter = false,
                topLeft = Offset(cx - rr, cy - rr),
                size = Size(rr * 2, rr * 2),
                style = Stroke(width = stroke, cap = StrokeCap.Round),
            )
        }
        wave(4.2f, w1)
        wave(7.4f, w2)
        wave(10.6f, w3)
        if (mute > 0.01f) {
            val a = tint.copy(alpha = tint.alpha * mute)
            val c = Offset(18.5f * u, 12f * u)
            val d = 3.6f * u * mute
            drawLine(a, Offset(c.x - d, c.y - d), Offset(c.x + d, c.y + d), stroke, StrokeCap.Round)
            drawLine(a, Offset(c.x - d, c.y + d), Offset(c.x + d, c.y - d), stroke, StrokeCap.Round)
        }
    }
}

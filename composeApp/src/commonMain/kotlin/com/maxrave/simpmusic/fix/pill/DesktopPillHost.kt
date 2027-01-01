/*
 * SimpMusic Fix - a personal build of SimpMusic (GPL-3.0).
 *
 * The Desktop capsule player in its own layer over the whole window: centred by default, dragged
 * anywhere with the mouse (snaps to centre / left / right near them, otherwise stays where dropped),
 * remembered across restarts, kept inside the window when it is resized. Right-click: Centre / Left /
 * Right / Reset position. Settings › SimpMusic Fix › "Reset player bar position" does the same.
 *
 * No layout loop: the spot is plain state, the pill's size comes from its own measure, and the place is
 * computed in the layout pass from both; nothing is written back from layout.
 */

package com.maxrave.simpmusic.fix.pill

import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import com.maxrave.domain.manager.DataStoreManager
import com.maxrave.logger.Logger
import com.maxrave.simpmusic.fix.recognize.FixText
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.koin.compose.koinInject

/** Lets Settings reset the spot of a running window at once. */
object DesktopPillSpot {
    val resetRequests = MutableStateFlow(0)

    suspend fun save(
        dataStore: DataStoreManager,
        spot: PillPlacement.Spot,
    ) {
        val (a, x, b) = PillPlacement.encode(spot)
        dataStore.putString(PILL_ANCHOR_KEY, a)
        dataStore.putString(PILL_X_KEY, x)
        dataStore.putString(PILL_BOTTOM_KEY, b)
    }

    suspend fun reset(dataStore: DataStoreManager) {
        save(dataStore, PillPlacement.DEFAULT)
        resetRequests.value = resetRequests.value + 1
        Logger.i("Fix/Pill", "player bar position reset to centre")
    }
}

/**
 * Draws [content] (the capsule, given the modifier it must use) at its remembered spot. Call it as the
 * last child of a Box that fills the window, so the pill is above the panels.
 */
@Composable
fun DesktopPillHost(
    modifier: Modifier = Modifier,
    content: @Composable (Modifier) -> Unit,
) {
    val dataStore = koinInject<DataStoreManager>()
    val scope = rememberCoroutineScope()
    var spot by remember { mutableStateOf(PillPlacement.DEFAULT) }
    var dragX by remember { mutableFloatStateOf(0f) }
    var dragY by remember { mutableFloatStateOf(0f) }
    var dragging by remember { mutableStateOf(false) }
    var menu by remember { mutableStateOf(false) }
    // Last layout, read by the gesture handlers (never written from layout into state).
    val geo = remember { IntArray(6) } // w, h, pw, ph, x, y
    val resets by DesktopPillSpot.resetRequests.collectAsState()
    LaunchedEffect(resets) {
        spot =
            runCatching {
                PillPlacement.parse(
                    dataStore.getString(PILL_ANCHOR_KEY).first(),
                    dataStore.getString(PILL_X_KEY).first(),
                    dataStore.getString(PILL_BOTTOM_KEY).first(),
                )
            }.getOrDefault(PillPlacement.DEFAULT)
    }
    fun commit(s: PillPlacement.Spot) {
        spot = s
        scope.launch { DesktopPillSpot.save(dataStore, s) }
        Logger.i("Fix/Pill", "player bar at ${s.anchor} x=${s.xFrac} bottom=${s.bottomDp}dp")
    }
    Layout(
        modifier = modifier,
        content = {
            Box(
                Modifier
                    .pointerInput(Unit) {
                        awaitPointerEventScope {
                            while (true) {
                                val e = awaitPointerEvent(PointerEventPass.Initial)
                                if (e.type == PointerEventType.Press && e.buttons.isSecondaryPressed) {
                                    e.changes.forEach { it.consume() }
                                    menu = true
                                }
                            }
                        }
                    }.pointerInput(Unit) {
                        detectDragGestures(
                            onDragStart = {
                                dragging = true
                                dragX = 0f
                                dragY = 0f
                            },
                            onDragEnd = {
                                val s =
                                    PillPlacement.drop(
                                        (geo[4] + dragX).toInt(),
                                        (geo[5] + dragY).toInt(),
                                        geo[0],
                                        geo[1],
                                        geo[2],
                                        geo[3],
                                        density,
                                    )
                                dragging = false
                                dragX = 0f
                                dragY = 0f
                                commit(s)
                            },
                            onDragCancel = {
                                dragging = false
                                dragX = 0f
                                dragY = 0f
                            },
                        ) { change, amount ->
                            change.consume()
                            dragX += amount.x
                            dragY += amount.y
                        }
                    },
            ) {
                content(Modifier)
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(
                        text = { Text(FixText.t("Centre", "وسط")) },
                        onClick = {
                            menu = false
                            commit(spot.copy(anchor = PillPlacement.Anchor.CENTRE, xFrac = 0.5f))
                        },
                    )
                    DropdownMenuItem(
                        text = { Text(FixText.t("Left", "چپ")) },
                        onClick = {
                            menu = false
                            commit(spot.copy(anchor = PillPlacement.Anchor.LEFT))
                        },
                    )
                    DropdownMenuItem(
                        text = { Text(FixText.t("Right", "راست")) },
                        onClick = {
                            menu = false
                            commit(spot.copy(anchor = PillPlacement.Anchor.RIGHT))
                        },
                    )
                    DropdownMenuItem(
                        text = { Text(FixText.t("Reset position", "بازنشانی جای نوار")) },
                        onClick = {
                            menu = false
                            commit(PillPlacement.DEFAULT)
                        },
                    )
                }
            }
        },
    ) { measurables, constraints ->
        val w = constraints.maxWidth
        val h = constraints.maxHeight
        val p = measurables.firstOrNull()?.measure(constraints.copy(minWidth = 0, minHeight = 0))
        layout(w, h) {
            if (p != null) {
                val (x0, y0) = PillPlacement.place(spot, w, h, p.width, p.height, density)
                geo[0] = w
                geo[1] = h
                geo[2] = p.width
                geo[3] = p.height
                geo[4] = x0
                geo[5] = y0
                val m = (PillPlacement.MARGIN_DP * density).toInt()
                val x = if (dragging) clampSafe((x0 + dragX).toInt(), m, w - p.width) else x0
                val y = if (dragging) clampSafe((y0 + dragY).toInt(), m, h - p.height + m) else y0
                p.place(x, y)
            }
        }
    }
}

/** [v] kept in [margin, free - margin]; never throws when the window is smaller than the pill. */
private fun clampSafe(
    v: Int,
    margin: Int,
    free: Int,
): Int {
    val lo = minOf(margin, maxOf(0, free))
    val hi = maxOf(lo, free - margin)
    return v.coerceIn(lo, hi)
}

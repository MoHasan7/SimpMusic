/*
 * SimpMusic Fix - a personal build of SimpMusic (GPL-3.0).
 */

package com.maxrave.simpmusic.fix.island

actual object IslandSupport {
    actual val available: Boolean = false

    actual fun canDrawOverlays(): Boolean = false

    actual fun requestOverlayPermission() {}

    actual fun accessibilityHostOn(): Boolean = false

    actual fun openAccessibilitySettings() {}

    actual fun setCalibrating(on: Boolean) {}

    actual fun describeHole(): String = ""
}

/*
 * SimpMusic Fix - a personal build of SimpMusic (GPL-3.0).
 *
 * Optional host for the Dynamic Island. Windows an accessibility service adds
 * (TYPE_ACCESSIBILITY_OVERLAY) are drawn above the status bar, so the black pill really covers the
 * clock and icons under it, the way the iPhone's island does; an ordinary "Display over other apps"
 * window always sits under the status bar. The service reads no screen content
 * (canRetrieveWindowContent=false) and listens only to window-state changes, to know which app is in
 * front.
 *
 * Approach from ajitpal/dynamic-island-android (MIT, Copyright (c) 2026 Ajit Kumar Pal):
 * service/IslandAccessibilityService.kt and docs/ARCHITECTURE.md. Written anew for SimpMusic Fix.
 */

package com.maxrave.simpmusic.fix.island

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent
import com.maxrave.logger.Logger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

class IslandAccessibilityService : AccessibilityService() {
    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        _connected.value = true
        Logger.i(ISLAND_TAG, "accessibility host connected: the island draws above the status bar")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val pkg = event.packageName?.toString() ?: return
        if (pkg == "com.android.systemui") return
        if (pkg != foregroundPackage.value) foregroundPackage.value = pkg
    }

    override fun onInterrupt() {}

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        disconnect()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        disconnect()
        super.onDestroy()
    }

    private fun disconnect() {
        if (instance === this) {
            instance = null
            _connected.value = false
            Logger.i(ISLAND_TAG, "accessibility host disconnected: back to \"Display over other apps\"")
        }
    }

    companion object {
        @Volatile
        var instance: IslandAccessibilityService? = null
            private set

        private val _connected = MutableStateFlow(false)
        val connected: StateFlow<Boolean> = _connected

        /** The app in front, as the last window-state change reported it. */
        val foregroundPackage = MutableStateFlow<String?>(null)
    }
}

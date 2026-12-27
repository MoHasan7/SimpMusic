/*
 * SimpMusic Fix - a personal build of SimpMusic (GPL-3.0).
 */

package com.maxrave.simpmusic.fix.island

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import com.maxrave.logger.Logger
import org.koin.mp.KoinPlatform.getKoin

actual object IslandSupport {
    actual val available: Boolean = true

    actual fun canDrawOverlays(): Boolean = runCatching { Settings.canDrawOverlays(getKoin().get<Context>()) }.getOrDefault(false)

    actual fun requestOverlayPermission() {
        val context = getKoin().get<Context>()
        runCatching {
            context.startActivity(
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${context.packageName}"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }.onFailure {
            Logger.e(ISLAND_TAG, "could not open the overlay permission screen: ${it.message}")
        }
    }

    actual fun accessibilityHostOn(): Boolean = IslandAccessibilityService.instance != null

    actual fun openAccessibilitySettings() {
        val context = getKoin().get<Context>()
        runCatching {
            context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }.onFailure {
            Logger.e(ISLAND_TAG, "could not open Accessibility settings: ${it.message}")
        }
    }

    actual fun setCalibrating(on: Boolean) {
        DynamicIsland.calibrating.value = on
        Logger.i(ISLAND_TAG, "calibration ${if (on) "started" else "ended"}")
    }

    actual fun describeHole(): String {
        val context = getKoin().get<Context>()
        return runCatching {
            val wm = context.getSystemService(Context.WINDOW_SERVICE) as android.view.WindowManager
            val d = context.resources.displayMetrics.density
            val sb = IslandGeometry.statusBarHeight(context, wm, d)
            val w = context.resources.displayMetrics.widthPixels
            val h = IslandGeometry.detectHole(context, w, sb, d)
            if (h == null) {
                "No camera hole reported by Android; Around camera falls back to Centre"
            } else {
                "Camera hole at ${(h.cx / d).toInt()}×${(h.cy / d).toInt()} dp, ${(h.r * 2 / d).toInt()} dp wide (from ${h.source}); status bar ${(sb / d).toInt()} dp"
            }
        }.getOrDefault("")
    }
}

const val ISLAND_TAG = "Fix/Island"

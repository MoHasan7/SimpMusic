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
}

const val ISLAND_TAG = "Fix/Island"

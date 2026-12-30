/*
 * SimpMusic Fix - a personal build of SimpMusic (GPL-3.0).
 */

package com.maxrave.simpmusic.fix.likes

import com.maxrave.logger.Logger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * SimpMusic Fix: the Windows app's stand-in for Android's WorkManager. While the app runs it asks
 * AccountLikes every 5 minutes; AccountLikes itself decides what is due (queued heart changes with
 * their backoff, a quick sync at most every 30 min, a full sync every 6 h). A failed send asks for
 * a retry, which here just means the next tick comes sooner (1 min).
 */
object DesktopLikesScheduler {
    private const val TICK_MS = 5 * 60_000L
    private const val RETRY_MS = 60_000L

    @Volatile
    private var retrySoon = false

    fun install() {
        AccountLikes.retryLater = { retrySoon = true }
        AccountLikes.install()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            delay(60_000)
            while (isActive) {
                runCatching { AccountLikes.tick() }.onFailure { Logger.e(LIKES_TAG, "desktop tick: ${it.message}") }
                var waited = 0L
                while (waited < TICK_MS && !(retrySoon && waited >= RETRY_MS)) {
                    delay(10_000)
                    waited += 10_000
                }
                retrySoon = false
            }
        }
        Logger.i(LIKES_TAG, "desktop scheduler on (tick ${TICK_MS / 60_000} min)")
    }
}

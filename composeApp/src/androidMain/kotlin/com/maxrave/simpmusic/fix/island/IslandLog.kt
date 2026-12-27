/*
 * SimpMusic Fix - a personal build of SimpMusic (GPL-3.0).
 */

package com.maxrave.simpmusic.fix.island

import android.os.SystemClock
import com.maxrave.logger.Logger
import com.maxrave.simpmusic.fix.FixDiagnostics

/**
 * The island's log. Every event reaches the diagnostics timeline (Settings › SimpMusic Fix › Send
 * diagnostics report); the App log gets the same line at most once per [event]'s minGapMs for each
 * kind, with how many were left out since, so a flicker shows up as a count, not a flood.
 * [verbose] lines are recorded only while "Record 60 s" runs.
 */
internal object IslandLog {
    private val lastLogged = HashMap<String, Long>()
    private val skipped = HashMap<String, Int>()

    @Synchronized
    fun event(
        key: String,
        message: String,
        minGapMs: Long = 2_000L,
    ) {
        val now = SystemClock.elapsedRealtime()
        val last = lastLogged[key]
        if (last == null || now - last >= minGapMs) {
            lastLogged[key] = now
            val n = skipped.remove(key) ?: 0
            // The diagnostics writer copies Fix/... App-log lines into the timeline.
            Logger.i(ISLAND_TAG, if (n > 0) "$message (+$n more \"$key\" since the last one)" else message)
        } else {
            skipped[key] = (skipped[key] ?: 0) + 1
            FixDiagnostics.timeline(ISLAND_TAG, message)
        }
    }

    fun verbose(
        key: String,
        message: String,
    ) {
        if (FixDiagnostics.verbose) FixDiagnostics.timeline(ISLAND_TAG, "[v:$key] $message")
    }
}

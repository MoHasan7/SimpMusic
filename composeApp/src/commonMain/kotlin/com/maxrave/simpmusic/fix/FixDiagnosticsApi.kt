/*
 * SimpMusic Fix - a personal build of SimpMusic (GPL-3.0).
 */

package com.maxrave.simpmusic.fix

import kotlinx.coroutines.flow.StateFlow

/**
 * SimpMusic Fix: the diagnostics report (Settings › SimpMusic Fix › Send diagnostics report). One
 * text file with the build, the phone, the screen and camera hole, the island's state and settings,
 * recent Fix/... logs, crashes and ANRs, and the island/update/lyrics timeline, with cookies, tokens
 * and account IDs removed, handed to Android's share sheet. Only Android builds one.
 */
expect object FixDiagnostics {
    val available: Boolean

    /** Where the reports and the timeline are kept, for Settings. */
    val location: String

    /** Seconds left of a "Record 60 s" run; 0 when not recording. */
    val recordingSecondsLeft: StateFlow<Int>

    /** True while a report is being put together. */
    val building: StateFlow<Boolean>

    /** Builds the report and opens the share sheet. */
    fun sendReport()

    /** Detailed island logging for 60 s, then the report and the share sheet. */
    fun startRecording()

    /** Ends a recording early and sends the report now. */
    fun stopRecordingAndSend()
}

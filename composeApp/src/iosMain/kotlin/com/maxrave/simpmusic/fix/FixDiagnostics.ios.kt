/*
 * SimpMusic Fix - a personal build of SimpMusic (GPL-3.0).
 */

package com.maxrave.simpmusic.fix

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

actual object FixDiagnostics {
    actual val available: Boolean = false
    actual val location: String = ""
    actual val recordingSecondsLeft: StateFlow<Int> = MutableStateFlow(0)
    actual val building: StateFlow<Boolean> = MutableStateFlow(false)

    actual fun sendReport() {}

    actual fun startRecording() {}

    actual fun stopRecordingAndSend() {}
}

/*
 * SimpMusic Fix - a personal build of SimpMusic (GPL-3.0).
 *
 * "Transcribed lyrics" for a song in a live stream that no lyric source has: Android's own
 * speech recognizer listens to the player's audio (not the microphone) through
 * RecognizerIntent.EXTRA_AUDIO_SOURCE (Android 13+), on-device when the phone has it. Off by
 * default (Settings › SimpMusic Fix › Transcribed lyrics); Android still requires the microphone
 * permission for any speech recognition. Sung words are hard for it: the lines carry a
 * "Transcribed" badge and are never saved as lyrics. Logs: Fix/Recognize.
 */

package com.maxrave.simpmusic.fix.recognize

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.core.content.ContextCompat
import com.maxrave.domain.utils.FixAudioTap
import com.maxrave.logger.Logger
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

internal object StreamTranscriber {
    private const val TAG = RECOGNIZE_TAG
    private const val MAX_RESTARTS = 5

    private val main = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private var writer: Thread? = null
    private var writeSide: ParcelFileDescriptor? = null
    private var readSide: ParcelFileDescriptor? = null

    @Volatile private var running = false
    private var videoId: String? = null
    private var streamTitle = ""
    private var key: String? = null
    private var language = "es-ES"
    private var onDevice = false
    private var fellBackFromOnDevice = false
    private var restarts = 0
    private var accepted = false
    private var segments = 0
    private var state = "idle"

    fun describe(): String = "$state (on-device=$onDevice, segments=$segments, restarts=$restarts, lang=$language)"

    /** Main thread. Starts transcribing the song [key] of stream [videoId]. */
    fun start(
        context: Context,
        videoId: String,
        title: String,
        key: String,
        lang: String,
        allowOnDevice: Boolean = true,
    ) {
        if (running && this.key == key) return
        stop("restart for a new song")
        this.videoId = videoId
        this.streamTitle = title
        this.key = key
        this.language = lang
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            state = "not possible: Android ${Build.VERSION.RELEASE} cannot take our audio (EXTRA_AUDIO_SOURCE needs Android 13)"
            Logger.w(TAG, "transcription: $state")
            return
        }
        startApi33(context, title, lang, allowOnDevice)
    }

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun startApi33(
        context: Context,
        title: String,
        lang: String,
        allowOnDevice: Boolean,
    ) {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            state = "microphone permission not granted (Android needs it for speech recognition)"
            Logger.w(TAG, "transcription: $state")
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(context)) {
            state = "no speech recognition service on this phone"
            Logger.w(TAG, "transcription: $state")
            return
        }
        onDevice = allowOnDevice && SpeechRecognizer.isOnDeviceRecognitionAvailable(context)
        val r =
            runCatching {
                if (onDevice) SpeechRecognizer.createOnDeviceSpeechRecognizer(context) else SpeechRecognizer.createSpeechRecognizer(context)
            }.getOrElse {
                state = "recognizer not created: ${it::class.simpleName}"
                Logger.w(TAG, "transcription: $state")
                return
            }
        val pipe =
            runCatching { ParcelFileDescriptor.createPipe() }.getOrElse {
                r.destroy()
                state = "pipe not created"
                return
            }
        writeSide = pipe[1]
        readSide = pipe[0]
        recognizer = r
        running = true
        accepted = false
        r.setRecognitionListener(listener(context))
        val intent =
            Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, lang)
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, pipe[0])
                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, FixAudioTap.SAMPLE_RATE)
                // One long session that ends only when our audio stops.
                putExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION, RecognizerIntent.EXTRA_AUDIO_SOURCE)
            }
        state = "starting (${if (onDevice) "on-device" else "system recognizer, offline preferred"}, $lang)"
        Logger.i(TAG, "transcription: $state for \"$title\"")
        runCatching { r.startListening(intent) }.onFailure {
            state = "startListening failed: ${it::class.simpleName}"
            Logger.w(TAG, "transcription: $state")
            stop("start failed")
            return
        }
        // The read end stays open until stop(): the recognizer may take the intent only once its
        // service has connected.
        startWriter(pipe[1])
    }

    private fun startWriter(fd: ParcelFileDescriptor) {
        val t =
            Thread({
                val out = ParcelFileDescriptor.AutoCloseOutputStream(fd)
                var from = StreamRecognizer.totalSamples
                try {
                    while (running) {
                        val (pcm, next) = StreamRecognizer.readSince(from)
                        from = next
                        if (pcm.isNotEmpty()) {
                            val bb = ByteBuffer.allocate(pcm.size * 2).order(ByteOrder.LITTLE_ENDIAN)
                            bb.asShortBuffer().put(pcm)
                            out.write(bb.array())
                        }
                        Thread.sleep(100)
                    }
                } catch (_: IOException) {
                    // The recognizer closed its end.
                } catch (_: InterruptedException) {
                } finally {
                    runCatching { out.close() }
                }
            }, "fix-transcriber")
        t.isDaemon = true
        writer = t
        t.start()
    }

    private fun errorName(code: Int): String =
        when (code) {
            SpeechRecognizer.ERROR_AUDIO -> "audio"
            SpeechRecognizer.ERROR_CLIENT -> "client"
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "insufficient permissions"
            SpeechRecognizer.ERROR_NETWORK -> "network"
            SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "network timeout"
            SpeechRecognizer.ERROR_NO_MATCH -> "no match"
            SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "busy"
            SpeechRecognizer.ERROR_SERVER -> "server"
            SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "speech timeout"
            SpeechRecognizer.ERROR_TOO_MANY_REQUESTS -> "too many requests"
            SpeechRecognizer.ERROR_SERVER_DISCONNECTED -> "server disconnected"
            SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED -> "language not supported"
            SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> "language unavailable (offline pack missing?)"
            SpeechRecognizer.ERROR_CANNOT_CHECK_SUPPORT -> "cannot check support"
            else -> "code $code"
        }

    private fun addLine(text: String) {
        val id = videoId ?: return
        val k = key ?: return
        val clean = text.trim()
        if (clean.isEmpty()) return
        segments++
        StreamRecognition.update(id, streamTitle) { st ->
            val cur = st.current
            if (cur == null || cur.key != k) {
                st
            } else {
                st.copy(current = cur.copy(lyricsKind = StreamLyricsKind.TRANSCRIBED, transcript = (cur.transcript + clean).takeLast(40)))
            }
        }
    }

    private fun listener(context: Context) =
        object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                if (!accepted) {
                    accepted = true
                    state = "running: the recognizer accepted our audio source (${if (onDevice) "on-device" else "system recognizer"})"
                    Logger.i(TAG, "transcription: $state")
                }
            }

            override fun onBeginningOfSpeech() {}

            override fun onRmsChanged(rmsdB: Float) {}

            override fun onBufferReceived(buffer: ByteArray?) {}

            override fun onEndOfSpeech() {}

            override fun onError(error: Int) {
                val name = errorName(error)
                Logger.w(TAG, "transcription error: $name (on-device=$onDevice, accepted audio=$accepted)")
                val id = videoId
                val k = key
                val wasOnDevice = onDevice
                stop("error $name")
                if (id == null || k == null) return
                when {
                    error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> state = "stopped: $name"
                    wasOnDevice && (error == SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED || error == SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE) && !fellBackFromOnDevice -> {
                        fellBackFromOnDevice = true
                        Logger.i(TAG, "transcription: on-device recognizer has no $language, trying the system recognizer (offline preferred)")
                        main.post { start(context, id, streamTitle, k, language, allowOnDevice = false) }
                    }
                    restarts < MAX_RESTARTS -> {
                        restarts++
                        main.postDelayed({ if (key == k && !running) start(context, id, streamTitle, k, language, allowOnDevice = !fellBackFromOnDevice) }, 3_000)
                    }
                    else -> state = "stopped after $MAX_RESTARTS restarts (last error: $name)"
                }
            }

            override fun onResults(results: Bundle?) {
                results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.let(::addLine)
            }

            override fun onPartialResults(partialResults: Bundle?) {}

            override fun onEvent(
                eventType: Int,
                params: Bundle?,
            ) {}

            override fun onSegmentResults(segmentResults: Bundle) {
                val text = segmentResults.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                if (segments == 0 && text != null) Logger.i(TAG, "transcription: first line heard (${text.length} chars)")
                text?.let(::addLine)
            }

            override fun onEndOfSegmentedSession() {
                Logger.i(TAG, "transcription: session ended after $segments lines")
            }
        }

    /** Main thread or any: stops and frees the recognizer. */
    fun stop(why: String) {
        val wasRunning = running
        running = false
        writer?.interrupt()
        writer = null
        runCatching { writeSide?.close() }
        writeSide = null
        runCatching { readSide?.close() }
        readSide = null
        val r = recognizer
        recognizer = null
        if (r != null) {
            val free = {
                runCatching { r.cancel() }
                runCatching { r.destroy() }
            }
            if (Looper.myLooper() == Looper.getMainLooper()) free() else main.post { free() }
        }
        if (wasRunning) {
            Logger.i(TAG, "transcription stopped: $why ($segments lines)")
            state = "stopped: $why"
        }
        if (why == "new song identified" || why == "left the stream") {
            restarts = 0
            fellBackFromOnDevice = false
            segments = 0
            key = null
        }
    }
}

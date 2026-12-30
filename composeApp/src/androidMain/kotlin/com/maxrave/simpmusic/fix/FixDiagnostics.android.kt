/*
 * SimpMusic Fix - a personal build of SimpMusic (GPL-3.0).
 *
 * The diagnostics report (Settings › SimpMusic Fix › Send diagnostics report) and the timeline it
 * carries. The timeline is a ring buffer on disk (files/diagnostics/timeline.log, about 1 MB at
 * most, so it survives restarts): every Fix/... log line at Info and above (island attach/detach/
 * hidden changes with their inputs, updater steps, lyrics sources per song, ...), every error from
 * any tag with its stack trace, uncaught crashes, and, while "Record 60 s" runs, the island's
 * verbose lines. Nothing secret goes in the report: settings whose names or values look like a
 * cookie, token, key or account ID are replaced by their length, and the log lines are scrubbed.
 */

package com.maxrave.simpmusic.fix

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.app.Application
import android.app.ApplicationExitInfo
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.RectF
import android.os.Build
import android.os.Process
import android.provider.Settings
import android.view.WindowInsets
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.FileProvider
import co.touchlab.kermit.LogWriter
import co.touchlab.kermit.Severity
import com.maxrave.logger.Logger
import com.maxrave.simpmusic.fix.island.DynamicIsland
import com.maxrave.simpmusic.fix.island.ISLAND_CAL_CORNER_KEY
import com.maxrave.simpmusic.fix.island.ISLAND_CAL_SIZE_KEY
import com.maxrave.simpmusic.fix.island.ISLAND_CAL_X_KEY
import com.maxrave.simpmusic.fix.island.ISLAND_CAL_Y_KEY
import com.maxrave.simpmusic.fix.island.ISLAND_LYRICS_KEY
import com.maxrave.simpmusic.fix.island.ISLAND_POSITION_KEY
import com.maxrave.simpmusic.fix.island.ISLAND_PREF_KEY
import com.maxrave.simpmusic.fix.island.IslandAccessibilityService
import com.maxrave.simpmusic.fix.island.IslandGeometry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintWriter
import java.io.RandomAccessFile
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

actual object FixDiagnostics {
    private const val TAG = "Fix/Diagnostics"
    private const val RING_MAX_BYTES = 1_000_000L
    private const val RING_KEEP_BYTES = 700_000L
    private const val LOG_LINES = 2_000
    private const val ZIP_ABOVE_BYTES = 1_500_000
    private const val RECORD_SECONDS = 60
    private const val CHANNEL = "fix_diagnostics"

    private var app: Application? = null
    private var ringFile: File? = null
    private val writer = Executors.newSingleThreadExecutor { r -> Thread(r, "fix-diagnostics").apply { isDaemon = true } }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var recordJob: Job? = null

    /** True while "Record 60 s" runs: the island writes its detailed lines to the timeline. */
    @Volatile
    var verbose: Boolean = false
        private set

    actual val available: Boolean = true

    actual val location: String
        get() = reportDir()?.path ?: "Android/data/<app>/files/diagnostics"

    private val _recording = MutableStateFlow(0)
    actual val recordingSecondsLeft: StateFlow<Int> = _recording

    private val _building = MutableStateFlow(false)
    actual val building: StateFlow<Boolean> = _building

    /** Called once from Application.onCreate, after Logger.enableFileLogging. */
    fun install(application: Application) {
        if (app != null) return
        app = application
        ringFile = File(application.filesDir, "diagnostics/timeline.log").apply { parentFile?.mkdirs() }
        runCatching { co.touchlab.kermit.Logger.addLogWriter(TimelineWriter) }
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching {
                writer.submit(Runnable { appendNow(System.currentTimeMillis(), 'A', "Fix/Crash", "uncaught exception in thread \"${thread.name}\"", throwable) })
                    .get(1, TimeUnit.SECONDS)
            }
            previous?.uncaughtException(thread, throwable)
        }
        val importance =
            runCatching {
                val info = android.app.ActivityManager.RunningAppProcessInfo()
                android.app.ActivityManager.getMyMemoryState(info)
                info.importance.toString()
            }.getOrDefault("?")
        timeline(TAG, "--- app started: ${versionLine(application)}, pid ${Process.myPid()}, importance at start $importance ---")
    }

    /** Adds a line to the timeline only (not the App log). */
    fun timeline(
        tag: String,
        message: String,
        level: Char = 'I',
        throwable: Throwable? = null,
    ) {
        val time = System.currentTimeMillis()
        runCatching { writer.execute { appendNow(time, level, tag, message, throwable) } }
    }

    private val lineTime = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS Z", Locale.US)

    /** On the writer thread only. */
    private fun appendNow(
        time: Long,
        level: Char,
        tag: String,
        message: String,
        throwable: Throwable?,
    ) {
        val file = ringFile ?: return
        runCatching {
            val text =
                buildString {
                    append(lineTime.format(Date(time))).append(' ').append(level).append('/').append(tag).append(": ").append(message).append('\n')
                    if (throwable != null) {
                        val sw = StringWriter()
                        throwable.printStackTrace(PrintWriter(sw))
                        sw.toString().lineSequence().filter { it.isNotBlank() }.forEach { append("    ").append(it).append('\n') }
                    }
                }
            file.appendText(text)
            if (file.length() > RING_MAX_BYTES) trim(file)
        }
    }

    private fun trim(file: File) {
        val bytes =
            RandomAccessFile(file, "r").use { raf ->
                val start = (raf.length() - RING_KEEP_BYTES).coerceAtLeast(0)
                raf.seek(start)
                ByteArray((raf.length() - start).toInt()).also { raf.readFully(it) }
            }
        val cut = bytes.indexOf('\n'.code.toByte()).let { if (it < 0) 0 else it + 1 }
        val tmp = File(file.parentFile, "timeline.tmp")
        tmp.outputStream().use { it.write(bytes, cut, bytes.size - cut) }
        tmp.renameTo(file)
    }

    /** Copies Fix/... lines (and every error, with its stack trace) into the timeline. */
    private object TimelineWriter : LogWriter() {
        override fun isLoggable(
            tag: String,
            severity: Severity,
        ): Boolean = (tag.startsWith("Fix/") && (severity >= Severity.Info || verbose)) || severity >= Severity.Error

        override fun log(
            severity: Severity,
            message: String,
            tag: String,
            throwable: Throwable?,
        ) {
            if (!isLoggable(tag, severity)) return
            timeline(tag, message, severity.name.first(), throwable)
        }
    }

    // ---- recording ---------------------------------------------------------------------------

    actual fun startRecording() {
        if (recordJob?.isActive == true) return
        recordJob =
            scope.launch {
                verbose = true
                timeline(TAG, "=== recording started: detailed island logging for ${RECORD_SECONDS}s; ${DynamicIsland.describeState()} ===")
                Logger.i(TAG, "recording ${RECORD_SECONDS}s of detailed island logs")
                try {
                    for (left in RECORD_SECONDS downTo 1) {
                        _recording.value = left
                        delay(1_000)
                    }
                } finally {
                    verbose = false
                    _recording.value = 0
                    timeline(TAG, "=== recording ended; ${DynamicIsland.describeState()} ===")
                }
                buildAndShare("recording")
            }
    }

    actual fun stopRecordingAndSend() {
        val job = recordJob
        if (job?.isActive == true) {
            job.cancel()
            recordJob = null
            buildAndShare("recording (stopped early)")
        } else {
            sendReport()
        }
    }

    actual fun sendReport() = buildAndShare("button")

    private fun buildAndShare(why: String) {
        val context = app ?: return
        if (_building.value) return
        _building.value = true
        scope.launch {
            try {
                // Flush the timeline first so the report holds everything up to now.
                withContext(Dispatchers.IO) { runCatching { writer.submit(Runnable { }).get(3, TimeUnit.SECONDS) } }
                val file = withContext(Dispatchers.IO) { writeReport(context, why) }
                Logger.i(TAG, "report written: ${file.name}, ${file.length() / 1024} KB")
                share(context, file)
            } catch (e: Throwable) {
                Logger.e(TAG, "could not build the diagnostics report: ${e::class.simpleName}: ${e.message}", e)
            } finally {
                _building.value = false
            }
        }
    }

    private fun reportDir(): File? {
        val context = app ?: return null
        return (context.getExternalFilesDir("diagnostics") ?: File(context.cacheDir, "diagnostics")).apply { mkdirs() }
    }

    private fun writeReport(
        context: Context,
        why: String,
    ): File {
        val text = Redact.scrub(buildReport(context, why))
        val dir = reportDir() ?: File(context.cacheDir, "diagnostics").apply { mkdirs() }
        // Only the newest few reports are kept.
        dir.listFiles()?.sortedByDescending { it.lastModified() }?.drop(4)?.forEach { it.delete() }
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val base = "simpmusic-fix-diagnostics-${buildTag(context)}-$stamp"
        val bytes = text.toByteArray()
        return if (bytes.size > ZIP_ABOVE_BYTES) {
            File(dir, "$base.zip").also { f ->
                ZipOutputStream(f.outputStream()).use { zip ->
                    zip.putNextEntry(ZipEntry("$base.txt"))
                    zip.write(bytes)
                    zip.closeEntry()
                }
            }
        } else {
            File(dir, "$base.txt").also { it.writeBytes(bytes) }
        }
    }

    private fun share(
        context: Context,
        file: File,
    ) {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.FileProvider", file)
        val send =
            Intent(Intent.ACTION_SEND).apply {
                type = if (file.name.endsWith(".zip")) "application/zip" else "text/plain"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, "SimpMusic Fix diagnostics (${buildTag(context)})")
                putExtra(Intent.EXTRA_TEXT, "SimpMusic Fix diagnostics report ${file.name}")
                clipData = ClipData.newRawUri(file.name, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        val chooser =
            Intent.createChooser(send, "Send diagnostics report").apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        val opened = runCatching { context.startActivity(chooser) }.isSuccess
        // From the background Android may not open it; a notification always can.
        if (!opened || !DynamicIsland.inApp) notifyReady(context, chooser, file)
    }

    @SuppressLint("MissingPermission")
    private fun notifyReady(
        context: Context,
        chooser: Intent,
        file: File,
    ) {
        runCatching {
            val nm = context.getSystemService(NotificationManager::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                nm.createNotificationChannel(NotificationChannel(CHANNEL, "Diagnostics reports", NotificationManager.IMPORTANCE_HIGH))
            }
            val pi = PendingIntent.getActivity(context, 7301, chooser, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            val n =
                NotificationCompat
                    .Builder(context, CHANNEL)
                    .setSmallIcon(android.R.drawable.stat_sys_upload_done)
                    .setContentTitle("Diagnostics report ready")
                    .setContentText("Tap to share ${file.name}")
                    .setContentIntent(pi)
                    .setAutoCancel(true)
                    .setPriority(NotificationCompat.PRIORITY_HIGH)
                    .build()
            NotificationManagerCompat.from(context).notify(7301, n)
        }.onFailure { Logger.w(TAG, "could not post the report notification: ${it.message}") }
    }

    // ---- the report --------------------------------------------------------------------------

    private fun versionCode(context: Context): Long =
        runCatching {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            @Suppress("DEPRECATION")
            val legacy = info.versionCode.toLong()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.longVersionCode else legacy
        }.getOrDefault(0L)

    private fun buildTag(context: Context): String = versionCode(context).let { if (it > 100_000) "fix-${it - 100_000}" else "v$it" }

    private fun versionLine(context: Context): String {
        val name = runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull()
        return "${context.packageName} $name (${versionCode(context)}, ${buildTag(context)})"
    }

    @SuppressLint("PrivateApi")
    private fun prop(name: String): String =
        runCatching {
            val sp = Class.forName("android.os.SystemProperties")
            sp.getMethod("get", String::class.java, String::class.java).invoke(null, name, "") as String
        }.getOrDefault("")

    private fun buildReport(
        context: Context,
        why: String,
    ): String =
        buildString {
            fun section(title: String) = append("\n==================== ").append(title).append(" ====================\n")

            fun line(
                k: String,
                v: Any?,
            ) = append(k).append(": ").append(v?.toString() ?: "-").append('\n')

            fun safe(
                k: String,
                block: () -> Any?,
            ) = line(k, runCatching(block).getOrElse { "error: ${it::class.simpleName}: ${it.message}" })

            append("SimpMusic Fix diagnostics report\n")
            line("Generated", SimpleDateFormat("yyyy-MM-dd HH:mm:ss Z", Locale.US).format(Date()))
            line("Trigger", why)

            section("App")
            val pm = context.packageManager
            val info = runCatching { pm.getPackageInfo(context.packageName, 0) }.getOrNull()
            line("Package", context.packageName)
            line("versionName", info?.versionName)
            line("versionCode", versionCode(context))
            line("Build tag", buildTag(context))
            line("Debuggable", (context.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0)
            line("Installed", info?.firstInstallTime?.let { Date(it) })
            line("Updated", info?.lastUpdateTime?.let { Date(it) })
            safe("Installer") {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    pm.getInstallSourceInfo(context.packageName).installingPackageName
                } else {
                    @Suppress("DEPRECATION")
                    val installer = pm.getInstallerPackageName(context.packageName)
                    installer
                }
            }
            safe("Install unknown apps allowed") { if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) pm.canRequestPackageInstalls() else true }
            safe("Notifications allowed") { NotificationManagerCompat.from(context).areNotificationsEnabled() }
            safe("Battery optimisation ignored") {
                (context.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager).isIgnoringBatteryOptimizations(context.packageName)
            }

            section("Device")
            line("Manufacturer / brand", "${Build.MANUFACTURER} / ${Build.BRAND}")
            line("Model / device / product", "${Build.MODEL} / ${Build.DEVICE} / ${Build.PRODUCT}")
            line("Android", "${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT}), security patch ${Build.VERSION.SECURITY_PATCH}")
            line("Build (Build.DISPLAY)", Build.DISPLAY)
            line("Fingerprint", Build.FINGERPRINT)
            line("Incremental", Build.VERSION.INCREMENTAL)
            for (p in listOf(
                "ro.build.version.ota", "ro.rom.version", "ro.build.version.oplusrom", "ro.oxygen.version",
                "ro.build.ota.versionname", "ro.build.display.full_id", "ro.product.name", "ro.vendor.oplus.market.name",
                "persist.sys.oplus.region", "ro.build.version.opporom",
            )) {
                prop(p).takeIf { it.isNotEmpty() }?.let { line(p, it) }
            }
            safe("ABIs") { Build.SUPPORTED_ABIS.joinToString() }
            safe("Memory class") { (context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).memoryClass.toString() + " MB" }

            section("Screen")
            val metrics = context.resources.displayMetrics
            val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            line("Density / dpi", "${metrics.density} / ${metrics.densityDpi}")
            line("DisplayMetrics", "${metrics.widthPixels}x${metrics.heightPixels}")
            safe("Orientation") { context.resources.configuration.orientation }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                safe("Maximum window bounds") { wm.maximumWindowMetrics.bounds.toShortString() }
                safe("Status bar inset (ignoring visibility)") {
                    wm.maximumWindowMetrics.windowInsets.getInsetsIgnoringVisibility(WindowInsets.Type.statusBars()).top
                }
                safe("Status bar visible now (display insets)") {
                    val i = wm.currentWindowMetrics.windowInsets
                    "${i.isVisible(WindowInsets.Type.statusBars())}, top inset ${i.getInsets(WindowInsets.Type.statusBars()).top}"
                }
                safe("Navigation bar inset") {
                    wm.maximumWindowMetrics.windowInsets.getInsetsIgnoringVisibility(WindowInsets.Type.navigationBars())
                }
            }
            safe("Status bar height used by the island") { IslandGeometry.statusBarHeight(context, wm, metrics.density) }
            safe("Refresh rate") {
                (context.getSystemService(Context.DISPLAY_SERVICE) as android.hardware.display.DisplayManager)
                    .getDisplay(android.view.Display.DEFAULT_DISPLAY)
                    .refreshRate
            }

            section("Display cutout / camera hole")
            val display =
                runCatching {
                    (context.getSystemService(Context.DISPLAY_SERVICE) as android.hardware.display.DisplayManager)
                        .getDisplay(android.view.Display.DEFAULT_DISPLAY)
                }.getOrNull()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                safe("Display.cutout boundingRects") { display?.cutout?.boundingRects?.joinToString { it.toShortString() } ?: "none" }
                safe("Display.cutout safe insets") {
                    display?.cutout?.let { "l=${it.safeInsetLeft} t=${it.safeInsetTop} r=${it.safeInsetRight} b=${it.safeInsetBottom}" } ?: "none"
                }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                safe("Display.cutout path bounds") {
                    display?.cutout?.cutoutPath?.let { p ->
                        val b = RectF()
                        @Suppress("DEPRECATION")
                        p.computeBounds(b, true)
                        "[${b.left},${b.top}][${b.right},${b.bottom}]"
                    } ?: "none"
                }
            }
            line("Cutout an activity reported", DynamicIsland.activityCutout?.toShortString())
            for (p in listOf("ro.oplus.display.screenhole.positon", "ro.oppo.screenhole.positon", "ro.oplus.display.screenhole.size")) {
                line(p, prop(p).ifEmpty { "(unset)" })
            }
            safe("Detected hole (before calibration)") {
                IslandGeometry.detectHole(context, metrics.widthPixels, IslandGeometry.statusBarHeight(context, wm, metrics.density), metrics.density)?.let {
                    "centre (${it.cx}, ${it.cy}) px, r=${it.r} px, from ${it.source}"
                } ?: "none"
            }

            section("Dynamic Island")
            val prefs = readPreferences(context)
            for (k in listOf(ISLAND_PREF_KEY, ISLAND_POSITION_KEY, ISLAND_LYRICS_KEY, ISLAND_CAL_X_KEY, ISLAND_CAL_Y_KEY, ISLAND_CAL_SIZE_KEY, ISLAND_CAL_CORNER_KEY, "fix_island_offset_x", "fix_island_offset_y", "fix_island_anchor", "fix_island_two_line")) {
                line(k, prefs[k] ?: "(unset)")
            }
            line("Calibration note", "x/y/size are tenths of a dp; corner is % of fully round")
            safe("Display over other apps granted") { Settings.canDrawOverlays(context) }
            line("Accessibility host connected", IslandAccessibilityService.instance != null)
            safe("Accessibility service enabled in Settings") {
                (Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: "")
                    .split(':')
                    .any { it.startsWith(context.packageName + "/") }
            }
            line("Active host", if (IslandAccessibilityService.instance != null) "accessibility overlay (above the status bar)" else "display over other apps (under the status bar)")
            line("Last window in front (service)", IslandAccessibilityService.foregroundPackage.value)
            safe("Island state") { DynamicIsland.describeState() }

            section("Song recognition in lives")
            safe("Recognizer") { com.maxrave.simpmusic.fix.recognize.StreamRecognizer.describe() }
            for (k in listOf(com.maxrave.simpmusic.fix.recognize.RECOGNIZE_AUTO_KEY, com.maxrave.simpmusic.fix.recognize.RECOGNIZE_TRANSCRIBE_KEY)) {
                line(k, prefs[k] ?: "(unset)")
            }
            safe("Microphone permission (transcription only)") {
                androidx.core.content.ContextCompat.checkSelfPermission(context, android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED
            }
            safe("Speech recognition") {
                "available=${android.speech.SpeechRecognizer.isRecognitionAvailable(context)}" +
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) ", on-device=${android.speech.SpeechRecognizer.isOnDeviceRecognitionAvailable(context)}" else ", on-device=n/a (Android < 12)"
            }
            safe("Streams kept") {
                com.maxrave.simpmusic.fix.recognize.StreamRecognition.states.value.values.joinToString("; ") {
                    "${it.videoId} \"${it.streamTitle}\": ${it.history.size} songs, listened ${it.listenedMs / 60_000} min" + (it.ended?.let { e -> ", ended (streamed ${e.streamedMs?.let { ms -> ms / 60_000 } ?: "?"} min, youtube=${e.fromYouTube})" } ?: "")
                }.ifEmpty { "none" }
            }

            section("Player (programmatic play)")
            safe("Player focus / resume") { com.maxrave.domain.utils.FixPlayGuard.describe?.invoke() ?: "player not created yet" }
            safe("Auto-resume limit after a transient audio focus loss") { "${com.maxrave.domain.utils.FixPlayGuard.maxAutoResumeMs / 1000} s" }
            safe("Last play pressed") {
                val at = com.maxrave.domain.utils.FixPlayGuard.lastPlayRequestAt
                if (at == 0L) "never since start (nothing may start playing until something asks)" else "${(android.os.SystemClock.elapsedRealtime() - at) / 1000} s ago"
            }
            safe("Last play requests (who asked)") { com.maxrave.domain.utils.FixPlayGuard.recentPlays.joinToString("\n").ifEmpty { "none since start" } }

            section("Likes sync (YouTube / YouTube Music)")
            safe("State") {
                kotlinx.coroutines.runBlocking { kotlinx.coroutines.withTimeoutOrNull(3_000) { com.maxrave.simpmusic.fix.likes.AccountLikes.diagnostics() } } ?: "timed out"
            }

            section("Continuity (paired device: continue, now playing, remote)")
            safe("State") {
                kotlinx.coroutines.runBlocking { kotlinx.coroutines.withTimeoutOrNull(3_000) { com.maxrave.simpmusic.fix.continuity.Continuity.diagnostics() } } ?: "timed out"
            }

            section("Settings (secrets removed)")
            if (prefs.isEmpty()) append("(could not read the settings file)\n")
            prefs.toSortedMap().forEach { (k, v) ->
                // The likes/continuity state is summarised above (it holds song ids, and can be long).
                if (k.startsWith("fix_likes_state") || k.startsWith("fix_cont_")) line(k, "(kept, ${v.toString().length} chars; see the sections above)") else line(k, Redact.setting(k, v))
            }

            section("Process exits (crashes, ANRs, kills; newest first)")
            append(exitReasons(context))

            section("Timeline (island attach/detach/hidden, updater, lyrics, errors; ring buffer, oldest first)")
            append(runCatching { ringFile?.takeIf { it.exists() }?.readText() }.getOrNull() ?: "(empty)\n")

            section("App log: Fix/... lines and errors (last $LOG_LINES lines)")
            append(appLogTail())

            section("Error log (last 400 lines)")
            append(
                runCatching {
                    Logger.logFiles(Logger.ERROR_LOG).map(::File).filter { it.exists() }.flatMap { it.readLines() }.takeLast(400).joinToString("\n")
                }.getOrDefault("(none)"),
            ).append('\n')
            append("\n--- end of report ---\n")
        }

    private val head = Regex("""^.{0,48}?\b([VDIWEA])/([^:\s][^:]*): """)

    /** Fix/... entries and every error entry from the App log, with their continuation lines. */
    private fun appLogTail(): String =
        runCatching {
            val out = ArrayList<String>()
            var keep = false
            Logger.logFiles(Logger.APP_LOG).map(::File).filter { it.exists() }.forEach { f ->
                f.forEachLine { l ->
                    val m = head.find(l)
                    if (m != null) {
                        val level = m.groupValues[1][0]
                        keep = m.groupValues[2].startsWith("Fix/") || level == 'E' || level == 'A'
                    }
                    if (keep) {
                        out.add(l)
                        if (out.size > LOG_LINES * 2) out.subList(0, LOG_LINES).clear()
                    }
                }
            }
            out.takeLast(LOG_LINES).joinToString("\n") + "\n"
        }.getOrElse { "(could not read the App log: ${it.message})\n" }

    private fun exitReasons(context: Context): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return "(Android 11+ only)\n"
        return runCatching {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val list = am.getHistoricalProcessExitReasons(context.packageName, 0, 12)
            if (list.isEmpty()) return@runCatching "(none recorded)\n"
            buildString {
                list.forEach { e ->
                    append("- ").append(Date(e.timestamp)).append(": ").append(reasonName(e.reason))
                    append(", process ").append(e.processName).append(", importance ").append(e.importance)
                    append(", pss ").append(e.pss / 1024).append(" MB")
                    e.description?.let { append(", \"").append(it).append('"') }
                    append('\n')
                    if (e.reason == ApplicationExitInfo.REASON_ANR || e.reason == ApplicationExitInfo.REASON_CRASH_NATIVE) {
                        runCatching {
                            e.traceInputStream?.use { s ->
                                val buf = ByteArrayOutputStream()
                                val chunk = ByteArray(8192)
                                while (buf.size() < 96_000) {
                                    val n = s.read(chunk)
                                    if (n < 0) break
                                    buf.write(chunk, 0, n)
                                }
                                // The main thread's stack is what an ANR is about; keep the top of the dump.
                                val text = buf.toString(Charsets.UTF_8.name())
                                val main = text.indexOf("\"main\"")
                                val shown = if (main >= 0) text.substring(main).take(12_000) else text.take(12_000)
                                append(shown.prependIndent("    ")).append('\n')
                            }
                        }
                    }
                }
            }
        }.getOrElse { "(could not read: ${it.message})\n" }
    }

    private fun reasonName(r: Int): String =
        when (r) {
            ApplicationExitInfo.REASON_ANR -> "ANR"
            ApplicationExitInfo.REASON_CRASH -> "CRASH (Java)"
            ApplicationExitInfo.REASON_CRASH_NATIVE -> "CRASH (native)"
            ApplicationExitInfo.REASON_EXIT_SELF -> "exit self"
            ApplicationExitInfo.REASON_LOW_MEMORY -> "low memory"
            ApplicationExitInfo.REASON_SIGNALED -> "signaled"
            ApplicationExitInfo.REASON_USER_REQUESTED -> "user requested (force stop / update)"
            ApplicationExitInfo.REASON_USER_STOPPED -> "user stopped"
            ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "excessive resource usage"
            ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "permission change"
            ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "dependency died"
            ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "initialization failure"
            ApplicationExitInfo.REASON_OTHER -> "other"
            else -> "reason $r"
        }

    /**
     * Every key of the settings DataStore (files/datastore/settings.preferences_pb), read straight
     * from its protobuf so nothing has to be listed by hand. Values are text; secrets are removed
     * later by [Redact.setting].
     */
    private fun readPreferences(context: Context): Map<String, String> =
        runCatching {
            val f = File(context.filesDir, "datastore/settings.preferences_pb")
            if (!f.exists()) return@runCatching emptyMap()
            PrefsProto.parse(f.readBytes())
        }.getOrDefault(emptyMap())
}

/** A minimal reader for DataStore's PreferenceMap protobuf. */
private object PrefsProto {
    private class Reader(
        val b: ByteArray,
        var p: Int,
        val end: Int,
    ) {
        fun more() = p < end

        fun varint(): Long {
            var shift = 0
            var r = 0L
            while (true) {
                val x = b[p++].toInt()
                r = r or ((x and 0x7f).toLong() shl shift)
                if (x and 0x80 == 0) return r
                shift += 7
            }
        }

        fun bytes(): Reader {
            val n = varint().toInt()
            val r = Reader(b, p, p + n)
            p += n
            return r
        }

        fun string(): String = bytes().let { String(b, it.p, it.end - it.p, Charsets.UTF_8) }

        fun skip(wire: Int) {
            when (wire) {
                0 -> varint()
                1 -> p += 8
                2 -> bytes()
                5 -> p += 4
                else -> p = end
            }
        }
    }

    fun parse(bytes: ByteArray): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        val r = Reader(bytes, 0, bytes.size)
        while (r.more()) {
            val tag = r.varint().toInt()
            if (tag ushr 3 == 1 && tag and 7 == 2) {
                val entry = r.bytes()
                var key = ""
                var value = ""
                while (entry.more()) {
                    val t = entry.varint().toInt()
                    when {
                        t ushr 3 == 1 && t and 7 == 2 -> key = entry.string()
                        t ushr 3 == 2 && t and 7 == 2 -> value = value(entry.bytes())
                        else -> entry.skip(t and 7)
                    }
                }
                out[key] = value
            } else {
                r.skip(tag and 7)
            }
        }
        return out
    }

    private fun value(r: Reader): String {
        while (r.more()) {
            val t = r.varint().toInt()
            val wire = t and 7
            when (t ushr 3) {
                1 -> return (r.varint() != 0L).toString()
                2 -> return java.lang.Float.intBitsToFloat(
                    (r.b[r.p].toInt() and 0xff) or ((r.b[r.p + 1].toInt() and 0xff) shl 8) or
                        ((r.b[r.p + 2].toInt() and 0xff) shl 16) or ((r.b[r.p + 3].toInt() and 0xff) shl 24),
                ).toString()
                3 -> return r.varint().toInt().toString()
                4 -> return r.varint().toString()
                5 -> return r.string()
                6 -> {
                    val set = r.bytes()
                    val items = ArrayList<String>()
                    while (set.more()) {
                        val st = set.varint().toInt()
                        if (st ushr 3 == 1 && st and 7 == 2) items.add(set.string()) else set.skip(st and 7)
                    }
                    return "set(${items.size})" + items.joinToString(prefix = "[", postfix = "]")
                }
                7 -> {
                    var bits = 0L
                    for (i in 0 until 8) bits = bits or ((r.b[r.p + i].toLong() and 0xff) shl (8 * i))
                    return java.lang.Double.longBitsToDouble(bits).toString()
                }
                8 -> return "<${r.bytes().let { it.end - it.p }} bytes>"
                else -> r.skip(wire)
            }
        }
        return ""
    }
}

/** Keeps secrets out of the report. Over-redacts on purpose. */
internal object Redact {
    private val secretWords =
        setOf(
            "cookie", "cookies", "token", "tokens", "spdc", "dc", "auth", "authorization", "secret", "password", "pass", "session",
            "account", "accounts", "email", "mail", "id", "ids", "sapisid", "visitor", "login", "pageid", "dsid", "key", "apikey",
            "refresh", "bearer", "jwt", "credential", "credentials", "user", "username", "uuid", "guid", "sid", "hsid", "ssid",
            "apisid", "psid", "lsid", "oauth", "code", "proxy", "webhook", "discord", "lastfm", "sentry", "dsn", "client", "data",
            "sync", "datasync", "channel", "handle", "name", "phone", "fcm", "push", "device",
        )

    private fun words(key: String): List<String> =
        key
            .replace(Regex("([a-z0-9])([A-Z])"), "$1_$2")
            .lowercase()
            .split(Regex("[^a-z0-9]+"))
            .filter { it.isNotEmpty() }

    private val looksSecret = Regex("""^[A-Za-z0-9_\-+/=.%:]{20,}$""")

    fun setting(
        key: String,
        value: String,
    ): String {
        val lower = key.lowercase()
        val byName = words(key).any { it in secretWords } || listOf("cookie", "token", "sp_dc", "spdc", "secret", "passw", "sapisid").any { it in lower }
        val byValue =
            value.length > 160 || (looksSecret.matches(value) && value.any { it.isDigit() } && value.any { it.isLetter() }) ||
                ('=' in value && ';' in value) || '@' in value || value.startsWith("eyJ")
        if (value.isEmpty() || value == "true" || value == "false") return value.ifEmpty { "(empty)" }
        return if (byName || byValue) "<redacted, ${value.length} chars>" else value
    }

    private val rules =
        listOf(
            Regex("""(?i)\b(sp_dc|sp_key|sapisid|__Secure-[\w-]+|SID|HSID|SSID|APISID|SAPISIDHASH|LOGIN_INFO|VISITOR_INFO1_LIVE|cookie|set-cookie|authorization|x-goog-[\w-]+|access_token|refresh_token|id_token|client_token|token|bearer|api_key|apikey|key|password|dataSyncId|visitorData)(\s*[=:]\s*)("?)[^\s;,&"']{6,}""") to "$1$2$3<redacted>",
            Regex("""eyJ[\w-]{8,}\.[\w-]{8,}\.[\w-]{8,}""") to "<jwt>",
            Regex("""[\w.+-]+@[\w-]+\.[\w.-]+""") to "<email>",
            Regex("""\b(?=[A-Za-z0-9_\-]*\d)(?=[A-Za-z0-9_\-]*[A-Za-z])[A-Za-z0-9_\-]{40,}\b""") to "<long-id>",
        )

    /** Scrubs secrets out of free text (log lines). */
    fun scrub(text: String): String = rules.fold(text) { acc, (re, rep) -> re.replace(acc, rep) }
}

/*
 * SimpMusic Fix - a personal build of SimpMusic (GPL-3.0).
 *
 * In-app updates from the fork's own GitHub Releases (MoHasan7/SimpMusic, tags fix-<run number>):
 * the app asks GitHub for the latest release, compares its run number with this build's
 * (versionCode - 100000), offers it in the app's update dialog, and on "Download" fetches the APK
 * inside the app and hands it to Android's package installer, which updates in place (same id,
 * same signing key), so sign-ins and history stay.
 */

package com.maxrave.simpmusic.fix.update

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.maxrave.logger.Logger
import com.maxrave.simpmusic.ui.theme.typo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

const val UPDATE_TAG = "Fix/Update"
const val FIX_REPO = "MoHasan7/SimpMusic"

data class FixRelease(
    val runNumber: Int,
    val tag: String,
    val name: String,
    val publishedAt: String?,
    val body: String,
    val apkName: String,
    val apkUrl: String,
    val apkSize: Long,
    val pageUrl: String,
    /** A delta patch from exactly the installed APK, when the release has one that fits. */
    val delta: FixDelta? = null,
    /** Why the full APK is downloaded (no patch fits this phone), in one line for the dialog. */
    val fullReason: String? = null,
    /** The dex-metadata (.dm, baseline profile) file attached to the release, if any. */
    val dmUrl: String? = null,
    val dmSha256: String? = null,
    /** Why the last update on this phone fell back from its patch to the full APK, if it did. */
    val lastPatchFailure: String? = null,
) {
    /** What the phone actually downloads. */
    val downloadSize: Long get() = delta?.patchSize ?: apkSize
}

data class FixDelta(
    /** The release the patch was made from (= the build installed on this phone). */
    val baseRun: Int,
    val patchUrl: String,
    val patchSize: Long,
    val patchSha256: String,
    val targetSha256: String,
    val targetSize: Long,
)

sealed interface FixDownloadState {
    data object Idle : FixDownloadState

    data class Downloading(
        val release: FixRelease,
        val bytes: Long,
        val total: Long,
    ) : FixDownloadState

    /** Handed to Android's installer; [stage] says what is happening, in a few words. */
    data class Installing(
        val release: FixRelease,
        val stage: String,
    ) : FixDownloadState

    data class Failed(
        val release: FixRelease,
        val message: String,
    ) : FixDownloadState
}

/**
 * The platform half: Android (APK + PackageInstaller) and, from desktop-v8, Windows (app folder
 * swapped by a helper after the app exits; DesktopFixUpdater). iOS has none and keeps the upstream check.
 */
interface FixUpdater {
    /** This build's run number: versionCode - 100000 on Android, the desktop-vN number on Windows. */
    val currentRun: Int

    /** How a build is named in the dialogs: "fix-34", "desktop-v8". */
    fun buildName(run: Int): String = "fix-$run"

    /** Line under the download progress bar. */
    val downloadNote: String
        get() = "Then it installs here; Android may ask you to confirm once. Your sign-ins and library stay."

    /** Line under the "Installing…" bar. */
    val installNote: String
        get() = "The app closes by itself when Android swaps in the new version. Your sign-ins and library stay."

    /** The fork's latest release, or null when it has no APK attached. */
    suspend fun latestRelease(): Result<FixRelease?>

    /**
     * Downloads the patch or APK (reporting bytes, total), then installs it: a PackageInstaller
     * session first (reporting [onStage]), the system installer screen as the fallback.
     */
    suspend fun downloadAndInstall(
        release: FixRelease,
        onProgress: (Long, Long) -> Unit,
        onStage: (String) -> Unit,
    ): Result<Unit>
}

object FixUpdate {
    var updater: FixUpdater? = null

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var job: Job? = null

    /** The release the update dialog is offering, if any. */
    private val _offered = MutableStateFlow<FixRelease?>(null)
    val offered: StateFlow<FixRelease?> = _offered

    /** Bumped on every offer, so the dialog opens again even for the same release. */
    private val _offerSeq = MutableStateFlow(0)
    val offerSeq: StateFlow<Int> = _offerSeq

    private val _state = MutableStateFlow<FixDownloadState>(FixDownloadState.Idle)
    val state: StateFlow<FixDownloadState> = _state

    /** A line the progress dialog shows under the bar (e.g. why the patch was dropped for the full app). */
    private val _note = MutableStateFlow<String?>(null)
    val note: StateFlow<String?> = _note

    fun setNote(line: String?) {
        _note.value = line
    }

    fun offer(release: FixRelease) {
        _offered.value = release
        _offerSeq.value = _offerSeq.value + 1
    }

    fun start(release: FixRelease) {
        val u = updater ?: return
        if (job?.isActive == true) return
        Logger.i(
            UPDATE_TAG,
            if (release.delta != null) {
                "download started: delta ${release.delta.patchUrl} (${release.delta.patchSize} bytes instead of ${release.apkSize})"
            } else {
                "download started: full ${release.apkName} (${release.apkSize} bytes) from ${release.apkUrl}"
            },
        )
        _note.value =
            if (release.delta != null) {
                "Patch from your ${u.buildName(release.delta.baseRun)}: ${formatMb(release.delta.patchSize)} instead of ${formatMb(release.apkSize)}"
            } else {
                release.fullReason
            }
        _state.value = FixDownloadState.Downloading(release, 0, release.downloadSize)
        job =
            scope.launch {
                var last = -1L
                val result =
                    u.downloadAndInstall(
                        release,
                        onProgress = { bytes, total ->
                            // About every 256 KB is plenty for a progress bar.
                            if (bytes < last || bytes - last >= 256 * 1024 || bytes == total) {
                                last = bytes
                                _state.value = FixDownloadState.Downloading(release, bytes, total)
                            }
                        },
                        onStage = { stage -> _state.value = FixDownloadState.Installing(release, stage) },
                    )
                result
                    .onSuccess {
                        Logger.i(UPDATE_TAG, "update to ${u.buildName(release.runNumber)} handed to the installer")
                        _state.value = FixDownloadState.Idle
                    }.onFailure {
                        if (it is kotlinx.coroutines.CancellationException) {
                            Logger.i(UPDATE_TAG, "download cancelled")
                            _state.value = FixDownloadState.Idle
                        } else {
                            Logger.e(UPDATE_TAG, "download/install failed: ${it::class.simpleName}: ${it.message}")
                            _state.value = FixDownloadState.Failed(release, it.message ?: it::class.simpleName ?: "Unknown error")
                        }
                    }
            }
    }

    fun cancel() {
        job?.cancel()
        job = null
        _state.value = FixDownloadState.Idle
    }

    fun dismissError() {
        _state.value = FixDownloadState.Idle
    }
}

fun formatMb(bytes: Long): String {
    val tenths = (bytes / 1024.0 / 1024.0 * 10).roundToInt()
    return "${tenths / 10}.${tenths % 10} MB"
}

/** Shows download progress, or what went wrong, while an update is being fetched. */
@Composable
fun FixUpdateProgressDialog() {
    val state by FixUpdate.state.collectAsStateWithLifecycle()
    when (val s = state) {
        is FixDownloadState.Downloading -> {
            AlertDialog(
                properties = DialogProperties(dismissOnBackPress = false, dismissOnClickOutside = false),
                onDismissRequest = {},
                confirmButton = {},
                dismissButton = {
                    TextButton(onClick = { FixUpdate.cancel() }) {
                        Text("Cancel", style = typo().bodySmall)
                    }
                },
                title = { Text("Downloading ${s.release.name}", style = typo().labelSmall) },
                text = {
                    Column {
                        if (s.total > 0) {
                            LinearProgressIndicator(
                                progress = { (s.bytes.toFloat() / s.total).coerceIn(0f, 1f) },
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Text(
                                "${formatMb(s.bytes)} of ${formatMb(s.total)} · ${(s.bytes * 100 / s.total)}%",
                                style = typo().bodySmall,
                                modifier = Modifier.padding(top = 8.dp),
                            )
                        } else {
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                            Text(formatMb(s.bytes), style = typo().bodySmall, modifier = Modifier.padding(top = 8.dp))
                        }
                        val note by FixUpdate.note.collectAsStateWithLifecycle()
                        note?.let { Text(it, style = typo().bodySmall, modifier = Modifier.padding(top = 8.dp)) }
                        Text(
                            FixUpdate.updater?.downloadNote ?: "",
                            style = typo().bodySmall,
                            modifier = Modifier.padding(top = 8.dp),
                        )
                    }
                },
            )
        }

        is FixDownloadState.Installing -> {
            AlertDialog(
                properties = DialogProperties(dismissOnBackPress = false, dismissOnClickOutside = false),
                onDismissRequest = {},
                confirmButton = {},
                dismissButton = {
                    TextButton(onClick = { FixUpdate.cancel() }) {
                        Text("Hide", style = typo().bodySmall)
                    }
                },
                title = { Text("Installing ${s.release.name}…", style = typo().labelSmall) },
                text = {
                    Column {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        Text(s.stage, style = typo().bodySmall, modifier = Modifier.padding(top = 8.dp))
                        Text(
                            FixUpdate.updater?.installNote ?: "",
                            style = typo().bodySmall,
                            modifier = Modifier.padding(top = 8.dp),
                        )
                    }
                },
            )
        }

        is FixDownloadState.Failed -> {
            AlertDialog(
                onDismissRequest = { FixUpdate.dismissError() },
                confirmButton = {
                    TextButton(onClick = { FixUpdate.start(s.release) }) {
                        Text("Try again", style = typo().bodySmall)
                    }
                },
                dismissButton = {
                    TextButton(onClick = { FixUpdate.dismissError() }) {
                        Text("Close", style = typo().bodySmall)
                    }
                },
                title = { Text("Update didn't download", style = typo().labelSmall) },
                text = { Text(s.message, style = typo().bodySmall) },
            )
        }

        FixDownloadState.Idle -> {}
    }
}

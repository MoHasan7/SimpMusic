/*
 * SimpMusic Fix - a personal build of SimpMusic (GPL-3.0).
 */

package com.maxrave.simpmusic.fix.update

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.maxrave.logger.Logger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.net.HttpURLConnection
import java.net.URL
import kotlin.coroutines.coroutineContext

/**
 * Reads https://api.github.com/repos/MoHasan7/SimpMusic/releases/latest, downloads the arm64 APK
 * into the app's cache and opens Android's package installer on it through the app's FileProvider.
 */
class AndroidFixUpdater(
    context: Context,
    versionCode: Long,
) : FixUpdater {
    private val context = context.applicationContext

    override val currentRun: Int = (versionCode - 100_000L).toInt()

    private companion object {
        val SUPPORTED_FORMATS = setOf("SMFXDLT1", "SMFXDLT2")
        const val STATUS_TIMEOUT_MS = 10 * 60_000L
    }

    override suspend fun latestRelease(): Result<FixRelease?> =
        withContext(Dispatchers.IO) {
            runCatching {
                val conn = open("https://api.github.com/repos/$FIX_REPO/releases/latest")
                conn.setRequestProperty("Accept", "application/vnd.github+json")
                try {
                    val code = conn.responseCode
                    if (code == 404) {
                        Logger.w(UPDATE_TAG, "GitHub has no release on $FIX_REPO yet")
                        return@runCatching null
                    }
                    if (code != 200) error("GitHub answered $code")
                    val json = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
                    val tag = json.optString("tag_name")
                    val run =
                        tag.removePrefix("fix-").toIntOrNull()
                            ?: error("the latest release's tag \"$tag\" is not fix-<number>")
                    val assets = json.optJSONArray("assets")
                    var apk: JSONObject? = null
                    var manifest: JSONObject? = null
                    val byName = HashMap<String, JSONObject>()
                    if (assets != null) {
                        for (i in 0 until assets.length()) {
                            val a = assets.getJSONObject(i)
                            val name = a.optString("name")
                            byName[name] = a
                            if (name.endsWith(".apk") && (apk == null || name.contains("arm64"))) apk = a
                            if (name.endsWith("-delta.json")) manifest = a
                        }
                    }
                    if (apk == null) {
                        Logger.w(UPDATE_TAG, "release $tag has no APK attached")
                        return@runCatching null
                    }
                    val pick = if (run > currentRun) manifest?.let { findDelta(it, byName) } else null
                    FixRelease(
                        runNumber = run,
                        tag = tag,
                        name = json.optString("name").ifBlank { "SimpMusic Fix $run" },
                        publishedAt = json.optString("published_at").ifBlank { null },
                        body = json.optString("body"),
                        apkName = apk.optString("name"),
                        apkUrl = apk.getString("browser_download_url"),
                        apkSize = apk.optLong("size", -1L),
                        pageUrl = json.optString("html_url"),
                        delta = pick?.delta,
                        fullReason = if (pick == null) "Full download: this release has no patch" else pick.fullReason,
                        dmUrl = pick?.dmName?.let { byName[it]?.optString("browser_download_url") },
                        dmSha256 = pick?.dmSha256,
                        // Shown once, in the next update dialog after the fallback.
                        lastPatchFailure =
                            if (run > currentRun) {
                                runCatching { failureFile.takeIf { it.exists() }?.readText()?.trim()?.ifBlank { null }.also { failureFile.delete() } }.getOrNull()
                            } else {
                                null
                            },
                    )
                } finally {
                    conn.disconnect()
                }
            }
        }

    /** sha256 of the installed APK, computed once per install (keyed by path, size and mtime). */
    private var installedSha: Pair<String, String>? = null

    private fun installedSha256(): String {
        val f = File(context.applicationInfo.sourceDir)
        val key = "${f.path}:${f.length()}:${f.lastModified()}"
        installedSha?.let { if (it.first == key) return it.second }
        val t = SystemClock.elapsedRealtime()
        val sha = sha256(f)
        Logger.i(UPDATE_TAG, "installed APK sha256 ${sha.take(16)}… (${f.length()} bytes, ${SystemClock.elapsedRealtime() - t} ms)")
        installedSha = key to sha
        return sha
    }

    private class DeltaPick(
        val delta: FixDelta?,
        val fullReason: String?,
        val dmName: String?,
        val dmSha256: String?,
    )

    /**
     * The patch made from exactly the APK installed on this phone. Manifests from fix-25 on list
     * patches from several earlier releases ("patches"); older ones describe a single patch.
     */
    private fun findDelta(
        manifestAsset: JSONObject,
        assets: Map<String, JSONObject>,
    ): DeltaPick =
        runCatching {
            val conn = open(manifestAsset.getString("browser_download_url"))
            val m =
                try {
                    if (conn.responseCode != 200) error("manifest answered ${conn.responseCode}")
                    JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
                } finally {
                    conn.disconnect()
                }
            val dmName = m.optJSONObject("dm")?.optString("name")?.takeIf { it.isNotBlank() }
            val dmSha = m.optJSONObject("dm")?.optString("sha256")?.takeIf { it.isNotBlank() }
            val list = m.optJSONArray("patches")
            val candidates = ArrayList<JSONObject>()
            if (list != null) {
                for (i in 0 until list.length()) candidates += list.getJSONObject(i)
            } else if (m.has("base_sha256")) {
                candidates += m
            }
            val usable = candidates.filter { it.optString("format") in SUPPORTED_FORMATS }
            if (usable.isEmpty()) {
                return@runCatching DeltaPick(null, "Full download: this release has no patch this app can use", dmName, dmSha)
            }
            val bases = usable.map { it.optInt("base_run", -1) }.filter { it > 0 }.sorted()
            Logger.i(UPDATE_TAG, "delta: patches from ${bases.joinToString { "fix-$it" }}; this phone has fix-$currentRun")
            val sha = installedSha256()
            val hit = usable.firstOrNull { sha.equals(it.optString("base_sha256"), ignoreCase = true) }
            if (hit == null) {
                val mine = usable.firstOrNull { it.optInt("base_run", -1) == currentRun }
                val installedSize = File(context.applicationInfo.sourceDir).length()
                val reason =
                    when {
                        bases.isNotEmpty() && currentRun < bases.first() ->
                            "Full download: your build fix-$currentRun is older than the patch bases (fix-${bases.first()}–fix-${bases.last()})"
                        mine != null ->
                            "Full download: your installed fix-$currentRun isn't the published one, so no patch fits " +
                                "(installed sha256 ${sha.take(8)}…, $installedSize bytes; published ${mine.optString("base_sha256").take(8)}…, ${mine.optLong("base_size")} bytes)"
                        else -> "Full download: there is no patch from your build fix-$currentRun"
                    }
                Logger.i(UPDATE_TAG, "delta: none fits (installed sha256 ${sha.take(16)}…): $reason")
                return@runCatching DeltaPick(null, reason, dmName, dmSha)
            }
            val patchAsset = assets[hit.optString("patch")] ?: error("patch ${hit.optString("patch")} is not attached")
            val delta =
                FixDelta(
                    baseRun = hit.optInt("base_run", currentRun),
                    patchUrl = patchAsset.getString("browser_download_url"),
                    patchSize = patchAsset.optLong("size", hit.optLong("patch_size")),
                    patchSha256 = hit.getString("patch_sha256"),
                    targetSha256 = hit.optString("target_sha256").ifBlank { m.getString("target_sha256") },
                    targetSize = hit.optLong("target_size", m.optLong("target_size", -1L)),
                )
            Logger.i(UPDATE_TAG, "delta: usable, ${hit.optString("patch")} (${hit.optString("format")}), ${delta.patchSize} bytes instead of the full APK (installed sha256 ${sha.take(16)}…)")
            DeltaPick(delta, null, dmName, dmSha)
        }.getOrElse {
            Logger.w(UPDATE_TAG, "delta: could not read the patch list (${it::class.simpleName}: ${it.message}), full APK instead")
            DeltaPick(null, "Full download: the patch list couldn't be read (${it::class.simpleName}: ${it.message})", null, null)
        }

    override suspend fun downloadAndInstall(
        release: FixRelease,
        onProgress: (Long, Long) -> Unit,
        onStage: (String) -> Unit,
    ): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                val t0 = SystemClock.elapsedRealtime()
                val dir = File(context.cacheDir, "fix-update").apply { mkdirs() }
                val target = File(dir, release.apkName.ifBlank { "SimpMusic-Fix-${release.runNumber}.apk" })
                var apk: File? = null
                val delta = release.delta
                if (delta != null) {
                    apk =
                        runCatching { fromDelta(delta, dir, target, onProgress, onStage) }
                            .onFailure {
                                if (it is kotlinx.coroutines.CancellationException) throw it
                                // Never silent: the dialog says it, and the next update dialog and the
                                // diagnostics report say why (fix-25 -> 26 fell back with no trace).
                                val why = "${it::class.simpleName}: ${it.message}"
                                Logger.w(UPDATE_TAG, "delta failed ($why), downloading the full APK instead")
                                val line = "the patch from fix-${delta.baseRun} failed ($why), so the full app (${formatMb(release.apkSize)}) was downloaded"
                                runCatching { failureFile.writeText(line + "\n") }
                                FixUpdate.setNote("The patch couldn't be applied ($why); downloading the full app (${formatMb(release.apkSize)}) instead")
                            }.getOrNull()
                }
                if (apk == null) {
                    // Older downloads are of no use any more.
                    dir.listFiles()?.forEach { if (it.name != target.name && it.name != target.name + ".part") it.delete() }
                    if (!(target.exists() && release.apkSize > 0 && target.length() == release.apkSize)) {
                        val td = SystemClock.elapsedRealtime()
                        download(release.apkUrl, target, release.apkSize, onProgress)
                        Logger.i(UPDATE_TAG, "downloaded ${target.name}: ${target.length()} bytes in ${SystemClock.elapsedRealtime() - td} ms")
                    } else {
                        Logger.i(UPDATE_TAG, "${target.name} was already downloaded")
                        onProgress(target.length(), target.length())
                    }
                    apk = target
                }
                Logger.i(UPDATE_TAG, "APK ready after ${SystemClock.elapsedRealtime() - t0} ms")
                onStage("Preparing the install…")
                val dm = dexMetadata(release, apk, dir)
                install(release, apk, dm, onStage)
            }
        }

    /** Downloads the patch, replays it over the installed base.apk and checks the result's sha256. */
    private suspend fun fromDelta(
        delta: FixDelta,
        dir: File,
        target: File,
        onProgress: (Long, Long) -> Unit,
        onStage: (String) -> Unit,
    ): File {
        val patch = File(dir, target.name + ".patch")
        dir.listFiles()?.forEach { if (it.name != target.name && it.name != patch.name) it.delete() }
        if (!(patch.exists() && patch.length() == delta.patchSize)) {
            val td = SystemClock.elapsedRealtime()
            download(delta.patchUrl, patch, delta.patchSize, onProgress)
            Logger.i(UPDATE_TAG, "downloaded the patch from fix-${delta.baseRun}: ${patch.length()} bytes in ${SystemClock.elapsedRealtime() - td} ms")
        }
        val patchSha = sha256(patch)
        if (!patchSha.equals(delta.patchSha256, ignoreCase = true)) {
            patch.delete()
            error("patch sha256 mismatch")
        }
        onStage("Applying the update to your installed app…")
        val base = File(context.applicationInfo.sourceDir)
        val out = File(dir, target.name + ".rebuilt")
        val ta = SystemClock.elapsedRealtime()
        val ctx = coroutineContext
        val stats = FixDeltaApplier.apply(base, patch, out) { ctx.ensureActive() }
        val sha = sha256(out)
        if (!sha.equals(delta.targetSha256, ignoreCase = true)) {
            out.delete()
            error("rebuilt APK sha256 mismatch")
        }
        target.delete()
        if (!out.renameTo(target)) error("could not save the rebuilt APK")
        patch.delete()
        runCatching { failureFile.delete() }
        Logger.i(
            UPDATE_TAG,
            "delta applied in ${SystemClock.elapsedRealtime() - ta} ms: rebuilt ${target.name} (${target.length()} bytes), sha256 verified; $stats",
        )
        return target
    }

    /**
     * The dex metadata file (.dm) for the new APK: a zip of the APK's own baseline profile
     * (assets/dexopt/baseline.prof + baseline.profm as primary.prof / primary.profm). Installed
     * next to the APK in the same session, it lets ART compile the app's hot code from that profile
     * at install time. The release's copy (made by CI) when it downloads and matches, otherwise
     * made here from the APK; null when the APK carries no profile.
     */
    private suspend fun dexMetadata(
        release: FixRelease,
        apk: File,
        dir: File,
    ): File? {
        val dm = File(dir, apk.name.removeSuffix(".apk") + ".dm")
        dm.delete()
        val url = release.dmUrl
        if (url != null) {
            runCatching {
                download(url, dm, -1L) { _, _ -> }
                if (release.dmSha256 != null && !sha256(dm).equals(release.dmSha256, ignoreCase = true)) error("sha256 mismatch")
                Logger.i(UPDATE_TAG, "dex metadata: downloaded ${dm.name} (${dm.length()} bytes)")
                return dm
            }.onFailure { Logger.w(UPDATE_TAG, "dex metadata: release copy unusable (${it.message}), making it from the APK") }
            dm.delete()
        }
        return runCatching {
            java.util.zip.ZipFile(apk).use { zip ->
                val prof = zip.getEntry("assets/dexopt/baseline.prof") ?: return@runCatching null
                val profm = zip.getEntry("assets/dexopt/baseline.profm")
                java.util.zip.ZipOutputStream(dm.outputStream()).use { out ->
                    fun put(
                        name: String,
                        e: java.util.zip.ZipEntry,
                    ) {
                        out.putNextEntry(java.util.zip.ZipEntry(name))
                        zip.getInputStream(e).use { it.copyTo(out) }
                        out.closeEntry()
                    }
                    put("primary.prof", prof)
                    if (profm != null) put("primary.profm", profm)
                }
            }
            Logger.i(UPDATE_TAG, "dex metadata: made ${dm.name} from the APK's baseline profile (${dm.length()} bytes)")
            dm
        }.getOrElse {
            Logger.w(UPDATE_TAG, "dex metadata: none (${it.message})")
            dm.delete()
            null
        }
    }

    private sealed interface SessionResult {
        data object Done : SessionResult

        data object Aborted : SessionResult

        data class Failed(
            val status: Int,
            val message: String,
        ) : SessionResult
    }

    /**
     * Installs [apk] (plus [dm]): a PackageInstaller session first, again without the .dm if the
     * session refused it, and the system installer screen (ACTION_VIEW) only if sessions fail.
     */
    private suspend fun install(
        release: FixRelease,
        apk: File,
        dm: File?,
        onStage: (String) -> Unit,
    ) {
        notePending(release.runNumber, "session")
        val attempts = if (dm != null) listOf(dm, null) else listOf(null)
        for (d in attempts) {
            val r =
                runCatching { installWithSession(apk, d, onStage) }
                    .getOrElse {
                        if (it is kotlinx.coroutines.CancellationException) throw it
                        SessionResult.Failed(-1, "${it::class.simpleName}: ${it.message}")
                    }
            when (r) {
                SessionResult.Done -> return
                SessionResult.Aborted -> {
                    clearPending()
                    error("Install cancelled")
                }
                is SessionResult.Failed -> {
                    Logger.w(UPDATE_TAG, "session install failed${if (d != null) " (with dex metadata)" else ""}: status ${r.status}, ${r.message}")
                    // A broken APK or a different signature fails the same way everywhere.
                    if (r.status == PackageInstaller.STATUS_FAILURE_CONFLICT || r.status == PackageInstaller.STATUS_FAILURE_INCOMPATIBLE) {
                        clearPending()
                        error(r.message)
                    }
                }
            }
        }
        notePending(release.runNumber, "system installer")
        installWithIntent(apk)
    }

    private suspend fun installWithSession(
        apk: File,
        dm: File?,
        onStage: (String) -> Unit,
    ): SessionResult {
        val t0 = SystemClock.elapsedRealtime()
        val pi = context.packageManager.packageInstaller
        val params =
            PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
                setAppPackageName(context.packageName)
                setSize(apk.length() + (dm?.length() ?: 0L))
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) setInstallReason(PackageManager.INSTALL_REASON_USER)
                // An app updating itself may skip the confirm screen (Android 12+, with
                // UPDATE_PACKAGES_WITHOUT_USER_ACTION on 13+); Android still asks when it wants to.
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
                // Not LOCAL_FILE / DOWNLOADED_FILE: those mark the app for Android 13's "restricted
                // settings", which would get in the way of the island's accessibility service.
                if (Build.VERSION.SDK_INT >= 33) setPackageSource(PackageInstaller.PACKAGE_SOURCE_OTHER)
            }
        val id = pi.createSession(params)
        val session = pi.openSession(id)
        var committed = false
        Logger.i(UPDATE_TAG, "session #$id: created (dex metadata ${if (dm != null) "${dm.length()} bytes" else "none"})")
        try {
            onStage("Handing the update to Android…")
            write(session, "base.apk", apk)
            if (dm != null) write(session, "base.dm", dm)
            Logger.i(UPDATE_TAG, "session #$id: written in ${SystemClock.elapsedRealtime() - t0} ms")
            val action = "${context.packageName}.FIX_INSTALL_STATUS.$id"
            val statuses = Channel<Intent>(Channel.UNLIMITED)
            val receiver =
                object : BroadcastReceiver() {
                    override fun onReceive(
                        c: Context,
                        intent: Intent,
                    ) {
                        statuses.trySend(intent)
                    }
                }
            ContextCompat.registerReceiver(context, receiver, IntentFilter(action), ContextCompat.RECEIVER_NOT_EXPORTED)
            try {
                val flags =
                    PendingIntent.FLAG_UPDATE_CURRENT or
                        (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0)
                val pending = PendingIntent.getBroadcast(context, id, Intent(action).setPackage(context.packageName), flags)
                onStage("Installing… (Android is checking and optimising the app)")
                val tc = SystemClock.elapsedRealtime()
                notePendingCommit()
                session.commit(pending.intentSender)
                committed = true
                Logger.i(UPDATE_TAG, "session #$id: committed after ${tc - t0} ms; waiting for Android")
                while (true) {
                    val intent =
                        withTimeoutOrNull(STATUS_TIMEOUT_MS) { statuses.receive() }
                            ?: return SessionResult.Failed(-2, "no answer from Android in ${STATUS_TIMEOUT_MS / 60_000} minutes")
                    val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
                    val msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE).orEmpty()
                    val since = SystemClock.elapsedRealtime() - tc
                    when (status) {
                        PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                            Logger.i(UPDATE_TAG, "session #$id: Android asks the user to confirm (${since} ms after commit)")
                            onStage("Confirm the update on Android's screen…")
                            @Suppress("DEPRECATION")
                            val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                            if (confirm == null) return SessionResult.Failed(status, "no confirm screen to show")
                            context.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        }
                        PackageInstaller.STATUS_SUCCESS -> {
                            Logger.i(UPDATE_TAG, "session #$id: installed ${since} ms after commit")
                            return SessionResult.Done
                        }
                        PackageInstaller.STATUS_FAILURE_ABORTED -> {
                            Logger.i(UPDATE_TAG, "session #$id: cancelled on the confirm screen (${since} ms) $msg")
                            return SessionResult.Aborted
                        }
                        else -> return SessionResult.Failed(status, msg.ifBlank { "status $status" })
                    }
                }
            } finally {
                runCatching { context.unregisterReceiver(receiver) }
            }
        } finally {
            if (!committed) runCatching { session.abandon() }
            runCatching { session.close() }
        }
    }

    private fun write(
        session: PackageInstaller.Session,
        name: String,
        file: File,
    ) {
        session.openWrite(name, 0, file.length()).use { out ->
            file.inputStream().use { it.copyTo(out, 256 * 1024) }
            session.fsync(out)
        }
    }

    /** The fallback: Android's installer screen on the APK, through the app's FileProvider. */
    private fun installWithIntent(apk: File) {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.FileProvider", apk)
        val allowed =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.packageManager.canRequestPackageInstalls() else true
        // When "Install unknown apps" is not yet allowed for this app, Android's installer itself
        // shows the switch and carries on once it is turned on.
        Logger.i(UPDATE_TAG, "opening the system installer (fallback; install unknown apps allowed=$allowed)")
        val intent =
            Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        context.startActivity(intent)
    }

    // An update to this very app ends this process, so its outcome is logged at the next start.
    private val pendingFile get() = File(context.filesDir, "fix-update-pending.txt")

    /** Why the last update fell back from its patch to the full APK (shown in the next update dialog). */
    private val failureFile get() = File(context.filesDir, "fix-update-patch-failure.txt")

    private fun notePending(
        target: Int,
        how: String,
    ) {
        runCatching { pendingFile.writeText("$target\n${System.currentTimeMillis()}\n$how\n0\n") }
    }

    private fun notePendingCommit() {
        runCatching {
            val l = pendingFile.readLines().toMutableList()
            while (l.size < 4) l += "0"
            l[3] = System.currentTimeMillis().toString()
            pendingFile.writeText(l.joinToString("\n") + "\n")
        }
    }

    private fun clearPending() {
        runCatching { pendingFile.delete() }
    }

    init {
        runCatching {
            val f = pendingFile
            if (f.exists()) {
                val l = f.readLines()
                val target = l.getOrNull(0)?.toIntOrNull() ?: -1
                val started = l.getOrNull(1)?.toLongOrNull() ?: 0L
                val committedAt = l.getOrNull(3)?.toLongOrNull() ?: 0L
                val updated = runCatching { context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime }.getOrDefault(0L)
                if (currentRun >= target) {
                    Logger.i(
                        UPDATE_TAG,
                        "update to fix-$target finished via ${l.getOrNull(2) ?: "?"}: Android swapped the app in " +
                            (if (committedAt > 0 && updated > committedAt) "${(updated - committedAt) / 1000.0} s after commit, " else "") +
                            "first start ${(System.currentTimeMillis() - started) / 1000.0} s after the install began",
                    )
                } else {
                    Logger.w(UPDATE_TAG, "update to fix-$target did not complete (still fix-$currentRun)")
                }
                f.delete()
            }
        }
    }

    private suspend fun download(
        url: String,
        file: File,
        expected: Long,
        onProgress: (Long, Long) -> Unit,
    ) {
        val part = File(file.path + ".part")
        part.delete()
        val conn = open(url)
        conn.setRequestProperty("Accept", "application/octet-stream")
        try {
            val code = conn.responseCode
            if (code != 200) error("download answered $code")
            val total = conn.contentLengthLong.takeIf { it > 0 } ?: expected
            var bytes = 0L
            conn.inputStream.use { input ->
                part.outputStream().use { output ->
                    val buf = ByteArray(128 * 1024)
                    while (true) {
                        coroutineContext.ensureActive()
                        val n = input.read(buf)
                        if (n < 0) break
                        output.write(buf, 0, n)
                        bytes += n
                        onProgress(bytes, total)
                    }
                }
            }
            if (total > 0 && bytes != total) error("download stopped at ${formatMb(bytes)} of ${formatMb(total)}")
        } finally {
            conn.disconnect()
        }
        file.delete()
        if (!part.renameTo(file)) error("could not save the download")
    }

    private fun sha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(256 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun open(url: String): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 20_000
            readTimeout = 30_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "SimpMusic-Fix/$currentRun")
        }
}

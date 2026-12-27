/*
 * SimpMusic Fix - a personal build of SimpMusic (GPL-3.0).
 */

package com.maxrave.simpmusic.fix.update

import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.content.FileProvider
import com.maxrave.logger.Logger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.File
import java.io.RandomAccessFile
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
                        delta = manifest?.let { findDelta(it, byName) },
                    )
                } finally {
                    conn.disconnect()
                }
            }
        }

    /** The release's delta, when it was made from exactly the APK installed on this phone. */
    private fun findDelta(
        manifestAsset: JSONObject,
        assets: Map<String, JSONObject>,
    ): FixDelta? =
        runCatching {
            val conn = open(manifestAsset.getString("browser_download_url"))
            val m =
                try {
                    if (conn.responseCode != 200) error("manifest answered ${conn.responseCode}")
                    JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
                } finally {
                    conn.disconnect()
                }
            val baseRun = m.optInt("base_run", -1)
            if (m.optString("format") != "SMFXDLT1") {
                Logger.w(UPDATE_TAG, "delta: unknown format ${m.optString("format")}, full APK instead")
                return@runCatching null
            }
            if (baseRun != currentRun) {
                Logger.i(UPDATE_TAG, "delta: made from fix-$baseRun, this phone has fix-$currentRun, full APK instead")
                return@runCatching null
            }
            val installed = File(context.applicationInfo.sourceDir)
            val baseSize = m.optLong("base_size", -1L)
            if (installed.length() != baseSize) {
                Logger.i(UPDATE_TAG, "delta: installed APK is ${installed.length()} bytes, delta expects $baseSize, full APK instead")
                return@runCatching null
            }
            val sha = sha256(installed)
            if (!sha.equals(m.optString("base_sha256"), ignoreCase = true)) {
                Logger.i(UPDATE_TAG, "delta: installed APK sha256 $sha does not match the delta's base, full APK instead")
                return@runCatching null
            }
            val patchAsset = assets[m.optString("patch")] ?: error("patch ${m.optString("patch")} is not attached")
            FixDelta(
                patchUrl = patchAsset.getString("browser_download_url"),
                patchSize = patchAsset.optLong("size", m.optLong("patch_size")),
                patchSha256 = m.getString("patch_sha256"),
                targetSha256 = m.getString("target_sha256"),
                targetSize = m.optLong("target_size", -1L),
            ).also { Logger.i(UPDATE_TAG, "delta: usable, ${it.patchSize} bytes instead of the full APK") }
        }.getOrElse {
            Logger.w(UPDATE_TAG, "delta: could not read it (${it.message}), full APK instead")
            null
        }

    override suspend fun downloadAndInstall(
        release: FixRelease,
        onProgress: (Long, Long) -> Unit,
    ): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                val dir = File(context.cacheDir, "fix-update").apply { mkdirs() }
                val target = File(dir, release.apkName.ifBlank { "SimpMusic-Fix-${release.runNumber}.apk" })
                val delta = release.delta
                if (delta != null) {
                    val rebuilt =
                        runCatching { fromDelta(delta, dir, target, onProgress) }
                            .onFailure {
                                if (it is kotlinx.coroutines.CancellationException) throw it
                                Logger.w(UPDATE_TAG, "delta failed (${it.message}), downloading the full APK instead")
                            }.getOrNull()
                    if (rebuilt != null) {
                        install(rebuilt)
                        return@runCatching
                    }
                }
                // Older downloads are of no use any more.
                dir.listFiles()?.forEach { if (it.name != target.name && it.name != target.name + ".part") it.delete() }
                if (!(target.exists() && release.apkSize > 0 && target.length() == release.apkSize)) {
                    download(release.apkUrl, target, release.apkSize, onProgress)
                } else {
                    Logger.i(UPDATE_TAG, "${target.name} was already downloaded")
                    onProgress(target.length(), target.length())
                }
                Logger.i(UPDATE_TAG, "downloaded ${target.name}: ${target.length()} bytes")
                install(target)
            }
        }

    /** Downloads the patch, replays it over the installed base.apk and checks the result's sha256. */
    private suspend fun fromDelta(
        delta: FixDelta,
        dir: File,
        target: File,
        onProgress: (Long, Long) -> Unit,
    ): File {
        val patch = File(dir, target.name + ".patch")
        dir.listFiles()?.forEach { if (it.name != target.name && it.name != patch.name) it.delete() }
        if (!(patch.exists() && patch.length() == delta.patchSize)) {
            download(delta.patchUrl, patch, delta.patchSize, onProgress)
        }
        val patchSha = sha256(patch)
        if (!patchSha.equals(delta.patchSha256, ignoreCase = true)) {
            patch.delete()
            error("patch sha256 mismatch")
        }
        val base = File(context.applicationInfo.sourceDir)
        val out = File(dir, target.name + ".rebuilt")
        RandomAccessFile(base, "r").use { old ->
            DataInputStream(BufferedInputStream(patch.inputStream(), 256 * 1024)).use { input ->
                BufferedOutputStream(out.outputStream(), 256 * 1024).use { output ->
                    val magic = ByteArray(8)
                    input.readFully(magic)
                    if (String(magic, Charsets.US_ASCII) != "SMFXDLT1") error("not a SimpMusic Fix delta")
                    val buf = ByteArray(256 * 1024)
                    loop@ while (true) {
                        coroutineContext.ensureActive()
                        when (val op = input.readUnsignedByte()) {
                            0 -> break@loop
                            1 -> {
                                old.seek(input.readLong())
                                var left = input.readLong()
                                while (left > 0) {
                                    val n = old.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                                    if (n < 0) error("base APK ended early")
                                    output.write(buf, 0, n)
                                    left -= n
                                }
                            }
                            2 -> {
                                var left = input.readLong()
                                while (left > 0) {
                                    val n = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                                    if (n < 0) error("patch ended early")
                                    output.write(buf, 0, n)
                                    left -= n
                                }
                            }
                            else -> error("bad op $op")
                        }
                    }
                }
            }
        }
        val sha = sha256(out)
        if (!sha.equals(delta.targetSha256, ignoreCase = true)) {
            out.delete()
            error("rebuilt APK sha256 mismatch")
        }
        target.delete()
        if (!out.renameTo(target)) error("could not save the rebuilt APK")
        patch.delete()
        Logger.i(UPDATE_TAG, "delta applied: rebuilt ${target.name} (${target.length()} bytes), sha256 verified")
        return target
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

    private fun install(apk: File) {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.FileProvider", apk)
        val allowed =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.packageManager.canRequestPackageInstalls() else true
        // When "Install unknown apps" is not yet allowed for this app, Android's installer itself
        // shows the switch and carries on once it is turned on.
        Logger.i(UPDATE_TAG, "opening the system installer (install unknown apps allowed=$allowed)")
        val intent =
            Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        context.startActivity(intent)
    }

    private fun open(url: String): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 20_000
            readTimeout = 30_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "SimpMusic-Fix/$currentRun")
        }
}

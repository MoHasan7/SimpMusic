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
import java.io.File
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
                    if (assets != null) {
                        for (i in 0 until assets.length()) {
                            val a = assets.getJSONObject(i)
                            val name = a.optString("name")
                            if (name.endsWith(".apk") && (apk == null || name.contains("arm64"))) apk = a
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
                    )
                } finally {
                    conn.disconnect()
                }
            }
        }

    override suspend fun downloadAndInstall(
        release: FixRelease,
        onProgress: (Long, Long) -> Unit,
    ): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                val dir = File(context.cacheDir, "fix-update").apply { mkdirs() }
                val target = File(dir, release.apkName.ifBlank { "SimpMusic-Fix-${release.runNumber}.apk" })
                // Older downloads are of no use any more.
                dir.listFiles()?.forEach { if (it.name != target.name && it.name != target.name + ".part") it.delete() }
                if (!(target.exists() && release.apkSize > 0 && target.length() == release.apkSize)) {
                    val part = File(dir, target.name + ".part")
                    part.delete()
                    val conn = open(release.apkUrl)
                    conn.setRequestProperty("Accept", "application/octet-stream")
                    try {
                        val code = conn.responseCode
                        if (code != 200) error("download answered $code")
                        val total = conn.contentLengthLong.takeIf { it > 0 } ?: release.apkSize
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
                    if (!part.renameTo(target)) error("could not save the download")
                } else {
                    Logger.i(UPDATE_TAG, "${target.name} was already downloaded")
                    onProgress(target.length(), target.length())
                }
                Logger.i(UPDATE_TAG, "downloaded ${target.name}: ${target.length()} bytes")
                install(target)
            }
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

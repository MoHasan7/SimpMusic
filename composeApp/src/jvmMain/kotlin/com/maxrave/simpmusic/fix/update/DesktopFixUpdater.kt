/*
 * SimpMusic Fix - a personal build of SimpMusic (GPL-3.0).
 *
 * In-app updates for the Windows app (from desktop-v8), like Android's: the app looks for the newest
 * desktop-v<N> release of MoHasan7/SimpMusic (by tag prefix: desktop releases are never "Latest",
 * which stays the Android fix-* release), checks its Ed25519-signed manifest, and downloads the small
 * delta made from exactly this build when there is one (else the full portable zip). New files are
 * built and SHA-256-checked in <app folder>\.update\stage while the app runs; then a small PowerShell
 * helper waits for the app to exit, moves the new files in (the replaced ones go to .update\rollback),
 * checks every hash again, starts the new version and rolls back by itself if any step fails or the
 * new version doesn't start. Downloads use the app's proxy (Settings › Proxy).
 *
 * Works for the per-user MSI install and the portable folder alike (same app-image layout).
 * Format: docs/desktop-updates.md.
 */

package com.maxrave.simpmusic.fix.update

import com.maxrave.ktorext.network.applyAppNetwork
import com.maxrave.logger.Logger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext
import kotlin.system.exitProcess

class DesktopFixUpdater private constructor(
    override val currentRun: Int,
    /** The app folder: holds "SimpMusic Fix.exe", app\ and runtime\. */
    private val root: File,
    private val exe: File,
) : FixUpdater {
    override fun buildName(run: Int): String = "desktop-v$run"

    override val downloadNote: String
        get() = "Then SimpMusic Fix closes, swaps in the new files and opens again by itself (a few seconds). Your sign-ins and library stay."

    override val installNote: String
        get() = "SimpMusic Fix closes now and reopens on the new version. If anything goes wrong, the old files are put back."

    private val json = Json { ignoreUnknownKeys = true }
    private val work = File(root, ".update")
    private val manifests = HashMap<String, DesktopUpdateCore.Manifest>()
    private val assetUrls = HashMap<String, Map<String, String>>()

    private fun client(): OkHttpClient =
        OkHttpClient
            .Builder()
            .applyAppNetwork()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()

    private fun get(url: String): ByteArray =
        client()
            .newCall(
                Request
                    .Builder()
                    .url(url)
                    .header("User-Agent", "SimpMusic-Fix-Desktop/$currentRun")
                    .apply { if (url.startsWith("https://api.github.com/")) header("Accept", "application/vnd.github+json") }
                    .build(),
            ).execute()
            .use { r ->
                if (!r.isSuccessful) error("GitHub answered ${r.code}")
                r.body?.bytes() ?: error("empty answer")
            }

    override suspend fun latestRelease(): Result<FixRelease?> =
        withContext(Dispatchers.IO) {
            runCatching {
                val list = json.parseToJsonElement(get("https://api.github.com/repos/$FIX_REPO/releases?per_page=100").decodeToString()) as JsonArray
                val best =
                    list
                        .map { it.jsonObject }
                        .filter { it["draft"]?.jsonPrimitive?.booleanOrNull != true && it["prerelease"]?.jsonPrimitive?.booleanOrNull != true }
                        .mapNotNull { r ->
                            val tag = r["tag_name"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                            val n = tag.removePrefix(DesktopUpdateCore.TAG_PREFIX).takeIf { tag.startsWith(DesktopUpdateCore.TAG_PREFIX) }?.toIntOrNull()
                            n?.let { it to r }
                        }.maxByOrNull { it.first }
                        ?: return@runCatching null
                val (number, r) = best
                val tag = r["tag_name"]!!.jsonPrimitive.content
                val assets =
                    (r["assets"] as? JsonArray).orEmpty().associate {
                        val a = it.jsonObject
                        a["name"]!!.jsonPrimitive.content to a["browser_download_url"]!!.jsonPrimitive.content
                    }
                val base =
                    FixRelease(
                        runNumber = number,
                        tag = tag,
                        name = r["name"]?.jsonPrimitive?.contentOrNull ?: "SimpMusic Fix Desktop $number",
                        publishedAt = r["published_at"]?.jsonPrimitive?.contentOrNull,
                        body = r["body"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                        apkName = "",
                        apkUrl = "",
                        apkSize = -1,
                        pageUrl = r["html_url"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    )
                if (number <= currentRun) return@runCatching base
                val manifestUrl = assets[DesktopUpdateCore.MANIFEST_NAME]
                val sigUrl = assets[DesktopUpdateCore.SIGNATURE_NAME]
                if (manifestUrl == null) {
                    Logger.w(UPDATE_TAG, "$tag has no ${DesktopUpdateCore.MANIFEST_NAME} (made before the desktop updater); download it from the release page")
                    return@runCatching null
                }
                if (sigUrl == null) error("$tag isn't signed yet; try again later")
                val manifestBytes = get(manifestUrl)
                val sig = get(sigUrl).decodeToString()
                if (!DesktopUpdateCore.verifySignature(manifestBytes, sig)) error("$tag: the update's signature is wrong, so it was not used")
                val m = DesktopUpdateCore.parseManifest(manifestBytes)
                if (m.number != number || m.tag != tag) error("$tag: the signed manifest is for ${m.tag}")
                manifests[tag] = m
                assetUrls[tag] = assets
                val zipUrl = assets[m.zip.name] ?: error("$tag has no ${m.zip.name}")
                val d = m.deltas.firstOrNull { it.from == currentRun && assets.containsKey(it.name) }
                Logger.i(UPDATE_TAG, "$tag signed manifest ok: ${m.files.size} files, deltas from ${m.deltas.map { it.from }}")
                base.copy(
                    apkName = m.zip.name,
                    apkUrl = zipUrl,
                    apkSize = m.zip.size,
                    delta =
                        d?.let {
                            FixDelta(
                                baseRun = it.from,
                                patchUrl = assets.getValue(it.name),
                                patchSize = it.size,
                                patchSha256 = it.sha256,
                                targetSha256 = DesktopUpdateCore.treeSha(m.files),
                                targetSize = m.files.sumOf { f -> f.size },
                            )
                        },
                    fullReason =
                        if (d == null) {
                            "Full download: $tag has no patch from your ${buildName(currentRun)} (patches from ${m.deltas.joinToString { buildName(it.from) }.ifEmpty { "none" }})"
                        } else {
                            null
                        },
                    lastPatchFailure = readAndClear(File(work, "last-failure.txt")),
                )
            }
        }

    private fun readAndClear(f: File): String? =
        runCatching { f.takeIf { it.isFile }?.readText()?.trim()?.ifBlank { null }.also { f.delete() } }.getOrNull()

    private suspend fun download(
        url: String,
        out: File,
        size: Long,
        sha256: String,
        onProgress: (Long, Long) -> Unit,
    ) {
        out.parentFile?.mkdirs()
        if (out.isFile && out.length() == size && DesktopUpdateCore.sha256(out) == sha256) {
            onProgress(size, size)
            return
        }
        val part = File(out.path + ".part")
        client().newCall(Request.Builder().url(url).header("User-Agent", "SimpMusic-Fix-Desktop/$currentRun").build()).execute().use { r ->
            if (!r.isSuccessful) error("download answered ${r.code}")
            val body = r.body ?: error("empty download")
            val total = body.contentLength().takeIf { it > 0 } ?: size
            body.byteStream().use { input ->
                part.outputStream().use { output ->
                    val buf = ByteArray(256 * 1024)
                    var done = 0L
                    while (true) {
                        coroutineContext.ensureActive()
                        val n = input.read(buf)
                        if (n < 0) break
                        output.write(buf, 0, n)
                        done += n
                        onProgress(done, total)
                    }
                }
            }
        }
        if (part.length() != size || DesktopUpdateCore.sha256(part) != sha256) {
            part.delete()
            error("the download doesn't match the signed manifest (size or SHA-256)")
        }
        out.delete()
        if (!part.renameTo(out)) error("could not keep the download")
    }

    override suspend fun downloadAndInstall(
        release: FixRelease,
        onProgress: (Long, Long) -> Unit,
        onStage: (String) -> Unit,
    ): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                val m = manifests[release.tag] ?: error("check for updates again first")
                val assets = assetUrls[release.tag].orEmpty()
                if (!work.exists() && !work.mkdirs()) error("the app folder isn't writable here; download ${release.tag} from ${release.pageUrl}")
                val stage = File(work, "stage")
                val ctx = coroutineContext
                val check = { ctx.ensureActive() }
                var plan: DesktopUpdateCore.Plan? = null
                val d = release.delta?.let { rd -> m.deltas.firstOrNull { it.from == rd.baseRun } }
                if (d != null) {
                    try {
                        val file = File(work, d.name)
                        download(assets.getValue(d.name), file, d.size, d.sha256, onProgress)
                        onStage("Building the new files from the patch…")
                        val t = System.currentTimeMillis()
                        plan = DesktopUpdateCore.stageDelta(root, file, m, stage, check) { i, n -> if (i % 20 == 0 || i == n) onStage("Building the new files… $i/$n") }
                        Logger.i(UPDATE_TAG, "patch from ${buildName(d.from)} staged: ${plan.replace.size} files, ${plan.delete.size} removed (${System.currentTimeMillis() - t} ms)")
                        file.delete()
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        val why = "patch from ${buildName(d.from)} failed (${e.message ?: e::class.simpleName}); used the full download"
                        Logger.w(UPDATE_TAG, why)
                        runCatching { File(work, "last-failure.txt").writeText(why) }
                        FixUpdate.setNote("The patch didn't fit this install, so the full app is downloaded (${formatMb(m.zip.size)}).")
                        plan = null
                    }
                }
                if (plan == null) {
                    val zip = File(work, m.zip.name)
                    download(release.apkUrl, zip, m.zip.size, m.zip.sha256, onProgress)
                    onStage("Unpacking and checking the new files…")
                    plan = DesktopUpdateCore.stageFull(root, zip, m, stage, check) { i, n -> if (i % 50 == 0 || i == n) onStage("Unpacking and checking… $i/$n") }
                    zip.delete()
                    Logger.i(UPDATE_TAG, "full ${m.tag} staged: ${plan.replace.size} files, ${plan.delete.size} old app files to remove")
                }
                val finalPlan = plan ?: error("nothing staged")
                DesktopUpdateCore.writePlan(finalPlan, File(work, "plan.txt"))
                val script = File(work, "apply-update.ps1")
                script.writeText(DesktopUpdateCore.HELPER_PS1)
                onStage("Restarting to finish the update…")
                val pid = ProcessHandle.current().pid()
                ProcessBuilder(
                    "powershell.exe",
                    "-NoProfile",
                    "-ExecutionPolicy",
                    "Bypass",
                    "-WindowStyle",
                    "Hidden",
                    "-File",
                    script.absolutePath,
                    "-AppPid",
                    pid.toString(),
                    "-Root",
                    root.absolutePath,
                    "-Number",
                    m.number.toString(),
                    "-Exe",
                    exe.absolutePath,
                ).apply {
                    // Even PowerShell's own temp files stay in the app folder, never on C: (unless the app is there).
                    val tmp = File(work, "tmp").apply { mkdirs() }
                    environment()["TEMP"] = tmp.absolutePath
                    environment()["TMP"] = tmp.absolutePath
                }.redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start()
                Logger.i(UPDATE_TAG, "helper started; closing for the swap to ${m.tag}")
                delay(800)
                exitProcess(0)
            }
        }

    companion object {
        /**
         * Registers the updater when this is a packaged Windows app with a build number (the release
         * workflow writes it into DesktopBuild.kt), and tells the helper the new version started.
         */
        fun install() {
            val number = DESKTOP_BUILD_NUMBER
            if (number <= 0) return
            if (!System.getProperty("os.name").orEmpty().lowercase().contains("win")) return
            val exePath =
                System.getProperty("jpackage.app-path")
                    ?: ProcessHandle.current().info().command().orElse(null)
                    ?: return
            val exe = File(exePath)
            val root = exe.parentFile ?: return
            if (!exe.name.lowercase().endsWith(".exe") || !File(root, "app").isDirectory || !File(root, "runtime").isDirectory) {
                Logger.i(UPDATE_TAG, "desktop updater off: not running from the app folder (${exe.name})")
                return
            }
            val work = File(root, ".update")
            if (work.isDirectory) {
                runCatching { File(work, "started-$number.txt").writeText(System.currentTimeMillis().toString()) }
                runCatching {
                    File(work, "result.txt").takeIf { it.isFile }?.let { r ->
                        Logger.i(UPDATE_TAG, "last update: ${r.readText().trim()}")
                        r.delete()
                    }
                    File(work, "helper.log").takeIf { it.isFile && it.length() < 256 * 1024 }?.readLines()?.takeLast(6)?.forEach { Logger.i(UPDATE_TAG, "helper: $it") }
                }
            }
            FixUpdate.updater = DesktopFixUpdater(number, root, exe)
            Logger.i(UPDATE_TAG, "desktop updater on (desktop-v$number)")
        }
    }
}

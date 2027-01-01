/*
 * SimpMusic Fix - a personal build of SimpMusic (GPL-3.0).
 *
 * Where the Windows app keeps its data (settings, library database, sign-ins, caches, logs, downloads,
 * sign-in browser profiles, temp files), so nothing has to live on a nearly full C: drive:
 *  - a folder the user picked (Settings › SimpMusic Fix › Storage › Data folder), remembered in
 *    <app folder>\data-location.txt ("DEFAULT" = the user profile, as before);
 *  - otherwise <app folder>\data when the app itself is not on the system drive;
 *  - otherwise the user profile (%USERPROFILE%\.simpmusic), as before.
 * Temp files always go to <app folder>\.tmp (java.io.tmpdir is set in the launcher's .cfg to
 * $APPDIR\..\.tmp, and again here for everything that reads the property).
 *
 * The first start on a new place moves the old ~\.simpmusic over file by file: copy to the new drive,
 * check size (and SHA-256 up to 256 MB), rename into place, then delete the old file at once, so C: only
 * ever gets emptier and no second copy is kept. It runs before anything opens those files, resumes
 * after an interruption, is skipped when another SimpMusic Fix is running, and first checks the new
 * drive has room for everything; if a file cannot be moved, what was moved goes back and the old place
 * stays in use. The place in use is remembered in <app folder>\data-active.txt.
 *
 * Read by core's getHomeFolderPath() through the "simpmusic.data.home" system property (core patch 14).
 */

package com.maxrave.simpmusic.fix.storage

import java.io.File
import java.io.RandomAccessFile
import java.nio.channels.FileLock
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

object FixDataFolder {
    const val PROP = "simpmusic.data.home"
    const val LOCATION_FILE = "data-location.txt"
    const val ACTIVE_FILE = "data-active.txt"
    const val DEFAULT = "DEFAULT"

    /** The app folder ("SimpMusic Fix.exe", app\, runtime\); null when not a packaged Windows app. */
    @Volatile
    var appRoot: File? = null
        private set

    /** The folder that holds ".simpmusic" now. */
    @Volatile
    var home: File = File(System.getProperty("user.home"))
        private set

    /** Lines about what setup did, logged once the app's logger is up. */
    val notes = ArrayList<String>()

    /** A problem the user should see in Settings (not writable, not enough room, move failed). */
    @Volatile
    var problem: String? = null
        private set

    private var lock: FileLock? = null

    private fun note(s: String) {
        notes += s
        System.err.println("[Fix/Storage] $s")
    }

    fun realHome(): File = File(System.getProperty("simpmusic.real.home") ?: System.getProperty("user.home"))

    /** Call first thing in main(), before Koin, logging or any file of the app is opened. */
    fun setup() {
        runCatching { setupInner() }.onFailure { note("setup failed, using the user profile: ${it.message}") }
    }

    private fun setupInner() {
        if (System.getProperty("simpmusic.real.home") == null) System.setProperty("simpmusic.real.home", System.getProperty("user.home"))
        val root = detectRoot() ?: return
        appRoot = root
        // Temp files next to the app.
        val tmp = File(root, ".tmp")
        if (tmp.isDirectory || tmp.mkdirs()) {
            cleanOld(tmp)
            System.setProperty("java.io.tmpdir", tmp.absolutePath)
            // The image cache (up to 512 MB) used to be in %TEMP% on C:: free that space, in the background.
            val oldTemp = System.getenv("TEMP")?.let { File(it) }
            if (oldTemp != null && !sameFile(oldTemp, tmp)) {
                Thread {
                    listOf("image_cache", "simpmusic-browser-login").forEach { n ->
                        val d = File(oldTemp, n)
                        if (d.exists()) runCatching { d.deleteRecursively() }
                    }
                }.apply { isDaemon = true }.start()
            }
        }
        var chosen = File(root, LOCATION_FILE).takeIf { it.isFile }?.readText()?.trim()?.ifBlank { null }
        // The app is on C: and C: is nearly full: use another local NTFS drive with room, once, and remember it.
        val auto = if (chosen == null && onSystemDrive(root)) autoDrive() else null
        if (auto != null) {
            chosen = auto.absolutePath
            runCatching { File(root, LOCATION_FILE).writeText(auto.absolutePath) }
            note("system drive nearly full: data folder set to ${auto.absolutePath} (change it in Settings › SimpMusic Fix › Storage)")
        }
        val target: File =
            when {
                chosen == DEFAULT -> realHome()
                chosen != null -> File(chosen)
                !onSystemDrive(root) -> File(root, "data")
                else -> realHome()
            }
        val active = File(root, ACTIVE_FILE).takeIf { it.isFile }?.readText()?.trim()?.ifBlank { null }?.let { File(it) } ?: realHome()
        val first = tryLock(tmp)
        var use = target
        if (!sameFile(active, target)) {
            if (!first) {
                note("another SimpMusic Fix is running: no move now, using ${active.absolutePath}")
                use = active
            } else if (!writable(target)) {
                problem = "The data folder ${target.absolutePath} isn't writable; still using ${active.absolutePath}"
                note(problem!!)
                use = active
            } else {
                use = if (migrate(File(active, ".simpmusic"), File(target, ".simpmusic"))) target else active
            }
        }
        // A move that stopped halfway last time: finish it.
        val pendingFrom = File(use, ".simpmusic/.moving-from.txt").takeIf { it.isFile }?.readText()?.trim()?.ifBlank { null }
        if (pendingFrom != null && first && !sameFile(File(pendingFrom), File(use, ".simpmusic"))) {
            note("finishing the move from $pendingFrom")
            migrate(File(pendingFrom), File(use, ".simpmusic"))
        }
        home = use
        if (!sameFile(use, realHome())) {
            System.setProperty(PROP, use.absolutePath)
            System.setProperty("skiko.data.path", File(use, ".skiko").absolutePath)
        }
        runCatching { File(root, ACTIVE_FILE).writeText(use.absolutePath) }
        note("data folder: ${File(use, ".simpmusic").absolutePath} (temp: ${tmp.absolutePath}; app: ${root.absolutePath})")
    }

    /** Another local NTFS/ReFS drive with 5 GB free, when the system drive has less than 2 GB. */
    private fun autoDrive(): File? =
        runCatching {
            val sys = File((System.getenv("SystemDrive") ?: "C:") + "\\")
            if (sys.usableSpace >= 2L * 1024 * 1024 * 1024) return null
            File.listRoots()
                .filter { r -> !onSystemDrive(r) && r.isDirectory && r.usableSpace > 5L * 1024 * 1024 * 1024 }
                .filter { r -> runCatching { Files.getFileStore(r.toPath()).type().uppercase() in setOf("NTFS", "REFS") }.getOrDefault(false) }
                .maxByOrNull { it.usableSpace }
                ?.let { File(it, "SimpMusic Fix data") }
                ?.takeIf { writable(it) }
        }.getOrNull()

    private fun detectRoot(): File? {
        if (!System.getProperty("os.name").orEmpty().lowercase().contains("win")) return null
        val exePath = System.getProperty("jpackage.app-path") ?: ProcessHandle.current().info().command().orElse(null) ?: return null
        val exe = File(exePath)
        val root = exe.parentFile ?: return null
        if (!exe.name.lowercase().endsWith(".exe") || !File(root, "app").isDirectory || !File(root, "runtime").isDirectory) return null
        return root
    }

    fun onSystemDrive(f: File): Boolean {
        val sys = (System.getenv("SystemDrive") ?: "C:").trimEnd('\\', '/').lowercase()
        return f.absolutePath.lowercase().startsWith(sys)
    }

    private fun sameFile(
        a: File,
        b: File,
    ) = runCatching { a.canonicalPath.equals(b.canonicalPath, ignoreCase = true) }.getOrDefault(a.absolutePath.equals(b.absolutePath, ignoreCase = true))

    fun writable(dir: File): Boolean =
        runCatching {
            dir.mkdirs()
            val probe = File(dir, ".write-test")
            probe.writeText("ok")
            probe.delete()
            true
        }.getOrDefault(false)

    private fun tryLock(tmp: File): Boolean =
        runCatching {
            val raf = RandomAccessFile(File(tmp, "instance.lock"), "rw")
            lock = raf.channel.tryLock()
            lock != null
        }.getOrDefault(true)

    /** Temp files of earlier runs older than a day. */
    private fun cleanOld(tmp: File) {
        val cutoff = System.currentTimeMillis() - 24 * 3600_000L
        tmp.listFiles()?.forEach { f ->
            if (f.name == "instance.lock" || f.name == "image_cache") return@forEach
            if (f.lastModified() < cutoff) runCatching { f.deleteRecursively() }
        }
    }

    private fun sha(f: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { i ->
            val b = ByteArray(1 shl 16)
            while (true) {
                val n = i.read(b)
                if (n < 0) break
                md.update(b, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun same(
        a: File,
        b: File,
    ): Boolean = a.length() == b.length() && (a.length() > 256L * 1024 * 1024 || sha(a) == sha(b))

    /** Moves one file: copy to the other drive, check, rename into place, delete the old one. */
    private fun moveFile(
        src: File,
        dst: File,
    ) {
        dst.parentFile?.mkdirs()
        if (dst.isFile && same(src, dst)) {
            if (!src.delete()) error("couldn't delete ${src.path}")
            return
        }
        val part = File(dst.path + ".moving")
        try {
            Files.copy(src.toPath(), part.toPath(), StandardCopyOption.REPLACE_EXISTING)
            if (!same(src, part)) error("copy of ${src.name} doesn't match")
            Files.move(part.toPath(), dst.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } finally {
            part.delete()
        }
        if (!src.delete()) error("couldn't delete ${src.path}")
    }

    /**
     * Moves the tree [from] into [to]. True when [to] is now the place to use (moved, or nothing to move);
     * false when the old place must stay in use.
     */
    fun migrate(
        from: File,
        to: File,
    ): Boolean {
        if (!from.isDirectory) {
            note("nothing to move from ${from.absolutePath}")
            return to.isDirectory || to.mkdirs()
        }
        val files = from.walkTopDown().filter { it.isFile }.sortedBy { it.path }.toList()
        val need = files.sumOf { f -> val d = File(to, f.relativeTo(from).path); if (d.isFile && d.length() == f.length()) 0L else f.length() }
        to.mkdirs()
        val free = to.usableSpace
        if (need + 64L * 1024 * 1024 > free) {
            problem = "Not enough room at ${to.absolutePath} for the app data (${need / 1048576} MB needed, ${free / 1048576} MB free); still using ${from.absolutePath}"
            note(problem!!)
            return false
        }
        note("moving ${files.size} files (${need / 1048576} MB) from ${from.absolutePath} to ${to.absolutePath}")
        val marker = File(to, ".moving-from.txt")
        runCatching { marker.writeText(from.absolutePath) }
        val moved = ArrayList<Pair<File, File>>()
        val t0 = System.currentTimeMillis()
        for (f in files) {
            val d = File(to, f.relativeTo(from).path)
            try {
                moveFile(f, d)
                moved += f to d
            } catch (e: Exception) {
                note("move failed at ${f.path}: ${e.message}; putting ${moved.size} files back")
                var back = 0
                for ((s, dd) in moved.asReversed()) {
                    if (runCatching { moveFile(dd, s) }.isSuccess) back++
                }
                return if (back == moved.size) {
                    problem = "Couldn't move the app data to ${to.absolutePath} (${e.message}); still using ${from.absolutePath}"
                    note(problem!!)
                    runCatching { marker.delete() }
                    false
                } else {
                    // Some files are only in the new place now: finish the move at the next start.
                    problem = "The move to ${to.absolutePath} stopped halfway (${e.message}); it continues at the next start"
                    note(problem!!)
                    true
                }
            }
        }
        // Empty folders left behind.
        from.walkBottomUp().filter { it.isDirectory }.forEach { runCatching { it.delete() } }
        runCatching { marker.delete() }
        note("moved ${moved.size} files in ${System.currentTimeMillis() - t0} ms")
        return true
    }

    /** Settings: use [dir] from the next start (null = the default rule). Returns an error text or null. */
    fun choose(dir: File?): String? {
        val root = appRoot ?: return "Only the installed Windows app can move its data"
        if (dir != null && !writable(dir)) return "${dir.absolutePath} isn't writable"
        return runCatching {
            val f = File(root, LOCATION_FILE)
            if (dir == null) f.delete() else f.writeText(dir.absolutePath)
            null
        }.getOrElse { "Couldn't save the choice: ${it.message}" }
    }

    /** What the default rule would pick now. */
    fun defaultTarget(): File? = appRoot?.let { if (!onSystemDrive(it)) File(it, "data") else realHome() }

    fun chosenText(): String? = appRoot?.let { File(it, LOCATION_FILE).takeIf { f -> f.isFile }?.readText()?.trim() }

    /** Restarts the app a few seconds after this process has exited (the single-instance guard must be gone). */
    fun restart() {
        val exe = System.getProperty("jpackage.app-path") ?: return
        runCatching {
            ProcessBuilder(
                "powershell.exe",
                "-NoProfile",
                "-WindowStyle",
                "Hidden",
                "-Command",
                "Start-Sleep -Seconds 4; Start-Process -FilePath '${exe.replace("'", "''")}'",
            ).redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD).start()
        }
    }
}

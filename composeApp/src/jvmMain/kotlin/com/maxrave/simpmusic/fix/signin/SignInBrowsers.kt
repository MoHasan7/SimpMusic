/*
 * SimpMusic Fix - a personal build of SimpMusic (GPL-3.0).
 *
 * Which browser the private sign-in window opens: "Auto" (Microsoft Edge, then Chrome, then Brave, as
 * before), one of the Chromium-based browsers found on this computer (Edge, Chrome, Brave, Vivaldi,
 * Opera, Opera GX, Chromium), or any .exe picked with "Browse…". The choice is remembered in
 * ~/.simpmusic/fix-desktop.properties (not secret: a browser name or path).
 */

package com.maxrave.simpmusic.fix.signin

import com.maxrave.logger.Logger
import java.io.File
import java.util.Properties
import java.util.concurrent.TimeUnit

data class SignInBrowser(
    /** "edge", "chrome", ... or "custom". */
    val id: String,
    val name: String,
    val path: String,
)

object SignInBrowsers {
    const val AUTO = "auto"
    private const val KEY_CHOICE = "signin.browser"
    private const val KEY_CUSTOM = "signin.browser.custom"
    private val isWindows = System.getProperty("os.name").orEmpty().lowercase().contains("win")
    private val isMac = System.getProperty("os.name").orEmpty().lowercase().contains("mac")

    val prefsFile: File get() = File(com.maxrave.data.io.getHomeFolderPath(emptyList()), ".simpmusic/fix-desktop.properties")

    @Synchronized
    fun prefs(): Properties =
        Properties().apply {
            runCatching { if (prefsFile.isFile) prefsFile.inputStream().use { load(it) } }
        }

    @Synchronized
    fun savePref(
        key: String,
        value: String?,
    ) {
        val p = prefs()
        if (value == null) p.remove(key) else p.setProperty(key, value)
        runCatching {
            prefsFile.parentFile?.mkdirs()
            val tmp = File(prefsFile.path + ".tmp")
            tmp.outputStream().use { p.store(it, "SimpMusic Fix desktop preferences") }
            if (!tmp.renameTo(prefsFile)) {
                prefsFile.delete()
                tmp.renameTo(prefsFile)
            }
        }.onFailure { Logger.w("Fix/SignIn", "could not save preferences: ${it.message}") }
    }

    private data class Known(
        val id: String,
        val name: String,
        val relative: List<String>,
        val appPathsExe: String?,
    )

    private val known =
        listOf(
            Known("edge", "Microsoft Edge", listOf("Microsoft\\Edge\\Application\\msedge.exe"), "msedge.exe"),
            Known("chrome", "Google Chrome", listOf("Google\\Chrome\\Application\\chrome.exe"), "chrome.exe"),
            Known("brave", "Brave", listOf("BraveSoftware\\Brave-Browser\\Application\\brave.exe"), "brave.exe"),
            Known("vivaldi", "Vivaldi", listOf("Vivaldi\\Application\\vivaldi.exe"), "vivaldi.exe"),
            Known("opera", "Opera", listOf("Programs\\Opera\\opera.exe", "Opera\\opera.exe"), "opera.exe"),
            Known("operagx", "Opera GX", listOf("Programs\\Opera GX\\opera.exe", "Opera GX\\opera.exe"), null),
            Known("chromium", "Chromium", listOf("Chromium\\Application\\chrome.exe"), null),
        )

    @Volatile
    private var cache: List<SignInBrowser>? = null

    /** Every Chromium-based browser found on this computer, in the order above. */
    fun detected(refresh: Boolean = false): List<SignInBrowser> {
        if (!refresh) cache?.let { return it }
        val out = mutableListOf<SignInBrowser>()
        if (isWindows) {
            val roots = listOfNotNull(System.getenv("LOCALAPPDATA"), System.getenv("ProgramFiles"), System.getenv("ProgramFiles(x86)")).distinct()
            for (k in known) {
                val file =
                    k.relative
                        .flatMap { rel -> roots.map { File(it, rel) } }
                        .firstOrNull { it.isFile }
                        ?: k.appPathsExe?.let { appPath(it) }?.takeIf { it.isFile }
                if (file != null) out += SignInBrowser(k.id, k.name, file.absolutePath)
            }
        } else if (isMac) {
            listOf(
                Triple("chrome", "Google Chrome", "/Applications/Google Chrome.app/Contents/MacOS/Google Chrome"),
                Triple("edge", "Microsoft Edge", "/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge"),
                Triple("brave", "Brave", "/Applications/Brave Browser.app/Contents/MacOS/Brave Browser"),
                Triple("vivaldi", "Vivaldi", "/Applications/Vivaldi.app/Contents/MacOS/Vivaldi"),
                Triple("opera", "Opera", "/Applications/Opera.app/Contents/MacOS/Opera"),
                Triple("chromium", "Chromium", "/Applications/Chromium.app/Contents/MacOS/Chromium"),
            ).filter { File(it.third).canExecute() }.forEach { out += SignInBrowser(it.first, it.second, it.third) }
        } else {
            val path = System.getenv("PATH").orEmpty().split(File.pathSeparator)
            listOf(
                "chrome" to "google-chrome", "chrome" to "google-chrome-stable", "chromium" to "chromium", "chromium" to "chromium-browser",
                "edge" to "microsoft-edge", "brave" to "brave-browser", "vivaldi" to "vivaldi", "opera" to "opera",
            ).forEach { (id, exe) ->
                if (out.none { it.id == id }) {
                    path.map { File(it, exe) }.firstOrNull { it.canExecute() }?.let { out += SignInBrowser(id, exe, it.absolutePath) }
                }
            }
        }
        cache = out
        return out
    }

    /** Windows "App Paths" registration of an exe (per user, then per machine), for browsers installed elsewhere. */
    private fun appPath(exe: String): File? {
        for (hive in listOf("HKCU", "HKLM")) {
            val v = regDefault("$hive\\Software\\Microsoft\\Windows\\CurrentVersion\\App Paths\\$exe") ?: continue
            val f = File(v.trim().trim('"'))
            if (f.isFile) return f
        }
        return null
    }

    /** The (Default) value of a registry key, via reg.exe (no native code). */
    fun regDefault(key: String): String? =
        runCatching {
            val p = ProcessBuilder("reg", "query", key, "/ve").redirectErrorStream(true).start()
            val text = p.inputStream.bufferedReader().readText()
            if (!p.waitFor(5, TimeUnit.SECONDS)) {
                p.destroyForcibly()
                return null
            }
            if (p.exitValue() != 0) return null
            text.lineSequence().firstOrNull { it.contains("REG_SZ") || it.contains("REG_EXPAND_SZ") }?.let { line ->
                line.substringAfter("REG_EXPAND_SZ", line.substringAfter("REG_SZ")).trim().ifEmpty { null }
            }
        }.getOrNull()

    /** "auto", a detected id, or "custom". */
    fun choice(): String = prefs().getProperty(KEY_CHOICE) ?: AUTO

    fun customPath(): String? = prefs().getProperty(KEY_CUSTOM)?.takeIf { File(it).isFile }

    fun choose(id: String) {
        savePref(KEY_CHOICE, id)
        Logger.i("Fix/SignIn", "sign-in browser set to $id")
    }

    fun chooseCustom(path: File): SignInBrowser {
        savePref(KEY_CUSTOM, path.absolutePath)
        savePref(KEY_CHOICE, "custom")
        Logger.i("Fix/SignIn", "sign-in browser set to a picked program (${path.name})")
        return custom(path)
    }

    private fun custom(f: File) = SignInBrowser("custom", f.nameWithoutExtension.replaceFirstChar { it.uppercase() }, f.absolutePath)

    /** What Auto opens: Edge, then Chrome, then Brave (the order before the picker existed), then anything found. */
    fun auto(): SignInBrowser? {
        val d = detected()
        return listOf("edge", "chrome", "brave").firstNotNullOfOrNull { id -> d.firstOrNull { it.id == id } } ?: d.firstOrNull()
    }

    /** The browser the next sign-in opens, following the saved choice; Auto when the saved one is gone. */
    fun effective(): SignInBrowser? =
        when (val c = choice()) {
            AUTO -> auto()
            "custom" -> customPath()?.let { custom(File(it)) } ?: auto()
            else -> detected().firstOrNull { it.id == c } ?: auto()
        }

    /** A native file dialog for an .exe; null when cancelled. Runs on the AWT thread. */
    fun browseForExe(): File? {
        var picked: File? = null
        val run = Runnable {
            val dialog = java.awt.FileDialog(null as java.awt.Frame?, "Choose a Chromium-based browser (.exe)", java.awt.FileDialog.LOAD)
            if (isWindows) dialog.file = "*.exe"
            dialog.setFilenameFilter { _, name -> !isWindows || name.lowercase().endsWith(".exe") }
            dialog.isVisible = true
            val name = dialog.file
            val dir = dialog.directory
            if (name != null && dir != null) picked = File(dir, name)
        }
        if (java.awt.EventQueue.isDispatchThread()) run.run() else java.awt.EventQueue.invokeAndWait(run)
        return picked?.takeIf { it.isFile }
    }
}

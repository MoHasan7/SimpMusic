// CI: the data-folder move (FixDataFolder.migrate): every file moved once, contents kept, the old place
// emptied as it goes, a half-finished earlier move resumed, a second run a no-op.
import com.maxrave.simpmusic.fix.storage.FixDataFolder
import java.io.File
import java.nio.file.Files

private var failures = 0

private fun check(
    what: String,
    ok: Boolean,
) {
    println((if (ok) "ok   " else "FAIL ") + what)
    if (!ok) failures++
}

fun main(args: Array<String>) {
    val base = if (args.isNotEmpty()) File(args[0]) else Files.createTempDirectory("dfcheck").toFile()
    val from = File(base, "old/.simpmusic")
    val to = File(base, "new/.simpmusic")
    base.deleteRecursively()
    val files =
        mapOf(
            "settings.preferences_pb" to "settings".repeat(100),
            "db/music.db" to "db".repeat(300_000),
            "db/music.db-wal" to "wal",
            "db/music.db-shm" to "shm",
            "logs/app.log" to "log line\n".repeat(1000),
            "fix-desktop.properties" to "browser=Edge",
        )
    files.forEach { (p, c) -> File(from, p).apply { parentFile.mkdirs() }.writeText(c) }
    // An earlier move that stopped halfway: one file already copied, still at the old place too.
    File(to, "fix-desktop.properties").apply { parentFile.mkdirs() }.writeText("browser=Edge")
    val ok = FixDataFolder.migrate(from, to)
    check("move reports success", ok)
    files.forEach { (p, c) -> check("$p moved intact", File(to, p).isFile && File(to, p).readText() == c) }
    check("old place emptied", !from.exists() || from.walkTopDown().none { it.isFile })
    check("no temp copies left", to.walkTopDown().none { it.name.endsWith(".moving") || it.name == ".moving-from.txt" })
    check("second run with nothing left is fine", FixDataFolder.migrate(from, to))
    base.deleteRecursively()
    if (failures > 0) {
        println("$failures check(s) failed")
        kotlin.system.exitProcess(1)
    }
    println("data folder move: all good")
}

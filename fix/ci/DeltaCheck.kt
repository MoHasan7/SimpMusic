// SimpMusic Fix CI: replays a delta patch with the app's own applier (FixDeltaApplier.kt) and prints
// the rebuilt APK's sha256. usage: java -jar delta-check.jar BASE.apk PATCH OUT.apk
import com.maxrave.simpmusic.fix.update.FixDeltaApplier
import java.io.File
import java.security.MessageDigest

fun main(args: Array<String>) {
    val t = System.nanoTime()
    val st = FixDeltaApplier.apply(File(args[0]), File(args[1]), File(args[2]))
    val md = MessageDigest.getInstance("SHA-256")
    File(args[2]).inputStream().use { i ->
        val b = ByteArray(1 shl 16)
        while (true) { val n = i.read(b); if (n < 0) break; md.update(b, 0, n) }
    }
    val sha = md.digest().joinToString("") { "%02x".format(it) }
    println("$sha ${File(args[2]).length()} $st ${(System.nanoTime() - t) / 1_000_000}ms")
}

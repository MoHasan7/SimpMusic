// SimpMusic Fix CI: replays every desktop delta with the app's own code (DesktopUpdateCore.kt +
// FixDeltaApplier.kt) on a copy of the older app folder, applies the resulting plan the way the
// helper does, and checks the folder is then exactly the release's (every file's SHA-256, nothing
// extra). Also checks the full-zip path and, when given, the manifest's Ed25519 signature.
//
// usage: java -cp desktop-check.jar:<kotlinx-serialization jars> DesktopUpdateCheckKt \
//          MANIFEST SIG|- FULL_ZIP [DELTA OLD_DIR]...
//        ... DesktopUpdateCheckKt stage MANIFEST DELTA ROOT     stage into ROOT\.update like the app (plan + helper script)
//        ... DesktopUpdateCheckKt tree ROOT MANIFEST|DIR         ROOT equals the release (or another folder), .update and *.cmd aside
import com.maxrave.simpmusic.fix.update.DeltaMismatchException
import com.maxrave.simpmusic.fix.update.DesktopUpdateCore
import java.io.File
import java.nio.file.Files
import kotlin.system.exitProcess

private var failures = 0

private fun check(
    what: String,
    ok: Boolean,
) {
    println((if (ok) "ok   " else "FAIL ") + what)
    if (!ok) failures++
}

private fun matches(
    root: File,
    m: DesktopUpdateCore.Manifest,
): Boolean {
    val want = m.files.associateBy { it.path }
    val have = DesktopUpdateCore.listTree(root).toSet()
    if (have != want.keys) {
        println("  extra: ${(have - want.keys).take(5)} missing: ${(want.keys - have).take(5)}")
        return false
    }
    return m.files.all { File(root, it.path).length() == it.size && DesktopUpdateCore.sha256(File(root, it.path)) == it.sha256 }
}

private fun treeMode(args: Array<String>) {
    val root = File(args[1])
    val ref = File(args[2])
    val have =
        DesktopUpdateCore.listTree(root).filter { !it.startsWith(".update/") && !it.endsWith(".cmd") }.associateWith { DesktopUpdateCore.sha256(File(root, it)) }
    val want =
        if (ref.isDirectory) {
            DesktopUpdateCore.listTree(ref).associateWith { DesktopUpdateCore.sha256(File(ref, it)) }
        } else {
            DesktopUpdateCore.parseManifest(ref.readBytes()).files.associate { it.path to it.sha256 }
        }
    val ok = have == want
    if (!ok) println("  differs: ${(have.keys + want.keys).filter { have[it] != want[it] }.take(8)}")
    check("${root.name} equals ${ref.name}", ok)
    if (failures > 0) exitProcess(1)
}

private fun stageMode(args: Array<String>) {
    val m = DesktopUpdateCore.parseManifest(File(args[1]).readBytes())
    val root = File(args[3])
    val work = File(root, ".update")
    val plan = DesktopUpdateCore.stageDelta(root, File(args[2]), m, File(work, "stage"))
    DesktopUpdateCore.writePlan(plan, File(work, "plan.txt"))
    File(work, "apply-update.ps1").writeText(DesktopUpdateCore.HELPER_PS1)
    println("staged ${plan.replace.size} files, ${plan.delete.size} to remove; plan + helper written")
}

fun main(args: Array<String>) {
    if (args[0] == "tree") return treeMode(args)
    if (args[0] == "stage") return stageMode(args)
    val manifestBytes = File(args[0]).readBytes()
    val m = DesktopUpdateCore.parseManifest(manifestBytes)
    println("manifest ${m.tag}: ${m.files.size} files, ${m.deltas.size} deltas")
    if (args[1] != "-") {
        val sig = File(args[1]).readText()
        check("signature verifies with the app's embedded key", DesktopUpdateCore.verifySignature(manifestBytes, sig))
        val tampered = manifestBytes.copyOf().also { it[it.size / 2] = (it[it.size / 2] + 1).toByte() }
        check("a changed manifest is refused", !DesktopUpdateCore.verifySignature(tampered, sig))
    } else {
        println("note: unsigned build (no DESKTOP_UPDATE_KEY); the app ignores this release until a signature is attached")
    }
    check("unsafe paths refused", runCatching { DesktopUpdateCore.safeRel("../x") }.isFailure && runCatching { DesktopUpdateCore.safeRel("C:/x") }.isFailure && runCatching { DesktopUpdateCore.safeRel("a\\b") }.isFailure)
    val tmp = Files.createTempDirectory("desktop-check").toFile()
    var i = 2
    val zip = File(args[i++])
    val rest = args.drop(i).chunked(2)
    for ((deltaPath, oldDir) in rest) {
        val delta = File(deltaPath)
        val ref = m.deltas.firstOrNull { it.name == delta.name }
        check("${delta.name} is listed in the manifest", ref != null)
        if (ref != null) check("${delta.name} sha256/size match", DesktopUpdateCore.sha256(delta) == ref.sha256 && delta.length() == ref.size)
        val root = File(tmp, "app-${delta.nameWithoutExtension}")
        File(oldDir).copyRecursively(root, overwrite = true)
        val stage = File(tmp, "stage-${delta.nameWithoutExtension}")
        val t = System.nanoTime()
        val plan = DesktopUpdateCore.stageDelta(root, delta, m, stage)
        val ms = (System.nanoTime() - t) / 1_000_000
        DesktopUpdateCore.applyPlanByCopy(root, stage, plan)
        check("${delta.name}: ${plan.replace.size} files rebuilt, ${plan.delete.size} removed in $ms ms; folder now equals ${m.tag}", matches(root, m))
        // A patch must refuse an app folder that isn't the release it was made from.
        val wrong = File(tmp, "wrong-${delta.nameWithoutExtension}")
        File(oldDir).copyRecursively(wrong, overwrite = true)
        val victim = plan.replace.firstOrNull()?.let { r -> DesktopUpdateCore.listTree(wrong).firstOrNull { it.endsWith(".cfg") } } ?: DesktopUpdateCore.listTree(wrong).first()
        File(wrong, victim).appendText("\n# changed")
        check("${delta.name}: refuses a changed install (falls back to full)", runCatching { DesktopUpdateCore.stageDelta(wrong, delta, m, File(tmp, "s2")) }.exceptionOrNull() is DeltaMismatchException)
        wrong.deleteRecursively()
        // Full download over the same old folder.
        val root2 = File(tmp, "full-${delta.nameWithoutExtension}")
        File(oldDir).copyRecursively(root2, overwrite = true)
        File(root2, "app/stale-from-old-version.jar").writeText("x")
        val plan2 = DesktopUpdateCore.stageFull(root2, zip, m, File(tmp, "stage-full"))
        DesktopUpdateCore.applyPlanByCopy(root2, File(tmp, "stage-full"), plan2)
        check("full zip over ${File(oldDir).parentFile?.name ?: oldDir}: folder now equals ${m.tag} (stale app files removed)", matches(root2, m))
        root.deleteRecursively()
        root2.deleteRecursively()
        stage.deleteRecursively()
    }
    tmp.deleteRecursively()
    println("$failures failed")
    if (failures > 0) exitProcess(1)
}

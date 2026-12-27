// SimpMusic Fix CI: checks the island's placement math (IslandMath.kt) for his OnePlus 8 screen:
// shape in screen px + window origin -> local coordinates inside the window, for the pill around
// the camera, at the top centre and dragged mid-screen (also widened by a lyric near the right edge).
// Exits non-zero on any failure, so the build stops before an invisible island can ship.
import com.maxrave.simpmusic.fix.island.IslandMath
import kotlin.system.exitProcess

private var failures = 0

private fun check(
    ok: Boolean,
    what: String,
) {
    println((if (ok) "ok   " else "FAIL ") + what)
    if (!ok) failures++
}

private fun case(
    name: String,
    anchorLeft: Float,
    top: Float,
    w: Float,
    h: Float,
    home: Boolean,
) {
    val sw = 1080
    val sh = 2400
    val density = 3f
    val margin = IslandMath.EDGE_MARGIN_DP * density
    val pad = (6f * density).toInt()
    val l = IslandMath.pillLeft(anchorLeft, w, sw, margin, home)
    val shape = floatArrayOf(l, top, l + w, top + h)
    val win = IslandMath.windowFor(shape[0], shape[1], shape[2], shape[3], pad, sw, sh)
    val winW = win[2] - win[0]
    val winH = win[3] - win[1]
    // The window lands where it was asked (origin = its top-left), as on his phone.
    val loc = IslandMath.local(shape[0], shape[1], win[0], win[1])
    val desc = "$name: shape [${shape[0].toInt()},${shape[1].toInt()}][${shape[2].toInt()},${shape[3].toInt()}] " +
        "window [${win[0]},${win[1]}][${win[2]},${win[3]}] -> local ${loc[0]},${loc[1]}"
    check(IslandMath.inside(loc[0], loc[1], w, h, winW, winH), "$desc inside the window")
    check(win[0] >= 0 && win[1] >= 0 && win[2] <= sw && win[3] <= sh, "$name: window inside the screen")
    if (!home) {
        check(shape[0] >= margin - 0.5f && shape[2] <= sw - margin + 0.5f, "$name: pill >= 12 dp from both screen edges")
    }
    // The fix-25 bug: drawing at screen coordinates inside the window (no -origin) must be caught.
    if (win[0] > w || win[1] > h) {
        check(!IslandMath.inside(shape[0].toInt(), shape[1].toInt(), w, h, winW, winH), "$name: screen coordinates (fix-25 bug) detected as outside")
    }
    // The fallback always lands inside.
    val c = IslandMath.clampInside(shape[0].toInt(), shape[1].toInt(), w, h, winW, winH)
    check(IslandMath.inside(c[0], c[1], w, h, winW, winH), "$name: fallback clamp inside")
}

fun main() {
    // His OnePlus 8: hole centre x~77 px, r~53, pill height 101 px at top 2 (cal dx=2.1 dSize=-9.9).
    val pillH = 101f
    val camAnchor = 77f - pillH / 2
    case("camera, resting", camAnchor, 2f, 167f, pillH, home = true)
    case("camera, lyric 60%", camAnchor, 2f, 648f, pillH, home = true)
    case("centre, resting", (1080 - 330f) / 2, 0f, 330f, 119f, home = true)
    case("centre, lyric 60%", (1080 - 648f) / 2, 0f, 648f, 119f, home = true)
    // Dragged by dx=268.8 dp, dy=264.1 dp (his saved offset in fix-25).
    case("dragged, resting", camAnchor + 268.8f * 3, 2f + 264.1f * 3, 195f, pillH, home = false)
    case("dragged, lyric near right edge", camAnchor + 268.8f * 3, 2f + 264.1f * 3, 648f, pillH, home = false)
    case("dragged far left", -400f, 300f, 300f, pillH, home = false)
    if (failures > 0) {
        println("$failures island math check(s) failed")
        exitProcess(1)
    }
    println("island math: all checks passed")
}

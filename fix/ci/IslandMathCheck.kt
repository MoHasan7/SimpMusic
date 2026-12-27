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

/** fix-27: the pill may go down to 12 dp above the nav bar; the card flips above a low pill; the × target. */
private fun lowChecks(pillH: Float) {
    val sw = 1080
    val sh = 2400
    val density = 3f
    val nav = 144 // his 3-button nav bar, 48 dp
    val margin = IslandMath.EDGE_MARGIN_DP * density
    val bottomLimit = sh - nav - margin
    // Dragged to y=2100 (fix-26 stopped it at ~1130): kept, only clamped at the bottom limit.
    val t1 = IslandMath.clampTop(1900f, pillH, sh, nav, margin)
    check(t1 == 1900f, "low drag: top 1900 kept (got $t1; fix-26 clamped to ${sh * 0.5f - pillH})")
    val t2 = IslandMath.clampTop(2350f, pillH, sh, nav, margin)
    check(t2 + pillH <= bottomLimit + 0.5f && t2 + pillH >= bottomLimit - 0.5f, "low drag past the dock: bottom at ${t2 + pillH} = 12 dp above the nav bar ($bottomLimit)")
    check(IslandMath.clampTop(-50f, pillH, sh, nav, margin) == 0f, "drag above the top: clamped to 0")
    // The low pill still sits in a window inside the screen, drawn inside it.
    case("dragged low (above the dock)", 300f, t2, 330f, pillH, home = false)
    // Card: below a high pill, above a low one, never past the bottom limit or above the status bar.
    val cardH = 188f * density
    val sb = 101
    val gap = 6f * density
    val hi = IslandMath.cardTop(2f, 2f + pillH, cardH, sb, sh, nav, margin, gap)
    check(hi == 2f + pillH + gap, "card below a pill at the top (top $hi)")
    val lo = IslandMath.cardTop(t2, t2 + pillH, cardH, sb, sh, nav, margin, gap)
    check(lo + cardH <= t2 - gap + 0.5f && lo >= sb, "card above a low pill (card $lo..${lo + cardH}, pill top $t2)")
    // The × target: bottom centre, above the nav bar, reachable by the pill's centre.
    val c = IslandMath.closeTarget(sw, sh, nav, density)
    check(c[0] == sw / 2f && c[1] < sh - nav && c[1] > sh * 0.6f, "close target at (${c[0]},${c[1]}) bottom centre above the nav bar")
    val tc = IslandMath.clampTop(c[1] - pillH / 2, pillH, sh, nav, margin)
    check(kotlin.math.abs(tc + pillH / 2 - c[1]) < 0.5f, "a pill can be centred on the close target (top $tc)")
    check(IslandMath.inMagnet(c[0] + 50f, c[1] - 60f, c[0], c[1], density), "magnet takes a pill 78 px off")
    check(!IslandMath.inMagnet(c[0], c[1] - 400f, c[0], c[1], density), "magnet ignores a pill 400 px above")
    check(!IslandMath.revealsClose(100f * density, density) && IslandMath.revealsClose(130f * density, density), "close target shows only past 120 dp of downward drag")
    // Flick up: fast and mostly upward.
    check(IslandMath.isFlingUp(0f, -4000f, density), "flick up at 4000 px/s is a dismiss")
    check(!IslandMath.isFlingUp(0f, -1500f, density), "slow upward drag (1500 px/s) is not")
    check(!IslandMath.isFlingUp(5000f, -3500f, density), "sideways throw is not")
    check(!IslandMath.isFlingUp(0f, 4000f, density), "downward flick is not")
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
    lowChecks(pillH)
    if (failures > 0) {
        println("$failures island math check(s) failed")
        exitProcess(1)
    }
    println("island math: all checks passed")
}

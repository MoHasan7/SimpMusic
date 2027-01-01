// CI: the Desktop player bar placement (PillPlacement.kt): default centre, snaps, clamps, round trip.
import com.maxrave.simpmusic.fix.pill.PillPlacement
import com.maxrave.simpmusic.fix.pill.PillPlacement.Anchor

private var failures = 0

private fun check(
    what: String,
    ok: Boolean,
) {
    println((if (ok) "ok   " else "FAIL ") + what)
    if (!ok) failures++
}

fun main() {
    val d = 1.5f
    val (x, y) = PillPlacement.place(PillPlacement.DEFAULT, 1500, 900, 500, 90, d)
    check("default is centred horizontally (x=$x)", x == 500)
    check("default sits on the bottom edge (y=$y)", y == 810)
    // Window narrower than the pill: centred, never throws.
    val (nx, _) = PillPlacement.place(PillPlacement.DEFAULT, 300, 200, 500, 90, d)
    check("narrow window centres the pill", nx == -100)
    // Drop near the centre snaps to CENTRE.
    check("drop near centre snaps", PillPlacement.drop(510, 700, 1500, 900, 500, 90, d).anchor == Anchor.CENTRE)
    check("drop near left snaps", PillPlacement.drop(20, 700, 1500, 900, 500, 90, d).anchor == Anchor.LEFT)
    check("drop near right snaps", PillPlacement.drop(985, 700, 1500, 900, 500, 90, d).anchor == Anchor.RIGHT)
    val free = PillPlacement.drop(200, 300, 1500, 900, 500, 90, d)
    check("free drop keeps its spot (${free.anchor})", free.anchor == Anchor.FREE)
    val (fx, fy) = PillPlacement.place(free, 1500, 900, 500, 90, d)
    check("free spot round-trips ($fx,$fy)", kotlin.math.abs(fx - 200) <= 1 && kotlin.math.abs(fy - 300) <= 1)
    // Resize: stays inside.
    val (rx, ry) = PillPlacement.place(PillPlacement.Spot(Anchor.FREE, 0.95f, 2000f), 800, 600, 500, 90, d)
    check("clamped into a smaller window ($rx,$ry)", rx in 12..(800 - 500 - 12) && ry in 12..(600 - 90))
    val (a, xs, b) = PillPlacement.encode(free)
    val back = PillPlacement.parse(a, xs, b)
    check("encode/parse round trip", back.anchor == free.anchor && kotlin.math.abs(back.xFrac - free.xFrac) < 0.001f && kotlin.math.abs(back.bottomDp - free.bottomDp) < 0.2f)
    check("garbage parses to default", PillPlacement.parse("??", "x", null) == PillPlacement.DEFAULT)
    if (failures > 0) {
        println("$failures check(s) failed")
        kotlin.system.exitProcess(1)
    }
    println("player bar placement: all good")
}

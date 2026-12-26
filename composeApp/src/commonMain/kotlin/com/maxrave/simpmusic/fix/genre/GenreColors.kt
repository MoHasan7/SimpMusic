/*
 * SimpMusic Fix - a personal build of SimpMusic (GPL-3.0).
 */

package com.maxrave.simpmusic.fix.genre

import androidx.compose.ui.graphics.Color

/**
 * A stable colour per genre: the genre id is hashed into a small palette of muted tones that read
 * on the app's dark surfaces, so #pop is always the same colour wherever it is drawn.
 */
object GenreColors {
    private val palette =
        listOf(
            Color(0xFFEF9A9A), // rose
            Color(0xFFF48FB1), // pink
            Color(0xFFCE93D8), // orchid
            Color(0xFFB39DDB), // lavender
            Color(0xFF9FA8DA), // periwinkle
            Color(0xFF90CAF9), // sky
            Color(0xFF80DEEA), // aqua
            Color(0xFF80CBC4), // teal
            Color(0xFFA5D6A7), // sage
            Color(0xFFC5E1A5), // lime
            Color(0xFFFFE082), // honey
            Color(0xFFFFCC80), // apricot
            Color(0xFFFFAB91), // coral
            Color(0xFFBCAAA4), // taupe
        )

    fun of(key: String): Color {
        // FNV-1a, so the colour does not depend on any platform's hashCode.
        var hash = 0x811C9DC5.toInt()
        for (c in key) {
            hash = hash xor c.code
            hash *= 0x01000193
        }
        return palette[(hash and 0x7fffffff) % palette.size]
    }

    /** "R&B / Soul" -> "#rnbsoul"; keeps letters and digits of any script. */
    fun hashtag(label: String): String {
        val compact =
            label
                .lowercase()
                .replace("&", "n")
                .filter { it.isLetterOrDigit() }
        return "#" + compact.ifEmpty { label.lowercase().replace(" ", "") }
    }
}

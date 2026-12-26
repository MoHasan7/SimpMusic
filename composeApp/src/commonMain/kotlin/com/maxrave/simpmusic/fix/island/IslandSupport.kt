/*
 * SimpMusic Fix - a personal build of SimpMusic (GPL-3.0).
 */

package com.maxrave.simpmusic.fix.island

/** SimpMusic Fix: the in-app Dynamic Island's platform side. Only Android draws one. */
expect object IslandSupport {
    /** Whether this platform can show the island at all. */
    val available: Boolean

    /** Whether "Display over other apps" is granted. */
    fun canDrawOverlays(): Boolean

    /** Opens the system screen that grants "Display over other apps" for this app. */
    fun requestOverlayPermission()
}

/** The DataStore key of the Settings toggle ("TRUE" / "FALSE"). */
const val ISLAND_PREF_KEY = "fix_dynamic_island"

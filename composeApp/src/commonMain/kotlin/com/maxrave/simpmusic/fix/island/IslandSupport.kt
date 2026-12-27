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

    /** Whether SimpMusic Fix's island accessibility service is turned on and running. */
    fun accessibilityHostOn(): Boolean

    /** Opens Android's Accessibility settings, where the island service is turned on. */
    fun openAccessibilitySettings()

    /** While true the island shows a calibration ring over the camera hole, even in the app. */
    fun setCalibrating(on: Boolean)

    /** A one-line description of the camera hole Android reports, for the calibration screen. */
    fun describeHole(): String
}

/** The DataStore key of the Settings toggle ("TRUE" / "FALSE"). */
const val ISLAND_PREF_KEY = "fix_dynamic_island"

/**
 * Where the island sits. Unset means automatic: around the camera on a phone with a small
 * punch-hole at the top (OnePlus 8), centre otherwise.
 */
const val ISLAND_POSITION_KEY = "fix_island_position"
const val ISLAND_POSITION_CENTRE = "CENTRE"
const val ISLAND_POSITION_CAMERA = "CAMERA"
const val ISLAND_POSITION_BELOW = "BELOW"

/** Calibration (Settings › Dynamic Island › Calibrate): offsets and size in tenths of a dp, as text. */
const val ISLAND_CAL_X_KEY = "fix_island_cal_x"
const val ISLAND_CAL_Y_KEY = "fix_island_cal_y"
const val ISLAND_CAL_SIZE_KEY = "fix_island_cal_size"

/** The pill's corner as a percentage of fully round (100), as text. */
const val ISLAND_CAL_CORNER_KEY = "fix_island_cal_corner"

/** Whether the compact island shows the current synced lyric line ("FALSE" turns it off; on when unset). */
const val ISLAND_LYRICS_KEY = "fix_island_lyrics"

/*
 * SimpMusic Fix - a personal build of SimpMusic (GPL-3.0).
 */

package com.maxrave.simpmusic.fix.storage

/** SimpMusic Fix: desktop-only actions the shared Settings screen can call (set by the Windows app at start). */
object FixDesktopHooks {
    /** One line: where the data is now and how much room that drive has. */
    var dataFolderInfo: (() -> String)? = null

    /** Opens a folder picker; the choice applies from the next start. Returns a message to show, or null. */
    var chooseDataFolder: (() -> String?)? = null

    /** Back to the default rule (next to the app when it isn't on C:, else the user profile). */
    var defaultDataFolder: (() -> String?)? = null

    /** Restarts the app (to move the data now). */
    var restart: (() -> Unit)? = null

    /** Puts the desktop island back at the top centre of the main screen. */
    var resetIsland: (() -> Unit)? = null
}

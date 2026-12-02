package dev.sudharsana.babbleflow

import android.content.SharedPreferences

/** Where the voice keyboard sits in portrait: full width, or narrowed to one side for one handed use. */
internal enum class KeyboardDock(val wire: String) {
    CENTER("center"), LEFT("left"), RIGHT("right");

    /** The other side, used by the "move to the other side" button. A centred keyboard has none. */
    val opposite: KeyboardDock get() = when (this) { LEFT -> RIGHT; RIGHT -> LEFT; CENTER -> CENTER }

    companion object {
        const val PREF = "voice_keyboard_dock"
        /** Share of the screen width a docked keyboard uses. */
        const val DOCKED_WIDTH = 0.8f

        /** Unknown or missing values mean [CENTER], so a newer or damaged setting never hides the keyboard. */
        fun parse(wire: String?): KeyboardDock = entries.firstOrNull { it.wire == wire } ?: CENTER
        fun read(prefs: SharedPreferences): KeyboardDock = parse(prefs.getString(PREF, null))
        fun write(prefs: SharedPreferences, dock: KeyboardDock) { prefs.edit().putString(PREF, dock.wire).apply() }
    }
}

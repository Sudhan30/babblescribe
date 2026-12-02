package dev.sudharsana.babbleflow

import android.content.Context
import android.content.SharedPreferences

/** The single SharedPreferences file holding every app setting. Backups map preferences by key, never by file name. */
object Prefs {
    const val FILE = "babbleflow"

    /** The Accessibility disclosure version the user last agreed to. 0 means never. */
    const val A11Y_DISCLOSURE_VERSION = "a11y_disclosure_accepted_version"
}

internal fun Context.appPrefs(): SharedPreferences = getSharedPreferences(Prefs.FILE, Context.MODE_PRIVATE)

package dev.sudharsana.babbleflow

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat

/**
 * The one rule for asking Android 13+ for the notification permission. Progress, ready and failure notices all depend on it, and a user who only
 * shares voice notes or uses a cloud key may never grant the microphone, so it is asked at the moment a notice first matters (a take starts, a
 * share starts) and not only after the microphone. It is asked once: the flag is kept even when the user says no, so a denial is respected and
 * the app never asks again on its own.
 */
internal object NotificationAsk {
    const val KEY = "asked_recording_notifications"

    /** True when this phone needs the permission, it is not granted, and the user has not been asked yet. */
    fun needed(c: Context): Boolean =
        Build.VERSION.SDK_INT >= 33 && !c.appPrefs().getBoolean(KEY, false) &&
            ContextCompat.checkSelfPermission(c, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED

    /** Returns true exactly once per install when the caller should show the system dialog now, and records that it was shown. */
    fun consume(c: Context): Boolean {
        if (!needed(c)) return false
        c.appPrefs().edit().putBoolean(KEY, true).apply()
        return true
    }
}

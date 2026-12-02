package dev.sudharsana.babbleflow

import android.content.SharedPreferences

/**
 * One flag per on phone speed change (onphone-speed, Switch G8), in the style of [MeetingFlags]. All are true except [reusePrompt], which is true in debug builds only. Tests and debug builds can set them;
 * a release build never changes them. Each change reads both the user switch ([enabled]) and its own flag where it runs.
 */
internal object SpeedFlags {
    /** Start loading the speech model while the user talks (S2a). */
    @Volatile var preload = true
    /** Use more cores for the speech model (S2b). */
    @Volatile var cores = true
    /** Warm up the polishing engine during the recording (S3a). */
    @Volatile var warmUp = true
    /** Reuse the polishing instructions between requests (S3b). Debug builds only until the phone measurements say it is a win on both processors; a release build never turns it on. */
    @Volatile var reusePrompt = BuildConfig.DEBUG

    const val PREF = "speed_on_phone"
    /** The Settings switch "Speed up on-phone processing". On by default; turning it off restores the earlier behaviour on the next take. */
    fun enabled(prefs: SharedPreferences): Boolean = prefs.getBoolean(PREF, true)
}

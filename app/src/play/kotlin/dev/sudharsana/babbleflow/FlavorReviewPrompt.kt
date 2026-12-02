package dev.sudharsana.babbleflow

import android.app.Activity
import android.content.Context
import android.content.SharedPreferences
import com.google.android.play.core.review.ReviewManagerFactory

internal fun flavorReviewPrompt(): ReviewPrompt = PlayReviewPrompt

/**
 * Google Play's In-App Review. Google decides whether anything is shown and handles the review; the app learns nothing back
 * and sends nothing itself. The app keeps only a count, a last error time and a "requested" flag on the phone.
 */
internal object PlayReviewPrompt : ReviewPrompt {
    const val COUNT = "review_success_count"
    const val REQUESTED = "review_requested"
    const val LAST_ERROR = "review_last_error_ms"

    private fun prefs(c: Context): SharedPreferences = c.appPrefs()

    override fun dictationFinished(context: Context, producedText: Boolean, privateTake: Boolean) {
        if (!ReviewGate.counts(producedText, privateTake)) return
        val p = prefs(context)
        p.edit().putInt(COUNT, (p.getInt(COUNT, 0) + 1).coerceAtMost(ReviewGate.MIN_SUCCESSES)).apply()
    }

    override fun dictationFailed(context: Context) {
        prefs(context).edit().putLong(LAST_ERROR, System.currentTimeMillis()).apply()
    }

    override fun maybeAsk(activity: Activity, state: StudioState) {
        val installedAt = runCatching { activity.packageManager.getPackageInfo(activity.packageName, 0).firstInstallTime }.getOrDefault(Long.MAX_VALUE)
        maybeAskAt(activity, state, installedAt, System.currentTimeMillis())
    }

    /** [maybeAsk] with the install time and the clock given, so a test can age the install. */
    internal fun maybeAskAt(activity: Activity, state: StudioState, installedAt: Long, now: Long, phaseNow: () -> StudioPhase? = ::currentPhase) {
        val p = prefs(activity)
        if (!ReviewGate.shouldAsk(p.getInt(COUNT, 0), p.getBoolean(REQUESTED, false), installedAt, p.getLong(LAST_ERROR, 0L), now, state.phase,
                state.privateSession || state.takePrivate, state.ephemeral, PhoneOnly.isOn(activity))) return
        // Marked before asking: one request per install, whatever Google then decides to show.
        p.edit().putBoolean(REQUESTED, true).commit()
        runCatching {
            val manager = ReviewManagerFactory.create(activity)
            manager.requestReviewFlow().addOnCompleteListener { request ->
                if (request.isSuccessful) launchIfStillDue(activity, phaseNow) { manager.launchReviewFlow(activity, request.result) }
            }
        }
    }

    /** The request answers a moment later. Launch only if the app is still in front and the recorder is still idle or showing a result. */
    internal fun launchIfStillDue(activity: Activity, phaseNow: () -> StudioPhase?, launch: () -> Unit) {
        val resumed = !activity.isFinishing && !activity.isDestroyed &&
            (activity as? androidx.lifecycle.LifecycleOwner)?.lifecycle?.currentState?.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED) == true
        if (ReviewGate.mayLaunch(resumed, phaseNow())) runCatching { launch() }
    }

    private fun currentPhase(): StudioPhase? = RecordingRuntime.peek()?.state?.value?.phase
}

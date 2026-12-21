package dev.sudharsana.babbleflow

import android.app.Activity
import android.content.Context
import android.content.SharedPreferences
import com.google.android.play.core.review.ReviewManager
import com.google.android.play.core.review.ReviewManagerFactory

internal fun flavorReviewPrompt(): ReviewPrompt = PlayReviewPrompt

/**
 * Google Play's In-App Review. Google decides whether anything is shown and handles the review; the app learns nothing back
 * and sends nothing itself. The app keeps only a count, a last error time and a "requested" flag on the phone.
 * The flag is set only when Google has answered with a flow that is about to be launched, so a failed request does not spend the
 * one ask: a later resume tries again, at most once per [PlayReviewPrompt.RETRY_MS] and never two at once.
 */
internal object PlayReviewPrompt : ReviewPrompt {
    const val COUNT = "review_success_count"
    const val REQUESTED = "review_requested"
    const val LAST_ERROR = "review_last_error_ms"
    const val RETRY_MS = 60L * 60 * 1000

    /** Where the review manager comes from; a test puts a fake here. */
    internal var managerFor: (Activity) -> ReviewManager = { ReviewManagerFactory.create(it) }

    // In memory on purpose: nothing more is stored on the phone, and a new process is at most one more try.
    private var inFlight = false
    private var lastTryMs: Long? = null

    internal fun resetForTest() {
        inFlight = false
        lastTryMs = null
        managerFor = { ReviewManagerFactory.create(it) }
    }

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
        if (inFlight || lastTryMs?.let { now - it in 0 until RETRY_MS } == true) return
        inFlight = true
        lastTryMs = now
        runCatching {
            val manager = managerFor(activity)
            manager.requestReviewFlow().addOnCompleteListener { request ->
                inFlight = false
                if (request.isSuccessful) launchIfStillDue(activity, phaseNow) {
                    // Marked just before launching: one ask per install, whatever Google then decides to show.
                    p.edit().putBoolean(REQUESTED, true).commit()
                    manager.launchReviewFlow(activity, request.result)
                }
            }
        }.onFailure { inFlight = false }
    }

    /** The request answers a moment later. Launch only if the app is still in front and the recorder is still idle or showing a result. */
    internal fun launchIfStillDue(activity: Activity, phaseNow: () -> StudioPhase?, launch: () -> Unit) {
        val resumed = !activity.isFinishing && !activity.isDestroyed &&
            (activity as? androidx.lifecycle.LifecycleOwner)?.lifecycle?.currentState?.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED) == true
        if (ReviewGate.mayLaunch(resumed, phaseNow())) runCatching { launch() }
    }

    // No session means nothing is recording or processing.
    private fun currentPhase(): StudioPhase? = RecordingRuntime.peek()?.state?.value?.phase ?: StudioPhase.IDLE
}

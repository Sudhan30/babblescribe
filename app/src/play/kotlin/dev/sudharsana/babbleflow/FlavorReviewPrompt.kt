package dev.sudharsana.babbleflow

import android.app.Activity
import android.content.Context
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import com.google.android.play.core.review.ReviewManager
import com.google.android.play.core.review.ReviewManagerFactory
import java.lang.ref.WeakReference
import java.util.concurrent.Executor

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

    /** A request Google has not answered for this long no longer blocks a new one. */
    const val EXPIRE_MS = 24L * 60 * 60 * 1000

    private val defaultManager: (Context) -> ReviewManager = { ReviewManagerFactory.create(it) }
    private val defaultBackground = Executor { Thread(it, "babblescribe-review-check").start() }

    /** Where the review manager comes from; a test puts a fake here. It is given the application context, so it holds no screen. */
    internal var managerFor = defaultManager
    /** Where the recording list is read on a cold start; a test runs it in place. */
    internal var background = defaultBackground

    // In memory on purpose: nothing more is stored on the phone, and a new process is at most one more try.
    private var coldStart = true
    private var pendingSinceMs: Long? = null
    private var attempt = 0
    private var lastTryMs: Long? = null

    internal fun resetForTest() {
        coldStart = true
        pendingSinceMs = null
        attempt++
        lastTryMs = null
        managerFor = defaultManager
        background = defaultBackground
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
        // The first call of a process is the cold start, used up whether or not anything is asked.
        val cold = coldStart
        coldStart = false
        val p = prefs(activity)
        if (!ReviewGate.shouldAsk(p.getInt(COUNT, 0), p.getBoolean(REQUESTED, false), installedAt, p.getLong(LAST_ERROR, 0L), now, state.phase,
                state.privateSession || state.takePrivate, state.ephemeral, PhoneOnly.isOn(activity))) return
        if (pendingSinceMs?.let { now - it in 0 until EXPIRE_MS } == true || lastTryMs?.let { now - it in 0 until RETRY_MS } == true) return
        val mine = ++attempt
        pendingSinceMs = now
        // Neither the check nor Google's task may keep the screen alive.
        val screen = WeakReference(activity)
        val app = activity.applicationContext
        if (!cold) return request(mine, screen, app, now, phaseNow)
        // After a crash the app offers to continue what was cut short; no rating prompt goes over that. The list is read off the main thread.
        background.execute {
            val cutShort = recordingCutShort(app)
            Handler(Looper.getMainLooper()).post {
                if (mine != attempt) return@post
                if (cutShort) pendingSinceMs = null else request(mine, screen, app, now, phaseNow)
            }
        }
    }

    private fun recordingCutShort(app: Context): Boolean =
        runCatching { VoiceRecordingStore.get(app).readableEntries().any { it.status in CUT_SHORT } }.getOrDefault(false)

    private val CUT_SHORT = setOf("recording", "interrupted", "transcribing")

    private fun request(mine: Int, screen: WeakReference<Activity>, app: Context, now: Long, phaseNow: () -> StudioPhase?) {
        lastTryMs = now
        runCatching {
            val manager = managerFor(app)
            manager.requestReviewFlow().addOnCompleteListener { answer ->
                // An answer to a request that expired is ignored.
                if (mine != attempt) return@addOnCompleteListener
                pendingSinceMs = null
                val activity = screen.get() ?: return@addOnCompleteListener
                if (answer.isSuccessful) launchIfStillDue(activity, phaseNow) {
                    // Marked just before launching: one ask per install, whatever Google then decides to show.
                    prefs(activity).edit().putBoolean(REQUESTED, true).commit()
                    manager.launchReviewFlow(activity, answer.result)
                }
            }
        }.onFailure { pendingSinceMs = null }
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

package dev.sudharsana.babbleflow

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.robolectric.Shadows.shadowOf
import org.robolectric.Robolectric
import org.junit.Assert.assertNull
import com.google.android.play.core.review.testing.FakeReviewManager
import com.google.android.play.core.review.ReviewManager
import com.google.android.play.core.review.ReviewInfo
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.tasks.TaskCompletionSource
import com.google.android.gms.tasks.Task
import androidx.appcompat.app.AppCompatActivity
import android.os.Looper
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** The counting and gating rules of the Play rating prompt. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ReviewGateTest {
    private val day = 24L * 60 * 60 * 1000
    private val now = 100 * day
    private fun ask(successes: Int = 10, requested: Boolean = false, installedAt: Long = now - 2 * day, lastError: Long = 0L, phase: StudioPhase = StudioPhase.IDLE,
        privateSession: Boolean = false, ephemeral: Boolean = false, phoneOnly: Boolean = false) =
        ReviewGate.shouldAsk(successes, requested, installedAt, lastError, now, phase, privateSession, ephemeral, phoneOnly)

    @Test fun `only a take with text that is not private counts`() {
        assertTrue(ReviewGate.counts(producedText = true, privateTake = false))
        assertFalse(ReviewGate.counts(producedText = false, privateTake = false))
        assertFalse(ReviewGate.counts(producedText = true, privateTake = true))
    }

    @Test fun `asks after ten dictations and not before`() {
        assertTrue(ask(10)); assertTrue(ask(11)); assertFalse(ask(9)); assertFalse(ask(0))
    }

    @Test fun `never asks twice`() = assertFalse(ask(requested = true))

    @Test fun `never on the first day of use`() {
        assertFalse(ask(installedAt = now - day + 1)); assertTrue(ask(installedAt = now - day))
    }

    @Test fun `only when idle or showing a result, never while recording or processing or in an error`() {
        assertTrue(ask(phase = StudioPhase.IDLE)); assertTrue(ask(phase = StudioPhase.READY))
        assertFalse(ask(phase = StudioPhase.RECORDING)); assertFalse(ask(phase = StudioPhase.PROCESSING)); assertFalse(ask(phase = StudioPhase.ERROR))
    }

    @Test fun `not for an hour after an error`() {
        assertFalse(ask(lastError = now - 1)); assertFalse(ask(lastError = now - ReviewGate.ERROR_QUIET_MS + 1))
        assertTrue(ask(lastError = now - ReviewGate.ERROR_QUIET_MS)); assertTrue(ask(lastError = 0L))
    }

    @Test fun `never over a private session or a private field result or while On this phone only is on`() {
        assertFalse(ask(privateSession = true)); assertFalse(ask(ephemeral = true)); assertFalse(ask(phoneOnly = true))
    }

    @Test fun `at launch time the app must be in front and the recorder idle or showing a result`() {
        assertTrue(ReviewGate.mayLaunch(true, StudioPhase.IDLE)); assertTrue(ReviewGate.mayLaunch(true, StudioPhase.READY))
        assertFalse(ReviewGate.mayLaunch(false, StudioPhase.IDLE))
        assertFalse(ReviewGate.mayLaunch(true, StudioPhase.RECORDING)); assertFalse(ReviewGate.mayLaunch(true, StudioPhase.PROCESSING))
        assertFalse(ReviewGate.mayLaunch(true, StudioPhase.ERROR)); assertFalse(ReviewGate.mayLaunch(true, null))
    }

    @Test fun `a take that starts before Play's answer arrives stops the launch`() {
        val activity = org.robolectric.Robolectric.buildActivity(androidx.appcompat.app.AppCompatActivity::class.java).setup().get()
        var launched = 0
        PlayReviewPrompt.launchIfStillDue(activity, { StudioPhase.IDLE }) { launched++ }
        assertEquals("idle and resumed launches", 1, launched)
        PlayReviewPrompt.launchIfStillDue(activity, { StudioPhase.RECORDING }) { launched++ }
        assertEquals("recording: no launch", 1, launched)
        val paused = org.robolectric.Robolectric.buildActivity(androidx.appcompat.app.AppCompatActivity::class.java).setup().pause().get()
        PlayReviewPrompt.launchIfStillDue(paused, { StudioPhase.IDLE }) { launched++ }
        assertEquals("not resumed: no launch", 1, launched)
    }

    private val app get() = RuntimeEnvironment.getApplication()
    @Before fun clear() { app.appPrefs().edit().clear().commit(); PlayReviewPrompt.resetForTest(); PlayReviewPrompt.background = java.util.concurrent.Executor { it.run() }; RecordingRuntime.installForTest(null) }
    @org.junit.After fun reset() { PlayReviewPrompt.resetForTest(); RecordingRuntime.installForTest(null); VoiceRecordingStore.resetForTest() }
    private fun count() = app.appPrefs().getInt("review_success_count", 0)

    @Test fun `the prompt counts finished dictations by the rule and stores an error time`() {
        val prompt = flavorReviewPrompt()
        prompt.dictationFinished(app, producedText = true, privateTake = false)
        prompt.dictationFinished(app, producedText = true, privateTake = true)
        prompt.dictationFinished(app, producedText = false, privateTake = false)
        assertEquals(1, count())
        repeat(20) { prompt.dictationFinished(app, producedText = true, privateTake = false) }
        assertEquals("the count stops at the threshold", ReviewGate.MIN_SUCCESSES, count())
        assertEquals(0L, app.appPrefs().getLong("review_last_error_ms", 0L))
        prompt.dictationFailed(app)
        assertTrue(app.appPrefs().getLong("review_last_error_ms", 0L) > 0L)
    }

    private val requested get() = app.appPrefs().getBoolean("review_requested", false)
    private fun idle() = shadowOf(Looper.getMainLooper()).idle()
    private fun earnAsk() = repeat(10) { PlayReviewPrompt.dictationFinished(app, true, false) }
    private fun activity() = Robolectric.buildActivity(AppCompatActivity::class.java).setup().get()
    private fun PlayReviewPrompt.ask(a: AppCompatActivity, at: Long, state: StudioState = StudioState(), phase: () -> StudioPhase? = { StudioPhase.IDLE }) {
        maybeAskAt(a, state, installedAt = now - 3 * day, now = at, phaseNow = phase)
        idle()
    }

    @Test fun `nothing is requested while busy, private or on the first day`() {
        val manager = FakeManager(app).also { m -> PlayReviewPrompt.managerFor = { m } }
        earnAsk()
        val a = activity()
        PlayReviewPrompt.maybeAskAt(a, StudioState(), installedAt = now - 1000, now = now)
        PlayReviewPrompt.ask(a, now, StudioState(phase = StudioPhase.RECORDING))
        PlayReviewPrompt.ask(a, now, StudioState(privateSession = true))
        assertEquals(0, manager.requests)
        assertFalse(requested)
    }

    @Test fun `a successful request is marked, launched and never made again`() {
        val manager = FakeManager(app).also { m -> PlayReviewPrompt.managerFor = { m } }
        earnAsk()
        val a = activity()
        PlayReviewPrompt.ask(a, now)
        assertTrue(requested); assertEquals(1, manager.launches)
        PlayReviewPrompt.ask(a, now + 10 * day)
        assertEquals(1, manager.requests)
    }

    @Test fun `a failed request is not marked and is tried again only after the wait`() {
        val manager = FakeManager(app).also { m -> PlayReviewPrompt.managerFor = { m } }
        manager.fail = true
        earnAsk()
        val a = activity()
        PlayReviewPrompt.ask(a, now)
        assertFalse(requested); assertEquals(1, manager.requests); assertEquals(0, manager.launches)
        PlayReviewPrompt.ask(a, now + PlayReviewPrompt.RETRY_MS - 1)
        assertEquals("too soon", 1, manager.requests)
        manager.fail = false
        PlayReviewPrompt.ask(a, now + PlayReviewPrompt.RETRY_MS)
        assertEquals(2, manager.requests); assertEquals(1, manager.launches); assertTrue(requested)
    }

    @Test fun `no second request while one is unanswered`() {
        val manager = FakeManager(app).also { m -> PlayReviewPrompt.managerFor = { m } }
        manager.pending = TaskCompletionSource<ReviewInfo>()
        earnAsk()
        val a = activity()
        PlayReviewPrompt.ask(a, now)
        PlayReviewPrompt.ask(a, now + 2 * PlayReviewPrompt.RETRY_MS)
        assertEquals(1, manager.requests)
        assertFalse(requested)
    }

    @Test fun `an unanswered request expires after a day and its late answer is ignored`() {
        val manager = FakeManager(app).also { m -> PlayReviewPrompt.managerFor = { m } }
        val first = TaskCompletionSource<ReviewInfo>()
        manager.pending = first
        earnAsk()
        val a = activity()
        PlayReviewPrompt.ask(a, now)
        PlayReviewPrompt.ask(a, now + PlayReviewPrompt.EXPIRE_MS - 1)
        assertEquals("still waiting", 1, manager.requests)
        val second = TaskCompletionSource<ReviewInfo>()
        manager.pending = second
        PlayReviewPrompt.ask(a, now + PlayReviewPrompt.EXPIRE_MS)
        assertEquals(2, manager.requests)
        first.setResult(FakeReviewManager(app).requestReviewFlow().result); idle()
        assertEquals(0, manager.launches); assertFalse(requested)
        second.setResult(FakeReviewManager(app).requestReviewFlow().result); idle()
        assertEquals(1, manager.launches); assertTrue(requested)
    }

    private fun recordingLeft(status: String) {
        val key = javax.crypto.KeyGenerator.getInstance("AES").generateKey()
        val store = VoiceRecordingStore.createForTest(java.io.File(app.cacheDir, "review-voices-${java.util.UUID.randomUUID()}"), AesHistoryCipher { key })
        store.modify(store.create("cut", 16000).id) { it.copy(status = status) }
    }

    @Test fun `a cold start asks nothing while a recording was cut short, a later resume does`() {
        for (status in listOf("recording", "interrupted", "transcribing")) {
            clear()
            val manager = FakeManager(app).also { m -> PlayReviewPrompt.managerFor = { m } }
            recordingLeft(status)
            earnAsk()
            val a = activity()
            PlayReviewPrompt.ask(a, now)
            assertEquals(status, 0, manager.requests); assertFalse(status, requested)
            PlayReviewPrompt.ask(a, now + 1)
            assertEquals(status, 1, manager.requests)
        }
    }

    @Test fun `a finished recording does not hold the cold start ask back`() {
        val manager = FakeManager(app).also { m -> PlayReviewPrompt.managerFor = { m } }
        recordingLeft("saved")
        earnAsk()
        PlayReviewPrompt.ask(activity(), now)
        assertEquals(1, manager.requests)
    }

    @Test fun `an answer that arrives when a take has started does not spend the ask`() {
        val manager = FakeManager(app).also { m -> PlayReviewPrompt.managerFor = { m } }
        earnAsk()
        PlayReviewPrompt.ask(activity(), now, phase = { StudioPhase.RECORDING })
        assertEquals(0, manager.launches)
        assertFalse(requested)
    }

    @Test fun `a cold start asks although no session exists yet`() {
        val manager = FakeManager(app).also { m -> PlayReviewPrompt.managerFor = { m } }
        earnAsk()
        runCatching { androidx.work.WorkManager.initialize(app, androidx.work.Configuration.Builder().build()) }
        // The install has to be a day old.
        shadowOf(app.packageManager).getInternalMutablePackageInfo(app.packageName).firstInstallTime = 0L
        assertNull(RecordingRuntime.peek())
        Robolectric.buildActivity(MainActivity::class.java).create().start().resume()
        idle()
        assertEquals(1, manager.requests)
        assertEquals(1, manager.launches)
    }
}

internal class FakeManager(context: android.content.Context) : ReviewManager {
    private val real = FakeReviewManager(context)
    var requests = 0
    var launches = 0
    var fail = false
    var pending: TaskCompletionSource<ReviewInfo>? = null
    override fun requestReviewFlow(): Task<ReviewInfo> {
        requests++
        pending?.let { return it.task }
        return if (fail) Tasks.forException(java.io.IOException("offline")) else real.requestReviewFlow()
    }
    override fun launchReviewFlow(activity: android.app.Activity, info: ReviewInfo): Task<Void> {
        launches++
        return Tasks.forResult(null)
    }
}

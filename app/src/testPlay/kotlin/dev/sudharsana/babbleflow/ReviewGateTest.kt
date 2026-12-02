package dev.sudharsana.babbleflow

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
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
    @Before fun clear() { app.appPrefs().edit().clear().commit() }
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

    @Test fun `a request is marked at once so it is made once, and never while busy or on the first day`() {
        val prompt = PlayReviewPrompt
        repeat(10) { prompt.dictationFinished(app, true, false) }
        val activity = org.robolectric.Robolectric.buildActivity(androidx.activity.ComponentActivity::class.java).setup().get()
        val requested = { app.appPrefs().getBoolean("review_requested", false) }
        prompt.maybeAskAt(activity, StudioState(phase = StudioPhase.IDLE), installedAt = now - 1000, now = now)
        assertFalse("first day", requested())
        prompt.maybeAskAt(activity, StudioState(phase = StudioPhase.RECORDING), installedAt = now - 3 * day, now = now)
        assertFalse("busy", requested())
        prompt.maybeAskAt(activity, StudioState(phase = StudioPhase.IDLE, privateSession = true), installedAt = now - 3 * day, now = now)
        assertFalse("private session", requested())
        prompt.maybeAskAt(activity, StudioState(phase = StudioPhase.IDLE), installedAt = now - 3 * day, now = now)
        assertTrue("asked", requested())
    }
}

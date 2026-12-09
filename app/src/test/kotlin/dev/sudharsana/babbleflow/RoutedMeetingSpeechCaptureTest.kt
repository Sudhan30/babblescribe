package dev.sudharsana.babbleflow

import android.os.PowerManager
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowPowerManager
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration

/**
 * The production wiring of [RoutedMeetingSpeech.capture]: every other meeting test builds the speech flow with an opener of its own, so a capture that
 * passed the default opener (which opens nothing) would leave them all green while real passes went back to loading the model for every part.
 * This one runs the real capture on a saved flow whose first step is This phone. The fixture model is an empty file, so nothing decodes; what is read is
 * the wake lock the model session takes, which exists only when the real opener ran with the meeting tag and cap.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RoutedMeetingSpeechCaptureTest {
    private val c get() = RuntimeEnvironment.getApplication()
    private val support by lazy { BilingualTestState(c) }

    @Before fun setUp() {
        support.setUp()
        ModelFixtures.install(c, ModelFixtures.PARAKEET_06B)
        c.appPrefs().edit().putString("model_name", ModelFixtures.PARAKEET_06B).putStringSet(TranscriptionLanguages.PREF_KEY, setOf("en")).commit()
        SpeechFlows.save(c, SpeechFlow(2, listOf(FlowStep(PHONE_TARGET, addedAt = 0, id = "phone", model = ModelFixtures.PARAKEET_06B))))
    }
    @After fun tearDown() = support.tearDown()

    @Test fun `the captured flow opens the phone model session with the meeting tag and the six hour cap, and gives it back on close`() {
        val speech = RoutedMeetingSpeech.capture(c, "en")
        assertEquals("the saved flow's first step is This phone", listOf("This phone"), speech.steps.map { it.name })
        runBlocking { speech.part(ByteArray(32_000) { if (it % 2 == 0) 0 else 8 }, 0, true, Subset.TIMED) }
        val lock: PowerManager.WakeLock = ShadowPowerManager.getLatestWakeLock()!!   // none means the capture opened no model session
        assertEquals(PartialWakeLock.MEETING_MODEL_TAG, shadowOf(lock).tag)
        assertTrue("held while the pass holds the model", lock.isHeld)
        // The cap is the meeting one: still held after the share import's 3 hours.
        ShadowSystemClock.advanceBy(Duration.ofHours(3).plusMinutes(1))
        assertTrue("held past 3 hours", lock.isHeld)
        speech.close()
        assertFalse("given back with the model when the pass closes the flow", lock.isHeld)
    }
}

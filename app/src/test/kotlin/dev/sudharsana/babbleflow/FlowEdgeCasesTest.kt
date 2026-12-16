package dev.sudharsana.babbleflow

import androidx.test.core.app.ApplicationProvider
import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** Deleting a connection while This phone is switched off, and Home after switching back to the phone (Neon E-003 and E-010). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class FlowEdgeCasesTest {
    private val c: Context = ApplicationProvider.getApplicationContext()
    private val prefs get() = c.appPrefs()
    @get:Rule val arm = ArmDeviceRule()
    private val groq = Connection("groq", "Groq", ConnectionKind.OPENAI_COMPATIBLE, "https://api.groq.com/openai/v1", allowNoKey = true, preset = "Groq")

    @Before fun reset() {
        prefs.edit().clear().commit()
        File(c.filesDir, "models").deleteRecursively()
    }

    private fun cloudOnlyWithPhoneOff() {
        Connections.save(c, groq, "")
        SpeechFlows.addToFlow(c, groq.id, "whisper-large-v3", "auto")
        val flow = SpeechFlows.load(c)
        SpeechFlows.save(c, flow.copy(steps = flow.steps.map { if (it.isPhone) it.copy(enabled = false) else it }))
        assertTrue(SpeechFlows.load(c).steps.any { it.isPhone && !it.enabled })
        assertTrue(SpeechFlows.load(c).steps.any { it.target == groq.id && it.enabled })
    }

    @Test fun `dropping the last enabled connection switches the disabled phone step back on without a second one`() {
        cloudOnlyWithPhoneOff()
        SpeechFlows.dropTarget(c, groq.id)
        val steps = SpeechFlows.load(c).steps
        assertEquals(1, steps.size)
        assertTrue(steps.single().isPhone && steps.single().enabled)
    }

    @Test fun `removing the connection works end to end when This phone is switched off`() {
        cloudOnlyWithPhoneOff()
        Connections.remove(c, Connections.get(c, groq.id)!!)
        assertNull(Connections.get(c, groq.id))
        assertEquals("", SecureKeyStorage.profileApiKey(c, groq.id))
        val steps = SpeechFlows.load(c).steps
        assertEquals(listOf(PHONE_TARGET), steps.map { it.target })
        assertTrue(steps.single().enabled)
    }

    private fun finishCloudFirstRun() {
        Connections.save(c, groq, "")
        FirstRun.choose(prefs, FirstRunChoice.CLOUD)
        assertTrue(FirstRun.completeSaved(prefs, FirstRunChoice.CLOUD))
        SpeechFlows.addToFlow(c, groq.id, "whisper-large-v3", "auto")
    }

    private fun home() = homeState(c, prefs, WeeklyScorecard(0, 0), StudioState(), "", emptyList(), microphone = true)

    @Test fun `Home asks for a phone model after the flow goes back to the phone first`() {
        finishCloudFirstRun()
        assertEquals(StepClass.CLOUD, SpeechFlows.choice(c).firstClass)
        val flow = SpeechFlows.load(c)
        SpeechFlows.save(c, flow.copy(steps = flow.steps.map { if (it.isPhone) it.copy(enabled = true) else it.copy(enabled = false) }))
        assertEquals(StepClass.PHONE, SpeechFlows.choice(c).firstClass)
        assertEquals(HomeStep.CHOOSE_MODEL, home().step)
    }

    @Test fun `Home asks for a phone model after every connection is deleted`() {
        finishCloudFirstRun()
        Connections.remove(c, Connections.get(c, groq.id)!!)
        assertEquals(StepClass.PHONE, SpeechFlows.choice(c).firstClass)
        assertEquals(HomeStep.CHOOSE_MODEL, home().step)
    }

    @Test fun `a cloud first run whose connection has not joined the flow asks for a phone model, because the flow is what runs`() {
        Connections.save(c, groq, "")
        FirstRun.choose(prefs, FirstRunChoice.CLOUD); FirstRun.completeSaved(prefs, FirstRunChoice.CLOUD)
        // Table row 24: a saved service that is not in the flow gets no audio.
        assertEquals(StepClass.PHONE, SpeechFlows.choice(c).firstClass)
        assertEquals(HomeStep.CHOOSE_MODEL, home().step)
    }
}

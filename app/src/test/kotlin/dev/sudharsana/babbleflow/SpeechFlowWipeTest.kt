package dev.sudharsana.babbleflow

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** Choosing a phone model must not wipe the flow, and a new provider on a fresh install must make Home ready. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SpeechFlowWipeTest {
    private val c: Context = ApplicationProvider.getApplicationContext()
    private val prefs get() = c.appPrefs()
    @get:Rule val arm = ArmDeviceRule()
    private val base = MODEL_CATALOG.first { it.archive == "sherpa-onnx-whisper-base" }

    @Before fun reset() {
        prefs.edit().clear().putBoolean("provider_profiles_migrated", true).commit()
        File(c.filesDir, "models").deleteRecursively()
        MODEL_CATALOG.forEach { ModelDownloader.delete(c, it) }
    }

    private fun speech(id: String) = ProviderProfile(id, "Connection $id", "speech", "transcription", "https://$id.example.com", "model-$id", allowNoKey = true)
    private fun step(target: String) = FlowStep(target, addedAt = 1, model = "model-$target")
    private fun saveFlow(vararg steps: FlowStep) = SpeechFlows.save(c, SpeechFlow(2, steps.toList()))
    private fun targets() = SpeechFlows.load(c).steps.map { it.target }
    private fun installBase() {
        ModelDownloader.modelDir(c, base).apply {
            mkdirs()
            File(this, "a-tokens.txt").writeText("a 0"); File(this, "a-encoder.int8.onnx").writeText("e"); File(this, "a-decoder.int8.onnx").writeText("d")
        }
        prefs.edit().putString("model_name", base.archive).commit()
    }
    private fun home() = homeState(c, prefs, WeeklyScorecard.calculate(emptyList()), StudioState(), "", emptyList(), microphone = true)

    // Bug A

    @Test fun `using a phone model keeps the server and cloud steps`() {
        c.saveConnection(speech("server")); c.saveConnection(speech("cloud"))
        saveFlow(step("server"), step("cloud"), FlowStep(PHONE_TARGET, addedAt = 0))
        installBase()
        SpeechFlows.usePhone(c)
        assertEquals(listOf("server", "cloud", PHONE_TARGET), targets())
    }

    @Test fun `using a phone model adds a missing phone step at the end`() {
        c.saveConnection(speech("server")); c.saveConnection(speech("cloud"))
        saveFlow(step("server"), step("cloud"))
        SpeechFlows.usePhone(c)
        assertEquals(listOf("server", "cloud", PHONE_TARGET), targets())
    }

    @Test fun `a switched off phone step comes back on in place, and a held step stays held`() {
        c.saveConnection(speech("server"))
        saveFlow(step("server").copy(held = true), FlowStep(PHONE_TARGET, addedAt = 0, enabled = false))
        SpeechFlows.usePhone(c)
        val steps = SpeechFlows.load(c).steps
        assertEquals(listOf("server", PHONE_TARGET), steps.map { it.target })
        assertTrue(steps[1].active)
        assertTrue("consent is untouched", steps[0].held)
    }

    @Test fun `a phone step is added first when every other step is held`() {
        c.saveConnection(speech("server"))
        saveFlow(step("server").copy(held = true))
        SpeechFlows.usePhone(c)
        val steps = SpeechFlows.load(c).steps
        assertEquals(listOf(PHONE_TARGET, "server"), steps.map { it.target })
        assertTrue(steps[1].held)
    }

    @Test fun `using a phone model switches a pinned phone step to follow the choice`() {
        saveFlow(FlowStep(PHONE_TARGET, addedAt = 0, model = "old-archive"))
        SpeechFlows.usePhone(c)
        assertEquals("", SpeechFlows.load(c).steps.single().model)
    }

    @Test fun `the phone choice names what it would switch off and asks nothing of a phone only flow`() {
        assertEquals(emptyList<String>(), SpeechFlows.switchedOffBy(c, PHONE_TARGET))
        c.saveConnection(speech("server")); c.saveConnection(speech("cloud"))
        saveFlow(step("server"), step("cloud"), FlowStep(PHONE_TARGET, addedAt = 0))
        assertEquals(listOf("Connection server", "Connection cloud"), SpeechFlows.switchedOffBy(c, PHONE_TARGET))
        SpeechFlows.useFirst(c, PHONE_TARGET)
        val steps = SpeechFlows.load(c).steps
        assertEquals(listOf(PHONE_TARGET, "server", "cloud"), steps.map { it.target })
        assertTrue(steps[0].enabled)
        assertFalse(steps[1].enabled)
        assertFalse(steps[2].enabled)
    }

    @Test fun `the settings summary reads the real flow`() {
        c.saveConnection(speech("server"))
        prefs.edit().putString(FirstRun.KEY, FirstRunChoice.CLOUD.key).commit()
        saveFlow(step("server"), FlowStep(PHONE_TARGET, addedAt = 0))
        // Table row 4 or 11 shapes: a service first, then the phone, is the cloud card; the phone alone is the phone card.
        assertEquals("My cloud key · Connection server", speechChoiceLine(c, SpeechFlows.choice(c)))
        saveFlow(FlowStep(PHONE_TARGET, addedAt = 0))
        assertEquals("On my phone", speechChoiceTitle(c, SpeechFlows.choice(c)))
    }

    // Bug B

    @Test fun `a fresh install that adds a server has it first and Home is ready`() {
        c.saveConnection(speech("server"))
        assertEquals(HomeStep.CHOOSE_MODEL, home().step)
        SpeechFlows.addToFlow(c, "server", "model-server")
        assertEquals("server", targets().first())
        assertNull(home().step)
        assertEquals("Connection server", home().speech)
    }

    @Test fun `a server added behind an installed phone model stays second`() {
        installBase()
        c.saveConnection(speech("server"))
        SpeechFlows.addToFlow(c, "server", "model-server")
        assertEquals(listOf(PHONE_TARGET, "server"), targets())
    }

    @Test fun `a held or switched off step does not make Home ready`() {
        c.saveConnection(speech("server"))
        saveFlow(step("server").copy(held = true), FlowStep(PHONE_TARGET, addedAt = 0))
        assertNotNull(home().step)
        saveFlow(step("server").copy(enabled = false), FlowStep(PHONE_TARGET, addedAt = 0))
        assertNotNull(home().step)
    }

    @Test fun `a step whose key is missing does not make Home ready`() {
        val needsKey = speech("closed").copy(allowNoKey = false)
        prefs.edit().putString(Connections.KEY, Connection.encode(listOf(needsKey.toConnection()))).commit()
        RoutingMigration.ensure(c)
        prefs.edit().putString(Connections.KEY, Connection.encode(listOf(needsKey.toConnection()))).putString(SpeechFlows.KEY, SpeechFlow(2, listOf(step("closed"))).json(2).toString()).commit()
        assertNotNull(home().step)
    }
}

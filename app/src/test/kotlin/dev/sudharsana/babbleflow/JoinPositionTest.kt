package dev.sudharsana.babbleflow

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** The number on the consent sheet is the place [SpeechFlows.addToFlow] really gives the step: both read one placement function. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class JoinPositionTest {
    @get:Rule val arm = ArmDeviceRule()
    private val c: Context = ApplicationProvider.getApplicationContext()
    private val base = MODEL_CATALOG.first { it.archive == "sherpa-onnx-whisper-base" }

    @Before fun reset() {
        c.appPrefs().edit().clear().putBoolean("provider_profiles_migrated", true).commit()
        MODEL_CATALOG.forEach { ModelDownloader.delete(c, it) }
        listOf("a", "b", "g").forEach { c.saveConnection(speech(it)) }
    }

    private fun speech(id: String) = ProviderProfile(id, "Connection $id", "speech", "transcription", "https://$id.example.com", "model-$id", allowNoKey = true)
    private fun step(target: String, held: Boolean = false) = FlowStep(target, addedAt = 1, model = "model-$target", held = held)
    private fun store(vararg steps: FlowStep) = SpeechFlows.save(c, SpeechFlow(2, steps.toList()))
    private fun targets() = SpeechFlows.load(c).steps.map { it.target }
    private fun installBase() {
        ModelDownloader.modelDir(c, base).apply {
            mkdirs()
            File(this, "a-tokens.txt").writeText("a 0"); File(this, "a-encoder.int8.onnx").writeText("e"); File(this, "a-decoder.int8.onnx").writeText("d")
        }
        c.appPrefs().edit().putString("model_name", base.archive).commit()
    }

    /** The number shown, then the place the step really gets. */
    private fun shownThenAdded(target: String): Pair<Int, Int> {
        val shown = SpeechFlows.joinPosition(c, target, "model-$target")
        SpeechFlows.addToFlow(c, target, "model-$target")
        return shown to SpeechFlows.load(c).steps.indexOfFirst { it.target == target && it.model == "model-$target" } + 1
    }

    @Test fun `an end placement counts the other steps plus one`() {
        store(step("a"), step("b"))
        val (shown, got) = shownThenAdded("g")
        assertEquals(3, shown); assertEquals(shown, got)
        assertEquals(listOf("a", "b", "g"), targets())
    }

    @Test fun `a step added behind phone steps that cannot run lands first and says 1`() {
        // The default flow is one This phone step with no model on the phone: it cannot answer.
        store(FlowStep(PHONE_TARGET, addedAt = 0))
        val (shown, got) = shownThenAdded("g")
        assertEquals(1, shown); assertEquals(shown, got)
        assertEquals(listOf("g", PHONE_TARGET), targets())
    }

    @Test fun `a phone step that can run keeps the new step behind it`() {
        installBase()
        store(FlowStep(PHONE_TARGET, addedAt = 0))
        val (shown, got) = shownThenAdded("g")
        assertEquals(2, shown); assertEquals(shown, got)
        assertEquals(listOf(PHONE_TARGET, "g"), targets())
    }

    @Test fun `a held step comes back in its own place and the number is that place`() {
        store(step("a"), step("b", held = true), step("g"))
        val (shown, got) = shownThenAdded("b")
        assertEquals(2, shown); assertEquals(shown, got)
        assertEquals(listOf("a", "b", "g"), targets())
    }

    @Test fun `a step already in the flow moves to the end so it counts the others plus one`() {
        store(step("a"), step("b"), step("g"))
        val (shown, got) = shownThenAdded("a")
        assertEquals(3, shown); assertEquals(shown, got)
        assertEquals(listOf("b", "g", "a"), targets())
    }

    @Test fun `a held step of another model of the same connection is not the one released`() {
        store(step("a"), FlowStep("b", addedAt = 1, model = "other", id = "s-other", held = true))
        // addToFlow for model-b names a different step, so it appends: the held one stays held and the number says 3.
        val (shown, got) = shownThenAdded("b")
        assertEquals(3, shown); assertEquals(shown, got)
    }
}

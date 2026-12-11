package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The "Polishing and writing" setup step: stages, style writes, the phone step with a model, the recommended pick and the screen. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SetupPolishStepTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val c get() = RuntimeEnvironment.getApplication()
    private val gib = 1024L * 1024 * 1024
    private val e2b = LocalPolishModels.GEMMA_4_E2B
    private val e4b = LocalPolishModels.GEMMA_4_E4B
    private fun device(mem: Long, abis: List<String> = listOf("arm64-v8a"), free: Long = 50 * gib) = LocalPolishDevice(abis, mem, free)

    @Before fun reset() { c.appPrefs().edit().clear().commit() }

    @Test fun `setup has six stages with the polish step between model and microphone`() {
        assertEquals(6, SetupStage.COUNT)
        assertEquals(SetupStage.entries.size, SetupStage.COUNT)
        val names = SetupStage.entries.map { it.name }
        assertEquals(names.indexOf("MODEL") + 1, names.indexOf("POLISH"))
        assertEquals(names.indexOf("POLISH") + 1, names.indexOf("MIC"))
        assertEquals("Polishing", c.getString(SetupStage.POLISH.titleRes))
        assertEquals(3, SetupStage.POLISH.number)
    }

    @Test fun `addPhone adds one phone step with the model and is idempotent`() {
        PolishFlows.addPhone(c, e2b.id)
        PolishFlows.addPhone(c, e2b.id)
        val steps = PolishFlows.load(c).steps
        assertEquals(1, steps.size)
        assertTrue(steps.single().isPhone); assertEquals(e2b.id, steps.single().model)
        assertTrue(PolishFlows.load(c).enabled)
    }

    @Test fun `addPhone on an existing phone step sets its model and keeps other steps`() {
        PolishFlows.save(c, PolishFlow(1, true, listOf(FlowStep(PHONE_TARGET, addedAt = 0, id = "phone-polish"))))
        PolishFlows.addPhone(c, e4b.id)
        val steps = PolishFlows.load(c).steps
        assertEquals(1, steps.size); assertEquals(e4b.id, steps.single().model)
        val other = FlowStep("srv", addedAt = 5, id = "c-1", model = "m")
        val flow = PolishFlow(1, true, listOf(other, FlowStep(PHONE_TARGET, addedAt = 0, id = "phone-polish")))
        val next = flow.withPhone(e2b.id, 9)
        assertEquals(listOf("srv", PHONE_TARGET), next.steps.map { it.target })
        assertEquals(e2b.id, next.steps[1].model); assertEquals("m", next.steps[0].model)
    }

    @Test fun `addPhone with enable false leaves a disabled flow disabled`() {
        PolishFlows.addPhone(c, e2b.id, enable = false)
        val flow = PolishFlows.load(c)
        assertFalse(flow.enabled); assertEquals(1, flow.steps.size)
    }

    @Test fun `a phone step with an unknown model id is refused and a known one saves`() {
        assertNotNull(PolishFlow(1, true, listOf(FlowStep(PHONE_TARGET, addedAt = 0, model = "nope"))).problem { null })
        assertNull(PolishFlow(1, true, listOf(FlowStep(PHONE_TARGET, addedAt = 0, model = e2b.id))).problem { null })
    }

    @Test fun `the recommended model is the fastest one the phone memory and ABI allow`() {
        assertEquals("the fastest model, E2B, on a roomy phone", e2b, setupRecommendedModel(device(16 * gib), "en"))
        // 6 GiB runs E2B only.
        assertEquals(e2b, setupRecommendedModel(device(6 * gib), "en"))
        assertNull("below every floor", setupRecommendedModel(device(2 * gib), "en"))
        assertNull("off arm64", setupRecommendedModel(device(16 * gib, abis = listOf("armeabi-v7a")), "en"))
    }

    @Test fun `setup asks LocalPolishChoice, so a model that skipped the language is passed over`() {
        val fastButEnglishOnly = e2b.copy(id = "fast-en-1", speedRank = 1, languages = setOf("en"), minTotalMemBytes = 1 * gib)
        val all = listOf(e4b.copy(speedRank = 3), e2b.copy(speedRank = 2), fastButEnglishOnly)
        assertEquals(fastButEnglishOnly, setupRecommendedModel(device(8 * gib), "en-US", all))
        assertEquals(e2b.copy(speedRank = 2), setupRecommendedModel(device(8 * gib), "ta", all))
        assertEquals(LocalPolishChoice.recommended(device(8 * gib), "fr"), setupRecommendedModel(device(8 * gib), "fr"))
    }

    @Test fun `storage never removes the recommendation`() {
        assertEquals(e2b, setupRecommendedModel(device(6 * gib, free = 0), "en"))
    }
}

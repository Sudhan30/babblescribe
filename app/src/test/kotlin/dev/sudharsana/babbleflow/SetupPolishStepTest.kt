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
    private val noWriting get() = c.getString(R.string.setup_polish_no_writing)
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
        assertEquals("Polishing and writing", c.getString(SetupStage.POLISH.titleRes))
        assertEquals(3, SetupStage.POLISH.number)
    }

    @Test fun `light and polished write the style and off writes none`() {
        SetupPolish.applyStyle(c, SetupStyle.POLISHED)
        assertEquals(PolishStyles.POLISHED, c.appPrefs().getString(PolishStyles.PREF_STYLE, null))
        SetupPolish.applyStyle(c, SetupStyle.LIGHT)
        assertEquals(PolishStyles.LIGHT, c.appPrefs().getString(PolishStyles.PREF_STYLE, null))
        c.appPrefs().edit().remove(PolishStyles.PREF_STYLE).commit()
        SetupPolish.applyStyle(c, SetupStyle.OFF)
        assertFalse("Off writes no style", c.appPrefs().contains(PolishStyles.PREF_STYLE))
    }

    @Test fun `off disables the flow and light or polished turn it back on`() {
        PolishFlows.addPhone(c, e2b.id)
        assertTrue(PolishFlows.load(c).enabled)
        SetupPolish.applyStyle(c, SetupStyle.OFF)
        assertFalse(PolishFlows.load(c).enabled)
        assertEquals("the step stays", 1, PolishFlows.load(c).steps.size)
        SetupPolish.applyStyle(c, SetupStyle.POLISHED)
        assertTrue(PolishFlows.load(c).enabled)
    }

    @Test fun `picking a style on an empty flow does not switch the flow on`() {
        SetupPolish.applyStyle(c, SetupStyle.LIGHT)
        val flow = PolishFlows.load(c)
        assertFalse(flow.enabled); assertTrue(flow.steps.isEmpty())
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

    @Test fun `fitting lists the models the phone can run, smallest download first`() {
        val small = e2b.copy(id = "small-1", bytes = 100L, minTotalMemBytes = 1 * gib, speedRank = 3)
        assertEquals(listOf(small, e2b, e4b), SetupPolish.fitting(device(16 * gib), listOf(e4b, e2b, small)))
    }

    @Test fun `the setup model label carries the speed label`() {
        assertEquals("Gemma 4 E2B · Fastest · ${sizeText(c, e2b.bytes)}", SetupPolish.modelLabel(c, e2b))
        assertEquals("Gemma 4 E4B · Slowest · ${sizeText(c, e4b.bytes)}", SetupPolish.modelLabel(c, e4b))
    }

    @Test fun `unavailable names the reason`() {
        assertEquals(PhoneUnavailable.ABI, SetupPolish.unavailable(device(16 * gib, abis = listOf("x86_64")))!!.why)
        val memory = SetupPolish.unavailable(device(2 * gib))!!
        assertEquals(PhoneUnavailable.MEMORY, memory.why); assertEquals(e2b.minTotalMemBytes, memory.needBytes)
        assertNull(SetupPolish.unavailable(device(8 * gib)))
    }

    @Test fun `the first radio reads the flow and the saved style`() {
        assertEquals(SetupStyle.LIGHT, SetupPolish.initialStyle(PolishFlow(), null))
        assertEquals(SetupStyle.POLISHED, SetupPolish.initialStyle(PolishFlow(), PolishStyles.POLISHED))
        assertEquals(SetupStyle.OFF, SetupPolish.initialStyle(PolishFlow(1, false, listOf(FlowStep(PHONE_TARGET, addedAt = 0))), null))
    }

    @Test fun `download state follows the downloader`() {
        assertEquals(SetupDownload.Ready, SetupPolish.download(true, null))
        assertEquals(SetupDownload.Offer, SetupPolish.download(false, null))
        assertEquals(SetupDownload.Downloading(0.4f), SetupPolish.download(false, DownloadState.Downloading(0.4f)))
        assertEquals(SetupDownload.Downloading(null), SetupPolish.download(false, DownloadState.Downloading(0f)))
        assertEquals(SetupDownload.Checking, SetupPolish.download(false, DownloadState.Downloading(1f)))
        assertEquals(SetupDownload.Offer, SetupPolish.download(false, DownloadState.Error("x", DownloadFailure.CANCELLED)))
        assertEquals(SetupDownload.Failed(DownloadFailure.NETWORK), SetupPolish.download(false, DownloadState.Error("x", DownloadFailure.NETWORK)))
    }

    @Test fun `the writing text names the connection or points to settings`() {
        assertEquals(noWriting, SetupPolish.writingText(c, null) { "x" })
        assertTrue("points at the Writing step under Advanced", noWriting.endsWith("Settings, Advanced, Writing."))
        assertFalse(noWriting.contains("Settings, Connections"))
        assertEquals("Writing uses Home server", SetupPolish.writingText(c, WritingChoice(1, "id1", "m")) { "Home server" })
        assertEquals("Writing uses a removed connection", SetupPolish.writingText(c, WritingChoice(1, "gone", "m")) { null })
    }

    private fun show(phone: SetupPhoneBlock?, style: SetupStyle = SetupStyle.LIGHT, writing: String = noWriting, log: MutableList<String> = mutableListOf()) {
        compose.setContent {
            SetupPolishStepContent(style, { log += "style:${it.name}" }, phone, "", writing, { log += "download" }, { log += "other" }, { log += "continue" }, { log += "back" })
        }
    }
    private val offer get() = SetupPhoneBlock.Model(SetupPhoneRow(e2b, true, SetupDownload.Offer, true))

    @Test fun `the screen shows the step, the model row and the writing text`() {
        show(offer)
        compose.onNodeWithText("Step 3 of 6 · Polishing and writing").assertIsDisplayed()
        compose.onNodeWithText("Polishing").assertIsDisplayed()
        compose.onNodeWithText("Light polish (recommended)").assertIsDisplayed()
        compose.onNodeWithTag("setup-phone-model").assertIsDisplayed()
        compose.onNodeWithTag("setup-phone-download").assertIsDisplayed()
        compose.onNodeWithText("Gemma 4 E2B · Fastest · ${sizeText(c, e2b.bytes)} · Recommended").assertIsDisplayed()
        compose.onNodeWithText("Choose another model").assertIsDisplayed()
        compose.onNodeWithText(noWriting).assertIsDisplayed()
    }

    @Test fun `the buttons report their taps`() {
        val log = mutableListOf<String>()
        show(offer, log = log)
        compose.onNodeWithTag("setup-style-polished").performClick()
        compose.onNodeWithTag("setup-style-off").performClick()
        compose.onNodeWithTag("setup-phone-download").performClick()
        compose.onNodeWithTag("setup-phone-other").performClick()
        compose.onNodeWithTag("setup-polish-continue").performClick()
        compose.onNodeWithText("Back").performScrollTo().performClick()
        assertEquals(listOf("style:POLISHED", "style:OFF", "download", "other", "continue", "back"), log)
    }

    @Test fun `a phone that fits no model shows the reason and no model block`() {
        show(SetupPhoneBlock.Unavailable("Needs about 5.5 GB of memory"))
        compose.onNodeWithTag("setup-phone-unavailable").assertIsDisplayed()
        compose.onNodeWithTag("setup-phone-model").assertDoesNotExist()
        compose.onNodeWithTag("setup-phone-download").assertDoesNotExist()
        compose.onNodeWithText("Light polish (recommended)").assertIsDisplayed()
    }

    @Test fun `polished says the phone uses Light polish, and a connection name shows`() {
        show(offer, SetupStyle.POLISHED, "Writing uses Home server")
        compose.onNodeWithText("On this phone, ${e2b.displayName} uses Light polish.").assertIsDisplayed()
        compose.onNodeWithText("Writing uses Home server").assertIsDisplayed()
    }

    @Test fun `polished shows no Light note for a model that passed Polished`() {
        show(SetupPhoneBlock.Model(SetupPhoneRow(e4b, true, SetupDownload.Offer, true)), SetupStyle.POLISHED)
        compose.onNodeWithText("On this phone, ${e4b.displayName} uses Light polish.").assertDoesNotExist()
    }

    @Test fun `the first run names the styles with the shared strings`() {
        assertEquals(c.getString(R.string.l10n_fin_c_style_light), c.getString(SetupStyle.LIGHT.labelRes))
        assertEquals(c.getString(R.string.l10n_fin_c_style_polished), c.getString(SetupStyle.POLISHED.labelRes))
        assertEquals("Light polish", c.getString(SetupStyle.LIGHT.labelRes))
        assertEquals("Polished", c.getString(SetupStyle.POLISHED.labelRes))
    }

    @Test fun `a running download shows progress and Continue stays available`() {
        show(SetupPhoneBlock.Model(SetupPhoneRow(e2b, true, SetupDownload.Downloading(0.42f), true)))
        compose.onNodeWithTag("setup-phone-status").assertIsDisplayed()
        compose.onNodeWithTag("setup-phone-download").assertDoesNotExist()
        compose.onNodeWithTag("setup-polish-continue").assertIsDisplayed()
    }
}

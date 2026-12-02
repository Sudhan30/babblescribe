package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertAll
import androidx.compose.ui.test.isNotEnabled
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import org.junit.After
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

/**
 * Neon W-019: a device whose primary ABI is not arm64-v8a (an x86_64 Chromebook or emulator) is told honestly that phone models are not
 * supported, wherever they are offered. It must not say they work, and the cloud and server routes stay open.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
class UnsupportedDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = compose.activity
    private val oldAbis = NativeEngine.deviceAbis
    private val unsupported = listOf("x86_64", "arm64-v8a", "armeabi-v7a") // the arm64 libraries sit behind a translation layer here
    private val arm = listOf("arm64-v8a", "armeabi-v7a")

    @Before fun setUp() { NativeEngine.deviceAbis = { unsupported } }
    @After fun tearDown() { NativeEngine.deviceAbis = oldAbis; NativeEngine.resetForTest() }

    private fun exists(tag: String) = compose.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
    /** The tappable row inside a route's card. */
    private fun button(route: String) = compose.onNode(
        androidx.compose.ui.test.hasAnyAncestor(androidx.compose.ui.test.hasTestTag("first-run-card-$route")) and
            androidx.compose.ui.test.SemanticsMatcher.expectValue(androidx.compose.ui.semantics.SemanticsProperties.Role, androidx.compose.ui.semantics.Role.Button),
        useUnmergedTree = true,
    )
    private val said get() = app.getString(R.string.phone_speech_unsupported)

    @Test fun `First Run does not offer the phone choice, says why, and keeps cloud and server open`() {
        compose.setContent { SpeechChoiceContent({}) }
        compose.onNodeWithText(said, useUnmergedTree = true).assertExists()
        button("phone").assertIsNotEnabled()
        button("cloud").assertIsEnabled()
        button("server").assertIsEnabled()
    }

    @Test fun `First Run keeps the phone choice on an arm64 phone`() {
        NativeEngine.deviceAbis = { arm }
        compose.setContent { SpeechChoiceContent({}) }
        button("phone").assertIsEnabled()
        assertFalse(exists("setup-phone-unsupported"))
    }

    @Test fun `the model step shows the state and no download button`() {
        val model = FirstRun.suggestedModel()
        compose.setContent { ModelStepContent(model, ModelSetup(app, freeBytes = { Long.MAX_VALUE }).phase(model), MODEL_CATALOG, model, {}, {}, {}, {}, {}, {}) }
        assertTrue(exists("setup-phone-unsupported"))
        assertFalse("no model picker or second language row", exists("pair-setup-row"))
    }

    @Test fun `ModelSetup reports Unsupported and never starts a download here, and offers one on arm64`() {
        val started = mutableListOf<String>()
        val setup = ModelSetup(app, freeBytes = { Long.MAX_VALUE }, starter = { started += it.archive; true })
        val model = FirstRun.suggestedModel()
        assertEquals(ModelPhase.Unsupported, setup.phase(model))
        assertEquals(ModelPhase.Unsupported, setup.download(model))
        assertEquals("nothing was started", emptyList<String>(), started)
        NativeEngine.deviceAbis = { arm }
        assertEquals(ModelPhase.Offer, setup.phase(model))
    }

    @Test fun `the This phone step of the speech flow says not supported instead of No model yet`() {
        val step = FlowStep(PHONE_TARGET, addedAt = 1)
        val (text, problem) = stepStatus(app, step, null, "", cloudAllowed = true, phoneReady = false)
        assertEquals(app.getString(R.string.phone_speech_unsupported_short), text); assertTrue(problem)
        NativeEngine.deviceAbis = { arm }
        assertEquals(app.getString(R.string.flowscr_status_no_model), stepStatus(app, step, null, "", cloudAllowed = true, phoneReady = false).first)
        assertEquals(app.getString(R.string.flowscr_status_ready), stepStatus(app, step, null, "", cloudAllowed = true, phoneReady = true).first)
    }

    @Test fun `the polishing This phone step counts only the primary ABI, so the translation layer does not pass the gate`() {
        val device = LocalPhoneModel.device(app)
        assertEquals(listOf("x86_64"), device.abis)
        assertNull(LocalPolishGate.pick(device.copy(totalMemBytes = 16L shl 30)))
        assertEquals(PhoneModelState.Unavailable(PhoneUnavailable.ABI, 0), phoneModelState(device, null, false, 0, null))
        NativeEngine.deviceAbis = { arm }
        assertEquals(listOf("arm64-v8a"), LocalPhoneModel.device(app).abis)
    }

    @Test fun `the Models screen says so once and every Download button is off`() {
        compose.setContent { ModelsScreen(app, app.appPrefs(), 0, {}) }
        compose.onNodeWithText("All").performClick()
        compose.waitForIdle()
        assertTrue(exists("models-phone-unsupported"))
        val downloads = compose.onAllNodesWithText("Download").fetchSemanticsNodes()
        assertTrue("the rows are listed", downloads.isNotEmpty())
        compose.onAllNodesWithText("Download").assertAll(isNotEnabled())
    }
}

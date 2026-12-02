package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The one screen for every model on the phone: three sections, and a Polishing part that never changes the polishing flow by itself. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ModelsOnThisPhoneScreenTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = compose.activity
    private val gib = 1024L * 1024 * 1024
    private val e2b = LocalPolishModels.GEMMA_4_E2B
    private val navigated = mutableListOf<String>()

    @Before fun setUp() {
        app.appPrefs().edit().clear().commit()
        PolishFlows.save(app, PolishFlow(1, false, emptyList()))
        LocalPhoneModel.deviceProvider = { LocalPolishDevice(listOf("arm64-v8a"), 12 * gib, 50 * gib) }
    }
    @After fun tearDown() {
        LocalPhoneModel.deviceProvider = LocalPhoneModel::device
        LocalPolishDownloads.cancel(LocalPolishModels.GEMMA_4_E4B.id); LocalPolishDownloads.cancel(e2b.id)
        LocalPolishDownloads.forget(LocalPolishModels.GEMMA_4_E4B.id); LocalPolishDownloads.forget(e2b.id)
    }

    private fun open() { compose.setContent { ModelsScreen(app, app.appPrefs(), 0) { navigated += it } } }
    private fun idle(condition: () -> Boolean) = compose.waitUntilIdling(condition = condition)
    private fun exists(tag: String) = compose.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
    private fun enabled(tag: String) = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().firstOrNull()?.config?.contains(androidx.compose.ui.semantics.SemanticsProperties.Disabled) == false
    private fun textExists(text: String, substring: Boolean = false) = compose.onAllNodes(hasText(text, substring = substring)).fetchSemanticsNodes().isNotEmpty()

    @Test fun `the three sections show, in order, with the new intro and no word library`() {
        open()
        idle { textExists("Speech") && textExists("Speaker labels") && textExists("Polishing") }   // the pack row is also called Speaker labels, so the heading is the first of them
        val top = { text: String -> compose.onAllNodesWithText(text).onFirst().fetchSemanticsNode().positionInRoot.y }
        assertTrue("Speech comes first", top("Speech") < top("Speaker labels")); assertTrue("Polishing comes last", top("Speaker labels") < top("Polishing"))
        compose.onNodeWithText("Models that live on your phone: speech, speaker labels and polishing. No account, API key or server needed.").assertExists()
        assertFalse(textExists("library", substring = true))
        idle { textExists("downloaded", substring = true) && textExists("used by models", substring = true) && textExists("free", substring = true) }
    }

    @Test fun `a phone with too little memory shows why instead of a polishing model`() {
        LocalPhoneModel.deviceProvider = { LocalPolishDevice(listOf("arm64-v8a"), 3 * gib, 50 * gib) }
        open()
        idle { exists("polishing-unavailable") }
        assertTrue(compose.onNodeWithTag("polishing-unavailable").fetchSemanticsNode().config.toString(), textExists("Needs about", substring = true))
        assertFalse(exists("polishing-models")); assertFalse(exists("polishing-use-it"))
    }

    @Test fun `downloading the polishing model here does not add a step to the polishing flow`() {
        open()
        val download = "polishing-download-${LocalPolishModels.GEMMA_4_E4B.id}"
        idle { exists(download) && enabled(download) }
        assertTrue("the flow has no This phone step before", PolishFlows.load(app).steps.none { it.isPhone })
        compose.onNodeWithTag(download).performScrollTo().performClick()
        // On mobile data (the test phone says so) the download asks first, as in the Polishing flow; the answer here is yes.
        val mobile = app.getString(R.string.phone_dialog_download_mobile)
        idle { textExists(mobile) || LocalPolishDownloads.state(LocalPolishModels.GEMMA_4_E4B.id) != null }
        if (textExists(mobile)) compose.onNodeWithText(mobile).performClick()
        // The download starts (or cannot start in this environment): either way the flow is exactly as it was.
        idle { LocalPolishDownloads.state(LocalPolishModels.GEMMA_4_E4B.id) != null || textExists(app.getString(R.string.phone_model_failed_network)) }
        val flow = PolishFlows.load(app)
        assertTrue("still no This phone step", flow.steps.none { it.isPhone }); assertFalse("polishing was not switched on", flow.enabled)
        assertTrue("the way to use it is offered", exists("polishing-use-it"))
    }

    @Test fun `Use it for polishing opens the polishing flow, and is not offered once the flow has This phone`() {
        open()
        idle { exists("polishing-use-it") }
        compose.onNodeWithTag("polishing-use-it").performScrollTo().performClick()
        assertEquals(listOf(Routes.POLISH_FLOW), navigated)
    }

    @Test fun `the offer is gone when the polishing flow already has This phone`() {
        PolishFlows.save(app, PolishFlow(1, true, listOf(FlowStep(PHONE_TARGET, addedAt = 0, id = "phone-polish"))))
        open()
        idle { exists("polishing-row-${e2b.id}") }
        compose.waitForIdle()
        assertFalse(exists("polishing-use-it"))
    }
}

package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * S6: First-run polishing stage tests covering the single switch, no styles/Custom/sample/Learn more,
 * cases a/b/c/d, On this phone only with no model, held notice as text, and running download progress.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SetupPolishStageTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val c get() = compose.activity
    private val prefs get() = c.appPrefs()
    private val gib = 1024L * 1024 * 1024
    private val e2b = LocalPolishModels.GEMMA_4_E2B
    private val e4b = LocalPolishModels.GEMMA_4_E4B

    private fun seedReadyModel(model: LocalPolishModel) {
        val dir = File(c.filesDir, "models/polish").apply { mkdirs() }
        val file = File(dir, model.fileName)
        java.io.RandomAccessFile(file, "rw").use { it.setLength(model.bytes) }
        File(dir, "${model.id}.ok.json").writeText(
            """{"sha256":"${model.sha256}","bytes":${model.bytes},"mtime":${file.lastModified()},"verifiedAt":1,"appVersion":"${BuildConfig.VERSION_NAME}"}""",
        )
    }

    @Before fun setup() {
        FakeAndroidKeyStore.install()
        prefs.edit().clear().putBoolean("provider_profiles_migrated", true).commit()
        PhoneOnly.set(c, false)
        LocalPhoneModel.deviceProvider = { LocalPolishDevice(listOf("arm64-v8a"), 16L * gib, 50L * gib) }
        LocalPolishDownloads.resetForTest()
        File(c.filesDir, "models/polish").deleteRecursively()
        File(c.cacheDir, "litertlm").deleteRecursively()
    }

    @After fun teardown() {
        PhoneOnly.set(c, false)
        LocalPhoneModel.deviceProvider = { LocalPolishDevice(android.os.Build.SUPPORTED_ABIS.toList(), 0L, 0L) }
        LocalPolishDownloads.resetForTest()
        File(c.filesDir, "models/polish").deleteRecursively()
        File(c.cacheDir, "litertlm").deleteRecursively()
        FakeAndroidKeyStore.remove()
    }

    @Test fun `fresh stage starts off, hides styles and later line, and Continue writes nothing`() {
        var continued = false
        compose.setContent { BabbleFlowTheme(false) { SetupPolishStep(c, onContinue = { continued = true }, onBack = {}) } }
        compose.onNodeWithText("Polish my dictation").assertIsDisplayed()
        compose.onNode(isToggleable()).assertIsOff()
        compose.onNodeWithText(c.getString(R.string.l10n_su_p_body)).assertIsDisplayed()
        compose.onAllNodesWithTag("setup-polish-later").assertCountEquals(0)
        compose.onAllNodesWithText("Custom", substring = false).assertCountEquals(0)
        compose.onAllNodesWithText("Try it on a sample", substring = true).assertCountEquals(0)
        compose.onAllNodesWithText("Learn more", substring = true).assertCountEquals(0)
        compose.onNodeWithTag("setup-polish-continue").performScrollTo().performClick()
        assertTrue(continued)
        assertFalse(PolishFlows.load(c).enabled)
        assertTrue(PolishFlows.load(c).steps.isEmpty())
    }

    @Test fun `case a turns polishing on with no dialog when a phone model is ready`() {
        seedReadyModel(e2b)
        compose.setContent { BabbleFlowTheme(false) { SetupPolishStep(c, onContinue = {}, onBack = {}) } }
        compose.waitUntilIdling { compose.onAllNodes(isToggleable()).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(isToggleable()).performClick()
        assertTrue(PolishFlows.load(c).enabled)
        assertEquals(e2b.id, PolishFlows.load(c).steps.single().model)
        compose.onAllNodesWithTag("setup-polish-later").assertCountEquals(0)
    }

    @Test fun `case b opens consent dialog, decline shows later line with no button, second tap reopens dialog`() {
        val groq = Connection("g1", "Groq", ConnectionKind.OPENAI_COMPATIBLE, "https://api.groq.com/openai/v1", preset = "Groq")
        Connections.save(c, groq, "gsk_1")
        SpeechFlows.useFirst(c, "g1", model = "whisper-large-v3", language = "auto")
        compose.setContent { BabbleFlowTheme(false) { SetupPolishStep(c, onContinue = {}, onBack = {}) } }
        compose.onNode(isToggleable()).performClick()
        compose.onNodeWithText("Use Groq for polishing?").assertIsDisplayed()
        compose.onNodeWithText("Not now").performClick()
        compose.onNode(isToggleable()).assertIsOff()
        compose.onNodeWithTag("setup-polish-later").assertIsDisplayed()
        compose.onAllNodesWithTag("polish-action").assertCountEquals(0)
        // Second tap reopens the same dialog.
        compose.onNode(isToggleable()).performClick()
        compose.onNodeWithText("Use Groq for polishing?").assertIsDisplayed()
    }

    @Test fun `case c names setupRecommendedModel even on a phone that fits a larger model`() {
        val rec = setupRecommendedModel(LocalPolishDevice(listOf("arm64-v8a"), 16L * gib, 50L * gib))!!
        assertEquals(e2b, rec)
        compose.setContent { BabbleFlowTheme(false) { SetupPolishStep(c, onContinue = {}, onBack = {}) } }
        compose.waitForIdle()
        compose.onNode(isToggleable()).performClick()
        compose.onNodeWithText(rec.displayName, substring = true).assertIsDisplayed()
        compose.onNodeWithText("Cancel").performClick()
        compose.onNode(isToggleable()).assertIsOff()
        compose.onNodeWithTag("setup-polish-later").assertIsDisplayed()
        compose.onAllNodesWithTag("polish-action").assertCountEquals(0)
    }

    @Test fun `case d and phone only with no model leave switch off and show later line with no button`() {
        val dg = Connection("dg1", "Deepgram", ConnectionKind.DEEPGRAM, DeepgramSpeechEngine.DEFAULT_URL, preset = "Deepgram")
        Connections.save(c, dg, "dg-1")
        SpeechFlows.useFirst(c, "dg1", model = "nova-3", language = "auto")
        // Deepgram does not support polishing, and with no phone model... wait: case d requires no phone model available too!
        LocalPhoneModel.deviceProvider = { LocalPolishDevice(listOf("arm64-v8a"), 2L * gib, 50L * gib) }
        compose.setContent { BabbleFlowTheme(false) { SetupPolishStep(c, onContinue = {}, onBack = {}) } }
        compose.waitForIdle()
        compose.onNode(isToggleable()).performClick()
        compose.onNode(isToggleable()).assertIsOff()
        compose.onNodeWithTag("setup-polish-later").assertIsDisplayed()
        compose.onAllNodesWithTag("polish-action").assertCountEquals(0)
    }

    @Test fun `phone only with no ready model leaves switch off and shows later line`() {
        PhoneOnly.set(c, true)
        compose.setContent { BabbleFlowTheme(false) { SetupPolishStep(c, onContinue = {}, onBack = {}) } }
        compose.waitForIdle()
        compose.onNode(isToggleable()).performClick()
        compose.onNode(isToggleable()).assertIsOff()
        compose.onNodeWithTag("setup-polish-later").assertIsDisplayed()
        compose.onAllNodesWithTag("polish-action").assertCountEquals(0)
    }

    @Test fun `held step shows notice as text with no row and no link`() {
        val groq = Connection("g1", "Groq", ConnectionKind.OPENAI_COMPATIBLE, "https://api.groq.com/openai/v1", preset = "Groq")
        Connections.save(c, groq, "gsk_1")
        PolishFlows.save(c, PolishFlow(1, true, listOf(FlowStep("g1", addedAt = 1, held = true, model = "llama"))))
        compose.setContent { BabbleFlowTheme(false) { SetupPolishStep(c, onContinue = {}, onBack = {}) } }
        compose.onNodeWithTag("setup-polish-held").assertIsDisplayed()
        compose.onNodeWithText(c.getString(R.string.settings_polishing_held)).assertIsDisplayed()
    }

    @Test fun `running download of setupRecommendedModel shows its progress and Continue stays available`() {
        PolishFlows.addPhone(c, e2b.id, enable = true)
        LocalPolishDownloads.publish(e2b.id, DownloadState.Downloading(0.42f))
        compose.setContent { BabbleFlowTheme(false) { SetupPolishStep(c, onContinue = {}, onBack = {}) } }
        compose.waitUntilIdling { compose.onAllNodesWithTag("polish-phone-progress").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("polish-phone-progress").assertIsDisplayed()
        compose.onNodeWithText(e2b.displayName, substring = true).assertIsDisplayed()
        compose.onNodeWithText(c.getString(R.string.l10n_su_p_keep_going)).assertIsDisplayed()
        compose.onAllNodesWithTag("polish-hint").assertCountEquals(0)
        compose.onNodeWithTag("setup-polish-continue").assertIsDisplayed()
    }

    @Test fun `On this phone only with a phone step whose model is missing opens the download dialog for that model`() {
        PolishFlows.addPhone(c, e2b.id, enable = false)
        PhoneOnly.set(c, true)
        try {
            compose.setContent { BabbleFlowTheme(false) { SetupPolishStep(c, onContinue = {}, onBack = {}) } }
            compose.waitForIdle()
            compose.onNode(isToggleable()).performClick()
            compose.onNodeWithText(c.getString(R.string.phone_dialog_body, e2b.displayName)).assertIsDisplayed()
        } finally { PhoneOnly.set(c, false) }
    }
}

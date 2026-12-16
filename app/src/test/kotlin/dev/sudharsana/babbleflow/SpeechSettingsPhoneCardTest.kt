package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * The Speech settings page, for two rules `SpeechSettingsScreenTest` and `UnsupportedDeviceTest` do not reach:
 *
 * * On a phone that cannot run the speech engine, the phone card says so and cannot be chosen (`UnsupportedDeviceTest` checks the first run chooser only).
 * * With only the paired server set up, the page offers this phone as a backup, and adding it keeps the server first (`SpeechSettingsScreenTest` adds a
 *   backup to a cloud service, and shows the backup line of a server that already has one).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
class SpeechSettingsPhoneCardTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val c get() = compose.activity
    private val navigated = mutableListOf<String>()
    private val oldAbis = NativeEngine.deviceAbis

    @Before fun reset() {
        c.appPrefs().edit().clear().putBoolean("provider_profiles_migrated", true).commit()
        File(c.filesDir, "models").deleteRecursively()
        PhoneOnly.set(c, false)
        navigated.clear()
    }

    @After fun restoreAbis() {
        NativeEngine.deviceAbis = oldAbis
        NativeEngine.resetForTest()
    }

    private fun show() {
        compose.setContent { BabbleFlowTheme(false) { SpeechSettingsScreen(c, c.appPrefs(), 0, emptyList()) { navigated += it } } }
    }

    /** The tappable row inside a card of the chooser. */
    private fun button(card: String) = compose.onNode(
        hasAnyAncestor(hasTestTag("first-run-card-$card")) and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button),
        useUnmergedTree = true,
    )

    private fun installBase() {
        val model = MODEL_CATALOG.first { it.archive == "sherpa-onnx-whisper-base" }
        ModelDownloader.modelDir(c, model).apply {
            mkdirs()
            File(this, "base-tokens.txt").writeText("a 0")
            File(this, "base-encoder.int8.onnx").writeText("enc")
            File(this, "base-decoder.int8.onnx").writeText("dec")
        }
        c.appPrefs().edit().putString("model_name", model.archive).commit()
    }

    private fun pairedServer() {
        Connections.save(c, Connection(PAIRED_SERVER_ID, "My GPU server", ConnectionKind.PAIRED, "https://gpu.example.com/v1", allowNoKey = true), "")
        SpeechFlows.save(c, SpeechFlow(2, listOf(FlowStep(PAIRED_SERVER_ID, addedAt = 1, model = "whisper-large-v3"))))
    }

    @Test fun `on a phone that cannot run the speech engine the phone card says so and cannot be chosen`() {
        // An x86_64 phone, or an arm64 library behind a translation layer: the engine has no library for the primary ABI.
        NativeEngine.deviceAbis = { listOf("x86_64", "arm64-v8a", "armeabi-v7a") }
        pairedServer()
        val before = c.appPrefs().all.toMap()
        show()
        compose.onNodeWithText(c.getString(R.string.phone_speech_unsupported), useUnmergedTree = true).performScrollTo().assertIsDisplayed()
        button("phone").assertIsNotEnabled()
        // The marked card (the server here) is not tappable again, so only the card that is not marked is compared.
        button("cloud").assertIsEnabled()
        button("phone").performClick()
        compose.waitForIdle()
        assertEquals("a tap on the phone card writes nothing", before, c.appPrefs().all.toMap())
        assertEquals(listOf(PAIRED_SERVER_ID), SpeechFlows.load(c).steps.map { it.target })
        assertTrue("and goes nowhere", navigated.isEmpty())
    }

    @Test fun `on a phone the engine runs on, the same card can be chosen`() {
        NativeEngine.deviceAbis = { listOf("arm64-v8a", "armeabi-v7a") }
        pairedServer()
        show()
        compose.onNodeWithText(c.getString(R.string.phone_speech_unsupported), useUnmergedTree = true).assertDoesNotExist()
        button("phone").assertIsEnabled()
    }

    @Test fun `with only the paired server set up the page offers the phone as a backup, and adding it keeps the server first`() {
        NativeEngine.deviceAbis = { listOf("arm64-v8a", "armeabi-v7a") }
        installBase()
        pairedServer()
        show()
        compose.onNodeWithText("Add this phone as a backup").performScrollTo().assertIsDisplayed()
        assertEquals("nothing is added before the tap", listOf(PAIRED_SERVER_ID), SpeechFlows.load(c).steps.map { it.target })
        compose.onNodeWithText("Add this phone as a backup").performClick()
        val steps = SpeechFlows.load(c).steps
        assertEquals("the phone joins behind the server", listOf(PAIRED_SERVER_ID, PHONE_TARGET), steps.map { it.target })
        assertTrue("the server is still switched on", steps.first().enabled && !steps.first().held)
        assertEquals("and keeps its model", "whisper-large-v3", steps.first().model)
        compose.onNodeWithText("If My GPU server cannot answer, this phone takes over.").performScrollTo().assertIsDisplayed()
        assertEquals("the server is still the first step the page runs", PAIRED_SERVER_ID, SpeechFlows.choice(c).first?.target)
    }
}

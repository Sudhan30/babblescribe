package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import dev.sudharsana.babbleflow.ui.components.PrimaryButton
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

/** W2-3: the Check model result, the mobile data question before speech and speaker downloads, and the fallback after deleting the active speech model. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class FlowsModelsDownloadsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val c get() = compose.activity
    private val gib = 1024L * 1024 * 1024

    @Before fun seed() { c.appPrefs().edit().clear().commit(); File(c.filesDir, "models/polish").deleteRecursively() }
    @After fun tearDown() { LocalPhoneModel.deviceProvider = LocalPhoneModel::device }

    // Check model

    private fun tinyModel(bytes: ByteArray, goodHash: Boolean): LocalPolishModel {
        val sha = if (goodHash) java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) } else "0".repeat(64)
        return LocalPolishModel("tiny-check", "Tiny", listOf("https://example.com/m"), bytes.size.toLong(), sha, 0L, "1")
    }

    private fun showSection(model: LocalPolishModel, bytes: ByteArray) {
        File(c.filesDir, "models/polish").apply { mkdirs() }.let { File(it, model.fileName).writeBytes(bytes) }
        val info = PhoneModelInfo(LocalPolishDevice(listOf("arm64-v8a"), 12 * gib, 50 * gib), model, true, 0L, true)
        compose.setContent { BabbleFlowTheme { PhoneModelSection(c, info, null, {}, {}, {}) } }
        compose.onNodeWithTag("phone-model-check").performClick()
        compose.waitUntilIdling { compose.onAllNodesWithTag("phone-model-message").fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun `a passed Check model says so`() {
        val bytes = ByteArray(2048) { it.toByte() }
        showSection(tinyModel(bytes, true), bytes)
        compose.onNodeWithText(c.getString(R.string.phone_model_check_ok)).assertExists()
        compose.onAllNodesWithText(c.getString(R.string.phone_model_check_failed)).assertCountEquals(0)
    }

    @Test fun `a failed Check model still says the file failed`() {
        val bytes = ByteArray(2048) { it.toByte() }
        showSection(tinyModel(bytes, false), bytes)
        compose.onNodeWithText(c.getString(R.string.phone_model_check_failed)).assertExists()
        compose.onAllNodesWithText(c.getString(R.string.phone_model_check_ok)).assertCountEquals(0)
    }

    // Mobile data question

    @Test fun `on mobile data a speech download asks first and starts only after the confirm`() {
        assumeTrue(isMetered(c))
        val started = mutableListOf<String>()
        val model = MODEL_CATALOG.first()
        compose.setContent { BabbleFlowTheme { val gate = rememberSpeechDownloadGate(c) { started += it.archive }; PrimaryButton("go", { gate(model) }, Modifier) } }
        compose.onNodeWithText("go").performClick()
        compose.onNodeWithText(c.getString(R.string.speech_download_title)).assertExists()
        assertTrue("nothing started before the confirm", started.isEmpty())
        compose.onNodeWithText(c.getString(R.string.phone_dialog_download_mobile)).performClick()
        assertEquals(listOf(model.archive), started)
    }

    @Test fun `declining the question starts nothing and the speaker pack has its own title`() {
        assumeTrue(isMetered(c))
        val started = mutableListOf<String>()
        var declined = 0
        compose.setContent { BabbleFlowTheme { val gate = rememberSpeechDownloadGate(c, onDismiss = { declined++ }) { started += it.archive }; PrimaryButton("go", { gate(SpeakerPack.MODEL) }, Modifier) } }
        compose.onNodeWithText("go").performClick()
        compose.onNodeWithText(c.getString(R.string.speaker_dialog_title)).assertExists()
        compose.onNodeWithText(c.getString(R.string.phone_model_cancel)).performClick()
        assertTrue(started.isEmpty()); assertEquals(1, declined)
    }

    private fun assumeTrue(b: Boolean) = org.junit.Assume.assumeTrue(b)

    // Deleting the active speech model

    @Test fun `deleting the active speech model falls back to another installed one that covers the chosen languages`() {
        val english = MODEL_CATALOG.first { it.languages == setOf("en") }
        val multi = MODEL_CATALOG.first { it.languages.size > 1 && "fr" in it.languages }
        val other = MODEL_CATALOG.first { it.archive != english.archive && it.archive != multi.archive }
        // No language chosen: any other installed model will do, never the deleted one.
        assertEquals(english, fallbackSpeechModel(listOf(multi, english), multi, emptySet()))
        // A chosen language the first one misses: the one that covers it wins even when it comes later.
        assertEquals(multi, fallbackSpeechModel(listOf(english, multi, other), other, setOf("fr")))
        // Only a model that misses the language is left: still better than none.
        assertEquals(english, fallbackSpeechModel(listOf(english, multi), multi, setOf("fr")))
        assertNull("none left means no fallback", fallbackSpeechModel(listOf(english), english, emptySet()))
        assertNull(fallbackSpeechModel(emptyList(), english, emptySet()))
    }
}

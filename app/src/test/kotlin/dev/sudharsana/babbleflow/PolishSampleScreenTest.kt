package dev.sudharsana.babbleflow

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.inspector.WindowInspector
import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** ADR-009 S6: the sample panel on the Polishing style screen, and screenshots of it in light and dark to ../artifacts/screenshots/polish-sample-*.png. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PolishSampleScreenTest {
    @get:Rule val retrying = RetryOnComposeRace()
    private val compose get() = retrying.compose
    private val app get() = compose.activity

    @Before fun setup() { app.appPrefs().edit().clear().putBoolean("provider_profiles_migrated", true).commit() }

    private fun show(privateSession: Boolean = false) = compose.setContent { BabbleFlowTheme(false) { PolishingSettingsScreen(app, app.appPrefs(), 0, privateSession = privateSession) {} } }
    /** The plan is read off the main thread. The line node exists with empty text until it answers, so wait for words, not for the node. */
    private fun ready() { compose.waitUntilIdling { compose.onAllNodesWithTag("sample-refusal").fetchSemanticsNodes().isNotEmpty() || lineText().isNotEmpty() } }
    private fun textOf(tag: String) = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().firstOrNull()
        ?.config?.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }
    private fun lineText() = textOf("sample-line").orEmpty()
    /** Wait in real time for the exact refusal being asserted. */
    private fun readyRefusal(text: String) { compose.waitUntilIdling { textOf("sample-refusal") == text } }
    /** Wait in real time for the exact line being asserted. */
    private fun readyLine(text: String) { compose.waitUntilIdling { lineText() == text } }
    private fun hosted() {
        app.saveConnection(ProviderProfile("or", "OpenRouter", "text", "chat", "https://openrouter.ai/api/v1", "m", allowNoKey = true), "")
        PolishFlows.choose(app, true, "or", "m")
    }
    private fun gate(allowed: Boolean) {
        app.saveConnection(ProviderProfile("sp", "Speech", "speech", "transcription", "https://nas.local/v1", "w", allowNoKey = true), "")
        SpeechFlows.save(app, SpeechFlow(2, listOf(FlowStep("sp", addedAt = 1, model = "w")))); assertTrue(SpeechFlows.setCloudAllowed(app, allowed))
    }

    @Test fun `the panel names the destination before the tap and the example is prefilled`() {
        hosted(); gate(true); show(); ready()
        compose.onNodeWithTag("sample-input").performScrollTo().assertTextContains(PolishSample.EXAMPLE)
        compose.onNodeWithTag("sample-line").assertTextContains("Sends this sample to OpenRouter (openrouter.ai)", substring = true)
        compose.onNodeWithTag("sample-run").assertIsEnabled()
        compose.onNodeWithTag("sample-example").assertExists()
        compose.onNodeWithText("Nothing from a sample is saved.").assertExists()
    }
    @Test fun `under the gate and in a Private session the button is disabled with the reason`() {
        hosted(); gate(false); show(); ready()
        readyRefusal(PolishSample.CLOUD_OFF_GATE)
        compose.onNodeWithTag("sample-run").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithTag("sample-refusal").assertTextEquals(PolishSample.CLOUD_OFF_GATE)
    }
    @Test fun `a Private session disables a cloud step and the reason says so`() {
        hosted(); gate(true); show(privateSession = true); ready()
        readyRefusal("Cloud polishing is off while a Private session is on. Finish or discard the recording, or turn the switch off on the Recorder, choose a polishing step on your own network, or choose Remove fillers only.")
        compose.onNodeWithTag("sample-run").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithTag("sample-refusal").assertTextEquals("Cloud polishing is off while a Private session is on. Finish or discard the recording, or turn the switch off on the Recorder, choose a polishing step on your own network, or choose Remove fillers only.")
        // Remove fillers only needs no connection, so the same session may try it.
        compose.onNodeWithTag("polish-style-fillers").performClick()
        readyLine(PolishSample.ON_PHONE)
        compose.onNodeWithTag("sample-run").performScrollTo().assertIsEnabled()
        compose.onNodeWithTag("sample-line").assertTextEquals(PolishSample.ON_PHONE)
    }
    @Test fun `Custom needs a valid draft to try, and the draft need not be saved`() {
        hosted(); gate(true); show(); ready()
        compose.onNodeWithTag("polish-style-custom").performScrollTo().performClick()
        compose.onNodeWithTag("sample-run").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithTag("sample-refusal").assertTextEquals("Write your instructions to try them.")
        compose.onNodeWithTag("custom-editor").performTextInput("Make it bullet points")
        compose.onNodeWithTag("sample-run").performScrollTo().assertIsEnabled()
        assertNull("nothing was saved by typing", app.appPrefs().getString(PolishStyles.PREF_CUSTOM_PROMPT, null))
    }
    @Test fun `trying Remove fillers only shows before and after, and saves nothing`() {
        PolishFlows.save(app, PolishFlow(enabled = true, steps = emptyList()))
        show(); compose.onNodeWithTag("polish-style-fillers").performClick(); ready()
        awaitStartupStamp(app)
        val before = app.appPrefs().all.toMap()
        compose.onNodeWithTag("sample-run").performScrollTo().performClick()
        compose.waitUntilIdling { compose.onAllNodesWithTag("sample-after").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("sample-before").assertTextEquals(PolishSample.EXAMPLE)
        compose.onNodeWithTag("sample-after").assertTextContains("check if we can move the meeting", substring = true)
        compose.onNodeWithText("Accepted").assertExists()
        assertEquals(before, app.appPrefs().all.toMap())
        // Editing the sample drops the stale result.
        compose.onNodeWithTag("sample-input").performTextInput("x")
        compose.onAllNodesWithTag("sample-after").assertCountEquals(0)
    }

    @Test fun `a double tap sends once`() {
        hosted(); gate(true)
        val release = kotlinx.coroutines.CompletableDeferred<Unit>(); var sends = 0
        PolishSample.cleanerFor = { DictationCleaner { _, _, _, _, _ -> sends++; release.await(); DictationCleanupResult("Done.", "cleaned", style = PolishStyles.LIGHT) } }
        try {
            show(); ready()
            compose.onNodeWithTag("sample-run").performScrollTo()
            // Both taps land before the screen recomposes, as a fast double tap can.
            val click = compose.onNodeWithTag("sample-run").fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsActions.OnClick].action!!
            compose.runOnUiThread { click(); click() }
            release.complete(Unit)
            compose.waitUntilIdling { compose.onAllNodesWithTag("sample-after").fetchSemanticsNodes().isNotEmpty() }
            assertEquals(1, sends)
        } finally { PolishSample.cleanerFor = { AndroidDictationCleaner(it) } }
    }

    @Test fun `a failed sample says the words are kept once, in the verdict, with no after row`() {
        val failed = SampleResult(PolishSample.EXAMPLE, null, "Could not polish the sample · original words kept", false)
        compose.setContent { BabbleFlowTheme(false) { PolishStyleContent(PolishStyles.POLISHED, emptyList(), "", "", null, false, "", {}, {}, {}, {}, {}, sample = ui(failed)) } }
        compose.onNodeWithTag("sample-before").performScrollTo().assertTextEquals(PolishSample.EXAMPLE)
        compose.onAllNodesWithText("Could not polish the sample. Your words are kept as they were.").assertCountEquals(1)
        compose.onAllNodesWithTag("sample-after").assertCountEquals(0)
        compose.onAllNodesWithText("Original words kept").assertCountEquals(0)
    }

    // Screenshots

    private fun capture(name: String, dark: Boolean) {
        compose.waitForIdle()
        compose.runOnIdle {
            val view = WindowInspector.getGlobalWindowViews().lastOrNull { it.isShown && it.width > 0 } ?: app.window.decorView
            val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            view.draw(Canvas(bitmap))
            val out = File("../artifacts/screenshots").apply { mkdirs() }
            File(out, "polish-sample-$name-${if (dark) "dark" else "light"}.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            bitmap.recycle()
        }
        assertTrue(File("../artifacts/screenshots/polish-sample-$name-${if (dark) "dark" else "light"}.png").length() > 5_000)
    }
    private fun panel(dark: Boolean, name: String, ui: SampleUi) {
        compose.setContent { BabbleFlowTheme(dark) { PolishStyleContent(PolishStyles.POLISHED, emptyList(), "", "", null, false, "", {}, {}, {}, {}, {}, sample = ui) } }
        compose.onNodeWithTag("sample-input").performScrollTo()
        capture(name, dark)
    }
    private fun ui(result: SampleResult?, refusal: String? = null) = SampleUi(
        PolishSample.EXAMPLE, "Sends this sample to OpenRouter (openrouter.ai). Their terms apply. May be charged.", refusal, false, result, {}, {}, {},
    )
    private val done = SampleResult(PolishSample.EXAMPLE, "So I wanted to check if we can move the meeting to Friday at ten. I don't think Monday works.", "Accepted", true)

    @Test fun `screenshot light result`() = panel(false, "result", ui(done))
    @Test fun `screenshot dark result`() = panel(true, "result", ui(done))
    @Test fun `screenshot light refused`() = panel(false, "refused", ui(null, PolishSample.CLOUD_OFF_PRIVATE))
    @Test fun `screenshot dark refused`() = panel(true, "refused", ui(null, PolishSample.CLOUD_OFF_PRIVATE))
    @Test fun `screenshot dark rejected`() = panel(true, "rejected", ui(SampleResult(PolishSample.EXAMPLE, null, "Polishing changed too much, so your original words were kept", false)))
}

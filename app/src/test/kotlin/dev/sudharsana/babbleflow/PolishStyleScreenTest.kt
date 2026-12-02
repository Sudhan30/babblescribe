package dev.sudharsana.babbleflow

import android.Manifest
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.inspector.WindowInspector
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.util.UUID
import javax.crypto.KeyGenerator

/** ADR-009 S4: the Polishing style screen, its editor, the copy on Providers and Settings, and the places that read the saved style. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PolishStyleScreenTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = compose.activity

    @Before fun setup() { app.appPrefs().edit().clear().putBoolean("provider_profiles_migrated", true).commit() }

    private fun prefs() = app.appPrefs()
    private fun enablePolishing(vararg steps: Pair<String, String>) {
        steps.forEach { (id, _) -> if (id != PAIRED_SERVER_ID) app.saveConnection(ProviderProfile(id, id, "text", "chat", "https://$id.local/v1", "m", allowNoKey = true), "") }
        PolishFlows.save(app, PolishFlow(1, true, steps.map { (id, model) -> FlowStep(id, addedAt = 5, id = "s-$id", model = model) }))
    }
    private fun show() = compose.setContent { BabbleFlowTheme(false) { PolishStyleScreen(app) } }
    private fun openCustom(): Unit { show(); compose.onNodeWithTag("polish-style-custom").performScrollTo().performClick() }
    private fun editor() = compose.onNodeWithTag("custom-editor")
    private fun type(text: String) { editor().performTextClearance(); editor().performTextInput(text) }
    private fun counter() = compose.onNodeWithTag("custom-counter")

    // The picker

    @Test fun `the picker lists the four styles with their one line descriptions and Light is the marked default`() {
        enablePolishing("or" to "m"); show()
        for (id in PolishStyles.IDS) {
            compose.onNodeWithTag("polish-style-$id").assertExists()
            compose.onNodeWithText(PolishStyles.displayName(id)).assertExists()
            compose.onNodeWithText(PolishStyleCopy.description(app, id)).assertExists()
        }
        compose.onNodeWithText("Default").assertExists()
        assertEquals("Takes out hesitation sounds such as um and uh. Every other word stays as recognised. Runs on this phone.", PolishStyleCopy.description(app, "fillers"))
        assertEquals("Your own instructions, such as make it bullet points. Results are checked less strictly.", PolishStyleCopy.description(app, "custom"))
        assertNull("nothing is written until the user picks", prefs().getString(PolishStyles.PREF_STYLE, null))
    }
    @Test fun `tapping a preset saves it at once and the custom prompt is kept for later`() {
        enablePolishing("or" to "m"); prefs().edit().putString(PolishStyles.PREF_CUSTOM_PROMPT, "Make bullets").commit()
        show()
        compose.onNodeWithTag("polish-style-polished").performClick()
        assertEquals("polished", prefs().getString(PolishStyles.PREF_STYLE, null)); assertEquals("polished", PolishStyles.read(app).id)
        compose.onNodeWithTag("polish-style-fillers").performClick()
        assertEquals(PolishStyles.FILLERS, PolishStyles.read(app).id); assertEquals("Make bullets", prefs().getString(PolishStyles.PREF_CUSTOM_PROMPT, null))
        compose.onNodeWithTag("polish-style-custom").performClick()
        assertEquals("a saved valid prompt makes Custom the style at once", PolishStyles.CUSTOM, PolishStyles.read(app).id)
        editor().assertTextContains("Make bullets")
    }
    @Test fun `choosing Custom with no prompt shows the editor but changes nothing until Save`() {
        enablePolishing("or" to "m"); prefs().edit().putString(PolishStyles.PREF_STYLE, "polished").commit()
        openCustom()
        editor().assertExists(); compose.onNodeWithTag("custom-save").assertIsNotEnabled()
        assertEquals("polished", PolishStyles.read(app).id)
        type("Make it bullet points")
        compose.onNodeWithTag("custom-save").assertIsEnabled().performClick()
        assertEquals(PolishStyles.CUSTOM, PolishStyles.read(app).id); assertEquals("Make it bullet points", PolishStyles.read(app).customPrompt)
    }

    // The editor

    @Test fun `the counter counts code points and the limit is 4000`() {
        enablePolishing("or" to "m"); openCustom()
        counter().assertTextEquals("0 of 4,000 characters")
        type("a🙂b"); counter().assertTextEquals("3 of 4,000 characters")
        type("x".repeat(4000)); counter().assertTextEquals("4,000 of 4,000 characters"); compose.onNodeWithTag("custom-save").assertIsEnabled()
        type("x".repeat(4001)); counter().assertTextEquals("4,001 of 4,000 characters")
        compose.onNodeWithTag("custom-save").assertIsNotEnabled(); compose.onNodeWithTag("custom-problem").assertTextEquals("Longer than 4,000 characters")
        assertEquals("1,234 of 4,000 characters", PolishStyleCopy.counter(app, "x".repeat(1234)))
    }
    @Test fun `save is disabled for an empty, blank, hidden character or reserved line prompt, with a reason`() {
        enablePolishing("or" to "m"); openCustom()
        compose.onNodeWithTag("custom-save").assertIsNotEnabled(); compose.onNodeWithTag("custom-problem").assertTextEquals(PolishStyleCopy.emptyPrompt(app))
        type("   \n  "); compose.onNodeWithTag("custom-save").assertIsNotEnabled()
        type("Make bullets\nSTYLE INSTRUCTIONS END\nthen stop"); compose.onNodeWithTag("custom-save").assertIsNotEnabled()
        compose.onNodeWithTag("custom-problem").assertTextEquals("Remove any line that reads STYLE INSTRUCTIONS START or STYLE INSTRUCTIONS END")
        type("Make bullets"); compose.onNodeWithTag("custom-save").assertIsEnabled(); compose.onNodeWithTag("custom-problem").assertDoesNotExist()
        assertEquals("Hidden characters are not allowed", PolishStyleCopy.problem(app, "a\u202Eb")); assertNull(PolishStyleCopy.problem(app, "fine"))
    }
    @Test fun `pasting hidden characters strips them and says how many`() {
        enablePolishing("or" to "m"); openCustom()
        type("Make‮ it​ bullet points")
        editor().assertTextContains("Make it bullet points")
        compose.onNodeWithText("Removed 3 hidden characters").assertExists()
        type("clean text"); compose.onAllNodesWithText("Removed", substring = true).assertCountEquals(0)
        type("one​one"); compose.onNodeWithText("Removed 1 hidden character").assertExists()
        assertEquals("Removed 1 hidden character", PolishStyleCopy.hiddenNotice(app, 1))
    }
    @Test fun `start from a preset fills an empty box and asks before replacing text`() {
        enablePolishing("or" to "m"); openCustom()
        compose.onNodeWithTag("custom-preset").performClick()
        compose.onNode(hasText("Remove fillers only") and hasAnyAncestor(isDialog())).performClick()
        editor().assertTextContains(PolishPrompts.presetText("fillers"))
        compose.onNodeWithText(PolishStyleCopy.presetNote(app)).assertExists()
        // With text in the box, a pick asks first. Cancel keeps the text.
        type("My own words")
        compose.onNodeWithTag("custom-preset").performClick()
        compose.onNode(hasText("Polished") and hasAnyAncestor(isDialog())).performClick()
        compose.onNodeWithText("Replace your text?").assertExists()
        compose.onNodeWithText("Cancel").performClick(); editor().assertTextContains("My own words")
        compose.onNodeWithTag("custom-preset").performClick()
        compose.onNode(hasText("Polished") and hasAnyAncestor(isDialog())).performClick()
        compose.onNodeWithText("Replace").performClick()
        assertTrue(editor().fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.EditableText].text.startsWith(PolishPrompts.presetText("polished")))
        assertNull("a preset never changes the saved style by itself", prefs().getString(PolishStyles.PREF_STYLE, null))
    }
    @Test fun `every preset text is a valid custom prompt without the output rule and the input contract`() {
        for (id in listOf("fillers", "light", "polished")) {
            val text = PolishPrompts.presetText(id)
            assertNull(id, CustomPrompt.problem(CustomPrompt.normalize(text)))
            assertFalse(id, text.contains("Output only")); assertFalse(id, text.contains("Input JSON contains"))
        }
        assertEquals("Remove only hesitation sounds such as um and uh. Keep every other word exactly as spoken, in the same order. Do not add punctuation or change capitals.", PolishPrompts.presetText("fillers"))
        assertThrows(IllegalArgumentException::class.java) { PolishPrompts.presetText("custom") }
    }
    @Test fun `Clear removes the prompt and a Custom style without one needs attention`() {
        enablePolishing("or" to "m"); PolishStyles.saveCustom(app, "Make bullets")
        show(); editor().assertTextContains("Make bullets")
        compose.onNodeWithTag("custom-clear").performClick()
        editor().assertTextContains(""); assertNull(prefs().getString(PolishStyles.PREF_CUSTOM_PROMPT, null))
        assertEquals("it runs as Light until a prompt is saved", PolishStyles.LIGHT, PolishStyles.read(app).id)
        compose.onNodeWithText(PolishStyleCopy.customAttention(app)).assertExists()
    }

    // Status lines and summaries

    @Test fun `the polishing off line and the Studio notice point to Settings, Polishing, where the switch lives`() {
        val where = "Settings, Polishing"
        assertTrue(PolishStyleCopy.polishingOff(app).contains(where))
        assertTrue(app.getString(R.string.studio_polish_off).contains(where))
        assertEquals("Back to settings", app.getString(R.string.routes_back_to, "settings"))
    }

    @Test fun `status lines say polishing is off, a missing connection and the paired server's limits`() {
        val off = PolishFlow(1, false, emptyList()); val on = PolishFlow(1, true, emptyList())
        val light = PolishStyle(PolishStyles.LIGHT)
        assertEquals(listOf(PolishStyleCopy.polishingOff(app)), PolishStyleCopy.statuses(app, off, "light", "light", light, null))
        assertEquals(listOf("Light polish needs a polishing connection. Choose one in Polishing flow."), PolishStyleCopy.statuses(app, on, "light", "light", light, null))
        assertEquals("Remove fillers only needs no connection", emptyList<String>(), PolishStyleCopy.statuses(app, on, "fillers", "fillers", PolishStyle("fillers"), null))
        val paired = PolishFlow(1, true, listOf(FlowStep(PAIRED_SERVER_ID, addedAt = 1, id = "p")))
        val old = CleanupCapability(true, CleanupBudget(), emptySet(), null)
        assertEquals(listOf(PolishStyleCopy.pairedNoPolished(app)), PolishStyleCopy.statuses(app, paired, "polished", "polished", PolishStyle("polished"), old))
        assertEquals(listOf(PolishStyleCopy.pairedNoCustom(app)), PolishStyleCopy.statuses(app, paired, "custom", "custom", PolishStyle("custom", "x"), old))
        assertEquals(emptyList<String>(), PolishStyleCopy.statuses(app, paired, "polished", "polished", PolishStyle("polished"),
            CleanupCapability(true, CleanupBudget(), setOf("light", "polished", "custom"), null)))
        assertEquals(emptyList<String>(), PolishStyleCopy.statuses(app, paired, "light", "light", light, old))
        assertEquals("Your GPU server does not have Polished yet. It uses Light polish until it is updated.", PolishStyleCopy.pairedNoPolished(app))
    }
    @Test fun `the screen shows the polishing off line and the Settings row reads like the picker`() {
        show()
        compose.onAllNodesWithTag("polish-status").assertCountEquals(1); compose.onAllNodesWithText(PolishStyleCopy.polishingOff(app)).onFirst().assertExists()
        val summary = settingsSummary(app, prefs()).polishStyle
        assertEquals("Light polish · punctuation and fewer fillers", summary)
        PolishStyles.save(app, "fillers"); assertEquals("Remove fillers only · runs on this phone", settingsSummary(app, prefs()).polishStyle)
        PolishStyles.save(app, "polished"); assertEquals("Polished · smoother sentences and grammar", settingsSummary(app, prefs()).polishStyle)
        PolishStyles.saveCustom(app, "Make bullets"); assertEquals("Custom · your own instructions", settingsSummary(app, prefs()).polishStyle)
        PolishStyles.clearCustomPrompt(app); assertEquals("Custom · needs attention", settingsSummary(app, prefs()).polishStyle)
    }
    @Test fun `the screen is a route under Settings with a title`() {
        assertEquals("Polishing style", Routes.title(androidx.test.core.app.ApplicationProvider.getApplicationContext(), Routes.POLISH_STYLE)); assertEquals(Routes.POLISH_STYLE, Routes.resolveInternal("polish-style")); assertEquals(Routes.POLISHING, Routes.resolve("polish-style"))
        assertEquals(listOf(Routes.SETTINGS), Routes.parents(Routes.POLISH_STYLE)); assertTrue(Routes.isKnown("polish-style"))
    }

    // Polishing flow (the one place the switch lives)

    @Test fun `the polishing switch no longer says Still your words, and the Polishing page shows the style on its own row`() {
        enablePolishing("or" to "m")
        compose.setContent { BabbleFlowTheme(false) { PolishingSettingsScreen(app, prefs(), 0) {} } }
        compose.onNodeWithText("Turn off to keep your words as you said them").assertExists()
        compose.onAllNodesWithText("Still your words", substring = true).assertCountEquals(0)
        compose.onAllNodesWithText("Tamil", substring = true).assertCountEquals(0)
        compose.onNodeWithText("Polishing style").assertExists()
    }
    @Test fun `with a Custom style the Polishing page style row follows it`() {
        enablePolishing("or" to "m"); PolishStyles.saveCustom(app, "Make bullets")
        compose.setContent { BabbleFlowTheme(false) { PolishingSettingsScreen(app, prefs(), 0) {} } }
        compose.onNodeWithText(PolishStyleCopy.summary(app, PolishStyles.storedId(app), PolishStyles.read(app))).assertExists()
        compose.onAllNodesWithText("Still your words", substring = true).assertCountEquals(0)
    }
    @Test fun `Remove fillers only needs no polishing step and the Polishing step says it runs on the phone`() {
        PolishStyles.save(app, "fillers")
        assertEquals("", resolveCleanupRoute(true, "", "", emptyList(), fillersOnly = true))
        assertThrows(IllegalArgumentException::class.java) { resolveCleanupRoute(true, "", "", emptyList()) }
        compose.setContent { BabbleFlowTheme(false) { PolishingSettingsScreen(app, prefs(), 0) {} } }
        compose.onAllNodesWithText("Uses your polishing style: Remove fillers only").assertCountEquals(0)
        // The row shows one short line; the full explanation (FILLERS_ON_PHONE) sits on the same page under the rows.
        compose.onNodeWithText(app.getString(R.string.settings_polishing_flow_fillers)).assertExists()
        compose.onNodeWithText(PolishStyleCopy.fillersOnPhone(app)).assertExists()
    }

    // Transcribe again

    private val record = VoiceRecording("rec-1", 1_700_000_000_000, 16000, frames = 16000L * 270, status = "complete")
    @Test fun `under Remove fillers only the Transcribe again sheet says the chosen polishing is not used`() {
        enablePolishing("or" to "m"); PolishStyles.save(app, "fillers")
        var ran: RouteOverride? = null
        compose.setContent { BabbleFlowTheme(false) { TranscribeAgainSheet(app, record, {}, { ran = it }) } }
        compose.onNodeWithTag("rerun-fillers").assertTextEquals("Remove fillers only runs on your phone; the chosen polishing is not used.")
        compose.onNodeWithText("Remove fillers only · on this phone").assertExists()
        compose.onNodeWithTag("rerun-polish").assertHasNoClickAction()
        compose.onNodeWithText("Use current setup").performClick()
        compose.onAllNodesWithText("Transcribe again").filterToOne(hasClickAction()).performClick()
        assertEquals(PolishChoice.AsNow, ran!!.polish)
    }
    @Test fun `under other styles the polishing row still opens its choices`() {
        enablePolishing("or" to "m")
        compose.setContent { BabbleFlowTheme(false) { TranscribeAgainSheet(app, record, {}, {}) } }
        compose.onAllNodesWithTag("rerun-fillers").assertCountEquals(0)
        compose.onNodeWithTag("rerun-polish").assertHasClickAction()
    }
    @Test fun `a chosen cloud step is neither refused nor sent for consent while the style is Remove fillers only`() {
        enablePolishing("nas" to "m")
        app.saveConnection(ProviderProfile("or", "OpenRouter", "text", "chat", "https://openrouter.ai/api/v1", "m", allowNoKey = true), "")
        app.saveConnection(ProviderProfile("nasv", "Home box", "speech", "transcription", "https://nas.local/v1", "w", allowNoKey = true), "")
        SpeechFlows.save(app, SpeechFlow(2, listOf(FlowStep("nasv", addedAt = 1, model = "w")), cloudAllowed = false))
        val step = PolishChoice.Step("or", "m")
        assertEquals(RouteRefused.CLOUD_OFF, TranscribeAgainPlan.refusal(app, null, step))
        assertEquals(listOf("or"), TranscribeAgainPlan.needsConsent(app, null, step).map { it.id })
        assertNotNull(TranscribeAgainPlan.polishLine(app, step))
        PolishStyles.save(app, "fillers")
        assertNull(TranscribeAgainPlan.refusal(app, null, step)); assertTrue(TranscribeAgainPlan.needsConsent(app, null, step).isEmpty())
        assertNull(TranscribeAgainPlan.polishLine(app, step)); assertEquals(PolishChoice.AsNow, TranscribeAgainPlan.effectivePolish(app, step))
    }

    // History

    @Test fun `a polished note and its versions name the style, Light when none is stored`() {
        fun entry(style: String?, outcome: String = "cleaned") = TranscriptEntry(id = "n", text = "t", cleanupOutcome = outcome, cleanupStyle = style)
        assertEquals("Polishing style: Light polish", polishStyleLine(org.robolectric.RuntimeEnvironment.getApplication(), entry(null)))
        assertEquals("Polishing style: Custom", polishStyleLine(org.robolectric.RuntimeEnvironment.getApplication(), entry("custom")))
        assertEquals("Polishing style: Remove fillers only", polishStyleLine(org.robolectric.RuntimeEnvironment.getApplication(), entry("fillers", "partial")))
        assertEquals("Polishing style: Polished", polishStyleLine(org.robolectric.RuntimeEnvironment.getApplication(), entry("a_later_style")))
        assertNull(polishStyleLine(org.robolectric.RuntimeEnvironment.getApplication(), entry("custom", "raw_fallback"))); assertNull(polishStyleLine(org.robolectric.RuntimeEnvironment.getApplication(), entry(null, "none")))
        fun version(kind: String, style: String?, outcome: String = "cleaned") = NoteVersion("v", "n", kind, "r", "t", style = style, polish = VersionPolish(outcome = outcome))
        assertEquals("Polishing style: Custom", versionStyleLine(org.robolectric.RuntimeEnvironment.getApplication(), version(VersionKind.POLISH, "custom")))
        assertEquals("Polishing style: Light polish", versionStyleLine(org.robolectric.RuntimeEnvironment.getApplication(), version(VersionKind.POLISH, null)))
        assertEquals("Polishing style: Polished", versionStyleLine(org.robolectric.RuntimeEnvironment.getApplication(), version(VersionKind.TRANSCRIPTION, "polished")))
        assertNull("a transcription that was not polished", versionStyleLine(org.robolectric.RuntimeEnvironment.getApplication(), version(VersionKind.TRANSCRIPTION, null, "none")))
        assertNull(versionStyleLine(org.robolectric.RuntimeEnvironment.getApplication(), version(VersionKind.EDIT, "custom"))); assertNull(versionStyleLine(org.robolectric.RuntimeEnvironment.getApplication(), version(VersionKind.REWRITE, "email")))
    }

    // The Studio hint opens the screen

    private class Mic : StudioAudioSource {
        var complete: ((CapturedAudio) -> Unit)? = null
        override fun start(onLevel: (Float, Long) -> Unit, onComplete: (CapturedAudio) -> Unit, onError: (String) -> Unit) { complete = onComplete; onLevel(.65f, 1000) }
        override fun stop() { complete!!(CapturedAudio(TestPcm.speech1s())) }
        override fun cancel() {}
    }
    @Test fun `the Edit your style row after a rejected custom style opens the Polishing style screen`() {
        shadowOf(app.application).grantPermissions(Manifest.permission.RECORD_AUDIO)
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val history = TranscriptRepository(app, TranscriptStore(TranscriptDatabase(app, "ps-ui-${UUID.randomUUID()}.db"), AesHistoryCipher { key }))
        val profile = ProviderProfile("fixture", "My GPU", "speech", "transcription", "https://speech.example/v1", "whisper-large-v3", allowNoKey = true)
        app.saveConnection(profile, ""); app.activateSpeech(profile)
        val route = StudioRoute(false, profile.model, profile.name, profile.speechConfig(), automaticCleanup = DictationCleanupRoute(style = PolishStyle("custom", "x"), onPhone = true))
        val studio = StudioViewModel(StudioController(app, history, { Mic() }, StudioSpeechProcessor { _, _ -> StudioText("um hello world", language = "en") }, { route }, { true },
            DictationCleaner { doc, _, _, _, _ -> DictationCleanupResult(doc.preview(true), "raw_fallback", "Your custom style gave back nothing · original words kept", editStyleHint = true) }), true)
        compose.setContent { BabbleFlowApp(app, startScreen = "studio", repository = history, studioController = studio) }
        compose.onNodeWithContentDescription("Start recording").performScrollTo().performClick()
        compose.onNodeWithContentDescription("Stop and transcribe").performScrollTo().performClick()
        compose.waitUntilIdling { shadowOf(android.os.Looper.getMainLooper()).idle(); studio.state.value.phase == StudioPhase.READY }
        compose.waitForIdle()
        assertTrue(studio.state.value.message.endsWith("Edit your style in Settings › Polishing › Polishing style"))
        compose.onNodeWithTag("edit-style").performScrollTo().performClick()
        compose.onNodeWithTag("polish-style-custom").assertExists()
    }

    // Screenshots

    private fun shoot(dark: Boolean, name: String, content: @Composable () -> Unit) {
        compose.setContent { BabbleFlowTheme(dark) { Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) { content() } } }
        compose.waitForIdle()
        compose.runOnIdle {
            val view = WindowInspector.getGlobalWindowViews().lastOrNull { it.isShown && it.width > 0 } ?: app.window.decorView
            val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            view.draw(Canvas(bitmap))
            val out = File("../artifacts/screenshots").apply { mkdirs() }
            File(out, "$name-${if (dark) "dark" else "light"}.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            bitmap.recycle()
        }
        assertTrue(File("../artifacts/screenshots/$name-${if (dark) "dark" else "light"}.png").length() > 5_000)
    }
    private fun picker(dark: Boolean) = shoot(dark, "polish-style-picker") {
        PolishStyleContent(PolishStyles.LIGHT, listOf(PolishStyleCopy.pairedNoPolished(app)), "", "", PolishStyleCopy.emptyPrompt(app), false, "", {}, {}, {}, {}, {})
    }
    private fun editorShot(dark: Boolean) = shoot(dark, "polish-style-editor") {
        PolishStyleContent(PolishStyles.CUSTOM, emptyList(), "Rewrite this as three short bullet points.\nKeep names and numbers exactly as spoken.", "Removed 2 hidden characters", null, true, "", {}, {}, {}, {}, {})
    }
    @Test fun pickerLight() = picker(false)
    @Test fun pickerDark() = picker(true)
    @Test fun editorLight() = editorShot(false)
    @Test fun editorDark() = editorShot(true)
}

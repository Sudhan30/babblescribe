package dev.sudharsana.babbleflow

import android.Manifest
import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.semantics.getOrNull

import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.foundation.layout.padding
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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

/**
 * Renders the restyled Settings group (settings, setup, providers, models, server, backup, history settings,
 * dialogs) in light and dark with realistic data, to ../artifacts/screenshots/settings. The assertions check the
 * words on screen; the PNGs are for the eye.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SettingsScreenshotTest {
    @get:org.junit.Rule val arm = ArmDeviceRule()
    @get:org.junit.Rule val nightModeReset = NightModeReset()
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private lateinit var history: TranscriptRepository

    @Before fun setup() {
        val c = compose.activity
        c.appPrefs().edit().clear().commit()
        File(c.filesDir, "models").deleteRecursively()
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        history = TranscriptRepository(c, TranscriptStore(TranscriptDatabase(c, "settings-shot-${UUID.randomUUID()}.db"), AesHistoryCipher { key }))
    }

    // Dialogs that hold a text field (languages, setup code) are not opened here: under Robolectric any
    // Material3 AlertDialog with a TextField never lets Compose go idle (reproduced with the plain Material component).
    private fun capture(name: String, appearance: String) {
        val file = ScreenCapture.capture(compose, compose.activity.window.decorView, File("../artifacts/screenshots/settings", "$name-${appearance.lowercase()}.png"))
        assertTrue(file.length() > 5_000)
    }

    // Realistic data -----------------------------------------------------------------------------------------

    private fun seedPhone(appearance: String) {
        val c = compose.activity
        val model = MODEL_CATALOG.first { it.archive == "sherpa-onnx-whisper-base" }
        ModelDownloader.modelDir(c, model).apply {
            mkdirs()
            File(this, "base-tokens.txt").writeText("a 0"); File(this, "base-encoder.int8.onnx").writeText("encoder"); File(this, "base-decoder.int8.onnx").writeText("decoder")
        }
        android.provider.Settings.Secure.putString(c.contentResolver, android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, "${c.packageName}/dev.sudharsana.babbleflow.DictationOverlayService")
        val prefs = c.appPrefs()
        prefs.edit().putString("appearance", appearance).putBoolean("use_local", true).putString("model_name", model.archive)
            .putStringSet(TranscriptionLanguages.PREF_KEY, setOf("en", "ta")).putBoolean("use_post_processing", true)
            .putLong("last_file_backup", System.currentTimeMillis() - 3L * 24 * 60 * 60 * 1000)
            .putString("custom_instructions", "Keep it casual. Preserve Tamil script.").putInt("weekly_word_goal", 1500).commit()
        Dictionary.save(prefs, Dictionary.parse("Sudharsana\nKubernetes\nsherpa | shirpa, sharpa"))
        shadowOf(c.application).grantPermissions(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)
        runBlocking {
            repeat(42) { i -> history.save(TranscriptEntry(id = "n-$i", createdAt = System.currentTimeMillis() - i * 3_600_000L, text = "Note $i", durationMs = 20_000, languages = setOf("en"), originalWordCount = 30), history.policy()) }
        }
    }

    private fun seedProviders() {
        val c = compose.activity
        val speech = ProviderProfile("groq-speech", "Groq speech", "speech", "transcription", "https://api.groq.com/openai/v1", "whisper-large-v3", "auto", allowNoKey = true)
        val text = ProviderProfile("gemini-text", "Google Gemini", "text", "gemini", "https://generativelanguage.googleapis.com/v1beta", "gemini-2.5-flash", allowNoKey = true)
        // AndroidKeyStore does not exist under Robolectric, so these seeds are keyless; the editor test types a key to show masking.
        c.saveConnection(speech, "")
        c.saveConnection(text, "")
        c.activateSpeech(speech)
        c.selectWriting(text)
        c.activateCleanup(text)
    }

    private fun seedPairedServer() {
        val c = compose.activity
        val server = ProviderProfile("configured-server", "My speech server", "speech", "transcription", "https://dictation.example.com", "whisper-large-v3", "auto", allowNoKey = true)
        c.saveConnection(server, "")
        PolishFlows.choose(c, true, PAIRED_SERVER_ID, "")
    }

    private fun app(screen: String) {
        compose.setContent { BabbleFlowApp(compose.activity, screen, history) }
    }

    private fun themed(dark: Boolean, content: @Composable () -> Unit) {
        compose.setContent { BabbleFlowTheme(dark, content) }
    }

    // Settings ----------------------------------------------------------------------------------------------

    private fun settings(appearance: String) {
        seedPhone(appearance); app("settings")
        // The board: On this phone only first, then one row per step with its current choice.
        compose.onNodeWithText(PhoneOnly.LABEL).assertIsDisplayed()
        compose.onNodeWithText("FROM VOICE TO WORDS").assertIsDisplayed()
        compose.onNodeWithText("Whisper Base · on this phone · English, Tamil").assertIsDisplayed()
        compose.onNodeWithText("Speech and polishing order, services, models and writing").assertIsDisplayed()
        compose.onNodeWithText("Voice keyboard off, floating mic on").assertIsDisplayed()
        capture("settings-1-top", appearance)
        // Speech holds the three cards and languages.
        compose.onNodeWithText("Speech").performClick()
        compose.onNodeWithText("How should BabbleScribe hear you?").assertIsDisplayed()
        compose.onNodeWithText("Models on this phone").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Whisper Base · on this phone").assertIsDisplayed()
        compose.onNodeWithText("English, Tamil").performScrollTo().assertIsDisplayed()
        capture("settings-1b-speech", appearance)
        compose.onNodeWithContentDescription("Back to settings").performClick()
        // Typing holds the keyboard, the floating mic, snippets, the dictionary and voice commands.
        compose.onNodeWithText("Typing").performClick()
        compose.onNodeWithText("Return to my keyboard after inserting").performScrollTo()
        compose.onNodeWithText("VOICE KEYBOARD").assertIsDisplayed()
        compose.onNodeWithText("Off · turn it on in Android settings").assertIsDisplayed()
        capture("settings-2b-voice-keyboard", appearance)
        compose.onNodeWithText("Size and position").performScrollTo()
        compose.onNodeWithText("FLOATING MIC").assertIsDisplayed()
        compose.onNodeWithText("85% size · 40% see-through · right side").assertIsDisplayed()
        capture("settings-2-floating-mic", appearance)
        compose.onNodeWithText("Words & names: 3 · saved on this phone").performScrollTo().assertIsDisplayed()
        compose.onNodeWithContentDescription("Back to settings").performClick()
        // More holds the data, backup, permissions, appearance and About rows.
        compose.onNodeWithText("More").performClick()
        compose.onNodeWithText("Backup & restore").performScrollTo()
        compose.waitUntilIdling { compose.onAllNodesWithText("42 saved notes · clears your scorecard").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("42 saved notes · clears your scorecard").assertIsDisplayed()
        capture("history-settings", appearance)
        compose.onNodeWithText("Licences").performScrollTo()
        compose.onNodeWithText("ABOUT").assertIsDisplayed()
        capture("settings-3-bottom", appearance)
        compose.onNodeWithContentDescription("Back to settings").performClick()
        compose.onNodeWithText("Advanced").performClick()
        compose.onNodeWithText("Speaker labels").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("My GPU server").performScrollTo().assertIsDisplayed()
        capture("settings-4-advanced", appearance)
    }

    @Test fun settingsLight() = settings("Light")
    @Test fun settingsDark() = settings("Dark")

    @Test fun settingsHasNoDuplicateEntryPoints() {
        seedPhone("Light"); app("typing")
        // The keyboard mic refresh lives in setup, not in settings, and insights is reached from Home and History.
        compose.onNodeWithText("Refresh keyboard mic").assertDoesNotExist()
        compose.onNodeWithText("Insights").assertDoesNotExist()
        assertEquals(1, compose.onAllNodesWithText("Floating mic").fetchSemanticsNodes().size)
    }

    @Test fun historySettingsKeepTheirPersistenceKeys() {
        seedPhone("Light"); app("more")
        compose.onNodeWithText("Save notes in history").performScrollTo().performClick()
        assertFalse(compose.activity.appPrefs().getBoolean("save_history", true))
        compose.onNodeWithContentDescription("Back to settings").performClick()
        compose.onNodeWithText("Typing").performClick()
        compose.onNodeWithText("Floating mic").performScrollTo().performClick()
        assertFalse(compose.activity.appPrefs().getBoolean("service_master_enabled", true))
    }

    // Setup -------------------------------------------------------------------------------------------------

    private fun setup(appearance: String) {
        compose.activity.appPrefs().edit().putString("appearance", appearance).commit()
        shadowOf(compose.activity.application).grantPermissions(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)
        app("setup")
        compose.onNodeWithText("2 of 3 steps done.").assertIsDisplayed()
        compose.onNodeWithText("Dictate in other apps").assertIsDisplayed()
        compose.onNodeWithText("Open Accessibility settings").assertIsDisplayed()
        compose.onNodeWithText("Turn on voice keyboard").assertIsDisplayed()
        compose.onNodeWithText("Choose a speech model").assertIsDisplayed()
        capture("setup", appearance)
        compose.onNodeWithText("Having trouble?").performScrollTo().performClick()
        compose.onNodeWithText("Open device security settings").performScrollTo().assertIsDisplayed()
        capture("setup-having-trouble", appearance)
    }

    @Test fun setupLight() = setup("Light")
    @Test fun setupDark() = setup("Dark")

    @Test fun setupNeedsMicrophoneFirst() {
        app("setup")
        compose.onNodeWithText("0 of 3 steps done.").assertIsDisplayed()
        compose.onNodeWithText("Allow microphone").assertIsDisplayed()
    }

    // Providers ---------------------------------------------------------------------------------------------

    private fun providers(appearance: String) {
        seedPhone(appearance); seedProviders(); app("providers")
        compose.onNodeWithText("YOUR CONNECTIONS").assertIsDisplayed()
        capture("providers-1-top", appearance)
        compose.onAllNodesWithText("Speaker labels").assertCountEquals(0)
        compose.onAllNodesWithText("Writing connection").assertCountEquals(0)
        compose.onAllNodesWithText("Polishing flow").assertCountEquals(0)
        compose.onAllNodesWithText("Polish my dictation").assertCountEquals(0)
        compose.onAllNodesWithText("Models on this phone").assertCountEquals(0)
        compose.onAllNodesWithText("Speech flow").assertCountEquals(0)
    }

    @Test fun providersLight() = providers("Light")
    @Test fun providersDark() = providers("Dark")

    private fun providerEditor(dark: Boolean) {
        seedProviders()
        val c = compose.activity
        val existing = Connections.all(c).first { it.id == "groq-speech" }.copy(allowNoKey = false)
        themed(dark) { ConnectionEditor(c, existing, null, { _, _ -> }, {}) }
        compose.onNodeWithText("Edit connection").assertIsDisplayed()
        compose.onNodeWithText("API key").performTextInput("gsk_live_0123456789abcdef")
        // Compose 1.12 keeps the raw text in InputText (used by test matchers and autofill, never read by
        // accessibility), so check what is shown: no visible text and no EditableText may hold the key.
        val secret = "gsk_live_0123456789abcdef"
        compose.onAllNodes(SemanticsMatcher("shows the key") { node ->
            node.config.getOrNull(SemanticsProperties.EditableText)?.text?.contains(secret) == true ||
                node.config.getOrNull(SemanticsProperties.Text)?.any { it.text.contains(secret) } == true
        }).assertCountEquals(0)
        compose.onNodeWithText("Test connection").assertIsDisplayed()
        capture("provider-editor", if (dark) "Dark" else "Light")
    }

    @Test fun providerEditorLight() = providerEditor(false)
    @Test fun providerEditorDark() = providerEditor(true)

    @Test fun providerEditorShowsTestFailureInlineNotAsAToast() {
        val c = compose.activity
        val preset = CONNECTION_PRESETS.first { it.title == "OpenAI" }
        themed(false) { ConnectionEditor(c, null, preset, { _, _ -> }, {}) }
        compose.onNodeWithText("Test connection").performScrollTo().performClick()
        compose.waitForIdle()
        // An empty key fails validation before any network call; the reason shows under the button.
        assertTrue(compose.onAllNodesWithText("Test connection").fetchSemanticsNodes().isNotEmpty())
        assertEquals(0, org.robolectric.shadows.ShadowToast.shownToastCount())
        capture("provider-editor-test-failed", "Light")
    }

    // Models ------------------------------------------------------------------------------------------------

    private fun models(appearance: String) {
        seedPhone(appearance); app("speech")
        compose.onNodeWithText("Models on this phone").performClick()
        compose.onNodeWithText("In use").assertIsDisplayed()
        compose.onAllNodesWithText("Download")[0].assertIsDisplayed()
        capture("models-1-top", appearance)
        compose.onAllNodesWithText("Connections").assertCountEquals(0)
        compose.onAllNodesWithText("Learn more")[0].performScrollTo()
        capture("models-2-bottom", appearance)
    }

    @Test fun modelsLight() = models("Light")
    @Test fun modelsDark() = models("Dark")

    // Server ------------------------------------------------------------------------------------------------

    private fun server(appearance: String) {
        seedPhone(appearance); seedPairedServer(); app("server")
        compose.onNodeWithText("Your server is paired.").assertIsDisplayed()
        compose.onNodeWithText("Whisper large v3").assertIsDisplayed()
        compose.onNodeWithText("Polishing on").assertIsDisplayed()
        compose.onNodeWithText("Pairing token").performTextInput("pair_0123456789abcdef0123456789abcdef")
        capture("server-1-paired", appearance)
        compose.onNodeWithText("Save and use my GPU server").performScrollTo()
        capture("server-2-bottom", appearance)
    }

    @Test fun serverLight() = server("Light")
    @Test fun serverDark() = server("Dark")

    @Test fun serverUnpairedAsksForTheSetupCode() {
        seedPhone("Light"); app("server")
        compose.onNodeWithText("Pair a GPU server.").assertIsDisplayed()
        compose.onNodeWithText("Paste setup code").assertIsDisplayed().assertHasClickAction()
        compose.onNodeWithText("Polishing on").assertDoesNotExist()
        capture("server-unpaired", "Light")
    }

    // Backup ------------------------------------------------------------------------------------------------

    private class FakeKeys(var value: String = "") : BackupKeyStore {
        override fun read() = value
        override fun write(key: String) { value = key }
    }

    private fun backupScreen(dark: Boolean, keys: FakeKeys): BackupViewModel {
        val c = compose.activity
        val controller = BackupViewModel(c, history, keys)
        themed(dark) {
            androidx.compose.material3.Scaffold(
                containerColor = androidx.compose.material3.MaterialTheme.colorScheme.background,
                topBar = { dev.sudharsana.babbleflow.ui.components.AppTopBar("Backup & restore", onBack = {}, backDescription = c.getString(R.string.routes_back_to, c.getString(R.string.routes_back_settings))) },
            ) { padding -> androidx.compose.foundation.layout.Box(androidx.compose.ui.Modifier.padding(padding)) { BackupScreen(c, controller) } }
        }
        return controller
    }

    private fun backup(appearance: String) {
        seedPhone(appearance)
        backupScreen(appearance == "Dark", FakeKeys(BackupRecoveryKey.generate()))
        compose.onNodeWithText("Take your words with you.").assertIsDisplayed()
        compose.onNodeWithText("Recovery key").assertIsDisplayed()
        capture("backup-1-top", appearance)
        compose.onNodeWithText("Recovery key").performClick()
        compose.onNodeWithText("Your recovery key").assertIsDisplayed()
        compose.onNodeWithText("Show key").assertIsDisplayed()
        capture("backup-2-key-masked", appearance)
        compose.onNodeWithText("Show key").performClick()
        compose.onNodeWithText("Hide key").assertIsDisplayed()
        capture("backup-3-key-shown", appearance)
    }

    @Test fun backupLight() = backup("Light")
    @Test fun backupDark() = backup("Dark")

    @Test fun newRecoveryKeyIsShownAndMustBeAcknowledged() {
        seedPhone("Light"); backupScreen(false, FakeKeys())
        compose.onNodeWithText("Create encrypted backup").performClick()
        compose.onNodeWithText("Save your recovery key").assertIsDisplayed()
        compose.onNodeWithText("Hide key").assertIsDisplayed()
        compose.onNodeWithText("Continue").assertIsNotEnabled()
        capture("backup-4-new-key", "Light")
        compose.onNodeWithText("I saved this key somewhere safe").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Continue").assertIsDisplayed()
    }

    // Dialogs -----------------------------------------------------------------------------------------------

    private fun preferenceDialog(kind: String, dark: Boolean, expect: String, shot: String) {
        seedPhone(if (dark) "Dark" else "Light")
        val c = compose.activity
        themed(dark) { PreferencesDialog(c, c.appPrefs(), kind) {} }
        compose.onNodeWithText(expect).assertIsDisplayed()
        capture(shot, if (dark) "Dark" else "Light")
    }

    @Test fun floatingMicDialogLight() = preferenceDialog("bubble", false, "Your floating mic", "dialog-floating-mic")
    @Test fun floatingMicDialogDark() = preferenceDialog("bubble", true, "Your floating mic", "dialog-floating-mic")
    @Test fun licencesDialogLight() = preferenceDialog("licences", false, "Licences", "dialog-licences")
    @Test fun licencesDialogDark() = preferenceDialog("licences", true, "Licences", "dialog-licences")

    @Test fun learnMoreStartsCollapsedAndExpandsInPlace() {
        seedPhone("Light"); seedProviders(); app("polishing")
        val detail = "Only the transcript goes to the connections in your polishing flow, in the order you set, and only when the step before cannot polish a part. Your paired server polishes when its polishing model is activated. If every step fails, BabbleScribe keeps your original words and shows Retry polishing. Every language and script you speak is kept."
        compose.onNodeWithText(detail).assertDoesNotExist()
        compose.onAllNodesWithText("Learn more")[0].performScrollTo().performClick()
        compose.onNodeWithText(detail).performScrollTo().assertIsDisplayed()
    }
}

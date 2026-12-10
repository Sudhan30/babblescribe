package dev.sudharsana.babbleflow

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.inspector.WindowInspector
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.util.UUID
import javax.crypto.KeyGenerator

/** Renders the note screen with the language tabs, light and dark at two font sizes, to ../artifacts/screenshots/polished-in-*.png. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PolishedInScreenshotTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val freshPageRead = FreshNotePageReadMemory()
    private val app get() = compose.activity
    private val oldCall = RewriteRun.polishedCall
    private val source = "Treffen morgen um 11 Uhr. Bitte bringt die Zahlen mit, aber nicht am Freitag um 3 Uhr."
    private val english = "We meet tomorrow at 11. Please bring the numbers, but not on Friday at 3."
    private lateinit var repo: TranscriptRepository
    private lateinit var note: TranscriptEntry

    @Before fun setup() {
        app.appPrefs().edit().clear().putBoolean("provider_profiles_migrated", true).commit()
        val p = ProviderProfile("or", "OpenRouter", "text", "chat", "https://openrouter.ai/api/v1", "m", allowNoKey = true)
        app.saveConnection(p, ""); app.activateText(p, true)
        app.saveConnection(ProviderProfile("sp", "Speech", "speech", "transcription", "https://nas.local/v1", "w", allowNoKey = true), "")
        SpeechFlows.save(app, SpeechFlow(2, listOf(FlowStep("sp", addedAt = 1, model = "w")), cloudAllowed = true))
        RewriteRun.polishedCall = { _, _, _, _, _ -> kotlinx.coroutines.delay(60_000); english }
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey(); val cipher = AesHistoryCipher { key }
        repo = TranscriptRepository(app, TranscriptStore(TranscriptDatabase(app, "ps-${UUID.randomUUID()}.db"), cipher), null, NoteVersions(NoteVersionDatabase(app, "pw-${UUID.randomUUID()}.db"), cipher))
        note = TranscriptEntry(id = "n", text = source, original = source, title = "Team meeting", reportedLanguage = "de", provider = "My GPU", model = "whisper-large-v3")
        runBlocking { repo.save(note, repo.policy()) }
    }
    @After fun teardown() { RewriteRun.polishedCall = oldCall }

    private fun open(dark: Boolean, scale: Float, entry: TranscriptEntry = note) {
        compose.setContent {
            val d = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(d.density, scale)) {
                BabbleFlowTheme(dark) { NotePage(app, repo, listOf(entry), entry.id, {}, {}) }
            }
        }
        compose.awaitNotePageSettled()
        compose.waitForIdle()
    }
    private fun shot(name: String) {
        compose.waitForIdle()
        compose.runOnIdle {
            val view = WindowInspector.getGlobalWindowViews().lastOrNull { it.isShown && it.width > 0 } ?: app.window.decorView
            val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            view.draw(Canvas(bitmap))
            val out = File("../artifacts/screenshots").apply { mkdirs() }
            File(out, "polished-in-$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            bitmap.recycle()
        }
        assertTrue(File("../artifacts/screenshots/polished-in-$name.png").length() > 5_000)
    }

    @Test fun `tabs on the original note, light and dark at 1_0 and 1_3`() {
        open(false, 1.0f); compose.onNodeWithTag("polish-tabs").assertExists(); shot("original-light-10")
    }
    @Test fun `tabs dark and large`() { open(true, 1.3f); shot("original-dark-13") }
    @Test fun `tabs light and large`() { open(false, 1.3f); shot("original-light-13") }
    @Test fun `tabs dark`() { open(true, 1.0f); shot("original-dark-10") }
    @Test fun `the language list`() {
        open(false, 1.0f)
        compose.onNodeWithTag("tab-add").performScrollTo().performClick()
        compose.waitUntilIdling { compose.onAllNodesWithTag("polish-search").fetchSemanticsNodes().isNotEmpty() }
        shot("sheet-light-10")
    }
    @Test fun `the language list dark`() {
        open(true, 1.0f)
        compose.onNodeWithTag("tab-add").performScrollTo().performClick()
        compose.waitUntilIdling { compose.onAllNodesWithTag("polish-search").fetchSemanticsNodes().isNotEmpty() }
        shot("sheet-dark-10")
    }
    @Test fun `working in place with Cancel`() {
        open(false, 1.0f)
        compose.onNodeWithTag("tab-lang-en").performScrollTo().performClick()
        compose.waitUntilIdling { compose.onAllNodesWithTag("polish-offer-run").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("polish-offer-run").performScrollTo().performClick()
        compose.waitUntilIdling { compose.onAllNodesWithTag("polish-cancel").fetchSemanticsNodes().isNotEmpty() }
        shot("working-light-10")
    }
    @Test fun `a generated version shows the language tab selected`() {
        runBlocking {
            repo.keepRewrite("n", english, PolishedIn.styleId("en"), "m", NoteLabels.hash(source), NoteLabels.hash(source), app.appPrefs().getLong("history_epoch", 0))
        }
        val saved = runBlocking { repo.entry("n")!! }
        open(false, 1.0f, saved)
        compose.waitUntilIdling { compose.onAllNodesWithTag("polish-again").fetchSemanticsNodes().isNotEmpty() }
        shot("generated-light-10")
    }
    @Test fun `a generated version dark and large`() {
        runBlocking {
            repo.keepRewrite("n", english, PolishedIn.styleId("en"), "m", NoteLabels.hash(source), NoteLabels.hash(source), app.appPrefs().getLong("history_epoch", 0))
        }
        val saved = runBlocking { repo.entry("n")!! }
        open(true, 1.3f, saved)
        compose.waitUntilIdling { compose.onAllNodesWithTag("polish-again").fetchSemanticsNodes().isNotEmpty() }
        shot("generated-dark-13")
    }
}

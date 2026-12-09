package dev.sudharsana.babbleflow

import android.Manifest
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.inspector.WindowInspector
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import dev.sudharsana.babbleflow.ui.components.AppTopBar
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import kotlinx.coroutines.runBlocking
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
 * Renders the owner review set for the finished look of the flows, First Run, Insights and empty states
 * (docs/designs/finished-look.md, 4e): the three flow screens, First Run, Insights and two empty states (Notes and Snippets). The PNGs go to
 * ../artifacts/review/current; move that folder to "before" or "after" and commit only the after set under
 * docs/screenshots/finished-look/flows-firstrun-insights. English at font scale 1.0 in light and dark; Russian at a real 1.15 for long text.
 */
abstract class FlowsReviewShots(private val tag: String, private val appearance: String) {
    @get:Rule val nightModeReset = NightModeReset()
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private lateinit var history: TranscriptRepository
    private var sample: List<TranscriptEntry> = emptyList()

    @Before fun setup() {
        val c = compose.activity
        c.appPrefs().edit().clear().commit()
        File(c.filesDir, "models").deleteRecursively()
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        history = TranscriptRepository(c, TranscriptStore(TranscriptDatabase(c, "review-${UUID.randomUUID()}.db"), AesHistoryCipher { key }))
    }

    /** Connections, a phone model and a few weeks of notes, so every flow has steps and Insights has figures. */
    private fun seed(withHistory: Boolean) {
        val c = compose.activity
        val model = MODEL_CATALOG.first { it.archive == "sherpa-onnx-whisper-base" }
        ModelDownloader.modelDir(c, model).apply {
            mkdirs()
            File(this, "base-tokens.txt").writeText("a 0"); File(this, "base-encoder.int8.onnx").writeText("encoder"); File(this, "base-decoder.int8.onnx").writeText("decoder")
        }
        val speech = ProviderProfile("groq-speech", "Groq speech", "speech", "transcription", "https://api.groq.com/openai/v1", "whisper-large-v3", "auto", allowNoKey = true)
        val text = ProviderProfile("gemini-text", "Google Gemini", "text", "gemini", "https://generativelanguage.googleapis.com/v1beta", "gemini-2.5-flash", allowNoKey = true)
        c.saveConnection(speech, ""); c.saveConnection(text, "")
        c.activateSpeech(speech); c.selectWriting(text); c.activateCleanup(text)
        c.appPrefs().edit().putString("appearance", appearance).putBoolean("use_local", true).putString("model_name", model.archive)
            .putInt("insights_typing_wpm", 40).putInt("weekly_word_goal", 1000).putBoolean("use_post_processing", true).commit()
        // A second step in each flow, so the connector between numbered steps has something to join.
        runCatching { val f = SpeechFlows.load(c); SpeechFlows.save(c, f.copy(steps = f.steps + FlowStep(PHONE_TARGET, addedAt = System.currentTimeMillis(), id = "phone-speech"))) }
        runCatching { PolishFlows.addPhone(c, "gemma-4-e2b-it-litertlm-1") }
        runCatching { SpeakerFlows.addPhone(c) }
        shadowOf(c.application).grantPermissions(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)
        if (withHistory) {
            sample = (0 until 24).map { i ->
                val remote = i % 3 != 0
                TranscriptEntry(
                    id = "n-$i", createdAt = System.currentTimeMillis() - i * 20L * 3_600_000L, text = "Note $i", durationMs = (20 + i * 3) * 1000L,
                    languages = setOf("en"), originalWordCount = 40 + i * 6, provider = if (remote) "Groq speech" else "On this phone",
                    model = if (remote) "whisper-large-v3" else "whisper-base", recognitionMs = if (remote) 900L else 2400L,
                    speechMode = if (remote) "remote" else "phone", source = if (i % 4 == 1) "overlay" else "studio",
                )
            }
            runBlocking { sample.forEach { history.save(it, history.policy()) } }
        }
    }

    private fun capture(name: String) {
        compose.waitForIdle()
        val file = File("../artifacts/review/current", "$name-$tag-${appearance.lowercase()}.png")
        compose.runOnIdle {
            val view = WindowInspector.getGlobalWindowViews().lastOrNull { it.isShown && it.width > 0 } ?: compose.activity.window.decorView
            val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            view.draw(Canvas(bitmap))
            file.parentFile!!.mkdirs()
            file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            bitmap.recycle()
        }
        assertTrue(file.length() > 5_000)
    }

    private fun scrollToEnd() {
        repeat(3) { compose.onAllNodes(hasScrollAction()).onFirst().performTouchInput { swipeUp(startY = bottom * 0.9f, endY = top, durationMillis = 100) } }
        compose.waitForIdle()
    }

    private fun shoot(route: String, name: String, tall: Boolean = false, seeded: Boolean = true, withHistory: Boolean = true) {
        if (seeded) seed(withHistory) else compose.activity.appPrefs().edit().putString("appearance", appearance).commit()
        // The font scale comes from the class's @Config(fontScale), so the whole Android configuration carries it, not only Compose's density.
        compose.setContent { BabbleFlowApp(compose.activity, route, history) }
        capture("$name-top")
        if (tall) { scrollToEnd(); capture("$name-bottom") }
    }

    /** The flow screens are reached from Settings and have no start route of their own, so they are drawn directly in the app's theme and top bar. */
    private fun shootScreen(title: String, name: String, tall: Boolean = false, seeded: Boolean = true, content: @Composable () -> Unit) {
        if (seeded) seed(true) else compose.activity.appPrefs().edit().putString("appearance", appearance).commit()
        compose.setContent {
            BabbleFlowTheme(appearance == "Dark") {
                Scaffold(containerColor = MaterialTheme.colorScheme.background, topBar = { AppTopBar(title, onBack = {}, backDescription = compose.activity.getString(R.string.routes_back_to, compose.activity.getString(R.string.routes_back_settings))) }) { padding ->
                    Box(Modifier.padding(padding)) { content() }
                }
            }
        }
        capture("$name-top")
        if (tall) { scrollToEnd(); capture("$name-bottom") }
    }

    @Test fun speechFlow() = shootScreen("Speech flow", "1-speech-flow", tall = true) { FlowScreen(compose.activity, 0, sample, {}) }
    @Test fun polishFlow() = shootScreen("Polishing flow", "2-polish-flow", tall = true) { PolishFlowScreen(compose.activity, 0, sample, {}) }
    @Test fun speakerFlow() = shootScreen("Speaker labels", "3-speaker-flow") { SpeakerFlowScreen(compose.activity, 0, {}) }
    @Test fun firstRun() = shoot(Routes.HOME, "4-first-run", seeded = false)
    @Test fun insights() = shoot(Routes.INSIGHTS, "5-insights", tall = true)
    @Test fun emptyNotes() = shoot(Routes.HISTORY, "6-empty-notes", seeded = false)
    @Test fun emptySnippets() = shootScreen("Snippets", "7-empty-snippets", seeded = false) { SnippetsScreen(compose.activity) }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class FlowsReviewShotsLight : FlowsReviewShots("en", "Light")

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class FlowsReviewShotsDark : FlowsReviewShots("en", "Dark")

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "ru-w412dp-h892dp-xhdpi", fontScale = 1.15f)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class FlowsReviewShotsRussian : FlowsReviewShots("ru-large-text", "Light")

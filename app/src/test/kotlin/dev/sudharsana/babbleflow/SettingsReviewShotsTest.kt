package dev.sudharsana.babbleflow

import android.Manifest
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.inspector.WindowInspector
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.Density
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
 * Renders every Settings screen (the board and its five step pages) with realistic data for the owner review set of the finished look
 * (docs/designs/finished-look.md, 4a). The PNGs go to ../artifacts/review/current; move that folder to "before" or "after" and commit only
 * the after set under docs/screenshots/finished-look/settings. English at font scale 1.0 in light and dark; Russian at 1.15 for long text.
 */
abstract class SettingsReviewShots(private val tag: String, private val fontScale: Float, private val appearance: String) {
    @get:Rule val nightModeReset = NightModeReset()
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private lateinit var history: TranscriptRepository

    @Before fun setup() {
        val c = compose.activity
        c.appPrefs().edit().clear().commit()
        File(c.filesDir, "models").deleteRecursively()
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        history = TranscriptRepository(c, TranscriptStore(TranscriptDatabase(c, "review-${UUID.randomUUID()}.db"), AesHistoryCipher { key }))
    }

    private fun seed(appearance: String) {
        val c = compose.activity
        val model = MODEL_CATALOG.first { it.archive == "sherpa-onnx-whisper-base" }
        ModelDownloader.modelDir(c, model).apply {
            mkdirs()
            File(this, "base-tokens.txt").writeText("a 0"); File(this, "base-encoder.int8.onnx").writeText("encoder"); File(this, "base-decoder.int8.onnx").writeText("decoder")
        }
        android.provider.Settings.Secure.putString(c.contentResolver, android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, "${c.packageName}/dev.sudharsana.babbleflow.DictationOverlayService")
        val speech = ProviderProfile("groq-speech", "Groq speech", "speech", "transcription", "https://api.groq.com/openai/v1", "whisper-large-v3", "auto", allowNoKey = true)
        val text = ProviderProfile("gemini-text", "Google Gemini", "text", "gemini", "https://generativelanguage.googleapis.com/v1beta", "gemini-2.5-flash", allowNoKey = true)
        c.saveConnection(speech, ""); c.saveConnection(text, "")
        c.activateSpeech(speech); c.selectWriting(text); c.activateCleanup(text)
        val prefs = c.appPrefs()
        prefs.edit().putString("appearance", appearance).putBoolean("use_local", true).putString("model_name", model.archive)
            .putStringSet(TranscriptionLanguages.PREF_KEY, setOf("en", "ta")).putBoolean("use_post_processing", true)
            .putLong("last_file_backup", System.currentTimeMillis() - 3L * 24 * 60 * 60 * 1000)
            .putString("custom_instructions", "Keep it casual. Preserve Tamil script.").commit()
        Dictionary.save(prefs, Dictionary.parse("Sudharsana\nKubernetes\nsherpa | shirpa, sharpa"))
        shadowOf(c.application).grantPermissions(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)
        runBlocking {
            repeat(12) { i -> history.save(TranscriptEntry(id = "n-$i", createdAt = System.currentTimeMillis() - i * 3_600_000L, text = "Note $i", durationMs = 20_000, languages = setOf("en"), originalWordCount = 30), history.policy()) }
        }
    }

    private fun capture(name: String, appearance: String) {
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

    private fun shoot(route: String, name: String, appearance: String, tall: Boolean) {
        seed(appearance)
        compose.setContent {
            val d = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(d.density, fontScale)) { BabbleFlowApp(compose.activity, route, history) }
        }
        capture("$name-top", appearance)
        if (tall) { scrollToEnd(); capture("$name-bottom", appearance) }
    }

    // One appearance per class: a scrolled page restores its scroll position after the activity is recreated, which would spoil a top shot.
    private fun every(route: String, name: String, tall: Boolean = false) = shoot(route, name, appearance, tall)

    @Test fun board() = every("settings", "1-settings")
    @Test fun speech() = every("speech", "2-speech")
    @Test fun polishing() = every("polishing", "3-polishing")
    @Test fun writing() = every("writing", "4-writing")
    @Test fun typing() = every("typing", "5-typing", tall = true)
    @Test fun more() = every("more", "6-more", tall = true)
    @Test fun advanced() = every("advanced", "7-advanced", tall = true)
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SettingsReviewShotsLight : SettingsReviewShots("en", 1.0f, "Light")

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SettingsReviewShotsDark : SettingsReviewShots("en", 1.0f, "Dark")

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "ru-w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SettingsReviewShotsRussian : SettingsReviewShots("ru-large-text", 1.15f, "Light")

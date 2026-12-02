package dev.sudharsana.babbleflow

import android.Manifest
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.inspector.WindowInspector
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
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
import java.time.DayOfWeek
import java.time.ZoneId
import java.time.temporal.TemporalAdjusters
import java.util.UUID
import javax.crypto.KeyGenerator

/**
 * Renders Home and the recording bottom bar with realistic data for the owner review set of the finished look
 * (docs/designs/finished-look.md, 4d). PNGs go to ../artifacts/review/current; move that folder to "before" or "after" and commit only the
 * after set under docs/screenshots/finished-look/home. English at font scale 1.0 in light and dark; Russian at 1.15 for long text.
 */
abstract class HomeReviewShots(private val tag: String, private val fontScale: Float, private val appearance: String) {
    @get:Rule val nightModeReset = NightModeReset()
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private lateinit var history: TranscriptRepository

    @Before fun setup() {
        val c = compose.activity
        c.appPrefs().edit().clear().putString(FirstRun.KEY, "phone").commit()
        File(c.filesDir, "models").deleteRecursively()
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        history = TranscriptRepository(c, TranscriptStore(TranscriptDatabase(c, "home-review-${UUID.randomUUID()}.db"), AesHistoryCipher { key }))
    }

    private fun installModel() {
        val c = compose.activity
        val model = MODEL_CATALOG.first { it.archive == "sherpa-onnx-whisper-base" }
        ModelDownloader.modelDir(c, model).apply {
            mkdirs()
            File(this, "base-tokens.txt").writeText("a 0"); File(this, "base-encoder.int8.onnx").writeText("encoder"); File(this, "base-decoder.int8.onnx").writeText("decoder")
        }
        c.appPrefs().edit().putBoolean("use_local", true).putString("model_name", model.archive)
            .putStringSet(TranscriptionLanguages.PREF_KEY, setOf("en")).putBoolean("use_post_processing", true).commit()
        shadowOf(c.application).grantPermissions(Manifest.permission.RECORD_AUDIO)
    }

    private fun seedSample() {
        val zone = ZoneId.systemDefault()
        val now = System.currentTimeMillis()
        val minute = 60_000L
        // Clamp every sample timestamp into the current week (Monday start) so the test also passes early on Monday.
        val monday = java.time.LocalDate.now(zone).with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)).atStartOfDay(zone).toInstant().toEpochMilli()
        val recent = listOf(
            Triple("Draft the Q3 roadmap note: three themes, an owner for each, and what we are dropping.", 84_000L, 112),
            Triple("Remind me to book the dentist and send the invoice to Marta before Friday.", 18_000L, 35),
            Triple("Thoughts on the onboarding flow. Keep the first screen to one decision and cut the tour.", 46_000L, 96),
            Triple("Standup moved to 10:30 tomorrow, same room, bring the benchmark numbers.", 21_000L, 41),
            Triple("Offsite agenda ideas: mornings for deep work, afternoons for workshops, one long dinner.", 52_000L, 88),
        )
        val ages = listOf(12 * minute, 47 * minute, 26 * 60 * minute, 27 * 60 * minute, 30 * 60 * minute)
        val entries = mutableListOf<TranscriptEntry>()
        recent.forEachIndexed { i, (text, duration, words) ->
            entries += TranscriptEntry(id = "recent-$i", createdAt = maxOf(now - ages[i], monday + (recent.size - i)), text = text, durationMs = duration,
                languages = setOf("en"), originalWordCount = words)
        }
        // Thirteen older notes this week bring the total to 18 notes and 1,240 words.
        val remaining = 1240 - recent.sumOf { it.third }
        repeat(13) { i ->
            val words = remaining / 13 + if (i < remaining % 13) 1 else 0
            entries += TranscriptEntry(id = "week-$i", createdAt = maxOf(monday, minOf(monday + (i + 1) * 30 * minute, now - 31 * 60 * minute)), text = "Earlier note number $i",
                durationMs = 20_000, languages = setOf("en"), originalWordCount = words)
        }
        runBlocking { entries.forEach { history.save(it, history.policy()) } }
    }

    private fun capture(name: String, settle: Boolean = true) {
        if (settle) compose.waitForIdle()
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

    private fun withScale(content: @androidx.compose.runtime.Composable () -> Unit) = compose.setContent {
        val d = LocalDensity.current
        CompositionLocalProvider(LocalDensity provides Density(d.density, fontScale), content = content)
    }

    @Test fun home() {
        installModel(); seedSample()
        compose.activity.appPrefs().edit().putString("appearance", appearance).commit()
        withScale { BabbleFlowApp(compose.activity, "home", history) }
        compose.waitUntilIdling { compose.onAllNodesWithTag("home-cta").fetchSemanticsNodes().isNotEmpty() && compose.onAllNodesWithTag("home-week-card").fetchSemanticsNodes().isNotEmpty() }
        capture("1-home-top")
        compose.onNodeWithTag("home-week-card").performScrollTo()
        capture("2-home-bottom")
    }

    @Test fun homePhoneOnly() {
        installModel(); seedSample()
        PhoneOnly.set(compose.activity, true)
        compose.activity.appPrefs().edit().putString("appearance", appearance).commit()
        withScale { BabbleFlowApp(compose.activity, "home", history) }
        compose.waitUntilIdling { compose.onAllNodesWithTag("home-cta").fetchSemanticsNodes().isNotEmpty() }
        capture("3-home-phone-only-on")
        PhoneOnly.reset()
    }

    @Test fun bar() {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            val d = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(d.density, fontScale)) {
                BabbleFlowTheme(appearance == "Dark") {
                    Surface(color = MaterialTheme.colorScheme.background) {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                            BottomBar(Routes.HOME, StudioState(phase = StudioPhase.RECORDING, level = 0.6f), {}, { false }, {}, {})
                        }
                    }
                }
            }
        }
        compose.mainClock.advanceTimeBy(1_500)
        capture("4-bar-recording", settle = false)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HomeReviewShotsLight : HomeReviewShots("en", 1.0f, "Light")

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HomeReviewShotsDark : HomeReviewShots("en", 1.0f, "Dark")

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "ru-w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HomeReviewShotsRussian : HomeReviewShots("ru-large-text", 1.15f, "Light")

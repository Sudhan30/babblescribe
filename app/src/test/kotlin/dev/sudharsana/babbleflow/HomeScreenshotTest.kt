package dev.sudharsana.babbleflow

import android.Manifest
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.inspector.WindowInspector
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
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
import java.time.Instant
import java.time.ZoneId
import java.time.temporal.TemporalAdjusters
import java.util.UUID
import javax.crypto.KeyGenerator

/**
 * Renders the redesigned Home in the states the owner reviews, light and dark, to ../artifacts/screenshots.
 * The assertions check the words on screen; the PNGs are for the eye.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HomeScreenshotTest {
    @get:org.junit.Rule val arm = ArmDeviceRule()
    @get:org.junit.Rule val nightModeReset = NightModeReset()
    @get:Rule val retrying = RetryOnComposeRace()
    private val compose get() = retrying.compose
    private lateinit var history: TranscriptRepository

    @Before fun setup() {
        val c = compose.activity
        c.appPrefs().edit().clear().putString(FirstRun.KEY, "phone").commit()
        File(c.filesDir, "models").deleteRecursively()
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        history = TranscriptRepository(c, TranscriptStore(TranscriptDatabase(c, "home-shot-${UUID.randomUUID()}.db"), AesHistoryCipher { key }))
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

    private fun capture(name: String) {
        compose.waitForIdle()
        compose.runOnIdle {
            val view = WindowInspector.getGlobalWindowViews().lastOrNull { it.isShown && it.width > 0 } ?: compose.activity.window.decorView
            val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            view.draw(Canvas(bitmap))
            val out = File("../artifacts/screenshots").apply { mkdirs() }
            File(out, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            bitmap.recycle()
        }
        assertTrue(File("../artifacts/screenshots/$name.png").length() > 5_000)
    }

    private fun home(appearance: String) {
        compose.activity.appPrefs().edit().putString("appearance", appearance).commit()
        compose.setContent { BabbleFlowApp(compose.activity, "home", history) }
    }

    private fun sample(appearance: String) {
        installModel(); seedSample(); home(appearance)
        compose.waitUntilIdling { compose.onAllNodesWithText("Ready to listen.").fetchSemanticsNodes().isNotEmpty() && compose.onAllNodesWithText("See all").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Ready to listen.").assertIsDisplayed()
        compose.onNodeWithText("Whisper Base").assertIsDisplayed()
        compose.onNodeWithText("RECENT").assertIsDisplayed()
        capture("home-sample-$appearance".lowercase())
        compose.onNodeWithText("THIS WEEK").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("1,240 words · 18 notes").performScrollTo().assertIsDisplayed()
        // One weekly card, and no separate recap card beside it.
        compose.onAllNodesWithTag("home-week-card").assertCountEquals(1)
        compose.onNodeWithTag("home-recap").assertDoesNotExist()
        capture("home-sample-weekly-$appearance".lowercase())
    }

    private fun empty(appearance: String) {
        installModel(); home(appearance)
        compose.onNodeWithText("Ready to listen.").assertIsDisplayed()
        compose.onNodeWithText("Your notes appear here. Tap Record a thought, or hold the mic.").assertIsDisplayed()
        compose.onNodeWithText("THIS WEEK").assertDoesNotExist()
        capture("home-empty-$appearance".lowercase())
    }

    private fun incomplete(appearance: String) {
        home(appearance)
        compose.onNodeWithText("Choose a speech model to begin.").assertIsDisplayed()
        compose.onNodeWithText("Choose a speech model").assertIsDisplayed().assertHasClickAction()
        capture("home-setup-incomplete-$appearance".lowercase())
    }

    @Test fun sampleLight() = sample("Light")
    @Test fun sampleDark() = sample("Dark")
    @Test fun emptyLight() = empty("Light")
    @Test fun emptyDark() = empty("Dark")
    @Test fun incompleteLight() = incomplete("Light")
    @Test fun incompleteDark() = incomplete("Dark")

    private fun narrowLargeText(dark: Boolean) {
        var recordings = 0
        compose.setContent {
            val density = androidx.compose.ui.platform.LocalDensity.current
            androidx.compose.runtime.CompositionLocalProvider(
                androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(density.density, 1.5f),
            ) {
                dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme(dark) {
                    androidx.compose.material3.Surface(color = androidx.compose.material3.MaterialTheme.colorScheme.background) {
                        HomeContent(
                            HomeUiState(
                                speech = "Whisper Large on this phone", language = "English + French + Japanese",
                                recent = listOf(HomeNote("sample", "A thought worth keeping", "Today · 1:24")),
                                week = HomeWeek(1240, 18, 1500),
                            ),
                            onRecord = { recordings++ },
                        )
                    }
                }
            }
        }
        compose.onNodeWithText("Ready to listen.").assertIsDisplayed()
        val cta = compose.onNodeWithTag("home-cta").assertIsDisplayed().assertHasClickAction()
        val bounds = cta.fetchSemanticsNode().boundsInRoot
        val root = compose.onRoot().fetchSemanticsNode().boundsInRoot
        assertTrue("The recording action must fit within the narrow page", bounds.left >= root.left && bounds.right <= root.right)
        cta.performClick()
        org.junit.Assert.assertEquals(1, recordings)
        capture("home-narrow-large-text-${if (dark) "dark" else "light"}")
        compose.onNodeWithText("1,240 words · 18 notes").performScrollTo().assertIsDisplayed()
    }

    @Config(qualifiers = "w360dp-h780dp-xhdpi")
    @Test fun narrowLargeTextLight() = narrowLargeText(false)

    @Config(qualifiers = "w360dp-h780dp-xhdpi")
    @Test fun narrowLargeTextDark() = narrowLargeText(true)

    @Test fun tappingTheSpeechSegmentOpensModelsAndSettingsRowsLeadThere() {
        home("Light")
        compose.onNodeWithText("No speech model").performClick()
        compose.onNodeWithText("Models that live on your phone: speech, speaker labels and polishing. No account, API key or server needed.").assertIsDisplayed()
    }

    @Test fun tappingThePolishingChipOpensThePolishingPageNotConnections() {
        home("Light")
        compose.onNodeWithText("Polishing off").performClick()
        compose.onNodeWithText("Polish my dictation").assertExists()
        compose.onNodeWithText("Polishing style", ignoreCase = true).assertExists()
        compose.onAllNodesWithText("Your connections").assertCountEquals(0)
    }

    @Test fun noteMetaReadsTodayYesterdayAndDate() {
        val zone = ZoneId.of("UTC")
        val now = Instant.parse("2026-10-23T15:00:00Z")
        val entry = TranscriptEntry(createdAt = Instant.parse("2026-10-23T14:02:00Z").toEpochMilli(), text = "x", durationMs = 84_000, languages = setOf("en"))
        assertClockLine("Today ", 14, 2, " · 1:24 · English", noteMeta(org.robolectric.RuntimeEnvironment.getApplication(), entry, now, zone))
        assertClockLine("Yesterday ", 14, 2, "", noteMeta(org.robolectric.RuntimeEnvironment.getApplication(), entry.copy(createdAt = Instant.parse("2026-10-22T14:02:00Z").toEpochMilli(), durationMs = 0, languages = emptySet()), now, zone))
        assertClockLine("Oct 10 ", 8, 30, " · 1:24 · English", noteMeta(org.robolectric.RuntimeEnvironment.getApplication(), entry.copy(createdAt = Instant.parse("2026-10-10T08:30:00Z").toEpochMilli()), now, zone))
    }
}

package dev.sudharsana.babbleflow

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.view.inspector.WindowInspector
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Scaffold
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.onNodeWithTag
import dev.sudharsana.babbleflow.ui.components.AppTopBar
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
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
import java.time.Instant
import java.time.ZoneId

/**
 * Renders Insights (the four figure summary at the top, no section repeating a figure) and the dictionary dialogs on a fixed clock with a year of realistic data, light and dark, to
 * ../artifacts/screenshots. The page is 2600dp tall so one PNG shows every section. The assertions check the words
 * on screen; the PNGs are for the eye.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h2600dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class InsightsScreenshotTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val zone = ZoneId.of("UTC")
    private val now = Instant.parse("2026-10-23T14:30:00Z")
    private lateinit var entries: List<TranscriptEntry>

    @Before fun setup() {
        compose.activity.appPrefs().edit().clear().putInt("insights_typing_wpm", 40).putInt("weekly_word_goal", 1000).commit()
        entries = sampleEntries()
    }

    /** About a year of notes: busy weekdays, quiet weekends, a few gaps, two languages and two speech setups. */
    private fun sampleEntries(): List<TranscriptEntry> {
        val today = now.atZone(zone).toLocalDate()
        val list = mutableListOf<TranscriptEntry>()
        for (back in 0L..395L) {
            val day = today.minusDays(back)
            val weekend = day.dayOfWeek.value >= 6
            if ((back * 7) % 11 == 3L || (weekend && back % 3L != 0L)) continue
            val takes = if (weekend) 1 else 1 + (back % 3).toInt()
            repeat(takes) { n ->
                val remote = (back + n) % 3L != 0L
                val seconds = 18 + ((back * 13 + n * 7) % 70)
                val ts = day.atStartOfDay(zone).toInstant().toEpochMilli() + (9 + n * 3) * 3_600_000L +
                    (if (back == 0L) -(9L * 3_600_000L) else 0L)
                list += TranscriptEntry(
                    id = "t-$back-$n", createdAt = minOf(ts, now.toEpochMilli() - 60_000L), text = "Sample note $back $n",
                    durationMs = seconds * 1000L, originalWordCount = (seconds * 2.2).toInt() + ((back * 5) % 40).toInt(),
                    provider = if (remote) "My GPU server" else "On this phone", model = if (remote) "whisper-large-v3" else "whisper-base",
                    languages = if ((back + n) % 5L == 0L) setOf("en", "ta") else setOf("en"),
                    recognitionMs = if (remote) 900L + back % 400 else 2400L + back % 900, textProcessingMs = if (n == 0) 350L else null,
                    speechMode = if (remote) "remote" else "phone", source = if (n == 1) "overlay" else "studio",
                    requestedLanguage = "en", reportedLanguage = if (back % 17L == 0L) "ta" else "en",
                )
            }
        }
        return list
    }

    private fun capture(name: String) {
        compose.waitForIdle()
        compose.runOnIdle {
            val views = WindowInspector.getGlobalWindowViews().filter { it.isShown && it.width > 0 }
            val base = views.first()
            val bitmap = Bitmap.createBitmap(base.width, base.height, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            canvas.drawColor(Color.TRANSPARENT)
            views.forEach { view ->
                val at = IntArray(2)
                view.getLocationOnScreen(at)
                canvas.save()
                canvas.translate(at[0].toFloat(), at[1].toFloat())
                if (view !== base) canvas.drawColor(Color.argb(90, 0, 0, 0))
                view.draw(canvas)
                canvas.restore()
            }
            val out = File("../artifacts/screenshots").apply { mkdirs() }
            File(out, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            bitmap.recycle()
        }
        assertTrue(File("../artifacts/screenshots/$name.png").length() > 5_000)
    }

    private fun waitFor(text: String) {
        compose.waitUntilIdling {
            shadowOf(android.os.Looper.getMainLooper()).idle()
            compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun insights(dark: Boolean, range: String) {
        compose.setContent {
            BabbleFlowTheme(dark) {
                Scaffold(containerColor = MaterialTheme.colorScheme.background, topBar = { AppTopBar("Insights", onBack = {}, backDescription = compose.activity.getString(R.string.routes_back_to, compose.activity.getString(R.string.routes_back_home))) }) { padding ->
                    Box(Modifier.padding(padding)) {
                        InsightsScreen(compose.activity, compose.activity.appPrefs(), entries, 0, false, "", {}, now = now, zone = zone)
                    }
                }
            }
        }
        compose.waitUntilIdling { compose.onAllNodesWithTag("insight-summary").fetchSemanticsNodes().isNotEmpty() }
        // The figures are there at once, but the page is still loading: the figures and the week recap card are worked out on another thread, and the card
        // lands above the range chips and moves them down. A click that is pressed before that move and released after it ends outside the chip and is
        // dropped, so the range never changes (seen only when earlier classes in the same JVM slowed the first frames). Settle first.
        waitFor("Your daily rhythm")
        compose.waitUntilIdling { compose.onAllNodesWithTag("insight-recap").fetchSemanticsNodes().isNotEmpty() }
        if (range != "WEEK") compose.onNodeWithTag("insight-range-$range").performClick()
        waitFor(if (range == "ALL") "Your yearly rhythm" else "Your daily rhythm")
        // The detail sections sit behind one closed row until it is opened.
        compose.onNodeWithText("Pace & processing".uppercase()).assertDoesNotExist()
        compose.onNodeWithTag("insight-more-details").performScrollTo().performClick()
        compose.onNodeWithText("Pace & processing".uppercase()).assertExists()
        // The headline and the figures lead the page, and the rows that restated one of its figures are gone.
        compose.onNodeWithTag("insight-summary").assertExists()
        listOf("insight-headline", "insight-words", "insight-takes", "insight-time").forEach { compose.onNodeWithTag(it, useUnmergedTree = true).assertExists() }
        compose.onNodeWithText("Recording pace").assertDoesNotExist()
        compose.onNodeWithText("Words removed by polishing").assertDoesNotExist()
        capture("insights-${range.lowercase()}-${if (dark) "dark" else "light"}")
    }

    @Test fun weekLight() = insights(false, "WEEK")
    @Test fun weekDark() = insights(true, "WEEK")
    @Test fun monthLight() = insights(false, "MONTH")
    @Test fun monthDark() = insights(true, "MONTH")
    @Test fun allLight() = insights(false, "ALL")
    @Test fun allDark() = insights(true, "ALL")

    @Test fun typingDialogLight() {
        compose.activity.appPrefs().edit().remove("insights_typing_wpm").commit()
        compose.setContent {
            BabbleFlowTheme(false) {
                InsightsScreen(compose.activity, compose.activity.appPrefs(), entries, 0, false, "", {}, now = now, zone = zone)
            }
        }
        compose.awaitTag("insight-more-details")
        compose.onNodeWithTag("insight-more-details").performScrollTo().performClick()
        waitFor("Change typing pace")
        compose.onNodeWithText("Change typing pace").performScrollTo().performClick()
        compose.onNodeWithText("Your usual typing pace").assertIsDisplayed()
        capture("insights-typing-dialog-light")
    }
}

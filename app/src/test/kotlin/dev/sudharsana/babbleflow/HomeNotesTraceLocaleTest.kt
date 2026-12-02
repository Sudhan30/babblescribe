package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * Neon W-004: Home, the Notes day headers, the note meta line and the "How this was transcribed" trace follow the phone's language.
 * Japanese and Russian cannot be mistaken for the English source, so no text node may hold two English words in a row.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HomeNotesTraceLocaleTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = compose.activity
    private val englishPair = Regex("[A-Za-z]{3,}\\s+[A-Za-z]{3,}")

    private fun texts(): List<String> =
        compose.onAllNodes(SemanticsMatcher("has text") { it.config.getOrNull(SemanticsProperties.Text) != null })
            .fetchSemanticsNodes().flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { t -> t.text } }

    private fun assertNoEnglish(what: String, lines: List<String>) {
        val english = lines.filter { englishPair.containsMatchIn(it) }
        assertTrue("$what still holds English: $english", english.isEmpty())
    }

    private val allSteps = listOf(
        SpeechStepRow(1, 1, "nas", "m", SpeechStepRow.OK, null, null, 3200, 1000, false),
        SpeechStepRow(1, 3, "nas", "m", SpeechStepRow.OK, null, null, 3200, 1000, false),
        SpeechStepRow(1, 1, "nas", "m", SpeechStepRow.WAITED, null, null, 3000, 0, false),
        SpeechStepRow(2, 2, "nas", "m", SpeechStepRow.FAILED, "SERVER_ERROR", 503, 10, 0, true),
        SpeechStepRow(2, 2, "nas", "m", SpeechStepRow.FAILED, "KEY_REJECTED", null, 10, 0, false),
    ) + listOf("disabled", "private_take", "cloud_off", "private_address", "setup", "setup_phone", "language", "model_language", "too_long", "other").map {
        SpeechStepRow(1, 1, "nas", "m", SpeechStepRow.SKIPPED, it, null, 0, 0, false)
    } + listOf(
        "OFFLINE", "KEY_REJECTED", "QUOTA_EXHAUSTED", "RATE_LIMITED", "TOO_LONG", "BAD_REQUEST", "SERVER_ERROR", "DEADLINE_OR_BAD_RESPONSE", "EMPTY", "CANCELLED",
        "NO_LANGUAGE_MODEL", "other",
    ).map { SpeechStepRow(1, 1, "nas", "m", SpeechStepRow.FAILED, it, null, 10, 0, false) }

    private fun homeScreens(): List<String> {
        val c = app
        val lines = mutableListOf<String>()
        HomeStep.values().forEach { lines += it.label(c) + " | " + HomeUiState(step = it).headline(c) }
        lines += HomeUiState().headline(c)
        lines += StudioPhase.values().map { HomeUiState(studio = StudioState(phase = it)).headline(c) }
        lines += listOf(
            StudioState(phase = StudioPhase.RECORDING), StudioState(phase = StudioPhase.RECORDING, paused = true), StudioState(phase = StudioPhase.PROCESSING),
            StudioState(phase = StudioPhase.READY), StudioState(phase = StudioPhase.ERROR, retry = true),
        ).mapNotNull { takeLabel(it) }.map { c.getString(it) }
        return lines
    }

    private fun renderedHome(): List<String> {
        compose.setContent {
            BabbleFlowTheme(false) { HomeContent(HomeUiState(step = HomeStep.CHOOSE_MODEL, recent = listOf(HomeNote("n", "A note", "meta")))) }
        }
        compose.waitForIdle()
        return texts()
    }

    private val zone = ZoneId.of("UTC")
    private val now = Instant.parse("2026-10-23T15:00:00Z")
    private val entry = TranscriptEntry(createdAt = Instant.parse("2026-10-23T14:02:00Z").toEpochMilli(), text = "x", durationMs = 84_000, languages = setOf("latin"))

    private fun metaAndHeaders(): List<String> {
        val c = app
        val today = LocalDate.of(2026, 10, 23)
        return listOf(
            historyDayLabel(c, today, today), historyDayLabel(c, today.minusDays(1), today), versionTime(c, entry.createdAt, today, zone),
            noteMeta(c, entry, now, zone), noteMeta(c, entry.copy(createdAt = entry.createdAt - 86_400_000), now, zone), historyMeta(c, entry, zone),
            recognitionMeta(c, entry), TranscriptWords.languageName(c, "und"), transcriptMeta(c, entry.copy(cleanupOutcome = "partial", snippetsUsed = 2)),
            versionKindLabel(c, NoteVersion("v", "n", VersionKind.EDIT, "t", "r"), emptyList()), notePreview(c, TranscriptEntry(text = "")),
        )
    }

    @Test @Config(qualifiers = "ja-w412dp-h892dp-xhdpi") fun `in Japanese Home, the day headers, the meta line and the trace are not English`() {
        assertNoEnglish("the Home strings", homeScreens())
        assertNoEnglish("the rendered Home", renderedHome())
        assertNoEnglish("the headers and meta", metaAndHeaders())
        assertNoEnglish("the trace", allSteps.map { speechStepLine(app, it) })
        assertTrue(metaAndHeaders().first().contains("今日"))
        assertTrue(noteMeta(app, entry, now, zone).contains("ラテン文字"))
    }

    @Test @Config(qualifiers = "ru-w412dp-h892dp-xhdpi") fun `in Russian Home, the day headers, the meta line and the trace are not English`() {
        assertNoEnglish("the Home strings", homeScreens())
        assertNoEnglish("the rendered Home", renderedHome())
        assertNoEnglish("the headers and meta", metaAndHeaders())
        assertNoEnglish("the trace", allSteps.map { speechStepLine(app, it) })
        assertTrue(metaAndHeaders().first().contains("Сегодня"))
        assertTrue(noteMeta(app, entry, now, zone).contains("Латиница"))
        // The seconds read with the language's own decimal comma.
        assertTrue(speechStepLine(app, allSteps[0]).contains("3,2"))
    }

    @Test @Config(qualifiers = "ja-w412dp-h892dp-xhdpi") fun `in Japanese the Notes list headings are not English`() {
        val key = javax.crypto.KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val repo = TranscriptRepository(app, TranscriptStore(TranscriptDatabase(app, "ja-${java.util.UUID.randomUUID()}.db"), AesHistoryCipher { key }))
        val notes = listOf(
            TranscriptEntry(id = "a", createdAt = System.currentTimeMillis() - 1_000, text = "alpha plan for the week"),
            TranscriptEntry(id = "b", createdAt = System.currentTimeMillis() - 2_000, text = "dentist reminder", pinned = true),
        )
        compose.setContent { BabbleFlowTheme(false) { HistoryScreen(app, app.appPrefs(), repo, notes, WeeklyScorecard(), false, "", {}) } }
        compose.waitForIdle()
        val headings = compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
            .fetchSemanticsNodes().flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { t -> t.text } }
        assertTrue(headings.toString(), "今日" in headings)
        assertTrue(headings.toString(), "Today" !in headings)
    }

    @Test fun `in English the trace and the Home words read as they always did`() {
        val c = app
        assertEquals("Part 1 · nas · m · Done in 3.2 s", speechStepLine(c, allSteps[0]))
        assertEquals("Parts 1 to 3 · nas · m · Done in 3.2 s", speechStepLine(c, allSteps[1]))
        assertEquals("Part 2 · nas · m · Failed, server error (HTTP 503), may have been charged", speechStepLine(c, allSteps[3]))
        assertEquals("Part 2 · nas · m · Failed, key rejected", speechStepLine(c, allSteps[4]))
        assertEquals("Latin script", TranscriptWords.languageName(c, "latin"))
        assertEquals("Today", historyDayLabel(c, LocalDate.of(2026, 10, 23), LocalDate.of(2026, 10, 23)))
        // Every stored code reads differently from the next, so no two failures collapse into one line.
        val failures = listOf("OFFLINE", "KEY_REJECTED", "QUOTA_EXHAUSTED", "RATE_LIMITED", "TOO_LONG", "BAD_REQUEST", "SERVER_ERROR", "DEADLINE_OR_BAD_RESPONSE", "EMPTY", "CANCELLED", "NO_LANGUAGE_MODEL", "x")
        assertEquals(failures.size, failures.map { failureLabel(c, it) }.toSet().size)
        assertNotEquals(skipLabel(c, "language"), skipLabel(c, "model_language"))
    }
}

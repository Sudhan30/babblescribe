package dev.sudharsana.babbleflow

import android.content.Context
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.semantics.SemanticsActions
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset

/** The top of Insights: the one sentence headline, the figures, the order of the page and the rows whose wording depends on the view. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class InsightsHeadlineUiTest {
    @get:Rule val retrying = RetryOnComposeRace()
    private val compose get() = retrying.compose
    private val zone: ZoneId = ZoneOffset.UTC
    /** A Wednesday, so the week has days behind it and a week before it. */
    private var now: Instant = LocalDateTime.parse("2026-12-16T12:00:00").toInstant(ZoneOffset.UTC)

    @Before fun setup() {
        compose.activity.appPrefs().edit().clear().commit()
    }

    private fun note(id: String, time: String, words: Int, durationMs: Long = 60_000, language: String = "en", source: String = "studio"): TranscriptEntry {
        val text = List(words) { "w$it" }.joinToString(" ")
        return TranscriptEntry(id = id, createdAt = LocalDateTime.parse(time).toInstant(ZoneOffset.UTC).toEpochMilli(), text = text, original = text,
            durationMs = durationMs, languages = setOf(language), source = source)
    }

    private fun show(entries: List<TranscriptEntry>, context: Context = compose.activity) {
        compose.setContent {
            BabbleFlowTheme(false) {
                Surface(color = MaterialTheme.colorScheme.background) {
                    InsightsScreen(context, context.appPrefs(), entries, 0, false, "", {}, now = now, zone = zone)
                }
            }
        }
    }

    private fun texts(tag: String): List<String> = compose.onAllNodesWithTag(tag).fetchSemanticsNodes()
        .flatMap { node -> node.config.getOrElse(SemanticsProperties.Text) { emptyList() }.map { it.text } }

    private fun waitShows(tag: String, text: String) = compose.waitUntilIdling { text in texts(tag) }
    private fun waitTag(tag: String) = compose.waitUntilIdling { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
    private fun absent(tag: String) = compose.onAllNodesWithTag(tag, useUnmergedTree = true).assertCountEquals(0)
    private fun choose(grain: InsightGrain) = compose.onNodeWithTag("insight-range-${grain.name}").performScrollTo().performClick()
    private fun back() = compose.onNodeWithTag("insight-period-previous").performScrollTo().performClick()

    /** 1,200 words take 33m 20s to type at 36 a minute; a minute of recording comes off that. */
    private val thisWeek get() = note("a", "2026-12-15T09:00:00", 1_200)

    @Test fun eachPeriodHasItsOwnSentence() {
        show(listOf(thisWeek, note("b", "2026-12-08T09:00:00", 600)))
        waitShows("insight-headline", "You saved about 32m this week")
        choose(InsightGrain.MONTH)
        waitShows("insight-headline", "You saved about 48m this month")
        choose(InsightGrain.YEAR)
        waitShows("insight-headline", "You saved about 48m this year")
        choose(InsightGrain.ALL)
        waitShows("insight-headline", "You have saved about 48m so far")
        choose(InsightGrain.WEEK)
        waitShows("insight-headline", "You saved about 32m this week")
        back()
        waitShows("insight-headline", "You saved about 15m")
    }

    @Test fun theSpeedAndTheStreakSitUnderTheHeadlineAndTheStreakIsNotSaidTwice() {
        show(listOf(thisWeek))
        waitShows("insight-headline", "Estimate, compared with typing at 36 words a minute.")
        compose.onNodeWithTag("insight-streak").assertTextEquals("Current streak: 1 day")
        compose.onAllNodesWithText("Current streak", substring = true).assertCountEquals(1)
        compose.onNodeWithTag("insight-headline").assertHasClickAction()
    }

    @Test fun nothingSavedLeadsWithTheWordsAndNeverWithZeroSeconds() {
        show(listOf(note("a", "2026-12-15T09:00:00", 6)))
        waitShows("insight-headline", "You dictated 6 words this week")
        compose.onAllNodesWithText("saved about", substring = true).assertCountEquals(0)
        compose.onAllNodesWithText("typing at", substring = true).assertCountEquals(0)
    }

    @Test fun nothingMeasuredLeadsWithTheWordsAndSpokenSaysNotRecorded() {
        show(listOf(note("a", "2026-12-15T09:00:00", 3_144, durationMs = 0)))
        waitShows("insight-headline", "You dictated 3,144 words this week")
        compose.onNodeWithTag("insight-time", useUnmergedTree = true).assertTextEquals("Not recorded")
    }

    @Test fun aQuietPastPeriodOffersTheCurrentOneAndShowsNoZeros() {
        show(listOf(thisWeek, note("old", "2026-12-01T09:00:00", 5)))
        waitTag("insight-headline")
        back()
        waitTag("insights-empty-current")
        absent("insight-headline")
        absent("insight-words")
        compose.onNodeWithTag("insights-empty-current").performScrollTo().performClick()
        waitShows("insight-headline", "You saved about 32m this week")
    }

    @Test fun aQuietCurrentPeriodOffersToRecord() {
        show(listOf(note("old", "2026-12-01T09:00:00", 5)))
        waitTag("insights-empty-record")
        absent("insight-headline")
        absent("insight-words")
    }

    @Test fun thePageReadsHeadlineFiguresHighlightsActivityGoalWordsDetailsShare() {
        show(listOf(thisWeek, note("b", "2026-12-15T10:00:00", 40)))
        waitTag("insight-words-more")
        fun top(tag: String) = compose.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode().positionInRoot.y
        val order = listOf(
            "insight-headline", "insight-words", "insight-highlights-streak", "insight-activity-summary", "insight-goal",
            "insight-words-more", "insight-more-details", "insight-share",
        )
        val tops = order.map(::top)
        assertEquals(order.toString() + tops, tops.sorted(), tops)
    }

    @Test fun theLongestStreakSaysWhatHistoryItReads() {
        show(listOf(thisWeek, note("o", "2026-12-15T10:00:00", 5, source = "overlay")))
        waitTag("insight-highlights-streak")
        compose.onNodeWithText("Longest streak in all history").assertExists()
        compose.onNodeWithText("Active days in this period: 1").assertExists()
        compose.onNodeWithTag("insight-filters-toggle").performScrollTo().performClick()
        compose.onNodeWithTag("insight-filter-Source-Floating mic").performScrollTo().performClick()
        compose.waitUntilIdling { compose.onAllNodesWithText("Longest streak with these filters").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("insight-streak").assertTextEquals("Current streak with these filters: 1 day")
        fun top(tag: String) = compose.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode().positionInRoot.y
        assertTrue("The filter note comes before the total it limits", top("insight-filtered-note") < top("insight-headline"))
    }

    @Test fun aUsualTimeNeedsThreeNotes() {
        show(listOf(thisWeek, note("b", "2026-12-15T10:00:00", 5)))
        waitTag("insight-longest")
        absent("insight-busiest-time")
    }

    @Test fun threeNotesNameAUsualTime() {
        show(listOf(thisWeek, note("b", "2026-12-15T10:00:00", 5), note("c", "2026-12-15T11:00:00", 5)))
        waitTag("insight-busiest-time")
    }

    @Test fun theMilestoneIsNotReadAsTheWeeklyGoalAndIsLeftOutOfAPastPeriod() {
        show(listOf(thisWeek, note("b", "2026-12-08T09:00:00", 600)))
        waitTag("insight-milestone")
        val milestone = compose.onNodeWithTag("insight-milestone").fetchSemanticsNode()
        assertNull(milestone.config.getOrNull(SemanticsProperties.StateDescription))
        compose.onNodeWithTag("insight-milestone").assertTextContains("1,800 words in your saved dictations")
            .assertTextContains("Next milestone: 5,000 words. Remaining: 3,200.")
        back()
        waitShows("insight-headline", "You saved about 15m")
        absent("insight-milestone")
    }

    @Test fun theShareCardKeepsRoomUnderItsLastLine() {
        show(listOf(thisWeek))
        waitTag("insight-share-note")
        val card = compose.onNodeWithTag("insight-share", useUnmergedTree = true).fetchSemanticsNode()
        val line = compose.onNodeWithTag("insight-share-note", useUnmergedTree = true).fetchSemanticsNode()
        val gap = (card.positionInRoot.y + card.size.height) - (line.positionInRoot.y + line.size.height)
        assertTrue("Only $gap px under the last line", gap >= 12 * compose.density.density)
    }

    @Test fun aStreakThatIsStillAliveShowsInAnEmptyNewWeek() {
        now = LocalDateTime.parse("2026-12-14T09:00:00").toInstant(ZoneOffset.UTC)
        show(listOf(note("sunday", "2026-12-13T09:00:00", 5)))
        waitTag("insights-empty-record")
        compose.onNodeWithTag("insight-streak").assertTextEquals("Current streak: 1 day")
        back()
        waitTag("insight-headline")
    }

    @Test fun noteWithoutWordsGivesNoZeroHeadline() {
        val dots = TranscriptEntry(id = "dots", createdAt = LocalDateTime.parse("2026-12-15T09:00:00").toInstant(ZoneOffset.UTC).toEpochMilli(), text = "...", original = "...", durationMs = 60_000)
        show(listOf(dots))
        waitTag("insight-summary")
        absent("insight-headline")
        compose.onNodeWithTag("insight-streak").assertExists()
    }

    @Test fun withTheComparisonOffTheHeadlineGivesTheWordsEvenWhenTimeWouldBeSaved() {
        compose.activity.appPrefs().edit().putInt("insights_typing_wpm", 0).commit()
        show(listOf(thisWeek))
        waitShows("insight-headline", "You dictated 1,200 words this week")
        absent("insight-saved-note")
    }

    @Test fun theHeadlineIsAHeadingOnTheNodeAScreenReaderFocuses() {
        show(listOf(thisWeek))
        waitTag("insight-headline")
        compose.onNodeWithTag("insight-headline").assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
    }

    /** 12 h 59 min is as long as a spoken figure gets in practice, and 9 min 59 s is the longest one that still carries seconds. */
    private fun spokenStaysOnOneLine(locale: String) {
        RuntimeEnvironment.setQualifiers("+$locale")
        val app = compose.activity
        val localised = app.createConfigurationContext(RuntimeEnvironment.getApplication().resources.configuration)
        compose.setContent {
            androidx.compose.runtime.CompositionLocalProvider(
                androidx.compose.ui.platform.LocalContext provides localised,
                androidx.compose.ui.platform.LocalConfiguration provides localised.resources.configuration,
            ) {
                BabbleFlowTheme(false) { InsightsScreen(localised, app.appPrefs(), listOf(note("a", "2026-12-15T09:00:00", 9_000, durationMs = spokenMs)), 0, false, "", {}, now = now, zone = zone) }
            }
        }
        waitTag("insight-summary")
        val node = compose.onNodeWithTag("insight-time", useUnmergedTree = true).fetchSemanticsNode()
        val layouts = mutableListOf<TextLayoutResult>()
        node.config[SemanticsActions.GetTextLayoutResult].action!!.invoke(layouts)
        assertEquals("$locale: ${node.config[SemanticsProperties.Text]}", 1, layouts.single().lineCount)
    }
    private var spokenMs = (12 * 3600 + 59 * 60) * 1000L

    @Test fun spokenFitsEnglish() = spokenStaysOnOneLine("en-rUS")
    @Test fun spokenFitsSpanish() = spokenStaysOnOneLine("es-rES")
    @Test fun spokenFitsFrench() = spokenStaysOnOneLine("fr-rFR")
    @Test fun spokenFitsItalian() = spokenStaysOnOneLine("it-rIT")
    @Test fun spokenFitsJapanese() = spokenStaysOnOneLine("ja-rJP")
    @Test fun spokenFitsPortuguese() = spokenStaysOnOneLine("pt-rBR")
    @Test fun spokenFitsRussian() = spokenStaysOnOneLine("ru-rRU")
    @Test fun spokenFitsTurkish() = spokenStaysOnOneLine("tr-rTR")
    @Test fun spokenFitsChinese() = spokenStaysOnOneLine("zh-rCN")
}

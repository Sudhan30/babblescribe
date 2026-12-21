package dev.sudharsana.babbleflow

import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import kotlinx.coroutines.runBlocking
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
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import javax.crypto.KeyGenerator

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class InsightsUiTest {
    @get:Rule val retrying = RetryOnComposeRace()
    private val compose get() = retrying.compose
    private lateinit var history: TranscriptRepository

    @Before fun setup() {
        val c = compose.activity
        c.appPrefs().edit().clear().putString(FirstRun.KEY, "phone").commit()
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        history = TranscriptRepository(c, TranscriptStore(TranscriptDatabase(c, "insights-ui-${UUID.randomUUID()}.db"), AesHistoryCipher { key }))

        // One clock read: "today" and "now" must come from the same instant or a midnight crossing splits them.
        val zone = ZoneId.systemDefault()
        val nowInstant = Instant.now()
        val now = nowInstant.toEpochMilli()
        val today = nowInstant.atZone(zone).toLocalDate()
        fun daysAgo(days: Long) = today.minusDays(days).atStartOfDay(zone).toInstant().toEpochMilli()

        val a = TranscriptEntry(
            id = "a", createdAt = now - 10, text = "A polished and longer final message",
            original = "PrivateMemento hello வணக்கம் உலகம்", durationMs = 60000, provider = "My GPU", model = "whisper-large-v3",
            languages = setOf("en", "ta"), recognitionMs = 1200, textProcessingMs = 300, speechMode = "remote", source = "studio",
        )
        val b = TranscriptEntry(
            id = "b", createdAt = now - 5, text = "Hello world", durationMs = 30000, provider = "Pocket Whisper", model = "whisper-base",
            languages = setOf("en"), recognitionMs = 1800, speechMode = "phone", source = "overlay",
        )
        val tenDaysAgo = TranscriptEntry(id = "c", createdAt = daysAgo(10), text = "One old thought", languages = setOf("en"))
        val lastYear = TranscriptEntry(id = "d", createdAt = daysAgo(400), text = "Yesterday", languages = setOf("en"))
        runBlocking { listOf(a, b, tenDaysAgo, lastYear).forEach { history.save(it, history.policy()) } }
    }

    private fun hasTagText(tag: String, text: String): Boolean =
        compose.onAllNodesWithTag(tag).fetchSemanticsNodes().any { node ->
            node.config.getOrElse(SemanticsProperties.Text) { emptyList() }.any { it.text == text }
        }

    private fun idleMainLooper() = shadowOf(android.os.Looper.getMainLooper()).idle()

    /** Insights are recalculated off the main thread, so every figure is awaited by the exact value it should show. */
    private fun waitWords(words: String) {
        compose.waitUntilIdling {
            idleMainLooper()
            hasTagText("insight-words", words)
        }
    }

    /** Waits until the time saved figure at the top of the page shows this text (the page's one place for the typing comparison). */
    private fun waitSaved(text: String) {
        compose.waitUntilIdling {
            idleMainLooper()
            compose.onAllNodesWithTag("insight-saved", useUnmergedTree = true).fetchSemanticsNodes().any { node ->
                node.config.getOrElse(SemanticsProperties.Text) { emptyList() }.any { it.text == text }
            }
        }
    }

    /** Waits until a node with exactly this text is in the tree. Use before any assertion that follows a change. */
    private fun waitForText(text: String) {
        compose.waitUntilIdling {
            idleMainLooper()
            compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun capture(name: String) = compose.runOnIdle {
        val view = compose.activity.window.decorView
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(bitmap))
        val dir = File("../artifacts/screenshots").apply { mkdirs() }
        File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
    }

    @Test fun rangesChartClipboardAndShareUseOnlyAggregateData() {
        compose.setContent { BabbleFlowApp(compose.activity, "insights", history) }
        waitWords("6")
        compose.onNodeWithTag("insight-takes").assertTextEquals("2")
        compose.onNodeWithTag("quick-record-button").assertIsDisplayed()
        capture("14-insights-week")

        compose.onNodeWithTag("insight-range-MONTH").performClick()
        // The calendar month holds the ten days old note only when that day is still in this month.
        waitWords(if (LocalDate.now().minusDays(10).month == LocalDate.now().month) "9" else "6")
        capture("15-insights-month")

        compose.onNodeWithTag("insight-range-ALL").performClick()
        waitWords("10")
        waitForText("Your yearly rhythm")
        compose.onNodeWithText("Your yearly rhythm").performScrollTo().assertIsDisplayed()

        // Share first: the copy confirmation snackbar covers the lower buttons for a few seconds.
        compose.onNodeWithText("Share summary").performScrollTo().performClick()
        val chooser = shadowOf(compose.activity).nextStartedActivity
        assertEquals(Intent.ACTION_CHOOSER, chooser.action)
        val shared = chooser.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)!!.getStringExtra(Intent.EXTRA_TEXT)!!
        assertFalse(shared.contains("PrivateMemento"))

        compose.onNodeWithText("Copy summary").performScrollTo().performClick()
        compose.runOnIdle {
            val clipboard = compose.activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val text = clipboard.primaryClip!!.getItemAt(0).text.toString()
            assertTrue(text.contains("10 original words"))
            assertFalse(text.contains("PrivateMemento"))
            assertFalse(text.contains("My GPU"))
        }
    }

    /**
     * Regression: this test used to fail at the typing-equivalent assertion about one run in twenty.
     *
     * Saving the typing pace writes a SharedPreference, and BabbleFlowApp bumps `revision` on every preference change.
     * A new revision restarts the insights calculation on Dispatchers.Default, a real thread that the test clock does
     * not control. The assertion ran straight after the click, so it raced that thread: when the figures were
     * mid-recalculation the typing figure was not in the tree yet. The test now
     * waits for the exact figure, and the screen keeps the previous figures on screen while it recalculates.
     */
    @Test fun typingComparisonKeepsCustomPaceEditableAndDeletingHistoryUpdatesInsights() {
        compose.activity.appPrefs().edit().putInt("insights_typing_wpm", 1).commit()
        compose.setContent { BabbleFlowApp(compose.activity, "insights", history) }
        waitWords("6")
        compose.onNodeWithTag("insight-saved",useUnmergedTree=true).assertTextEquals("4m 26s")
        openMoreDetails()
        compose.onNodeWithText("Change typing pace").performScrollTo().performClick()
        compose.onNodeWithText("Words per minute").assertTextContains("1").performTextReplacement("2")
        compose.onNodeWithText("Save").performClick()

        waitSaved("1m 26s")
                compose.runOnIdle { runBlocking { history.delete("a") } }
        waitWords("2")
        compose.onNodeWithTag("insight-words").performScrollTo().assertTextEquals("2")
    }

    @Test fun theFourFigureSummaryLeadsAndNoLaterSectionRepeatsAFigure() {
        compose.activity.appPrefs().edit().putInt("insights_typing_wpm", 45).commit()
        compose.setContent { BabbleFlowApp(compose.activity, "insights", history) }
        waitWords("6")
        compose.onNodeWithTag("insight-summary").assertExists()
        // Words, notes, spoken time and time saved are all on the page's first screen.
        listOf("insight-words", "insight-takes", "insight-time", "insight-saved").forEach { tag ->
            compose.onNodeWithTag(tag, useUnmergedTree = true).assertExists()
        }
        compose.onNodeWithTag("insight-words").assertTextEquals("6")
        // Rows that restated a figure from the summary or from another section are gone.
        compose.onNodeWithText("Recording pace").assertDoesNotExist()
        compose.onNodeWithText("Words removed by polishing").assertDoesNotExist()
    }

    @Test fun typingComparisonUsesAverageWithoutSetup() {
        compose.setContent { BabbleFlowApp(compose.activity, "insights", history) }
        waitWords("6")
        // Six words take 10 s to type at the average and longer than that to record, so nothing is saved and nothing goes negative.
        compose.onNodeWithTag("insight-saved",useUnmergedTree=true).assertTextEquals("0s")
        compose.onNodeWithTag("insight-saved-note").assertTextContains("36 words a minute",substring=true)
        assertFalse(compose.activity.appPrefs().contains("insights_typing_wpm"))
        openMoreDetails()
        compose.onNodeWithText("Change typing pace").performScrollTo().assertIsDisplayed()
        capture("insights-default-average")
    }

    @Test fun customTypingPaceCanResetToAverageOrBeTurnedOff() {
        val prefs=compose.activity.appPrefs()
        prefs.edit().putInt("insights_typing_wpm",2).commit()
        compose.setContent { BabbleFlowApp(compose.activity, "insights", history) }
        waitWords("6")
        compose.onNodeWithTag("insight-saved",useUnmergedTree=true).assertTextEquals("1m 26s")
        openMoreDetails()
        compose.onNodeWithText("Change typing pace").performScrollTo().performClick()
        compose.onNodeWithText("Use average (36 words/minute)").performClick()
        waitSaved("0s")
        assertFalse(prefs.contains("insights_typing_wpm"))
        compose.onNodeWithText("Change typing pace").performScrollTo().performClick()
        compose.onNodeWithText("Turn off typing comparison").performClick()
        waitForText("Set pace")
        assertEquals(0,prefs.getInt("insights_typing_wpm",-1))
        compose.onNodeWithTag("insight-saved", useUnmergedTree = true).assertTextEquals("Set pace")
    }

    @Test fun aSavedDisabledComparisonStaysOffUntilAverageIsChosen() {
        compose.activity.appPrefs().edit().putInt("insights_typing_wpm",0).commit()
        compose.setContent { BabbleFlowApp(compose.activity,"insights",history) }
        waitWords("6")
        compose.onNodeWithTag("insight-saved",useUnmergedTree=true).assertTextEquals("Set pace")
        openMoreDetails()
        compose.onNodeWithText("Set your typing pace for a comparison").performScrollTo().performClick()
        compose.onNodeWithText("Words per minute").assertTextContains("36")
        compose.onNodeWithText("Use average (36 words/minute)").performClick()
        waitSaved("0s")
    }

    @Test fun stepperMovesToThePreviousMonthAndFiltersCanBeClearedAgain() {
        compose.setContent { BabbleFlowApp(compose.activity, "insights", history) }
        waitWords("6")
        compose.onNodeWithTag("insight-range-MONTH").performClick()
        val format = java.time.format.DateTimeFormatter.ofPattern("MMMM yyyy")
        val thisMonth = LocalDate.now().withDayOfMonth(1)
        compose.waitUntilIdling { idleMainLooper(); hasTagText("insight-period-label", thisMonth.format(format)) }
        compose.onNodeWithTag("insight-period-next").assertIsNotEnabled()

        compose.onNodeWithTag("insight-period-previous").performClick()
        compose.waitUntilIdling { idleMainLooper(); hasTagText("insight-period-label", thisMonth.minusMonths(1).format(format)) }
        compose.onNodeWithTag("insight-period-next").assertIsEnabled()
        compose.onNodeWithTag("insight-period-next").performClick()
        compose.waitUntilIdling { idleMainLooper(); hasTagText("insight-period-label", thisMonth.format(format)) }

        compose.onNodeWithTag("insight-filters-toggle").performClick()
        compose.onNodeWithTag("insight-filter-Source-Floating mic").performScrollTo().performClick()
        waitForText("Filters (1)")
        compose.waitUntilIdling { idleMainLooper(); compose.onAllNodesWithTag("insight-filtered-note").fetchSemanticsNodes().isNotEmpty() }
        waitWords("2")

        compose.onNodeWithTag("insight-filters-clear").performClick()
        waitForText("Filters")
        compose.waitUntilIdling { idleMainLooper(); compose.onAllNodesWithTag("insight-filtered-note").fetchSemanticsNodes().isEmpty() }
        waitWords(if (LocalDate.now().minusDays(10).month == LocalDate.now().month) "9" else "6")
    }

    private fun waitTag(tag: String, present: Boolean = true) = compose.waitUntilIdling {
        idleMainLooper()
        compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() == present
    }

    /** The nine detail sections sit behind one closed row; a test that needs one opens the row first. */
    private fun openMoreDetails() {
        waitTag("insight-more-details")
        compose.onNodeWithTag("insight-more-details").performScrollTo().performClick()
    }

    @Test fun wordsCanBeHiddenAndShownAgainAndChartsOfferLists() {
        runBlocking {
            history.save(TranscriptEntry(id = "w", createdAt = System.currentTimeMillis() - 1, text = "x", original = "banana banana banana", languages = setOf("en")), history.policy())
        }
        compose.setContent { BabbleFlowApp(compose.activity, "insights", history) }
        waitTag("insight-word-banana")
        compose.onNodeWithTag("insight-words-summary").performScrollTo().assertTextEquals("\"banana\" came up most, 3 times.")

        compose.onNodeWithTag("insight-word-banana").performScrollTo().performTouchInput { longClick() }
        waitTag("insight-word-banana", present = false)
        compose.onNodeWithTag("insight-hidden-words").performScrollTo().performClick()
        compose.onNodeWithText("Show").performClick()
        compose.onNodeWithText("Done").performClick()
        waitTag("insight-word-banana")

        // Every chart has a sentence that states the finding, and a list alternative.
        openMoreDetails()
        compose.onNodeWithTag("insight-heatmap-summary").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("insight-heatmap-list").performScrollTo().performClick()
        compose.onNodeWithTag("insight-heat-0-0").assertDoesNotExist()
        compose.onNodeWithTag("insight-heatmap-list").performClick()
        compose.onNodeWithTag("insight-heat-0-0").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("insight-activity-summary").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("insight-cleanup-summary").performScrollTo().assertIsDisplayed()

        compose.onNodeWithTag("insight-range-MONTH").performScrollTo().performClick()
        waitTag("insight-view-calendar")
        compose.onNodeWithTag("insight-view-calendar").performScrollTo().performClick()
        waitTag("insight-calendar")
        compose.onNodeWithTag("insight-activity-list").performScrollTo().performClick()
        waitTag("insight-calendar", present = false)
    }

    /** A word row hides its word on a long press only: a tap has no action, so a screen reader never announces "double tap to activate". */
    @Test fun aWordRowHasALongPressAndNoClickAction() {
        runBlocking {
            history.save(TranscriptEntry(id = "w", createdAt = System.currentTimeMillis() - 1, text = "x", original = "banana banana banana", languages = setOf("en")), history.policy())
        }
        compose.setContent { BabbleFlowApp(compose.activity, "insights", history) }
        waitTag("insight-word-banana")
        val row = compose.onNodeWithTag("insight-word-banana").performScrollTo()
        row.assertHasNoClickAction()
        val hide = compose.activity.getString(R.string.insy_hide_word)
        val config = row.fetchSemanticsNode().config
        assertFalse("A word row must not offer a click", config.contains(androidx.compose.ui.semantics.SemanticsActions.OnClick))
        assertEquals("The long press says what it does", hide, config[androidx.compose.ui.semantics.SemanticsActions.OnLongClick].label)
        assertEquals("The custom action stays for screen readers", listOf(hide), config[androidx.compose.ui.semantics.SemanticsActions.CustomActions].map { it.label })

        // A plain tap changes nothing.
        row.performTouchInput { click() }
        idleMainLooper()
        compose.onNodeWithTag("insight-word-banana").assertExists()

        // The semantic long click hides the word, the same as the touch long press.
        row.performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnLongClick)
        waitTag("insight-word-banana", present = false)
    }

    /** A note from last Friday, so the weekly recap has something to describe whatever day the test runs. */
    private fun saveLastWeekNote() = runBlocking {
        val zone = ZoneId.systemDefault()
        val friday = LocalDate.now().with(java.time.temporal.TemporalAdjusters.previousOrSame(java.time.DayOfWeek.MONDAY)).minusDays(3)
        history.save(
            TranscriptEntry(
                id = "recap", createdAt = friday.atTime(10, 0).atZone(zone).toInstant().toEpochMilli(),
                text = "kiwi kiwi kiwi", original = "kiwi kiwi kiwi", languages = setOf("en"),
            ),
            history.policy(),
        )
    }

    @Test fun homeShowsOneWeekCardAndNoSeparateRecap() {
        saveLastWeekNote()
        compose.setContent { BabbleFlowApp(compose.activity, "home", history) }
        waitTag("home-week-card")
        compose.onNodeWithTag("home-recap").assertDoesNotExist()
        compose.onAllNodesWithTag("home-week-card").assertCountEquals(1)
    }

    @Test fun weeklyGoalIsEditedInInsights() {
        compose.setContent { BabbleFlowApp(compose.activity, "insights", history) }
        waitForText("Edit goal")
        compose.onNodeWithText("Edit goal").performScrollTo().performClick()
        compose.onNodeWithText("Words per week").performTextReplacement("750")
        compose.onNodeWithText("Save").performClick()
        compose.waitUntilIdling { idleMainLooper(); compose.activity.appPrefs().getInt("weekly_word_goal", 0) == 750 }
    }

    @Test fun recapCardOnInsightsSharesCountsOnlyAndOpensTheLongestNote() {
        saveLastWeekNote()
        compose.setContent { BabbleFlowApp(compose.activity, "insights", history) }
        waitTag("insight-recap")
        compose.onNodeWithTag("insight-recap-share").performScrollTo().performClick()
        val chooser = shadowOf(compose.activity).nextStartedActivity
        val shared = chooser.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)!!.getStringExtra(Intent.EXTRA_TEXT)!!
        assertTrue(shared.contains("3 words"));assertFalse(shared.contains("kiwi"))

        compose.onNodeWithTag("insight-recap-longest").performScrollTo().performClick()
        compose.waitUntilIdling { idleMainLooper(); OpenNote.take() == null }
        compose.onNodeWithTag("insight-recap-dismiss").assertDoesNotExist()
    }

    @Test fun paceAndLengthSectionsOfferChartsAndLists() {
        runBlocking {
            history.save(TranscriptEntry(id = "t", createdAt = System.currentTimeMillis() - 2, text = "x", original = "one two three four", durationMs = 60000, languages = setOf("en")), history.policy())
        }
        compose.setContent { BabbleFlowApp(compose.activity, "insights", history) }
        openMoreDetails()
        waitTag("insight-pace-summary")
        compose.onNodeWithTag("insight-pace-chart").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("insight-pace-list").performScrollTo().performClick()
        waitTag("insight-pace-chart", present = false)
        compose.onNodeWithTag("insight-length-summary").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("insight-longest").performScrollTo().assertIsDisplayed()
    }

    private val isButton = SemanticsMatcher("has the button role") { it.config.getOrNull(SemanticsProperties.Role) == androidx.compose.ui.semantics.Role.Button }
    private fun stateOfMoreDetails(): String? = compose.onNodeWithTag("insight-more-details").fetchSemanticsNode().config.getOrNull(SemanticsProperties.StateDescription)
    private fun hasLabel(text: String) = compose.onAllNodesWithText(text, ignoreCase = true).fetchSemanticsNodes().isNotEmpty()

    @Test fun theLongTailSitsBehindOneClosedRowThatSaysItsState() {
        val c = compose.activity
        compose.setContent { BabbleFlowApp(c, "insights", history) }
        waitWords("6")
        waitTag("insight-more-details")
        // In view without a tap: the figures, Activity, the weekly goal, Highlights and Your words. The heat map is not.
        compose.onNodeWithTag("insight-streak").assertExists()
        compose.onNodeWithTag("insight-longest").assertExists()
        compose.onAllNodesWithTag("insight-heatmap-summary").assertCountEquals(0)
        compose.onNodeWithTag("insight-summary").assertExists()
        compose.onNodeWithTag("insight-activity-summary").assertExists()
        assertTrue(hasLabel(c.getString(R.string.insx_weekly_goal)))
        assertTrue(hasLabel(c.getString(R.string.insx_edit_goal)))
        // The setups and processing sections, and the rest of the long tail, are absent while the row is closed.
        listOf(R.string.insx_setups, R.string.insx_pace_processing, R.string.insx_where_dictate).forEach {
            assertFalse("${c.getString(it)} must be hidden while closed", hasLabel(c.getString(it)))
        }
        compose.onAllNodesWithTag("insight-cleanup-summary").assertCountEquals(0)

        val row = compose.onNodeWithTag("insight-more-details")
        row.assert(isButton)
        assertEquals(c.getString(R.string.state_collapsed), stateOfMoreDetails())

        openMoreDetails()
        compose.waitUntilIdling { idleMainLooper(); stateOfMoreDetails() == c.getString(R.string.state_expanded) }
        listOf(R.string.insx_setups, R.string.insx_pace_processing, R.string.insx_where_dictate).forEach {
            assertTrue("${c.getString(it)} must show once opened", hasLabel(c.getString(it)))
        }
        compose.onNodeWithTag("insight-cleanup-summary").assertExists()

        compose.onNodeWithTag("insight-more-details").performClick()
        compose.waitUntilIdling { idleMainLooper(); !hasLabel(c.getString(R.string.insx_setups)) }
        assertEquals(c.getString(R.string.state_collapsed), stateOfMoreDetails())
    }

    @Test fun theMoreDetailsRowKeepsItsStateAcrossARotation() {
        val c = compose.activity
        val now = System.currentTimeMillis()
        val entries = listOf(
            TranscriptEntry(id = "r1", createdAt = now - 10, text = "hello there", original = "hello there", durationMs = 4000, provider = "My GPU", model = "whisper-large-v3", languages = setOf("en"), speechMode = "remote", source = "studio"),
            TranscriptEntry(id = "r2", createdAt = now - 5, text = "second note", original = "second note", durationMs = 3000, provider = "My GPU", model = "whisper-large-v3", languages = setOf("en"), speechMode = "remote", source = "studio"),
        )
        val tester = androidx.compose.ui.test.junit4.StateRestorationTester(compose)
        tester.setContent { BabbleFlowTheme(false) { InsightsScreen(c, c.appPrefs(), entries, 0, false, "", {}) } }
        waitTag("insight-more-details")
        assertEquals(c.getString(R.string.state_collapsed), stateOfMoreDetails())
        openMoreDetails()
        compose.waitUntilIdling { idleMainLooper(); stateOfMoreDetails() == c.getString(R.string.state_expanded) }

        tester.emulateSavedInstanceStateRestore()
        waitTag("insight-more-details")
        assertEquals("Open before a rotation, open after it", c.getString(R.string.state_expanded), stateOfMoreDetails())
        assertTrue(hasLabel(c.getString(R.string.insx_pace_processing)))
    }

    @Test fun highlightsNameTheStreakTheUsualTimeAndTheNextMilestone() {
        compose.setContent { BabbleFlowApp(compose.activity, "insights", history) }
        waitWords("6")
        waitTag("insight-streak")
        compose.onNodeWithTag("insight-streak").assertTextEquals("1 day")
        compose.onNodeWithTag("insight-busiest-time").assertExists()
        // All ten words saved, not only the six of this week.
        compose.onNodeWithTag("insight-milestone").performScrollTo().assertTextContains("10 words in your saved notes")
            .assertTextContains("Next milestone: 1,000 words. 990 to go.")
        // Week names its busiest day over the chart, so the row is left out; All time has no such line for days.
        compose.onNodeWithTag("insight-best-day").assertDoesNotExist()
        compose.onNodeWithTag("insight-range-ALL").performScrollTo().performClick()
        waitTag("insight-best-day")
    }

    @Test fun aFilteredViewShowsNoMilestone() {
        compose.setContent { BabbleFlowApp(compose.activity, "insights", history) }
        waitWords("6")
        waitTag("insight-milestone")
        compose.onNodeWithTag("insight-filters-toggle").performClick()
        compose.onNodeWithTag("insight-filter-Source-Floating mic").performScrollTo().performClick()
        waitWords("2")
        waitTag("insight-milestone", present = false)
    }

    @Test fun onlyFiveWordsAreInViewUntilAskedForMore() {
        val words = "apple apple banana banana cherry cherry damson damson elder elder fig fig grape grape"
        runBlocking { history.save(TranscriptEntry(id = "w", createdAt = System.currentTimeMillis() - 1, text = "x", original = words, languages = setOf("en")), history.policy()) }
        compose.setContent { BabbleFlowApp(compose.activity, "insights", history) }
        waitTag("insight-word-apple")
        compose.onNodeWithTag("insight-word-elder").assertExists()
        compose.onNodeWithTag("insight-word-grape").assertDoesNotExist()
        compose.onNodeWithTag("insight-words-more").performScrollTo().performClick()
        waitTag("insight-word-grape")
        compose.onNodeWithTag("insight-words-more").performScrollTo().performClick()
        waitTag("insight-word-grape", present = false)
    }

    @Test fun homeScorecardOpensDedicatedInsightsScreen() {
        compose.setContent { BabbleFlowApp(compose.activity, repository = history) }
        compose.waitUntilIdling {
            idleMainLooper()
            compose.onAllNodesWithTag("home-week-card").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("home-week-card").performScrollTo().assertIsDisplayed().performClick()
        waitWords("6")
        compose.onNodeWithTag("insight-summary").assertIsDisplayed()
    }
}

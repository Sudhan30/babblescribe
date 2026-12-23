package dev.sudharsana.babbleflow

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset

/** The recap card in Insights and the page it opens. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class RecapUiTest {
    @get:Rule val retrying = RetryOnComposeRace()
    private val compose get() = retrying.compose
    private val zone: ZoneId = ZoneOffset.UTC
    private val now: Instant = LocalDateTime.parse("2026-11-18T12:00:00").toInstant(ZoneOffset.UTC)
    private var opened: String? = null

    @Before fun setup() {
        compose.activity.appPrefs().edit().clear().commit()
    }

    private fun note(time: String, words: Int = 100): TranscriptEntry {
        val text = List(words) { "w$it" }.joinToString(" ")
        return TranscriptEntry(id = time, createdAt = LocalDateTime.parse(time).toInstant(ZoneOffset.UTC).toEpochMilli(), text = text, original = text,
            durationMs = 60_000, source = "studio")
    }

    private fun three(day: String, words: Int = 100) = listOf("08", "09", "10").map { note("${day}T$it:00:00", words) }

    private fun content(screen: @androidx.compose.runtime.Composable () -> Unit) = compose.setContent {
        BabbleFlowTheme(false) { Surface(color = MaterialTheme.colorScheme.background) { screen() } }
    }

    private fun insights(entries: List<TranscriptEntry>) = content {
        InsightsScreen(compose.activity, compose.activity.appPrefs(), entries, 0, false, "", { opened = it }, now = now, zone = zone)
    }

    private fun recap(entries: List<TranscriptEntry>) = content {
        RecapScreen(compose.activity, compose.activity.appPrefs(), entries, false, "", now = now, zone = zone)
    }

    private fun texts(tag: String): List<String> = compose.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().flatMap { node ->
        fun all(n: androidx.compose.ui.semantics.SemanticsNode): List<String> =
            n.config.getOrElse(SemanticsProperties.Text) { emptyList() }.map { it.text } + n.children.flatMap(::all)
        all(node)
    }

    private fun waitTag(tag: String) = compose.waitUntilIdling { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
    private fun waitPeriod(text: String) = compose.waitUntilIdling { texts("recap-period") == listOf(text) }
    private fun absent(tag: String) = compose.onAllNodesWithTag(tag, useUnmergedTree = true).assertCountEquals(0)

    @Test fun theCardSitsUnderTheFiguresAndOpensTheRecap() {
        insights(three("2026-10-05") + note("2026-11-17T09:00:00"))
        waitTag("insight-period-recap")
        compose.onNodeWithTag("insight-period-recap").assertTextContains("Month and year recap").assertTextContains("October 2026").assertHasClickAction()
            .assertHeightIsAtLeast(androidx.compose.ui.unit.Dp(48f))
        val figures = compose.onNodeWithTag("insight-summary").fetchSemanticsNode().boundsInRoot.bottom
        val card = compose.onNodeWithTag("insight-period-recap").fetchSemanticsNode().boundsInRoot.top
        assertTrue(card >= figures)
        compose.onNodeWithTag("insight-period-recap").performScrollTo().performClick()
        assertEquals(Routes.RECAP, opened)
    }

    @Test fun noCardWithTooLittleData() {
        insights(three("2026-10-05").drop(1) + note("2026-11-17T09:00:00"))
        waitTag("insight-summary")
        absent("insight-period-recap")
    }

    @Test fun noCardBesideAFilteredView() {
        insights(three("2026-10-05") + note("2026-11-17T09:00:00").copy(pinned = true))
        waitTag("insight-period-recap")
        compose.onNodeWithTag("insight-filters-toggle").performScrollTo().performClick()
        compose.onNodeWithTag("insight-filter-pinned").performScrollTo().performClick()
        waitTag("insight-filtered-note")
        absent("insight-period-recap")
    }

    @Test fun thePageShowsTheFiguresAndStepsOnlyThroughPeriodsWithData() {
        recap(three("2026-07-05") + three("2026-10-05", words = 400))
        waitPeriod("October 2026")
        compose.onNodeWithText("1,200").assertExists()
        compose.onNodeWithTag("recap-period").assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
        assertTrue(texts("recap-saved").any { it.startsWith("You saved about") })
        // August and September hold nothing, so one step back is July.
        compose.onNodeWithTag("recap-next").assertIsNotEnabled()
        compose.onNodeWithTag("recap-previous").assertContentDescriptionContains("Previous month, July 2026", substring = true)
        compose.onNodeWithTag("recap-previous").performClick()
        waitPeriod("July 2026")
        compose.onNodeWithTag("recap-previous").assertIsNotEnabled()
        absent("recap-change")
        // Only months exist, so there is nothing to switch to.
        absent("recap-kind-YEAR")
    }

    @Test fun thePageSwitchesBetweenMonthsAndYears() {
        recap(three("2025-07-05") + three("2026-10-05"))
        waitPeriod("October 2026")
        compose.onNodeWithTag("recap-kind-YEAR").performClick()
        waitPeriod("2025")
        compose.onNodeWithTag("recap-kind-MONTH").performClick()
        waitPeriod("October 2026")
    }

    @Test fun thePageSaysPlainlyWhenThereIsNothingToShow() {
        recap(emptyList())
        waitTag("recap-empty")
        compose.onNodeWithText("No recap yet").assertExists()
        absent("recap-period")
    }

    @Test fun theNewDayAndANewTimeZoneRecalculateTheOpenPage() {
        val at = androidx.compose.runtime.mutableStateOf(LocalDateTime.parse("2026-11-30T23:30:00").toInstant(ZoneOffset.UTC))
        val where = androidx.compose.runtime.mutableStateOf<ZoneId>(ZoneOffset.UTC)
        val history = three("2026-10-05") + three("2026-11-05")
        content { RecapScreen(compose.activity, compose.activity.appPrefs(), history, false, "", now = at.value, zone = where.value) }
        waitPeriod("October 2026")
        // One hour east it is already December, so November is a full month.
        where.value = ZoneOffset.ofHours(1)
        waitPeriod("2026 so far")
        where.value = ZoneOffset.UTC
        waitPeriod("October 2026")
        at.value = LocalDateTime.parse("2026-12-01T00:30:00").toInstant(ZoneOffset.UTC)
        compose.waitUntilIdling { texts("recap-period") != listOf("October 2026") }
    }

    @Test fun theEmptyPageSaysWhatARecapNeeds() {
        recap(emptyList())
        waitTag("recap-empty")
        compose.onNodeWithText("A recap needs at least 3 saved dictations in a past month or year. From December, this year counts too.").assertExists()
    }

    @Test fun theCardAndThePageAreNamedAfterWhatTheyHold() {
        insights(three("2026-10-05"))
        waitTag("insight-period-recap")
        compose.onNodeWithTag("insight-period-recap").assertTextContains("Month and year recap")
    }

    /** Holds every calculation until the test lets it run. */
    private class Held : kotlinx.coroutines.CoroutineDispatcher() {
        private val queue = java.util.concurrent.LinkedBlockingQueue<Runnable>()
        override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) { queue.add(block) }
        fun run() { while (runNext()) Unit }
        fun runNext(): Boolean = queue.poll()?.also { it.run() } != null
    }

    @Test fun aProgressBarShowsWhileTheChosenPeriodIsStillBeingWorkedOut() {
        val held = Held()
        val history = three("2026-07-05") + three("2026-10-05")
        content { RecapScreen(compose.activity, compose.activity.appPrefs(), history, false, "", now = now, zone = zone, work = held) }
        compose.waitUntilIdling { held.run(); texts("recap-period") == listOf("October 2026") }
        absent("recap-loading")
        compose.onNodeWithTag("recap-previous").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("recap-loading").assertExists()
        assertEquals(listOf("October 2026"), texts("recap-period"))
        compose.waitUntilIdling { held.run(); texts("recap-period") == listOf("July 2026") }
        absent("recap-loading")
    }

    @Test fun ofTwoChoicesMadeWhileNothingHasBeenWorkedOutOnlyTheSecondAppears() {
        val held = Held()
        val history = three("2025-05-05") + three("2026-07-05") + three("2026-10-05")
        content { RecapScreen(compose.activity, compose.activity.appPrefs(), history, false, "", now = now, zone = zone, work = held) }
        compose.waitUntilIdling { held.run(); texts("recap-period") == listOf("October 2026") }
        compose.onNodeWithTag("recap-kind-YEAR").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("recap-previous").performClick()
        compose.waitForIdle()
        // One held step at a time, so a result of the first choice could not slip past unseen.
        val seen = mutableSetOf<String>()
        while (held.runNext()) {
            // The step's result comes back through the main looper, and is on screen only after that and a recomposition.
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            compose.waitForIdle()
            seen += texts("recap-period")
        }
        assertTrue("$seen", seen.isNotEmpty())
        compose.waitUntilIdling { held.run(); texts("recap-period") == listOf("July 2026") }
        assertEquals(setOf("October 2026", "July 2026"), seen + "October 2026" + "July 2026")
        absent("recap-loading")
    }
}

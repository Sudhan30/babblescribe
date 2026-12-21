package dev.sudharsana.babbleflow

import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class InsightHighlightsTest {
    private val utc: ZoneId = ZoneOffset.UTC
    private fun at(text: String, zone: ZoneId = utc) = LocalDateTime.parse(text).atZone(zone).toInstant()
    private fun words(n: Int) = List(n) { "w$it" }.joinToString(" ")
    private fun entry(id: String, time: Instant, count: Int, duration: Long = 0, speech: Long? = null, polish: Long? = null, source: String = "studio") =
        TranscriptEntry(id = id, createdAt = time.toEpochMilli(), text = words(count), original = words(count), durationMs = duration,
            recognitionMs = speech, textProcessingMs = polish, source = source)

    @Test fun timeSaved() {
        data class Case(val words: Long, val wpm: Int, val recording: Long, val wait: Long, val saved: Long)
        listOf(
            Case(72, 36, 30_000, 0, 90_000),
            Case(72, 36, 30_000, 5_000, 85_000),
            Case(72, 36, 120_000, 0, 0),
            Case(72, 36, 110_000, 20_000, 0),
            Case(0, 36, 0, 0, 0),
            Case(72, 0, 0, 0, 0),
            Case(100, 36, 0, 0, 166_667),
            Case(72, 36, -5, -5, 120_000),
        ).forEach { assertEquals(it.toString(), it.saved, InsightHighlights.timeSaved(it.words, it.wpm, it.recording, it.wait)) }
    }

    @Test fun nextMilestone() {
        listOf(
            0L to 1_000L, 999L to 1_000L, 1_000L to 5_000L, 4_999L to 5_000L, 5_000L to 10_000L, 99_999L to 100_000L, 500_000L to 1_000_000L,
            999_999L to 1_000_000L, 1_000_000L to 2_000_000L, 2_500_000L to 3_000_000L,
        ).forEach { (total, next) -> assertEquals("after $total", next, InsightHighlights.nextMilestone(total)) }
    }

    @Test fun onlyTakesWithARecordingTimeCountTowardsTimeSaved() {
        val now = at("2026-12-16T12:00:00")
        val s = Insights.calculate(listOf(
            entry("timed", at("2026-12-15T09:00:00"), 72, duration = 30_000, speech = 4_000, polish = 1_000),
            entry("untimed", at("2026-12-15T10:00:00"), 500, speech = 9_000, polish = 9_000),
            entry("noWaits", at("2026-12-15T11:00:00"), 36, duration = 10_000, speech = -50),
        ), InsightGrain.WEEK, now, utc)
        assertEquals(108L, s.timedWords)
        assertEquals(5_000L, s.timedWaitMs)
        assertEquals(135_000L, s.timeSavedMs(36))
        assertNull("comparison off", s.timeSavedMs(0))
    }

    @Test fun nothingTimedOrNothingSavedGivesNoFigure() {
        val now = at("2026-12-16T12:00:00")
        assertNull(Insights.calculate(emptyList(), InsightGrain.WEEK, now, utc).timeSavedMs(36))
        assertNull(Insights.calculate(listOf(entry("a", at("2026-12-15T09:00:00"), 72)), InsightGrain.WEEK, now, utc).timeSavedMs(36))
    }

    @Test fun theWeekStartsOnMondayInThePhonesZoneAndLifetimeWordsIgnoreThePeriod() {
        val zone = ZoneId.of("Pacific/Auckland")
        val entries = listOf(
            entry("sundayNight", at("2026-12-13T23:59:00", zone), 10, duration = 1_000),
            entry("mondayMorning", at("2026-12-14T00:00:00", zone), 20, duration = 1_000),
            entry("meeting", at("2026-12-14T09:00:00", zone), 900, duration = 1_000, source = "meeting"),
            entry("future", at("2026-12-17T09:00:00", zone), 900, duration = 1_000),
        )
        val now = at("2026-12-16T12:00:00", zone)
        val week = Insights.calculate(entries, InsightGrain.WEEK, now, zone)
        assertEquals(20L, week.timedWords)
        assertEquals("Other people's words and future notes are not the user's", 30L, week.lifetimeWords)
        assertEquals(30L, Insights.calculate(entries, InsightGrain.WEEK, now, zone, offset = 1).lifetimeWords)
        // The same instants read in UTC fall the other side of the week edge.
        assertEquals(0L, Insights.calculate(entries, InsightGrain.WEEK, now, utc).timedWords)
    }

    @Test fun theSharedSummaryStatesTheAssumedTypingSpeed() {
        val c = ApplicationProvider.getApplicationContext<android.content.Context>()
        val s = Insights.calculate(listOf(entry("a", at("2026-12-15T09:00:00"), 72, duration = 30_000)), InsightGrain.WEEK, at("2026-12-16T12:00:00"), utc)
        assertTrue(s.summary(c, 36).contains("Estimated time saved: 1m 30s (typing at 36 words a minute)"))
        assertFalse(s.summary(c, 0).contains("time saved"))
        assertFalse(s.summary(c).contains("time saved"))
    }

    @Test fun aPolishedTakeCountsTheShorterOfWhatWasSaidAndWhatWasKept() {
        val now = at("2026-12-16T12:00:00")
        fun timed(id: String, said: Int, kept: Int, outcome: String) =
            entry(id, at("2026-12-15T09:00:00"), said, duration = 10_000).copy(text = words(kept), cleanupOutcome = outcome)
        val s = Insights.calculate(listOf(
            timed("shorter", 72, 36, "cleaned"), timed("longer", 10, 20, "partial"), timed("edited", 50, 5, ""),
        ), InsightGrain.WEEK, now, utc)
        assertEquals(36L + 10L + 50L, s.timedWords)
        assertEquals("The words figure stays as spoken", 132L, s.words)
    }

    @Test fun durationsDropSecondsFromTenMinutesUp() {
        val c = ApplicationProvider.getApplicationContext<android.content.Context>()
        assertEquals("9m 59s", insightDuration(c, 599_999))
        assertEquals("10m", insightDuration(c, 600_000))
        assertEquals("16m", insightDuration(c, 996_000))
        assertEquals("1h 10m", insightDuration(c, 4_236_000))
    }

    @Test fun theSharedSummaryLeavesOutASavingOfNothing() {
        val c = ApplicationProvider.getApplicationContext<android.content.Context>()
        val s = Insights.calculate(listOf(entry("a", at("2026-12-15T09:00:00"), 6, duration = 60_000)), InsightGrain.WEEK, at("2026-12-16T12:00:00"), utc, c = c)
        assertFalse(s.summary(c, 36).contains("Estimated time saved"))
    }
}

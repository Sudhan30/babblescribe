package dev.sudharsana.babbleflow

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class InsightsTest {
    private val ctx get() = org.robolectric.RuntimeEnvironment.getApplication()
    private val now=Instant.parse("2026-10-21T12:00:00Z")
    private val utc=ZoneId.of("UTC")
    private fun take(id:String,date:String,words:String="one two",duration:Long=60000)=TranscriptEntry(id=id,createdAt=Instant.parse(date).toEpochMilli(),text=words,durationMs=duration,languages=setOf("en"))
    @Test fun `week uses local calendar excludes future notes and counts IDs once`() {
        val one=take("one","2026-10-19T10:00:00Z")
        val stats=Insights.calculate(listOf(one,one,take("future","2026-10-21T13:00:00Z"),take("past","2026-10-18T10:00:00Z")),InsightGrain.WEEK,now,utc)
        assertEquals(2L,stats.words);assertEquals(1,stats.takes);assertEquals(7,stats.chart.size)
        assertEquals(2L,stats.chart.first().words);assertTrue(stats.chart.last().upcoming)
        val local=Insights.calculate(listOf(take("sun-in-utc","2026-10-18T20:00:00Z")),InsightGrain.WEEK,now,ZoneId.of("Asia/Kolkata"))
        assertEquals(1,local.takes)
    }
    @Test fun `weekly comparison stops at the same point in the previous week`() {
        val stats=Insights.calculate(listOf(take("before","2026-10-14T11:00:00Z"),take("after","2026-10-14T13:00:00Z"),take("new","2026-10-20T10:00:00Z")),InsightGrain.WEEK,now,utc)
        assertEquals(2L,stats.words);assertEquals(2L,stats.previousWords)
    }
    @Test fun `pace is duration weighted and missing durations never inflate it`() {
        val a=take("a","2026-10-20T10:00:00Z","one two three four",60000).copy(recognitionMs=0)
        val b=take("b","2026-10-20T11:00:00Z","one two",30000).copy(recognitionMs=2000)
        val missing=take("c","2026-10-20T12:00:00Z","one two three four five six",0)
        val stats=Insights.calculate(listOf(a,b,missing),InsightGrain.WEEK,now,utc)
        assertEquals(12L,stats.words);assertEquals(90000L,stats.recordingMs);assertEquals(2,stats.recordedTakes)
        assertEquals(4.0,stats.wordsPerRecordedMinute!!,.001);assertEquals(1000.0,stats.speechWaitMs!!,.001)
        assertEquals(2,stats.speechTimedTakes);assertNull(stats.textWaitMs)
        val legacy=Insights.calculate(listOf(missing),InsightGrain.ALL,now,utc)
        assertNull(legacy.wordsPerRecordedMinute);assertNull(legacy.speechWaitMs)
    }
    @Test fun `mixed language hints overlap while original words survive rewrites`() {
        val mixed=take("mixed","2026-10-20T10:00:00Z","Hello வணக்கம்").copy(text="A much longer polished message",languages=setOf("en","ta"),requestedLanguage="ta",reportedLanguage="hi",speechMode="remote",source="overlay")
        val latin=take("latin","2026-10-20T11:00:00Z","Bonjour").copy(languages=setOf("latin"))
        val stats=Insights.calculate(listOf(mixed,latin),InsightGrain.WEEK,now,utc)
        assertEquals(3L,stats.words);assertEquals(1,stats.changedTakes)
        assertEquals(setOf("en","ta","latin"),stats.languages.map {it.label}.toSet())
        assertEquals(3,stats.languages.sumOf {it.takes});assertEquals(2,stats.takes)
        assertEquals(1,stats.explicitLanguageReports);assertEquals(1,stats.differentLanguageReports)
        assertEquals(setOf("Remote speech","Not recorded"),stats.modes.map {it.label}.toSet())
    }
    @Test fun `longest and current streaks follow local active dates with yesterday grace`() {
        val notes=listOf("2026-10-17","2026-10-18","2026-10-19","2026-10-20").mapIndexed {i,day->take("n$i",day+"T10:00:00Z")}
        val stats=Insights.calculate(notes,InsightGrain.WEEK,now,utc)
        assertEquals(4,stats.currentStreak);assertEquals(4,stats.longestStreak);assertEquals(2,stats.activeDays)
        assertEquals(0,Insights.calculate(notes,InsightGrain.ALL,now.plusSeconds(86400),utc).currentStreak)
    }
    @Test fun `all grain starts at the first year with history and has no comparison`() {
        val stats=Insights.calculate(listOf(take("old","2020-01-01T10:00:00Z"),take("new","2026-10-20T10:00:00Z")),InsightGrain.ALL,now,utc)
        assertEquals(4L,stats.words);assertEquals(4L,stats.chart.sumOf {it.words});assertEquals(7,stats.chart.size);assertNull(stats.previousWords)
        assertEquals(LocalDate.of(2020,1,1),stats.chart.first().date);assertEquals(LocalDate.of(2026,1,1),stats.chart.last().date)
        assertEquals("All time",stats.label);assertFalse(stats.hasEarlier);assertNull(stats.previousLabel)
    }
    @Test fun `share summary contains no transcript provider model or account text`() {
        val note=take("private","2026-10-20T10:00:00Z","SecretTranscriptMarker").copy(provider="private-owner@example.invalid",model="PrivateModelMarker")
        val summary=Insights.calculate(listOf(note),InsightGrain.WEEK,now,utc).summary(ctx)
        assertFalse(summary.contains("SecretTranscriptMarker"));assertFalse(summary.contains("private-owner"));assertFalse(summary.contains("PrivateModelMarker"))
        assertTrue(summary.contains("1 original word"))
    }
}

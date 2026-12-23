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
class InsightsPeriodsTest {
    private val ctx get() = org.robolectric.RuntimeEnvironment.getApplication()
    private val now=Instant.parse("2026-10-21T12:00:00Z")
    private val utc=ZoneId.of("UTC")
    private fun at(id:String,date:String,words:String="one two")=TranscriptEntry(id=id,createdAt=Instant.parse(date).toEpochMilli(),text=words,languages=setOf("en"))
    private fun calc(entries:List<TranscriptEntry>,grain:InsightGrain,offset:Int=0,filter:InsightFilter=InsightFilter(),at:Instant=now,zone:ZoneId=utc)=
        Insights.calculate(entries,grain,at,zone,offset,filter)

    // Month ---------------------------------------------------------------------------------------------------

    @Test fun `month is the calendar month with daily bars and upcoming days`() {
        val stats=calc(listOf(at("a","2026-10-01T00:30:00Z"),at("b","2026-10-20T00:00:00Z"),at("c","2026-09-30T23:59:00Z")),InsightGrain.MONTH)
        assertEquals(31,stats.chart.size);assertEquals(LocalDate.of(2026,10,1),stats.chart.first().date);assertEquals(LocalDate.of(2026,10,31),stats.chart.last().date)
        assertEquals(1,stats.chart.first().takes);assertTrue(stats.chart[21].upcoming);assertFalse(stats.chart[20].upcoming)
        assertEquals(2,stats.takes);assertEquals("October 2026",stats.label);assertEquals("September 2026",stats.previousLabel);assertNull(stats.nextLabel)
    }
    @Test fun `current month compares only to the same point of the previous month`() {
        val stats=calc(listOf(at("now","2026-10-05T10:00:00Z"),at("in","2026-09-21T11:00:00Z"),at("out","2026-09-21T13:00:00Z"),at("late","2026-09-30T10:00:00Z")),InsightGrain.MONTH)
        assertEquals(2L,stats.words);assertEquals(2L,stats.previousWords)
    }
    @Test fun `past month compares the whole previous month`() {
        val notes=listOf(at("sep","2026-09-10T10:00:00Z"),at("aug1","2026-08-01T10:00:00Z"),at("aug2","2026-08-31T23:00:00Z"),at("jul","2026-07-31T23:00:00Z"))
        val stats=calc(notes,InsightGrain.MONTH,offset=1)
        assertEquals(30,stats.chart.size);assertEquals(2L,stats.words);assertEquals(4L,stats.previousWords)
        assertEquals("September 2026",stats.label);assertEquals("August 2026",stats.previousLabel);assertEquals("October 2026",stats.nextLabel)
        assertTrue(stats.chart.none {it.upcoming})
    }
    @Test fun `month end today compares the whole shorter previous month`() {
        val stats=calc(listOf(at("feb","2026-02-28T20:00:00Z"),at("mar","2026-03-02T10:00:00Z")),InsightGrain.MONTH,at=Instant.parse("2026-03-31T12:00:00Z"))
        assertEquals(2L,stats.previousWords)
    }

    // Year ----------------------------------------------------------------------------------------------------

    @Test fun `year has twelve monthly bars and respects the year boundary`() {
        val notes=listOf(at("dec","2025-12-31T23:30:00Z"),at("jan","2026-01-01T00:30:00Z"),at("oct","2026-10-20T10:00:00Z"))
        val stats=calc(notes,InsightGrain.YEAR)
        assertEquals(12,stats.chart.size);assertEquals(LocalDate.of(2026,1,1),stats.chart.first().date);assertEquals(LocalDate.of(2026,12,1),stats.chart.last().date)
        assertEquals(4L,stats.words);assertEquals(1,stats.chart[0].takes);assertEquals(1,stats.chart[9].takes)
        assertFalse(stats.chart[9].upcoming);assertTrue(stats.chart[10].upcoming);assertEquals("2026",stats.label)
        assertEquals(0L,stats.previousWords)
    }
    @Test fun `current year compares to date and past year compares in full`() {
        val notes=listOf(at("a","2026-03-01T10:00:00Z"),at("in","2025-10-21T11:00:00Z"),at("out","2025-10-21T13:00:00Z"),at("dec","2025-12-01T10:00:00Z"),at("y24","2024-06-01T10:00:00Z"))
        assertEquals(2L,calc(notes,InsightGrain.YEAR).previousWords)
        val past=calc(notes,InsightGrain.YEAR,offset=1)
        assertEquals(6L,past.words);assertEquals(2L,past.previousWords);assertEquals("2024",past.previousLabel);assertEquals("2026",past.nextLabel)
    }

    // All -----------------------------------------------------------------------------------------------------

    @Test fun `all ignores the offset and shows every year`() {
        val notes=listOf(at("a","2023-05-01T10:00:00Z"),at("b","2026-01-01T10:00:00Z"))
        val stats=calc(notes,InsightGrain.ALL,offset=3)
        assertEquals(0,stats.offset);assertEquals(listOf(2023,2024,2025,2026),stats.chart.map {it.date.year});assertEquals(listOf(1,0,0,1),stats.chart.map {it.takes})
    }

    // Week ----------------------------------------------------------------------------------------------------

    @Test fun `past week has no upcoming days and compares the full week before`() {
        val notes=listOf(at("a","2026-10-12T00:00:00Z"),at("b","2026-10-18T23:59:00Z"),at("c","2026-10-05T10:00:00Z"),at("d","2026-10-11T23:00:00Z"),at("e","2026-10-19T00:00:00Z"))
        val stats=calc(notes,InsightGrain.WEEK,offset=1)
        assertEquals(7,stats.chart.size);assertEquals(LocalDate.of(2026,10,12),stats.chart.first().date);assertEquals(4L,stats.words)
        assertTrue(stats.chart.none {it.upcoming});assertEquals(4L,stats.previousWords);assertEquals("Oct 12 to Oct 18, 2026",stats.label)
        assertEquals("Oct 19 to Oct 25, 2026",stats.nextLabel)
    }
    @Test fun `week crossing a month boundary is labelled with both months`() {
        val stats=calc(listOf(at("a","2026-09-29T10:00:00Z"),at("b","2026-10-01T10:00:00Z")),InsightGrain.WEEK,at=Instant.parse("2026-10-01T12:00:00Z"))
        assertEquals(LocalDate.of(2026,9,28),stats.start);assertEquals(4L,stats.words);assertEquals("Sep 28 to Oct 4, 2026",stats.label)
    }
    @Test fun `week crossing a year boundary keeps both ends`() {
        val stats=calc(listOf(at("a","2026-12-31T10:00:00Z"),at("b","2027-01-01T10:00:00Z")),InsightGrain.WEEK,at=Instant.parse("2027-01-01T12:00:00Z"))
        assertEquals(LocalDate.of(2026,12,28),stats.start);assertEquals(LocalDate.of(2027,1,3),stats.end);assertEquals(4L,stats.words)
        assertEquals("Dec 28, 2026 to Jan 3, 2027",stats.label)
    }
    @Test fun `week stays correct across the autumn clock change`() {
        val ny=ZoneId.of("America/New_York");val monday=Instant.parse("2026-11-02T12:00:00Z")
        val notes=listOf(at("sat","2026-11-01T04:30:00Z"),at("sunLate","2026-11-02T04:30:00Z"),at("mon","2026-11-02T05:30:00Z"),at("early","2026-10-26T10:00:00Z"),at("after","2026-10-26T14:00:00Z"))
        val past=calc(notes,InsightGrain.WEEK,offset=1,at=monday,zone=ny)
        assertEquals(7,past.chart.size);assertEquals(LocalDate.of(2026,10,26),past.start);assertEquals(LocalDate.of(2026,11,1),past.end)
        assertEquals(0,past.chart[5].takes);assertEquals(2,past.chart[6].takes)
        val current=calc(notes,InsightGrain.WEEK,at=monday,zone=ny)
        assertEquals(1,current.takes);assertEquals(LocalDate.of(2026,11,2),current.start)
        // Same wall clock a week earlier is 07:00 on Oct 26: the 06:00 note counts, the 10:00 note does not.
        assertEquals(2L,current.previousWords)
    }

    // Empty history and the stepper ----------------------------------------------------------------------------

    @Test fun `empty history gives empty periods for every grain`() {
        InsightGrain.entries.forEach {grain->
            val stats=calc(emptyList(),grain)
            assertEquals(0,stats.takes);assertEquals(0,stats.historyTakes);assertEquals(0,stats.currentStreak);assertFalse(stats.hasEarlier);assertNull(stats.bestDay)
            assertTrue(stats.chart.isNotEmpty())
        }
        assertEquals(listOf(7,31,12,1),listOf(InsightGrain.WEEK,InsightGrain.MONTH,InsightGrain.YEAR,InsightGrain.ALL).map {calc(emptyList(),it).chart.size})
        assertFalse(calc(emptyList(),InsightGrain.MONTH).options.hasPinned)
    }
    @Test fun `stepper can go back only while earlier history exists and never forward past now`() {
        val notes=listOf(at("a","2026-08-15T10:00:00Z"),at("b","2026-10-20T10:00:00Z"))
        assertTrue(calc(notes,InsightGrain.MONTH,0).hasEarlier);assertTrue(calc(notes,InsightGrain.MONTH,1).hasEarlier)
        assertFalse(calc(notes,InsightGrain.MONTH,2).hasEarlier)
        assertNull(calc(notes,InsightGrain.MONTH,0).nextLabel);assertNotNull(calc(notes,InsightGrain.MONTH,1).nextLabel)
        assertEquals(0,calc(notes,InsightGrain.MONTH,-4).offset)
        assertFalse(calc(notes,InsightGrain.YEAR,0).hasEarlier)
        assertTrue(calc(notes,InsightGrain.WEEK,0).hasEarlier)
    }
    @Test fun `stored grain names map safely`() {
        assertEquals(InsightGrain.MONTH,InsightGrain.parse("MONTH"));assertEquals(InsightGrain.ALL,InsightGrain.parse("ALL"))
        assertEquals(InsightGrain.WEEK,InsightGrain.parse("THIRTY_DAYS"));assertEquals(InsightGrain.WEEK,InsightGrain.parse(null))
    }

    // Filters -------------------------------------------------------------------------------------------------

    private val mix=listOf(
        at("a","2026-10-20T10:00:00Z").copy(source="overlay",languages=setOf("en"),provider="P1",model="m1",speechMode="phone",cleanupOutcome="cleaned",pinned=true),
        at("b","2026-10-19T10:00:00Z").copy(source="keyboard",languages=setOf("ta"),provider="P2",model="m2",speechMode="remote",cleanupOutcome="none"),
        at("c","2026-10-18T10:00:00Z","one two three").copy(source="studio",languages=setOf("en","ta"),provider="P1",model="m1",speechMode="phone",cleanupOutcome="raw_fallback"),
        at("d","2026-10-17T10:00:00Z").copy(source="studio",languages=setOf("en"),provider="",model="",cleanupOutcome="partial"),
    )
    private fun takes(filter:InsightFilter)=calc(mix,InsightGrain.MONTH,filter=filter).takes

    @Test fun `each filter dimension narrows the page`() {
        assertEquals(1,takes(InsightFilter(source="overlay")));assertEquals(2,takes(InsightFilter(source="studio")))
        assertEquals(2,takes(InsightFilter(language="ta")));assertEquals(3,takes(InsightFilter(language="en")))
        assertEquals(2,takes(InsightFilter(setup=InsightSetupKey("P1","m1"))));assertEquals(1,takes(InsightFilter(setup=InsightSetupKey("Unspecified connection","Unspecified model"))))
        assertEquals(2,takes(InsightFilter(mode="phone")));assertEquals(1,takes(InsightFilter(mode="remote")))
        assertEquals(2,takes(InsightFilter(cleanup=InsightCleanup.CLEANED)));assertEquals(2,takes(InsightFilter(cleanup=InsightCleanup.NOT_CLEANED)))
        assertEquals(1,takes(InsightFilter(pinnedOnly=true)))
    }
    @Test fun `filters combine and can leave nothing`() {
        assertEquals(1,takes(InsightFilter(language="en",source="studio",setup=InsightSetupKey("P1","m1"))))
        val none=calc(mix,InsightGrain.MONTH,filter=InsightFilter(source="keyboard",pinnedOnly=true))
        assertEquals(0,none.takes);assertEquals(0L,none.words);assertEquals(4,none.historyTakes);assertEquals(0,none.currentStreak);assertEquals(2,none.filter.count)
        assertTrue(none.chart.all {it.takes==0})
    }
    @Test fun `filters hold across grain and period changes and cover streaks`() {
        val filter=InsightFilter(language="ta")
        assertEquals(1,calc(mix,InsightGrain.WEEK,filter=filter).takes);assertEquals(2,calc(mix,InsightGrain.YEAR,filter=filter).takes)
        assertEquals(2,calc(mix,InsightGrain.ALL,filter=filter).takes);assertEquals(0,calc(mix,InsightGrain.MONTH,1,filter).takes)
        // Notes b and c sit on the 19th and 18th, so a Tamil only streak ends before today and counts two days at most.
        assertEquals(0,calc(mix,InsightGrain.WEEK,filter=filter).currentStreak);assertEquals(2,calc(mix,InsightGrain.WEEK,filter=filter).longestStreak)
        assertEquals(1,calc(mix,InsightGrain.WEEK,filter=InsightFilter(source="overlay")).currentStreak)
    }
    @Test fun `options list only values that exist`() {
        val o=calc(mix,InsightGrain.WEEK).options
        assertEquals(listOf("overlay","keyboard","studio"),o.sources);assertEquals(listOf("en","ta"),o.languages.sorted())
        assertEquals(listOf("phone","remote"),o.modes);assertEquals(InsightCleanup.entries,o.cleanups);assertTrue(o.hasPinned)
        assertEquals(3,o.setups.size)
        val bare=calc(listOf(at("x","2026-10-20T10:00:00Z")),InsightGrain.WEEK).options
        assertEquals(emptyList<String>(),bare.modes);assertEquals(listOf(InsightCleanup.NOT_CLEANED),bare.cleanups);assertFalse(bare.hasPinned)
    }
    @Test fun `summary names the period and says when it is filtered`() {
        val plain=calc(mix,InsightGrain.MONTH).summary(ctx)
        assertTrue(plain.contains("October 2026"));assertFalse(plain.contains("Filtered"));assertTrue(plain.contains("Current streak across all history"))
        val filtered=calc(mix,InsightGrain.MONTH,filter=InsightFilter(setup=InsightSetupKey("P1","m1"))).summary(ctx)
        assertTrue(filtered.contains("Current streak across filtered history"));assertFalse(filtered.contains("across all history"));assertTrue(filtered.contains("(filtered)"));assertTrue(filtered.contains("Filtered view: 1 filter applied"));assertFalse(filtered.contains("P1"))
    }
}

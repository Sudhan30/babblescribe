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
class InsightRhythmTest {
    private val ctx get() = org.robolectric.RuntimeEnvironment.getApplication()
    private val now=Instant.parse("2026-10-23T20:00:00Z")
    private val utc=ZoneId.of("UTC")
    private fun at(id:String,date:String,words:String="one two",text:String=words,outcome:String="none")=
        TranscriptEntry(id=id,createdAt=Instant.parse(date).toEpochMilli(),text=text,original=words,languages=setOf("en"),cleanupOutcome=outcome)

    @Test fun `heatmap puts words in weekday and four hour cells in the local zone`() {
        // 2026-10-20 is a Tuesday. 09:30 UTC is 09:30 in UTC but 15:00 in Kolkata.
        val notes=listOf(at("a","2026-10-20T09:30:00Z","one two three"),at("b","2026-10-20T11:59:00Z","four five"),at("c","2026-10-22T00:10:00Z"))
        val h=Insights.calculate(notes,InsightGrain.MONTH,now,utc).heatmap
        assertEquals(5L,h.cells[1][2]);assertEquals(2L,h.cells[3][0]);assertEquals(7L,h.total)
        assertEquals("You speak most on Tuesday mornings, 8 to 12.",h.sentence(ctx))
        val ist=Insights.calculate(notes,InsightGrain.MONTH,now,ZoneId.of("Asia/Kolkata")).heatmap
        assertEquals(3L,ist.cells[1][3]);assertEquals(2L,ist.cells[1][4])
    }
    @Test fun `empty heatmap says so and has no busiest slot`() {
        val h=InsightHeatmap.empty()
        assertNull(h.busiest);assertEquals("No saved notes in this period yet.",h.sentence(ctx));assertTrue(h.ranked().isEmpty())
    }
    @Test fun `heat bands rank within the owners own distribution`() {
        val values=listOf(1L,2L,3L,4L,5L,6L,7L,8L)
        assertEquals(0,heatBand(0,values));assertEquals(1,heatBand(1,values));assertEquals(2,heatBand(3,values));assertEquals(4,heatBand(8,values))
        // The same shape at a thousand times the volume gets the same bands.
        assertEquals(heatBand(3,values),heatBand(3000,values.map {it*1000}))
        assertEquals(1,heatBand(5,listOf(5L)))
    }
    @Test fun `days and streak days cover the period`() {
        val notes=listOf("2026-10-21","2026-10-22","2026-10-23").mapIndexed {i,d->at("s$i","${d}T10:00:00Z")}+at("old","2026-10-02T10:00:00Z")
        val s=Insights.calculate(notes,InsightGrain.MONTH,now,utc)
        assertEquals(31,s.days.size);assertEquals(setOf(LocalDate.of(2026,10,21),LocalDate.of(2026,10,22),LocalDate.of(2026,10,23)),s.streakDays)
        assertTrue(Insights.calculate(notes,InsightGrain.ALL,now,utc).days.isEmpty())
        assertEquals(365,Insights.calculate(notes,InsightGrain.YEAR,now,utc).days.size)
    }
    @Test fun `cleanup counts split outcomes and floor removed words per note`() {
        val notes=listOf(
            at("clean","2026-10-20T10:00:00Z","um one two three four five",text="one two three",outcome="cleaned"),
            at("grew","2026-10-20T11:00:00Z","one two",text="one two three four five",outcome="cleaned"),
            at("partial","2026-10-20T12:00:00Z","a b c d",text="a b",outcome="partial"),
            at("raw","2026-10-20T13:00:00Z","kept as is",outcome="raw_fallback"),
            at("hand","2026-10-20T14:00:00Z","original text here",text="my own edit",outcome="none"),
            at("plain","2026-10-20T15:00:00Z","nothing changed"),
            at("empty","2026-10-20T16:00:00Z","um uh",text="",outcome="empty"),
        )
        val c=Insights.calculate(notes,InsightGrain.WEEK,now,utc).cleanup
        assertEquals(2,c.cleaned);assertEquals(1,c.partial);assertEquals(1,c.keptRaw);assertEquals(3,c.notRun)
        assertEquals(5L,c.wordsRemoved);assertEquals(1,c.editedByHand);assertEquals(3,c.changedAfterCleanup);assertEquals(3,c.ran)
    }
}

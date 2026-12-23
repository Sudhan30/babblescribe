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
class InsightsPaceTest {
    private val ctx get() = org.robolectric.RuntimeEnvironment.getApplication()
    // Wednesday 21 Oct 2026.
    private val now=Instant.parse("2026-10-21T12:00:00Z")
    private val utc=ZoneId.of("UTC")
    private fun words(n:Int,w:String="word")=(1..n).joinToString(" ") {"$w$it"}
    private fun at(id:String,date:String,text:String="one two",ms:Long=0,source:String="studio")=
        TranscriptEntry(id=id,createdAt=Instant.parse(date).toEpochMilli(),text=text,durationMs=ms,source=source,languages=setOf("en"))
    private fun calc(entries:List<TranscriptEntry>,grain:InsightGrain,offset:Int=0,filter:InsightFilter=InsightFilter(),at:Instant=now)=
        Insights.calculate(entries,grain,at,utc,offset,filter)

    // Pace ----------------------------------------------------------------------------------------------------

    @Test fun `week grain shows the eight weeks ending at the period and weights by duration`() {
        val notes=listOf(
            at("a","2026-10-20T10:00:00Z",words(120),ms=60000),at("b","2026-10-20T11:00:00Z",words(30),ms=60000),
            at("c","2026-10-13T10:00:00Z",words(60),ms=60000),at("d","2026-08-31T10:00:00Z",words(10),ms=60000),at("e","2026-08-24T10:00:00Z",words(99),ms=60000),
        )
        val pace=calc(notes,InsightGrain.WEEK).pace
        assertEquals(8,pace.points.size);assertFalse(pace.monthly)
        assertEquals(LocalDate.of(2026,8,31),pace.points.first().date);assertEquals(LocalDate.of(2026,10,19),pace.points.last().date)
        assertEquals(75.0,pace.points.last().pace!!,.001);assertEquals(60.0,pace.points[6].pace!!,.001);assertEquals(10.0,pace.points[0].pace!!,.001)
        assertNull(pace.points[3].pace)
        // The note from 24 Aug is a ninth week back and stays out.
        assertEquals(3,pace.points.count {it.pace!=null})
        assertEquals(75.0,pace.median!!,.001)
    }
    @Test fun `past week moves the window and median covers only the period`() {
        val notes=listOf(at("a","2026-10-13T10:00:00Z",words(60),ms=60000),at("b","2026-10-14T10:00:00Z",words(120),ms=60000),at("c","2026-10-20T10:00:00Z",words(30),ms=60000))
        val pace=calc(notes,InsightGrain.WEEK,offset=1).pace
        assertEquals(LocalDate.of(2026,10,12),pace.points.last().date);assertEquals(90.0,pace.median!!,.001);assertEquals(2,pace.timedTakes)
    }
    @Test fun `month and year show weeks and all shows months`() {
        val notes=listOf(at("a","2026-10-05T10:00:00Z",words(60),ms=60000),at("b","2026-09-10T10:00:00Z",words(30),ms=60000),at("c","2025-03-10T10:00:00Z",words(90),ms=60000))
        val month=calc(notes,InsightGrain.MONTH).pace
        assertEquals(LocalDate.of(2026,9,28),month.points.first().date);assertEquals(LocalDate.of(2026,10,19),month.points.last().date);assertEquals(4,month.points.size)
        assertEquals(60.0,month.points[1].pace!!,.001)
        val year=calc(notes,InsightGrain.YEAR).pace
        assertFalse(year.monthly);assertEquals(2,year.points.count {it.pace!=null});assertEquals(LocalDate.of(2025,12,29),year.points.first().date)
        val all=calc(notes,InsightGrain.ALL).pace
        assertTrue(all.monthly);assertEquals(LocalDate.of(2025,3,1),all.points.first().date);assertEquals(LocalDate.of(2026,10,1),all.points.last().date);assertEquals(20,all.points.size)
    }
    @Test fun `untimed notes never inflate pace and an empty period has no points to draw`() {
        val notes=listOf(at("a","2026-10-20T10:00:00Z",words(100),ms=0))
        val pace=calc(notes,InsightGrain.WEEK).pace
        assertTrue(pace.points.all {it.pace==null});assertNull(pace.median);assertEquals(0,pace.timedTakes)
        assertTrue(calc(emptyList(),InsightGrain.ALL).pace.points.isEmpty())
        assertTrue(calc(emptyList(),InsightGrain.MONTH).pace.points.all {it.pace==null})
    }
    @Test fun `source split appears only when two sources have timed notes and follows filters`() {
        val notes=listOf(at("a","2026-10-20T10:00:00Z",words(120),ms=60000,source="keyboard"),at("b","2026-10-20T11:00:00Z",words(60),ms=60000,source="studio"),at("c","2026-10-20T12:00:00Z",words(60),ms=0,source="overlay"))
        val pace=calc(notes,InsightGrain.WEEK).pace
        assertEquals(listOf("Inside BabbleScribe" to 60.0,"Voice keyboard" to 120.0),pace.bySource.map {it.label to it.pace}.sortedBy {it.second})
        assertTrue(calc(notes,InsightGrain.WEEK,filter=InsightFilter(source="keyboard")).pace.bySource.isEmpty())
        assertTrue(calc(notes.take(1),InsightGrain.WEEK).pace.bySource.isEmpty())
    }

    // Length --------------------------------------------------------------------------------------------------

    @Test fun `length finds the longest note median and five buckets`() {
        val sizes=listOf(5,9,10,49,50,199,200,999,1000,1500)
        val notes=sizes.mapIndexed {i,n->at("n$i","2026-10-20T1${i%10}:00:00Z",words(n),ms=n*1000L)}
        val l=calc(notes,InsightGrain.WEEK).length
        assertEquals(listOf(2,2,2,2,2),l.buckets);assertEquals(1500,l.longest!!.words);assertEquals("n9",l.longest!!.id);assertEquals(124.5,l.median!!,.001)
        assertEquals(5,InsightLength.labels(ctx).size)
    }
    @Test fun `length of an empty period is empty`() {
        val l=calc(emptyList(),InsightGrain.WEEK).length
        assertNull(l.longest);assertNull(l.median);assertEquals(List(5) {0},l.buckets)
    }

    // Vocabulary ----------------------------------------------------------------------------------------------

    @Test fun `vocabulary needs three hundred words per language and never mixes them`() {
        val few=InsightWordCounter.build(listOf(words(299)),null)
        assertFalse(few.english.vocabularyReady);assertNull(few.english.mattr)
        val enough=InsightWordCounter.build(listOf(words(300),"வீடு ".repeat(10)),null)
        assertTrue(enough.english.vocabularyReady);assertFalse(enough.tamil.vocabularyReady);assertEquals(300,enough.english.unique)
        assertEquals(1.0,enough.english.mattr!!,1e-9)
    }
    @Test fun `type token ratio falls as words repeat`() {
        val same=InsightWordCounter.build(listOf("echo ".repeat(300)),null).english
        assertEquals(.01,same.mattr!!,1e-9);assertEquals(1,same.unique)
        val half=InsightWordCounter.build(listOf((1..150).joinToString(" ") {"w$it w$it"}),null).english
        assertTrue(half.mattr!! in .45..1.0)
    }

    // Recap ---------------------------------------------------------------------------------------------------

    private fun recap(notes:List<TranscriptEntry>,at:Instant=now,hidden:Set<String> = emptySet())=InsightRecap.calculate(notes,at,utc,hidden)

    @Test fun `recap describes last week with change busiest day top words and longest note`() {
        val notes=listOf(
            at("a","2026-10-13T10:00:00Z","banana banana banana apple apple pear pear x"),at("b","2026-10-14T10:00:00Z",words(30)),at("old","2026-10-07T10:00:00Z",words(10)),
            at("now","2026-10-20T10:00:00Z",words(500)),
        )
        val r=recap(notes)!!
        assertEquals(LocalDate.of(2026,10,12),r.weekStart);assertEquals(38L,r.words);assertEquals(2,r.takes);assertEquals(10L,r.previousWords);assertEquals(28L,r.change)
        assertEquals(LocalDate.of(2026,10,14),r.busiest!!.date);assertEquals(listOf("banana","apple","pear"),r.topWords);assertEquals("b",r.longest!!.id)
        assertEquals("2026-W43",r.weekKey);assertEquals("38 words last week, up 28 from the week before.",recapSentence(ctx,r))
    }
    @Test fun `recap is absent when last week was empty and respects hidden words`() {
        assertNull(recap(listOf(at("now","2026-10-20T10:00:00Z"))))
        assertNull(recap(emptyList()))
        val notes=listOf(at("a","2026-10-13T10:00:00Z","banana banana apple apple"))
        assertEquals(listOf("apple"),recap(notes,hidden=setOf("banana"))!!.topWords)
    }
    @Test fun `recap week key follows iso weeks across the new year`() {
        assertEquals("2026-W53",InsightRecap.weekKey(LocalDate.of(2027,1,1)));assertEquals("2027-W01",InsightRecap.weekKey(LocalDate.of(2027,1,4)))
        val r=recap(listOf(at("a","2026-12-30T10:00:00Z")),at=Instant.parse("2027-01-04T09:00:00Z"))!!
        assertEquals("2027-W01",r.weekKey);assertEquals(LocalDate.of(2026,12,28),r.weekStart)
    }
    @Test fun `recap share carries counts only unless top words are switched on`() {
        val r=recap(listOf(at("a","2026-10-13T10:00:00Z","banana banana banana apple apple")))!!
        val plain=r.share(ctx,false)
        assertFalse(plain.contains("banana"));assertFalse(plain.contains("Top words"));assertTrue(plain.contains("5 words"));assertTrue(plain.contains("Longest note: 5 words"))
        assertTrue(r.share(ctx,true).contains("Top words: banana, apple"))
    }
    @Test fun `recap share says one word and writes large numbers as the card does`() {
        val one=recap(listOf(at("a","2026-10-13T10:00:00Z","hello")))!!.share(ctx,false)
        for(line in listOf("Up 1 word from the week before","Longest note: 1 word",", 1 word\n"))assertTrue(one,one.contains(line))
        val large=recap(listOf(at("a","2026-10-13T10:00:00Z",words(1234))))!!.share(ctx,false)
        for(line in listOf("1,234 words · ","Up 1,234 words from","Tuesday, 1,234 words","Longest note: 1,234 words"))assertTrue(large,large.contains(line))
        val down=recap(listOf(at("a","2026-10-13T10:00:00Z","hello"),at("b","2026-10-06T10:00:00Z","one two")))!!.share(ctx,false)
        assertTrue(down,down.contains("Down 1 word from"))
    }
    @Test fun `open note request is handed over once`() {
        OpenNote.request("abc");assertEquals("abc",OpenNote.take());assertNull(OpenNote.take())
    }
}

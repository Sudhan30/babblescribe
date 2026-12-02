package dev.sudharsana.babbleflow

import org.junit.Assert.*
import org.junit.Test
import java.time.ZoneId

class ThemeMergeTest {
    private var seq=0
    private fun note(area:String,topic:String,words:Int=100,tone:String?="calm",at:Long=-1):LabelledNote = note(listOf(area to topic),words,tone,at)
    private fun note(themes:List<Pair<String,String>>,words:Int=100,tone:String?="calm",at:Long=-1):LabelledNote {
        val n=++seq;val id="n$n"
        return LabelledNote(id,if(at<0)1_000L*n else at,words,NoteLabel(id,NoteLabels.hash(id),themes=themes.map {LabelTheme(it.first,it.second)},tone=tone))
    }
    private fun many(n:Int,area:String,topic:String,words:Int=100)=(1..n).map {note(area,topic,words)}

    @Test fun `normalisation lowercases drops determiners and singularises`() {
        assertEquals(listOf("school","fees"),ThemeMerge.normalise("The School Fees"))
        assertEquals(listOf("budget".let {"money"}),ThemeMerge.normalise("my budgets"))
        assertEquals(ThemeMerge.normalise("hobbies"),ThemeMerge.normalise("hobby"))
        assertEquals(listOf("class"),listOf(ThemeMerge.singular("class")))
        assertEquals("status",ThemeMerge.singular("status"));assertEquals("analysis",ThemeMerge.singular("analysis"));assertEquals("news",ThemeMerge.singular("news"))
        assertEquals("bus",ThemeMerge.singular("bus"));assertEquals("city",ThemeMerge.singular("cities"));assertEquals("note",ThemeMerge.singular("notes"))
        assertEquals(listOf("பள்ளி","கட்டணங்கள்"),ThemeMerge.normalise("பள்ளி கட்டணங்கள்"))   // Tamil is untouched
        assertEquals(listOf("the"),ThemeMerge.normalise("the"))                                 // a lone determiner stays
    }
    @Test fun `synonym table joins job with work and app with application`() {
        assertEquals(ThemeMerge.normalise("job search"),ThemeMerge.normalise("work searches"))
        assertEquals(ThemeMerge.normalise("meeting"),ThemeMerge.normalise("meetings"))
        assertEquals(ThemeMerge.normalise("BabbleScribe app"),ThemeMerge.normalise("babblescribe application"))
        val r=ThemeMerge.merge(many(2,"work","job search")+many(2,"work","work searches"))
        assertEquals(1,r.rows.size);assertEquals(4,r.rows.single().noteIds.size)
    }
    @Test fun `jaccard half merges within an area only`() {
        val r=ThemeMerge.merge(many(2,"money","school fees")+many(2,"money","fees")+many(2,"family","school fees"))
        val money=r.rows.filter {it.area=="money"};assertEquals(1,money.size);assertEquals(4,money.single().noteIds.size)
        assertEquals(1,r.rows.count {it.area=="family"})
        val apart=ThemeMerge.merge(many(2,"money","school fees")+many(2,"money","rent house payment"))
        assertEquals(2,apart.rows.size)       // 0 overlap stays apart
    }
    @Test fun `display name is the most frequent original casing`() {
        val r=ThemeMerge.merge(listOf(note("projects","BabbleScribe app"),note("projects","BabbleScribe app"),note("projects","babblescribe application")))
        assertEquals("BabbleScribe app",r.rows.single().name)
    }
    @Test fun `equal split across themes and shares add to one hundred percent`() {
        val two=note(listOf("work" to "sprint planning","money" to "school fees"),words=100)
        val r=ThemeMerge.merge(listOf(two,two.copy(id="x2"),note("work","sprint planning",300),note("money","school fees",100)))
        assertEquals(600,r.analysedWords)
        assertEquals(1.0,r.rows.sumOf {it.share},1e-9);assertEquals(100,r.rows.sumOf {it.percent})
        val work=r.rows.first {it.area=="work"};assertEquals((50.0+50.0+300.0)/600,work.share,1e-9)
    }
    @Test fun `rounded percents always sum to one hundred`() {
        (1..40).forEach {salt->
            val notes=(1..9).map {i->note(LabelSets.AREAS[(i+salt)%9],"topic${(i+salt)%9}",7+i*salt)}+many(2,"work","alpha beta")
            val r=ThemeMerge.merge(notes);assertEquals("salt $salt",100,r.rows.sumOf {it.percent})
        }
        assertEquals(listOf(34,33,33),ThemeMerge.largestRemainder(listOf(1.0,1.0,1.0),3.0))
        assertEquals(listOf(0),ThemeMerge.largestRemainder(listOf(0.0),0.0))
    }
    @Test fun `topics with one note roll up into their area row`() {
        val r=ThemeMerge.merge(many(3,"work","sprint planning")+listOf(note("family","birthday party"),note("family","school trip")))
        val names=r.rows.map {it.name}
        assertTrue(names.contains("Sprint planning"));assertTrue(names.contains("Family, other topics"))
        val roll=r.rows.first {it.rollup};assertEquals(2,roll.noteIds.size);assertEquals(100,r.rows.sumOf {it.percent})
    }
    @Test fun `never pads below five and caps at eight`() {
        val three=ThemeMerge.merge(many(2,"work","a1 plan")+many(2,"money","tax return")+many(2,"home","kitchen sink"))
        assertEquals(3,three.rows.size)
        assertEquals(0,ThemeMerge.merge(emptyList()).rows.size)
        val topics=listOf("sprint planning","school fees","kitchen repair","flight booking","doctor visit","garden plan","book club","gym routine","tax return","car service")
        val notes=topics.flatMapIndexed {i,t->many(2,LabelSets.AREAS[i],t,100+i)}
        val ten=ThemeMerge.merge(notes)
        assertTrue(ten.rows.size<=8);assertEquals(100,ten.rows.sumOf {it.percent});assertEquals(1.0,ten.rows.sumOf {it.share},1e-9)
        // Rows beyond the cut fold into area rows, so nothing is lost: every analysed note id is reachable.
        assertEquals(notes.map {it.id}.toSet(),ten.rows.flatMap {it.noteIds}.toSet())
    }
    @Test fun `all single note topics fold into at most eight area rows`() {
        val notes=LabelSets.AREAS.mapIndexed {i,a->note(a,"topic$a",50+i)}
        val r=ThemeMerge.merge(notes)
        assertEquals(8,r.rows.size);assertEquals(1,r.rows.count {it.area=="other"});assertEquals(100,r.rows.sumOf {it.percent})
        assertEquals(notes.map {it.id}.toSet(),r.rows.flatMap {it.noteIds}.toSet())
    }
    @Test fun `notes without themes or with a failed label are left out of the shares`() {
        val none=note(emptyList(),words=500)
        val failed=LabelledNote("f",1,500,NoteLabel("f","0".repeat(64),ok=false))
        val r=ThemeMerge.merge(many(2,"work","sprint planning")+none+failed)
        assertEquals(200,r.analysedWords);assertEquals(1,r.noThemeNotes);assertEquals(2,r.analysedNotes)
    }
    @Test fun `row keeps its notes newest first`() {
        val a=note("work","standup",at=10);val b=note("work","standup",at=30);val c=note("work","standup",at=20)
        assertEquals(listOf(b.id,c.id,a.id),ThemeMerge.merge(listOf(a,b,c)).rows.single().noteIds)
    }
    @Test fun `trend arrows need ten labelled notes in both periods`() {
        val now=many(10,"work","sprint planning")
        val before=many(10,"work","sprint planning")
        assertNotNull(ThemeMerge.merge(now,before).rows.single().trend)
        assertNull(ThemeMerge.merge(now,before.drop(1)).rows.single().trend)
        assertNull(ThemeMerge.merge(now.drop(1),before).rows.single().trend)
        assertNull(ThemeMerge.merge(now).rows.single().trend)
    }
    @Test fun `trend threshold is two points of share`() {
        val before=many(5,"work","sprint planning")+many(5,"money","school fees")
        val up=many(7,"work","sprint planning")+many(3,"money","school fees")
        val r=ThemeMerge.merge(up,before)
        assertEquals(ThemeTrend.UP,r.rows.first {it.area=="work"}.trend);assertEquals(ThemeTrend.DOWN,r.rows.first {it.area=="money"}.trend)
        val same=ThemeMerge.merge(many(5,"work","sprint planning")+many(5,"money","school fees"),before)
        assertTrue(same.rows.all {it.trend==ThemeTrend.STEADY})
        val close=ThemeMerge.merge(many(51,"work","sprint planning")+many(49,"money","school fees"),many(50,"work","sprint planning")+many(50,"money","school fees"))
        assertTrue(close.rows.all {it.trend==ThemeTrend.STEADY})
    }
    @Test fun `merge of two thousand rows is fast`() {
        val topics=(0 until 120).map {"topic ${it%40} item${it%7}"}
        val notes=(0 until 2000).map {i->note(LabelSets.AREAS[i%16],topics[i%topics.size],50+i%80)}
        val start=System.nanoTime();ThemeMerge.merge(notes.take(1000),notes.drop(1000));val ms=(System.nanoTime()-start)/1_000_000
        assertTrue("took $ms ms",ms<1500)      // generous: the 100 ms budget is measured on a phone, this guards against quadratic blowups
    }

    @Test fun `tone finding names the main tone and a clear rise`() {
        val zone=ZoneId.of("UTC");val week=7*86_400_000L;val start=1_760_313_600_000L      // a Monday
        fun at(w:Int,i:Int,tone:String)=note("work","x",tone=tone,at=start+w*week+i*1000L)
        val calmWeeks=(0..2).flatMap {w->(1..6).map {at(w,it,"calm")}}
        val rise=(1..4).map {at(3,it,"urgent")}+(5..6).map {at(3,it,"calm")}
        val s=ToneSummary.build(calmWeeks+rise,zone)
        assertEquals(4,s.weeks.size);assertEquals("Mostly calm wording; urgent rose in week 45",s.finding)
        assertEquals(mapOf("calm" to 20,"urgent" to 4),s.totals)
        assertEquals("Mostly calm wording",ToneSummary.build(calmWeeks,zone).finding)
        assertEquals("No tone was read yet",ToneSummary.build(emptyList(),zone).finding)
        val tiny=ToneSummary.build(calmWeeks+listOf(at(3,1,"urgent")),zone);assertEquals("Mostly calm wording",tiny.finding)
    }
    @Test fun `unread tones are counted apart`() {
        val s=ToneSummary.build(listOf(note("work","x",tone=null),note("work","x",tone="calm")),ZoneId.of("UTC"))
        assertEquals(1,s.unread);assertEquals(mapOf("calm" to 1),s.totals)
    }
}

package dev.sudharsana.babbleflow

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant
import java.time.ZoneId

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class InsightWordsTest {
    private val now=Instant.parse("2026-10-21T12:00:00Z")
    private val utc=ZoneId.of("UTC")
    private fun at(id:String,date:String,words:String,text:String=words)=TranscriptEntry(id=id,createdAt=Instant.parse(date).toEpochMilli(),text=text,original=words,languages=setOf("en"))

    @Test fun `ranks words by count then alphabet and skips stopwords and singles`() {
        val lists=InsightWordCounter.build(listOf("The garden garden garden and the kitchen kitchen. Zebra once","I love the garden"),null)
        assertEquals(listOf("garden" to 4,"kitchen" to 2),lists.english.words.map {it.text to it.count})
    }
    @Test fun `top list holds at most fifteen words`() {
        val text=(1..30).joinToString(" ") {"word$it word$it"}
        assertEquals(15,InsightWordCounter.build(listOf(text),null).english.words.size)
    }
    @Test fun `phrases need three sightings and never start or end on a stopword or cross a sentence`() {
        val a="project plan review today. project plan review again"
        val lists=InsightWordCounter.build(listOf(a,"we did the project plan review","the project plan"),null)
        val phrases=lists.english.phrases.associate {it.text to it.count}
        assertEquals(4,phrases["project plan"]);assertEquals(3,phrases["plan review"]);assertEquals(3,phrases["project plan review"])
        assertNull(phrases["review today"]);assertNull(phrases["review project"]);assertTrue(phrases.keys.none {it.startsWith("the ") || it.endsWith(" the")})
    }
    @Test fun `tamil words are ranked apart as exact forms and tamil stopwords are skipped`() {
        val lists=InsightWordCounter.build(listOf("நான் வீடு வீடு வீட்டில் hello hello","அது வீடு"),null)
        assertEquals(listOf("வீடு" to 3),lists.tamil.words.map {it.text to it.count})
        assertEquals(listOf("hello" to 2),lists.english.words.map {it.text to it.count})
        assertTrue(lists.tamil.tokens>0)
    }
    @Test fun `words in any non Latin script are counted in the second list and Latin stays in the first`() {
        val lists=InsightWordCounter.build(listOf("घर घर मकान привет привет 日本 hello hello","घर 東京 привет 1234 مرحبا"),null)
        assertEquals(setOf("घर" to 3,"привет" to 3),lists.tamil.words.map {it.text to it.count}.toSet())
        assertEquals(2,lists.tamil.words.size)
        assertEquals(listOf("hello" to 2),lists.english.words.map {it.text to it.count})
        assertEquals(10,lists.tamil.tokens)
        assertEquals(2,lists.english.tokens)
    }
    @Test fun `digits alone and mixed digit tokens do not land in the second list`() {
        val lists=InsightWordCounter.build(listOf("2026 2026 2026 abc1 abc1"),null)
        assertEquals(0,lists.tamil.tokens)
        assertEquals(listOf("abc1" to 2),lists.english.words.map {it.text to it.count})
    }

    @Test fun `new this period means absent from the previous period`() {
        val lists=InsightWordCounter.build(listOf("apple apple banana banana"),listOf("apple"))
        assertEquals(mapOf("apple" to false,"banana" to true),lists.english.words.associate {it.text to it.fresh})
        assertTrue(InsightWordCounter.build(listOf("apple apple"),null).english.words.none {it.fresh})
    }
    @Test fun `hidden words and phrases containing them disappear`() {
        val texts=listOf("secret code secret code secret code","open door open door open door")
        val lists=InsightWordCounter.build(texts,null,setOf("Secret"))
        assertEquals(setOf("code","open","door"),lists.english.words.map {it.text}.toSet())
        assertTrue(lists.english.phrases.none {"secret" in it.text});assertTrue(lists.english.phrases.any {it.text=="open door"})
    }
    @Test fun `counting uses original text and contractions stay whole`() {
        val note=at("a","2026-10-20T10:00:00Z","pineapple pineapple don't don't",text="Something else entirely")
        val stats=Insights.calculate(listOf(note),InsightGrain.WEEK,now,utc)
        assertEquals(listOf("pineapple"),stats.wordLists.english.words.map {it.text})
    }
    @Test fun `period filter and hidden set flow through calculate and previous period decides new`() {
        val notes=listOf(
            at("a","2026-10-20T10:00:00Z","kiwi kiwi mango mango"),at("b","2026-10-13T10:00:00Z","kiwi"),
            at("c","2026-10-20T11:00:00Z","grape grape").copy(source="overlay"),
        )
        val all=Insights.calculate(notes,InsightGrain.WEEK,now,utc)
        assertEquals(mapOf("grape" to true,"kiwi" to false,"mango" to true),all.wordLists.english.words.associate {it.text to it.fresh})
        val filtered=Insights.calculate(notes,InsightGrain.WEEK,now,utc,filter=InsightFilter(source="overlay"))
        assertEquals(listOf("grape"),filtered.wordLists.english.words.map {it.text})
        val hidden=Insights.calculate(notes,InsightGrain.WEEK,now,utc,hidden=setOf("kiwi"))
        assertTrue(hidden.wordLists.english.words.none {it.text=="kiwi"})
        assertTrue(Insights.calculate(notes,InsightGrain.ALL,now,utc).wordLists.english.words.none {it.fresh})
    }
    @Test fun `empty period gives empty lists`() {
        val stats=Insights.calculate(emptyList(),InsightGrain.MONTH,now,utc)
        assertEquals(InsightWordLists.EMPTY,stats.wordLists);assertEquals(0L,stats.heatmap.total)
    }
    @Test fun `five thousand notes calculate without quadratic blowup`() {
        val vocab=(1..400).map {"term$it"}+InsightStopwords.english.take(60)
        val rnd=java.util.Random(7)
        val notes=(0 until 5000).map {i->
            val text=(0 until 60).joinToString(" ") {vocab[rnd.nextInt(vocab.size)]}
            TranscriptEntry(id="n$i",createdAt=now.toEpochMilli()-i*600_000L,text=text,original=text,languages=setOf("en"),cleanupOutcome="cleaned")
        }
        Insights.calculate(notes.take(200),InsightGrain.YEAR,now,utc)
        // Median CPU time of this thread over three runs after a warm up, and a bound that only catches quadratic blowups (those take far longer).
        val (stats,median)=cpuMillisOf(warmUps=1,runs=3) {Insights.calculate(notes,InsightGrain.ALL,now,utc)}
        assertEquals(5000,stats.takes);assertEquals(15,stats.wordLists.english.words.size)
        assertTrue("took $median ms of CPU",median<5000)
    }
    @Test fun `japanese clauses are split into words`() {
        val list=InsightWordCounter.build(listOf("今日は会議があります。明日も会議があります。"),null).tamil
        assertEquals(2,list.words.single {it.text=="会議"}.count)
        assertTrue(list.words.toString(),list.words.none {it.text.length>4})
        assertTrue(list.tokens>6);assertTrue(list.phrases.isEmpty())
    }
    @Test fun `chinese and thai clauses are split into words`() {
        val chinese=InsightWordCounter.build(listOf("我们讨论预算。我们讨论预算。我们讨论预算。"),null).tamil
        assertEquals(3,chinese.words.single {it.text=="讨论"}.count);assertEquals(3,chinese.words.single {it.text=="预算"}.count)
        assertTrue(chinese.phrases.isEmpty())
        val thai=InsightWordCounter.build(listOf("ภาษาไทยภาษาไทย"),null).tamil
        assertEquals(2,thai.words.single {it.text=="ภาษา"}.count)
    }
    @Test fun `a latin name written against japanese counts as a latin word`() {
        val lists=InsightWordCounter.build(listOf("iPhoneを買う。iPhoneを買う。"),null)
        assertEquals(listOf("iphone" to 2),lists.english.words.map {it.text to it.count})
    }
    @Test fun `five thousand japanese notes are split quickly`() {
        val texts=(0 until 5000).map {"今日は会議があります。明日も予算の話をします。資料を$it 件確認しました。"}
        val (lists,median)=cpuMillisOf(warmUps=1,runs=3) {InsightWordCounter.build(texts,null)}
        assertTrue(lists.tamil.words.any {it.text=="会議" && it.count==5000})
        println("japanese notes: $median ms of CPU")
        assertTrue("took $median ms of CPU",median<8000)
    }
    @Test fun `tamil stopword list is a small curated set`() {
        assertTrue(InsightStopwords.tamil.size in 120..200)
    }
}

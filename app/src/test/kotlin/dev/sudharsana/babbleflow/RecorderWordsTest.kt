package dev.sudharsana.babbleflow

import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import javax.crypto.KeyGenerator

/** The words of a long take: where 30 second parts meet, how they join, and what a Retry asks. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RecorderWordsTest {
    private val dispatcher = StandardTestDispatcher()
    @get:Rule val main = MainDispatcherRule(dispatcher)
    private val c get() = RuntimeEnvironment.getApplication()
    private lateinit var history: TranscriptRepository
    private lateinit var store: VoiceRecordingStore

    @Before fun setup() {
        runCatching { androidx.work.WorkManager.initialize(c, androidx.work.Configuration.Builder().build()) }
        c.appPrefs().edit().clear().commit()
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        history = TranscriptRepository(c, TranscriptStore(TranscriptDatabase(c, "words-${UUID.randomUUID()}.db"), AesHistoryCipher { key }),
            versions = NoteVersions(NoteVersionDatabase(c, "words-v-${UUID.randomUUID()}.db"), AesHistoryCipher { key }))
        store = VoiceRecordingStore.createForTest(File(c.cacheDir, "words-${UUID.randomUUID()}"), AesHistoryCipher { key })
    }
    @After fun reset() { VoiceRecordingStore.resetForTest() }

    private fun recording(vararg segments: ByteArray, rate: Int = 16000): VoiceRecording {
        val id = UUID.randomUUID().toString(); store.create(id, rate)
        segments.forEach { store.append(id, it) }
        return store.update(store.get(id).copy(status = "saved")).let { store.get(id) }
    }
    private fun take(vararg segments: ByteArray) = CapturedAudio(recording = recording(*segments), store = store)
    private class Mic : StudioAudioSource {
        override fun start(onLevel: (Float, Long) -> Unit, onComplete: (CapturedAudio) -> Unit, onError: (String) -> Unit) {}
        override fun stop() {}
        override fun cancel() {}
    }
    private fun route(vararg engines: SpeechEngine) = StudioRoute(false, "m", "First", steps = engines.mapIndexed { i, e ->
        RouteStep(FlowStep("s$i", addedAt = 1), "Step $i", "model-$i", e) }, run = FlowRun())
    private fun controller(r: StudioRoute) = main.own(StudioController(c, history, { Mic() }, RoutedSpeech(c), { r }, { true }))
    private fun TestScope.until(controller: StudioController, phase: StudioPhase) {
        repeat(1000) { runCurrent(); if (controller.state.value.phase == phase) return; Thread.sleep(10) }
        fail("take did not reach $phase: ${controller.state.value.phase} ${controller.state.value.message}")
    }
    private fun says(vararg texts: String) = FakeEngine { SpeechOutcome.Text(texts[it], null) }

    // Where parts meet

    @Test fun `words said again after a silent part are kept`() = runTest(dispatcher) {
        val spoken = TestPcm.speechMs(29_000) + TestPcm.silence(1_000)
        val engine = says("please call me back", "call me back tomorrow")
        val controller = controller(route(engine))
        controller.recover(take(spoken, TestPcm.silence(30_000), TestPcm.speechMs(30_000)).recording!!)
        until(controller, StudioPhase.READY)
        assertEquals("the silent part is not sent", 2, engine.calls)
        assertEquals("please call me back call me back tomorrow", controller.state.value.text?.text)
        controller.close()
    }

    @Test fun `the parts of a long dictation are one running text`() = runTest(dispatcher) {
        val engine = says("I think we should", "meet on Friday")
        val controller = controller(route(engine))
        controller.recover(take(TestPcm.speechMs(30_000), TestPcm.speechMs(30_000)).recording!!)
        until(controller, StudioPhase.READY)
        assertEquals("I think we should meet on Friday", controller.state.value.text?.text)
        assertEquals("I think we should meet on Friday", controller.state.value.text?.original)
        controller.close()
    }

    @Test fun `parts join with a space, with nothing in Chinese and Japanese, and keep the words' own lines`() {
        assertEquals("one two", joinSpoken(listOf("one", "", "  ", "two")))
        assertEquals("今天我们讨论预算。然后是招聘", joinSpoken(listOf("今天我们讨论预算。", "然后是招聘")))
        assertEquals("コーヒーを飲みます", joinSpoken(listOf("コーヒー", "を飲みます")))
        assertEquals("我用 iPhone", joinSpoken(listOf("我用", "iPhone")))
        assertEquals("first line\nsecond", joinSpoken(listOf("first line\n", "second")))
        assertEquals("abc", joinSpoken(listOf("abcdef"), 3))
    }

    @Test fun `saved parts read as one running text in the joined pages, the export and the preview`() {
        val record = recording(TestPcm.speechMs(1_000))
        store.text(record.id, 0, StudioText("I think we should"))
        store.text(record.id, 1, StudioText(""))
        store.text(record.id, 2, StudioText("meet on Friday"))
        val joined = "I think we should meet on Friday"
        assertEquals(joined to joined, store.joinedPages(record.id))
        assertEquals(joined, ByteArrayOutputStream().also { store.exportText(record.id, it) }.toString("UTF-8"))
        assertEquals(joined, ByteArrayOutputStream().also { store.exportText(record.id, it, original = true) }.toString("UTF-8"))
        val document = CleanupDocument({ (0 until 3).asSequence().map { store.text(record.id, it).original } }, store, record.id)
        assertEquals(joined, document.preview())
        assertEquals(joined, document.preview(true))
    }

    @Test fun `a meeting transcript keeps one part to a line`() {
        val record = recording(TestPcm.speechMs(1_000))
        store.text(record.id, 0, StudioText("first part")); store.text(record.id, 1, StudioText("second part"))
        val out = ByteArrayOutputStream().also { store.exportText(record.id, it, lines = true) }
        assertEquals("first part\nsecond part", out.toString("UTF-8"))
        assertEquals("first part\nsecond part", store.joinedPages(record.id, lines = true).second)
        val document = CleanupDocument({ sequenceOf("first part", "second part") }, store, record.id, lines = true)
        assertEquals("first part\nsecond part", document.preview(true))
    }

    @Test fun `polished parts keep their own lines`() {
        val record = recording(TestPcm.speechMs(1_000))
        val revision = "a".repeat(64)
        store.clean(record.id, revision, 0, "First part."); store.clean(record.id, revision, 1, "Second part.")
        store.update(store.get(record.id).copy(cleanupRevision = revision, cleanupParts = 2, cleanupOutcome = "cleaned"))
        assertEquals("First part.\nSecond part.", CleanupDocument({ sequenceOf("x") }, store, record.id).preview())
    }

    @Test fun `the overlap is removed once in Chinese and Japanese`() {
        assertEquals("然后是招聘", removeSpeechOverlap("今天我们讨论一下预算问题。", "预算问题，然后是招聘"))
        assertEquals("から始めます", removeSpeechOverlap("今日は予算の話", "予算の話から始めます"))
        assertEquals("", removeSpeechOverlap("讨论预算问题", "预算问题"))
        assertEquals("two characters are not enough", "问题然后", removeSpeechOverlap("预算问题", "问题然后"))
        assertEquals("a spaced script is never cut inside a word", "ing now", removeSpeechOverlap("we are talking", "ing now"))
    }

    /** previous, current, and what is left of current: the whole of it unless the repeat is certain. */
    private val overlaps = listOf(
        // English
        Triple("we will meet on Friday", "on Friday at noon", "at noon"),
        Triple("Hello, world", "hello world again", "again"),
        Triple("yes", "yes yes", null),
        Triple("not 115 people came", "15 people came today", null),
        Triple("we meet tomorrow morning", "eet tomorrow morning at ten", null),
        Triple("meet tomorrow mor", "tomorrow morning at ten", null),
        Triple("it was 5 degrees", "was -5 degrees today", null),
        Triple("it costs $5 now", "costs €5 now and later", null),
        Triple("pay $5 now", "$5 now please", "please"),
        Triple("rose by 5 percent", "by 5% percent", null),
        Triple("the price is 3.5 euros", "is 35 euros", null),
        Triple("come at 3:30 today", "at 330 today", null),
        Triple("about 20 000", "000 euros", null),
        Triple("about 20 000 euros", "000 euros more", null),
        Triple("I said it is possible", "impossible it is", null),
        Triple("we cannot go there", "can go there now", null),
        // Spanish
        Triple("es imposible hacerlo ahora", "posible hacerlo ahora", null),
        Triple("nos vemos el lunes", "el lunes por la tarde", "por la tarde"),
        Triple("son -3 grados hoy", "son 3 grados hoy", null),
        // French
        Triple("c'est inutile de venir", "utile de venir", null),
        Triple("on se voit demain matin", "demain matin à dix heures", "à dix heures"),
        Triple("il en faut 20 000", "000 de plus", null),
        // Italian
        Triple("è scorretto dire questo", "corretto dire questo", null),
        Triple("ci vediamo domani sera", "domani sera alle otto", "alle otto"),
        // Portuguese
        Triple("é impossível fazer isso", "possível fazer isso", null),
        Triple("vamos falar amanhã cedo", "amanhã cedo sobre isso", "sobre isso"),
        // Russian
        Triple("невозможно сделать сейчас", "возможно сделать сейчас", null),
        Triple("встретимся завтра утром", "завтра утром в десять", "в десять"),
        Triple("было -5 градусов", "было 5 градусов", null),
        // Turkish
        Triple("yarın sabah görüşelim", "sabah görüşelim lütfen", "lütfen"),
        Triple("bu imkansız bir iş", "kansız bir iş", null),
        // Chinese
        Triple("今天我们讨论一下预算问题。", "预算问题，然后是招聘", "然后是招聘"),
        Triple("今天温度是", "今天温度是-5度", "-5度"),
        Triple("利润增长了", "增长了%多少", "%多少"),
        Triple("这个价格是", "价格是¥500", "¥500"),
        Triple("他当时说过", "当时说过“好”", "“好”"),
        Triple("大约100", "大约1000元", null),
        Triple("大约１００", "大约１０００元", null),
        Triple("大约١٠٠", "大约١٠٠٠元", null),
        Triple("不是13个月", "3个月后", null),
        Triple("版本是3.5版", "5版发布了", null),
        Triple("价格大约3", "价格大约3.5元", null),
        Triple("会议定在3:30开始", "30开始吧", null),
        Triple("大约100", "大约100万元", null),
        Triple("增长了5", "增长了5%左右", null),
        Triple("温度是5度", "温度是-5度", null),
        Triple("版本是35版", "是3.5版", null),
        Triple("这件事不可能完成", "可能完成", null),
        Triple("他说没有问题了", "有问题了", null),
        Triple("他不是十三个月", "三个月后", null),
        Triple("谢谢你们", "谢谢谢谢", null),
        // A sign, a currency or the first part of a number stands before the repeat
        Triple("温度是-5度左右", "5度左右吧", null),
        Triple("价格是¥500左右", "500左右吧", null),
        Triple("温度是+5度左右", "5度左右吧", null),
        Triple("大约是1/3左右", "3左右吧", null),
        Triple("气温是负5度左右", "5度左右吧", null),
        Triple("长度是三点五米左右", "五米左右吧", null),
        Triple("范围是3-5度左右", "-5度左右吧", null),
        Triple("价格大约是", "价格大约是．５元", "．５元"),
        Triple("价格大约是", "价格大约是.五元", ".五元"),
        Triple("他等了——三个月", "三个月后", "后"),
        // Japanese
        Triple("今日は予算の話", "予算の話から始めます", "から始めます"),
        Triple("気温は", "気温は-5度です", "-5度です"),
        Triple("会費は100", "会費は1000円", null),
        // Tamil
        Triple("நாளை காலை சந்திப்போம்", "காலை சந்திப்போம் பத்து மணிக்கு", "பத்து மணிக்கு"),
        Triple("இது சாத்தியமில்லை என்று", "சாத்தியம் என்று", null),
        // Hindi
        Triple("कल सुबह मिलते हैं", "सुबह मिलते हैं दस बजे", "दस बजे"),
        Triple("यह असंभव काम है", "संभव काम है", null),
    )

    @Test fun `words may be doubled where parts meet, but never lost or changed`() {
        val wrong = overlaps.mapNotNull { (previous, current, left) ->
            val got = removeSpeechOverlap(previous, current)
            if (got == (left ?: current)) null else "[$previous] [$current] expected [${left ?: current}] got [$got]"
        }
        assertEquals(emptyList<String>(), wrong)
    }

    /** Two parts, and how they read together: a new line keeps two numbers apart. */
    private val joins = listOf(
        Triple("一共来了二十", "三个人", "一共来了二十\n三个人"),
        Triple("大约３", "５元", "大约３\n５元"),
        Triple("about 20 000", "000 de plus", "about 20 000\n000 de plus"),
        Triple("ça fait 20", "000 euros", "ça fait 20\n000 euros"),
        Triple("价格是3.", "5元", "价格是3.\n5元"),
        Triple("价格是3", ".5元", "价格是3\n.5元"),
        Triple("长度是三点", "五米", "长度是三点\n五米"),
        Triple("一共是100", "¥200", "一共是100\n¥200"),
        Triple("温度是5", "-3度", "温度是5\n-3度"),
        Triple("he paid $5", "€10 more", "he paid $5\n€10 more"),
        Triple("कुल २०", "३० रुपये", "कुल २०\n३० रुपये"),
        Triple("மொத்தம் 20", "000 ரூபாய்", "மொத்தம் 20\n000 ரூபாய்"),
        Triple("всего 5 ", "10 минут", "всего 5 \n10 минут"),
        Triple("一共二十", "个人", "一共二十个人"),
        Triple("room 5", "is free", "room 5 is free"),
        Triple("we are", "5 people", "we are 5 people"),
    )

    @Test fun `two numbers never run into one where parts meet`() {
        val wrong = joins.mapNotNull { (before, after, both) ->
            val got = joinSpoken(listOf(before, after))
            if (got == both) null else "[$before] [$after] expected [$both] got [$got]"
        }
        assertEquals(emptyList<String>(), wrong)
    }

    @Test fun `a wave dash or a longer dash beside a number keeps the two numbers apart`() {
        for (mark in listOf("〜", "–", "—")) {
            assertEquals(mark, "10$mark\n20", joinSpoken(listOf("10$mark", "20")))
            assertEquals(mark, "10\n${mark}20", joinSpoken(listOf("10", "${mark}20")))
        }
    }

    @Test fun `saved parts keep two numbers apart in every reader of the joined text`() {
        val record = recording(TestPcm.speechMs(1_000))
        store.text(record.id, 0, StudioText("大约３")); store.text(record.id, 1, StudioText("５元"))
        val joined = "大约３\n５元"
        assertEquals(joined to joined, store.joinedPages(record.id))
        assertEquals(joined, ByteArrayOutputStream().also { store.exportText(record.id, it) }.toString("UTF-8"))
        assertEquals(joined, CleanupDocument({ sequenceOf("大约３", "５元") }, store, record.id).preview(true))
    }

    @Test fun `a short segment in the middle moves no later part`() {
        // Every sample says its own second, so a part says where in the take it starts.
        fun seconds(from: Int, count: Int) = ByteArray(count * 32_000) { i -> val s = from + i / 32_000; if (i % 2 == 0) s.toByte() else 0 }
        val record = recording(seconds(0, 5), seconds(5, 3), seconds(8, 30), seconds(38, 30), seconds(68, 5))
        val parts = store.speechChunks(record).toList()
        assertEquals(3, parts.size)
        assertEquals(listOf(30, 31, 14), parts.map { it.size / 32_000 })
        assertEquals("each later part starts one second before its 30 second mark", listOf(0, 29, 59), parts.map { it[0].toInt() })
    }

    // Retry

    @Test fun `Retry asks the earlier step again for the part that failed`() = runTest(dispatcher) {
        val first = FakeEngine { if (it == 0) failed(FailureKind.OFFLINE) else SpeechOutcome.Text("third fourth", null) }
        val second = FakeEngine { if (it == 0) SpeechOutcome.Text("first second", null) else failed(FailureKind.QUOTA_EXHAUSTED) }
        val controller = controller(route(first, second))
        controller.recover(take(TestPcm.speechMs(30_000), TestPcm.speechMs(30_000)).recording!!)
        until(controller, StudioPhase.ERROR)
        assertEquals(1, first.calls); assertEquals(2, second.calls)
        controller.retry(); until(controller, StudioPhase.READY)
        assertEquals("only the failed part is sent again, to the first step", 2, first.calls)
        assertEquals(2, second.calls)
        assertEquals("first second third fourth", controller.state.value.text?.text)
        controller.close()
    }

    // A note saved when parts were joined with new lines

    @Test fun `new lines alone are not kept as an edit by Transcribe again`() = runTest(dispatcher) {
        val note = TranscriptEntry(id = UUID.randomUUID().toString(), text = "red sky\nred 1", source = "studio")
        assertTrue(history.save(note, history.policy()))
        assertTrue(history.keepBeforeRerun(note.id, "redd sky redd 1" to "red sky red 1", history.policy(), oldShown = "red sky\nred 1"))
        assertEquals(listOf("red sky\nred 1"), history.versionsOf(note.id).map { it.text })
    }

    @Test fun `a page edit that changes only lines is kept by Transcribe again`() = runTest(dispatcher) {
        val note = TranscriptEntry(id = UUID.randomUUID().toString(), text = "milk eggs\nbread", source = "studio")
        assertTrue(history.save(note, history.policy()))
        assertTrue(history.keepBeforeRerun(note.id, "milk eggs bread" to "milk\neggs bread", history.policy(), oldShown = "milk\neggs\nbread"))
        assertEquals(setOf("milk eggs\nbread", "milk\neggs bread"), history.versionsOf(note.id).map { it.text }.toSet())
    }
}

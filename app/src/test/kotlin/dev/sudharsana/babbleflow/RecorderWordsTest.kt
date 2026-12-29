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

    @Test fun `a first word broken by the cut is removed with the words after it`() {
        assertEquals("at ten", removeSpeechOverlap("we meet tomorrow morning", "eet tomorrow morning at ten"))
        assertEquals("one matching word after it is not enough", "eet tomorrow at ten", removeSpeechOverlap("we meet tomorrow", "eet tomorrow at ten"))
        assertEquals("a cut last word loses nothing", "tomorrow morning at ten", removeSpeechOverlap("meet tomorrow mor", "tomorrow morning at ten"))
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
        assertTrue(history.keepBeforeRerun(note.id, "redd sky redd 1" to "red sky red 1", history.policy()))
        assertEquals(listOf("red sky\nred 1"), history.versionsOf(note.id).map { it.text })
    }
}

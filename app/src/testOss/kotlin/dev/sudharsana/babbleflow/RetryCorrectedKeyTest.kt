package dev.sudharsana.babbleflow

import java.util.Collections
import java.util.UUID
import javax.crypto.KeyGenerator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.ByteString.Companion.encodeUtf8
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/** A failed take whose key was replaced is sent again with the new key, to the same address, and only when Retry is tapped. */
@OptIn(ExperimentalCoroutinesApi::class)
class RetryCorrectedKeyTest : PolishStylesFixture() {
    private val dispatcher = StandardTestDispatcher()
    @get:Rule val main = MainDispatcherRule(dispatcher)
    private val server = MockWebServer()
    private val other = MockWebServer()
    private class Seen(val path: String, val auth: String?, val body: okio.ByteString)
    private val seen = Collections.synchronizedList(mutableListOf<Seen>())
    private val others = Collections.synchronizedList(mutableListOf<Seen>())
    private lateinit var history: TranscriptRepository

    private fun answers(to: MutableList<Seen>) = object : Dispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse {
            to += Seen(request.path!!, request.getHeader("Authorization"), request.body.readByteString())
            return if (request.getHeader("Authorization") != "Bearer new-key") MockResponse().setResponseCode(401).setBody("{\"error\":{\"message\":\"bad key\"}}")
            else MockResponse().setBody("{\"text\":\"hello there\",\"choices\":[{\"finish_reason\":\"stop\",\"message\":{\"content\":\"Hello there.\"}}]}")
        }
    }

    @Before fun start() {
        PairedForgets.resetForTest()
        FakeAndroidKeyStore.install()
        runCatching { androidx.work.WorkManager.initialize(c, androidx.work.Configuration.Builder().build()) }
        LiveWork.clearForTest()
        server.dispatcher = answers(seen); other.dispatcher = answers(others)
        server.start(); other.start()
        save("old-key")
        SpeechFlows.save(c, SpeechFlow(2, listOf(step)))
        PolishFlows.save(c, PolishFlow(1, false, emptyList()))
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        history = TranscriptRepository(c, TranscriptStore(TranscriptDatabase(c, "rk-${UUID.randomUUID()}.db"), AesHistoryCipher { key }))
    }
    @After fun stop() {
        server.shutdown(); other.shutdown(); PhoneOnly.reset(); bindPhoneOnlyOff(); FakeAndroidKeyStore.remove(); LiveWork.clearForTest(); PairedForgets.resetForTest()
    }

    private fun storeCipher(): HistoryCipher { val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey(); return AesHistoryCipher { key } }
    private val step = FlowStep("a", addedAt = 1, id = "s-a", model = "model-a")
    private fun save(key: String, on: MockWebServer = server) =
        Connections.save(c, Connection("a", "Conn a", ConnectionKind.OPENAI_COMPATIBLE, on.url("/v1").toString(), allowHttp = true), key)

    private class Mic : StudioAudioSource {
        lateinit var done: (CapturedAudio) -> Unit
        override fun start(onLevel: (Float, Long) -> Unit, onComplete: (CapturedAudio) -> Unit, onError: (String) -> Unit) { done = onComplete }
        override fun stop() {}
        override fun cancel() {}
    }
    private val mic = Mic()
    private fun controller() = main.own(StudioController(c, history, { mic }, RoutedSpeech(c), { StudioRoute.capture(c) }, { true }, bookkeeping = Dispatchers.Unconfined))
    private fun TestScope.settle(it: StudioController) {
        val end = System.nanoTime() + 20_000_000_000L
        while (System.nanoTime() < end) { runCurrent(); if (it.state.value.phase != StudioPhase.PROCESSING) return; Thread.yield() }
        fail("still processing: ${it.state.value.message}")
    }
    private fun TestScope.rejected(): StudioController {
        val it = controller()
        it.start(); mic.done(CapturedAudio(TestPcm.speech1s(), temporary = true)); settle(it)
        assertEquals(FailureKind.KEY_REJECTED, it.state.value.failure?.kind)
        assertTrue(it.state.value.retry)
        assertEquals(1, seen.size)
        return it
    }
    /** The audio file inside a multipart upload: from the WAV header to the boundary that ends the part. */
    private fun audio(of: Seen): okio.ByteString {
        val from = of.body.indexOf("RIFF".encodeUtf8())
        assertTrue("a WAV part", from >= 0)
        return of.body.substring(from, of.body.indexOf("\r\n--".encodeUtf8(), from))
    }

    @Test fun `the tap sends the same audio to the same address with the corrected key`() = runTest(dispatcher) {
        val controller = rejected()
        assertFalse("the floating mic never repeats a rejected key", controller.retrySafely(controller.state.value.sessionId))
        save("new-key"); runCurrent()
        assertEquals("saving a key sends nothing", 1, seen.size)
        controller.retry(); settle(controller)
        assertEquals("hello there", controller.state.value.text?.text)
        assertEquals(2, seen.size)
        assertEquals("Bearer old-key", seen[0].auth); assertEquals("Bearer new-key", seen[1].auth)
        assertEquals(seen[0].path, seen[1].path)
        assertEquals(audio(seen[0]), audio(seen[1]))
    }

    @Test fun `polishing through the same connection uses the corrected key in that one tap`() = runTest(dispatcher) {
        PolishFlows.save(c, PolishFlow(1, true, listOf(FlowStep("a", addedAt = 1, id = "p-a", model = "writer"))))
        assertNotNull(CleanupRouting.capture(c))
        val controller = rejected()
        save("new-key")
        controller.retry(); settle(controller)
        assertEquals(controller.state.value.message, "Hello there.", controller.state.value.text?.text)
        assertTrue(seen.drop(1).all { it.auth == "Bearer new-key" })
        assertTrue(seen.any { it.path.endsWith("/chat/completions") })
    }

    private fun TestScope.refused(change: () -> Unit) {
        val controller = rejected()
        change()
        controller.retry(); settle(controller)
        assertEquals("nothing more is sent", 1, seen.size)
        assertEquals(emptyList<Seen>(), others.toList())
        assertEquals(c.getString(R.string.studio_settings_changed_retry), controller.state.value.message)
        assertTrue(controller.state.value.retry)
    }

    @Test fun `a new key with a new address is refused`() = runTest(dispatcher) {
        refused { save("new-key", other); SpeechFlows.save(c, SpeechFlow(2, listOf(step.copy(addedAt = 2)))) }
    }
    @Test fun `a new key with a new model is refused`() = runTest(dispatcher) {
        refused { save("new-key"); SpeechFlows.save(c, SpeechFlow(2, listOf(step.copy(model = "model-b")))) }
    }
    @Test fun `a new key on a step whose consent was withdrawn is refused`() = runTest(dispatcher) {
        refused { save("new-key"); SpeechFlows.save(c, SpeechFlow(2, listOf(step.copy(held = true)))) }
    }
    @Test fun `a forgotten connection is refused`() = runTest(dispatcher) {
        refused { Connections.remove(c, Connections.get(c, "a")!!) }
    }
    @Test fun `a new key with a step added to the flow, even one that is off, is refused`() = runTest(dispatcher) {
        refused { save("new-key"); SpeechFlows.save(c, SpeechFlow(2, listOf(step, FlowStep("a", enabled = false, addedAt = 1, id = "s-off", model = "model-off")))) }
    }
    @Test fun `On this phone only refuses a corrected key`() = runTest(dispatcher) {
        val controller = rejected()
        save("new-key"); PhoneOnly.set(c, true)
        controller.retry(); settle(controller)
        assertEquals("nothing more is sent", 1, seen.size)
    }
    /** Answers [status] while [failing], and records every request. */
    private var failing = 0
    private fun failWith(status: Int) {
        failing = status
        val ok = answers(seen)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (failing == 0) return ok.dispatch(request)
                seen += Seen(request.path!!, request.getHeader("Authorization"), request.body.readByteString())
                return MockResponse().setResponseCode(failing).setBody("{\"error\":{\"message\":\"no\"}}")
            }
        }
    }
    private fun TestScope.failedTake(status: Int): StudioController {
        failWith(status)
        val it = controller()
        it.start(); mic.done(CapturedAudio(TestPcm.speech1s(), temporary = true)); settle(it)
        assertEquals(StudioPhase.ERROR, it.state.value.phase)
        assertTrue(it.state.value.retry)
        return it
    }

    @Test fun `a used up quota followed by a new key is retried`() = runTest(dispatcher) {
        val controller = failedTake(402)
        assertEquals(FailureKind.QUOTA_EXHAUSTED, controller.state.value.failure?.kind)
        val before = seen.size
        save("new-key"); failing = 0
        controller.retry(); settle(controller)
        assertEquals("hello there", controller.state.value.text?.text)
        assertEquals(listOf("Bearer new-key"), seen.drop(before).map { it.auth })
        assertEquals(audio(seen[0]), audio(seen.last()))
    }

    @Test fun `an old key is never sent once it was replaced`() = runTest(dispatcher) {
        PolishFlows.save(c, PolishFlow(1, true, listOf(FlowStep("a", addedAt = 1, id = "p-a", model = "writer"))))
        val controller = failedTake(500)
        val before = seen.size
        save("new-key")
        controller.retry(); settle(controller)          // the new key, and the service still fails
        assertEquals(StudioPhase.ERROR, controller.state.value.phase)
        failing = 0
        controller.retry(); settle(controller)
        assertEquals("Hello there.", controller.state.value.text?.text)
        assertEquals(setOf("Bearer new-key"), seen.drop(before).map { it.auth }.toSet())
    }

    @Test fun `a corrected key of an earlier step is used when a later step had taken over`() = runTest(dispatcher) {
        Connections.save(c, Connection("b", "Conn b", ConnectionKind.OPENAI_COMPATIBLE, other.url("/v1").toString(), allowHttp = true), "b-key")
        SpeechFlows.save(c, SpeechFlow(2, listOf(step, FlowStep("b", addedAt = 1, id = "s-b", model = "model-b"))))
        var answered = 0
        other.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                others += Seen(request.path!!, request.getHeader("Authorization"), request.body.readByteString())
                return if (answered++ == 0) MockResponse().setBody("{\"text\":\"first part\"}") else MockResponse().setResponseCode(402).setBody("{}")
            }
        }
        val id = UUID.randomUUID().toString()
        val store = VoiceRecordingStore.createForTest(java.io.File(c.cacheDir, "rk-${UUID.randomUUID()}"), storeCipher())
        try {
            store.create(id, 16000); repeat(2) { store.append(id, TestPcm.speechMs(30_000)) }
            val controller = controller()
            controller.start(); mic.done(CapturedAudio(recording = store.get(id).copy(status = "saved"), store = store, temporary = true)); settle(controller)
            assertEquals(StudioPhase.ERROR, controller.state.value.phase)
            val before = seen.size
            save("new-key")
            controller.retry(); settle(controller)
            assertEquals("first part hello there", controller.state.value.text?.text)
            assertEquals(listOf("Bearer new-key"), seen.drop(before).map { it.auth })
            assertEquals("the later step is not asked again", 2, others.size)
        } finally { VoiceRecordingStore.resetForTest() }
    }

    @Test fun `a server forgotten while Retry asks an earlier step ends the take there`() = runTest(dispatcher) {
        val third = MockWebServer()
        val asked = Collections.synchronizedList(mutableListOf<String>())
        val thirdAsked = Collections.synchronizedList(mutableListOf<String>())
        var forgetNow = false
        var paired = 0
        fun failure() = MockResponse().setResponseCode(500).setBody("{}")
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                asked += request.path!!
                if (forgetNow) Connections.forgetPairedServer(c)
                return failure()
            }
        }
        other.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                if (request.path!!.endsWith("/audio/transcriptions") && paired++ == 0) MockResponse().setBody("{\"text\":\"first part\"}") else failure()
        }
        third.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse { thirdAsked += request.path!!; return failure() }
        }
        third.start()
        val id = UUID.randomUUID().toString()
        val store = VoiceRecordingStore.createForTest(java.io.File(c.cacheDir, "rk-${UUID.randomUUID()}"), storeCipher())
        try {
            Connections.pairServer(c, "GPU", other.url("/v1").toString(), "token", true, "m", "auto", allowNoKey = false)
            Connections.save(c, Connection("c", "Conn c", ConnectionKind.OPENAI_COMPATIBLE, third.url("/v1").toString(), allowHttp = true), "c-key")
            SpeechFlows.save(c, SpeechFlow(2, listOf(step, FlowStep(PAIRED_SERVER_ID, addedAt = 1, id = "s-p", model = "m"), FlowStep("c", addedAt = 1, id = "s-c", model = "model-c"))))
            store.create(id, 16000); repeat(2) { store.append(id, TestPcm.speechMs(30_000)) }
            val controller = controller()
            controller.start(); mic.done(CapturedAudio(recording = store.get(id).copy(status = "saved"), store = store, temporary = true)); settle(controller)
            assertEquals(StudioPhase.ERROR, controller.state.value.phase)
            assertTrue(controller.state.value.retry)
            val before = asked.size; val thirdBefore = thirdAsked.size
            forgetNow = true
            controller.retry(); settle(controller)
            assertEquals("the first step was asked", before + 1, asked.size)
            assertEquals("the step after the forgotten server gets nothing", thirdBefore, thirdAsked.size)
            assertEquals(Problems.SERVER_FORGOTTEN, controller.state.value.message)
        } finally { third.shutdown(); VoiceRecordingStore.resetForTest() }
    }

    @Test fun `a private take is sent again with the corrected key and is not saved`() = runTest(dispatcher) {
        val controller = controller()
        controller.privateSession(true)
        controller.start(); mic.done(CapturedAudio(TestPcm.speech1s(), temporary = true)); settle(controller)
        save("new-key")
        controller.retry(); settle(controller)
        assertEquals("hello there", controller.state.value.text?.text)
        assertEquals("Bearer new-key", seen.last().auth)
        assertTrue(controller.state.value.privateResult)
        assertEquals(0, kotlinx.coroutines.runBlocking { history.entries() }.size)
    }

    @Test fun `a take in a language of the pair keeps its language with the corrected key`() = runTest(dispatcher) {
        LanguagePair.install(c); assertTrue(LanguagePair.setPair(c, "en", "ta")); LanguagePair.setOn(c, true)
        val controller = rejected()
        save("new-key")
        controller.retry(); settle(controller)
        assertEquals("hello there", controller.state.value.text?.text)
        assertEquals("Bearer new-key", seen.last().auth)
        val sent = seen.map { it.body.utf8().substringAfter("name=\"language\"", "").substringAfter("\r\n\r\n").substringBefore("\r\n") }
        assertEquals(sent[0], sent.last())
        assertTrue("a language was asked for", sent[0] == "en" || sent[0] == "ta")
    }

    @Test fun `Transcribe again is sent again with the corrected key`() = runTest(dispatcher) {
        val id = UUID.randomUUID().toString()
        val store = VoiceRecordingStore.createForTest(java.io.File(c.cacheDir, "rk-${UUID.randomUUID()}"), storeCipher())
        try {
            store.create(id, 16000); store.append(id, TestPcm.speechMs(5_000))
            val controller = controller()
            controller.recover(store.update(store.get(id).copy(status = "complete")).let { store.get(id) }, RouteOverride(SpeechChoice("a", "model-a", null)))
            val end = System.nanoTime() + 20_000_000_000L
            while (System.nanoTime() < end && controller.state.value.phase != StudioPhase.ERROR) { runCurrent(); Thread.yield() }
            assertEquals(controller.state.value.message, StudioPhase.ERROR, controller.state.value.phase)
            save("new-key")
            controller.retry(); settle(controller)
            assertEquals("hello there", controller.state.value.text?.text)
            assertEquals("Bearer new-key", seen.last().auth)
        } finally { VoiceRecordingStore.resetForTest() }
    }

    @Test fun `a corrected key never brings back polishing by a forgotten server`() = runTest(dispatcher) {
        Connections.pairServer(c, "GPU", other.url("/v1").toString(), "token", true, "m", "auto", allowNoKey = false)
        PolishFlows.save(c, PolishFlow(1, true, listOf(FlowStep(PAIRED_SERVER_ID, addedAt = 1, id = "c-p"))))
        assertNotNull(CleanupRouting.capture(c)?.paired)
        val controller = rejected()
        save("new-key")
        Connections.forgetPairedServer(c)
        controller.retry(); settle(controller)
        if (controller.state.value.phase == StudioPhase.ERROR) { controller.retry(); settle(controller) }
        assertEquals("hello there", controller.state.value.text?.text)
        assertEquals("nothing goes to the forgotten server", emptyList<Seen>(), others.toList())
    }

    @Test fun `Phone and my server only still takes a corrected key for an own network address`() = runTest(dispatcher) {
        assertTrue(SpeechFlows.setCloudAllowed(c, false))
        val controller = rejected()
        save("new-key")
        controller.retry(); settle(controller)
        assertEquals("hello there", controller.state.value.text?.text)
        assertEquals("Bearer new-key", seen.last().auth)
    }

    @Test fun `Phone and my server only switched on after the failure refuses the corrected key`() = runTest(dispatcher) {
        val controller = rejected()
        save("new-key"); assertTrue(SpeechFlows.setCloudAllowed(c, false))
        controller.retry(); settle(controller)
        assertEquals("nothing more is sent", 1, seen.size)
    }

    @Test fun `a floating mic retry that succeeds sends the corrected key`() = runTest(dispatcher) {
        val controller = failedTake(429)
        val before = seen.size
        save("new-key"); failing = 0
        assertTrue(controller.state.value.failure.toString(), controller.retrySafely(controller.state.value.sessionId))
        settle(controller)
        assertEquals("hello there", controller.state.value.text?.text)
        assertEquals(listOf("Bearer new-key"), seen.drop(before).map { it.auth })
    }

    private fun writer(on: MockWebServer, key: String) =
        Connections.save(c, Connection("w", "Conn w", ConnectionKind.OPENAI_COMPATIBLE, on.url("/v1").toString(), allowHttp = true), key)
    private val writerStep = FlowStep("w", addedAt = 1, id = "p-w", model = "writer")

    @Test fun `a polishing connection of its own takes its new key only at the same address and model`() = runTest(dispatcher) {
        writer(server, "old-key"); PolishFlows.save(c, PolishFlow(1, true, listOf(writerStep)))
        val controller = rejected()
        save("new-key"); writer(server, "new-key")
        controller.retry(); settle(controller)
        assertEquals(controller.state.value.message, "Hello there.", controller.state.value.text?.text)
        assertTrue(seen.drop(1).all { it.auth == "Bearer new-key" })
    }

    @Test fun `a polishing step whose address changed with its key is refused`() = runTest(dispatcher) {
        writer(server, "old-key"); PolishFlows.save(c, PolishFlow(1, true, listOf(writerStep)))
        val controller = rejected()
        save("new-key"); writer(other, "new-key")
        PolishFlows.save(c, PolishFlow(1, true, listOf(writerStep.copy(addedAt = 2))))   // agreed to again
        controller.retry(); settle(controller)
        assertEquals("the words arrive as spoken", "hello there", controller.state.value.text?.text)
        assertEquals("nothing goes to the new address", emptyList<Seen>(), others.toList())
        assertFalse("nor to polishing at all", seen.any { it.path.endsWith("/chat/completions") })
    }

    @Test fun `a polishing step whose model changed with its key is refused`() = runTest(dispatcher) {
        writer(server, "old-key"); PolishFlows.save(c, PolishFlow(1, true, listOf(writerStep)))
        val controller = rejected()
        save("new-key"); writer(server, "new-key")
        PolishFlows.save(c, PolishFlow(1, true, listOf(writerStep.copy(model = "other-writer"))))
        controller.retry(); settle(controller)
        assertEquals("hello there", controller.state.value.text?.text)
        assertFalse(seen.any { it.path.endsWith("/chat/completions") })
    }
}

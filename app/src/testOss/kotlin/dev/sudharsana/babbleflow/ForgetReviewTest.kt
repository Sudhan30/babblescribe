package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.rules.TestRule
import java.util.Collections
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.crypto.KeyGenerator

/** After Forget this server, what the person does next goes only where they were told. Every take here goes through [StudioController]. */
@OptIn(ExperimentalCoroutinesApi::class)
class ForgetReviewTest : PolishStylesFixture() {
    private val dispatcher = StandardTestDispatcher()
    private val main = MainDispatcherRule(dispatcher)
    private val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val rules: TestRule = RuleChain.outerRule(main).around(compose)

    private val server = MockWebServer()
    private val other = MockWebServer()
    private val seen = Collections.synchronizedList(mutableListOf<String>())
    private val others = Collections.synchronizedList(mutableListOf<String>())
    private var onRequest: (RecordedRequest) -> MockResponse = { ok() }
    private val forgotten = CountDownLatch(1)
    private val address get() = server.url("/").toString()
    private lateinit var history: TranscriptRepository

    private fun ok() = MockResponse().setBody("{\"text\":\"ok\",\"outcome\":\"cleaned\",\"choices\":[{\"finish_reason\":\"stop\",\"message\":{\"content\":\"hello there\"}}]}")
    private fun answers(to: MutableList<String>, reply: (RecordedRequest) -> MockResponse) = object : Dispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse { to += request.path!!; return reply(request) }
    }

    @Before fun start() {
        PairedForgets.resetForTest()
        FakeAndroidKeyStore.install()
        runCatching { androidx.work.WorkManager.initialize(c, androidx.work.Configuration.Builder().build()) }
        LiveWork.clearForTest(); ShareJobs.resetForTest()
        server.dispatcher = answers(seen) { onRequest(it) }; other.dispatcher = answers(others) { ok() }
        server.start(); other.start()
        pair("old-token")
        PolishFlows.save(c, PolishFlow(1, false, emptyList()))
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        history = TranscriptRepository(c, TranscriptStore(TranscriptDatabase(c, "fr-${UUID.randomUUID()}.db"), AesHistoryCipher { key }))
    }
    @After fun stop() {
        server.shutdown(); other.shutdown(); PhoneOnly.reset(); bindPhoneOnlyOff(); FakeAndroidKeyStore.remove(); LiveWork.clearForTest(); ShareJobs.resetForTest(); PairedForgets.resetForTest()
    }

    private fun pair(token: String) = Connections.pairServer(c, "GPU", address, token, true, "m", "auto", allowNoKey = token.isEmpty())
    private fun second() = Connections.save(c, Connection("b", "Conn b", ConnectionKind.OPENAI_COMPATIBLE, other.url("/v1").toString(), allowHttp = true), "other-key")
    private fun forget() = Connections.forgetPairedServer(c)
    private fun forgetMidRequest() = try { forget() } finally { forgotten.countDown() }
    private val paired = FlowStep(PAIRED_SERVER_ID, addedAt = 1, id = "s-p", model = "m")
    private val next = FlowStep("b", addedAt = 1, id = "s-b", model = "model-b")
    private fun flow(vararg steps: FlowStep) = SpeechFlows.save(c, SpeechFlow(2, steps.toList()))

    private class Mic : StudioAudioSource {
        lateinit var done: (CapturedAudio) -> Unit
        override fun start(onLevel: (Float, Long) -> Unit, onComplete: (CapturedAudio) -> Unit, onError: (String) -> Unit) { done = onComplete }
        override fun stop() {}
        override fun cancel() {}
    }
    private val mic = Mic()
    private fun controller(
        provider: () -> StudioRoute = { StudioRoute.capture(c) },
        language: (String, FlowRun?) -> StudioRoute = { l, run -> StudioRoute.capture(c, language = l, run = run) },
        speech: StudioSpeechProcessor = RoutedSpeech(c),
    ) = main.own(StudioController(c, history, { mic }, speech, provider, { true }, languageRoute = language, bookkeeping = Dispatchers.Unconfined))

    /** Forget in the middle of the next read of a key, which has already taken the stored text. */
    private fun forgetAtNextKeyRead() {
        var armed = true
        FakeAndroidKeyStore.failGetKey = { if (armed) { armed = false; forget() }; false }
    }
    private fun TestScope.until(what: String, test: () -> Boolean) {
        val end = System.nanoTime() + 20_000_000_000L
        while (System.nanoTime() < end) { runCurrent(); if (test()) return; Thread.yield() }
        fail(what)
    }
    private fun TestScope.settle(it: StudioController) = until("still processing: ${it.state.value.message}") { it.state.value.phase != StudioPhase.PROCESSING }
    private fun take() = CapturedAudio(TestPcm.speech1s(), temporary = true)

    /** A private take on the paired server, stopped by Forget while its request waits. */
    private fun TestScope.stopped(it: StudioController) {
        onRequest = { forgetMidRequest(); ok().setSocketPolicy(SocketPolicy.NO_RESPONSE) }
        it.privateSession(true); it.start(); mic.done(take()); settle(it)
        assertTrue(forgotten.await(10, TimeUnit.SECONDS))
        assertEquals(standing(it), Problems.SERVER_FORGOTTEN, it.state.value.message)
        assertTrue(standing(it), it.state.value.retry)
        // The stopped run is over, so it cannot write over the run that Retry starts.
        assertTrue(standing(it), it.processingJobForTest()?.isCompleted == true)
        onRequest = { ok() }
    }
    /** The take became words; if not, the failure says where it stands. */
    private fun assertWords(it: StudioController) = assertEquals(standing(it), "ok", it.state.value.text?.text)
    private fun standing(it: StudioController) = it.state.value.let { s ->
        "phase=${s.phase} message=${s.message} retry=${s.retry} failure=${s.failure} seen=${seen.toList()} others=${others.toList()} " +
            "read=${server.requestCount} forgetMark=${PairedForgets.mark()} gateHeld=${LabelGate.holding()} job=${it.processingJobForTest()}"
    }
    private fun notice(vararg steps: String) = c.getString(R.string.studio_retry_now_uses, steps.joinToString(", "))
    private fun TestScope.toldFirst(it: StudioController, vararg steps: String) {
        it.retry(); settle(it)
        assertEquals(standing(it), notice(*steps), it.state.value.message)
        assertEquals(standing(it), StudioPhase.ERROR, it.state.value.phase)
        assertTrue(standing(it), it.state.value.retry)
    }

    @Test fun `a private take stopped by Forget names the next service, and the second Retry turns it into words`() = runTest(dispatcher) {
        second(); flow(paired, next)
        val controller = controller(); stopped(controller)
        toldFirst(controller, "Conn b")
        assertEquals("nothing is sent by the first tap", emptyList<String>(), others.toList())
        controller.retry(); settle(controller)
        assertWords(controller)
        assertEquals(1, others.size); assertEquals(1, seen.size)
        assertTrue(controller.state.value.privateResult)
    }

    @Test fun `after the same server is paired again the take can still be turned into words`() = runTest(dispatcher) {
        flow(paired)
        val controller = controller(); stopped(controller)
        pair("old-token"); flow(paired)
        toldFirst(controller, "GPU")
        assertEquals(1, seen.size)
        controller.retry(); settle(controller)
        assertWords(controller)
        assertEquals(2, seen.size)
    }

    @Test fun `with no step left Retry says to choose one and stays`() = runTest(dispatcher) {
        flow(paired)
        val controller = controller(); stopped(controller)
        controller.retry(); settle(controller)
        assertEquals(c.getString(R.string.l10n_fin_a_choose_speech), controller.state.value.message)
        assertTrue(controller.state.value.retry)
        second(); flow(next)
        toldFirst(controller, "Conn b")
        controller.retry(); settle(controller)
        assertWords(controller)
    }

    @Test fun `a step that sits out private takes is never given the take`() = runTest(dispatcher) {
        second(); flow(paired, next.copy(skipInPrivate = true))
        val controller = controller(); stopped(controller)
        repeat(2) { controller.retry(); settle(controller) }
        assertEquals(emptyList<String>(), others.toList())
        assertTrue(controller.state.value.retry)
    }

    /** Words are spoken in the language picked during the take, so the route is captured again at Stop. */
    private fun TestScope.flippedTake(it: StudioController, beforeStop: () -> Unit) {
        it.start(); it.setLanguage("ta"); beforeStop(); mic.done(take()); settle(it)
    }
    private fun cloudPolishingBehind() {
        PolishFlows.save(c, PolishFlow(1, true, listOf(FlowStep(PAIRED_SERVER_ID, addedAt = 1, id = "c-p"), FlowStep("b", addedAt = 1, id = "c-b", model = "model-b"))))
    }
    private fun polishRequests() = others.filter { "chat" in it }

    @Test fun `a language flip after Forget does not move polishing to the next step`() = runTest(dispatcher) {
        assertTrue(LanguagePair.setPair(c, "en", "ta"))
        second(); flow(next); cloudPolishingBehind()
        val controller = controller()
        flippedTake(controller) { forget() }
        assertWords(controller)
        assertEquals("none", controller.state.value.text?.cleanupOutcome)
        assertEquals(emptyList<String>(), polishRequests())
    }

    @Test fun `a stop at the end of a flipped recording names the next service, and Retry leaves polishing out`() = runTest(dispatcher) {
        assertTrue(LanguagePair.setPair(c, "en", "ta"))
        second(); flow(paired, next); cloudPolishingBehind()
        val controller = controller()
        flippedTake(controller) { forget() }
        assertEquals(Problems.SERVER_FORGOTTEN, controller.state.value.message)
        assertEquals(emptyList<String>(), others.toList())
        toldFirst(controller, "Conn b")
        assertEquals(emptyList<String>(), others.toList())
        controller.retry(); settle(controller)
        assertWords(controller)
        assertEquals(emptyList<String>(), polishRequests())
    }

    @Test fun `a recording from Notes stopped by Forget is not polished by the next step`() = runTest(dispatcher) {
        second(); flow(paired, next); cloudPolishingBehind()
        VoiceRecordingStore.resetForTest()
        val store = VoiceRecordingStore.get(c)
        val id = UUID.randomUUID().toString()
        store.create(id, 16000); store.append(id, TestPcm.speech1s())
        val record = store.modify(id) { it.copy(status = "saved") }
        val controller = controller()
        onRequest = { r ->
            if (r.path!!.endsWith("/capabilities")) MockResponse().setBody(oldCaps)
            else { forgetMidRequest(); ok().setSocketPolicy(SocketPolicy.NO_RESPONSE) }
        }
        controller.recover(record)
        until("never stopped") { controller.state.value.phase == StudioPhase.ERROR }
        // The request is cancelled before the connection is gone: wait for the whole of Forget.
        assertTrue(forgotten.await(10, TimeUnit.SECONDS))
        assertEquals(Problems.SERVER_FORGOTTEN, controller.state.value.message)
        toldFirst(controller, "Conn b")
        controller.retry(); settle(controller)
        assertWords(controller)
        assertEquals(emptyList<String>(), polishRequests())
        VoiceRecordingStore.resetForTest()
    }

    private fun savedRecording(): VoiceRecording {
        val store = VoiceRecordingStore.get(c)
        val id = UUID.randomUUID().toString()
        store.create(id, 16000); store.append(id, TestPcm.speech1s())
        return store.modify(id) { it.copy(status = "saved") }
    }

    @Test fun `Forget while a recording from Notes is still being looked up keeps its words from the next step`() = runTest(dispatcher) {
        second(); flow(paired, next); cloudPolishingBehind()
        VoiceRecordingStore.resetForTest()
        // The real path: the source is read off the main thread, and nothing starts until the main thread runs again.
        StudioSeams.sourceReadOffMain = true
        val controller = controller()
        controller.recover(savedRecording())
        // The route is captured; the read of where the recording came from has not answered yet.
        forget()
        until("never stopped") { controller.state.value.phase == StudioPhase.ERROR }
        toldFirst(controller, "Conn b")
        controller.retry(); settle(controller)
        assertWords(controller)
        assertEquals(emptyList<String>(), polishRequests())
        VoiceRecordingStore.resetForTest()
    }

    @Test fun `Retry after a route could not be captured at Stop leaves polishing out`() = runTest(dispatcher) {
        assertTrue(LanguagePair.setPair(c, "en", "ta"))
        second(); flow(next); cloudPolishingBehind()
        var calls = 0
        val controller = controller(language = { l, run -> if (++calls == 2) error("no route") else StudioRoute.capture(c, language = l, run = run) })
        flippedTake(controller) { forget() }
        assertEquals(StudioPhase.ERROR, controller.state.value.phase)
        controller.retry(); settle(controller)
        assertWords(controller)
        assertEquals(emptyList<String>(), polishRequests())
    }

    @Test fun `Retry of a take that waited for a phone model leaves polishing out`() = runTest(dispatcher) {
        second(); flow(next); cloudPolishingBehind()
        var calls = 0
        val controller = controller(provider = { if (++calls == 2) throw ModelUnavailable(Problems.MODEL_MISSING) else StudioRoute.capture(c) })
        controller.start(); PhoneOnly.set(c, true); mic.done(take()); settle(controller)
        assertEquals(StudioPhase.ERROR, controller.state.value.phase)
        forget(); PhoneOnly.set(c, false)
        controller.retry(); settle(controller)
        assertWords(controller)
        assertEquals(emptyList<String>(), polishRequests())
    }

    @Test fun `Forget while a dictation reads the token does not move the take to the next step`() = runTest(dispatcher) {
        second(); flow(paired, next)
        val controller = controller()
        forgetAtNextKeyRead()
        controller.start(); mic.done(take()); settle(controller)
        assertNull(Connections.get(c, PAIRED_SERVER_ID))
        assertEquals(Problems.SERVER_FORGOTTEN, controller.state.value.message)
        assertEquals(emptyList<String>(), others.toList())
    }

    @Test fun `Forget while a shared file that stays off the cloud reads the token stops it`() {
        val gate = object : ShareGate {
            override fun takeActive() = false
            override fun holdServer(ms: Long) {}
            override fun releaseServer(answered: Boolean) {}
        }
        forgetAtNextKeyRead()
        val route = ShareRoutes.create(c, ShareJob("j", ShareDestination.NO_CLOUD, "en", 1), gate)!!
        assertNull(Connections.get(c, PAIRED_SERVER_ID))
        val result = runBlocking { route.piece(TestPcm.speech1s(), 0) }
        assertEquals(ShareFailure.ROUTE_FORGOTTEN, (result as PieceResult.Failed).code)
    }

    @Test fun `Forget while Themes reads the token leaves its run stopped after pairing again`() {
        forgetAtNextKeyRead()
        val route = LabelRoute.capture(c)!!
        assertNull(Connections.get(c, PAIRED_SERVER_ID))
        pair("old-token")
        assertNotEquals(true, runBlocking { LabelsClient(route).available() })
        assertEquals(emptyList<String>(), seen.toList())
    }

    @Test fun `an address changed under the same name is named again before anything is sent`() = runTest(dispatcher) {
        second(); flow(paired, next)
        val controller = controller(); stopped(controller)
        toldFirst(controller, "Conn b")
        val moved = MockWebServer()
        val there = Collections.synchronizedList(mutableListOf<String>())
        moved.dispatcher = answers(there) { ok() }; moved.start()
        try {
            Connections.save(c, Connection("b", "Conn b", ConnectionKind.OPENAI_COMPATIBLE, moved.url("/v1").toString(), allowHttp = true), "other-key")
            flow(next)
            toldFirst(controller, "Conn b")
            assertEquals(emptyList<String>(), there.toList())
            controller.retry(); settle(controller)
            assertWords(controller)
            assertEquals(1, there.size)
        } finally { moved.shutdown() }
    }

    @Test fun `Transcribe again on the server, stopped by Forget, goes on with the flow after naming it`() = runTest(dispatcher) {
        second(); flow(paired, next)
        VoiceRecordingStore.resetForTest()
        val controller = controller()
        onRequest = { forgetMidRequest(); ok().setSocketPolicy(SocketPolicy.NO_RESPONSE) }
        controller.recover(savedRecording(), RouteOverride(SpeechChoice(PAIRED_SERVER_ID, "m", null), PolishChoice.Off))
        until("never stopped") { controller.state.value.phase == StudioPhase.ERROR }
        // The request is cancelled before the connection is gone: wait for the whole of Forget.
        assertTrue(forgotten.await(10, TimeUnit.SECONDS))
        onRequest = { ok() }
        toldFirst(controller, "Conn b")
        controller.retry(); settle(controller)
        assertWords(controller)
        VoiceRecordingStore.resetForTest()
    }

    /** After a take that ended on "choose a speech step", the next take says the same words for a reason that has nothing to do with Forget. */
    private fun TestScope.saysTheSameWords(begin: (StudioController) -> Unit) {
        flow(paired)
        var fail = false
        val routed = RoutedSpeech(c)
        val controller = controller(speech = StudioSpeechProcessor { audio, route ->
            if (fail) { fail = false; throw UserFacing(c.getString(R.string.l10n_fin_a_choose_speech)) }
            routed.transcribe(audio, route)
        })
        stopped(controller)
        controller.retry(); settle(controller)
        assertEquals(c.getString(R.string.l10n_fin_a_choose_speech), controller.state.value.message)
        controller.cancel(); controller.privateSession(false)
        second(); flow(next)
        fail = true
        begin(controller); settle(controller)
        assertEquals(c.getString(R.string.l10n_fin_a_choose_speech), controller.state.value.message)
        controller.retry(); settle(controller)
        assertWords(controller)
    }

    @Test fun `a new take forgets what an earlier one was told`() = runTest(dispatcher) {
        saysTheSameWords { it.start(); mic.done(take()) }
    }

    @Test fun `a recording from Notes forgets what an earlier take was told`() = runTest(dispatcher) {
        VoiceRecordingStore.resetForTest()
        saysTheSameWords { it.recover(savedRecording()) }
        VoiceRecordingStore.resetForTest()
    }

    private val longNote = "Some words about the garden and the fence that we want to paint before the rain comes back next week"
    private fun serverPolishes() = PolishFlows.save(c, PolishFlow(1, true, listOf(FlowStep(PAIRED_SERVER_ID, addedAt = 1, id = "c-p"))))
    private fun suggested(route: DictationCleanupRoute) = runBlocking { TitleSuggester(c).suggest(route, longNote, "en") }

    @Test fun `a title route from before Forget sends nothing after the address and token are tested again`() {
        serverPolishes()
        val route = CleanupRouting.capture(c)!!
        forget()
        PairedForgets.allow(address, "old-token")
        suggested(route)
        assertEquals(emptyList<String>(), seen.toList())
    }

    @Test fun `Forget while the title button reads the token leaves its route stopped`() {
        forgetAtNextKeyRead()
        val route = (TitleButtonRoute.capture(c) as TitleButtonRoute.Ready).route
        assertNull(Connections.get(c, PAIRED_SERVER_ID))
        PairedForgets.allow(address, "old-token")
        suggested(route)
        assertEquals(emptyList<String>(), seen.toList())
    }

    private fun job(id: String, state: ShareState, pieces: Int) =
        assertTrue(ShareJobs.get(c).add(ShareJob(id, ShareDestination.FLOW, "en", 1, state, piecesDone = pieces, historyEpoch = 0)))

    @Test fun `Forget pauses every waiting shared file that already has pieces`() {
        job("queued", ShareState.QUEUED, 1); job("fresh", ShareState.STAGED, 0); job("killed", ShareState.RUNNING, 2); job("running", ShareState.RUNNING, 1)
        LiveWork.register("running", LiveKind.SHARE_IMPORT)
        forget()
        val jobs = ShareJobs.get(c)
        for (id in listOf("queued", "killed")) {
            assertEquals(id, ShareState.PAUSED_ASK, jobs.get(id)!!.state); assertEquals(id, ShareFailure.ROUTE_FORGOTTEN, jobs.get(id)!!.failure)
        }
        assertEquals(ShareState.STAGED, jobs.get("fresh")!!.state)
        assertEquals("the running one stops by itself", ShareState.RUNNING, jobs.get("running")!!.state)
    }

    @Test fun `a token that cannot be read makes Forget fail, so it can be tried again`() {
        FakeAndroidKeyStore.failGetKey = { true }
        assertThrows(Exception::class.java) { forget() }
        assertNotNull(Connections.get(c, PAIRED_SERVER_ID))
        FakeAndroidKeyStore.failGetKey = null
        assertEquals("old-token", SecureKeyStorage.profileApiKey(c, PAIRED_SERVER_ID))
        forget()
        assertNull(Connections.get(c, PAIRED_SERVER_ID))
    }

    @Test fun `old copies of the token are cleared, and another key is left alone`() {
        second(); flow(paired)
        // As an install holds them when another step is noted as the selected one: the old copy is still the server's token.
        c.appPrefs().edit().putString("selected_speech_profile", "b").commit()
        SecureKeyStorage.saveServerApiKey(c, "old-token")
        SecureKeyStorage.saveCleanupApiKey(c, "other-key")
        forget()
        assertEquals("", SecureKeyStorage.serverApiKey(c))
        assertEquals("other-key", SecureKeyStorage.cleanupApiKey(c))
    }

    private fun send(header: String?, value: String) = runBlocking {
        val request = okhttp3.Request.Builder().url("${address}v1/anything").apply { header?.let { header(it, value) } }.build()
        TextCall.send(TextCall.client(10), request) is TextResult.Ok
    }

    @Test fun `a forgotten server without a token does not stop requests that carry a key another way`() {
        forget(); pair(""); forget()
        assertFalse(send(null, ""))
        for (header in listOf("x-api-key", "x-goog-api-key", "xi-api-key", "api-subscription-key")) assertTrue(header, send(header, "some-key"))
    }

    @Test fun `spaces around a stored token do not let it through`() {
        PairedForgets.removing(address to " old-token\n") {}
        assertFalse(send("Authorization", "Bearer old-token"))
        PairedForgets.allow(address, "old-token")
        assertTrue(send("Authorization", "Bearer old-token"))
    }

    @Test fun `Test in the connection editor sends again, because the person asked`() {
        forget()
        val typed = Connection("twin", "Twin", ConnectionKind.OPENAI_COMPATIBLE, "${address}v1", allowHttp = true)
        // Saved directly, not through save(), which would lift the block by itself.
        c.appPrefs().edit().putString(Connections.KEY, Connection.encode(Connections.all(c) + typed)).commit()
        SecureKeyStorage.saveProfileApiKey(c, "twin", "old-token")
        compose.setContent { BabbleFlowTheme(false) { ConnectionEditor(compose.activity, typed, null, { _, _ -> }, {}) } }
        compose.onNodeWithText(c.getString(R.string.prv_test_connection)).performScrollTo().performClick()
        compose.waitUntil(10_000) { seen.isNotEmpty() }
    }
}

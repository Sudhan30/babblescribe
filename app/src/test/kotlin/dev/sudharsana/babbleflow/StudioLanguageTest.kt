package dev.sudharsana.babbleflow

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.runCurrent
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.crypto.KeyGenerator

/**
 * The language toggle in the recording controller (design language-toggle section 3): the language chosen when a recording starts, flipped while it
 * runs, frozen when it ends, and carried by the route, the manifest, Retry and recovery. Fake engines and a fake preload stand in for the models.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class StudioLanguageTest {
    private val dispatcher = StandardTestDispatcher()
    @get:Rule val main = MainDispatcherRule(dispatcher)
    private val app get() = RuntimeEnvironment.getApplication()
    private val support by lazy { BilingualTestState(app) }
    private lateinit var repo: TranscriptRepository
    private lateinit var store: VoiceRecordingStore
    private lateinit var privateStore: VoiceRecordingStore
    private lateinit var cipher: HistoryCipher
    private val controllers = mutableListOf<StudioController>()
    private lateinit var ctl: StudioController

    /** Every call of the language route seam, with the run it was given. */
    private val calls = CopyOnWriteArrayList<Pair<String, FlowRun?>>()
    private val processed = CopyOnWriteArrayList<StudioRoute>()
    private var providerCalls = 0
    private val events = CopyOnWriteArrayList<String>()
    /** The model a language uses in the fake route seam. */
    private var modelOf: (String) -> String = { if (it == "ta") ModelFixtures.INDIC_TA else ModelFixtures.PARAKEET_110M }
    private var networkFirst = false

    @Before fun setUp() {
        runCatching { androidx.work.WorkManager.initialize(app, androidx.work.Configuration.Builder().build()) }
        awaitRecognizersGone()
        support.setUp()
        SpeedFlags.preload = true
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        cipher = AesHistoryCipher { key }
        repo = TranscriptRepository(app, TranscriptStore(TranscriptDatabase(app, "lang-${UUID.randomUUID()}.db"), cipher))
        store = VoiceRecordingStore.createForTest(File(app.cacheDir, "lang-${UUID.randomUUID()}"), cipher)
        privateStore = VoiceRecordingStore(File(app.cacheDir, "lang-private-${UUID.randomUUID()}"), cipher)
        assertTrue(LanguagePair.setPair(app, "en", "ta"))
    }

    @After fun tearDown() {
        controllers.forEach { it.close() }
        VoiceRecordingStore.resetForTest(); store.root.deleteRecursively(); privateStore.root.deleteRecursively()
        support.tearDown()
        awaitRecognizersGone()
    }

    private fun waitUntil(what: String, test: () -> Boolean) {
        val deadline = System.nanoTime() + 20_000_000_000L
        while (System.nanoTime() < deadline) { if (test()) return; Thread.sleep(5) }
        fail(what)
    }

    private fun TestScope.settle(c: StudioController = ctl, until: (StudioState) -> Boolean = { it.phase != StudioPhase.PROCESSING }) {
        waitUntil("did not settle: ${c.state.value.phase} ${c.state.value.message}") { runCurrent(); until(c.state.value) }
    }

    private inner class Mic(private val into: VoiceRecordingStore? = null, private val temporary: Boolean = false) : StudioAudioSource {
        var done: ((CapturedAudio) -> Unit)? = null
        var id = ""
        override fun start(onLevel: (Float, Long) -> Unit, onComplete: (CapturedAudio) -> Unit, onError: (String) -> Unit) {
            done = onComplete; id = ctl.state.value.sessionId
            into?.let { it.create(id, 16000); it.append(id, TestPcm.speech1s()) }
        }
        override fun stop() {}
        override fun cancel() {}
        fun finish(pcm: ByteArray = TestPcm.speech1s()) {
            val data = into?.let { s ->
                val record = s.modify(id) { it.copy(status = "saved") }
                CapturedAudio(recording = record, store = s, temporary = temporary)
            } ?: CapturedAudio(pcm)
            done!!(data)
        }
    }

    private fun phoneStep(model: String, id: String = "p", step: FlowStep = FlowStep(PHONE_TARGET, addedAt = 0, id = id)) =
        RouteStep(step, "This phone", model, PhoneEngine(app, model))

    /** The route the fake seam builds for [language]: one phone step with that language's model, or a cloud step first when [networkFirst] and Phone only is off. */
    private fun routeFor(language: String, run: FlowRun?): StudioRoute {
        val steps = buildList {
            if (networkFirst && !PhoneOnly.isOn()) add(RouteStep(FlowStep("cloud", skipInPrivate = true, addedAt = 1, id = "c"), "Cloud", "whisper", cloudEngine))
            add(phoneStep(modelOf(language)))
        }
        return StudioRoute(false, modelOf(language), "This phone", languages = setOf(language), steps = steps, run = run ?: FlowRun(), pairLanguage = language)
    }
    private val cloudEngine = FakeEngine(EngineNetwork.CLOUD) { SpeechOutcome.Text("cloud words", null) }
    private fun plainRoute() = StudioRoute(false, "m", "This phone", run = FlowRun(), steps = buildList {
        if (networkFirst && !PhoneOnly.isOn()) add(RouteStep(FlowStep("cloud", addedAt = 1, id = "c"), "Cloud", "whisper", cloudEngine))
        add(phoneStep(ModelFixtures.PARAKEET_110M))
    })

    private val recorder = StudioSpeechProcessor { _, route -> processed += route; events += "transcribe"; StudioText("hello world", language = null) }
    /** Like [recorder], but only once the run's own load has finished, so the events are ordered by what happened and not by thread timing. */
    private val afterRunLoad = StudioSpeechProcessor { a, route ->
        runBlocking { assertTrue("the run holds a recognizer and its load finished", a.recognizer?.awaitLoaded() == true) }
        processed += route; events += "transcribe"; StudioText("hello world", language = null)
    }

    private fun controller(
        mic: Mic = Mic(), speech: StudioSpeechProcessor = recorder, useFakeRoutes: Boolean = true,
        languageRoute: ((String, FlowRun?) -> StudioRoute)? = null,
        languageOverrideRoute: ((RouteOverride, String) -> StudioRoute)? = null,
        overrideRoute: (RouteOverride) -> StudioRoute = { plainRoute() },
        loader: (RecognizerKey, Int) -> AutoCloseable? = { _, _ -> AutoCloseable {} }, lowMemory: Boolean = true,
        cleaner: DictationCleaner? = null, recordings: VoiceRecordingStore = store,
        provider: (() -> StudioRoute)? = null,
    ): StudioController {
        val fake = languageRoute ?: { language, run -> calls += language to run; routeFor(language, run) }
        val base = StudioController(
            app, repo, { mic }, speech, provider ?: { providerCalls++; plainRoute() }, { true }, cleaner ?: AndroidDictationCleaner(app),
            overrideRoute = overrideRoute, recordings = { recordings }, recognizerLoader = loader, lowMemory = { lowMemory },
            languageRoute = if (useFakeRoutes) fake else { l, r -> StudioRoute.capture(app, language = l, run = r) },
            languageOverrideRoute = languageOverrideRoute ?: { o, l -> StudioRoute.capture(app, o, language = l) },
        )
        return main.own(base).also { controllers += it; ctl = it }
    }

    // ---- the flip ---------------------------------------------------------------------------------------------------------------

    @Test fun `an idle flip is used by start and consumed`() = runTest(dispatcher) {
        val c = controller()
        c.setLanguage("ta")
        assertEquals("ta", c.state.value.nextLanguage)
        c.start()
        assertEquals(listOf("ta"), calls.map { it.first })
        val s = c.state.value
        assertEquals("ta", s.takeLanguage); assertEquals("ta", s.startLanguage); assertNull(s.nextLanguage)
        c.cancel()
    }

    @Test fun `Language 1 starts the very first recording and the last used starts the next`() = runTest(dispatcher) {
        val mic = Mic(); val c = controller(mic)
        c.start(); assertEquals("en", c.state.value.takeLanguage)
        c.setLanguage("ta"); mic.finish(); settle()
        assertEquals(StudioPhase.READY, c.state.value.phase)
        assertEquals("ta", LanguagePair.current(app)!!.last)
        c.start(); assertEquals("ta", c.state.value.takeLanguage)
        assertEquals(listOf("en", "ta", "ta"), calls.map { it.first })   // start, end of the first take, start of the second
        c.cancel()
    }

    @Test fun `setLanguage in each phase`() = runTest(dispatcher) {
        val gate = CompletableDeferred<StudioText>(); val mic = Mic()
        val c = controller(mic, speech = StudioSpeechProcessor { _, _ -> gate.await() })
        c.setLanguage("fr"); assertNull(c.state.value.nextLanguage)                      // not in the pair
        c.setLanguage("ta"); assertEquals("ta", c.state.value.nextLanguage)              // IDLE
        c.start()
        c.setLanguage("en")                                                              // RECORDING: this recording
        assertEquals("en", c.state.value.takeLanguage); assertTrue(c.state.value.flipNoticeShown); assertNull(c.state.value.nextLanguage)
        c.setLanguage("ta", forNext = true)                                              // a hold: the next recording
        assertEquals("en", c.state.value.takeLanguage); assertEquals("ta", c.state.value.nextLanguage)
        mic.finish(); runCurrent()
        waitUntil("processing") { runCurrent(); c.state.value.phase == StudioPhase.PROCESSING && processed.isEmpty() && calls.size >= 2 }
        val before = c.state.value
        c.setLanguage("en"); c.setLanguage("en", forNext = true)                         // PROCESSING: refused
        assertEquals(before, c.state.value)
        gate.complete(StudioText("done")); settle()
        assertEquals(StudioPhase.READY, c.state.value.phase)
        c.setLanguage("en"); assertEquals("en", c.state.value.nextLanguage)              // READY
    }

    @Test fun `a flip to the language already shown does not count as a flip for the notice`() = runTest(dispatcher) {
        val c = controller(); c.start()
        c.setLanguage("en"); assertFalse(c.state.value.flipNoticeShown)
        c.setLanguage("ta"); assertTrue(c.state.value.flipNoticeShown)
        c.cancel()
    }

    @Test fun `the ending freezes the language, and a cancel leaves the last used alone`() = runTest(dispatcher) {
        val mic = Mic(); val c = controller(mic)
        c.start(); c.setLanguage("ta"); c.cancel()
        assertEquals("en", LanguagePair.current(app)!!.last)
        assertEquals(StudioPhase.IDLE, c.state.value.phase); assertNull(c.state.value.takeLanguage)
        c.start(); c.setLanguage("ta"); mic.finish(); settle()
        assertEquals(setOf("ta"), processed.single().languages); assertEquals("ta", processed.single().pairLanguage)
        assertEquals("ta", c.state.value.takeLanguage)      // the result screen shows the frozen language
        assertEquals("ta", LanguagePair.current(app)!!.last)
    }

    // ---- the route at the end ---------------------------------------------------------------------------------------------------

    @Test fun `the same language at the end keeps the start route and captures nothing again`() = runTest(dispatcher) {
        val mic = Mic(); val c = controller(mic)
        c.start(); mic.finish(); settle()
        assertEquals(1, calls.size)
        assertSame(processed.single().run, calls.single().second ?: processed.single().run)
        assertEquals("en", processed.single().pairLanguage)
        assertEquals(0, providerCalls)
    }

    @Test fun `a changed language captures once more with a throwaway run and keeps the start run`() = runTest(dispatcher) {
        val mic = Mic(); val c = controller(mic)
        c.start(); val startRun = ctl.let { calls.first().second }
        c.setLanguage("ta"); mic.finish(); settle()
        assertEquals(listOf("en", "ta"), calls.map { it.first })
        val endRun = calls[1].second
        assertNotNull(endRun)
        val route = processed.single()
        // The note's trace keeps the start run, so setup rows are written once.
        assertNotSame(endRun, route.run); assertEquals("ta", route.pairLanguage); assertEquals(setOf("ta"), route.languages)
        assertNull(startRun)    // the start capture made its own run
    }

    @Test fun `a route capture failure at the end gives a setup error with the audio kept and Retry offered`() = runTest(dispatcher) {
        val mic = Mic(store)
        val c = controller(mic, languageRoute = { language, run -> calls += language to run; if (calls.size >= 2) error("The connection was removed") else routeFor(language, run) })
        c.start(); c.setLanguage("ta"); mic.finish(); settle()
        val s = c.state.value
        assertEquals(StudioPhase.ERROR, s.phase); assertEquals(StudioFault.NOT_CONFIGURED, s.failure?.fault)
        assertEquals("Choose your speech connection first", s.message)
        assertTrue(s.retry); assertTrue(processed.isEmpty())
        assertEquals("saved", store.get(mic.id).status)       // the audio is kept
    }

    @Test fun `Retry after a failed capture at the end processes the frozen language, never the start route`() = runTest(dispatcher) {
        val mic = Mic(store)
        val c = controller(mic, languageRoute = { language, run -> calls += language to run; if (calls.size == 2) error("The connection was removed") else routeFor(language, run) })
        c.start(); c.setLanguage("ta"); mic.finish(); settle()
        assertEquals(StudioFault.NOT_CONFIGURED, c.state.value.failure?.fault); assertTrue(c.state.value.retry)
        // The frozen language is already in the recording, so recovery from Recordings uses it too.
        waitUntil("frozen language stored") { runCatching { store.get(mic.id).language }.getOrNull() == "ta" }
        c.retry(); settle()
        assertEquals(StudioPhase.READY, c.state.value.phase)
        // Mutation check: reusing the start route would process an "en" route here.
        assertEquals(listOf("ta"), processed.map { it.pairLanguage }); assertEquals(setOf("ta"), processed.single().languages)
    }

    @Test fun `a temporary take whose frozen language route is still missing keeps Retry`() = runTest(dispatcher) {
        val mic = Mic(store, temporary = true)
        val c = controller(mic, languageRoute = { language, run -> calls += language to run; if (calls.size >= 2) error("The connection was removed") else routeFor(language, run) })
        c.start(); c.setLanguage("ta"); mic.finish(); settle()
        c.retry(); runCurrent()
        assertEquals(app.getString(R.string.studio_settings_changed_retry), c.state.value.message)
        assertTrue(c.state.value.retry); assertTrue(processed.isEmpty())
        assertEquals(TakeHold.TEMPORARY_AUDIO, c.takeHeldFor(SURFACE_OVERLAY))
    }

    @Test fun `an immediate Cancel after the end cannot leave the start language stored`() = runTest(dispatcher) {
        val mic = Mic(store); val c = controller(mic)
        c.start(); c.setLanguage("ta")
        waitUntil("the start language is stored") { runCatching { store.get(mic.id).language }.getOrNull() == "en" }
        mic.finish(); runCurrent(); c.cancel()
        waitUntil("the frozen language is stored") { runCatching { store.get(mic.id).language }.getOrNull() == "ta" }
    }

    @Test fun `Phone only switched on mid recording with the end capture failing ends safe, nothing goes to the cloud`() = runTest(dispatcher) {
        networkFirst = true
        val phoneEngine = FakeEngine(EngineNetwork.NONE) { SpeechOutcome.Text("local words", null) }
        val mic = Mic(); var n = 0
        val c = controller(mic, speech = RoutedSpeech(app, FlowExecutor()), languageRoute = { language, run ->
            calls += language to run
            if (++n == 2) error("The connection was removed")
            routeFor(language, run).let { r -> r.copy(steps = r.steps.dropLast(1) + RouteStep(FlowStep(PHONE_TARGET, addedAt = 0, id = "p"), "This phone", "m", phoneEngine)) }
        })
        c.start(); PhoneOnly.set(app, true); mic.finish(); settle()
        assertEquals(StudioFault.NOT_CONFIGURED, c.state.value.failure?.fault)
        assertEquals(0, cloudEngine.calls)
        c.retry(); settle()
        // Retry either refuses or runs on this phone only, never on the cloud step the take started with.
        assertEquals(0, cloudEngine.calls)
        if (c.state.value.phase == StudioPhase.READY) assertEquals("local words", c.state.value.text?.text)
    }

    @Test fun `Retry after a failed capture closes the held model before the next one loads`() = runTest(dispatcher) {
        val mic = Mic()
        val c = controller(mic, lowMemory = false,
            languageRoute = { language, run -> calls += language to run; if (calls.size == 2) error("The connection was removed") else routeFor(language, run) },
            loader = { key, _ -> events += "load:${key.model}"; AutoCloseable { events += "close:${key.model}" } })
        c.start(); waitUntil("preload") { events.contains("load:${ModelFixtures.PARAKEET_110M}") }
        c.setLanguage("ta"); mic.finish(); settle()
        assertEquals(StudioFault.NOT_CONFIGURED, c.state.value.failure?.fault)
        assertFalse("the failed capture closed nothing yet", events.contains("close:${ModelFixtures.PARAKEET_110M}"))
        c.retry(); settle()
        assertEquals(StudioPhase.READY, c.state.value.phase)
        val e = events.toList()
        assertTrue(e.toString(), e.indexOf("close:${ModelFixtures.PARAKEET_110M}") in 0 until e.indexOf("transcribe"))
        assertEquals("ta", processed.single().pairLanguage)
    }

    @Test fun `Retry after a failed capture loads the new model once for the run, after the held one is gone`() = runTest(dispatcher) {
        val mic = Mic()
        val c = controller(mic, speech = afterRunLoad, lowMemory = false,
            languageRoute = { language, run -> calls += language to run; if (calls.size == 2) error("The connection was removed") else routeFor(language, run) },
            loader = { key, _ -> events += "load:${key.model}"; AutoCloseable { events += "close:${key.model}" } })
        c.start(); waitUntil("preload") { events.contains("load:${ModelFixtures.PARAKEET_110M}") }
        c.setLanguage("ta"); mic.finish(); settle()
        assertEquals(StudioFault.NOT_CONFIGURED, c.state.value.failure?.fault)
        // Retry closes the held model of the other language: the closed holder is no holder, so the run loads the model of the frozen language itself.
        c.retry(); settle()
        assertEquals(StudioPhase.READY, c.state.value.phase)
        val e = events.toList()
        assertTrue(e.toString(), e.indexOf("close:${ModelFixtures.PARAKEET_110M}") in 0 until e.indexOf("load:${ModelFixtures.INDIC_TA}"))
        assertEquals(e.toString(), 1, e.count { it == "load:${ModelFixtures.INDIC_TA}" })
        assertTrue(e.toString(), e.indexOf("load:${ModelFixtures.INDIC_TA}") < e.indexOf("transcribe"))
    }

    @Test fun `Retry for a phone model that arrived after Phone only loads it once for the run, after the held one is gone`() = runTest(dispatcher) {
        BilingualFlags.feature = false; LanguagePair.refresh()
        var modelInstalled = false
        val first = StudioRoute(false, ModelFixtures.INDIC_TA, "This phone", run = FlowRun(), steps = listOf(
            phoneStep(ModelFixtures.INDIC_TA), RouteStep(FlowStep("cloud", addedAt = 1, id = "c"), "Cloud", "whisper", cloudEngine)))
        val mic = Mic(); val c = controller(mic, speech = afterRunLoad, lowMemory = false, provider = {
            if (PhoneOnly.isOn()) { if (!modelInstalled) throw ModelUnavailable(PhoneOnly.NO_MODEL); plainRoute() } else first
        }, loader = { key, _ -> events += "load:${key.model}"; AutoCloseable { events += "close:${key.model}" } })
        c.start(); waitUntil("preload") { events.contains("load:${ModelFixtures.INDIC_TA}") }
        PhoneOnly.set(app, true); mic.finish(); settle()
        assertEquals(StudioFault.MODEL_MISSING, c.state.value.failure?.fault)
        modelInstalled = true
        // The held model belongs to another model: Retry closes it, and the run then loads the model of the route it was captured for.
        c.retry(); settle()
        assertEquals(StudioPhase.READY, c.state.value.phase)
        val e = events.toList()
        assertEquals(e.toString(), 1, e.count { it == "load:${ModelFixtures.PARAKEET_110M}" })
        assertTrue(e.toString(), e.indexOf("close:${ModelFixtures.INDIC_TA}") in 0 until e.indexOf("load:${ModelFixtures.PARAKEET_110M}"))
        assertTrue(e.toString(), e.indexOf("load:${ModelFixtures.PARAKEET_110M}") < e.indexOf("transcribe"))
        assertEquals(0, cloudEngine.calls)
    }

    @Test fun `a private take does not change the last used language`() = runTest(dispatcher) {
        val mic = Mic(); val c = controller(mic)
        c.privateSession(true); c.start(); c.setLanguage("ta"); mic.finish(); settle()
        assertEquals("ta", processed.single().pairLanguage)
        assertEquals("en", LanguagePair.current(app)!!.last)
        assertFalse(app.appPrefs().contains(LanguagePair.LAST_KEY))
    }

    @Test fun `a private take with a flip never reaches a skip for private takes step, never polishes in the cloud and writes no history`() = runTest(dispatcher) {
        networkFirst = true
        val phoneEngine = FakeEngine(EngineNetwork.NONE) { SpeechOutcome.Text("tamil words", null) }
        var cleanerCalls = 0
        val cloudCleanup = DictationCleanupRoute(profile = ProviderProfile("or", "OpenRouter", "text", "chat", "https://openrouter.ai/api/v1", "m", allowNoKey = true), key = "k")
        val mic = Mic()
        val c = controller(mic, speech = RoutedSpeech(app, FlowExecutor()), cleaner = DictationCleaner { _, _, _, _, _ -> cleanerCalls++; DictationCleanupResult("x", "cleaned", style = PolishStyles.LIGHT) },
            languageRoute = { language, run ->
                calls += language to run
                routeFor(language, run).let { r -> r.copy(steps = r.steps.dropLast(1) + RouteStep(FlowStep(PHONE_TARGET, addedAt = 0, id = "p"), "This phone", "m", phoneEngine), automaticCleanup = cloudCleanup) }
            })
        c.privateSession(true); c.start(); c.setLanguage("ta"); mic.finish(); settle()
        assertEquals(StudioPhase.READY, c.state.value.phase)
        // Mutation check: without gate() on the route captured at the end, the cloud step runs and this fails.
        assertEquals(0, cloudEngine.calls); assertEquals(1, phoneEngine.calls)
        assertEquals(0, cleanerCalls)
        assertTrue(repo.entries().isEmpty()); assertNull(c.state.value.entryId)
        assertEquals("tamil words", c.state.value.text?.text)
    }

    @Test fun `Phone only turned on during a recording with a flip gives a phone only final route`() = runTest(dispatcher) {
        networkFirst = true
        val mic = Mic(); val c = controller(mic)
        c.start(); assertEquals(listOf("Cloud", "This phone"), processedNames(routeFor("en", null)))
        PhoneOnly.set(app, true)
        c.setLanguage("ta"); mic.finish(); settle()
        assertEquals(listOf("en", "ta"), calls.map { it.first })
        assertTrue(processed.single().steps.none { it.engine.caps.network != EngineNetwork.NONE })
        assertEquals(0, cloudEngine.calls)
    }

    private fun processedNames(route: StudioRoute) = route.steps.map { it.name }

    @Test fun `Phone only turned on during a recording without a flip captures again in the same language`() = runTest(dispatcher) {
        networkFirst = true
        val mic = Mic(); val c = controller(mic)
        c.start(); PhoneOnly.set(app, true); mic.finish(); settle()
        assertEquals(listOf("en", "en"), calls.map { it.first })
        assertTrue(processed.single().steps.none { it.engine.caps.network != EngineNetwork.NONE })
    }

    private fun realFlow(withCloud: Boolean = true) {
        val cloud = ProviderProfile("cloud-a", "Cloud A", "speech", "transcription", "https://api.example-a.com/v1", "whisper-1", allowNoKey = true)
        val steps = buildList {
            if (withCloud) add(FlowStep(app.saveConnection(cloud).id, addedAt = 5, id = "c", model = "whisper-1"))
            add(FlowStep(PHONE_TARGET, addedAt = 0, id = "p"))
        }
        SpeechFlows.save(app, SpeechFlow(2, steps))
    }

    @Test fun `Phone only turned on during a recording without a flip, Tamil with IndicConformer installed, picks IndicConformer`() = runTest(dispatcher) {
        ModelFixtures.install(app, ModelFixtures.PARAKEET_110M); ModelFixtures.install(app, ModelFixtures.INDIC_TA)
        app.appPrefs().edit().putString("model_name", ModelFixtures.PARAKEET_110M).commit()
        realFlow(); LanguagePair.setPair(app, "ta", "en")
        val mic = Mic(); val c = controller(mic, useFakeRoutes = false)
        c.start(); PhoneOnly.set(app, true); mic.finish(); settle()
        val route = processed.single()
        assertEquals("ta", route.pairLanguage)
        assertEquals(listOf(ModelFixtures.INDIC_TA), route.steps.map { (it.engine as PhoneEngine).model })
    }

    @Test fun `Phone only turned on during a recording without a flip, Tamil with only English installed, gives the refusing step`() = runTest(dispatcher) {
        ModelFixtures.install(app, ModelFixtures.PARAKEET_110M)
        app.appPrefs().edit().putString("model_name", ModelFixtures.PARAKEET_110M).commit()
        realFlow(withCloud = true); LanguagePair.setPair(app, "ta", "en")
        // Tamil has no model, so the start route holds the cloud step and the refusing step is only added once Phone only restricts the flow.
        val real = RoutedSpeech(app, FlowExecutor())
        val mic = Mic(); val c = controller(mic, useFakeRoutes = false, speech = StudioSpeechProcessor { audio, route -> processed += route; real.transcribe(audio, route) })
        c.start(); PhoneOnly.set(app, true); mic.finish(); settle()
        assertTrue("the take never ran a phone model", processed.single().steps.single().engine is NoLanguageModelEngine)
        assertEquals(StudioPhase.ERROR, c.state.value.phase)
        assertEquals(FailureKind.NO_LANGUAGE_MODEL, c.state.value.failure?.kind)
    }

    // ---- Retry, recovery and Transcribe again -----------------------------------------------------------------------------------

    @Test fun `Retry after a flip goes ahead, and Retry after the toggle moves still uses the frozen language`() = runTest(dispatcher) {
        var n = 0
        val mic = Mic(); val c = controller(mic, speech = StudioSpeechProcessor { _, route -> processed += route; if (n++ == 0) error("busy") else StudioText("second try") })
        c.start(); c.setLanguage("ta"); mic.finish(); settle()
        assertEquals(StudioPhase.ERROR, c.state.value.phase); assertTrue(c.state.value.retry)
        c.setLanguage("en")        // the toggle moves while the error shows
        assertEquals("en", c.state.value.nextLanguage)
        c.retry(); settle()
        assertEquals(StudioPhase.READY, c.state.value.phase)
        assertEquals("ta", calls.last().first)
        assertEquals(listOf("ta", "ta"), processed.map { it.pairLanguage })
    }

    private fun savedRecording(language: String): VoiceRecording {
        val id = UUID.randomUUID().toString(); store.create(id, 16000); store.append(id, TestPcm.speech1s())
        store.update(store.get(id).copy(status = "complete", language = language)); return store.get(id)
    }

    @Test fun `recover uses the stored language, and Retry after a failure goes ahead in that language`() = runTest(dispatcher) {
        var n = 0
        val c = controller(speech = StudioSpeechProcessor { _, route -> processed += route; if (n++ == 0) error("busy") else StudioText("second try") })
        c.setLanguage("en")     // the toggle shows English
        c.recover(savedRecording("ta")); runCurrent(); settle()
        assertEquals("ta", calls.first().first)
        assertEquals(StudioPhase.ERROR, c.state.value.phase); assertTrue(c.state.value.retry)
        c.retry(); settle()
        assertEquals(StudioPhase.READY, c.state.value.phase)
        assertEquals(listOf("ta", "ta"), calls.map { it.first })      // recover, then the Retry comparison
        assertEquals(listOf("ta", "ta"), processed.map { it.pairLanguage })
    }

    @Test fun `recover with no stored language is today's, and with the pair off ignores a stored one`() = runTest(dispatcher) {
        val c = controller()
        c.recover(savedRecording("")); runCurrent(); settle()
        assertTrue(calls.isEmpty()); assertEquals(1, providerCalls)
        LanguagePair.setOn(app, false)
        c.recover(savedRecording("ta")); runCurrent(); settle()
        assertTrue(calls.isEmpty()); assertEquals(2, providerCalls)
    }

    @Test fun `Transcribe again without a chosen route uses the stored language only while the pair is active`() = runTest(dispatcher) {
        val seen = CopyOnWriteArrayList<String>(); var plain = 0
        val c = controller(languageOverrideRoute = { _, language -> seen += language; routeFor(language, null) }, overrideRoute = { plain++; plainRoute() })
        c.recover(savedRecording("ta"), RouteOverride(null, PolishChoice.Off)); runCurrent(); settle()
        assertEquals(listOf("ta"), seen.toList()); assertEquals(0, plain)
        // A chosen route never uses the pair language.
        c.recover(savedRecording("ta"), RouteOverride(SpeechChoice(PHONE_TARGET, ModelFixtures.PARAKEET_110M, null), PolishChoice.Off)); runCurrent(); settle()
        assertEquals(listOf("ta"), seen.toList()); assertEquals(1, plain)
        LanguagePair.setOn(app, false)
        c.recover(savedRecording("ta"), RouteOverride(null, PolishChoice.Off)); runCurrent(); settle()
        assertEquals(listOf("ta"), seen.toList()); assertEquals(2, plain)
    }

    // ---- nothing happens with the pair off ----------------------------------------------------------------------------------------

    private fun assertToday(c: StudioController, mic: Mic, withStore: Boolean) {
        assertTrue("the language route is never used", calls.isEmpty())
        assertEquals("only the start captured a route", 1, providerCalls)
        assertNull(c.state.value.takeLanguage); assertNull(c.state.value.startLanguage); assertNull(c.state.value.nextLanguage); assertNull(c.state.value.pair)
        assertNull(processed.single().pairLanguage)
        assertFalse("no last used is written", app.appPrefs().contains(LanguagePair.LAST_KEY))
        if (withStore) { Thread.sleep(100); assertEquals("", store.get(mic.id).language) }
    }

    @Test fun `with the feature off every path is today's`() = runTest(dispatcher) {
        app.appPrefs().edit().remove(LanguagePair.LAST_KEY).commit()
        BilingualFlags.feature = false; LanguagePair.refresh()
        val mic = Mic(store); val c = controller(mic)
        c.setLanguage("ta"); assertNull(c.state.value.nextLanguage)
        c.start(); c.setLanguage("ta"); assertNull(c.state.value.takeLanguage)
        mic.finish(); settle()
        assertEquals(StudioPhase.READY, c.state.value.phase)
        assertToday(c, mic, withStore = true)
    }

    @Test fun `with the switch off every path is today's too`() = runTest(dispatcher) {
        app.appPrefs().edit().remove(LanguagePair.LAST_KEY).commit()
        LanguagePair.setOn(app, false)
        val mic = Mic(store); val c = controller(mic)
        c.start(); mic.finish(); settle()
        assertToday(c, mic, withStore = true)
    }

    @Test fun `with the feature off the end of a recording is today's phoneOnlyRefresh and nothing else`() = runTest(dispatcher) {
        BilingualFlags.feature = false; LanguagePair.refresh()
        networkFirst = true
        val mic = Mic(); val c = controller(mic)
        c.start(); PhoneOnly.set(app, true); mic.finish(); settle()
        assertTrue(calls.isEmpty()); assertEquals(2, providerCalls)       // the start capture and today's capture when Phone only was turned on
    }

    @Test fun `Phone only turned on during a recording with no phone model stops with the model prompt and keeps the take`() = runTest(dispatcher) {
        BilingualFlags.feature = false; LanguagePair.refresh()
        networkFirst = true
        var modelInstalled = false
        val mic = Mic(); val c = controller(mic, provider = {
            if (PhoneOnly.isOn() && !modelInstalled) throw ModelUnavailable(PhoneOnly.NO_MODEL)
            plainRoute()
        })
        c.start(); PhoneOnly.set(app, true); mic.finish(); settle()
        val s = c.state.value
        assertEquals(StudioPhase.ERROR, s.phase)
        assertEquals(PhoneOnly.NO_MODEL, s.message)
        assertEquals(StudioFault.MODEL_MISSING, s.failure?.fault)
        assertTrue("the take is kept for Retry", s.retry)
        assertTrue(processed.isEmpty()); assertEquals(0, cloudEngine.calls)
        // Still no model: Retry repeats the prompt and never reaches the connection the take started with.
        c.retry(); settle()
        assertEquals(PhoneOnly.NO_MODEL, c.state.value.message)
        assertEquals(StudioPhase.ERROR, c.state.value.phase)
        assertEquals(0, cloudEngine.calls)
        // Model installed: the kept take runs on this phone only.
        modelInstalled = true
        c.retry(); settle()
        assertEquals(StudioPhase.READY, c.state.value.phase)
        assertTrue(processed.single().steps.none { it.engine.caps.network != EngineNetwork.NONE })
        assertEquals(0, cloudEngine.calls)
    }

    @Test fun `a private take resumed after the phone model arrives has the privacy gate applied and sends nothing to the cloud`() = runTest(dispatcher) {
        BilingualFlags.feature = false; LanguagePair.refresh()
        networkFirst = true
        var modelInstalled = false
        val cloudCleanup = DictationCleanupRoute(profile = ProviderProfile("x", "X", "text", "chat", "https://x.example.com/v1", "m", allowNoKey = true))
        val mic = Mic(); val c = controller(mic, provider = {
            if (PhoneOnly.isOn() && !modelInstalled) throw ModelUnavailable(PhoneOnly.NO_MODEL)
            plainRoute().copy(automaticCleanup = cloudCleanup)
        })
        c.privateSession(true); c.start(); PhoneOnly.set(app, true); mic.finish(); settle()
        assertEquals(StudioFault.MODEL_MISSING, c.state.value.failure?.fault)
        modelInstalled = true
        c.retry(); settle()
        assertEquals(StudioPhase.READY, c.state.value.phase)
        val route = processed.single()
        assertTrue(route.privateTake)
        assertNull("no cloud polishing for a private take", route.automaticCleanup)
        assertTrue(route.steps.none { it.engine.caps.network != EngineNetwork.NONE })
        assertEquals(0, cloudEngine.calls)
    }

    @Test fun `a private take whose route is captured again when Phone only is turned on mid recording is gated`() = runTest(dispatcher) {
        BilingualFlags.feature = false; LanguagePair.refresh()
        networkFirst = true
        val cloudCleanup = DictationCleanupRoute(profile = ProviderProfile("x", "X", "text", "chat", "https://x.example.com/v1", "m", allowNoKey = true))
        val mic = Mic(); val c = controller(mic, provider = { providerCalls++; plainRoute().copy(automaticCleanup = cloudCleanup) })
        c.privateSession(true); c.start(); PhoneOnly.set(app, true); mic.finish(); settle()
        assertEquals(StudioPhase.READY, c.state.value.phase)
        val route = processed.single()
        assertTrue(route.privateTake)
        assertNull("no cloud polishing for a private take", route.automaticCleanup)
        assertTrue(route.steps.none { it.engine.caps.network != EngineNetwork.NONE })
    }

    @Test fun `a failure other than a missing model while capturing again stops the take and never uses the start route`() = runTest(dispatcher) {
        BilingualFlags.feature = false; LanguagePair.refresh()
        networkFirst = true
        val mic = Mic(); val c = controller(mic, provider = {
            if (PhoneOnly.isOn()) error("The connection was removed")
            plainRoute()
        })
        c.start(); PhoneOnly.set(app, true); mic.finish(); settle()
        val s = c.state.value
        assertEquals(StudioPhase.ERROR, s.phase)
        assertEquals(StudioFault.NOT_CONFIGURED, s.failure?.fault)
        assertEquals("The connection was removed", s.message)
        assertTrue("the take is kept for Retry", s.retry)
        assertTrue(processed.isEmpty()); assertEquals(0, cloudEngine.calls)
    }

    @Test fun `with the feature off Retry compares with the usual route`() = runTest(dispatcher) {
        BilingualFlags.feature = false; LanguagePair.refresh()
        var n = 0
        val mic = Mic(); val c = controller(mic, speech = StudioSpeechProcessor { _, _ -> if (n++ == 0) error("busy") else StudioText("ok") })
        c.start(); mic.finish(); settle(); c.retry(); settle()
        assertEquals(StudioPhase.READY, c.state.value.phase)
        assertTrue(calls.isEmpty()); assertEquals(2, providerCalls)
    }

    @Test fun `a pair turned off after a flip gives today's route at the next start`() = runTest(dispatcher) {
        val c = controller()
        c.setLanguage("ta"); assertEquals("ta", c.state.value.nextLanguage)
        LanguagePair.setOn(app, false); runCurrent()
        assertNull(c.state.value.nextLanguage); assertNull(c.state.value.pair)
        c.start()
        assertTrue(calls.isEmpty()); assertEquals(1, providerCalls); assertNull(c.state.value.takeLanguage)
        c.cancel()
    }

    @Test fun `a pair change while idle clears an invalid next language`() = runTest(dispatcher) {
        val c = controller(); runCurrent()
        assertEquals("en", c.state.value.pair?.first)
        c.setLanguage("ta"); assertEquals("ta", c.state.value.nextLanguage)
        LanguagePair.setPair(app, "en", "es"); runCurrent()
        assertNull(c.state.value.nextLanguage); assertEquals("es", c.state.value.pair?.second)
        c.setLanguage("es"); assertEquals("es", c.state.value.nextLanguage)
    }

    @Test fun `a rebuilt state keeps the pair and the next language`() = runTest(dispatcher) {
        val c = controller(); runCurrent()
        c.setLanguage("ta")
        c.cancel()
        assertEquals("ta", c.state.value.nextLanguage); assertNotNull(c.state.value.pair)
    }

    // ---- no phone model for the language ------------------------------------------------------------------------------------------

    private fun TestScope.noModelTake(): StudioController {
        val mic = Mic(store); val c = controller(mic, speech = RoutedSpeech(app, FlowExecutor()), useFakeRoutes = false)
        c.start(); c.setLanguage("ta"); mic.finish(); settle(c)
        lastMic = mic
        return c
    }
    private var lastMic: Mic? = null

    @Test fun `no model for the language keeps the audio and says so in words`() = runTest(dispatcher) {
        ModelFixtures.install(app, ModelFixtures.PARAKEET_110M)
        app.appPrefs().edit().putString("model_name", ModelFixtures.PARAKEET_110M).commit()
        SpeechFlows.save(app, SpeechFlow(2, listOf(FlowStep(PHONE_TARGET, addedAt = 0, id = "p"))))
        val c = noModelTake()
        val s = c.state.value
        assertEquals(StudioPhase.ERROR, s.phase)
        assertEquals(FailureKind.NO_LANGUAGE_MODEL, s.failure?.kind); assertEquals(Delivery.NOT_SENT, s.failure?.delivery)
        assertEquals("No speech model for Tamil is downloaded", s.message)
        assertTrue(s.retry)
        assertEquals("saved", store.get(lastMic!!.id).status)
        assertTrue(store.get(lastMic!!.id).message.contains("original audio is kept"))
        assertEquals("ta", store.get(lastMic!!.id).language)
        assertTrue(repo.entries().isEmpty())
    }

    @Test fun `a phone step whose own model does not cover the language says so when another model does`() = runTest(dispatcher) {
        ModelFixtures.install(app, ModelFixtures.PARAKEET_110M); ModelFixtures.install(app, ModelFixtures.INDIC_TA)
        SpeechFlows.save(app, SpeechFlow(2, listOf(FlowStep(PHONE_TARGET, addedAt = 0, id = "p", model = ModelFixtures.PARAKEET_110M))))
        val c = noModelTake()
        assertEquals(FailureKind.NO_LANGUAGE_MODEL, c.state.value.failure?.kind)
        assertEquals("Your phone step's model does not cover Tamil. Change it in the speech flow.", c.state.value.message)
    }

    @Test fun `the mixed case, a cloud step skipped as private and a phone step skipped for its model, still says it in words`() = runTest(dispatcher) {
        ModelFixtures.install(app, ModelFixtures.PARAKEET_110M)
        val cloud = ProviderProfile("cloud-a", "Cloud A", "speech", "transcription", "https://api.example-a.com/v1", "whisper-1", allowNoKey = true)
        SpeechFlows.save(app, SpeechFlow(2, listOf(
            FlowStep(app.saveConnection(cloud).id, addedAt = 5, id = "c", model = "whisper-1", skipInPrivate = true),
            FlowStep(PHONE_TARGET, addedAt = 0, id = "p", model = ModelFixtures.PARAKEET_110M))))
        val mic = Mic(); val c = controller(mic, speech = RoutedSpeech(app, FlowExecutor()), useFakeRoutes = false)
        c.privateSession(true); c.start(); c.setLanguage("ta"); mic.finish(); settle()
        assertEquals(FailureKind.NO_LANGUAGE_MODEL, c.state.value.failure?.kind)
        assertEquals("No speech model for Tamil is downloaded", c.state.value.message)
    }

    // ---- the stored language ---------------------------------------------------------------------------------------------------------

    @Test fun `the language is written at the start and again at the end, only for a saved recording`() = runTest(dispatcher) {
        val mic = Mic(store); val c = controller(mic)
        c.start()
        waitUntil("the start language is stored") { runCatching { store.get(mic.id).language }.getOrNull() == "en" }
        c.setLanguage("ta"); mic.finish(); settle()
        waitUntil("the frozen language is stored") { runCatching { store.get(mic.id).language }.getOrNull() == "ta" }
    }

    @Test fun `a private take stores no language`() = runTest(dispatcher) {
        val mic = Mic(privateStore, temporary = true); val c = controller(mic)
        c.privateSession(true); c.start(); c.setLanguage("ta"); mic.finish(); settle()
        Thread.sleep(150)
        assertEquals("", runCatching { privateStore.get(mic.id).language }.getOrDefault(""))
        assertTrue(runCatching { store.get(mic.id) }.isFailure)
    }

    @Test fun `an empty capture ends in no speech, with no frozen language and no change of the last used`() = runTest(dispatcher) {
        val mic = Mic(); val c = controller(mic)
        c.start(); c.setLanguage("ta"); mic.done!!(CapturedAudio(ByteArray(0))); settle()
        assertEquals(StudioFault.NO_SPEECH, c.state.value.failure?.fault)
        assertEquals("en", LanguagePair.current(app)!!.last)
        assertEquals(listOf("en"), calls.map { it.first })
    }

    // ---- the model held for the take --------------------------------------------------------------------------------------------------

    @Test fun `a flip between two languages served by one model keeps the recognizer`() = runTest(dispatcher) {
        modelOf = { ModelFixtures.PARAKEET_06B }
        LanguagePair.setPair(app, "en", "es")
        val loads = CopyOnWriteArrayList<String>()
        val mic = Mic(); val c = controller(mic, lowMemory = false, loader = { key, _ -> loads += "load:${key.model}:${key.language}"; AutoCloseable { events += "close" } })
        c.start()
        waitUntil("preload") { loads.isNotEmpty() }
        c.setLanguage("es"); mic.finish(); settle()
        assertEquals(1, loads.size); assertEquals("load:${ModelFixtures.PARAKEET_06B}:", loads.single())     // no language in the key
        assertEquals(listOf("transcribe", "close"), events.toList())      // the recognizer was still held when speech started
        assertNull(c.state.value.loadingLanguage)
    }

    @Test fun `a flip that changes the model waits for the running load and the close before speech starts`() = runTest(dispatcher) {
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        val loaded = CopyOnWriteArrayList<String>()
        var loadingSeen: String? = null
        val mic = Mic()
        val c = controller(mic, lowMemory = false,
            speech = StudioSpeechProcessor { _, route -> loadingSeen = ctl.state.value.loadingLanguage; processed += route; events += "transcribe"; StudioText("hello") },
            loader = { key, _ -> events += "load:${key.model}"; entered.countDown(); release.await(60, TimeUnit.SECONDS); events += "loaded:${key.model}"; AutoCloseable { events += "close:${key.model}" } })
        c.start()
        assertTrue(entered.await(60, TimeUnit.SECONDS))
        c.setLanguage("ta"); mic.finish(); runCurrent()
        waitUntil("the end of the recording reached the wait") { runCurrent(); calls.size >= 2 }
        Thread.sleep(300); runCurrent()
        // Mutation check: without the wait, speech starts here, while the first model is still loading, and this fails.
        assertFalse("speech must not start while the first model is loading: $events", events.contains("transcribe"))
        release.countDown()
        settle()
        val e = events.toList()
        assertTrue(e.toString(), e.indexOf("loaded:${ModelFixtures.PARAKEET_110M}") < e.indexOf("close:${ModelFixtures.PARAKEET_110M}"))
        assertTrue(e.toString(), e.indexOf("close:${ModelFixtures.PARAKEET_110M}") < e.indexOf("transcribe"))
        assertEquals("ta", loadingSeen)       // the status was set while the model changed
        assertNull(c.state.value.loadingLanguage)
        loaded.clear()
    }

    @Test fun `when the first step that can run is not This phone the held model is still closed before speech`() = runTest(dispatcher) {
        networkFirst = false
        val mic = Mic()
        val c = controller(mic, lowMemory = false,
            languageRoute = { language, run ->
                calls += language to run
                if (language == "ta") StudioRoute(false, "w", "Cloud", languages = setOf("ta"), pairLanguage = "ta", run = run ?: FlowRun(),
                    steps = listOf(RouteStep(FlowStep("cloud", addedAt = 1, id = "c"), "Cloud", "whisper", FakeEngine(EngineNetwork.CLOUD) { SpeechOutcome.Text("cloud", null) }), phoneStep(ModelFixtures.INDIC_TA)))
                else routeFor(language, run)
            },
            loader = { key, _ -> events += "load:${key.model}"; AutoCloseable { events += "close:${key.model}" } })
        c.start(); waitUntil("preload") { events.contains("load:${ModelFixtures.PARAKEET_110M}") }
        c.setLanguage("ta"); mic.finish(); settle()
        val e = events.toList()
        assertTrue(e.toString(), e.indexOf("close:${ModelFixtures.PARAKEET_110M}") in 0 until e.indexOf("transcribe"))
        assertNull(c.state.value.loadingLanguage)
    }

    // ---- Q2 fallback: a flipped recording on multilingual Whisper detects the language (item 30) ------------------------------------

    @Test fun `a flipped recording on multilingual Whisper asks for auto, a recording that was not flipped does not`() = runTest(dispatcher) {
        modelOf = { ModelFixtures.WHISPER_BASE }
        val mic = Mic(); val c = controller(mic)
        c.start(); c.setLanguage("ta"); mic.finish(); settle()
        assertEquals("ta", processed.single().pairLanguage); assertTrue(processed.single().flipped)
        processed.clear()
        val mic2 = Mic(); val c2 = controller(mic2)
        c2.start(); mic2.finish(); settle(c2)
        assertFalse("no flip, the language stays forced", processed.single().flipped)
        processed.clear()
        val mic3 = Mic(); val c3 = controller(mic3)
        c3.start(); c3.setLanguage("en"); c3.setLanguage("ta"); mic3.finish(); settle(c3)
        assertFalse("flipped back to the start language", processed.single().flipped)
    }

    @Test fun `a flipped recording is marked flipped whatever the model, and the step decides`() = runTest(dispatcher) {
        val mic = Mic(); val c = controller(mic)               // English Parakeet and IndicConformer: their recognizer config ignores the language
        c.start(); c.setLanguage("ta"); mic.finish(); settle()
        assertTrue(processed.single().flipped)
    }

    @Test fun `a server step fails first and the fallback on-phone multilingual Whisper step runs with auto, never the forced wrong language`() = runBlocking {
        val whisper = ModelFixtures.WHISPER_BASE; val languages = mutableListOf<String>()
        val failing = FakeEngine(EngineNetwork.CLOUD) { SpeechOutcome.Failed(FailureKind.SERVER_ERROR, Delivery.NOT_SENT, note = "down") }
        val phone = PhoneEngine(app, whisper) { _, language, _ -> languages += language; object : SpeechTranscriber {
            override fun transcribeDetailed(samples: FloatArray, sampleRate: Int, wantTimes: Boolean, language: String, cancelled: () -> Boolean) = LocalTranscriber.Recognition("hello", "en")
            override fun close() {}
        } }
        val steps = listOf(RouteStep(FlowStep("cloud", addedAt = 1, id = "c"), "Cloud", "whisper", failing), RouteStep(FlowStep(PHONE_TARGET, addedAt = 0, id = "p"), "This phone", whisper, phone))
        val route = StudioRoute(false, whisper, "This phone", languages = setOf("ta"), steps = steps, run = FlowRun(), pairLanguage = "ta", flipped = true)
        val request = SpeechRequest(TestPcm.speech1s(), route.languages, emptyList(), flipped = route.flipped)
        val out = FlowExecutor().execute(route, steps, FlowRun(), request, 1)
        assertTrue(out is SpeechOutcome.Text); assertEquals(1, failing.calls)
        assertEquals(listOf(""), languages)
        // The same fallback without a flip keeps the forced language.
        languages.clear()
        val plain = route.copy(flipped = false, run = FlowRun())
        FlowExecutor().execute(plain, steps, FlowRun(), SpeechRequest(TestPcm.speech1s(), plain.languages, emptyList()), 1)
        assertEquals(listOf("ta"), languages)
    }

    @Test fun `the held Whisper model is closed and the auto recognizer loads under the empty language`() = runTest(dispatcher) {
        modelOf = { ModelFixtures.WHISPER_BASE }
        val keys = CopyOnWriteArrayList<RecognizerKey>(); val mic = Mic()
        val c = controller(mic, lowMemory = false, loader = { key, _ -> keys += key; AutoCloseable { events += "close:${key.language}" } })
        c.start(); waitUntil("preload") { keys.isNotEmpty() }
        assertEquals("en", keys.first().language)
        c.setLanguage("ta"); mic.finish(); settle()
        assertTrue(processed.single().flipped)
        waitUntil("the auto model loads") { keys.size >= 2 || events.contains("close:en") }
        assertTrue("the first model closed for the flip", events.contains("close:en"))
        assertTrue(keys.drop(1).all { it.language == "" })
    }

    @Test fun `flipped never reaches a request through the private copy unchanged`() {
        val r = SpeechRequest(ByteArray(2), setOf("ta"), emptyList(), flipped = true)
        assertTrue(r.privateOnly().flipped)
        assertFalse(SpeechRequest(ByteArray(2), setOf("ta"), emptyList()).privateOnly().flipped)
    }
}

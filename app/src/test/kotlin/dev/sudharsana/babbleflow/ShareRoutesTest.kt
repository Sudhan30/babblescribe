package dev.sudharsana.babbleflow

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** [NoCloudRoute] and [StickyFlowRoute]: what each one may send, where, and when. Fake engines, a fake gate, a fake clock. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ShareRoutesTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val pcm = ByteArray(32_000)
    private var now = 0L
    private val gate = Gate()

    @Before fun setUp() { now = 0L }

    private class Gate : ShareGate {
        @Volatile var take = false
        val holds = mutableListOf<Long>(); val releases = mutableListOf<Boolean>()
        override fun takeActive() = take
        override fun holdServer(ms: Long) { holds += ms }
        override fun releaseServer(answered: Boolean) { releases += answered }
    }

    private fun piece(route: ShareRoute, index: Int = 0) = runBlocking { route.piece(pcm, index) }
    private fun server(engine: SpeechEngine) = routeStep("server", engine)
    private fun phoneSide(engine: SpeechEngine = FakeEngine(EngineNetwork.NONE) { SpeechOutcome.Text("from the phone", "en") }, opened: () -> Unit = {}) =
        PhoneSide(routeStep("This phone", engine, phone = true)) { opened(); fakeSession() }
    private fun noCloud(server: RouteStep?, phone: PhoneSide?, backoff: Long = 60_000) =
        NoCloudRoute(server, phone, setOf("en"), emptyList(), gate, FlowExecutor(wait = {}), { now }, backoff)
    private val ok = { _: Int -> SpeechOutcome.Text("from the server", "en") }

    @Test fun `both share routes correct with the dictionary they were built with`() {
        val words = listOf("Kavya | Kavia")
        val noCloud = NoCloudRoute(null, phoneSide(), setOf("en"), words, gate)
        val flow = StickyFlowRoute(StudioRoute(false, "", "", vocabulary = words, steps = listOf(server(FakeEngine { ok(it) }))), gate)
        assertEquals("Kavya", noCloud.correct("Kavia")); assertEquals("Kavya", flow.correct("Kavia"))
    }

    // ---- NoCloudRoute (Q9) -------------------------------------------------------------------------------------------------------------------------

    @Test fun `the server takes the piece when it answers and the phone is not touched`() {
        val srv = FakeEngine(EngineNetwork.PRIVATE) { ok(it) }; var opened = 0
        val result = piece(noCloud(server(srv), phoneSide { opened++ }))
        assertTrue(result is PieceResult.Text); result as PieceResult.Text
        assertEquals("from the server", result.text); assertFalse(result.onPhone); assertEquals("server", result.provider)
        assertEquals(1, srv.calls); assertEquals("the phone model was never loaded", 0, opened)
    }

    @Test fun `a server that does not answer hands the piece to the phone`() {
        val srv = FakeEngine(EngineNetwork.PRIVATE) { failed(FailureKind.OFFLINE) }
        val result = piece(noCloud(server(srv), phoneSide()))
        assertTrue(result is PieceResult.Text && result.onPhone && result.text == "from the phone")
    }

    @Test fun `a server that is down is asked once, not once per piece, and again after the backoff`() {
        val srv = FakeEngine(EngineNetwork.PRIVATE) { failed(FailureKind.OFFLINE) }
        val route = noCloud(server(srv), phoneSide(), backoff = 60_000)
        piece(route, 0); piece(route, 1); piece(route, 2)
        assertEquals(1, srv.calls)
        now = 61_000; piece(route, 3)
        assertEquals(2, srv.calls)
    }

    @Test fun `with the server out of reach and no phone model the piece waits for the server`() {
        val srv = FakeEngine(EngineNetwork.PRIVATE) { failed(FailureKind.DEADLINE_OR_BAD_RESPONSE) }
        assertTrue(piece(noCloud(server(srv), null)) is PieceResult.Waiting)
    }

    @Test fun `with no server set up and no phone model there is no route`() {
        val result = piece(noCloud(null, null))
        assertTrue(result is PieceResult.Failed && result.code == ShareFailure.ROUTE_NONE)
    }

    @Test fun `with no server the phone transcribes`() {
        assertTrue((piece(noCloud(null, phoneSide())) as PieceResult.Text).onPhone)
    }

    @Test fun `when the server is out of reach and the phone cannot do it either, the piece waits for the server`() {
        val srv = FakeEngine(EngineNetwork.PRIVATE) { failed(FailureKind.OFFLINE) }
        val phone = phoneSide(FakeEngine(EngineNetwork.NONE) { failed(FailureKind.SERVER_ERROR) })
        assertTrue(piece(noCloud(server(srv), phone)) is PieceResult.Waiting)
        val noServer = piece(noCloud(null, phone))
        assertTrue(noServer is PieceResult.Failed && noServer.code == ShareFailure.ROUTE_ALL_FAILED)
    }

    @Test fun `a piece the server hears nothing in is empty and does not go to the phone`() {
        val srv = FakeEngine(EngineNetwork.PRIVATE) { failed(FailureKind.EMPTY) }; var opened = 0
        assertTrue(piece(noCloud(server(srv), phoneSide { opened++ })) is PieceResult.Empty); assertEquals(0, opened)
    }

    @Test fun `no server call and no model load while a take is live`() {
        val srv = FakeEngine(EngineNetwork.PRIVATE) { ok(it) }; var opened = 0
        gate.take = true
        val route = noCloud(server(srv), phoneSide { opened++ })
        assertTrue(piece(route) is PieceResult.Paused)
        assertEquals(0, srv.calls); assertEquals(0, opened); assertTrue("the server gate was not held either", gate.holds.isEmpty())
    }

    @Test fun `a take that starts while the server is being asked keeps the phone model from loading`() {
        var opened = 0
        val srv = FakeEngine(EngineNetwork.PRIVATE) { gate.take = true; failed(FailureKind.OFFLINE) }
        val result = piece(noCloud(server(srv), phoneSide { opened++ }))
        assertTrue(result is PieceResult.Paused); assertEquals(0, opened)
    }

    @Test fun `the server gate is held for the call and released as answered or not`() {
        piece(noCloud(server(FakeEngine(EngineNetwork.PRIVATE) { ok(it) }), null))
        assertEquals(1, gate.holds.size); assertEquals(listOf(true), gate.releases)
        piece(noCloud(server(FakeEngine(EngineNetwork.PRIVATE) { failed(FailureKind.OFFLINE) }), phoneSide()))
        assertEquals(listOf(true, false), gate.releases)
    }

    @Test fun `no cloud engine is ever called, even if one is handed to the route`() {
        val cloud = FakeEngine(EngineNetwork.CLOUD) { ok(it) }
        val result = piece(noCloud(server(cloud), null))
        assertEquals("a cloud step is refused before any audio is sent", 0, cloud.calls)
        assertFalse(result is PieceResult.Text)
    }

    @Test fun `the phone model is loaded once for many pieces and given back on release`() {
        var opened = 0; val wake = FakeWake(); val sessions = mutableListOf<PhoneEngine.Session>()
        val phone = PhoneSide(routeStep("This phone", FakeEngine(EngineNetwork.NONE), phone = true)) { opened++; fakeSession(wake).also { sessions += it } }
        val route = noCloud(null, phone)
        repeat(4) { piece(route, it) }
        assertEquals(1, opened); assertEquals(0, wake.releases)
        route.releasePhone(); awaitModelsGone(sessions); awaitReleases(wake, 1); assertEquals(1, wake.releases)
        piece(route, 4); assertEquals("a piece after a pause loads it again", 2, opened)
        route.close(); route.close(); awaitModelsGone(sessions); awaitReleases(wake, 2); assertEquals("closing twice releases once", 2, wake.releases)
    }

    /**
     * Every session's model is out of memory (the session's own signal), however long its load took on the shared thread. The lock goes back in a completion
     * handler of that signal, which can run on another thread after the signal is already visible here, so callers also wait for the count with [awaitReleases].
     */
    private fun awaitModelsGone(sessions: List<PhoneEngine.Session>) =
        runBlocking { withTimeout(WAIT_MILLIS) { sessions.forEach { it.recognizer.awaitReleased() } } }

    // ---- StickyFlowRoute (Q6) ----------------------------------------------------------------------------------------------------------------------

    private fun flow(vararg steps: RouteStep, cloudAllowed: Boolean = true) = StudioRoute(false, "m", "p", languages = setOf("en"), steps = steps.toList(), run = FlowRun(), cloudAllowed = cloudAllowed)
    private fun sticky(route: StudioRoute, cloudNow: () -> Boolean = { true }, waits: MutableList<Long> = mutableListOf(), openPhone: (String, String) -> PhoneEngine.Session? = { _, _ -> null }) =
        StickyFlowRoute(route, gate, FlowExecutor(wait = { waits += it; now += it }), openPhone, cloudAllowedNow = cloudNow,
            policy = { onSwitch, stop -> StickyPolicy(onSwitch = onSwitch, stop = stop, clock = { now }) })

    @Test fun `the step that works keeps every piece`() {
        val a = FakeEngine { SpeechOutcome.Text("a$it", "en") }; val b = FakeEngine()
        val route = sticky(flow(routeStep("a", a), routeStep("b", b)))
        repeat(3) { assertTrue(piece(route, it) is PieceResult.Text) }
        assertEquals(3, a.calls); assertEquals(0, b.calls)
    }

    @Test fun `a failing step is retried three times, then the next step takes the rest of the file and the switch is reported once`() {
        val a = FakeEngine { failed(FailureKind.OFFLINE) }; val b = FakeEngine { SpeechOutcome.Text("b", "en") }
        val waits = mutableListOf<Long>()
        val route = sticky(flow(routeStep("a", a), routeStep("b", b)), waits = waits)
        val first = piece(route, 0) as PieceResult.Text
        assertEquals(4, a.calls); assertEquals(1, b.calls); assertEquals("a" to "b", first.switched); assertEquals("b", first.provider); assertEquals(3, waits.size)
        val second = piece(route, 1) as PieceResult.Text
        assertEquals("the failed step is not asked again for the rest of the file", 4, a.calls); assertEquals(2, b.calls); assertNull(second.switched)
    }

    @Test fun `a step that comes back during the retries keeps the file and nothing switches`() {
        val a = FakeEngine { if (it < 2) failed(FailureKind.SERVER_ERROR) else SpeechOutcome.Text("a", "en") }; val b = FakeEngine()
        val result = piece(sticky(flow(routeStep("a", a), routeStep("b", b)))) as PieceResult.Text
        assertEquals(3, a.calls); assertEquals(0, b.calls); assertNull(result.switched); assertEquals("a", result.provider)
    }

    @Test fun `a take that starts during a retry wait ends the retries and nothing more is sent`() {
        val a = FakeEngine { failed(FailureKind.OFFLINE) }; val b = FakeEngine()
        val route = StickyFlowRoute(flow(routeStep("a", a), routeStep("b", b)), gate, FlowExecutor(wait = { gate.take = true }),
            policy = { onSwitch, stop -> StickyPolicy(onSwitch = onSwitch, stop = stop) })
        val result = piece(route)
        assertTrue(result is PieceResult.Paused); assertEquals(1, a.calls); assertEquals(0, b.calls)
    }

    @Test fun `no step is asked while a take is live`() {
        val a = FakeEngine { SpeechOutcome.Text("a", "en") }
        gate.take = true
        assertTrue(piece(sticky(flow(routeStep("a", a)))) is PieceResult.Paused); assertEquals(0, a.calls)
    }

    @Test fun `no phone model is loaded for a flow while a take is live`() {
        var opened = 0
        val engine = PhoneEngine(app, "phone-model", { 1 }) { _, _, _ -> null }
        gate.take = true
        val route = sticky(flow(routeStep("This phone", engine, phone = true, model = "phone-model")), openPhone = { _, _ -> opened++; null })
        assertTrue(piece(route) is PieceResult.Paused); assertEquals(0, opened)
    }

    @Test fun `a privacy switch turned on while the job runs holds from the next piece`() {
        val cloud = FakeEngine(EngineNetwork.CLOUD) { SpeechOutcome.Text("cloud", "en") }
        var allowed = true
        val route = sticky(flow(routeStep("cloud", cloud)), cloudNow = { allowed })
        assertTrue(piece(route, 0) is PieceResult.Text); assertEquals(1, cloud.calls)
        allowed = false
        val held = piece(route, 1)
        assertEquals(1, cloud.calls)
        assertTrue("no route is left, so the job pauses with that reason", held is PieceResult.Failed && held.code == ShareFailure.ROUTE_NONE)
    }

    @Test fun `a privacy switch turned on during a retry wait stops the retries and no cloud call follows`() {
        val cloud = FakeEngine(EngineNetwork.CLOUD) { failed(FailureKind.SERVER_ERROR) }
        var allowed = true
        val route = StickyFlowRoute(flow(routeStep("cloud", cloud)), gate, FlowExecutor(wait = { allowed = false }), cloudAllowedNow = { allowed },
            policy = { onSwitch, stop -> StickyPolicy(onSwitch = onSwitch, stop = stop, clock = { now }) })
        val result = piece(route)
        assertEquals("only the call before the switch was made", 1, cloud.calls)
        assertTrue(result is PieceResult.Failed && result.code == ShareFailure.ROUTE_NONE)
    }

    @Test fun `a privacy switch turned on during a retry wait also keeps the flow off the next cloud step`() {
        val a = FakeEngine(EngineNetwork.CLOUD) { failed(FailureKind.OFFLINE) }; val b = FakeEngine(EngineNetwork.CLOUD) { SpeechOutcome.Text("b", "en") }
        var allowed = true
        val route = StickyFlowRoute(flow(routeStep("a", a), routeStep("b", b)), gate, FlowExecutor(wait = { allowed = false }), cloudAllowedNow = { allowed },
            policy = { onSwitch, stop -> StickyPolicy(onSwitch = onSwitch, stop = stop, clock = { now }) })
        piece(route)
        assertEquals(1, a.calls); assertEquals(0, b.calls)
    }

    @Test fun `a retry wait that ends because a take started pauses, even when the take is over by the time the route looks`() {
        val a = FakeEngine { failed(FailureKind.OFFLINE) }
        var checks = 0
        val route = StickyFlowRoute(flow(routeStep("a", a)), object : ShareGate by gate {
            override fun takeActive() = (++checks == 3)   // true once, inside the retry loop; false for the route's own look afterwards
        }, FlowExecutor(wait = {}), policy = { onSwitch, stop -> StickyPolicy(onSwitch = onSwitch, stop = stop) })
        assertTrue(piece(route) is PieceResult.Paused)
    }

    @Test fun `every retry holds the paired server again`() {
        val paired = RouteStep(FlowStep(PAIRED_SERVER_ID, addedAt = 1), "My server", "m", FakeEngine(EngineNetwork.PRIVATE) { failed(FailureKind.OFFLINE) })
        piece(sticky(flow(paired)))
        assertEquals("one hold for the call and one for each of the 3 retries", 4, gate.holds.size)
    }

    @Test fun `the request that is sent uses the live route, so a private server is asked to prove its address when the switch is on`() {
        val seen = mutableListOf<Boolean>()
        val engine = object : SpeechEngine {
            override val caps = EngineCaps(null, null, true, true, null, EngineNetwork.PRIVATE)
            override suspend fun transcribe(req: SpeechRequest, deadline: StepDeadline): SpeechOutcome { seen += req.privateOnly; return SpeechOutcome.Text("t", "en") }
        }
        val route = flow(routeStep("srv", engine))   // captured with cloud allowed
        val policy = StickyPolicy(cloudAllowedNow = { false })
        runBlocking { FlowExecutor(wait = {}).execute(route, route.steps, route.run!!, SpeechRequest(pcm, setOf("en"), emptyList()), 1, policy) }
        assertEquals(listOf(true), seen)
    }

    @Test fun `a key that is rejected moves on at once without a retry`() {
        val a = FakeEngine { failed(FailureKind.KEY_REJECTED) }; val b = FakeEngine { SpeechOutcome.Text("b", "en") }
        val waits = mutableListOf<Long>()
        piece(sticky(flow(routeStep("a", a), routeStep("b", b)), waits = waits))
        assertEquals(1, a.calls); assertTrue(waits.isEmpty())
    }

    @Test fun `every step failing says why, so a rejected key is not a busy server (W-013)`() {
        fun code(kind: FailureKind) = (piece(sticky(flow(routeStep("a", FakeEngine { failed(kind) })))) as PieceResult.Failed).code
        assertEquals(ShareFailure.ROUTE_SERVER, code(FailureKind.SERVER_ERROR))
        assertEquals(ShareFailure.ROUTE_SERVER, code(FailureKind.DEADLINE_OR_BAD_RESPONSE))
        assertEquals(ShareFailure.ROUTE_KEY_REJECTED, code(FailureKind.KEY_REJECTED))
        assertEquals(ShareFailure.ROUTE_OFFLINE, code(FailureKind.OFFLINE))
        assertEquals(ShareFailure.ROUTE_QUOTA, code(FailureKind.QUOTA_EXHAUSTED))
        assertEquals(ShareFailure.ROUTE_ALL_FAILED, code(FailureKind.TOO_LONG))
    }

    @Test fun `the paired server gate is held only when the flow uses the paired server`() {
        piece(sticky(flow(routeStep("a", FakeEngine()))))
        assertTrue(gate.holds.isEmpty())
        val paired = RouteStep(FlowStep(PAIRED_SERVER_ID, addedAt = 1), "My server", "m", FakeEngine(EngineNetwork.PRIVATE))
        piece(sticky(flow(paired)))
        assertEquals(1, gate.holds.size); assertEquals(listOf(true), gate.releases)
    }

    @Test fun `a phone step in the flow loads its model once for the whole job and once only`() {
        var loads = 0; var ownLoads = 0; val wake = FakeWake()
        val transcriber = object : SpeechTranscriber {
            override fun close() {}
            override fun transcribeDetailed(samples: FloatArray, sampleRate: Int, wantTimes: Boolean, language: String, cancelled: () -> Boolean) = LocalTranscriber.Recognition("phone words", "en")
        }
        val engine = PhoneEngine(app, "phone-model", { 1 }) { _, _, _ -> ownLoads++; transcriber }
        val route = sticky(flow(routeStep("This phone", engine, phone = true, model = "phone-model")),
            openPhone = { model, language -> PhoneEngine.openSession(app, model, language, wake) { _, _ -> loads++; transcriber } })
        repeat(3) { assertTrue(piece(route, it) is PieceResult.Text) }
        assertEquals("the session's model served every piece", 1, loads); assertEquals("the engine never loaded its own", 0, ownLoads)
        assertEquals(1, wake.acquires); assertEquals(0, wake.releases)
        route.close(); assertEquals(1, wake.releases)
    }
}

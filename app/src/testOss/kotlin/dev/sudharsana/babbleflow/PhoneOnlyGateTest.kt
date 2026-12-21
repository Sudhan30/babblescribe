package dev.sudharsana.babbleflow

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.MediaType.Companion.toMediaType
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

/**
 * On this phone only: every route that could send audio or text off the phone is refused while it is on, and works again when it is off.
 * One test per route. Each one counts what the mock server received: while the switch is on, that must stay zero.
 *
 * Mutation check: delete the two `PhoneOnly.interceptor` calls in `privateHttpOnly()` (PrivateNetwork.kt) and the route tests below that
 * do not have their own earlier guard fail; delete a route's own guard too and that route's test fails.
 */
class PhoneOnlyGateTest : PolishStylesFixture() {
    // The reader below asks NativeEngine.abiSupported, so the test phone has to be an arm64 phone.
    @get:org.junit.Rule val arm = ArmDeviceRule()
    @After fun switchOff() { PhoneOnly.reset(); bindPhoneOnlyOff() }

    private fun on() = PhoneOnly.set(c, true)
    private fun off() = PhoneOnly.set(c, false)
    private fun get(server: MockWebServer) = Request.Builder().url(server.url("/x")).build()
    private val noteText = "We will not move the launch to Friday because the vendor is late, and the whole team agreed to wait for the new parts."

    // The central gate

    @Test fun `every client that privateHttpOnly builds refuses while on and works when off`() {
        val clients = mapOf<String, () -> OkHttpClient>(
            "speech" to { SpeechHttp.SHARED_CLIENT },
            "text" to { TextCall.client(5) },
            "text own network" to { TextCall.client(5, ownNetworkOnly = true) },
            "balance" to { BalanceClient.client() },
            "plain builder" to { OkHttpClient.Builder().privateHttpOnly().build() },
        )
        for ((name, make) in clients) {
            MockWebServer().use { server ->
                server.enqueue(MockResponse().setBody("hello")); server.start()
                on()
                val e = assertThrows(name, PhoneOnlyRefused::class.java) { make().newCall(get(server)).execute() }
                assertEquals(PhoneOnly.REFUSED, e.message)
                assertEquals("$name: nothing reached the server", 0, server.requestCount)
                off()
                make().newCall(get(server)).execute().use { assertEquals("$name restored", "hello", it.body!!.string()) }
                assertEquals(1, server.requestCount)
            }
        }
    }

    @Test fun `turning it on closes the idle pooled connections of both text clients, now and once more`() {
        MockWebServer().use { server ->
            repeat(2) { server.enqueue(MockResponse().setBody("hello")) }; server.start()
            val savedDns = TextCall.ownNetworkDns
            val passes = mutableListOf<Pair<Long, Runnable>>()
            try {
                TextCall.ownNetworkDns = object : okhttp3.Dns { override fun lookup(hostname: String) = listOf(java.net.InetAddress.getByAddress(hostname, byteArrayOf(127, 0, 0, 1))) }
                val pools = listOf(TextCall.client(5).connectionPool, TextCall.client(5, ownNetworkOnly = true).connectionPool)
                pools.forEach { it.evictAll() } // an earlier test may have left an idle connection in a shared base pool
                TextCall.client(5).newCall(get(server)).execute().use { it.body!!.string() }
                TextCall.client(5, ownNetworkOnly = true).newCall(Request.Builder().url("http://own.local:${server.port}/x").build()).execute().use { it.body!!.string() }
                assertEquals(listOf(1, 1), pools.map { it.connectionCount() })
                // The passes are recorded, not started: nothing runs on a thread, so nothing is waited for and nothing can race.
                TextCall.evictOn = { delayMs, pass -> passes += delayMs to pass }
                on()
                assertEquals("a first pass now and a second after a short delay", listOf(0L, TextCall.EVICT_RETRY_MS), passes.map { it.first })
                assertEquals("nothing closed until a pass runs", listOf(1, 1), pools.map { it.connectionCount() })
                passes.last().second.run()
                assertEquals("the second pass alone closes both pools", listOf(0, 0), pools.map { it.connectionCount() })
            } finally { TextCall.ownNetworkDns = savedDns; TextCall.evictOn = { _, pass -> pass.run() } }
        }
    }

    @Test fun `a delayed pass left behind by another test never closes a connection a later test counts`() {
        MockWebServer().use { server ->
            repeat(4) { server.enqueue(MockResponse().setBody("hello")) }; server.start()
            val savedDns = TextCall.ownNetworkDns
            val gate = java.util.concurrent.CountDownLatch(1)
            val finished = java.util.concurrent.CountDownLatch(2)
            try {
                TextCall.ownNetworkDns = object : okhttp3.Dns { override fun lookup(hostname: String) = listOf(java.net.InetAddress.getByAddress(hostname, byteArrayOf(127, 0, 0, 1))) }
                fun open() {
                    TextCall.client(5).newCall(get(server)).execute().use { it.body!!.string() }
                    TextCall.client(5, ownNetworkOnly = true).newCall(Request.Builder().url("http://own.local:${server.port}/x").build()).execute().use { it.body!!.string() }
                }
                fun pools() = listOf(TextCall.client(5).connectionPool, TextCall.client(5, ownNetworkOnly = true).connectionPool)
                // The app's own thread factory runs both passes, with the sleep replaced by a gate: a pending pass, started the way another class starts it.
                TextCall.evictOn = { _, pass -> TextCall.defaultEvictOn(0, Runnable { gate.await(); pass.run(); finished.countDown() }) }
                open()
                val stray = pools()
                assertEquals(listOf(1, 1), stray.map { it.connectionCount() })
                on() // the "other test": it starts the real passes, which now wait at the gate
                off()
                // This test prepares its own pools the way the fix prescribes, then opens the connections it counts.
                TextCall.resetForTest()
                open()
                val mine = pools()
                assertEquals(listOf(1, 1), mine.map { it.connectionCount() })
                gate.countDown() // the stray passes run now
                assertTrue("both stray passes ran", finished.await(10, java.util.concurrent.TimeUnit.SECONDS))
                assertEquals("the stray passes did close the pools they captured", listOf(0, 0), stray.map { it.connectionCount() })
                assertEquals("and left this test's connections alone", listOf(1, 1), mine.map { it.connectionCount() })
            } finally { gate.countDown(); TextCall.ownNetworkDns = savedDns; TextCall.evictOn = { _, pass -> pass.run() } }
        }
    }

    @Test fun `the app's own eviction seam starts a daemon thread that runs the pass`() {
        val ran = java.util.concurrent.CountDownLatch(1)
        val thread = java.util.concurrent.atomic.AtomicReference<Thread>()
        TextCall.defaultEvictOn(0, Runnable { thread.set(Thread.currentThread()); ran.countDown() })
        assertTrue("the pass ran", ran.await(10, java.util.concurrent.TimeUnit.SECONDS))
        assertTrue(thread.get().isDaemon); assertEquals("text-call-evict", thread.get().name)
    }

    @Test fun `a switch made after the call started is caught once the connection is open`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("late")); server.start()
            // Added after privateHttpOnly's own interceptors, so it runs after the first check and flips the switch before the connection.
            // A bare preference write: no cancelAll, so only the network interceptor can stop it.
            val flip = okhttp3.Interceptor { chain -> c.appPrefs().edit().putBoolean(PhoneOnly.KEY, true).commit(); chain.proceed(chain.request()) }
            val client = OkHttpClient.Builder().privateHttpOnly().addInterceptor(flip).build()
            assertThrows(PhoneOnlyRefused::class.java) { client.newCall(get(server)).execute() }
            assertEquals(0, server.requestCount)
        }
    }

    @Test fun `the switch is read live from the preferences`() {
        assertFalse(PhoneOnly.isOn(c))
        c.appPrefs().edit().putBoolean(PhoneOnly.KEY, true).commit()
        assertTrue("a plain preference write is enough", PhoneOnly.isOn())
        assertTrue(PhoneOnly.state.value)
        c.appPrefs().edit().putBoolean(PhoneOnly.KEY, false).commit()
        assertFalse(PhoneOnly.isOn()); assertFalse(PhoneOnly.state.value)
    }

    @Test fun `a real backup round trip keeps a restored phone private and never turns privacy off`() {
        val recovery = BackupRecoveryKey.generate()
        on()
        val archive = BackupArchive.encrypt(BackupSnapshot(1_700_000_000_000, emptyList(), preferences = BackupArchive.settings(c.appPrefs())), recovery)
        val snapshot = BackupArchive.decrypt(archive, recovery)
        assertTrue(snapshot.preferences.getBoolean(PhoneOnly.KEY))
        c.appPrefs().edit().clear().commit(); off()
        assertTrue(BackupArchive.applySettings(c.appPrefs(), snapshot.preferences))
        assertTrue("restored phone stays on", PhoneOnly.isOn())
        // A backup made while it was off carries no key at all, so a restore onto a private phone leaves it on.
        off()
        val plain = BackupArchive.settings(c.appPrefs())
        assertFalse(plain.has(PhoneOnly.KEY))
        on()
        assertTrue(BackupArchive.applySettings(c.appPrefs(), plain)); assertTrue(PhoneOnly.isOn())
        assertTrue(BackupArchive.applySettings(c.appPrefs(), org.json.JSONObject().put(PhoneOnly.KEY, false))); assertTrue("a restore never lowers privacy", PhoneOnly.isOn())
        assertThrows(IllegalArgumentException::class.java) { BackupArchive.applySettings(c.appPrefs(), org.json.JSONObject().put(PhoneOnly.KEY, "yes")) }
    }

    @Test fun `the gate fails closed on a device before the preferences are bound and the provider binds them first`() {
        assertTrue(PhoneOnly.uninstalledAnswer("Dalvik")); assertTrue(PhoneOnly.uninstalledAnswer("Android Runtime (Dalvik)"))
        assertFalse(PhoneOnly.uninstalledAnswer("OpenJDK 64-Bit Server VM"))
        c.appPrefs().edit().putBoolean(PhoneOnly.KEY, true).commit()
        PhoneOnly.reset()
        // Nothing has installed yet; the provider (created before Application.onCreate on a device) binds it.
        PhoneOnlyInitializer().create(c)
        assertTrue("on right after the initializer ran", PhoneOnly.isOn())
        val manifest = java.io.File("src/main/AndroidManifest.xml").readText()
        assertTrue(manifest.contains("dev.sudharsana.babbleflow.PhoneOnlyInitializer") && manifest.contains("androidx.startup.InitializationProvider"))
        assertTrue(PhoneOnlyInitializer().dependencies().isEmpty())
    }

    @Test fun `a gated client sends nothing while the switch is not bound`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("x")); server.start()
            PhoneOnly.reset()
            for (client in listOf(SpeechHttp.SHARED_CLIENT, TextCall.client(5), OkHttpClient.Builder().privateHttpOnly().build())) {
                assertThrows(PhoneOnlyRefused::class.java) { client.newCall(get(server)).execute() }
            }
            assertEquals(0, server.requestCount)
            PhoneOnly.install(c)
            SpeechHttp.SHARED_CLIENT.newCall(get(server)).execute().close()
            assertEquals(1, server.requestCount)
        }
    }

    @Test fun `turning it on cancels a call that is already uploading, and the server never gets the whole body`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("done")); server.start()
            val written = java.util.concurrent.atomic.AtomicInteger()
            val body = object : okhttp3.RequestBody() {
                override fun contentType() = "application/octet-stream".toMediaType()
                override fun contentLength() = 20 * 1024L
                override fun writeTo(sink: okio.BufferedSink) {
                    repeat(20) { sink.write(ByteArray(1024)); sink.flush(); written.incrementAndGet(); Thread.sleep(150) }
                }
            }
            val client = SpeechHttp.SHARED_CLIENT
            var failure: Throwable? = null
            val call = Thread { try { client.newCall(Request.Builder().url(server.url("/up")).post(body).build()).execute().close() } catch (e: Throwable) { failure = e } }
            call.start()
            awaitTrue("the upload to write two chunks", seen = { "written=${written.get()} failure=$failure alive=${call.isAlive}" }) { written.get() >= 2 || !call.isAlive }
            assertTrue("the upload ended before it wrote two chunks: written=${written.get()} failure=$failure", call.isAlive)
            on()
            call.join(WAIT_MILLIS)
            assertFalse("the cancelled upload ended", call.isAlive)
            assertTrue("the upload failed", failure is IOException)
            assertTrue("it stopped early: ${written.get()} of 20 chunks", written.get() < 20)
            val request = server.takeRequest(1, java.util.concurrent.TimeUnit.SECONDS)
            assertTrue("the server never saw the whole body", request == null || request.bodySize < 20 * 1024)
        }
    }

    @Test fun `a speech call cancelled by the switch reads as the phone only notice`() {
        val outcome = OpenAiTranscriptionEngine.classifyFailure(IOException("Canceled"), bodySent = true, cancelled = true)
        assertEquals(FailureKind.CANCELLED, outcome.kind)
        on()
        val now = OpenAiTranscriptionEngine.classifyFailure(IOException("Canceled"), bodySent = true, cancelled = true)
        assertEquals(PhoneOnly.REFUSED, now.note); assertTrue(now.addressRefused)
    }

    // Speech

    private fun speechConnection(): ProviderProfile {
        val p = ProviderProfile("sp", "Speech", "speech", "transcription", "https://nas.local/v1", "w", allowNoKey = true)
        c.saveConnection(p, ""); return p
    }

    @Test fun `speech engine creation refuses every connection while on and the phone step is not affected`() {
        speechConnection()
        val step = FlowStep("sp", addedAt = 1, model = "w")
        assertNotNull("off: the engine is built", SpeechFlows.routeStep(c, step, Connections.all(c)))
        on()
        assertThrows(PhoneOnlyRefused::class.java) { SpeechFlows.routeStep(c, step, Connections.all(c)) }
        assertThrows("the paired server too", PhoneOnlyRefused::class.java) {
            c.saveConnection(ProviderProfile(PAIRED_SERVER_ID, "Paired", "speech", "transcription", "https://gpu.example/v1", "m", allowNoKey = true), "")
            SpeechFlows.routeStep(c, FlowStep(PAIRED_SERVER_ID, addedAt = 1), Connections.all(c))
        }
    }

    @Test fun `the effective speech flow keeps only phone steps and turning it off restores the saved flow`() {
        speechConnection()
        SpeechFlows.save(c, SpeechFlow(2, listOf(FlowStep("sp", addedAt = 1, model = "w")), cloudAllowed = true))
        assertEquals(listOf("sp"), SpeechFlows.effective(c).steps.map { it.target })
        on()
        val flow = SpeechFlows.effective(c)
        assertTrue(flow.steps.isNotEmpty() && flow.steps.all { it.isPhone }); assertFalse(flow.cloudAllowed)
        assertNull("nothing runnable without a model", SpeechFlows.firstRunnable(c))
        off()
        assertEquals(listOf("sp"), SpeechFlows.effective(c).steps.map { it.target })
    }

    @Test fun `no phone model reads as download one and never as a silent fallback to a server`() {
        speechConnection()
        SpeechFlows.save(c, SpeechFlow(2, listOf(FlowStep("sp", addedAt = 1, model = "w"))))
        on()
        val e = assertThrows(ModelUnavailable::class.java) { SpeechFlows.resolve(c, SpeechFlows.effective(c)) }
        assertEquals(PhoneOnly.NO_MODEL, e.message)
        val home = homeState(c, c.appPrefs(), WeeklyScorecard(), StudioState(), "", emptyList(), microphone = true)
        assertEquals(HomeStep.PHONE_ONLY_MODEL, home.step)
        assertEquals(PhoneOnly.NO_MODEL_BUTTON, home.step!!.label(c))
        assertEquals("Download a speech model to dictate on this phone.", home.headline(c))
        assertTrue(home.phoneOnly)
    }

    @Test fun `a take that already holds a network step still never sends it`() {
        val cloud = FakeEngine(EngineNetwork.CLOUD); val own = FakeEngine(EngineNetwork.PRIVATE); val phone = FakeEngine(EngineNetwork.NONE) { SpeechOutcome.Text("on the phone", null) }
        fun step(name: String, engine: SpeechEngine) = RouteStep(FlowStep(name, addedAt = 1), name, "m", engine)
        val pcm = ByteArray(32000) { if (it % 2 == 0) 0 else 8 }
        fun exec(vararg steps: RouteStep): SpeechOutcome {
            val route = StudioRoute(false, "m", "p", steps = steps.toList(), run = FlowRun())
            return runBlocking { FlowExecutor { }.execute(route, route.steps, route.run!!, SpeechRequest(pcm, setOf("en"), emptyList()), 1) }
        }
        on()
        assertEquals("on the phone", (exec(step("cloud", cloud), step("own", own), step("phone", phone)) as SpeechOutcome.Text).text)
        assertEquals(0, cloud.calls); assertEquals(0, own.calls); assertEquals(1, phone.calls)
        val only = FakeEngine(EngineNetwork.CLOUD)
        val failed = exec(step("cloud", only)) as SpeechOutcome.Failed
        assertEquals(0, only.calls); assertEquals(PhoneOnly.NO_MODEL, failed.note)
        off()
        assertTrue(exec(step("cloud", only)) is SpeechOutcome.Text); assertEquals(1, only.calls)
    }

    @Test fun `Transcribe again refuses a chosen connection while on`() {
        speechConnection()
        val choice = SpeechChoice("sp", "w", null)
        assertNull(TranscribeAgainPlan.refusal(c, choice, PolishChoice.AsNow))
        on()
        assertEquals(RouteRefused.PHONE_ONLY, TranscribeAgainPlan.refusal(c, choice, PolishChoice.AsNow))
        assertEquals(RouteRefused.PHONE_ONLY, TranscribeAgainPlan.refusal(c, null, PolishChoice.Step("sp", "w")))
        assertNull("the phone is always allowed", TranscribeAgainPlan.refusal(c, SpeechChoice(PHONE_TARGET, "m", null), PolishChoice.AsNow))
        val e = assertThrows(RouteRefused::class.java) { StudioRoute.capture(c, RouteOverride(choice, PolishChoice.Off, consentAt = 5)) }
        assertEquals(RouteRefused.PHONE_ONLY, e.message)
    }

    // Text: the central call, polishing, rewrites, titles, Polished in, voice commands

    @Test fun `the text call is refused before anything is built or logged`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("{}")); server.start()
            on()
            val result = runBlocking { TextCall.send(TextCall.client(5), get(server), TextUsageSpec("rewrite", UsageIdentity("x", "custom", RouteType.CLOUD, "X"), "m", "run", false, null, sink)) }
            assertTrue(result is TextResult.Failed); assertTrue((result as TextResult.Failed).error is PhoneOnlyRefused)
            assertEquals(0, server.requestCount); assertTrue("no usage row for a request that never happened", sink.rows.isEmpty() && sink.privates.isEmpty())
            off()
            assertTrue(runBlocking { TextCall.send(TextCall.client(5), get(server)) } is TextResult.Ok)
        }
    }

    @Test fun `a polishing step is refused for every connection and the notice names the switch`() {
        MockWebServer().use { server ->
            server.dispatcher = Echo(); server.start()
            val ownNetwork = route(server)          // 127.0.0.1: a private address, allowed by Phone and my server only
            assertNotNull(CleanupRouting.gate(ownNetwork, privateTake = false, cloudAllowed = false))
            assertFalse(CleanupRouting.cloudBlocked(ownNetwork, false, false))
            on()
            assertNull("even your own network", CleanupRouting.gate(ownNetwork, privateTake = false, cloudAllowed = true))
            assertTrue(CleanupRouting.cloudBlocked(ownNetwork, false, true))
            assertNull(CleanupRouting.capture(c))
            assertTrue(CleanupRouting.refusedForPrivacy(c, false, true))
            assertEquals(PhoneOnly.POLISH_PAUSED_NOTICE, CleanupRouting.privacyNotice())
            assertTrue(CleanupRouting.isPrivacyNotice(PhoneOnly.POLISH_PAUSED_NOTICE) && CleanupRouting.isPrivacyNotice(CleanupRouting.CLOUD_OFF_NOTICE))
            assertTrue("the plan for a sample says why", (PolishSample.plan(c, PolishStyle(PolishStyles.LIGHT), false) as SamplePlan.Refused).reason.contains("On this phone only"))
            off()
            assertEquals(CleanupRouting.CLOUD_OFF_NOTICE, CleanupRouting.privacyNotice())
            assertNotNull("off: routing is back", CleanupRouting.capture(c))
        }
    }

    @Test fun `the paired server is refused as a polishing route too`() {
        MockWebServer().use { server ->
            server.dispatcher = Paired(oldCaps) { ok("x") }; server.start(); pair(server)
            assertNotNull(CleanupRouting.capture(c))
            on()
            assertNull(CleanupRouting.capture(c)); assertTrue(CleanupRouting.refusedForPrivacy(c, false, true))
        }
    }

    @Test fun `Remove fillers only still runs on the phone while on`() {
        PolishFlows.choose(c, true, null, "")
        val route = CleanupRouting.captureUngated(c, PolishStyle(PolishStyles.FILLERS), chain = true)!!
        on()
        assertSame(route.onPhone, CleanupRouting.gate(route, false, true)!!.onPhone)
        assertFalse(CleanupRouting.cloudBlocked(route, false, true))
    }

    @Test fun `a route captured before the switch went on still sends nothing`() {
        MockWebServer().use { server ->
            val echo = Echo(); server.dispatcher = echo; server.start()
            val captured = route(server)
            on()
            clean(captured)
            assertEquals("the polishing request was never sent", 0, server.requestCount)
        }
    }

    @Test fun `a rewrite is refused on the writing connection and on the paired server`() {
        MockWebServer().use { server ->
            val chat = object : okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest) = MockResponse().setBody(chat("rewritten"))
            }
            server.dispatcher = chat; server.start()
            val p = profile(server); c.saveConnection(p, ""); c.activateText(p, true)
            assertTrue(runBlocking { RewriteRun.plan(c, "summary", false) } is RewritePlan.Ready)
            on()
            val plan = runBlocking { RewriteRun.plan(c, "summary", false) } as RewritePlan.Refused
            assertEquals(PhoneOnly.REWRITE_PAUSED, plan.reason)
            val e = assertThrows(IllegalStateException::class.java) { runBlocking { TranscriptRewrite.rewrite(c, noteText, "clean", false, "summary", "", false) } }
            assertEquals(PhoneOnly.REWRITE_PAUSED, e.message)
            val run = runBlocking { RewriteRun.run(c, "summary", noteText, false) }
            assertFalse(run.keepable); assertEquals(PhoneOnly.REWRITE_PAUSED, run.line)
            // The paired server, through the same entry points.
            RewriteCapability.clearCache()
            c.saveConnection(ProviderProfile(PAIRED_SERVER_ID, "Paired", "speech", "transcription", server.url("/v1").toString(), "whisper-large-v3", allowHttp = true, allowNoKey = true), "")
            val viaServer = assertThrows(IllegalStateException::class.java) { runBlocking { TranscriptRewrite.rewrite(c, noteText, "clean", true, "summary", "", false) } }
            assertEquals(PhoneOnly.REWRITE_PAUSED, viaServer.message)
            assertEquals("nothing was sent, not even a capability question", 0, server.requestCount)
            off()
            assertTrue(runBlocking { RewriteRun.plan(c, "summary", false) } is RewritePlan.Ready)
        }
    }

    @Test fun `Polished in a language is refused`() {
        MockWebServer().use { server ->
            server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest) = MockResponse().setBody(chat("Hallo"))
            }
            server.start()
            val p = profile(server); c.saveConnection(p, ""); c.activateText(p, true)
            on()
            val plan = runBlocking { RewriteRun.plan(c, PolishedIn.FORMAT, false, "de") } as RewritePlan.Refused
            assertEquals(PhoneOnly.REWRITE_PAUSED, plan.reason)
            val result = runBlocking { RewriteRun.run(c, PolishedIn.FORMAT, noteText, false, language = "de") }
            assertFalse(result.keepable); assertEquals(PhoneOnly.REWRITE_PAUSED, result.line)
            assertEquals(0, server.requestCount)
        }
    }

    @Test fun `a title is never requested`() {
        MockWebServer().use { server ->
            server.dispatcher = Echo(); server.start()
            val p = profile(server); c.saveConnection(p, ""); c.activateText(p, true)
            assertTrue(TitleButtonRoute.capture(c) is TitleButtonRoute.Ready)
            val captured = route(server)
            on()
            val unavailable = TitleButtonRoute.capture(c) as TitleButtonRoute.Unavailable
            assertEquals(PhoneOnly.TITLE_PAUSED, unavailable.reason)
            assertNull(runBlocking { TitleSuggester(c).suggest(captured, noteText, "en") })
            assertEquals(0, server.requestCount)
            off()
            assertTrue(TitleButtonRoute.capture(c) is TitleButtonRoute.Ready)
        }
    }

    @Test fun `a voice command is refused before a request is built`() {
        MockWebServer().use { server ->
            server.dispatcher = Echo(); server.start()
            val p = profile(server)
            assertNull("off: your own network may take a command", WritingChoices.commandRefusal(p, cloudAllowed = true))
            on()
            assertEquals(PhoneOnly.COMMAND_PAUSED, WritingChoices.commandRefusal(p, cloudAllowed = true))
            var result: CommandProcessor.Result? = null
            val job = CommandProcessor.process("some text", "summarize it", "key", CleanupProviderConfig(), null, ownNetworkOnly = false) { result = it }
            assertNull(job); assertEquals(PhoneOnly.COMMAND_PAUSED, result?.error); assertNull(result?.text)
            assertEquals(0, server.requestCount)
        }
    }

    @Test fun `the themes run has no route while on`() {
        MockWebServer().use { server ->
            server.start()
            c.saveConnection(ProviderProfile(PAIRED_SERVER_ID, "Paired", "speech", "transcription", server.url("/v1").toString(), "whisper-large-v3", allowHttp = true, allowNoKey = true), "")
            assertNotNull(LabelRoute.capture(c))
            on()
            assertNull(LabelRoute.capture(c))
            off()
            assertNotNull(LabelRoute.capture(c))
        }
    }

    // Sync

    @Test fun `the recording library client is refused for every call`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("{\"recording_library\":true}")); server.start()
            val client = VoiceServerClient(c, ServerConfig(server.url("/").toString(), allowHttp = true), "tok")
            on()
            assertThrows(PhoneOnlyRefused::class.java) { runBlocking { client.capabilities() } }
            assertThrows(PhoneOnlyRefused::class.java) { runBlocking { client.remoteRecordings() } }
            assertThrows(PhoneOnlyRefused::class.java) { runBlocking { client.deleteRemote("any") } }
            assertEquals(0, server.requestCount)
            off()
            assertTrue(runBlocking { client.capabilities() }.optBoolean("recording_library"))
        }
    }

    @Test fun `the sync worker and the deletion queue pause and do not touch the server`() {
        MockWebServer().use { server ->
            server.dispatcher = Echo(); server.start()
            c.saveConnection(ProviderProfile(PAIRED_SERVER_ID, "Paired", "speech", "transcription", server.url("/v1").toString(), "whisper-large-v3", allowHttp = true, allowNoKey = true), "")
            c.appPrefs().edit().putBoolean("voice_server_sync", true).commit()
            on()
            assertEquals(androidx.work.ListenableWorker.Result.success(), runBlocking { VoiceSyncWorker.sync(c) { false } })
            assertFalse("a paused drain reports unfinished work, so the queue is kept", runBlocking { VoiceDeletionQueue.drain(c) })
            assertEquals(0, server.requestCount)
        }
    }

    @Test fun `turning it off wakes the paused sync`() {
        // The call must not fail the switch even where the work scheduler is not set up (as in this test).
        on(); off()
        assertFalse(PhoneOnly.isOn(c))
    }

    @Test fun `downloading the recommended model changes no saved setting, and while on any installed phone model is used without saving`() {
        speechConnection()
        SpeechFlows.save(c, SpeechFlow(2, listOf(FlowStep("sp", addedAt = 1, model = "w"))))
        awaitStartupStamp(c)
        val before = c.appPrefs().all.toMap()
        val savedFlow = SpeechFlows.load(c)
        try {
            startRecommendedDownload(c)
            assertEquals("no preference was written", before, c.appPrefs().all.filterKeys { it in before.keys }.toMap())
            assertEquals(savedFlow, SpeechFlows.load(c)); assertEquals("", c.appPrefs().getString("model_name", ""))
        } finally {
            // The download is real: stop it here, or it stays running for every later test and Home reads as downloading.
            val started = FirstRun.suggestedModel(prefs = c.appPrefs())
            ModelDownloader.cancel(started, c)
            awaitTrue("the started download ended") { !ModelDownloader.isBusy(started) }
        }
        // An installed model that was never chosen: while on it runs, off it does not touch the saved flow.
        val model = MODEL_CATALOG.first { it.archive == RECOMMENDED_ARCHIVE }
        ModelDownloader.modelDir(c, model).apply {
            mkdirs()
            java.io.File(this, "base-tokens.txt").writeText("a 0"); java.io.File(this, "base-encoder.int8.onnx").writeText("e"); java.io.File(this, "base-decoder.int8.onnx").writeText("d")
        }
        on()
        val flow = SpeechFlows.effective(c)
        assertEquals(model.archive, flow.steps.single().model); assertTrue(flow.steps.single().isPhone)
        // Home, the board and the Recorder read the choice: the phone step follows the installed model, so it runs and asks for no download.
        val choice = SpeechFlows.choice(c)
        assertNotNull("Home counts it as ready", choice.runs)
        assertEquals(StepClass.PHONE, choice.runsClass); assertEquals(SpeechStatus.READY, choice.status)
        assertEquals("nothing was saved", savedFlow, SpeechFlows.load(c)); assertEquals("", c.appPrefs().getString("model_name", ""))
        off()
        assertEquals(listOf("sp"), SpeechFlows.effective(c).steps.map { it.target })
        assertEquals(savedFlow, SpeechFlows.load(c))
    }

    @Test fun `the refusal is an IOException so every caller already treats it as unreachable`() {
        assertTrue(PhoneOnlyRefused() is IOException)
        assertTrue(IllegalStateException("x", PhoneOnlyRefused()).isPhoneOnlyRefusal())
        val outcome = OpenAiTranscriptionEngine.classifyFailure(PhoneOnlyRefused(), bodySent = false, cancelled = false)
        assertEquals(Delivery.NOT_SENT, outcome.delivery); assertTrue(outcome.addressRefused)
    }
}

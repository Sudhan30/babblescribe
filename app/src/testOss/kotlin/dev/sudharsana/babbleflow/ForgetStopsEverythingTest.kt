package dev.sudharsana.babbleflow

import kotlinx.coroutines.runBlocking
import okhttp3.Request
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch

/** Forget this server stops the work that already held its token: meetings, dictation, polishing and shared files. */
class ForgetStopsEverythingTest : PolishStylesFixture() {
    private val server = MockWebServer()
    private val other = MockWebServer()
    private val seen = Collections.synchronizedList(mutableListOf<String>())
    private val others = Collections.synchronizedList(mutableListOf<String>())
    private var onRequest: (RecordedRequest) -> MockResponse = { ok() }
    private val pcm = ByteArray(32_000) { if (it % 2 == 0) 0 else 8 }

    private fun ok() = MockResponse().setBody("{\"text\":\"ok\",\"outcome\":\"cleaned\",\"choices\":[{\"finish_reason\":\"stop\",\"message\":{\"content\":\"hello there\"}}]}")
    private fun answers(to: MutableList<String>, reply: (RecordedRequest) -> MockResponse) = object : Dispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse { to += request.path!!; return reply(request) }
    }
    private val address get() = server.url("/").toString()

    @Before fun start() {
        PairedForgets.resetForTest()
        FakeAndroidKeyStore.install()
        server.dispatcher = answers(seen) { onRequest(it) }; other.dispatcher = answers(others) { ok() }
        server.start(); other.start()
        pair("old-token")
    }
    @After fun stop() { server.shutdown(); other.shutdown(); PhoneOnly.reset(); bindPhoneOnlyOff(); FakeAndroidKeyStore.remove(); PairedForgets.resetForTest() }

    private fun pair(token: String) = Connections.pairServer(c, "GPU", address, token, true, "m", "auto", allowNoKey = token.isEmpty())
    private fun connection(id: String, url: String, key: String) =
        Connections.save(c, Connection(id, "Conn $id", ConnectionKind.OPENAI_COMPATIBLE, url, allowHttp = true), key)
    private fun forget() = Connections.forgetPairedServer(c)
    /** Forget from the server's thread while the request waits for its answer. */
    private val forgotten = CountDownLatch(1)
    private fun forgetMidRequest() = try { forget() } finally { forgotten.countDown() }

    /** The speech flow: the paired server first, then another server the person also set up. */
    private fun speechFlow() {
        connection("b", other.url("/v1").toString(), "other-key")
        SpeechFlows.save(c, SpeechFlow(2, listOf(FlowStep(PAIRED_SERVER_ID, addedAt = 1, id = "s-p", model = "m"), FlowStep("b", addedAt = 1, id = "s-b", model = "model-b"))))
    }
    private fun meeting() = RoutedMeetingSpeech(StudioRoute.capture(c, null))
    private fun part(speech: RoutedMeetingSpeech, chunk: Int) = runBlocking { speech.part(pcm, chunk, false, Subset.ALL) }
    private fun assertStopped(result: PartResult) = assertEquals(Problems.SERVER_FORGOTTEN, (result as PartResult.Failed).note)

    @Test fun `a meeting sends no further part with the old token and does not move on`() {
        speechFlow()
        val speech = meeting()
        assertTrue(part(speech, 0) is PartResult.Text)
        forget()
        assertStopped(part(speech, 1))
        assertEquals(1, seen.size)
        assertEquals(emptyList<String>(), others.toList())
    }

    @Test fun `a meeting part in the air is cancelled and the next step is not asked`() {
        speechFlow()
        val speech = meeting()
        onRequest = { forgetMidRequest(); ok().setSocketPolicy(SocketPolicy.NO_RESPONSE) }
        assertStopped(part(speech, 0))
        assertTrue(forgotten.await(10, java.util.concurrent.TimeUnit.SECONDS))
        assertEquals(1, seen.size)
        assertEquals(emptyList<String>(), others.toList())
    }

    @Test fun `a meeting stays stopped after the same server is paired again`() {
        speechFlow()
        val speech = meeting()
        assertTrue(part(speech, 0) is PartResult.Text)
        forget(); pair("old-token")
        assertStopped(part(speech, 1))
        assertEquals(1, seen.size)
        // Work started after pairing again is not held back.
        speechFlow()
        assertTrue(part(meeting(), 0) is PartResult.Text)
    }

    @Test fun `a dictation says why it stopped and sends nothing to the next step`() {
        speechFlow()
        val route = StudioRoute.capture(c, null)
        onRequest = { forgetMidRequest(); ok().setSocketPolicy(SocketPolicy.NO_RESPONSE) }
        val failure = assertThrows(Exception::class.java) { runBlocking { RoutedSpeech(c).transcribe(CapturedAudio(pcm), route) } }
        assertTrue(forgotten.await(10, java.util.concurrent.TimeUnit.SECONDS))
        assertEquals(Problems.SERVER_FORGOTTEN, failure.message)
        assertEquals(1, seen.size)
        assertEquals(emptyList<String>(), others.toList())
    }

    @Test fun `a route captured again at the end of a recording does not move on until Retry`() {
        speechFlow()
        val start = StudioRoute.capture(c, null)
        forget()
        // As the recorder does when the language changes at Stop: a fresh route, under the take's own run.
        val fresh = StudioRoute.capture(c, run = start.run!!.discardingSetup()).copy(run = start.run)
        val speak = { runBlocking { RoutedSpeech(c).transcribe(CapturedAudio(pcm), fresh) } }
        assertEquals(Problems.SERVER_FORGOTTEN, assertThrows(Exception::class.java) { speak() }.message)
        assertEquals(emptyList<String>(), others.toList())
        // The person's next tap goes on with the flow as it is now.
        assertEquals("ok", speak().text)
        assertEquals(1, others.size)
    }

    @Test fun `a shared file stops with the reason, on both destinations`() {
        speechFlow()
        val gate = object : ShareGate {
            override fun takeActive() = false
            override fun holdServer(ms: Long) {}
            override fun releaseServer(answered: Boolean) {}
        }
        val flow = StickyFlowRoute(StudioRoute.capture(c, null), gate)
        val noCloud = NoCloudRoute(StudioRoute.capture(c, null).steps.first(), null, emptySet(), emptyList(), gate)
        onRequest = { forgetMidRequest(); ok().setSocketPolicy(SocketPolicy.NO_RESPONSE) }
        assertEquals(ShareFailure.ROUTE_FORGOTTEN, (runBlocking { flow.piece(pcm.copyOf(), 0) } as PieceResult.Failed).code)
        assertTrue(forgotten.await(10, java.util.concurrent.TimeUnit.SECONDS))
        // The other route was built before Forget too, and is asked after it.
        assertEquals(ShareFailure.ROUTE_FORGOTTEN, (runBlocking { noCloud.piece(pcm.copyOf(), 1) } as PieceResult.Failed).code)
        assertEquals(1, seen.size)
        assertEquals(emptyList<String>(), others.toList())
    }

    @Test fun `polishing stops and the next step gets no text`() {
        connection("b", other.url("/v1").toString(), "other-key")
        PolishFlows.save(c, PolishFlow(1, true, listOf(FlowStep(PAIRED_SERVER_ID, addedAt = 1, id = "c-p"), FlowStep("b", addedAt = 1, id = "c-b", model = "model-b"))))
        val route = CleanupRouting.capture(c)!!
        onRequest = { r -> if (r.path!!.endsWith("/capabilities")) MockResponse().setBody(oldCaps) else { forgetMidRequest(); ok().setSocketPolicy(SocketPolicy.NO_RESPONSE) } }
        // Held here, so Forget has cancelled the request and cannot yet remove the server until polishing has ended.
        val result = synchronized(VoiceDeletionQueue.lock) {
            runBlocking { AndroidDictationCleaner(c).clean(CleanupDocument({ sequenceOf("hello there") }), route, "en", emptyList()) {} }
        }
        assertTrue(forgotten.await(10, java.util.concurrent.TimeUnit.SECONDS))
        assertEquals(emptyList<String>(), others.toList())
        assertEquals("hello there", result.text)
        assertEquals("raw_fallback", result.outcome)
    }

    /** Why the last [send] that did not work failed, for the assertion that names it. */
    private var failure = ""
    private fun send(url: String, token: String?) = runBlocking {
        val request = Request.Builder().url(url).apply { token?.let { header("Authorization", "Bearer $it") } }.build()
        val result = TextCall.send(TextCall.client(10), request)
        failure = when (result) {
            is TextResult.Ok -> ""
            is TextResult.Failed -> result.error.stackTraceToString()
            is TextResult.Http -> "status ${result.status}"
            is TextResult.TooLarge -> "answer too large"
        }
        result is TextResult.Ok
    }

    @Test fun `no request carries the forgotten token, whoever built it, until the server is paired again`() {
        forget()
        assertFalse(send("${address}v1/anything", "old-token"))
        assertEquals(emptyList<String>(), seen.toList())
        send("${address}v1/anything", "new-token").let { assertTrue("another token at the same address: $failure", it) }
        send(other.url("/v1").toString(), "old-token").let { assertTrue("the same token at another address: $failure", it) }
        pair("old-token")
        send("${address}v1/anything", "old-token").let { assertTrue("after pairing again: $failure", it) }
    }

    @Test fun `a request in the air that no one marked is cancelled`() {
        val arrived = CountDownLatch(1)
        onRequest = { arrived.countDown(); MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE) }
        var answered = true
        val call = Thread { answered = send("${address}v1/anything", "old-token") }.apply { start() }
        arrived.await()
        forget()
        // Far inside the call's own time limit: only the cancel ends it this soon.
        call.join(5_000)
        assertFalse(call.isAlive)
        assertFalse(answered)
    }

    @Test fun `another saved connection with the same address and key keeps working`() {
        connection("twin", "${address}v1", "old-token")
        forget()
        send("${address}v1/anything", "old-token").let { assertTrue(failure, it) }
    }

    @Test fun `a connection saved afterwards with that address and key works`() {
        forget()
        connection("twin", "${address}v1", "old-token")
        send("${address}v1/anything", "old-token").let { assertTrue(failure, it) }
    }

    @Test fun `a server without a key is refused only at its own address`() {
        forget(); pair(""); forget()
        assertFalse(send("${address}v1/anything", null))
        send(other.url("/v1").toString(), null).let { assertTrue(failure, it) }
        assertEquals(emptyList<String>(), seen.toList())
    }

    @Test fun `a themes run made before Forget sends nothing after pairing again`() {
        val labels = LabelsClient(LabelRoute.capture(c)!!)
        forget(); pair("old-token")
        assertNotEquals(true, runBlocking { labels.available() })
        assertEquals(emptyList<String>(), seen.toList())
    }

    @Test fun `a delete entry that cannot be read is not overwritten by a clean up`() {
        val entry = java.io.File(c.noBackupFilesDir, "voice-deletions/broken/manifest").apply { parentFile!!.mkdirs(); writeBytes(ByteArray(40) { 7 }) }
        try {
            // As after a Forget: nothing is paired. App start and the drain come here.
            c.appPrefs().edit().putString(Connections.KEY, Connection.encode(emptyList())).commit()
            VoiceDeletionQueue.forgetIfUnpaired(c)
            assertFalse("it still waits", runBlocking { VoiceDeletionQueue.drain(c) })
            assertArrayEquals(ByteArray(40) { 7 }, entry.readBytes())
        } finally { entry.parentFile!!.deleteRecursively() }
    }

    @Test fun `Forget reads an entry again before it gives up on its address`() {
        val root = java.io.File(c.cacheDir, "fs-again-${System.nanoTime()}")
        val android = AesHistoryCipher.android()
        VoiceRecordingStore(root, android).importMember("one", "manifest", "{\"id\":\"one\",\"server\":\"$address\",\"key\":\"old-token\",\"http\":true}".toByteArray())
        var failures = 1
        val once = object : HistoryCipher {
            override fun encrypt(bytes: ByteArray, aad: ByteArray) = android.encrypt(bytes, aad)
            override fun decrypt(bytes: ByteArray, aad: ByteArray) = if (failures-- > 0) throw java.security.GeneralSecurityException() else android.decrypt(bytes, aad)
        }
        VoiceDeletionQueue.forget(VoiceRecordingStore(root, once))
        val stored = org.json.JSONObject(String(VoiceRecordingStore(root, android).read("one", "manifest")))
        assertEquals(address, stored.getString("server")); assertEquals("", stored.getString("key"))
        root.deleteRecursively()
    }

    @Test fun `the token is cleared while the connection is still there, so a failed clear can be tried again`() {
        val prefs = c.getSharedPreferences("babbleflow_secure", android.content.Context.MODE_PRIVATE)
        var presentAtClear: Boolean? = null
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == "profile_$PAIRED_SERVER_ID" && !prefs.contains(key)) presentAtClear = Connections.get(c, PAIRED_SERVER_ID) != null
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        forget()
        prefs.unregisterOnSharedPreferenceChangeListener(listener)
        assertEquals(true, presentAtClear)
    }
}

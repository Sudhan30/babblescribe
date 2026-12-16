package dev.sudharsana.babbleflow

import okhttp3.Dns
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.net.InetAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** E-007: with no writing connection chosen, voice commands use the paired server like Rewrite and the draft tools do. No request leaves the machine. */
class VoiceCommandPairedServerTest : PolishStylesFixture() {
    private lateinit var server: MockWebServer
    private val seen = mutableListOf<RecordedRequest>()
    private val oldDns = TextCall.ownNetworkDns
    /** Every name the own network resolver was asked about: proves the gate ran, which an unreachable host alone would not. */
    private val asked = mutableListOf<String>()

    @Before fun start() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                seen += request
                return MockResponse().setBody(JSONObject().put("text", "Send the report tomorrow.").put("style", "clean").put("format", "note").toString())
            }
        }
        server.start()
    }
    @After fun stop() { server.shutdown(); TextCall.ownNetworkDns = oldDns }

    /** The mock server speaks plain HTTP on loopback, which the play flavor refuses by design, so these tests run in the oss flavor only. */
    private fun pairLocal() {
        org.junit.Assume.assumeTrue(Distribution.allowPlainHttp)
        c.saveConnection(ProviderProfile(PAIRED_SERVER_ID, "Paired", "speech", "transcription", server.url("/v1").toString(), "whisper-large-v3", allowHttp = true, allowNoKey = true), "")
    }
    private fun pairPublic() {
        c.saveConnection(ProviderProfile(PAIRED_SERVER_ID, "Paired", "speech", "transcription", "https://gpu.example.com/v1", "whisper-large-v3", allowNoKey = true), "")
    }
    private fun cloudAllowed(allowed: Boolean) {
        c.saveConnection(ProviderProfile("sp", "Speech", "speech", "transcription", "https://nas.local/v1", "w", allowNoKey = true), "")
        SpeechFlows.save(c, SpeechFlow(2, listOf(FlowStep("sp", addedAt = 1, model = "w")))); assertTrue(SpeechFlows.setCloudAllowed(c, allowed))
    }
    private fun command(privateTake: Boolean = false): CommandProcessor.Result {
        val target = WritingChoices.resolve(c) as WritingChoices.Target.Paired
        var result: CommandProcessor.Result? = null
        val done = CountDownLatch(1)
        CommandProcessor.processPaired(c, "send the report tomorrow", "make it formal", target.config to target.key, privateTake) { result = it; done.countDown() }
        assertTrue("the command finished", done.await(10, TimeUnit.SECONDS))
        return result!!
    }

    @Test fun `a paired server with no writing choice is where a command goes`() {
        pairLocal()
        assertNull(WritingChoices.load(c))
        assertTrue(WritingChoices.resolve(c) is WritingChoices.Target.Paired)
        val r = command()
        assertEquals("Send the report tomorrow.", r.text)
        assertEquals("exactly one request", 1, server.requestCount)
        val request = seen.single()
        assertTrue(request.path!!.endsWith("/text/rewrites"))
        val body = JSONObject(request.body.readUtf8())
        assertEquals("send the report tomorrow", body.getString("text"))
        assertTrue("make it formal" in body.getString("instructions"))
    }

    @Test fun `a chosen writing connection still wins over the paired server`() {
        pairLocal()
        val own = ProviderProfile("nas", "NAS", "text", "chat", "https://box.ts.net/v1", "m", allowNoKey = true)
        c.saveConnection(own, ""); c.selectWriting(own)
        assertTrue(WritingChoices.resolve(c) is WritingChoices.Target.Connection)
    }

    @Test fun `no choice and no paired server resolves to nothing`() {
        assertNull(WritingChoices.resolve(c))
    }

    @Test fun `Phone and my server only still reaches a server on the own network`() {
        pairLocal(); cloudAllowed(false)
        assertEquals("Send the report tomorrow.", command().text)
        assertEquals(1, server.requestCount)
    }

    @Test fun `Phone and my server only does not hold the paired server to the own network`() {
        pairPublic(); cloudAllowed(false)
        TextCall.ownNetworkDns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> { asked += hostname; return listOf(InetAddress.getByAddress(hostname, byteArrayOf(8, 8, 8, 8))) }
        }
        val r = command()
        // The address check never ran: the paired server is the user's own and is trusted at any address (the test host itself does not exist, so the call fails on its own).
        assertTrue("the own network resolver was not used", asked.isEmpty())
        assertFalse(r.error.orEmpty(), "own network" in r.error.orEmpty())
    }

    @Test fun `On this phone only sends nothing at all`() {
        pairLocal()
        c.appPrefs().edit().putBoolean(PhoneOnly.KEY, true).commit()
        val r = command()
        assertNull(r.text); assertEquals(PhoneOnly.COMMAND_PAUSED, r.error)
        assertEquals(0, server.requestCount)
    }

    @Test fun `a result that drops a negation is refused`() {
        pairLocal()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse().setBody(JSONObject().put("text", "Send the report tomorrow.").toString())
        }
        var result: CommandProcessor.Result? = null
        val done = CountDownLatch(1)
        val target = WritingChoices.resolve(c) as WritingChoices.Target.Paired
        CommandProcessor.processPaired(c, "do not send the report tomorrow", "make it formal", target.config to target.key, false) { result = it; done.countDown() }
        assertTrue(done.await(10, TimeUnit.SECONDS))
        assertNull(result!!.text); assertEquals(TextMeaning.MESSAGE, result!!.error)
    }

    // Rewrite and the draft tools use the same paired server rule (TranscriptRewrite.rewrite, useServer).

    private fun rewrite(format: String = "note") = kotlinx.coroutines.runBlocking {
        runCatching { TranscriptRewrite.rewrite(c, "send the report tomorrow", "clean", true, format, privateTake = false) }
    }
    private fun publicDns() {
        TextCall.ownNetworkDns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> { asked += hostname; return listOf(InetAddress.getByAddress(hostname, byteArrayOf(8, 8, 8, 8))) }
        }
    }

    @Test fun `Rewrite under Phone and my server only does not hold the paired server to the own network`() {
        pairPublic(); cloudAllowed(false); publicDns()
        val r = rewrite()
        assertFalse(r.exceptionOrNull()?.message.orEmpty(), "own network" in r.exceptionOrNull()?.message.orEmpty())
        assertTrue("the own network resolver was not used", asked.isEmpty())
    }

    @Test fun `Rewrite probes the paired server without the own network check under Phone and my server only`() {
        pairPublic(); cloudAllowed(false); publicDns(); RewriteCapability.clearCache()
        val r = rewrite("concise")
        assertTrue(r.isFailure)
        assertTrue("the capability probe did not use the own network resolver", asked.isEmpty())
    }

    @Test fun `the paired server is reached under Phone and my server only even when the own network resolver would refuse the name`() {
        pairLocal(); cloudAllowed(false); publicDns()
        assertEquals("Send the report tomorrow.", command().text)
        assertEquals("Send the report tomorrow.", rewrite().getOrNull())
        assertEquals("one command and one rewrite reached the server", 2, server.requestCount)
        assertTrue("the own network resolver was not used", asked.isEmpty())
    }

    @Test fun `Rewrite still reaches a server on the own network under Phone and my server only`() {
        pairLocal(); cloudAllowed(false)
        assertEquals("Send the report tomorrow.", rewrite().getOrNull())
        assertEquals(1, server.requestCount)
    }

    @Test fun `Phone and my server only turned on after the take began does not hold the paired server at send`() {
        pairPublic(); cloudAllowed(true) // the take began with cloud allowed
        val target = WritingChoices.resolveForCommand(c) as WritingChoices.Target.Paired
        cloudAllowed(false) // the user switched it on mid take
        publicDns()
        var result: CommandProcessor.Result? = null
        val done = CountDownLatch(1)
        CommandProcessor.processPaired(c, "send the report tomorrow", "make it formal", target.config to target.key, false) { result = it; done.countDown() }
        assertTrue(done.await(10, TimeUnit.SECONDS))
        assertTrue("the own network resolver was not used", asked.isEmpty())
        assertFalse(result!!.error.orEmpty(), "own network" in result!!.error.orEmpty())
    }

    @Test fun `a chosen connection that no longer resolves refuses and never falls back to the paired server`() {
        pairLocal()
        c.appPrefs().edit().putString(WritingChoices.KEY, WritingChoice(1, "gone", "m").json().toString()).commit()
        assertNull(WritingChoices.resolveForCommand(c))
    }

    @Test fun `no choice at all lets a command use the paired server`() {
        pairLocal()
        assertTrue(WritingChoices.resolveForCommand(c) is WritingChoices.Target.Paired)
    }
}

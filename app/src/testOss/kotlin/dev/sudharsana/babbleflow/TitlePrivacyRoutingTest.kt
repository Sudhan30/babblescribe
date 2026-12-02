package dev.sudharsana.babbleflow

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Neon E-002: Suggest title keeps note text off cloud hosts in a Private session, skips a phone polishing step, and uses the paired server. */
class TitlePrivacyRoutingTest : PolishStylesFixture() {
    private val note = "We need to pay the rent and also fix the leaking tap in the kitchen before the weekend. " + "Then call the plumber again. ".repeat(4)
    private val hosted = ProviderProfile("or", "OpenRouter", "text", "chat", "https://openrouter.ai/api/v1", "m", allowNoKey = true)
    private fun reply(title: String) = MockResponse().setBody(JSONObject().put("choices", JSONArray().put(JSONObject().put("finish_reason", "stop")
        .put("message", JSONObject().put("content", title)))).toString())
    private fun phonePolish(block: () -> Unit) {
        val gib = 1024L * 1024 * 1024
        val before = LocalPhoneModel.deviceProvider
        LocalPhoneModel.deviceProvider = { LocalPolishDevice(listOf("arm64-v8a"), 12 * gib, 50 * gib) }
        try {
            PolishFlows.save(c, PolishFlow(1, true, listOf(FlowStep(PHONE_TARGET, addedAt = 1, id = "phone-polish"))))
            block()
        } finally { LocalPhoneModel.deviceProvider = before }
    }

    @Test fun `a Private session sends no title request to a cloud writing connection`() {
        c.saveConnection(hosted, ""); c.selectWriting(hosted)
        val before = TitleButtonRoute.capture(c, false)
        assertTrue("off a private session the hosted connection is a candidate", before is TitleButtonRoute.Ready)
        // Even a route captured before the session started (a stale one) reaches no host: the call is refused by the own network rule.
        val stale = (before as TitleButtonRoute.Ready).route.copy(ownNetworkOnly = true)
        val lookups = java.util.concurrent.atomic.AtomicInteger()
        val saved = TextCall.ownNetworkDns
        TextCall.ownNetworkDns = object : okhttp3.Dns { override fun lookup(hostname: String): List<java.net.InetAddress> { lookups.incrementAndGet(); return listOf(java.net.InetAddress.getByAddress(hostname, byteArrayOf(8, 8, 8, 8))) } }
        try {
            assertEquals(TitleButtonRoute.Unavailable(UserText.CLOUD_OFF_PRIVATE), TitleButtonRoute.capture(c, true))
            assertEquals("capturing builds nothing and resolves nothing", 0, lookups.get())
            assertNull(runBlocking { TitleSuggester(c).suggest(stale, note, "en") })
            assertTrue("the stale route did resolve, and the rule refused the address", lookups.get() >= 1)
        } finally { TextCall.ownNetworkDns = saved }
    }
    @Test fun `a Private session skips a cloud polishing step too`() {
        c.saveConnection(hosted, ""); PolishFlows.choose(c, true, "or", "m")
        assertEquals(TitleButtonRoute.Unavailable(UserText.CLOUD_OFF_PRIVATE), TitleButtonRoute.capture(c, true))
    }
    @Test fun `a Private session still titles through a writing connection on the own network, held to it`() {
        MockWebServer().use { server ->
            server.enqueue(reply("Rent and repairs")); server.start()
            val p = profile(server); c.saveConnection(p, ""); c.selectWriting(p)
            val route = (TitleButtonRoute.capture(c, true) as TitleButtonRoute.Ready).route
            assertTrue(route.ownNetworkOnly)
            assertEquals("Rent and repairs", runBlocking { TitleSuggester(c).suggest(route.copy(report = CleanupReport("r", true, 0)), note, "en") })
            assertEquals(1, server.requestCount)
        }
    }
    @Test fun `a phone polishing step 1 falls back to the writing connection and the title request goes there`() {
        MockWebServer().use { server ->
            server.enqueue(reply("Rent and repairs")); server.start()
            val p = profile(server); c.saveConnection(p, ""); c.selectWriting(p)
            phonePolish {
                val route = (TitleButtonRoute.capture(c) as TitleButtonRoute.Ready).route
                assertEquals(p.id, route.profile?.id); assertFalse(route.phoneModel)
                assertEquals("Rent and repairs", runBlocking { TitleSuggester(c).suggest(route, note, "en") })
                assertEquals(1, server.requestCount)
            }
        }
    }
    @Test fun `a phone polishing step 1 with Writing on the paired server uses the paired server`() {
        MockWebServer().use { server ->
            val caps = """{"cleanup":{"enabled":true},"title":{"enabled":true,"prompt_version":"title-v1","max_chars":6000}}"""
            server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest) =
                    if (request.path!!.endsWith("/capabilities")) MockResponse().setBody(caps) else MockResponse().setBody("""{"title":"Rent and repairs","model":"m"}""")
            }
            server.start()
            c.saveConnection(ProviderProfile(PAIRED_SERVER_ID, "Paired", "speech", "transcription", server.url("/v1").toString(), "whisper-large-v3", allowHttp = true, allowNoKey = true), "")
            phonePolish {
                val route = (TitleButtonRoute.capture(c) as TitleButtonRoute.Ready).route
                assertNotNull(route.paired); assertNull(route.profile)
                assertEquals("Rent and repairs", runBlocking { TitleSuggester(c).suggest(route, note, "en") })
            }
        }
    }
    @Test fun `with polishing off and the paired server paired the paired server is used, nothing chosen when none is paired`() {
        assertEquals(TitleButtonRoute.Unavailable(TitleButtonRoute.NOTHING_CHOSEN), TitleButtonRoute.capture(c))
        MockWebServer().use { server ->
            server.start()
            c.saveConnection(ProviderProfile(PAIRED_SERVER_ID, "Paired", "speech", "transcription", server.url("/v1").toString(), "whisper-large-v3", allowHttp = true, allowNoKey = true), "")
            val route = (TitleButtonRoute.capture(c) as TitleButtonRoute.Ready).route
            assertNotNull(route.paired); assertFalse(route.ownNetworkOnly)
        }
    }
    @Test fun `polishing step 1 on the paired server follows the same rule as the paired fallback`() {
        MockWebServer().use { server ->
            server.start()
            c.saveConnection(ProviderProfile(PAIRED_SERVER_ID, "Paired", "speech", "transcription", server.url("/v1").toString(), "whisper-large-v3", allowHttp = true, allowNoKey = true), "")
            PolishFlows.choose(c, true, PAIRED_SERVER_ID, "")
            SpeechFlows.save(c, SpeechFlows.load(c).copy(cloudAllowed = false))
            val under = (TitleButtonRoute.capture(c) as TitleButtonRoute.Ready).route
            assertNotNull(under.paired); assertFalse("the switch does not pin the paired polish route", under.ownNetworkOnly)
            val private = (TitleButtonRoute.capture(c, true) as TitleButtonRoute.Ready).route
            assertNotNull(private.paired); assertTrue("a Private session still does", private.ownNetworkOnly)
        }
    }
    @Test fun `a Private session holds the paired server to the own network but Phone and my server only does not`() {
        MockWebServer().use { server ->
            server.start()
            c.saveConnection(ProviderProfile(PAIRED_SERVER_ID, "Paired", "speech", "transcription", server.url("/v1").toString(), "whisper-large-v3", allowHttp = true, allowNoKey = true), "")
            assertTrue((TitleButtonRoute.capture(c, true) as TitleButtonRoute.Ready).route.ownNetworkOnly)
            SpeechFlows.save(c, SpeechFlows.load(c).copy(cloudAllowed = false))
            val route = (TitleButtonRoute.capture(c) as TitleButtonRoute.Ready).route
            // The user's own paired server is trusted at any address under the switch, so a name that resolves publicly is not refused.
            assertFalse(route.ownNetworkOnly)
            assertTrue(TextGate.ownNetworkOnly(false, false)); assertFalse(TextGate.pairedOwnNetworkOnly(false)); assertTrue(TextGate.pairedOwnNetworkOnly(true))
            val saved = TextCall.ownNetworkDns
            TextCall.ownNetworkDns = object : okhttp3.Dns { override fun lookup(hostname: String) = listOf(java.net.InetAddress.getByAddress(hostname, byteArrayOf(8, 8, 8, 8))) }
            try { runBlocking { TitleSuggester(c).suggest(route, note, "en") }; assertTrue("the paired server was contacted", server.requestCount >= 1) } finally { TextCall.ownNetworkDns = saved }
        }
    }
}

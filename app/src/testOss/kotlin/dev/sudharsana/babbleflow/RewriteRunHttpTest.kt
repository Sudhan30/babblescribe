package dev.sudharsana.babbleflow

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** ADR-010 H5 against mock servers on plain HTTP (the oss build): the real requests, the capability gate and the usage rows. */
class RewriteRunHttpTest : PolishStylesFixture() {
    private val note = "We will not move the launch to Friday because the vendor is late, and the whole team agreed to wait for the new parts."

    /** A paired server: capabilities are [caps]; every rewrite request is kept and answered with [reply]. */
    private class Server(val caps: String, val reply: (JSONObject) -> String) : Dispatcher() {
        val rewrites = mutableListOf<JSONObject>()
        override fun dispatch(request: RecordedRequest): MockResponse {
            if (request.path!!.endsWith("/capabilities")) return MockResponse().setBody(caps)
            val body = JSONObject(request.body.readUtf8()); rewrites += body
            return MockResponse().setBody(JSONObject().put("text", reply(body)).put("model", "srv").toString())
        }
    }
    /** A chat endpoint for rewrites: every request is kept and answered with [reply]. */
    private class Chat(val reply: () -> String) : Dispatcher() {
        val bodies = mutableListOf<String>()
        override fun dispatch(request: RecordedRequest): MockResponse {
            bodies += request.body.readUtf8()
            return MockResponse().setBody(JSONObject().put("choices", org.json.JSONArray().put(JSONObject().put("finish_reason", "stop")
                .put("message", JSONObject().put("content", reply())))).toString())
        }
        fun system(i: Int) = JSONObject(bodies[i]).getJSONArray("messages").getJSONObject(0).getString("content")
    }
    private val withConcise = """{"rewrite":{"formats":["note","email","message","summary","actions","concise"]}}"""
    private val withoutConcise = """{"rewrite":{"enabled":true}}"""
    private fun paired(server: MockWebServer) {
        RewriteCapability.clearCache()
        c.saveConnection(ProviderProfile(PAIRED_SERVER_ID, "Paired", "speech", "transcription", server.url("/v1").toString(), "whisper-large-v3", allowHttp = true, allowNoKey = true), "")
    }
    private fun writing(server: MockWebServer) { val p = profile(server); c.saveConnection(p, ""); c.activateText(p, true) }
    private fun plan(format: String) = runBlocking { RewriteRun.plan(c, format, false) }
    private fun run(format: String, text: String = note, private: Boolean = false) = runBlocking { RewriteRun.run(c, format, text, private) }

    // The paired route waits for the capability

    @Test fun `the paired route stays off for Make concise until the capability lists it`() {
        MockWebServer().use { server ->
            val srv = Server(withoutConcise) { "x" }; server.dispatcher = srv; paired(server)
            assertEquals(TranscriptRewrite.SERVER_CANNOT, (plan("concise") as RewritePlan.Refused).reason)
            assertTrue("Summarize is an old format and needs no listing", plan("summary") is RewritePlan.Ready)
            val r = run("concise")
            assertFalse(r.keepable); assertEquals(TranscriptRewrite.SERVER_CANNOT, r.line)
            assertTrue("nothing was sent", srv.rewrites.isEmpty()); assertTrue(sink.rows.isEmpty())
        }
    }
    @Test fun `the rewrite call itself refuses concise to a server that does not list it`() {
        MockWebServer().use { server ->
            val srv = Server(withoutConcise) { "x" }; server.dispatcher = srv; paired(server)
            val e = assertThrows(IllegalStateException::class.java) { runBlocking { TranscriptRewrite.rewrite(c, note, "clean", true, "concise", "", false) } }
            assertEquals(TranscriptRewrite.SERVER_CANNOT, e.message); assertTrue(srv.rewrites.isEmpty())
        }
    }
    @Test fun `once the capability lists concise the paired route sends it with no instructions and logs one rewrite row`() {
        MockWebServer().use { server ->
            c.appPrefs().edit().putString("custom_instructions", "SECRET-INSTRUCTIONS").commit()
            val srv = Server(withConcise) { "Launch will not move; vendor late." }; server.dispatcher = srv; paired(server)
            val ready = plan("concise") as RewritePlan.Ready
            assertTrue(ready.useServer); assertTrue(ready.line.startsWith("Goes to your server ("))
            val r = run("concise")
            assertTrue(r.line, r.keepable); assertEquals("Launch will not move; vendor late.", r.after); assertEquals("concise", r.style)
            val sent = srv.rewrites.single()
            assertEquals("concise", sent.getString("format")); assertEquals("clean", sent.getString("style")); assertEquals("", sent.getString("instructions"))
            assertFalse(sent.toString().contains("SECRET-INSTRUCTIONS"))
            assertEquals(listOf("rewrite"), sink.rows.map { it.feature }); assertTrue(sink.privates.isEmpty())
        }
    }
    @Test fun `a paired answer that is not shorter, or drops the only not, is refused after the call`() {
        MockWebServer().use { server ->
            val srv = Server(withConcise) { note + " Also more words." }; server.dispatcher = srv; paired(server)
            assertEquals(TranscriptRewrite.NOT_SHORTER, run("concise").line)
            val dropping = Server(withConcise) { "The launch moves to Friday." }; server.dispatcher = dropping
            assertEquals(TranscriptRewrite.DROPPED_NEGATION, run("summary").line)
        }
    }
    @Test fun `a Private session's paired rewrite goes to the totals only`() {
        MockWebServer().use { server ->
            server.dispatcher = Server(withConcise) { "Launch will not move; vendor late." }; paired(server)
            assertTrue(run("concise", private = true).keepable)
            assertTrue(sink.rows.isEmpty()); assertEquals("rewrite", sink.privates.single().feature)
        }
    }

    // A writing model

    @Test fun `a writing model gets the note once, without writing instructions, and logs one rewrite row`() {
        MockWebServer().use { server ->
            c.appPrefs().edit().putString("custom_instructions", "SECRET-INSTRUCTIONS").commit()
            val echo = Chat { "Launch will not move; vendor late." }; server.dispatcher = echo; writing(server)
            val r = run("summary")
            assertTrue(r.line, r.keepable); assertEquals("Launch will not move; vendor late.", r.after)
            assertEquals(1, echo.bodies.size); assertFalse(echo.bodies.single().contains("SECRET-INSTRUCTIONS"))
            assertFalse(echo.system(0).contains("Additional writing preferences"))
            assertEquals(listOf("rewrite"), sink.rows.map { it.feature }); assertTrue(sink.privates.isEmpty())
        }
    }
    @Test fun `with a writing model a longer concise result and a dropped negation are refused, and a kept negation is accepted`() {
        MockWebServer().use { server ->
            writing(server)
            server.dispatcher = Chat { "$note And then some." }; assertEquals(TranscriptRewrite.NOT_SHORTER, run("concise").line)
            server.dispatcher = Chat { "The launch moves to Friday." }; assertEquals(TranscriptRewrite.DROPPED_NEGATION, run("summary").line)
            server.dispatcher = Chat { "The launch will not move." }
            assertTrue(run("summary").keepable)
        }
    }
    @Test fun `a Private session's rewrite with an own network model writes no per call row`() {
        MockWebServer().use { server ->
            server.dispatcher = Chat { "The launch will not move." }; writing(server)
            assertTrue(run("summary", private = true).keepable)
            assertTrue(sink.rows.isEmpty()); assertEquals("rewrite", sink.privates.single().feature)
        }
    }
    @Test fun `the numbers and Tamil checks still refuse a rewrite`() {
        MockWebServer().use { server ->
            writing(server)
            server.dispatcher = Chat { "Launch not moving on the 17th." }; assertTrue(run("summary").line.contains("introduced a number"))
            server.dispatcher = Chat { "Not moving." }
            assertTrue(run("concise", "நாங்கள் வெள்ளிக்கிழமை மாற்ற மாட்டோம், not for now, because of the vendor delay again").line.contains("lost text in your original script"))
        }
    }
    @Test fun `a paired rewrite is sized from the server's cold start and never below 180 seconds`() {
        assertEquals(180_000, VoiceServerClient.textClient.callTimeoutMillis)
        assertEquals(180L, RewriteCapability.callSeconds(null as Double?))
        assertEquals(180L + 120, RewriteCapability.callSeconds(RewriteCapability.startup(JSONObject("""{"cleanup":{"startup_seconds":120}}"""))))
        assertEquals("capped at ten minutes", 180L + 600, RewriteCapability.callSeconds(RewriteCapability.startup(JSONObject("""{"cleanup":{"startup_seconds":99999}}"""))))
        assertNull(RewriteCapability.startup(JSONObject("""{"cleanup":{"startup_seconds":-5}}"""))); assertNull(RewriteCapability.startup(JSONObject("""{}""")))
    }
    @Test fun `the call limit reads the live capability answer`() {
        MockWebServer().use { server ->
            server.dispatcher = Server("""{"rewrite":{"formats":["concise"]},"cleanup":{"startup_seconds":90}}""") { "x" }; paired(server)
            assertEquals("unknown until the server has answered", 180L, RewriteCapability.callSecondsKnown(c))
            assertEquals(270L, runBlocking { RewriteCapability.callSeconds(c) })
            assertEquals(270L, RewriteCapability.callSecondsKnown(c))
        }
    }
}

package dev.sudharsana.babbleflow

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** ADR-009 S6 against mock servers on plain HTTP (the oss build): the real requests, usage rows and the paired contract. */
class PolishSampleHttpTest : PolishStylesFixture() {
    private fun run(style: PolishStyle, sample: String = "um buy milk", privateSession: Boolean = false) =
        runBlocking { PolishSample.run(c, style, sample, privateSession) }

    @Test fun `a sample is one request, one polish row, and no dictionary`() {
        MockWebServer().use { server ->
            val echo = Echo { "Buy milk." }; server.dispatcher = echo; route(server)
            val result = run(PolishStyle(PolishStyles.LIGHT))
            assertTrue(result.accepted); assertEquals("Buy milk.", result.after); assertEquals("Accepted", result.verdict)
            assertEquals(1, echo.bodies.size); assertEquals("um buy milk", echo.user(0).getString("target")); assertEquals(0, echo.user(0).getJSONArray("dictionary").length())
            assertEquals(listOf("polish"), sink.rows.map { it.feature }); assertTrue(sink.privates.isEmpty())
        }
    }
    @Test fun `in a Private session the row goes to the totals only`() {
        MockWebServer().use { server ->
            server.dispatcher = Echo { "Buy milk." }; route(server)   // a localhost step is an own network step, so the session may use it
            val result = run(PolishStyle(PolishStyles.LIGHT), privateSession = true)
            assertTrue(result.accepted)
            assertTrue("no per call row", sink.rows.isEmpty()); assertEquals(1, sink.privates.size)
        }
    }
    @Test fun `the paired old server runs Polished as Light and sends no style`() {
        MockWebServer().use { server ->
            pair(server); val paired = Paired(oldCaps) { ok("Buy milk.") }; server.dispatcher = paired
            val result = run(PolishStyle(PolishStyles.POLISHED))
            assertTrue(result.accepted); assertEquals("Accepted · your paired server ran Light polish instead", result.verdict)
            assertFalse(paired.cleanup.single().has("style")); assertEquals(listOf("polish"), sink.rows.map { it.feature })
        }
    }
    @Test fun `the paired old server gets no request for Custom and the notice is shown`() {
        MockWebServer().use { server ->
            pair(server); val paired = Paired(oldCaps) { ok("Buy milk.") }; server.dispatcher = paired
            val result = run(PolishStyle(PolishStyles.CUSTOM, "Make bullets"))
            assertFalse(result.accepted); assertNull(result.after)
            assertEquals("Your server cannot follow a custom style yet · original words kept", result.verdict)
            assertTrue(paired.cleanup.isEmpty()); assertTrue(sink.rows.isEmpty())
        }
    }
    @Test fun `a paired Custom answer is checked again here whatever the server says`() {
        MockWebServer().use { server ->
            pair(server); server.dispatcher = Paired(newCaps) { ok("I'm sorry, but I can't help with that request.", "custom") }
            val result = run(PolishStyle(PolishStyles.CUSTOM, "Make bullets"))
            assertFalse(result.accepted); assertNull(result.after)
            assertEquals("Your custom style answered like a chat reply · original words kept", result.verdict)
            server.dispatcher = Paired(newCaps) { ok("- Buy milk", "custom") }
            val fine = run(PolishStyle(PolishStyles.CUSTOM, "Make bullets"), "buy milk")
            assertTrue(fine.accepted); assertEquals("- Buy milk", fine.after)
        }
    }
    @Test fun `nothing is stored by a sample`() {
        MockWebServer().use { server ->
            server.dispatcher = Echo { "Buy milk." }; route(server)
            awaitStartupStamp(c)
            val before = c.appPrefs().all.toMap()
            run(PolishStyle(PolishStyles.LIGHT))
            assertEquals(before, c.appPrefs().all.toMap())
        }
    }
}

package dev.sudharsana.babbleflow

import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Polished in a language uses the writing connection and every gate a rewrite has. Nothing here touches a network. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PolishedInRunTest : PolishStylesFixture() {
    private val hosted = ProviderProfile("or", "OpenRouter", "text", "chat", "https://openrouter.ai/api/v1", "m", allowNoKey = true)
    private val own = ProviderProfile("nas", "NAS", "text", "chat", "https://box.ts.net/v1", "m", allowNoKey = true)
    private val oldCall = RewriteRun.polishedCall
    @After fun restore() { RewriteRun.polishedCall = oldCall }
    private class Calls { val list = mutableListOf<List<Any>>() }
    private fun fake(answer: String = "Meet at 11.", calls: Calls = Calls()): Calls {
        RewriteRun.polishedCall = { _, text, code, server, private -> calls.list += listOf(text, code, server, private); answer }
        return calls
    }
    private fun gate(allowed: Boolean) {
        val speech = ProviderProfile("sp", "Speech", "speech", "transcription", "https://nas.local/v1", "w", allowNoKey = true)
        c.saveConnection(speech, "")
        SpeechFlows.save(c, SpeechFlow(2, listOf(FlowStep("sp", addedAt = 1, model = "w")))); assertTrue(SpeechFlows.setCloudAllowed(c, allowed))
    }
    private fun useHosted() { c.saveConnection(hosted, ""); c.activateText(hosted, true) }
    private fun plan(code: String = "en", private: Boolean = false) = runBlocking { RewriteRun.plan(c, PolishedIn.FORMAT, private, code) }
    private fun run(code: String = "en", note: String = "Treffen um 11 Uhr", private: Boolean = false, shown: String? = null) =
        runBlocking { RewriteRun.run(c, PolishedIn.FORMAT, note, private, shown, code) }

    @Test fun `a cloud writing model is refused under Phone and my server only and in a Private session`() {
        useHosted(); gate(false)
        assertEquals("Cloud writing is off while Phone and my server only is on. Choose a writing connection on your own network.", (plan() as RewritePlan.Refused).reason)
        gate(true)
        assertEquals("Cloud writing is off while a Private session is on. Finish or discard the private take or turn the switch off on the Recorder, or choose a writing connection on your own network.", (plan(private = true) as RewritePlan.Refused).reason)
        assertTrue(plan() is RewritePlan.Ready)
    }
    @Test fun `a refused plan sends nothing`() {
        useHosted(); gate(false)
        val calls = fake()
        val r = run()
        assertFalse(r.keepable); assertTrue(r.line.startsWith("Cloud writing is off")); assertTrue(calls.list.isEmpty())
        gate(true)
        val p = run(private = true)
        assertFalse(p.keepable); assertTrue(calls.list.isEmpty())
    }
    @Test fun `a writing model on your own network is allowed in a Private session`() {
        c.saveConnection(own, ""); c.activateText(own, true); gate(true)
        val ready = plan(private = true) as RewritePlan.Ready
        assertTrue(ready.line.contains("stays on your own network"))
        val calls = fake()
        assertTrue(run(private = true).keepable); assertEquals(true, calls.list.single()[3])
    }
    @Test fun `no route says to choose a writing connection`() {
        assertEquals(RewriteRun.NEEDS_SERVER, (plan() as RewritePlan.Refused).reason)
    }
    @Test fun `a run files the result under the language style and passes the language`() {
        useHosted(); gate(true)
        val calls = fake()
        val shown = (plan("hi") as RewritePlan.Ready).line
        val r = run("hi", shown = shown)
        assertTrue(r.keepable); assertEquals("polished_in_hi", r.style); assertEquals("Meet at 11.", r.after)
        assertEquals(listOf("Treffen um 11 Uhr", "hi", false, false), calls.list.single())
    }
    @Test fun `a route that moved since the line was shown sends nothing`() {
        useHosted(); gate(true)
        val calls = fake()
        val r = run(shown = "Sends this note to Somewhere (else.example). Their terms apply. May be charged.")
        assertFalse(r.keepable); assertTrue(r.line.startsWith("Where this goes changed")); assertTrue(calls.list.isEmpty())
    }
    @Test fun `a refusal from the checks keeps the original`() {
        useHosted(); gate(true)
        RewriteRun.polishedCall = { _, _, _, _, _ -> throw IllegalArgumentException(PolishedIn.CHANGED_NUMBER) }
        val r = run()
        assertFalse(r.keepable); assertNull(r.after); assertEquals(PolishedIn.CHANGED_NUMBER, r.line)
    }
    @Test fun `the language belongs only to polished_in`() {
        assertThrows(IllegalArgumentException::class.java) { runBlocking { RewriteRun.plan(c, "concise", false, "en") } }
        assertThrows(IllegalArgumentException::class.java) { runBlocking { RewriteRun.plan(c, PolishedIn.FORMAT, false, null) } }
        assertThrows(IllegalArgumentException::class.java) { runBlocking { RewriteRun.plan(c, PolishedIn.FORMAT, false, "xx") } }
    }
    @Test fun `the capability block parses the language list`() {
        val caps = org.json.JSONObject("""{"rewrite":{"formats":["note","polished_in"],"polished_in_languages":["en","ta"]}}""")
        assertEquals(setOf("note", "polished_in"), RewriteCapability.parse(caps)); assertEquals(setOf("en", "ta"), RewriteCapability.parseLanguages(caps))
        assertEquals(emptySet<String>(), RewriteCapability.parseLanguages(org.json.JSONObject("""{"rewrite":{"formats":["note"]}}""")))
    }
}

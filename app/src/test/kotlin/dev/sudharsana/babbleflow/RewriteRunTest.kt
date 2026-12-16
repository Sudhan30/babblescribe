package dev.sudharsana.babbleflow

import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

/** ADR-010 H5: Make concise and Summarize on a saved note. These tests send nothing over a network. */
class RewriteRunTest : PolishStylesFixture() {
    private val hosted = ProviderProfile("or", "OpenRouter", "text", "chat", "https://openrouter.ai/api/v1", "m", allowNoKey = true)
    private val own = ProviderProfile("nas", "NAS", "text", "chat", "https://box.ts.net/v1", "m", allowNoKey = true)
    private val oldCall = RewriteRun.call
    @After fun restore() { RewriteRun.call = oldCall }

    private class Calls { val list = mutableListOf<List<Any>>() }
    private fun fake(answer: String = "Short.", calls: Calls = Calls()): Calls {
        RewriteRun.call = { _, text, format, server, private -> calls.list += listOf(text, format, server, private); answer }
        return calls
    }
    private fun gate(allowed: Boolean) {
        val speech = ProviderProfile("sp", "Speech", "speech", "transcription", "https://nas.local/v1", "w", allowNoKey = true)
        c.saveConnection(speech, "")
        SpeechFlows.save(c, SpeechFlow(2, listOf(FlowStep("sp", addedAt = 1, model = "w")))); assertTrue(SpeechFlows.setCloudAllowed(c, allowed))
    }
    private fun useHosted() { c.saveConnection(hosted, ""); c.activateText(hosted, true) }
    private fun plan(format: String, private: Boolean = false) = runBlocking { RewriteRun.plan(c, format, private) }
    private fun run(format: String, note: String = "a long rambling note about the plan", private: Boolean = false, shown: String? = null) =
        runBlocking { RewriteRun.run(c, format, note, private, shown) }

    // The shorter and negation rules

    @Test fun `a concise result that is not shorter is refused`() {
        val e = assertThrows(IllegalArgumentException::class.java) { TranscriptRewrite.validateShape("concise", "one two three", "one two three four") }
        assertEquals(TranscriptRewrite.NOT_SHORTER, e.message)
        assertThrows(IllegalArgumentException::class.java) { TranscriptRewrite.validateShape("concise", "same words", "same words") }
        TranscriptRewrite.validateShape("concise", "one two three", "one two")
    }
    @Test fun `a summary that drops the only negation is refused and one that keeps it is accepted`() {
        val note = "We will not move the launch to Friday because the vendor is late."
        val e = assertThrows(IllegalArgumentException::class.java) { TranscriptRewrite.validateShape("summary", note, "The launch moves to Friday.") }
        assertEquals(TranscriptRewrite.DROPPED_NEGATION, e.message)
        TranscriptRewrite.validateShape("summary", note, "The launch stays put; the vendor is late and it will not move.")
        assertThrows(IllegalArgumentException::class.java) { TranscriptRewrite.validateShape("concise", note, "Launch Friday.") }
        TranscriptRewrite.validateShape("concise", note, "Launch won't move, vendor late.".replace("won't", "will not"))
    }
    @Test fun `a note without a negation needs none, and a retracting no is not one`() {
        TranscriptRewrite.validateShape("summary", "Meet on Thursday at ten.", "Thursday 10.")
        // The closed list of excuses (server negation.py): a number correction repeats its unit and ends the clause, a day correction has commas on both sides.
        TranscriptRewrite.validateShape("concise", "Send five kilos of rice, no, six kilos of rice.", "Send six kilos of rice.")
        assertThrows(IllegalArgumentException::class.java) { TranscriptRewrite.validateShape("concise", "Send five kilos, no, six kilos of rice to the whole team today.", "Send six kilos of rice today.") }
        TranscriptRewrite.validateShape("summary", "Friday, no no, Thursday is the day for the team meeting this week.", "Meeting Thursday.")
        assertThrows(IllegalArgumentException::class.java) { TranscriptRewrite.validateShape("concise", "Friday no wait Thursday is the day for the team meeting this week.", "Meeting Thursday.") }
        TranscriptRewrite.validateShape("concise", "Meet on Friday, no, Thursday at ten with the whole team.", "Meet Thursday at ten.")
        // A cued day correction ("no, I mean Thursday") is excused only when the output keeps the corrected day and drops the retracted one.
        TranscriptRewrite.validateShape("concise", "Meet on Friday, no, I mean Thursday at ten with the whole team.", "Meet Thursday at ten.")
        assertThrows(IllegalArgumentException::class.java) { TranscriptRewrite.validateShape("concise", "Meet on Friday, no, I mean Thursday at ten with the whole team.", "Meet Friday at ten.") }
        assertThrows(IllegalArgumentException::class.java) { TranscriptRewrite.validateShape("concise", "I can't make Friday, sorry, but Thursday works for the whole team.", "I can make Friday.") }
        assertTrue(TranscriptRewrite.hasNegation("I don't think Monday works"))
    }
    @Test fun `other formats are not held to the shape rules, and the number and Tamil checks stay`() {
        TranscriptRewrite.validateShape("email", "do not send", "Send it.")
        assertThrows(IllegalArgumentException::class.java) { TranscriptRewrite.validate("meet at five", "Meet at 7.") }
        assertThrows(IllegalArgumentException::class.java) { TranscriptRewrite.validate("நான் வருவேன்", "I will come") }
    }
    @Test fun `Make concise is not in the Shape your thoughts picker and cannot be read back from a preference`() {
        assertFalse(DraftFormat.picker.contains(DraftFormat.CONCISE)); assertTrue(DraftFormat.picker.contains(DraftFormat.SUMMARY))
        assertEquals(DraftFormat.NOTE, DraftFormat.fromId("concise"))
        assertTrue(TranscriptRewrite.prompt("clean", "concise").contains("shorter and more direct"))
    }

    // Route, gate and Private session

    @Test fun `a cloud writing model is refused under Phone and my server only and in a Private session`() {
        useHosted(); gate(false)
        assertEquals("Cloud writing is off while Phone and my server only is on. Choose a writing connection on your own network.", (plan("concise") as RewritePlan.Refused).reason)
        gate(true)
        assertEquals("Cloud writing is off while a Private session is on. Finish or discard the private take or turn the switch off on the Recorder, or choose a writing connection on your own network.", (plan("summary", private = true) as RewritePlan.Refused).reason)
        assertTrue(plan("summary") is RewritePlan.Ready)
    }
    @Test fun `the rules are checked again at send time and nothing is sent when they now refuse`() {
        useHosted(); gate(true)
        val shown = (plan("concise") as RewritePlan.Ready).line
        val calls = fake()
        assertTrue(run("concise", shown = shown).keepable)
        gate(false)
        val r = run("concise", shown = shown)
        assertFalse(r.keepable); assertTrue(r.line.startsWith("Cloud writing is off")); assertEquals(1, calls.list.size)
    }
    @Test fun `a route that moved since the line was shown sends nothing and shows the new line`() {
        useHosted(); gate(true)
        val shown = (plan("summary") as RewritePlan.Ready).line
        assertEquals("Sends this note to OpenRouter (openrouter.ai). Their terms apply. May be charged.", shown)
        c.saveConnection(own, ""); c.activateText(own, true)
        val calls = fake()
        val r = run("summary", shown = shown)
        assertEquals("Where this goes changed. Sends this note to NAS (box.ts.net). It stays on your own network. Tap again to continue.", r.line)
        assertTrue(calls.list.isEmpty())
    }
    @Test fun `no writing model and no paired server say what to do`() {
        gate(true)
        c.appPrefs().edit().putBoolean("rewrite_use_server", false).commit()
        assertEquals(RewriteRun.NEEDS_ROUTE, (plan("concise") as RewritePlan.Refused).reason)
        c.appPrefs().edit().putBoolean("rewrite_use_server", true).commit()
        assertEquals(RewriteRun.NEEDS_SERVER, (plan("summary") as RewritePlan.Refused).reason)
    }
    @Test fun `the live Private session switch is read at send time even when the caller passes false`() {
        useHosted(); gate(true)
        val key = javax.crypto.KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        TranscriptRepository.createForTest(c, AesHistoryCipher { key })
        val studio = RecordingRuntime.get(c)
        studio.privateSession(true)
        try {
            val calls = fake()
            val r = run("summary", private = false)
            assertTrue(r.line.startsWith("Cloud writing is off while a Private session is on")); assertTrue(calls.list.isEmpty())
        } finally { studio.privateSession(false); TranscriptRepository.resetForTest() }
    }

    // Results

    @Test fun `a good result can be kept, filed under the format and sent with the right switches`() {
        useHosted(); gate(true)
        val calls = fake("Plan: short.")
        val r = run("summary", "a long rambling note about the plan")
        assertTrue(r.keepable); assertEquals("Plan: short.", r.after); assertEquals("summary", r.style); assertEquals("m", r.model); assertEquals("Accepted", r.line)
        assertEquals(listOf("a long rambling note about the plan", "summary", false, false), calls.list.single())
    }
    @Test fun `a refusal from the checks is shown and offers no Keep`() {
        useHosted(); gate(true)
        RewriteRun.call = { _, _, _, _, _ -> throw IllegalArgumentException(TranscriptRewrite.NOT_SHORTER) }
        val r = run("concise")
        assertFalse(r.keepable); assertNull(r.after); assertEquals(TranscriptRewrite.NOT_SHORTER, r.line)
    }
    @Test fun `a blank answer, an unchanged answer, a blank note and an oversized note offer no Keep`() {
        useHosted(); gate(true)
        fake("   "); assertFalse(run("summary").keepable)
        fake("a long rambling note about the plan"); assertEquals("Nothing to change", run("summary").line)
        val calls = fake()
        assertEquals(TidyRun.NOTHING_TO_TIDY, run("summary", "  ").line); assertEquals(TidyRun.TOO_BIG, run("summary", "a".repeat(TidyRun.MAX_CHARS + 1)).line)
        assertTrue(calls.list.isEmpty())
    }
    @Test fun `only concise and summary can run`() {
        assertThrows(IllegalArgumentException::class.java) { plan("email") }
        assertThrows(IllegalArgumentException::class.java) { run("note") }
    }
    @Test fun `the rewrite chips are blocked for the same reasons as the tidy chips`() {
        val ready = RewritePlan.Ready(false, "x", "m")
        assertNull(rewriteBlock(c, "Saved", "Saved", ready))
        assertEquals("Save your changes first", rewriteBlock(c, "Saved more", "Saved", ready))
        assertEquals("Nothing to polish", rewriteBlock(c, " ", " ", ready))
        assertEquals("Needs", rewriteBlock(c, "Saved", "Saved", RewritePlan.Refused("Needs")))
        assertEquals("", rewriteBlock(c, "Saved", "Saved", null))
        val long = "a".repeat(TidyRun.MAX_CHARS + 1)
        assertEquals("This note is too long to polish at once", rewriteBlock(c, long, long, ready))
    }
    @Test fun `the capability lists are read from the rewrite block only`() {
        assertEquals(setOf("note", "concise"), RewriteCapability.parse(org.json.JSONObject("""{"rewrite":{"formats":["note","concise",""]}}""")))
        assertTrue(RewriteCapability.parse(org.json.JSONObject("""{"rewrite":{"enabled":true}}""")).isEmpty())
        assertTrue(RewriteCapability.parse(org.json.JSONObject("""{"cleanup":{"formats":["concise"]}}""")).isEmpty())
    }
}

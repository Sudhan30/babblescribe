package dev.sudharsana.babbleflow

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

/** ADR-009 S6: "Try it on a sample" obeys every rule of a real take. These tests send nothing over a network. */
class PolishSampleTest : PolishStylesFixture() {
    private class Recording(val answer: DictationCleanupResult = DictationCleanupResult("Done.", "cleaned", style = PolishStyles.LIGHT)) : DictationCleaner {
        val routes = mutableListOf<DictationCleanupRoute>()
        val documents = mutableListOf<CleanupDocument>()
        val dictionaries = mutableListOf<List<String>>()
        override suspend fun clean(document: CleanupDocument, route: DictationCleanupRoute, language: String, dictionary: List<String>, progress: (Int) -> Unit): DictationCleanupResult {
            routes += route; documents += document; dictionaries += dictionary
            return answer
        }
    }
    private val hosted = ProviderProfile("or", "OpenRouter", "text", "chat", "https://openrouter.ai/api/v1", "m", allowNoKey = true)
    private val own = ProviderProfile("nas", "NAS", "text", "chat", "https://box.ts.net/v1", "m", allowNoKey = true)
    private fun gate(allowed: Boolean) {
        val speech = ProviderProfile("sp", "Speech", "speech", "transcription", "https://nas.local/v1", "w", allowNoKey = true)
        c.saveConnection(speech, "")
        SpeechFlows.save(c, SpeechFlow(2, listOf(FlowStep("sp", addedAt = 1, model = "w")))); assertTrue(SpeechFlows.setCloudAllowed(c, allowed))
    }
    private fun useHosted() { c.saveConnection(hosted, ""); PolishFlows.choose(c, true, "or", "m") }
    private fun run(style: PolishStyle, cleaner: DictationCleaner, sample: String = PolishSample.EXAMPLE, privateSession: Boolean = false) =
        runBlocking { PolishSample.run(c, style, sample, privateSession, cleaner) }

    // The gate and the Private session (mutation check: delete the cloudBlocked line in PolishSample.plan and these fail)

    @Test fun `a cloud step is refused under Phone and my server only and nothing is sent`() {
        useHosted(); gate(false)
        val cleaner = Recording()
        for (id in listOf(PolishStyles.LIGHT, PolishStyles.POLISHED)) {
            val result = run(PolishStyle(id), cleaner)
            assertFalse(id, result.accepted); assertEquals(PolishSample.CLOUD_OFF_GATE, result.verdict); assertNull(result.after)
            assertEquals(PolishSample.CLOUD_OFF_GATE, (PolishSample.plan(c, PolishStyle(id), false) as SamplePlan.Refused).reason)
        }
        assertTrue("the cleaner was never called", cleaner.routes.isEmpty()); assertEquals(0, clientsBuilt)
        assertTrue(sink.rows.isEmpty() && sink.privates.isEmpty())
    }
    @Test fun `a cloud step is refused in a Private session and Custom is refused the same way`() {
        useHosted(); gate(true)
        val cleaner = Recording()
        for (style in listOf(PolishStyle(PolishStyles.LIGHT), PolishStyle(PolishStyles.CUSTOM, "Make bullets"))) {
            val result = run(style, cleaner, privateSession = true)
            assertFalse(result.accepted); assertEquals(PolishSample.CLOUD_OFF_PRIVATE, result.verdict)
        }
        assertTrue(cleaner.routes.isEmpty()); assertEquals(0, clientsBuilt)
        // The same step is fine when the session is not private.
        assertTrue(run(PolishStyle(PolishStyles.LIGHT), cleaner).accepted); assertEquals(1, cleaner.routes.size)
    }
    @Test fun `an own network step is allowed under the gate and in a Private session, pinned to the own network`() {
        c.saveConnection(own, ""); PolishFlows.choose(c, true, "nas", "m"); gate(false)
        val cleaner = Recording()
        assertTrue(run(PolishStyle(PolishStyles.LIGHT), cleaner, privateSession = true).accepted)
        assertTrue(cleaner.routes.single().ownNetworkOnly)
        assertTrue(cleaner.routes.single().report!!.privateTake)
    }
    @Test fun `Remove fillers only runs on the phone under the gate and in a Private session, with no step`() {
        PolishFlows.save(c, PolishFlow(enabled = true, steps = emptyList())); gate(false)
        awaitStartupStamp(c)
        val before = c.appPrefs().all.toMap()
        val result = run(PolishStyle(PolishStyles.FILLERS), AndroidDictationCleaner(c), privateSession = true)
        assertTrue(result.accepted); assertEquals(0, clientsBuilt)
        assertFalse(result.after!!.contains("Um,")); assertFalse(result.after!!.contains(" uh"))
        assertTrue(sink.rows.isEmpty() && sink.privates.isEmpty())
        assertEquals("nothing was saved", before, c.appPrefs().all.toMap())
    }

    // The words before the tap

    @Test fun `the plan says where the sample goes before the user taps`() {
        useHosted(); gate(true)
        assertEquals("Sends this sample to OpenRouter (openrouter.ai). Their terms apply. May be charged.",
            (PolishSample.plan(c, PolishStyle(PolishStyles.POLISHED), false) as SamplePlan.Ready).line)
        c.saveConnection(own, ""); PolishFlows.choose(c, true, "nas", "m")
        assertEquals("Sends this sample to NAS (box.ts.net). It stays on your own network.", (PolishSample.plan(c, PolishStyle(PolishStyles.LIGHT), false) as SamplePlan.Ready).line)
        assertEquals("Runs on this phone. Nothing is sent.", (PolishSample.plan(c, PolishStyle(PolishStyles.FILLERS), true) as SamplePlan.Ready).line)
        c.saveConnection(ProviderProfile(PAIRED_SERVER_ID, "Paired", "speech", "transcription", "https://paired.ts.net/v1", "w", allowNoKey = true), "")
        PolishFlows.choose(c, true, PAIRED_SERVER_ID, "")
        assertEquals("Goes to your server (paired.ts.net).", (PolishSample.plan(c, PolishStyle(PolishStyles.LIGHT), false) as SamplePlan.Ready).line)
    }
    @Test fun `a phone model step says it runs on this phone and a downgrade names the phone`() {
        val phone = DictationCleanupRoute(phoneModel = true, phoneModelId = "x")
        assertEquals(PolishSample.ON_PHONE, PolishSample.destination(phone))
        assertEquals(PolishSample.ON_PHONE, TidyRun.destination(phone))
        assertEquals("this phone", PolishSample.ranBy(phone))
        assertEquals("your paired server", PolishSample.ranBy(DictationCleanupRoute()))
    }
    @Test fun `polishing off or no usable step is refused with the screen's own words`() {
        PolishFlows.save(c, PolishFlow(enabled = false, steps = emptyList()))
        for (id in PolishStyles.IDS) assertEquals(id, PolishStyleCopy.polishingOff(c), (PolishSample.plan(c, PolishStyle(id), false) as SamplePlan.Refused).reason)
        PolishFlows.save(c, PolishFlow(enabled = true, steps = emptyList()))
        assertEquals(PolishStyleCopy.needsConnection(c, "polished"), (PolishSample.plan(c, PolishStyle(PolishStyles.POLISHED), false) as SamplePlan.Refused).reason)
    }

    // Consent, the draft, the report and storage

    @Test fun `only the flow's own step is used and an unsaved custom draft runs without being saved`() {
        useHosted(); gate(true); style(PolishStyles.CUSTOM, "Saved prompt")
        c.saveConnection(own, "")   // a connection outside the flow is never picked
        val cleaner = Recording()
        assertTrue(run(PolishStyle(PolishStyles.CUSTOM, "Draft prompt"), cleaner).accepted)
        val route = cleaner.routes.single()
        assertEquals("or", route.profile!!.id); assertEquals("Draft prompt", route.style.customPrompt)
        assertEquals("Saved prompt", c.appPrefs().getString(PolishStyles.PREF_CUSTOM_PROMPT, null))
        assertFalse(route.toString().contains("Draft prompt"))
    }
    @Test fun `a sample has no store, sends no dictionary, and reports one run`() {
        useHosted(); gate(true)
        val cleaner = Recording()
        run(PolishStyle(PolishStyles.LIGHT), cleaner); run(PolishStyle(PolishStyles.LIGHT), cleaner, privateSession = false)
        assertTrue(cleaner.documents.all { it.store == null && it.id.isEmpty() })
        assertTrue(cleaner.dictionaries.all { it.isEmpty() })
        assertEquals(2, cleaner.routes.map { it.report!!.runId }.toSet().size)
        assertEquals("the sample is parts() exactly", PolishSample.EXAMPLE, cleaner.documents.first().parts().joinToString("\n"))
    }
    @Test fun `a blank or oversized sample is refused before any send`() {
        useHosted(); gate(true)
        val cleaner = Recording()
        assertEquals(PolishSample.EMPTY_SAMPLE, run(PolishStyle(PolishStyles.LIGHT), cleaner, "   ").verdict)
        assertFalse(run(PolishStyle(PolishStyles.LIGHT), cleaner, "a".repeat(PolishSample.MAX_CHARS + 1)).accepted)
        assertTrue(cleaner.routes.isEmpty())
    }
    @Test fun `a rejected answer shows its notice and keeps the original words`() {
        useHosted(); gate(true)
        val cleaner = Recording(DictationCleanupResult("raw", "raw_fallback", "Polishing changed too much, so your original words were kept"))
        val result = run(PolishStyle(PolishStyles.POLISHED), cleaner)
        assertFalse(result.accepted); assertNull(result.after); assertEquals("Polishing changed too much, so your original words were kept", result.verdict)
        assertEquals(PolishSample.EXAMPLE, result.before)
    }
    @Test fun `a style the server did not run is said so`() {
        useHosted(); gate(true)
        val result = run(PolishStyle(PolishStyles.POLISHED), Recording(DictationCleanupResult("Done.", "cleaned", style = PolishStyles.LIGHT)))
        assertTrue(result.accepted); assertEquals("Accepted · your paired server ran Light polish instead", result.verdict)
    }

    // Audit lows

    @Test fun `a Custom draft with a hidden character or a reserved line is refused before any send`() {
        useHosted(); gate(true)
        val cleaner = Recording()
        val hidden = run(PolishStyle(PolishStyles.CUSTOM, "Make bullets\u202e"), cleaner)
        assertFalse(hidden.accepted); assertEquals("Hidden characters are not allowed", hidden.verdict)
        val marker = run(PolishStyle(PolishStyles.CUSTOM, "Make bullets\n" + CustomPrompt.END_MARKER), cleaner)
        assertFalse(marker.accepted); assertTrue(marker.verdict.startsWith("Remove any line"))
        assertEquals(PolishStyleCopy.emptyPrompt(c), run(PolishStyle(PolishStyles.CUSTOM, "  "), cleaner).verdict)
        assertTrue(cleaner.routes.isEmpty())
        assertEquals("Make bullets", run(PolishStyle(PolishStyles.CUSTOM, "\r\nMake bullets \n"), cleaner).let { cleaner.routes.single().style.customPrompt })
    }
    @Test fun `an oversized sample says so and is cut by code points`() {
        useHosted(); gate(true)
        val cleaner = Recording()
        val big = "a".repeat(PolishSample.MAX_CHARS + 1)
        assertEquals(PolishSample.TOO_BIG, run(PolishStyle(PolishStyles.LIGHT), cleaner, big).verdict)
        val emoji = "\uD83D\uDE00".repeat(PolishSample.MAX_CHARS + 5)
        val clipped = PolishSample.clip(emoji)
        assertEquals(PolishSample.MAX_CHARS, clipped.codePointCount(0, clipped.length)); assertFalse(Character.isHighSurrogate(clipped.last()))
        assertTrue("1,000 emoji are within the limit", run(PolishStyle(PolishStyles.LIGHT), cleaner, clipped).accepted)
        assertEquals(1, cleaner.routes.size)
    }
    @Test fun `a send that outlasts the limit says it took too long`() {
        useHosted(); gate(true)
        val slow = object : DictationCleaner {
            override suspend fun clean(document: CleanupDocument, route: DictationCleanupRoute, language: String, dictionary: List<String>, progress: (Int) -> Unit): DictationCleanupResult {
                kotlinx.coroutines.delay(60_000); error("unreachable")
            }
        }
        val result = runBlocking { PolishSample.run(c, PolishStyle(PolishStyles.LIGHT), "hello", false, slow, timeoutMs = 50) }
        assertFalse(result.accepted); assertEquals(PolishSample.TOO_SLOW, result.verdict)
    }
    @Test fun `an empty outcome says nothing was left`() {
        useHosted(); gate(true)
        val result = run(PolishStyle(PolishStyles.LIGHT), Recording(DictationCleanupResult("", "empty", style = PolishStyles.LIGHT)), "um")
        assertTrue(result.accepted); assertEquals(PolishSample.NOTHING_LEFT, result.verdict); assertEquals("", result.after)
    }
}

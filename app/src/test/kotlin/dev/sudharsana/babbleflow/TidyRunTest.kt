package dev.sudharsana.babbleflow

import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

/** ADR-010 H4: Fix punctuation and Polish on a saved note obey every rule of a real take. These tests send nothing over a network. */
class TidyRunTest : PolishStylesFixture() {
    private class Recording(val answer: DictationCleanupResult = DictationCleanupResult("Hello there.", "cleaned", style = PolishStyles.LIGHT, cleanedSections = 1, totalSections = 1)) : DictationCleaner {
        val routes = mutableListOf<DictationCleanupRoute>()
        val documents = mutableListOf<CleanupDocument>()
        val dictionaries = mutableListOf<List<String>>()
        val languages = mutableListOf<String>()
        override suspend fun clean(document: CleanupDocument, route: DictationCleanupRoute, language: String, dictionary: List<String>, progress: (Int) -> Unit): DictationCleanupResult {
            routes += route; documents += document; dictionaries += dictionary; languages += language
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
    private fun run(style: String, cleaner: DictationCleaner, note: String = "hello there", privateSession: Boolean = false, language: String = "auto") =
        runBlocking { TidyRun.run(c, style, note, privateSession, language, epoch = 3, cleaner = cleaner) }

    // The gate and the Private session (mutation check: delete the PolishSample.plan call in TidyRun.run and these fail)

    @Test fun `a cloud step is refused under Phone and my server only and nothing is sent`() {
        useHosted(); gate(false)
        val cleaner = Recording()
        for (id in listOf(PolishStyles.LIGHT, PolishStyles.POLISHED)) {
            val r = run(id, cleaner)
            assertFalse(id, r.keepable); assertEquals(PolishSample.CLOUD_OFF_GATE, r.line); assertNull(r.after)
        }
        assertTrue(cleaner.routes.isEmpty()); assertEquals(0, clientsBuilt)
        assertTrue(sink.rows.isEmpty() && sink.privates.isEmpty())
    }
    @Test fun `a cloud step is refused in a Private session`() {
        useHosted(); gate(true)
        val cleaner = Recording()
        val r = run(PolishStyles.POLISHED, cleaner, privateSession = true)
        assertEquals(PolishSample.CLOUD_OFF_PRIVATE, r.line); assertFalse(r.keepable)
        assertTrue(cleaner.routes.isEmpty()); assertEquals(0, clientsBuilt)
        assertTrue("the same step is fine outside a Private session", run(PolishStyles.POLISHED, cleaner).keepable)
    }
    @Test fun `the rules are checked again at send time, whatever the chip showed`() {
        useHosted(); gate(true)
        val shown = TidyRun.plan(c, PolishStyles.LIGHT, false)
        assertTrue(shown is SamplePlan.Ready)
        gate(false)                        // the user flips the gate after the chip was drawn
        val cleaner = Recording()
        val r = run(PolishStyles.LIGHT, cleaner)
        assertEquals(PolishSample.CLOUD_OFF_GATE, r.line); assertTrue(cleaner.routes.isEmpty()); assertEquals(0, clientsBuilt)
    }
    @Test fun `an own network step is allowed under the gate and in a Private session, pinned to the own network`() {
        c.saveConnection(own, ""); PolishFlows.choose(c, true, "nas", "m"); gate(false)
        val cleaner = Recording()
        assertTrue(run(PolishStyles.LIGHT, cleaner, privateSession = true).keepable)
        assertTrue(cleaner.routes.single().ownNetworkOnly); assertTrue(cleaner.routes.single().report!!.privateTake)
    }
    @Test fun `polishing off or no usable step is refused with the screen's own words`() {
        gate(true)
        assertEquals(PolishStyleCopy.polishingOff(c), (TidyRun.plan(c, PolishStyles.LIGHT, false) as SamplePlan.Refused).reason)
        PolishFlows.save(c, PolishFlow(enabled = true, steps = emptyList()))
        assertTrue(TidyRun.plan(c, PolishStyles.POLISHED, false) is SamplePlan.Refused)
    }

    @Test fun `only a run with a cloud step gets the extra time of a large part`() {
        val text = "hello there ".repeat(500)
        val cloud = DictationCleanupRoute(profile = hosted)
        val mine = DictationCleanupRoute(profile = own)
        val paired = DictationCleanupRoute(paired = ServerConfig("https://nas.local/v1"))
        val more = CloudPolishPlan.seconds(text) * 1000
        for (route in listOf(mine, paired, DictationCleanupRoute(onPhone = true), DictationCleanupRoute(phoneModel = true), mine.copy(then = listOf(paired)))) assertEquals(route.toString(), 0L, largePartMs(route, text))
        assertEquals(more, largePartMs(cloud, text))
        assertEquals(more, largePartMs(mine.copy(then = listOf(cloud)), text))
    }

    // Destination, input and what is sent

    @Test fun `the plan says where the note goes before the tap`() {
        useHosted(); gate(true)
        val ready = TidyRun.plan(c, PolishStyles.LIGHT, false) as SamplePlan.Ready
        assertEquals("Sends this note to OpenRouter (openrouter.ai). Their terms apply. May be charged.", TidyRun.destination(ready.route))
        c.saveConnection(own, ""); PolishFlows.choose(c, true, "nas", "m")
        assertEquals("Sends this note to NAS (box.ts.net). It stays on your own network.", TidyRun.destination((TidyRun.plan(c, PolishStyles.LIGHT, false) as SamplePlan.Ready).route))
    }
    @Test fun `a note run has no store, sends no dictionary, forces the style and reports one run`() {
        useHosted(); gate(true)
        val cleaner = Recording()
        run(PolishStyles.POLISHED, cleaner, language = "ta"); run(PolishStyles.LIGHT, cleaner)
        assertTrue(cleaner.documents.all { it.store == null && it.id.isEmpty() })
        assertTrue(cleaner.dictionaries.all { it.isEmpty() })
        assertEquals(listOf(PolishStyles.POLISHED, PolishStyles.LIGHT), cleaner.routes.map { it.style.id })
        assertEquals(2, cleaner.routes.map { it.report!!.runId }.toSet().size); assertEquals(3L, cleaner.routes.first().report!!.epoch)
        assertEquals(listOf("ta", "auto"), cleaner.languages)
        assertEquals("hello there", cleaner.documents.first().parts().joinToString("\n"))
    }
    @Test fun `a blank or oversized note is refused before any send`() {
        useHosted(); gate(true)
        val cleaner = Recording()
        assertEquals(TidyRun.NOTHING_TO_TIDY, run(PolishStyles.LIGHT, cleaner, "   ").line)
        assertEquals(TidyRun.TOO_BIG, run(PolishStyles.LIGHT, cleaner, "a".repeat(TidyRun.MAX_CHARS + 1)).line)
        assertTrue(cleaner.routes.isEmpty())
    }
    @Test fun `only light and polished can run`() {
        useHosted(); gate(true)
        assertThrows(IllegalArgumentException::class.java) { run(PolishStyles.CUSTOM, Recording()) }
        assertThrows(IllegalArgumentException::class.java) { run(PolishStyles.FILLERS, Recording()) }
    }

    // What comes back

    @Test fun `a cleaned result can be kept and is filed under the style that ran`() {
        useHosted(); gate(true)
        val r = run(PolishStyles.LIGHT, Recording())
        assertTrue(r.keepable); assertEquals("Hello there.", r.after); assertEquals("hello there", r.before)
        assertEquals(PolishStyles.LIGHT, r.style); assertEquals("m", r.model); assertEquals("Accepted", r.line); assertNull(r.partial)
    }
    @Test fun `an old paired server that ran Light records light and says so`() {
        useHosted(); gate(true)
        val r = run(PolishStyles.POLISHED, Recording(DictationCleanupResult("Hello there.", "cleaned", style = PolishStyles.LIGHT, cleanedSections = 1, totalSections = 1)))
        assertEquals(PolishStyles.LIGHT, r.style); assertEquals("Accepted · your paired server ran Light polish instead", r.line); assertTrue(r.keepable)
        assertEquals(PolishStyles.POLISHED, run(PolishStyles.POLISHED, Recording(DictationCleanupResult("Hello there.", "cleaned", style = PolishStyles.POLISHED))).style)
        assertEquals(PolishStyles.LIGHT, TidyRun.recordedStyle(PolishStyles.POLISHED, PolishStyles.CUSTOM))
        assertEquals(PolishStyles.POLISHED, TidyRun.recordedStyle(PolishStyles.POLISHED, null))
    }
    @Test fun `a partial result is shown with its line and can still be kept`() {
        useHosted(); gate(true)
        val r = run(PolishStyles.LIGHT, Recording(DictationCleanupResult("Hello there.", "partial", "Some parts kept", style = PolishStyles.LIGHT, cleanedSections = 3, totalSections = 5)))
        assertTrue(r.keepable); assertEquals("3 of 5 parts tidied · the rest kept as it was", r.partial); assertEquals("Hello there.", r.after)
    }
    @Test fun `raw fallback says nothing changed and offers no Keep`() {
        useHosted(); gate(true)
        val r = run(PolishStyles.POLISHED, Recording(DictationCleanupResult("hello there", "raw_fallback", "Polishing changed too much, so your original words were kept")))
        assertFalse(r.keepable); assertNull(r.after)
        assertEquals("Nothing changed · Polishing changed too much, so your original words were kept", r.line)
        assertEquals(TidyRun.NOTHING_CHANGED, run(PolishStyles.LIGHT, Recording(DictationCleanupResult("hello there", "raw_fallback"))).line)
    }
    @Test fun `a result equal to the note or empty offers no Keep`() {
        useHosted(); gate(true)
        val same = run(PolishStyles.LIGHT, Recording(DictationCleanupResult("hello there", "cleaned")))
        assertFalse(same.keepable); assertEquals(TidyRun.UNCHANGED, same.line)
        val empty = run(PolishStyles.LIGHT, Recording(DictationCleanupResult("", "empty")))
        assertFalse(empty.keepable); assertEquals(PolishSample.NOTHING_LEFT, empty.line)
    }
    @Test fun `a send that outlasts the limit says so and keeps nothing`() {
        useHosted(); gate(true)
        val slow = DictationCleaner { _, _, _, _, _ -> kotlinx.coroutines.delay(5_000); DictationCleanupResult("x", "cleaned") }
        val r = runBlocking { TidyRun.run(c, PolishStyles.LIGHT, "hello there", false, cleaner = slow, timeoutMs = 50) }
        assertFalse(r.keepable); assertEquals(TidyRun.TOO_SLOW, r.line)
    }
    @Test fun `the time limit grows with the parts, adds the server's startup once, and stops at ten minutes`() {
        assertEquals(25_000L, TidyRun.timeoutMs(1)); assertEquals(75_000L, TidyRun.timeoutMs(3)); assertEquals(25_000L, TidyRun.timeoutMs(0))
        assertEquals(600_000L, TidyRun.timeoutMs(100))
        val capability = CleanupCapability(true, CleanupBudget(startupS = 40.0, baseS = 8.0, perKcharS = 6.0, maxS = 30.0), emptySet(), null)
        val each = capability.budget.callSeconds(FaithfulCleanup.SECTION_CHARS, false) * 1000
        assertEquals(each * 2 + 40_000L, TidyRun.timeoutMs(2, capability))
    }
    private fun phone() {
        LocalPhoneModel.deviceProvider = { LocalPolishDevice(listOf("arm64-v8a"), 12L shl 30, 50L shl 30) }
        PolishFlows.save(c, PolishFlow(1, true, listOf(FlowStep(PHONE_TARGET, addedAt = 0, id = "phone-polish"))))
    }
    /** Answers after [ms] of the test's own clock. */
    private fun after(ms: Long) = DictationCleaner { _, _, _, _, _ -> kotlinx.coroutines.delay(ms); DictationCleanupResult("Hello there.", "cleaned") }
    @After fun phoneReset() { LocalPhoneModel.deviceProvider = LocalPhoneModel::device }

    @Test fun `This phone gets the time its pieces need, on a note and on a sample`() = kotlinx.coroutines.test.runTest {
        phone()
        val note = TidyRun.run(c, PolishStyles.LIGHT, "hello there", false, cleaner = after(200_000))
        assertTrue(note.line, note.keepable)
        assertTrue(PolishSample.run(c, PolishStyle(PolishStyles.LIGHT), "hello there", false, after(100_000)).accepted)
    }
    @Test fun `a connection keeps the short limits`() = kotlinx.coroutines.test.runTest {
        c.saveConnection(own, ""); PolishFlows.choose(c, true, "nas", "m")
        assertEquals(TidyRun.TOO_SLOW, TidyRun.run(c, PolishStyles.LIGHT, "hello there", false, cleaner = after(30_000)).line)
        assertEquals(PolishSample.TOO_SLOW, PolishSample.run(c, PolishStyle(PolishStyles.LIGHT), "hello there", false, after(25_000)).verdict)
    }
    @Test fun `parts that finished before the time ran out are kept as a partial result`() {
        useHosted(); gate(true)
        val note = (1..400).joinToString(" ") { "alpha" }       // two parts
        val originals = FaithfulCleanup.sections(sequenceOf(note)).map { it.target }.toList()
        assertEquals(2, originals.size)
        val stalls = DictationCleaner { document, _, _, _, _ -> document.onSection!!(0, "Polished first part.", true, 1); kotlinx.coroutines.delay(5_000); DictationCleanupResult("x", "cleaned") }
        val r = runBlocking { TidyRun.run(c, PolishStyles.LIGHT, note, false, cleaner = stalls, timeoutMs = 200) }
        assertTrue(r.line, r.keepable); assertEquals("1 of 2 parts tidied · the rest kept as it was", r.partial)
        assertTrue(r.line.startsWith("Stopped early")); assertTrue(r.after!!.startsWith("Polished first part.")); assertTrue(r.after!!.endsWith(originals[1]))
    }
    @Test fun `a part that covers several sections replaces all of them once`() {
        val originals = listOf("one \n", "two \n", "three")
        assertEquals("One, two. \nthree", TidyRun.rejoin(originals, mapOf(0 to "One, two."), mapOf(0 to 2)))
        assertEquals("one \nTwo, three.", TidyRun.rejoin(originals, mapOf(1 to "Two, three."), mapOf(1 to 2)))
    }
    @Test fun `parts are put back with the note's own whitespace`() {
        val originals = listOf("one two \n", "three four")
        assertEquals("One two. \nThree four.", TidyRun.rejoin(originals, mapOf(0 to "One two.", 1 to "Three four.")))
        assertEquals("One two. \nthree four", TidyRun.rejoin(originals, mapOf(0 to "One two.")))
        assertEquals("one two \nthree four", TidyRun.rejoin(originals, emptyMap()))
    }
    @Test fun `a route that no longer matches the line the user saw sends nothing and shows the new line`() {
        useHosted(); gate(true)
        val cleaner = Recording()
        val shown = TidyRun.destination((TidyRun.plan(c, PolishStyles.LIGHT, false) as SamplePlan.Ready).route)
        assertTrue(runBlocking { TidyRun.run(c, PolishStyles.LIGHT, "hello there", false, cleaner = cleaner, expectedDestination = shown) }.keepable)
        c.saveConnection(own, ""); PolishFlows.choose(c, true, "nas", "m")      // the user changed the polishing step after the chip was drawn
        val r = runBlocking { TidyRun.run(c, PolishStyles.LIGHT, "hello there", false, cleaner = cleaner, expectedDestination = shown) }
        assertFalse(r.keepable); assertEquals("Where this goes changed. Sends this note to NAS (box.ts.net). It stays on your own network. Tap again to continue.", r.line)
        assertEquals(1, cleaner.routes.size)
    }
    @Test fun `a step on the own network is pinned to it even when cloud is allowed, and a hosted one is not`() {
        c.saveConnection(own, ""); PolishFlows.choose(c, true, "nas", "m"); gate(true)
        val cleaner = Recording()
        assertTrue(run(PolishStyles.LIGHT, cleaner).keepable); assertTrue(cleaner.routes.single().ownNetworkOnly)
        useHosted()
        val hosted = Recording(); assertTrue(run(PolishStyles.LIGHT, hosted).keepable); assertFalse(hosted.routes.single().ownNetworkOnly)
    }
    @Test fun `the live Private session switch is read at send time even when the caller passes false`() {
        useHosted(); gate(true)
        val key = javax.crypto.KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        TranscriptRepository.createForTest(c, AesHistoryCipher { key })
        val studio = RecordingRuntime.get(c)
        studio.privateSession(true)
        try {
            val cleaner = Recording()
            val r = run(PolishStyles.LIGHT, cleaner, privateSession = false)
            assertEquals(PolishSample.CLOUD_OFF_PRIVATE, r.line); assertTrue(cleaner.routes.isEmpty())
            assertTrue((TidyRun.plan(c, PolishStyles.LIGHT, false) as SamplePlan.Refused).reason == PolishSample.CLOUD_OFF_PRIVATE)
        } finally { studio.privateSession(false); TranscriptRepository.resetForTest() }
    }

    // The chips

    @Test fun `unsaved edits, a blank note and a refused plan disable the chips with their reasons`() {
        val ready = SamplePlan.Ready(DictationCleanupRoute(onPhone = true), "x")
        assertNull(tidyBlock(c, "Saved", "Saved", ready))
        assertEquals("Save your changes first", tidyBlock(c, "Saved plus typing", "Saved", ready))
        assertEquals("Nothing to polish", tidyBlock(c, "  ", "  ", ready))
        assertEquals("Cloud is off", tidyBlock(c, "Saved", "Saved", SamplePlan.Refused("Cloud is off")))
        assertEquals("", tidyBlock(c, "Saved", "Saved", null))
        val long = "a".repeat(TidyRun.MAX_CHARS + 1)
        assertEquals("This note is too long to polish at once", tidyBlock(c, long, long, ready))
    }
    @Test fun `the word counts read as a before and after`() {
        assertEquals("5 to 3 words", wordCountLine(c, "one two three four five", "one two three"))
    }
}

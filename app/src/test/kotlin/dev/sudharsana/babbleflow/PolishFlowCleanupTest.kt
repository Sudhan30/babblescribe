package dev.sudharsana.babbleflow

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** ADR-004 PR 5: which steps a captured polishing flow keeps, and what history stores. HTTP behaviour is in the oss test source set. */
class PolishFlowCleanupTest : PolishStylesFixture() {
    private fun hostedConnection(id: String, name: String) {
        c.saveConnection(ProviderProfile(id, name, "text", "chat", "https://$id.example.com/v1", "x", allowNoKey = true), "")
    }
    private fun flow(vararg steps: Pair<String, String>) {
        PolishFlows.save(c, PolishFlow(1, true, steps.map { (id, model) -> FlowStep(id, addedAt = 1, id = "c-$id-$model", model = model) }))
    }
    private fun captured() = CleanupRouting.capture(c)!!.copy(report = null)

    @Test fun `the gate leaves cloud steps out of a captured flow in a private take and under Phone and my server only`() {
        val hosted = ProviderProfile("or", "OpenRouter", "text", "chat", "https://openrouter.ai/api/v1", "m", allowNoKey = true)
        val nas = ProviderProfile("nas", "NAS", "text", "chat", "https://box.ts.net/v1", "m2", allowNoKey = true)
        c.saveConnection(hosted, ""); c.saveConnection(nas, "")
        PolishFlows.save(c, PolishFlow(1, true, listOf(FlowStep("or", addedAt = 1, id = "c-or", model = "m"), FlowStep("nas", addedAt = 1, id = "c-nas", model = "m2"))))
        val open = CleanupRouting.capture(c)!!
        assertEquals(listOf("or", "nas"), open.steps().map { it.profile!!.id })
        for (private in listOf(true, false)) {
            val gated = CleanupRouting.capture(c, privateTake = private, cloudAllowed = private)!!
            assertEquals("only the step on the user's own network is left", listOf("nas"), gated.steps().map { it.profile!!.id })
            assertTrue(gated.ownNetworkOnly && gated.gated)
            assertTrue(CleanupRouting.current(c, gated))
        }
        // The same gate applied to a route captured before the take became private (the Studio start path).
        val late = CleanupRouting.gate(open, privateTake = true, cloudAllowed = true)!!
        assertEquals(listOf("nas"), late.steps().map { it.profile!!.id })
        assertNull("a flow of cloud steps only has no route", run {
            PolishFlows.save(c, PolishFlow(1, true, listOf(FlowStep("or", addedAt = 1, id = "c-or", model = "m"))))
            CleanupRouting.capture(c, privateTake = true)
        })
        assertTrue(CleanupRouting.refusedForPrivacy(c, true, true))
    }

    @Test fun `a phone step after a cloud step still runs under On this phone only, a cloud only flow does not`() {
        hostedConnection("or", "OpenRouter")
        val gib = 1024L * 1024 * 1024
        val before = LocalPhoneModel.deviceProvider
        LocalPhoneModel.deviceProvider = { LocalPolishDevice(listOf("arm64-v8a"), 12 * gib, 50 * gib) }
        try {
        PolishFlows.save(c, PolishFlow(1, true, listOf(FlowStep("or", addedAt = 1, id = "c-or", model = "m"), FlowStep(PHONE_TARGET, addedAt = 1, id = "phone-polish"))))
        assertTrue("the first step is cloud, the second runs on the phone", CleanupRouting.phoneStepRuns(c))
        PolishFlows.save(c, PolishFlow(1, true, listOf(FlowStep("or", addedAt = 1, id = "c-or", model = "m"))))
        assertFalse(CleanupRouting.phoneStepRuns(c))
        } finally { LocalPhoneModel.deviceProvider = before }
    }

    @Test fun `held and switched off steps are skipped and the rest of the flow runs`() {
        hostedConnection("a", "Alpha"); hostedConnection("b", "Beta")
        PolishFlows.save(c, PolishFlow(1, true, listOf(
            FlowStep("a", addedAt = 1, id = "c-a", model = "m", held = true),
            FlowStep("b", addedAt = 1, id = "c-b", model = "m", enabled = false),
            FlowStep("b", addedAt = 1, id = "c-b2", model = "m2"),
        )))
        val route = captured()
        assertEquals(1, route.steps().size)
        assertEquals("m2", route.model)
        PolishFlows.save(c, PolishFlow(1, true, listOf(FlowStep("a", addedAt = 1, id = "c-a", model = "m", held = true))))
        val held = runCatching { CleanupRouting.capture(c) }
        assertEquals(PolishFlows.HELD, held.exceptionOrNull()?.message)
    }

    @Test fun `a changed second step ends the run like a changed first step does`() {
        hostedConnection("a", "Alpha"); hostedConnection("b", "Beta")
        flow("a" to "m1", "b" to "m2")
        val route = captured()
        assertTrue(CleanupRouting.current(c, route))
        flow("a" to "m1", "b" to "other")
        assertFalse(CleanupRouting.current(c, route))
    }

    @Test fun `history keeps the provider and steps encrypted with the entry and an old entry still reads`() {
        val rows = listOf(PolishStepRow("Alpha", "m1", PolishStepRow.FAILED, "SERVER_ERROR", 0), PolishStepRow("Beta", "m2", PolishStepRow.OK, null, 3))
        val entry = TranscriptEntry(text = "hello", cleanupOutcome = "cleaned", cleanupProvider = "Beta", polishSteps = rows)
        val back = TranscriptEntry.fromJson(JSONObject(entry.json().toString()))
        assertEquals("Beta", back.cleanupProvider)
        assertEquals(rows, back.polishSteps)
        val old = TranscriptEntry.fromJson(JSONObject(TranscriptEntry(text = "hello").json().toString()))
        assertNull(old.cleanupProvider)
        assertTrue(old.polishSteps.isEmpty())
        assertTrue(entry.withoutInsights().polishSteps.isEmpty())
        assertNull(entry.withoutInsights().cleanupProvider)
        val json = entry.json().toString()
        assertFalse(json.contains("sk-"))
        assertNotNull(JSONObject(json).optJSONArray("polish_steps"))
    }

    // Security audit fixes

    @Test fun `switching Phone and my server only on during a take ends the run that held a cloud step`() {
        hostedConnection("a", "Alpha"); hostedConnection("b", "Beta")
        flow("a" to "m1", "b" to "m2")
        val route = captured()
        assertTrue(CleanupRouting.current(c, route))
        SpeechFlows.save(c, SpeechFlow(2, listOf(FlowStep(PHONE_TARGET, addedAt = 0)))); assertTrue(SpeechFlows.setCloudAllowed(c, false))
        assertFalse("the live switch decides, not the value at the start of the take", CleanupRouting.current(c, route))
    }

    @Test fun `a step without a consent stamp is not captured even when the flow reads as saved`() {
        hostedConnection("a", "Alpha"); hostedConnection("b", "Beta")
        flow("a" to "m1", "b" to "m2")
        val stored = JSONObject(c.appPrefs().getString(PolishFlows.KEY, null)!!)
        stored.getJSONArray("steps").getJSONObject(0).put("added_at", 0)
        c.appPrefs().edit().putString(PolishFlows.KEY, stored.toString()).commit()
        val route = CleanupRouting.capture(c)!!
        assertEquals(listOf("b"), route.steps().map { it.profile!!.id })
    }

    @Test fun `the title goes to the step that polished the text, else to the first step`() {
        hostedConnection("a", "Alpha"); hostedConnection("b", "Beta")
        flow("a" to "m1", "b" to "m2")
        val route = captured()
        val report = CleanupReport("run", false, 1)
        assertEquals("b", CleanupRouting.titleRoute(route, 1, report).profile!!.id)
        assertEquals("a", CleanupRouting.titleRoute(route, 0, report).profile!!.id)
        assertEquals("a", CleanupRouting.titleRoute(route, null, report).profile!!.id)
        assertEquals("a single step, never the chain", emptyList<DictationCleanupRoute>(), CleanupRouting.titleRoute(route, 1, report).then)
        assertEquals(report, CleanupRouting.titleRoute(route, 1, report).report)
    }

    @Test fun `Transcribe again lists every cloud step the whole flow could send to even when the first is the paired server`() {
        c.saveConnection(ProviderProfile(PAIRED_SERVER_ID, "Paired", "speech", "transcription", "https://home.example.com/v1", "w", allowNoKey = true), "")
        c.saveConnection(ProviderProfile("or", "OpenRouter", "text", "chat", "https://openrouter.ai/api/v1", "x", allowNoKey = true), "")
        PolishFlows.save(c, PolishFlow(1, true, listOf(FlowStep(PAIRED_SERVER_ID, addedAt = 1, id = "c-p"), FlowStep("or", addedAt = 1, id = "c-or", model = "m"))))
        val line = TranscribeAgainPlan.polishLine(c, PolishChoice.AsNow)
        assertEquals("Polishing may send your words to OpenRouter (openrouter.ai) if earlier steps fail. Their terms apply. May be charged.", line)
        // Cloud first, then more: the first is named as the destination and the later ones as a possible fallback.
        c.saveConnection(ProviderProfile("gq", "Groq", "text", "chat", "https://api.groq.com/openai/v1", "x", allowNoKey = true), "")
        PolishFlows.save(c, PolishFlow(1, true, listOf(FlowStep("or", addedAt = 1, id = "c-or", model = "m"), FlowStep("gq", addedAt = 1, id = "c-gq", model = "g"))))
        assertEquals("Sends the words to OpenRouter (openrouter.ai) to polish them, and may send them to Groq (api.groq.com) if that fails. Their terms apply. May be charged.",
            TranscribeAgainPlan.polishLine(c, PolishChoice.AsNow))
        // A flow of paired only sends nothing outside.
        PolishFlows.save(c, PolishFlow(1, true, listOf(FlowStep(PAIRED_SERVER_ID, addedAt = 1, id = "c-p"))))
        assertNull(TranscribeAgainPlan.polishLine(c, PolishChoice.AsNow))
        // The gate drops cloud steps, so nothing is listed.
        PolishFlows.save(c, PolishFlow(1, true, listOf(FlowStep("or", addedAt = 1, id = "c-or", model = "m"))))
        SpeechFlows.save(c, SpeechFlow(2, listOf(FlowStep(PHONE_TARGET, addedAt = 0)))); assertTrue(SpeechFlows.setCloudAllowed(c, false))
        assertNull(TranscribeAgainPlan.polishLine(c, PolishChoice.AsNow))
    }

    @Test fun `a cleanup provider with control or direction characters is cleaned on read and write`() {
        val entry = TranscriptEntry(text = "hello", cleanupOutcome = "cleaned", cleanupProvider = "Be\u202Eta\u0007")
        assertEquals("Beta", JSONObject(entry.json().toString()).getString("cleanup_provider"))
        val raw = JSONObject(TranscriptEntry(text = "hello").json().toString()).put("cleanup_provider", "Al\u2066pha")
        assertEquals("Alpha", TranscriptEntry.fromJson(raw).cleanupProvider)
    }
}

package dev.sudharsana.babbleflow

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** The measurement harness over a fake engine: the real model is 2.6 GB and is never downloaded in tests. */
class LocalPolishSpikeTest {
    private class FakeEngine(override val backend: LocalPolishBackend, val answer: (String) -> String) : LocalPolishEngine {
        var closed = false; val systems = mutableListOf<String>(); val users = mutableListOf<String>(); val budgets = mutableListOf<Int>()
        override fun polish(system: String, user: String, maxOutputTokens: Int, deadlineMs: Long): LocalPolishReply {
            systems += system; users += user; budgets += maxOutputTokens
            val target = JSONObject(user).getString("target")
            return LocalPolishReply(answer(target), 120, 900, 40, 44.5)
        }
        override fun cancel() {}
        override fun close() { closed = true }
    }
    private val probe = LocalPolishSpike.Probe { LocalPolishSpike.Reading(1_500_000, 1_000_000, 0, 310, 80) }
    private fun run(loader: LocalPolishLoader, backend: LocalPolishBackend = LocalPolishBackend.CPU) =
        LocalPolishSpike.run(loader, "0.0.0-test", "/models/x.litertlm", 123, backend, "/cache", probe)

    @Test fun everyNoteGoesThroughTheLightPromptWithTheScriptRuleAndTheConnectionRequestBody() {
        val engine = FakeEngine(LocalPolishBackend.CPU) { it }
        val report = run({ _, _, _ -> engine })
        assertEquals(LocalPolishSpike.SAMPLES.size, report.results.size)
        assertTrue(engine.systems.all { it == PolishPrompts.phone() })
        val body = JSONObject(engine.users.first())
        assertEquals(setOf("target", "before_context", "after_context", "language", "dictionary"), body.keys().asSequence().toSet())
        assertEquals(LocalPolishSpike.SAMPLES.first().text, body.getString("target"))
        assertTrue(engine.closed)
    }

    @Test fun anAnswerThatKeepsTheScriptIsAcceptedAndOneThatSwitchesScriptIsRefusedWithTheGuardsReason() {
        // The back half of the Tamil note comes back in Latin letters, same length and punctuation. Just over half of the words are unchanged, so the
        // "answer looks invented" check passes it and only the script guard can refuse it. Everything else comes back unchanged.
        val engine = FakeEngine(LocalPolishBackend.CPU) { target ->
            if (!target.startsWith("அம் நாளைக்கு")) target else {
                val words = target.split(" ")
                words.mapIndexed { i, w -> if (i >= words.size - words.size / 2) w.map { if (it in '\u0B80'..'\u0BFF') 'a' else it }.joinToString("") else w }.joinToString(" ")
            }
        }
        val report = run({ _, _, _ -> engine })
        val byId = report.results.associateBy { it.sample.id }
        assertEquals("accepted", byId.getValue("en").verdict)
        assertEquals("accepted", byId.getValue("hi").verdict)
        assertEquals("refused", byId.getValue("ta").verdict)
        assertEquals(ScriptGuard.REFUSAL, byId.getValue("ta").polished)
    }

    @Test fun aGuardRefusalIsNeverReportedAsPolishedText() {
        val (verdict, text) = LocalPolishSpike.judge("Send it to Jane.", "Meaning changed completely and a lot longer than the input ever was, with new ideas in it.")
        assertEquals("refused", verdict)
        assertFalse(text.contains("Meaning changed"))
    }

    @Test fun aLoadFailureIsReportedAndNothingFallsBackSilently() {
        val report = run({ _, _, _ -> throw IllegalStateException("no GPU") }, LocalPolishBackend.GPU)
        assertNull(report.used); assertNull(report.loadMs)
        assertEquals("IllegalStateException: no GPU", report.loadError)
        assertTrue(report.results.isEmpty())
        assertTrue(LocalPolishSpike.summary(report).contains("LOAD FAILED"))
    }

    @Test fun aFailureOnOneNoteDoesNotStopTheOthersAndTheEngineIsStillClosed() {
        var calls = 0
        val engine = object : LocalPolishEngine {
            var closed = false
            override val backend = LocalPolishBackend.GPU
            override fun polish(system: String, user: String, maxOutputTokens: Int, deadlineMs: Long): LocalPolishReply {
                if (++calls == 2) throw RuntimeException("native crash")
                return LocalPolishReply(JSONObject(user).getString("target"), 1, 2, null, null)
            }
            override fun cancel() {}
            override fun close() { closed = true }
        }
        val report = run({ _, _, _ -> engine }, LocalPolishBackend.GPU)
        assertEquals(LocalPolishBackend.GPU, report.used)
        assertEquals(listOf(true, false, true, true, true), report.results.map { it.ok })
        assertEquals("RuntimeException: native crash", report.results[1].error)
        assertTrue(engine.closed)
    }

    @Test fun aNoteThatTimesOutIsReportedAsAnErrorAndTheDeadlineReachesTheEngine() {
        val seen = mutableListOf<Long>()
        val engine = object : LocalPolishEngine {
            override val backend = LocalPolishBackend.GPU
            override fun polish(system: String, user: String, maxOutputTokens: Int, deadlineMs: Long): LocalPolishReply { seen += deadlineMs; throw LocalPolishTimeout(deadlineMs) }
            override fun cancel() {}
            override fun close() {}
        }
        val report = LocalPolishSpike.run({ _, _, _ -> engine }, "0.0.0-test", "/m", 1, LocalPolishBackend.GPU, "/c", probe, deadlineMs = 4_000)
        assertTrue(report.results.all { !it.ok && it.error!!.startsWith("LocalPolishTimeout") })
        assertEquals(List(LocalPolishSpike.SAMPLES.size) { 4_000L }, seen)
    }

    @Test fun theBackendInTheReportIsTheOneTheEngineRanOnNotTheOneRequested() {
        val report = run({ _, _, _ -> FakeEngine(LocalPolishBackend.CPU) { it } }, LocalPolishBackend.GPU)
        assertEquals(LocalPolishBackend.GPU, report.requested)
        assertEquals(LocalPolishBackend.CPU, report.used)
    }

    @Test fun theJsonCarriesTheNumbersTheOwnerReads() {
        val report = run({ _, _, _ -> FakeEngine(LocalPolishBackend.CPU) { it } })
        val json = LocalPolishSpike.toJson(report, JSONObject().put("model", "test phone"))
        assertEquals("CPU", json.getString("backendUsed"))
        assertTrue(json.getLong("loadMs") >= 0)
        assertEquals(1_500_000L, json.getJSONObject("after").getLong("peakRssKb"))
        val first = json.getJSONArray("samples").getJSONObject(0)
        assertEquals(120L, first.getLong("firstTokenMs")); assertEquals(44.5, first.getDouble("tokensPerSecond"), 0.0)
        assertEquals("accepted", first.getString("verdict"))
        assertEquals(LocalPolishSpike.SAMPLES.size, json.getJSONArray("samples").length())
        assertTrue(LocalPolishSpike.summary(report).contains("44.5 tokens/s"))
    }

    @Test fun theTokenBudgetGrowsWithTheNoteAndHasRoomToSpare() {
        val short = LocalPolishSpike.Sample("s", "en", "Hi."); val long = LocalPolishSpike.Sample("l", "en", "x".repeat(600))
        assertEquals(70, LocalPolishSpike.tokenBudget(short)); assertEquals(1264, LocalPolishSpike.tokenBudget(long))
    }

    @Test fun theFixedNotesCoverEnglishTamilHindiArabicAndMixedText() {
        assertEquals(listOf("en", "ta", "hi", "ar", "mixed"), LocalPolishSpike.SAMPLES.map { it.id })
        val mixed = LocalPolishSpike.SAMPLES.last().text
        assertTrue(mixed.any { it in '஀'..'௿' } && mixed.any { it in 'a'..'z' })
    }
}

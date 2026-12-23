package dev.sudharsana.babbleflow

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** The This phone step over a fake engine runner. Real model quality is checked on the emulator and the phone, not here. */
class LocalPhoneStepTest {
    private class Call(val system: String, val user: String, val maxTokens: Int, val deadlineMs: Long)
    private class FakeRunner(
        var verified: Boolean = true,
        var conditions: LocalPolishPlan.Conditions = LocalPolishPlan.Conditions(0, 80, false, false, false),
        var answer: (Call) -> LocalPolishHost.Result = { LocalPolishHost.Result(1, LocalPolishHost.Kind.OK, LocalPolishReply(JSONObject(it.user).getString("target"), 5, 9, 8, 40.0), LocalPolishBackend.CPU) },
    ) : LocalPhoneRunner {
        val calls = mutableListOf<Call>()
        override suspend fun verified(modelId: String) = verified
        override suspend fun ready(modelId: String) = true
        override fun engineProbablyWarm() = false
        override suspend fun polish(modelId: String, system: String, user: String, maxTokens: Int, deadlineMs: Long): LocalPolishHost.Result =
            Call(system, user, maxTokens, deadlineMs).also { calls += it }.let(answer)
        override fun conditions() = conditions
    }
    private val model = LocalPolishModels.GEMMA_4_E2B.id
    private fun step(r: FakeRunner) = LocalPhoneStep(r)
    private fun polish(r: FakeRunner, text: String, before: String = "", after: String = "", modelId: String? = model, language: String = "en") =
        runBlocking { step(r).polish(modelId, CleanupSection(text, before, after), language, listOf("BabbleScribe")).text }
    private fun reply(text: String) = LocalPolishHost.Result(1, LocalPolishHost.Kind.OK, LocalPolishReply(text, 1, 2, 3, 30.0), LocalPolishBackend.CPU)

    @Test fun `a section goes out with the Light prompt, the script rule and the correction rule, as the connection request body`() {
        val r = FakeRunner(answer = { reply("Meet at eleven.") })
        assertEquals("Meet at eleven.", polish(r, "meet at ten, no, eleven", before = "earlier words", after = "later words"))
        val call = r.calls.single()
        assertEquals(PolishPrompts.phone(), call.system)
        assertTrue(call.system.contains(FaithfulCleanup.PROMPT) && call.system.contains(PolishPrompts.PHONE_SUFFIX) && call.system.contains(PolishPrompts.PHONE_CORRECTIONS))
        val body = JSONObject(call.user)
        assertEquals(setOf("target", "before_context", "after_context", "language", "dictionary"), body.keys().asSequence().toSet())
        assertEquals("meet at ten, no, eleven", body.getString("target")); assertEquals("earlier words", body.getString("before_context")); assertEquals("later words", body.getString("after_context"))
        assertEquals("en", body.getString("language")); assertEquals("BabbleScribe", body.getJSONArray("dictionary").getString(0))
    }

    @Test fun `Polished goes out with the Polished phone prompt on E4B only`() {
        val r = FakeRunner(answer = { reply("Meet at eleven.") })
        runBlocking { step(r).polish(LocalPolishModels.GEMMA_4_E4B.id, CleanupSection("meet at ten, no, eleven"), "en", emptyList(), PolishStyles.POLISHED) }
        assertEquals(PolishPrompts.phonePolished(), r.calls.single().system)
        val r2 = FakeRunner(answer = { reply("Meet at eleven.") })
        runBlocking { step(r2).polish(LocalPolishModels.GEMMA_4_E2B.id, CleanupSection("meet at ten, no, eleven"), "en", emptyList(), PolishStyles.POLISHED) }
        assertEquals(PolishPrompts.phone(), r2.calls.single().system)
        val r3 = FakeRunner(answer = { reply("Meet at eleven.") })
        runBlocking { step(r3).polish(LocalPolishModels.GEMMA_4_E4B.id, CleanupSection("meet at ten, no, eleven"), "en", emptyList(), PolishStyles.CUSTOM) }
        assertEquals(PolishPrompts.phone(), r3.calls.single().system)
    }

    @Test fun `the answer is checked like a cloud answer and a refusal keeps the whole section`() {
        // Tamil words returned in Latin letters: the script guard refuses, the section keeps its original words (an IllegalArgumentException is "rejected").
        val tamil = "நாளைக்கு காலைல பத்து மணிக்கு மீட்டிங் இருக்கு, இல்ல, பதினொரு மணிக்கு, அதுக்கு முன்னாடி அந்த அறிக்கையை அனுப்பிடுங்க."
        val r = FakeRunner(answer = { reply(JSONObject(it.user).getString("target").map { c -> if (c in '஀'..'௿') 'a' else c }.joinToString("")) })
        assertThrows(IllegalArgumentException::class.java) { polish(r, tamil, language = "ta") }
        // A dropped negation is refused too.
        assertThrows(IllegalArgumentException::class.java) { polish(FakeRunner(answer = { reply("Send it.") }), "do not send it") }
        // And a number that was invented.
        assertThrows(IllegalArgumentException::class.java) { polish(FakeRunner(answer = { reply("Meet at 9.") }), "meet at seven") }
    }

    private val long = (1..12).joinToString(" ") { "Item $it of the plan is that the team reviews the budget line by line." }

    @Test fun `a reply that stops after the first sentence is refused and keeps the whole section`() {
        val r = FakeRunner(answer = { reply(JSONObject(it.user).getString("target").substringBefore('.') + ".") })
        assertEquals(AlignedSectionCheck.CHANGED, assertThrows(IllegalArgumentException::class.java) { polish(r, long) }.message)
        assertEquals(long, polish(FakeRunner(), long))
    }

    @Test fun `a short take may still lose most of its words to a correction`() {
        assertEquals("Meet Friday.", polish(FakeRunner(answer = { reply("Meet Friday.") }), "let us meet on the first day of the week, sorry, meet Friday"))
    }

    @Test fun `correct results in Chinese and Japanese are not refused`() {
        for ((said, polished) in listOf(
            "嗯我们明天早上十点见面请在那之前把报告发给我然后我们一起看一下预算和时间表如果有问题就打电话给我谢谢" to "我们明天早上十点见面，请在那之前把报告发给我，然后我们一起看一下预算和时间表。如果有问题就打电话给我，谢谢。",
            "えーと明日の朝十時に会議室で集まりますのでその前に報告書を私に送ってくださいそれから予算と日程を一緒に確認しましょう" to "明日の朝十時に会議室で集まりますので、その前に報告書を私に送ってください。それから予算と日程を一緒に確認しましょう。",
            // Recognised in kana alone and written with kanji.
            "あしたのあさじゅうじにかいぎしつであつまりますのでそのまえにほうこくしょをわたしにおくってくださいそれからよさんとにっていをいっしょにかくにんしましょう".repeat(3) to
                "明日の朝十時に会議室で集まりますので、その前に報告書を私に送ってください。それから予算と日程を一緒に確認しましょう。".repeat(3),
        )) assertEquals(polished, polish(FakeRunner(answer = { reply(polished) }), said, language = "auto"))
    }

    private val kanaTake = "あしたのあさじゅうじにかいぎしつであつまります。そのまえにほうこくしょをわたしにおくってください。それからよさんとにっていをいっしょにかくにんしましょう。さいごにらいしゅうのたんとうをきめます。"

    @Test fun `a kana take whose reply stops early is refused`() {
        // The first three sentences: more than half of the take, the end missing.
        assertThrows(IllegalArgumentException::class.java) { polish(FakeRunner(answer = { reply("明日の朝十時に会議室で集まります。その前に報告書を私に送ってください。それから予算と日程を一緒に確認しましょう。") }), kanaTake, language = "ja") }
    }

    @Test fun `a kana take whose reply lost half its middle is refused though the end is there`() {
        // A long take, said twice. The reply has one copy and the last sentence: under half of the characters, with the end still there.
        assertThrows(IllegalArgumentException::class.java) { polish(FakeRunner(answer = { reply("明日の朝十時に会議室で集まります。その前に報告書を私に送ってください。それから予算と日程を一緒に確認しましょう。最後に来週の担当を決めます。最後に来週の担当を決めます。") }), kanaTake.repeat(2), language = "ja") }
    }

    @Test fun `an opening and quote marks the speaker said are kept on the phone`() {
        for (said in listOf("Here is the result: we won the bid.", "\"Stop,\" he said. \"Go.\"")) assertEquals(said, polish(FakeRunner(), said))
    }

    @Test fun `timings come back per request and warm is the hosts word, not a guess`() {
        var n = 0
        val r = FakeRunner(answer = {
            n++
            LocalPolishHost.Result(1, LocalPolishHost.Kind.OK, LocalPolishReply(JSONObject(it.user).getString("target"), 7L + n, 90L + n, 20, 33.5), LocalPolishBackend.GPU, engineStartMs = if (n == 1) 1_200 else 0, warm = n > 1)
        })
        val text = "我们明天早上十点见面，请在那之前把报告发给我，谢谢。".repeat(40)
        val answer = runBlocking { step(r).polish(model, CleanupSection(text), "en", emptyList()) }
        assertEquals(text, answer.text)
        assertTrue(r.calls.size >= 2); assertEquals(r.calls.size, answer.timings.size)
        assertEquals(LocalReplyTimings(1_200, 8, 91, 33.5, false, LocalPolishBackend.GPU), answer.timings.first())
        assertEquals(LocalReplyTimings(0, 9, 92, 33.5, true, LocalPolishBackend.GPU), answer.timings[1])
        // The first request of a fresh step is reported cold or warm as the host said, whatever the client expected.
        val hostWarm = FakeRunner(answer = { LocalPolishHost.Result(1, LocalPolishHost.Kind.OK, LocalPolishReply(JSONObject(it.user).getString("target"), 1, 2, 3, 30.0), LocalPolishBackend.CPU, warm = true) })
        assertTrue(runBlocking { step(hostWarm).polish(model, CleanupSection("hello"), "en", emptyList()) }.timings.single().warm)
    }

    @Test fun `the reused flag of the reply is carried into the timing and the usage row`() {
        val r = FakeRunner(answer = { LocalPolishHost.Result(1, LocalPolishHost.Kind.OK, LocalPolishReply("hello", 1, 2, 3, 30.0, reused = true), LocalPolishBackend.GPU) })
        val t = runBlocking { step(r).polish(model, CleanupSection("hello"), "en", emptyList()) }.timings.single()
        assertTrue(t.reused)
        assertFalse(LocalReplyTimings(0, 1, 2, null, true, null).reused)
    }

    @Test fun `nothing to polish or a failed request returns no timings`() {
        assertTrue(runBlocking { step(FakeRunner()).polish(model, CleanupSection("   "), "en", emptyList()) }.timings.isEmpty())
        // A failure throws as before: no partial answer.
        assertThrows(PhoneStepFailure::class.java) { polish(FakeRunner(answer = { LocalPolishHost.Result(1, LocalPolishHost.Kind.ENGINE_FAILED) }), "hello") }
    }

    @Test fun `the timing record has only duration, speed, flag and backend fields`() {
        val names = LocalReplyTimings::class.java.declaredFields.filter { !it.isSynthetic }.map { it.name }.filter { it.all { c -> c.isLetter() } }.toSet()
        assertEquals(setOf("engineStartMs", "firstTokenMs", "totalMs", "tokensPerSecond", "warm", "backend", "reused"), names)
    }

    @Test fun `each request's deadline is the one its piece needs, however long the earlier requests waited for the connection`() {
        // A real request can wait behind the warm-up (or another run) for the connection; that wait is not part of any deadline.
        val text = "我们明天早上十点见面，请在那之前把报告发给我，谢谢。".repeat(40)
        val r = FakeRunner(answer = { reply(JSONObject(it.user).getString("target")) })
        val waited = mutableListOf<Long>()
        val slow = object : LocalPhoneRunner by r {
            override suspend fun polish(modelId: String, system: String, user: String, maxTokens: Int, deadlineMs: Long): LocalPolishHost.Result {
                kotlinx.coroutines.delay(400); waited += deadlineMs     // the time spent waiting for the connection
                return r.polish(modelId, system, user, maxTokens, deadlineMs)
            }
        }
        runBlocking { LocalPhoneStep(slow).polish(model, CleanupSection(text), "en", emptyList()) }
        val plain = FakeRunner(); runBlocking { LocalPhoneStep(plain).polish(model, CleanupSection(text), "en", emptyList()) }
        assertTrue("more than one piece", waited.size >= 2)
        assertEquals("the waits changed no deadline", plain.calls.map { it.deadlineMs }, waited)
    }

    @Test fun `a request still refused because the process is leaving is an ordinary step failure, not a wait`() {
        val e = runCatching { polish(FakeRunner(answer = { LocalPolishHost.Result(1, LocalPolishHost.Kind.SHUTTING_DOWN) }), "hello") }.exceptionOrNull()
        assertTrue(e is PhoneStepFailure); assertEquals("unavailable", (e as PhoneStepFailure).reason)
        assertFalse("not a busy wait", e is CleanupHttpException)
    }

    @Test fun `a long section in a costly script is cut in pieces that join back to the same words, one request each`() {
        val text = "我们明天早上十点见面，请在那之前把报告发给我，谢谢。".repeat(40)
        val r = FakeRunner()
        assertEquals(text, polish(r, text))
        assertTrue("one request per piece: ${r.calls.size}", r.calls.size >= 2)
        r.calls.forEach {
            val chars = JSONObject(it.user).getString("target").let { t -> t.codePointCount(0, t.length) }
            assertTrue(chars <= LocalPolishPlan.SECTION_CHARS); assertEquals(LocalPolishPlan.maxOutputTokens(chars), it.maxTokens)
            assertTrue(LocalPolishPlan.fits(it.system, it.user, chars))
        }
    }

    @Test fun `a section that would not fit the window with its answer budget is cut by fit, never sent whole`() {
        // 600 symbols cost four tokens each in the estimate: sent whole they could pass the window, so the step cuts them first.
        val text = "\uD83D\uDE00".repeat(600)
        val r = FakeRunner()
        assertEquals(text, polish(r, text))
        assertTrue("cut in pieces: ${r.calls.size}", r.calls.size > 1)
        r.calls.forEach { c -> val chars = JSONObject(c.user).getString("target").let { it.codePointCount(0, it.length) }; assertTrue(LocalPolishPlan.fits(c.system, c.user, chars)) }
    }

    @Test fun `one failing piece keeps the whole section as spoken`() {
        val text = "Hello there, this is a fairly long sentence about nothing. ".repeat(40)
        var n = 0
        val r = FakeRunner(answer = { if (++n == 2) reply("Completely different words that were not said at all today.") else reply(JSONObject(it.user).getString("target")) })
        assertThrows(IllegalArgumentException::class.java) { polish(r, text) }
        assertTrue(r.calls.size >= 2)
    }

    @Test fun `whitespace at the edges and the cuts is kept`() {
        val r = FakeRunner(answer = { reply(JSONObject(it.user).getString("target").trim()) })
        assertEquals("  hello world  ", polish(r, "  hello world  "))
        val long = ("word ".repeat(500)).trimEnd() + "\n"
        val out = polish(FakeRunner(answer = { reply(JSONObject(it.user).getString("target").trim()) }), long)
        assertEquals(long, out)
    }

    @Test fun `a piece of only whitespace is not sent`() {
        val r = FakeRunner()
        assertEquals("   ", polish(r, "   ")); assertTrue(r.calls.isEmpty())
    }

    @Test fun `a model that is not installed or not verified, or unknown, is unconfigured and never asks the engine`() {
        val r = FakeRunner(verified = false)
        for (id in listOf(model, null, "nope")) {
            val e = assertThrows(PhoneStepFailure::class.java) { polish(r, "hello", modelId = id) }
            assertEquals(TextFailure.UNCONFIGURED, e.kind); assertEquals(FailureKind.BAD_REQUEST, TextFailure.of(e).kind)
        }
        assertTrue(r.calls.isEmpty())
    }

    @Test fun `a hot, low or short phone cools the step for five minutes with a reason, and sends nothing`() {
        val cases = mapOf(
            LocalPolishPlan.Conditions(3, 80, false, false, false) to "phone:HOT", LocalPolishPlan.Conditions(0, 10, false, false, false) to "phone:BATTERY_LOW",
            LocalPolishPlan.Conditions(0, 80, false, true, false) to "phone:BATTERY_SAVER", LocalPolishPlan.Conditions(0, 80, false, false, true) to "phone:LOW_MEMORY",
        )
        cases.forEach { (c, reason) ->
            val r = FakeRunner(conditions = c)
            val e = assertThrows(CleanupHttpException::class.java) { polish(r, "hello") }
            assertEquals(429, e.code); assertEquals(reason, e.reason); assertEquals(LocalPhoneStep.COOL_MS, e.retryAfterMs)
            val f = TextFailure.of(e); assertEquals(FailureKind.RATE_LIMITED, f.kind); assertEquals(300_000L, f.retryAfterMs)
            assertTrue(r.calls.isEmpty())
        }
    }

    @Test fun `every engine answer maps to a step failure`() {
        fun run(kind: LocalPolishHost.Kind) = runCatching { polish(FakeRunner(answer = { LocalPolishHost.Result(1, kind) }), "hello") }.exceptionOrNull()!!
        assertEquals(TextFailure.UNCONFIGURED, (run(LocalPolishHost.Kind.NOT_INSTALLED) as CleanupFailure).kind)
        assertEquals("timeout", (run(LocalPolishHost.Kind.TIMEOUT) as CleanupFailure).kind)
        for (k in listOf(LocalPolishHost.Kind.PROCESS_DIED, LocalPolishHost.Kind.ENGINE_FAILED, LocalPolishHost.Kind.REFUSED, LocalPolishHost.Kind.TOO_LARGE))
            assertEquals(k.name, "unavailable", (run(k) as CleanupFailure).kind)
    }

    @Test fun `a busy engine is a short wait, never a dead step`() {
        val e = runCatching { polish(FakeRunner(answer = { LocalPolishHost.Result(1, LocalPolishHost.Kind.BUSY) }), "hello") }.exceptionOrNull() as CleanupHttpException
        assertEquals(429, e.code); assertEquals("phone:busy", e.reason); assertEquals(LocalPhoneStep.BUSY_WAIT_MS, e.retryAfterMs)
        val f = TextFailure.of(e); assertEquals(FailureKind.RATE_LIMITED, f.kind); assertTrue("within the executor's short wait, so it asks again", f.retryAfterMs!! <= PolishExecutor.SHORT_WAIT_MS)
    }

    @Test fun `a cancel that was not this run's is an ordinary failure, and only a cancelled run is cancelled`() {
        // Another run's cancel reached the engine: this run is alive, so its step simply failed.
        val e = runCatching { polish(FakeRunner(answer = { LocalPolishHost.Result(1, LocalPolishHost.Kind.CANCELLED) }), "hello") }.exceptionOrNull()
        assertTrue(e is PhoneStepFailure && e.kind == "unavailable")
        // This run was cancelled: the same answer ends the run as a cancellation.
        val cancelled = runCatching {
            runBlocking {
                kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]!!.cancel()
                step(FakeRunner(answer = { LocalPolishHost.Result(1, LocalPolishHost.Kind.CANCELLED) })).polish(model, CleanupSection("hello"), "en", emptyList())
            }
        }.exceptionOrNull()
        assertTrue("a cancelled run is cancelled: $cancelled", cancelled is kotlinx.coroutines.CancellationException)
    }

    @Test fun `a measured speed needs a real reply, stays in a sane range and is forgotten after a timeout`() {
        fun replyWith(tokens: Int?, tps: Double?) = LocalPolishHost.Result(1, LocalPolishHost.Kind.OK, LocalPolishReply("hello", 1, 2, tokens, tps), LocalPolishBackend.CPU)
        fun deadlineAfter(first: LocalPolishHost.Result, thenTimeout: Boolean = false): Long {
            var n = 0
            val r = FakeRunner(answer = { n++; if (n == 1) first else if (n == 2 && thenTimeout) LocalPolishHost.Result(1, LocalPolishHost.Kind.TIMEOUT) else reply("hello") })
            val s = step(r)
            runBlocking {
                s.polish(model, CleanupSection("hello"), "en", emptyList())
                if (thenTimeout) runCatching { s.polish(model, CleanupSection("hello"), "en", emptyList()) }
                s.polish(model, CleanupSection("a".repeat(300)), "en", emptyList())
            }
            return r.calls.last().deadlineMs
        }
        val prompt = { r: FakeRunner -> LocalPolishPlan.estimateTokens(PolishPrompts.phone()) + LocalPolishPlan.estimateTokens(r.calls.last().user) }
        // 3 tokens in 1 ms looks like 3,000 tokens per second: a short reply is ignored, so the default speed stands.
        var n = 0; val ignored = FakeRunner(answer = { n++; if (n == 1) replyWith(3, 3000.0) else reply("hello") })
        val stepIgnored = step(ignored)
        runBlocking { stepIgnored.polish(model, CleanupSection("hello"), "en", emptyList()); stepIgnored.polish(model, CleanupSection("a".repeat(300)), "en", emptyList()) }
        assertEquals("a short reply's speed is ignored", deadlineAfter(replyWith(100, null)), ignored.calls.last().deadlineMs)
        // A long reply with an absurd speed is clamped: a deadline from 5,000 tokens per second equals one from the 200 cap, and a crawl to the 1 floor.
        val fast = deadlineAfter(replyWith(100, 5000.0)); val capped = deadlineAfter(replyWith(100, 200.0)); assertEquals(capped, fast)
        val slow = deadlineAfter(replyWith(100, 0.001)); val floor = deadlineAfter(replyWith(100, 1.0)); assertEquals(floor, slow)
        assertTrue(slow > fast)
        // After a timeout the speed is forgotten: the deadline is the one for an unknown speed (and a cold start).
        val after = deadlineAfter(replyWith(100, 200.0), thenTimeout = true)
        val unknown = FakeRunner().also { runBlocking { step(it).polish(model, CleanupSection("a".repeat(300)), "en", emptyList()) } }.calls.last().deadlineMs
        assertEquals(unknown, after)
    }

    @Test fun `trailing and leading whitespace of a section survive even when the last piece is blank`() {
        val r = FakeRunner(answer = { reply(JSONObject(it.user).getString("target").trim()) })
        // Exactly one 600 character piece, then only whitespace: the cutting never makes a piece of the blank rest, so the step puts it back.
        val text = "word ".repeat(120) + "\n\n  "
        val out = polish(r, text)
        assertTrue("trailing whitespace kept: [${out.takeLast(6).replace("\n", "N")}]", out.endsWith("\n\n  "))
        assertEquals(text, out)
        assertTrue(polish(FakeRunner(answer = { reply(JSONObject(it.user).getString("target").trim()) }), "\t hello \t").let { it.startsWith("\t ") && it.endsWith(" \t") })
    }

    @Test fun `the deadline allows for the engine start once, then follows the measured speed`() {
        val r = FakeRunner(answer = { LocalPolishHost.Result(1, LocalPolishHost.Kind.OK, LocalPolishReply(JSONObject(it.user).getString("target"), 1, 2, 40, 12.0), LocalPolishBackend.GPU) })
        val s = step(r)
        runBlocking { s.polish(model, CleanupSection("a".repeat(300)), "en", emptyList()); s.polish(model, CleanupSection("a".repeat(300)), "en", emptyList()) }
        val prompt = LocalPolishPlan.estimateTokens(PolishPrompts.phone()) + LocalPolishPlan.estimateTokens(r.calls[0].user)
        assertEquals(LocalPolishPlan.deadlineMs(300, null, true, prompt), r.calls[0].deadlineMs)
        assertEquals(LocalPolishPlan.deadlineMs(300, 12.0, false, prompt), r.calls[1].deadlineMs)
        assertTrue("the prompt is read before the first word: the deadline allows for it", r.calls[1].deadlineMs > 20_000)
        assertTrue(r.calls[0].deadlineMs > r.calls[1].deadlineMs)
    }

    @Test fun `a fresh engine model allows for the engine start on every section, a Gemma model only on the first`() {
        val fresh = LocalPolishModel("fresh-1", "F", listOf("https://x/y"), 1, "0".repeat(64), 1L, "v", speedRank = 3, freshEnginePerTake = true)
        fun deadlines(id: String, catalog: (String) -> LocalPolishModel?): List<Long> {
            val r = FakeRunner(answer = { LocalPolishHost.Result(1, LocalPolishHost.Kind.OK, LocalPolishReply(JSONObject(it.user).getString("target"), 1, 2, 40, 12.0), LocalPolishBackend.GPU) })
            val s = LocalPhoneStep(r, catalog)
            runBlocking { repeat(3) { s.polish(id, CleanupSection("a".repeat(300)), "en", emptyList()) } }
            return r.calls.map { it.deadlineMs }
        }
        val f = deadlines(fresh.id) { if (it == fresh.id) fresh else null }
        val g = deadlines(model, LocalPolishModels::find)
        // Same speed history for both, so the only difference is the allowance: the first section is identical, later ones differ by the engine start.
        assertEquals(g[0], f[0])
        assertEquals(LocalPolishPlan.ENGINE_START_MS, f[1] - g[1]); assertEquals(LocalPolishPlan.ENGINE_START_MS, f[2] - g[2])
        assertTrue("Gemma's later sections have no allowance", g[0] - g[1] >= LocalPolishPlan.ENGINE_START_MS - 5_000)
    }

    @Test fun `after a timeout or a dead process the next piece allows for the engine start again`() {
        var n = 0
        val r = FakeRunner(answer = { if (++n == 2) LocalPolishHost.Result(1, LocalPolishHost.Kind.TIMEOUT) else reply(JSONObject(it.user).getString("target")) })
        val s = step(r)
        runBlocking {
            s.polish(model, CleanupSection("hello"), "en", emptyList())
            runCatching { s.polish(model, CleanupSection("hello"), "en", emptyList()) }
            s.polish(model, CleanupSection("hello"), "en", emptyList())
        }
        assertTrue(r.calls[2].deadlineMs >= r.calls[0].deadlineMs - 5_000); assertTrue(r.calls[2].deadlineMs > r.calls[1].deadlineMs)
    }

    @Test fun `the token budget counts code points, so an emoji is one`() {
        val r = FakeRunner(); val text = "😀".repeat(10)
        runCatching { polish(r, text) }
        assertEquals(LocalPolishPlan.maxOutputTokens(10), r.calls.single().maxTokens)
    }

    @Test fun `the phone model follows the memory tier but an installed one that fits wins`() {
        val gib = 1024L * 1024 * 1024
        val e2b = LocalPolishModels.GEMMA_4_E2B; val e4b = LocalPolishModels.GEMMA_4_E4B
        fun device(mem: Long) = LocalPolishDevice(listOf("arm64-v8a"), mem, 50 * gib)
        assertSame(e4b, LocalPhoneModel.choose(device(12 * gib)) { false }); assertSame(e2b, LocalPhoneModel.choose(device(6 * gib)) { false })
        assertNull(LocalPhoneModel.choose(device(3 * gib)) { true }); assertNull(LocalPhoneModel.choose(LocalPolishDevice(listOf("x86_64"), 12 * gib, 50 * gib)) { true })
        assertSame("a downloaded E2B keeps polishing on an 8 GB phone", e2b, LocalPhoneModel.choose(device(12 * gib)) { it === e2b })
        assertSame("a model the phone cannot run is never chosen, installed or not", e2b, LocalPhoneModel.choose(device(6 * gib)) { it === e4b || it === e2b })
        assertSame(e4b, LocalPhoneModel.choose(device(12 * gib)) { true })
    }
}

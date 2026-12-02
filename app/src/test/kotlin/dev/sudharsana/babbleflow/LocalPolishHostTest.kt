package dev.sudharsana.babbleflow

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.Executor

/** The :polish process logic over a fake engine, a manual clock and a fake process exit. */
class LocalPolishHostTest {
    private class Clock : LocalPolishHost.Timers {
        var now = 0L
        private class T(val due: Long, val task: Runnable) : LocalPolishHost.Cancelable { var cancelled = false; override fun cancel() { cancelled = true } }
        private val timers = mutableListOf<T>()
        override fun after(delayMs: Long, task: Runnable): LocalPolishHost.Cancelable = T(now + delayMs, task).also { timers += it }
        fun advance(ms: Long) {
            val end = now + ms
            while (true) {
                val next = timers.filter { !it.cancelled && it.due <= end }.minByOrNull { it.due } ?: break
                now = next.due; next.cancelled = true; next.task.run()
            }
            now = end
        }
        fun pending() = timers.count { !it.cancelled }
    }
    private class Memory(var pref: LocalPolishBackend? = null) : LocalPolishHost.BackendMemory {
        var count = 0
        override fun preferred() = pref
        override fun remember(backend: LocalPolishBackend) { pref = backend; count = 0 }
        override fun gpuFirstTimeouts() = count
        override fun addGpuFirstTimeout() = ++count
    }
    private class FakeEngine(override val backend: LocalPolishBackend, val onPolish: (String, String) -> LocalPolishReply = { _, u -> LocalPolishReply("polished:$u", 5, 10, 3, 30.0) }) : LocalPolishEngine {
        var closed = false; var cancels = 0; val calls = mutableListOf<String>()
        override fun polish(system: String, user: String, maxOutputTokens: Int, deadlineMs: Long): LocalPolishReply { calls += user; return onPolish(system, user) }
        override fun cancel() { cancels++ }
        override fun close() { closed = true }
    }
    private val direct = Executor { it.run() }
    private val clock = Clock()
    private var exits = 0
    private val loads = mutableListOf<LocalPolishBackend>()

    private fun host(engines: Map<LocalPolishBackend, () -> LocalPolishEngine> = mapOf(LocalPolishBackend.GPU to { FakeEngine(LocalPolishBackend.GPU) }, LocalPolishBackend.CPU to { FakeEngine(LocalPolishBackend.CPU) }),
                     path: (String) -> String? = { "/m/$it" }, memory: Memory = Memory(), worker: Executor = direct, closer: Executor = direct, canceller: Executor = direct) =
        LocalPolishHost({ _, backend, _, _ -> loads += backend; (engines[backend] ?: error("no $backend")).invoke() }, path, "/cache", memory, clock, worker, { exits++ }, canceller = canceller, closer = closer)
    private fun req(id: Int = 1, deadline: Long = 20_000) = LocalPolishHost.Request(id, "gemma", "sys", "text-$id", 100, deadline)
    private fun run(h: LocalPolishHost, r: LocalPolishHost.Request = req()): LocalPolishHost.Result { var out: LocalPolishHost.Result? = null; h.submit(r) { out = it }; return out!! }

    private fun hostFor(model: LocalPolishModel, engines: MutableList<FakeEngine>, flags: MutableList<Boolean> = mutableListOf(), onPolish: (String, String) -> LocalPolishReply = { _, u -> LocalPolishReply("polished:$u", 5, 10, 3, 30.0) }) =
        LocalPolishHost({ _, backend, _, thinkingOff -> loads += backend; flags += thinkingOff; FakeEngine(backend, onPolish).also { engines += it } }, { "/m/$it" }, "/cache", Memory(), clock, direct, { exits++ },
            canceller = direct, closer = direct, catalog = { if (it == model.id) model else null })
    private fun custom(fresh: Boolean = false, thinkingOff: Boolean = false, backend: LocalPolishBackend = LocalPolishBackend.GPU) =
        LocalPolishModel("custom-1", "C", listOf("https://x/y"), 1, "0".repeat(64), 1L, "v", speedRank = 3, thinkingOff = thinkingOff, freshEnginePerTake = fresh, preferredBackend = backend)
    private fun reqFor(m: LocalPolishModel, id: Int = 1) = LocalPolishHost.Request(id, m.id, "sys", "text-$id", 100, 20_000)

    @Test fun `a fresh engine model loads a new engine for every request and closes the old one`() {
        val m = custom(fresh = true); val engines = mutableListOf<FakeEngine>(); val h = hostFor(m, engines)
        val a = run(h, reqFor(m, 1)); val b = run(h, reqFor(m, 2))
        assertEquals(LocalPolishHost.Kind.OK, a.kind); assertEquals(LocalPolishHost.Kind.OK, b.kind)
        assertEquals(2, engines.size); assertTrue("the first engine is closed before the second answers", engines[0].closed); assertFalse(engines[1].closed)
        assertFalse("never reported as warm", b.warm); assertEquals(0, exits)
    }
    @Test fun `a model without the flag keeps its engine`() {
        val m = custom(); val engines = mutableListOf<FakeEngine>(); val h = hostFor(m, engines)
        run(h, reqFor(m, 1)); val b = run(h, reqFor(m, 2))
        assertEquals(1, engines.size); assertTrue(b.warm)
    }
    @Test fun `the thinking switch reaches the loader only for a model that asks`() {
        val on = custom(thinkingOff = true); val flagsOn = mutableListOf<Boolean>()
        run(hostFor(on, mutableListOf(), flagsOn), reqFor(on)); assertEquals(listOf(true), flagsOn)
        val off = custom(); val flagsOff = mutableListOf<Boolean>()
        run(hostFor(off, mutableListOf(), flagsOff), reqFor(off)); assertEquals(listOf(false), flagsOff)
    }
    @Test fun `thinking text is stripped from every reply`() {
        val m = custom(); val h = hostFor(m, mutableListOf()) { _, u -> LocalPolishReply("<think>hmm</think>\nfixed:$u", 5, 10, 3, 30.0) }
        assertEquals("fixed:text-1", run(h, reqFor(m)).reply!!.text)
    }
    @Test fun `a CPU preferred model loads on CPU first and never pins the shared backend`() {
        val m = custom(backend = LocalPolishBackend.CPU); val memory = Memory(); loads.clear()
        val h = LocalPolishHost({ _, backend, _, _ -> loads += backend; FakeEngine(backend) }, { "/m/$it" }, "/cache", memory, clock, direct, { exits++ }, canceller = direct, closer = direct, catalog = { m })
        assertEquals(LocalPolishHost.Kind.OK, run(h, reqFor(m)).kind)
        assertEquals(listOf(LocalPolishBackend.CPU), loads); assertNull("Gemma keeps its own GPU first try", memory.pref)
    }
    @Test fun `a CPU preferred model falls back to GPU when CPU fails to load`() {
        val m = custom(backend = LocalPolishBackend.CPU); loads.clear()
        val h = LocalPolishHost({ _, backend, _, _ -> loads += backend; if (backend == LocalPolishBackend.CPU) error("no") else FakeEngine(backend) }, { "/m/$it" }, "/cache", Memory(), clock, direct, { exits++ }, canceller = direct, closer = direct, catalog = { m })
        assertEquals(LocalPolishHost.Kind.OK, run(h, reqFor(m)).kind); assertEquals(listOf(LocalPolishBackend.CPU, LocalPolishBackend.GPU), loads)
    }

    private fun twoGpuTimeouts(m: LocalPolishModel, load: (LocalPolishBackend) -> LocalPolishEngine): Memory {
        val memory = Memory()
        for (i in 1..2) {
            val h = LocalPolishHost({ _, backend, _, _ -> load(backend) }, { "/m/$it" }, "/cache", memory, clock, direct, { exits++ }, canceller = direct, closer = direct, catalog = { m })
            assertEquals(LocalPolishHost.Kind.TIMEOUT, run(h, reqFor(m, i)).kind)
        }
        return memory
    }
    @Test fun `timeouts of a fresh engine model never count toward the GPU rule`() {
        val memory = twoGpuTimeouts(custom(fresh = true)) { FakeEngine(it) { _, _ -> throw LocalPolishTimeout(1000) } }
        assertEquals(0, memory.count); assertNull(memory.pref)
    }
    @Test fun `timeouts of a CPU preferred model that fell back to GPU never count toward the GPU rule`() {
        val memory = twoGpuTimeouts(custom(backend = LocalPolishBackend.CPU)) { if (it == LocalPolishBackend.CPU) error("no cpu") else FakeEngine(it) { _, _ -> throw LocalPolishTimeout(1000) } }
        assertEquals(0, memory.count); assertNull(memory.pref)
    }

    @Test fun `a request is answered and the engine is loaded on the first one only`() {
        val h = host()
        val a = run(h, req(1)); val b = run(h, req(2))
        assertEquals(LocalPolishHost.Kind.OK, a.kind); assertEquals("polished:text-1", a.reply!!.text); assertEquals(LocalPolishBackend.GPU, a.backend)
        assertEquals(LocalPolishHost.Kind.OK, b.kind)
        assertEquals(listOf(LocalPolishBackend.GPU), loads)
    }

    @Test fun `the host reports whether its engine was running and how long it took to start`() {
        var nanos = 0L
        // Each read of the clock moves it 40 ms, so a start that reads it twice took 40 ms.
        val h = LocalPolishHost({ _, backend, _, _ -> loads += backend; FakeEngine(backend) }, { "/m/$it" }, "/cache", Memory(), clock, direct, { exits++ }, canceller = direct, closer = direct,
            nanoTime = { nanos += 40_000_000; nanos })
        val cold = run(h, req(1)); val warm = run(h, req(2))
        assertFalse(cold.warm); assertEquals(40L, cold.engineStartMs)
        assertTrue(warm.warm); assertEquals(0L, warm.engineStartMs)
        // A request that is not answered carries the defaults, and the string form shows no text.
        assertEquals(0L, run(h, LocalPolishHost.Request(3, "gemma", "sys", "x", 0, 20_000)).engineStartMs)
        assertFalse(cold.toString().contains("text-1"))
    }

    @Test fun `the GPU is tried first, a failed start falls back to CPU and the choice is remembered`() {
        val memory = Memory()
        val h = host(mapOf(LocalPolishBackend.GPU to { error("no GPU") }, LocalPolishBackend.CPU to { FakeEngine(LocalPolishBackend.CPU) }), memory = memory)
        assertEquals(LocalPolishBackend.CPU, run(h).backend); assertEquals(LocalPolishBackend.CPU, memory.pref)
        // A new process on the same build goes straight to CPU.
        loads.clear(); val h2 = host(mapOf(LocalPolishBackend.CPU to { FakeEngine(LocalPolishBackend.CPU) }), memory = memory)
        assertEquals(LocalPolishHost.Kind.OK, run(h2).kind); assertEquals(listOf(LocalPolishBackend.CPU), loads)
    }

    @Test fun `a GPU engine that starts but fails the request falls back to CPU once and remembers it`() {
        val memory = Memory()
        val gpu = FakeEngine(LocalPolishBackend.GPU) { _, _ -> throw RuntimeException("no OpenCL") }; val cpu = FakeEngine(LocalPolishBackend.CPU)
        val h = host(mapOf(LocalPolishBackend.GPU to { gpu }, LocalPolishBackend.CPU to { cpu }), memory = memory)
        val r = run(h)
        assertEquals(LocalPolishHost.Kind.OK, r.kind); assertEquals(LocalPolishBackend.CPU, r.backend)
        assertTrue(gpu.closed); assertEquals(LocalPolishBackend.CPU, memory.pref); assertEquals(listOf(LocalPolishBackend.GPU, LocalPolishBackend.CPU), loads)
        // The next request reuses the CPU engine: no new load.
        assertEquals(LocalPolishHost.Kind.OK, run(h, req(2)).kind); assertEquals(2, loads.size)
    }

    @Test fun `a CPU engine that fails a request is not retried`() {
        val cpu = FakeEngine(LocalPolishBackend.CPU) { _, _ -> throw RuntimeException("boom") }
        val h = host(mapOf(LocalPolishBackend.GPU to { error("no GPU") }, LocalPolishBackend.CPU to { cpu }))
        assertEquals(LocalPolishHost.Kind.ENGINE_FAILED, run(h).kind); assertEquals(1, cpu.calls.size)
    }

    @Test fun `a close that blocks in native code never stops the deadline from ending the process`() {
        val inClose = java.util.concurrent.CountDownLatch(1); val release = java.util.concurrent.CountDownLatch(1)
        val gpu = object : LocalPolishEngine {
            override val backend = LocalPolishBackend.GPU
            override fun polish(system: String, user: String, maxOutputTokens: Int, deadlineMs: Long): LocalPolishReply = throw RuntimeException("no OpenCL")
            override fun cancel() {}
            override fun close() { inClose.countDown(); release.await(30, java.util.concurrent.TimeUnit.SECONDS) }
        }
        val h = host(mapOf(LocalPolishBackend.GPU to { gpu }, LocalPolishBackend.CPU to { FakeEngine(LocalPolishBackend.CPU) }), worker = { Thread(it).start() })
        var out: LocalPolishHost.Result? = null; h.submit(req(1, deadline = 5_000)) { out = it }
        assertTrue("the worker reached the blocked close", inClose.await(10, java.util.concurrent.TimeUnit.SECONDS))
        val ender = Thread { clock.advance(5_001) }.apply { start() }
        ender.join(5_000)
        assertFalse("the deadline timer must not wait for the blocked close", ender.isAlive)
        assertEquals(LocalPolishHost.Kind.TIMEOUT, out!!.kind); assertEquals(1, exits)
        release.countDown()
    }

    // M1: the backend changes only when the engine cannot start or fails its very first request.

    @Test fun `a GPU engine that served a request and then fails one keeps its backend and its engine`() {
        val memory = Memory(); var calls = 0
        val gpu = FakeEngine(LocalPolishBackend.GPU) { _, u -> if (++calls == 2) throw RuntimeException("native error on one section") else LocalPolishReply("ok:$u", 1, 2, 1, 1.0) }
        val h = host(mapOf(LocalPolishBackend.GPU to { gpu }, LocalPolishBackend.CPU to { FakeEngine(LocalPolishBackend.CPU) }), memory = memory)
        assertEquals(LocalPolishHost.Kind.OK, run(h, req(1)).kind)
        assertEquals(LocalPolishHost.Kind.ENGINE_FAILED, run(h, req(2)).kind)
        assertEquals("one bad section must not move the build to CPU", LocalPolishBackend.GPU, memory.pref); assertFalse(gpu.closed)
        assertEquals(LocalPolishHost.Kind.OK, run(h, req(3)).kind); assertEquals(listOf(LocalPolishBackend.GPU), loads)
    }

    @Test fun `an engine timeout ends the process as a TIMEOUT, without closing anything and without changing the backend`() {
        val memory = Memory(); val gpu = FakeEngine(LocalPolishBackend.GPU) { _, _ -> throw LocalPolishTimeout(1000) }
        val h = host(mapOf(LocalPolishBackend.GPU to { gpu }, LocalPolishBackend.CPU to { FakeEngine(LocalPolishBackend.CPU) }), memory = memory)
        val r = run(h)
        assertEquals(LocalPolishHost.Kind.TIMEOUT, r.kind)
        assertEquals("the process ends: a native call may still be running", 1, exits)
        assertFalse("no close under a call that may still run", gpu.closed); assertEquals("no cancel either: the process dies", 0, gpu.cancels)
        assertNull("a timeout never pins a backend", memory.pref); assertEquals(listOf(LocalPolishBackend.GPU), loads)
        clock.advance(LocalPolishPlan.IDLE_MS * 2); assertEquals("no idle timer is left behind", 1, exits)
    }

    // The GPU hang rule: two first requests on GPU in a row that time out, across restarts, remember CPU.

    private fun gpuTimingOut() = FakeEngine(LocalPolishBackend.GPU) { _, _ -> throw LocalPolishTimeout(1000) }
    private fun gpuWorking() = FakeEngine(LocalPolishBackend.GPU)
    private fun onGpu(memory: Memory, engine: () -> LocalPolishEngine) = host(mapOf(LocalPolishBackend.GPU to engine, LocalPolishBackend.CPU to { FakeEngine(LocalPolishBackend.CPU) }), memory = memory)

    @Test fun `two GPU first request timeouts in a row, across process restarts, remember CPU`() {
        val memory = Memory()
        assertEquals(LocalPolishHost.Kind.TIMEOUT, run(onGpu(memory) { gpuTimingOut() }).kind)
        assertEquals(1, memory.count); assertNull("one timeout pins nothing", memory.pref)
        assertEquals(LocalPolishHost.Kind.TIMEOUT, run(onGpu(memory) { gpuTimingOut() }, req(2)).kind) // a new process: a new host over the same memory
        assertEquals(LocalPolishBackend.CPU, memory.pref); assertEquals("remembering the choice clears the count", 0, memory.count)
        loads.clear()
        assertEquals(LocalPolishBackend.CPU, run(onGpu(memory) { gpuTimingOut() }, req(3)).backend); assertEquals(listOf(LocalPolishBackend.CPU), loads)
    }

    @Test fun `a GPU hang that the watchdog ends counts the same way`() {
        val memory = Memory(); val release = java.util.concurrent.CountDownLatch(1)
        repeat(2) { n ->
            val started = java.util.concurrent.CountDownLatch(1)
            // The GPU engine never finishes loading: the worker is stuck in the runtime, so only the watchdog can end the request.
            val h = host(mapOf(LocalPolishBackend.GPU to { started.countDown(); release.await(30, java.util.concurrent.TimeUnit.SECONDS); gpuWorking() },
                LocalPolishBackend.CPU to { FakeEngine(LocalPolishBackend.CPU) }), memory = memory, worker = { Thread(it).apply { isDaemon = true }.start() })
            var out: LocalPolishHost.Result? = null; h.submit(req(n + 1, deadline = 5_000)) { out = it }
            assertTrue(started.await(10, java.util.concurrent.TimeUnit.SECONDS))
            clock.advance(5_001)
            assertEquals(LocalPolishHost.Kind.TIMEOUT, out!!.kind)
            if (n == 0) { assertEquals(1, memory.count); assertNull(memory.pref) }
        }
        assertEquals("the second watchdog timeout remembered CPU", LocalPolishBackend.CPU, memory.pref); assertEquals(0, memory.count)
        release.countDown()
    }

    @Test fun `any GPU success starts the count again`() {
        val memory = Memory()
        run(onGpu(memory) { gpuTimingOut() }); assertEquals(1, memory.count)
        assertEquals(LocalPolishHost.Kind.OK, run(onGpu(memory) { gpuWorking() }, req(2)).kind)
        assertEquals(0, memory.count); assertEquals(LocalPolishBackend.GPU, memory.pref)
        run(onGpu(memory) { gpuTimingOut() }, req(3)); assertEquals("a timeout after a success is the first again", 1, memory.count); assertEquals(LocalPolishBackend.GPU, memory.pref)
    }

    @Test fun `a timeout of a later request never counts`() {
        val memory = Memory(); var calls = 0
        val gpu = FakeEngine(LocalPolishBackend.GPU) { _, u -> if (++calls == 1) LocalPolishReply("ok:$u", 1, 2, 1, 1.0) else throw LocalPolishTimeout(1000) }
        val h = onGpu(memory) { gpu }
        assertEquals(LocalPolishHost.Kind.OK, run(h, req(1)).kind)
        assertEquals(LocalPolishHost.Kind.TIMEOUT, run(h, req(2)).kind)
        assertEquals("the second request of an engine is not a first request", 0, memory.count); assertEquals(LocalPolishBackend.GPU, memory.pref)
    }

    @Test fun `a CPU engine timeout and a CPU retry timeout never count toward the GPU rule`() {
        val memory = Memory(pref = LocalPolishBackend.CPU)
        val cpuHang = FakeEngine(LocalPolishBackend.CPU) { _, _ -> throw LocalPolishTimeout(1000) }
        assertEquals(LocalPolishHost.Kind.TIMEOUT, run(host(mapOf(LocalPolishBackend.GPU to { gpuWorking() }, LocalPolishBackend.CPU to { cpuHang }), memory = memory)).kind)
        assertEquals(0, memory.count)
        // The GPU engine fails its first request, the CPU retry times out: that is a CPU timeout.
        val memory2 = Memory()
        val gpuFails = FakeEngine(LocalPolishBackend.GPU) { _, _ -> throw RuntimeException("no OpenCL") }
        val r = run(host(mapOf(LocalPolishBackend.GPU to { gpuFails }, LocalPolishBackend.CPU to { cpuHang }), memory = memory2))
        assertEquals(LocalPolishHost.Kind.TIMEOUT, r.kind); assertEquals(0, memory2.count); assertNull(memory2.pref)
    }

    @Test fun `a request that times out once is counted once, even when the engine answers late after the watchdog`() {
        val memory = Memory(); val release = java.util.concurrent.CountDownLatch(1); val started = java.util.concurrent.CountDownLatch(1)
        val done = java.util.concurrent.CountDownLatch(1)
        val h = host(mapOf(LocalPolishBackend.GPU to { started.countDown(); release.await(30, java.util.concurrent.TimeUnit.SECONDS); gpuTimingOut() },
            LocalPolishBackend.CPU to { FakeEngine(LocalPolishBackend.CPU) }), memory = memory, worker = { Thread { it.run(); done.countDown() }.apply { isDaemon = true }.start() })
        var out: LocalPolishHost.Result? = null; h.submit(req(1, deadline = 5_000)) { out = it }
        assertTrue(started.await(10, java.util.concurrent.TimeUnit.SECONDS))
        clock.advance(5_001); assertEquals(LocalPolishHost.Kind.TIMEOUT, out!!.kind); assertEquals("the watchdog counted", 1, memory.count)
        // The hung load now returns and the engine times out on its own deadline: the same request must not count again.
        release.countDown(); assertTrue(done.await(10, java.util.concurrent.TimeUnit.SECONDS))
        assertEquals("counted once", 1, memory.count); assertNull(memory.pref)
    }

    @Test fun `a request the watchdog ended before its worker started never starts`() {
        val memory = Memory(); val queued = mutableListOf<Runnable>()
        val h = host(mapOf(LocalPolishBackend.GPU to { gpuTimingOut() }, LocalPolishBackend.CPU to { FakeEngine(LocalPolishBackend.CPU) }), memory = memory, worker = { queued += it })
        var out: LocalPolishHost.Result? = null; h.submit(req(1, deadline = 5_000)) { out = it }
        clock.advance(5_001); assertEquals(LocalPolishHost.Kind.TIMEOUT, out!!.kind)
        queued.forEach { it.run() }
        assertTrue("no engine was loaded for a dead request", loads.isEmpty()); assertEquals(0, memory.count)
    }

    @Test fun `CPU is remembered only after the CPU retry succeeds`() {
        val memory = Memory()
        val gpu = FakeEngine(LocalPolishBackend.GPU) { _, _ -> throw RuntimeException("first request fails on GPU") }
        val cpu = FakeEngine(LocalPolishBackend.CPU) { _, _ -> throw RuntimeException("and on CPU") }
        val h = host(mapOf(LocalPolishBackend.GPU to { gpu }, LocalPolishBackend.CPU to { cpu }), memory = memory)
        assertEquals(LocalPolishHost.Kind.ENGINE_FAILED, run(h).kind)
        assertNull("a request that fails everywhere says nothing about the GPU", memory.pref)
    }

    @Test fun `a request that arrives while the process is shutting down is told so, not busy`() {
        val release = java.util.concurrent.CountDownLatch(1)
        val engine = object : LocalPolishEngine {
            override val backend = LocalPolishBackend.CPU
            override fun polish(system: String, user: String, maxOutputTokens: Int, deadlineMs: Long) = LocalPolishReply("x", 1, 1, 1, 1.0)
            override fun cancel() {}
            override fun close() { release.await(30, java.util.concurrent.TimeUnit.SECONDS) }
        }
        val h = host(mapOf(LocalPolishBackend.GPU to { engine }, LocalPolishBackend.CPU to { engine }), closer = { Thread(it).start() })
        run(h); h.trim()
        assertEquals("a leaving process is not a busy one: the client waits for it and asks a fresh one", LocalPolishHost.Kind.SHUTTING_DOWN, run(h, req(2)).kind)
        clock.advance(LocalPolishPlan.CLOSE_GRACE_MS + 1); assertEquals(1, exits); release.countDown()
    }

    @Test fun `the engine deadline is clearly shorter than the watchdog`() {
        val seen = mutableListOf<Long>()
        val e = object : LocalPolishEngine {
            override val backend = LocalPolishBackend.CPU
            override fun polish(system: String, user: String, maxOutputTokens: Int, deadlineMs: Long): LocalPolishReply { seen += deadlineMs; return LocalPolishReply("x", 1, 1, 1, 1.0) }
            override fun cancel() {}; override fun close() {}
        }
        val h = host(mapOf(LocalPolishBackend.GPU to { e }, LocalPolishBackend.CPU to { e }))
        run(h, req(1, deadline = 20_000)); run(h, req(2, deadline = 100_000)); run(h, req(3, deadline = 2_000))
        assertEquals(listOf(16_000L, 95_000L, 1_600L), seen)
        assertTrue(seen.zip(listOf(20_000L, 100_000L, 2_000L)).all { (engine, watchdog) -> engine < watchdog })
    }

    @Test fun `a section that could pass the context window is refused before it reaches the engine`() {
        val h = host()
        val fits = LocalPolishHost.Request(1, "gemma", "s", "x".repeat(300), 100, 20_000)
        assertEquals(LocalPolishHost.Kind.OK, run(h, fits).kind)
        val tamil = LocalPolishHost.Request(2, "gemma", "s".repeat(2800), "அ".repeat(2000), LocalPolishPlan.maxOutputTokens(2000), 20_000)
        assertEquals(LocalPolishHost.Kind.TOO_LARGE, run(h, tamil).kind)
        val edge = LocalPolishHost.Request(3, "gemma", "s", "x", LocalPolishPlan.CONTEXT_TOKENS - LocalPolishPlan.estimateTokens("s") - LocalPolishPlan.estimateTokens("x"), 20_000)
        assertEquals(LocalPolishHost.Kind.OK, run(h, edge).kind)
        assertEquals(LocalPolishHost.Kind.TOO_LARGE, run(h, edge.copy(id = 4, maxTokens = edge.maxTokens + 1)).kind)
        assertEquals("only the two requests that fit loaded an engine once", listOf(LocalPolishBackend.GPU), loads)
    }

    @Test fun `the token estimate is a cautious upper bound`() {
        assertEquals(158, LocalPolishPlan.estimateTokens("a".repeat(300)))      // half a token per plain character
        assertEquals(308, LocalPolishPlan.estimateTokens("அ".repeat(300)))       // one per letter of any script
        assertEquals(208, LocalPolishPlan.estimateTokens("7".repeat(100)))      // two per digit
        assertEquals(108, LocalPolishPlan.estimateTokens("\u3002".repeat(100))) // one per punctuation mark
        assertEquals(408, LocalPolishPlan.estimateTokens("\u2603".repeat(100))) // four for a symbol
        assertEquals(8, LocalPolishPlan.estimateTokens(""))
    }

    /**
     * Measured with the real Gemma tokenizer on one natural sentence per script (tokens per character): Latin 0.22, Tamil 0.26, Hindi 0.27, Greek 0.37,
     * Arabic 0.36, Thai 0.34, Hebrew 0.48, Georgian 0.49, Armenian 0.54, Japanese 0.53, Korean 0.55, Chinese 0.67, digits, emoji and symbols 1.0.
     * The estimate must stay above every one of them.
     */
    @Test fun `the estimate stays above the measured Gemma token rate of every script`() {
        val measured = mapOf(
            "Um so tomorrow I think we should move the review to Thursday" to 0.22, "நாளைக்கு காலைல பத்து மணிக்கு மீட்டிங் இருக்கு" to 0.26, "तो कल सुबह हम दस बजे मिलेंगे" to 0.27,
            "Θα συναντηθούμε αύριο το πρωί στις δέκα" to 0.37, "اممم غدا سنجتمع في الساعة العاشرة صباحا" to 0.36, "เราจะพบกันพรุ่งนี้เช้าตอนสิบโมง" to 0.34,
            "ניפגש מחר בבוקר בעשר, לא, באחת עשרה" to 0.48, "ხვალ დილით ათ საათზე შევხვდებით, არა" to 0.49, "Վաղը առավոտյան ժամը տասին կհանդիպենք" to 0.54,
            "明日の朝十時に会いましょう、いえ、十一時に" to 0.53, "내일 아침 열 시에 만나요, 아니, 열한 시에" to 0.55, "我们明天早上十点见面，不对，十一点，请在那之前把报告发给我" to 0.67,
            "0123456789 0123456789 0123456789" to 1.0, "😀😃😄😁😆😅🤣😂🙂🙃" to 1.0,
        )
        measured.forEach { (text, rate) ->
            val chars = text.codePointCount(0, text.length)
            assertTrue("$text: ${LocalPolishPlan.estimateTokens(text)} for ${chars * rate} measured", (LocalPolishPlan.estimateTokens(text) - 8) >= chars * rate)
        }
    }

    // Every script gets polished: a 600 character section is cut to fit, never refused as too large.

    private val sentences = linkedMapOf(
        "latin" to "Um so tomorrow I think we should move the review to Thursday and send the draft to Priya before that. ",
        "greek" to "Θα συναντηθούμε αύριο το πρωί στις δέκα και θα στείλω την αναφορά πριν από αυτό. ",
        "cyrillic" to "Мы встретимся завтра утром в десять, и я отправлю отчёт до этого времени. ",
        "tamil" to "நாளைக்கு காலைல பத்து மணிக்கு மீட்டிங் இருக்கு, அதுக்கு முன்னாடி அந்த அறிக்கையை அனுப்பிடுங்க. ",
        "hindi" to "तो कल सुबह हम दस बजे मिलेंगे, और रिपोर्ट पहले ही भेज देना। ",
        "arabic" to "غدا سنجتمع في الساعة العاشرة صباحا، وأرجو أن ترسل التقرير قبل ذلك. ",
        "hebrew" to "ניפגש מחר בבוקר בעשר, ותשלח את הדוח לפני כן בבקשה. ",
        "thai" to "เราจะพบกันพรุ่งนี้เช้าตอนสิบโมง และช่วยส่งรายงานก่อนหน้านั้นด้วยนะครับ ",
        "armenian" to "Վաղը առավոտյան ժամը տասին կհանդիպենք, և հաշվետվությունը ուղարկիր նախքան դա։ ",
        "georgian" to "ხვალ დილით ათ საათზე შევხვდებით, და ანგარიში ამაზე ადრე გამომიგზავნე. ",
        "chinese" to "我们明天早上十点见面，请在那之前把报告发给我，谢谢。",
        "japanese" to "明日の朝十時に会いましょう、その前に報告書を送ってください。",
        "korean" to "내일 아침 열 시에 만나요, 그 전에 보고서를 보내 주세요. ",
        "digits" to "Call 415 555 0132 or 650 555 0188 before 12:30 on 2026-11-09. ",
    )
    private fun section600(sentence: String): CleanupSection {
        val text = generateSequence { sentence }.take(60).joinToString("").take(600)
        return CleanupSection(text, "x".repeat(400), "y".repeat(400))
    }
    private fun userJson(s: CleanupSection) = org.json.JSONObject().put("target", s.target).put("before_context", s.before).put("after_context", s.after).put("language", "auto").put("dictionary", org.json.JSONArray()).toString()

    @Test fun `a 600 character section in every script is cut to fit the window, losslessly`() {
        // A system prompt 1,400 characters longer than today's (which already holds the correction rule): the cheap scripts still fit whole, the costly ones are cut.
        val system = PolishPrompts.phone() + "x".repeat(1400)
        sentences.forEach { (script, sentence) ->
            val sec = section600(sentence)
            val pieces = LocalPolishPlan.fit(sequenceOf(sec), system, ::userJson).toList()
            assertEquals("$script: the pieces join to the original", sec.target, pieces.joinToString("") { it.target })
            pieces.forEach { p ->
                assertTrue("$script: a piece of ${p.target.length} chars does not fit", LocalPolishPlan.fits(system, userJson(p), p.target.codePointCount(0, p.target.length)))
                assertTrue(p.before.length <= 400 && p.after.length <= 400)
            }
        }
        // Latin text stays whole. Chinese (the costliest natural script) first loses context, and with a still longer prompt it is split in pieces.
        assertEquals("latin stays whole", 1, LocalPolishPlan.fit(sequenceOf(section600(sentences.getValue("latin"))), system, ::userJson).count())
        val chinese = section600(sentences.getValue("chinese"))
        val trimmed = LocalPolishPlan.fit(sequenceOf(chinese), system, ::userJson).toList()
        assertEquals(1, trimmed.size); assertTrue("chinese lost context first", trimmed[0].before.length < 400)
        val longer = PolishPrompts.phone() + "x".repeat(2400)
        val split = LocalPolishPlan.fit(sequenceOf(chinese), longer, ::userJson).toList()
        assertTrue("chinese is split with a longer prompt", split.size > 1)
        assertEquals(chinese.target, split.joinToString("") { it.target })
        split.forEach { assertTrue(LocalPolishPlan.fits(longer, userJson(it), it.target.codePointCount(0, it.target.length))) }
    }

    @Test fun `a fitted section is never refused by the host, in any script`() {
        val h = host()
        val system = PolishPrompts.phone() + "x".repeat(1400)
        var id = 0
        sentences.forEach { (script, sentence) ->
            LocalPolishPlan.fit(sequenceOf(section600(sentence)), system, ::userJson).forEach { p ->
                val r = run(h, LocalPolishHost.Request(++id, "gemma", system, userJson(p), LocalPolishPlan.maxOutputTokens(p.target.codePointCount(0, p.target.length)), 20_000))
                assertEquals("$script: ${p.target.codePointCount(0, p.target.length)} code points", LocalPolishHost.Kind.OK, r.kind)
            }
        }
    }

    @Test fun `cutting is a no-op when a section already fits, and the pieces keep their neighbours as context`() {
        val system = "short system"
        val small = CleanupSection("hello there", "before", "after")
        assertEquals(listOf(small), LocalPolishPlan.fit(sequenceOf(small), system, ::userJson).toList())
        val big = CleanupSection("我们明天早上十点见面，".repeat(100), "", "")
        val cuts = LocalPolishPlan.fit(sequenceOf(big), PolishPrompts.phone(), ::userJson).toList()
        assertTrue(cuts.size > 1)
        assertEquals(big.target, cuts.joinToString("") { it.target })
        assertTrue("the second piece sees the end of the first", cuts[1].before.isNotEmpty()); assertTrue(cuts[0].after.isNotEmpty())
        assertTrue("cut at a sentence mark", cuts.dropLast(1).all { it.target.last() == '，' })
    }

    @Test fun `a section that cannot fit even as one character is passed on for the host to refuse`() {
        val tiny = CleanupSection("ab", "", "")
        val out = LocalPolishPlan.fit(sequenceOf(tiny), "z".repeat(20_000), ::userJson).toList()
        assertEquals("ab", out.joinToString("") { it.target }); assertTrue(out.size <= 2)
    }

    @Test fun `splitAt prefers a space or a sentence mark near the middle and never cuts a surrogate pair`() {
        assertEquals(6, LocalPolishPlan.splitAt("hello world again"))
        assertEquals(3, LocalPolishPlan.splitAt("好的。我们走吧吧"))
        val emoji = "\uD83D\uDE00".repeat(10)
        val at = LocalPolishPlan.splitAt(emoji); assertTrue(!Character.isLowSurrogate(emoji[at]))
    }

    // M2: a native cancel never meets a native close.

    @Test fun `a cancel that arrives while the engine is closing ends the process and never touches the engine`() {
        val inClose = java.util.concurrent.CountDownLatch(1); val release = java.util.concurrent.CountDownLatch(1)
        var cancels = 0
        val gpu = object : LocalPolishEngine {
            override val backend = LocalPolishBackend.GPU
            override fun polish(system: String, user: String, maxOutputTokens: Int, deadlineMs: Long): LocalPolishReply = throw RuntimeException("no OpenCL")
            override fun cancel() { cancels++ }
            override fun close() { inClose.countDown(); release.await(30, java.util.concurrent.TimeUnit.SECONDS) }
        }
        val h = host(mapOf(LocalPolishBackend.GPU to { gpu }, LocalPolishBackend.CPU to { FakeEngine(LocalPolishBackend.CPU) }), worker = { Thread(it).start() })
        var out: LocalPolishHost.Result? = null; h.submit(req(1, deadline = 60_000)) { out = it }
        assertTrue(inClose.await(10, java.util.concurrent.TimeUnit.SECONDS))
        h.cancel(1)
        assertEquals("no runtime cancel on a closing engine", 0, cancels)
        assertEquals(LocalPolishHost.Kind.CANCELLED, out!!.kind); assertEquals(1, exits)
        release.countDown()
    }

    @Test fun `a trim while a runtime cancel runs ends the process without closing the engine`() {
        val inCancel = java.util.concurrent.CountDownLatch(1); val release = java.util.concurrent.CountDownLatch(1)
        var closed = false
        val engine = object : LocalPolishEngine {
            override val backend = LocalPolishBackend.CPU
            override fun polish(system: String, user: String, maxOutputTokens: Int, deadlineMs: Long) = LocalPolishReply("x", 1, 1, 1, 1.0)
            override fun cancel() { inCancel.countDown(); release.await(30, java.util.concurrent.TimeUnit.SECONDS) }
            override fun close() { closed = true }
        }
        val queued = mutableListOf<Runnable>()
        val h = host(mapOf(LocalPolishBackend.GPU to { engine }, LocalPolishBackend.CPU to { engine }), worker = { queued += it }, canceller = { Thread(it).start() })
        // Load the engine with a first request, then start a second whose cancel blocks.
        h.submit(req(1)) { }; queued.removeAt(0).run()
        h.submit(req(2, deadline = 60_000)) { }; h.cancel(2)
        assertTrue(inCancel.await(10, java.util.concurrent.TimeUnit.SECONDS))
        clock.advance(LocalPolishPlan.CANCEL_GRACE_MS + 1); assertEquals("the grace timer ended the request and the process", 1, exits)
        h.trim(); assertFalse("no close while a cancel runs", closed)
        release.countDown()
    }

    // M3: out of bounds is answered, never dropped.

    @Test fun `a request outside the bounds gets a REFUSED answer at once and starts nothing`() {
        val h = host()
        val ok = req(1)
        listOf(ok.copy(deadlineMs = 10), ok.copy(deadlineMs = 700_000), ok.copy(deadlineMs = -5), ok.copy(maxTokens = 0), ok.copy(maxTokens = 9_000), ok.copy(maxTokens = -1))
            .forEachIndexed { i, r -> assertEquals("case $i", LocalPolishHost.Kind.REFUSED, run(h, r.copy(id = 100 + i)).kind) }
        assertTrue(loads.isEmpty()); assertEquals(0, clock.pending())
    }

    @Test fun `the deadline is capped and cannot overflow`() {
        assertEquals(LocalPolishPlan.MAX_DEADLINE_MS, LocalPolishPlan.deadlineMs(Int.MAX_VALUE, 1e-300, true))
        assertEquals(LocalPolishPlan.MAX_DEADLINE_MS, LocalPolishPlan.deadlineMs(Int.MAX_VALUE, Double.MIN_VALUE, false))
        assertTrue(LocalPolishPlan.deadlineMs(0, Double.POSITIVE_INFINITY, false) >= LocalPolishPlan.MIN_DEADLINE_MS)
        assertTrue(LocalPolishPlan.deadlineMs(-10, 5.0, true) > 0)
        assertTrue(LocalPolishPlan.deadlineMs(600, 0.001, false) <= LocalPolishPlan.MAX_DEADLINE_MS)
    }

    // L1: a close that blocks never keeps the process alive.

    @Test fun `an idle exit with a close that blocks still ends the process after the grace time`() {
        val release = java.util.concurrent.CountDownLatch(1); val inClose = java.util.concurrent.CountDownLatch(1)
        val engine = object : LocalPolishEngine {
            override val backend = LocalPolishBackend.CPU
            override fun polish(system: String, user: String, maxOutputTokens: Int, deadlineMs: Long) = LocalPolishReply("x", 1, 1, 1, 1.0)
            override fun cancel() {}
            override fun close() { inClose.countDown(); release.await(30, java.util.concurrent.TimeUnit.SECONDS) }
        }
        val h = host(mapOf(LocalPolishBackend.GPU to { engine }, LocalPolishBackend.CPU to { engine }), closer = { Thread(it).start() })
        run(h); clock.advance(LocalPolishPlan.IDLE_MS + 1)
        assertTrue(inClose.await(10, java.util.concurrent.TimeUnit.SECONDS)); assertEquals("not yet: the close is still running", 0, exits)
        clock.advance(LocalPolishPlan.CLOSE_GRACE_MS + 1); assertEquals(1, exits)
        release.countDown()
    }

    @Test fun `memory pressure with a close that blocks also ends the process after the grace time`() {
        val release = java.util.concurrent.CountDownLatch(1)
        val engine = object : LocalPolishEngine {
            override val backend = LocalPolishBackend.CPU
            override fun polish(system: String, user: String, maxOutputTokens: Int, deadlineMs: Long) = LocalPolishReply("x", 1, 1, 1, 1.0)
            override fun cancel() {}
            override fun close() { release.await(30, java.util.concurrent.TimeUnit.SECONDS) }
        }
        val h = host(mapOf(LocalPolishBackend.GPU to { engine }, LocalPolishBackend.CPU to { engine }), closer = { Thread(it).start() })
        run(h); h.trim(); assertEquals(0, exits)
        clock.advance(LocalPolishPlan.CLOSE_GRACE_MS + 1); assertEquals(1, exits); release.countDown()
    }

    @Test fun `both backends failing is an engine failure and the message is never passed on`() {
        val h = host(mapOf(LocalPolishBackend.GPU to { error("secret user text in a message") }, LocalPolishBackend.CPU to { error("secret user text in a message") }))
        val r = run(h)
        assertEquals(LocalPolishHost.Kind.ENGINE_FAILED, r.kind); assertFalse(r.toString().contains("secret"))
    }

    @Test fun `a model that is not installed or not verified is never loaded`() {
        val h = host(path = { null })
        assertEquals(LocalPolishHost.Kind.NOT_INSTALLED, run(h).kind); assertTrue(loads.isEmpty())
    }

    @Test fun `the verified path is what the runtime loads`() {
        var seen: String? = null
        val h = LocalPolishHost({ p, b, _, _ -> seen = p; FakeEngine(b) }, { "/verified/${it}.litertlm" }, "/c", Memory(), clock, direct, { exits++ })
        run(h); assertEquals("/verified/gemma.litertlm", seen)
    }

    @Test fun `a second request while one runs is refused as busy`() {
        val queued = mutableListOf<Runnable>(); val h = host(worker = { queued += it })
        var first: LocalPolishHost.Result? = null; h.submit(req(1)) { first = it }
        val busy = run(h, req(2))
        assertEquals(LocalPolishHost.Kind.BUSY, busy.kind)
        queued.forEach { it.run() }; assertEquals(LocalPolishHost.Kind.OK, first!!.kind)
    }

    @Test fun `the deadline ends the process and answers a timeout, without closing the engine`() {
        val engine = FakeEngine(LocalPolishBackend.CPU); val queued = mutableListOf<Runnable>()
        val h = host(mapOf(LocalPolishBackend.GPU to { engine }, LocalPolishBackend.CPU to { engine }), worker = { queued += it })
        var out: LocalPolishHost.Result? = null; h.submit(req(1, deadline = 5_000)) { out = it }
        clock.advance(4_999); assertNull(out); assertEquals(0, exits)
        clock.advance(2)
        assertEquals(LocalPolishHost.Kind.TIMEOUT, out!!.kind); assertEquals(1, exits); assertFalse("a native call may be running: never close under it", engine.closed)
        queued.forEach { it.run() }; assertEquals("a late answer is dropped", LocalPolishHost.Kind.TIMEOUT, out!!.kind)
    }

    @Test fun `a cancel asks the runtime first and ends the process only after the grace time`() {
        val engine = FakeEngine(LocalPolishBackend.CPU); val queued = mutableListOf<Runnable>()
        val h = host(mapOf(LocalPolishBackend.GPU to { engine }, LocalPolishBackend.CPU to { engine }), worker = { queued += it })
        var out: LocalPolishHost.Result? = null; h.submit(req(7, deadline = 60_000)) { out = it }
        // The worker is stuck in a native call: it has not run, so there is no result, and the cancel cannot reach the runtime.
        h.cancel(7)
        assertEquals(0, exits); assertNull(out)
        clock.advance(LocalPolishPlan.CANCEL_GRACE_MS - 1); assertEquals(0, exits)
        clock.advance(2)
        assertEquals(LocalPolishHost.Kind.CANCELLED, out!!.kind); assertEquals(1, exits)
    }

    @Test fun `a cancel for another request id does nothing`() {
        val queued = mutableListOf<Runnable>(); val h = host(worker = { queued += it })
        var out: LocalPolishHost.Result? = null; h.submit(req(1)) { out = it }
        h.cancel(2); clock.advance(LocalPolishPlan.CANCEL_GRACE_MS + 1)
        assertNull(out); assertEquals(0, exits)
    }

    @Test fun `a cancel that the runtime honours ends the request without killing the process`() {
        lateinit var hostRef: LocalPolishHost
        val engine = FakeEngine(LocalPolishBackend.CPU) { _, _ -> hostRef.cancel(1); throw RuntimeException("stopped by the runtime") }
        hostRef = host(mapOf(LocalPolishBackend.GPU to { engine }, LocalPolishBackend.CPU to { engine }))
        val r = run(hostRef, req(1))
        assertEquals(LocalPolishHost.Kind.CANCELLED, r.kind); assertEquals(0, exits); assertEquals(1, engine.cancels)
        clock.advance(LocalPolishPlan.CANCEL_GRACE_MS + 1); assertEquals("the grace timer was cleared by the answer", 0, exits)
    }

    @Test fun `the engine and the process go after the idle time, and a new request in time keeps them`() {
        val h = host()
        run(h, req(1)); clock.advance(LocalPolishPlan.IDLE_MS - 1); assertEquals(0, exits)
        run(h, req(2)); clock.advance(LocalPolishPlan.IDLE_MS - 1); assertEquals(0, exits)
        clock.advance(2); assertEquals(1, exits)
    }

    @Test fun `memory pressure with nothing running drops the engine and exits, and a running request is left alone`() {
        val engine = FakeEngine(LocalPolishBackend.CPU)
        val h = host(mapOf(LocalPolishBackend.GPU to { engine }, LocalPolishBackend.CPU to { engine }))
        run(h); h.trim(); assertTrue(engine.closed); assertEquals(1, exits)
        val queued = mutableListOf<Runnable>(); val busy = host(worker = { queued += it }); exits = 0
        busy.submit(req(3)) { }; busy.trim(); assertEquals(0, exits)
    }

    @Test fun `a request never prints its text`() {
        assertFalse(req(1).copy(user = "my secret words").toString().contains("secret"))
    }

    // The pure rules.

    @Test fun `the token budget is two per character plus room`() {
        assertEquals(64, LocalPolishPlan.maxOutputTokens(0)); assertEquals(1264, LocalPolishPlan.maxOutputTokens(600)); assertEquals(64, LocalPolishPlan.maxOutputTokens(-5))
    }

    @Test fun `the deadline follows the measured speed, never under 20 seconds, and the first section adds the engine start`() {
        assertEquals(20_000, LocalPolishPlan.deadlineMs(300, 45.0, false))
        assertEquals(50_000, LocalPolishPlan.deadlineMs(300, 45.0, true))
        assertTrue(LocalPolishPlan.deadlineMs(600, 45.0, false) in 24_000..24_500)
        // 8 tokens per second: 273 tokens / 8 = 34.1 s decode; 6 + 3 x 34.1 = about 108 s. The design says about 90 for a slow phone at 600 characters.
        assertTrue(LocalPolishPlan.deadlineMs(600, 8.0, false) in 100_000..115_000)
        assertEquals(LocalPolishPlan.deadlineMs(600, LocalPolishPlan.DEFAULT_TOKENS_PER_SECOND, false), LocalPolishPlan.deadlineMs(600, null, false))
        assertEquals(LocalPolishPlan.deadlineMs(600, 10.0, false), LocalPolishPlan.deadlineMs(600, 0.0, false))
        assertEquals(LocalPolishPlan.deadlineMs(600, 10.0, false), LocalPolishPlan.deadlineMs(600, Double.NaN, false))
    }

    @Test fun `the deadline allows for reading the prompt, at a cautious speed, and stays capped`() {
        assertEquals(20_000, LocalPolishPlan.deadlineMs(10, 45.0, false, 0))
        // 1,800 prompt tokens at 60 per second is 30 s of reading on top of the 6 s base.
        assertTrue(LocalPolishPlan.deadlineMs(10, 1000.0, false, 1_800) in 36_000..36_100)
        assertTrue(LocalPolishPlan.deadlineMs(10, 45.0, false, 1_800) > LocalPolishPlan.deadlineMs(10, 45.0, false, 0))
        assertEquals(LocalPolishPlan.MAX_DEADLINE_MS, LocalPolishPlan.deadlineMs(10, 45.0, true, Int.MAX_VALUE))
        assertEquals(20_000, LocalPolishPlan.deadlineMs(10, 45.0, false, -5))
    }

    @Test fun `the phone is skipped when hot, low on battery, in battery saver or short of memory, in that order`() {
        fun c(t: Int = 0, b: Int = 80, ch: Boolean = false, s: Boolean = false, m: Boolean = false) = LocalPolishPlan.Conditions(t, b, ch, s, m)
        assertNull(LocalPolishPlan.skip(c()))
        assertEquals(LocalPolishPlan.Skip.HOT, LocalPolishPlan.skip(c(t = 3))); assertEquals(LocalPolishPlan.Skip.HOT, LocalPolishPlan.skip(c(t = 6)))
        assertNull(LocalPolishPlan.skip(c(t = 2)))
        assertEquals(LocalPolishPlan.Skip.BATTERY_LOW, LocalPolishPlan.skip(c(b = 14))); assertNull(LocalPolishPlan.skip(c(b = 15)))
        assertNull("charging is fine", LocalPolishPlan.skip(c(b = 5, ch = true))); assertNull("unknown battery is fine", LocalPolishPlan.skip(c(b = -1)))
        assertEquals(LocalPolishPlan.Skip.BATTERY_SAVER, LocalPolishPlan.skip(c(s = true)))
        assertEquals(LocalPolishPlan.Skip.LOW_MEMORY, LocalPolishPlan.skip(c(m = true)))
        assertEquals(LocalPolishPlan.Skip.HOT, LocalPolishPlan.skip(c(t = 4, b = 1, s = true, m = true)))
        assertTrue(LocalPolishPlan.Skip.values().all { it.note.startsWith("Not polished on this phone") })
    }
}

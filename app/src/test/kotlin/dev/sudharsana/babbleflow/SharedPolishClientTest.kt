package dev.sudharsana.babbleflow

import android.content.ComponentName
import android.os.Handler
import android.os.Looper
import android.os.Messenger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * The real client and the real message handling of the service ([LocalPolishProtocol.serve]) over Android's Messenger, with a fake engine behind a real
 * [LocalPolishHost]. Two runs share one connection: a cancel of one must never reach the other.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SharedPolishClientTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val clock: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor()
    private val seenIds = Collections.synchronizedList(mutableListOf<Int>())
    private val release = CountDownLatch(1)
    private var serviceBinder: android.os.IBinder? = null
    private val warmUpInEngine = CountDownLatch(1)
    private val warmUpRelease = CountDownLatch(1)

    private class Memory : LocalPolishHost.BackendMemory {
        override fun preferred(): LocalPolishBackend? = null
        override fun remember(backend: LocalPolishBackend) {}
        override fun gpuFirstTimeouts() = 0
        override fun addGpuFirstTimeout() = 1
    }

    /** "STUDIO" text blocks in the engine until the engine is cancelled; anything else is answered at once. */
    private inner class Engine : LocalPolishEngine {
        override val backend = LocalPolishBackend.CPU
        private val cancelled = CountDownLatch(1)
        @Volatile var cancels = 0
        override fun polish(system: String, user: String, maxOutputTokens: Int, deadlineMs: Long): LocalPolishReply {
            val target = JSONObject(user).getString("target")
            if (target.startsWith("STUDIO")) { cancelled.await(30, TimeUnit.SECONDS); throw RuntimeException("stopped") }
            // The warm-up: the engine takes its time loading, then answers one token.
            if (user == LocalPolishPlan.WARMUP_USER) { warmUpInEngine.countDown(); warmUpRelease.await(30, TimeUnit.SECONDS); return LocalPolishReply("H", 1, 2, 1, 30.0) }
            return LocalPolishReply("done:$target", 1, 2, 3, 30.0)
        }
        override fun cancel() { cancels++; cancelled.countDown() }
        override fun close() {}
    }

    private fun serve(engine: Engine): LocalPolishHost {
        val host = LocalPolishHost(
            { _, _, _, _ -> engine }, { "/m/$it" }, "/c", Memory(),
            { delay, task -> val f = clock.schedule(task, delay, TimeUnit.MILLISECONDS); object : LocalPolishHost.Cancelable { override fun cancel() { f.cancel(false) } } },
            java.util.concurrent.Executor { Thread(it).apply { isDaemon = true }.start() }, { },
        )
        // The service's own handler, on the main looper, binding to this process under the component name the client asks for.
        val binder = Messenger(Handler(Looper.getMainLooper()) { msg -> seenIds += msg.data.getInt("id"); LocalPolishProtocol.serve(host, msg); true }).binder
        serviceBinder = binder
        shadowOf(app).setComponentNameAndServiceForBindService(ComponentName(app, LocalPolishService::class.java), binder)
        shadowOf(app).setBindServiceCallsOnServiceConnectedDirectly(true)
        return host
    }

    private fun <T> pump(job: Deferred<T>, ms: Long = 20_000): T {
        val end = System.nanoTime() + ms * 1_000_000
        while (!job.isCompleted && System.nanoTime() < end) { shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(5) }
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("the call finished", job.isCompleted)
        return runBlocking { job.await() }
    }
    private fun pumpUntil(ms: Long = 10_000, cond: () -> Boolean) {
        val end = System.nanoTime() + ms * 1_000_000
        while (!cond() && System.nanoTime() < end) { shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(5) }
        assertTrue(cond())
    }

    @After fun tearDown() { release.countDown(); warmUpRelease.countDown(); clock.shutdownNow() }

    private suspend fun polish(client: LocalPolishClient, text: String) = client.polish("gemma-4-e2b-it-litertlm-1", "system", JSONObject().put("target", text).toString(), 100, 30_000)

    @Test fun `a Studio re-polish and a keyboard tidy at the same time, one cancelled, the other still completes`() {
        val engine = Engine(); serve(engine)
        val client = LocalPolishClient.shared(app) // the one connection every cleaner uses
        val scope = CoroutineScope(Dispatchers.Default)
        val studio = scope.async { polish(client, "STUDIO re-polish") }
        pumpUntil { seenIds.isNotEmpty() } // the Studio request is in the engine
        val keyboard = scope.async { polish(client, "keyboard tidy") } // queues behind it on the connection
        Thread.sleep(300); shadowOf(Looper.getMainLooper()).idle()
        assertEquals("the keyboard request waits its turn: nothing reached the service yet", 1, seenIds.size)
        studio.cancel(); pump(scope.async { studio.join() })
        val result = pump(keyboard)
        assertEquals(LocalPolishHost.Kind.OK, result.kind); assertEquals("done:keyboard tidy", result.reply!!.text)
        assertTrue("the Studio run was cancelled", studio.isCancelled)
        assertEquals("the cancel reached the engine once, for the Studio request only", 1, engine.cancels)
        assertEquals("the cancel carried the Studio request id, and the keyboard request had its own", 2, seenIds.distinct().size)
        assertEquals(seenIds[0], seenIds[1])
    }

    @Test fun `a real request sent while the warm-up loads waits its turn, is not BUSY, and its deadline starts when it gets the lock`() {
        val engine = Engine(); serve(engine)
        val client = LocalPolishClient(app)      // its own connection: the shared one may still hold the service of an earlier test
        val scope = CoroutineScope(Dispatchers.Default)
        val warm = scope.async { client.polish("gemma-4-e2b-it-litertlm-1", "system", LocalPolishPlan.WARMUP_USER, LocalPolishPlan.WARMUP_MAX_TOKENS, 30_000) }
        assertTrue("the warm-up is in the engine", run { pumpUntil { warmUpInEngine.count == 0L }; true })
        // The real request has the shortest deadline there is (1 s) and waits more than twice that behind the warm-up.
        val real = scope.async { client.polish("gemma-4-e2b-it-litertlm-1", "system", JSONObject().put("target", "note").toString(), 100, LocalPolishPlan.MIN_DEADLINE_MS) }
        Thread.sleep(2_300); shadowOf(Looper.getMainLooper()).idle()
        assertFalse("still waiting behind the warm-up, not answered BUSY or TIMEOUT", real.isCompleted)
        assertEquals("nothing but the warm-up reached the service", 1, seenIds.size)
        warmUpRelease.countDown()
        assertEquals(LocalPolishHost.Kind.OK, pump(warm).kind)
        val answer = pump(real)
        assertEquals(LocalPolishHost.Kind.OK, answer.kind); assertEquals("done:note", answer.reply!!.text)
        assertEquals("the real request reached the service after it", 2, seenIds.size)
    }

    @Test fun `the client knows the engine probably still runs for a little under the idle time after an answer`() {
        val engine = Engine(); serve(engine)
        var now = 1_000L
        val client = LocalPolishClient(app, clock = { now })
        assertFalse("nothing answered yet", client.probablyWarm())
        val scope = CoroutineScope(Dispatchers.Default)
        assertEquals(LocalPolishHost.Kind.OK, pump(scope.async { polish(client, "note") }).kind)
        assertTrue(client.probablyWarm())
        now += LocalPolishPlan.IDLE_MS - 16_000; assertTrue("still inside the idle time minus the margin", client.probablyWarm())
        now += 2_000; assertFalse("close to the idle exit the engine may be gone", client.probablyWarm())
    }

    @Test fun `a request told the take is over while it waits for the lock sends nothing, and one already sent is not cancelled`() {
        val engine = Engine(); serve(engine)
        val client = LocalPolishClient(app)
        val scope = CoroutineScope(Dispatchers.Default)
        val studio = scope.async { polish(client, "STUDIO re-polish") }
        pumpUntil { seenIds.isNotEmpty() }                                    // a request holds the lock, in the engine
        var wanted = true
        val warm = scope.async { client.polish("gemma-4-e2b-it-litertlm-1", "system", LocalPolishPlan.WARMUP_USER, LocalPolishPlan.WARMUP_MAX_TOKENS, 30_000) { wanted } }
        Thread.sleep(300); shadowOf(Looper.getMainLooper()).idle()
        wanted = false                                                        // the take ends while the warm-up waits for the lock
        studio.cancel(); pump(scope.async { studio.join() })
        val answer = pump(warm)
        assertEquals(LocalPolishHost.Kind.CANCELLED, answer.kind)
        assertEquals("the warm-up never reached the engine", 1L, warmUpInEngine.count)
        assertEquals("only the first request was ever posted to the service", 1, seenIds.distinct().size)
        // A warm-up that was already sent is never cancelled by the guard turning false.
        wanted = true
        val sentWarm = scope.async { client.polish("gemma-4-e2b-it-litertlm-1", "system", LocalPolishPlan.WARMUP_USER, LocalPolishPlan.WARMUP_MAX_TOKENS, 30_000) { wanted } }
        pumpUntil { warmUpInEngine.count == 0L }
        wanted = false; warmUpRelease.countDown()
        assertEquals(LocalPolishHost.Kind.OK, pump(sentWarm).kind)
    }

    @Test fun `a take that is over before the call starts never binds, and one that ends during a cold bind sends nothing`() {
        val engine = Engine(); serve(engine)
        shadowOf(app).setBindServiceCallsOnServiceConnectedDirectly(false)          // a cold bind: the connection comes later
        val client = LocalPolishClient(app)
        val scope = CoroutineScope(Dispatchers.Default)
        fun warm(wanted: () -> Boolean) = scope.async { client.polish("gemma-4-e2b-it-litertlm-1", "system", LocalPolishPlan.WARMUP_USER, LocalPolishPlan.WARMUP_MAX_TOKENS, 30_000, wanted) }
        // Already over when the call gets the lock: it does not even start the engine's process.
        assertEquals(LocalPolishHost.Kind.CANCELLED, pump(warm { false }).kind)
        assertTrue("no bind was attempted", shadowOf(app).boundServiceConnections.isEmpty())
        // Over while the bind is in flight: nothing is sent once the connection arrives.
        var wanted = true
        val during = warm { wanted }
        // Wait for the bind WITHOUT idling the main looper: with Robolectric's non direct binds, an idle() delivers the posted onServiceConnected itself,
        // and the connection would arrive (and the call be sent) before the take is marked over below.
        val bindDeadline = System.nanoTime() + 10_000_000_000L
        while (shadowOf(app).boundServiceConnections.isEmpty() && System.nanoTime() < bindDeadline) Thread.sleep(5)
        assertTrue("the bind started", shadowOf(app).boundServiceConnections.isNotEmpty())
        wanted = false
        shadowOf(app).boundServiceConnections.first().onServiceConnected(ComponentName(app, LocalPolishService::class.java), serviceBinder!!)
        assertEquals(LocalPolishHost.Kind.CANCELLED, pump(during).kind)
        assertEquals("the engine never saw a warm-up", 1L, warmUpInEngine.count)
    }

    @Test fun `a dropped connection means the engine no longer counts as warm`() {
        val engine = Engine(); serve(engine)
        val client = LocalPolishClient(app, clock = { 1_000L })
        val scope = CoroutineScope(Dispatchers.Default)
        assertEquals(LocalPolishHost.Kind.OK, pump(scope.async { polish(client, "note") }).kind)
        assertTrue(client.probablyWarm())
        client.unbind()
        assertFalse(client.probablyWarm())
    }

    /** A service that answers every request with SHUTTING_DOWN, then goes away: its connections get the death notice and the next bind reaches [next]. */
    private fun leavingService(next: android.os.IBinder?, calls: java.util.concurrent.atomic.AtomicInteger, goesAfterMs: Long = 0): android.os.IBinder {
        val name = ComponentName(app, LocalPolishService::class.java)
        lateinit var self: android.os.IBinder
        val messenger = Messenger(Handler(Looper.getMainLooper()) { msg ->
            if (msg.what == LocalPolishProtocol.MSG_POLISH) {
                calls.incrementAndGet()
                msg.replyTo.send(android.os.Message.obtain(null, LocalPolishProtocol.MSG_RESULT).apply { data = LocalPolishProtocol.result(LocalPolishHost.Result(msg.data.getInt("id"), LocalPolishHost.Kind.SHUTTING_DOWN)) })
                // The process takes [goesAfterMs] to exit, as a real one does while it closes its engine.
                Thread {
                    Thread.sleep(goesAfterMs)
                    Handler(Looper.getMainLooper()).post {
                        shadowOf(app).setComponentNameAndServiceForBindService(name, next ?: self)
                        shadowOf(app).boundServiceConnections.toList().forEach { it.onServiceDisconnected(name) }
                    }
                }.start()
            }
            true
        })
        self = messenger.binder
        return self
    }

    @Test fun `a request that arrives while the process is leaving waits for it to go and is served by a fresh one`() {
        val engine = Engine(); serve(engine)                              // the fresh process
        val fresh = serviceBinder!!; val leaving = java.util.concurrent.atomic.AtomicInteger()
        shadowOf(app).setComponentNameAndServiceForBindService(ComponentName(app, LocalPolishService::class.java), leavingService(fresh, leaving, goesAfterMs = 600))
        val client = LocalPolishClient(app)
        val answer = pump(CoroutineScope(Dispatchers.Default).async { polish(client, "note") })
        assertEquals("not refused because the process was leaving", LocalPolishHost.Kind.OK, answer.kind); assertEquals("done:note", answer.reply!!.text)
        assertEquals("the leaving process was asked once, and not again while it was still there", 1, leaving.get())
    }

    @Test fun `if the next process refuses too, the step fails like any other failure`() {
        val engine = Engine(); serve(engine)
        val leaving = java.util.concurrent.atomic.AtomicInteger()
        shadowOf(app).setComponentNameAndServiceForBindService(ComponentName(app, LocalPolishService::class.java), leavingService(null, leaving))
        val client = LocalPolishClient(app)
        val answer = pump(CoroutineScope(Dispatchers.Default).async { polish(client, "note") })
        assertEquals(LocalPolishHost.Kind.PROCESS_DIED, answer.kind); assertEquals("asked twice, then given up", 2, leaving.get())
    }

    @Test fun `request ids are unique across every client of the process, so a cancel names exactly one request`() {
        val engine = Engine(); serve(engine)
        val a = LocalPolishClient(app); val b = LocalPolishClient(app)
        val scope = CoroutineScope(Dispatchers.Default)
        val jobs = listOf(a, b, a, b, a, b).mapIndexed { i, c -> scope.async { polish(c, "note $i") } }
        jobs.forEach { pump(it) }
        val posted = seenIds.toList()
        assertEquals("six requests", 6, posted.size); assertEquals("no id is used twice, whatever the client", 6, posted.distinct().size)
    }

    @Test fun `a run cancelled before anything was sent does not hold the lock`() {
        // The service never answers the bind, so the call is still binding when it is cancelled: there is nothing in the service to wait for.
        shadowOf(app).setBindServiceCallsOnServiceConnectedDirectly(false)
        val client = LocalPolishClient(app)
        val scope = CoroutineScope(Dispatchers.Default)
        val run = scope.async { polish(client, "stuck binding") }
        Thread.sleep(300)
        val t0 = System.nanoTime()
        // The looper is not pumped: the bind callback never comes, as in a service that does not answer.
        run.cancel(); runBlocking { run.join() }
        val ms = (System.nanoTime() - t0) / 1_000_000
        assertTrue("the cancel returned in $ms ms, not after the cancel wait", ms < LocalPolishPlan.CANCEL_GRACE_MS)
        assertTrue(run.isCancelled)
    }

    @Test fun `the app has one shared connection`() {
        assertSame(LocalPolishClient.shared(app), LocalPolishClient.shared(app))
    }
}

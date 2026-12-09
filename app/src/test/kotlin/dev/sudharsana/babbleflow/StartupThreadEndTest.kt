package dev.sudharsana.babbleflow

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.FixMethodOrder
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.MethodSorters
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowQueuedWork
import java.util.LinkedList
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * A start up thread that writes with `commit()` while another write to the same file is in flight does not write itself: it queues the write on
 * `android.app.QueuedWork` and waits for it. Robolectric's reset between tests drops what is queued there ([ShadowQueuedWork.reset]), so a thread
 * still waiting then waits for ever, and every later [awaitStartupWork] in the JVM failed after 20 seconds. [TestBabbleFlowApplication] ends the
 * threads of a test before that reset; the helper leaves out one an earlier test still left behind.
 *
 * These tests hold the `QueuedWork` thread with a latch (no sleep, no poll of a thread state): each step is a signal the code under test gives.
 * The two `step` tests run in this order on purpose: the second looks at what the first left behind after Robolectric tore its test down. Run alone, the
 * second is skipped (an assumption), not failed.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class StartupThreadEndTest {
    /**
     * Holds the one thread that runs `QueuedWork` and records which thread queues each write, so a test knows (from the queue itself) that a commit
     * went to the queue and not to disk.
     */
    private class QueuedWorkProbe {
        private val queuedWork = Class.forName("android.app.QueuedWork")
        private val handlerFree = CountDownLatch(1)
        /** `QueuedWork.sLock`: `queue()` adds the work and posts the message to the handler inside it, and the reset clears the list without it. */
        private val lock = queuedWork.getDeclaredField("sLock").apply { isAccessible = true }.get(null)!!
        /** The thread that called `add` on the work list, in order. */
        val queuedBy = LinkedBlockingQueue<Thread>()

        private fun queue(work: Runnable) {
            queuedWork.getDeclaredMethod("queue", Runnable::class.java, Boolean::class.javaPrimitiveType).apply { isAccessible = true }.invoke(null, work, false)
        }

        /** The `QueuedWork` thread is inside a task that does not return until [release]; every write queued from now on waits behind it. */
        fun hold() {
            val inside = CountDownLatch(1)
            queue(Runnable { inside.countDown(); handlerFree.await(WAIT_MILLIS, TimeUnit.MILLISECONDS) })
            assertTrue("the QueuedWork thread took the holding task", inside.await(WAIT_MILLIS, TimeUnit.MILLISECONDS))
            // It took the list of pending work when it started the task, so the list in use now is a new one: swap in one that tells who adds to it.
            val tracking = object : LinkedList<Runnable>() {
                // Record after the add, so a thread seen here has its write in the list.
                override fun add(element: Runnable): Boolean = super.add(element).also { queuedBy.add(Thread.currentThread()) }
            }
            synchronized(lock) { queuedWork.getDeclaredField("sWork").apply { isAccessible = true }.set(null, tracking) }
        }

        fun release() = handlerFree.countDown()

        /**
         * Blocks until [thread] has put a write on the queue and `queue()` is done with it. The list records the thread from inside `queue()`, which still
         * holds `sLock` and has yet to post the message that runs the work; taking `sLock` here waits for that, so a reset that follows cannot clear the list
         * between the add and the post (it would let the write run once the held thread is freed, and the thread would not stay parked).
         */
        fun awaitQueuedBy(thread: Thread) {
            while (true) {
                val next = queuedBy.poll(WAIT_MILLIS, TimeUnit.MILLISECONDS) ?: error("$thread never queued a write")
                if (next === thread) { synchronized(lock) {}; return }
            }
        }

        /** A write to [prefs] from another thread that stays in flight: `apply()` queues its write, which the held thread cannot run. */
        fun writeInFlight(prefs: SharedPreferences): Thread {
            val applier = Thread { prefs.edit().putInt("in-flight-${UUID.randomUUID()}", 1).apply() }.apply { isDaemon = true; start() }
            awaitQueuedBy(applier)
            return applier
        }

        /** Returns once the `QueuedWork` thread has run everything queued before this call. */
        fun awaitQueueRun() {
            val ran = CountDownLatch(1)
            queue(Runnable { ran.countDown() })
            assertTrue("the QueuedWork thread ran the marker", ran.await(WAIT_MILLIS, TimeUnit.MILLISECONDS))
        }
    }

    /** An application built and started by hand, as another test's would be. */
    private fun startApplication(): BabbleFlowApplication {
        val base = RuntimeEnvironment.getApplication()
        val other = object : BabbleFlowApplication() {
            override fun processNameOf() = base.packageName
            override fun phoneModelInstalled() = false
        }
        Application::class.java.getDeclaredMethod("attach", Context::class.java).apply { isAccessible = true }.invoke(other, base)
        other.onCreate()
        return other
    }

    @Test fun `the Robolectric reset drops a commit queued behind another write and its thread stays parked`() {
        // The start up hook ends this test's own start up work before the body, so this is already done; the wait stays so the test is right on its own: a start
        // up write that landed on the held queue below would be dropped by the reset and fail the assertions about the committing thread.
        awaitStartupStamp(RuntimeEnvironment.getApplication())
        val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("probe-${UUID.randomUUID()}", Context.MODE_PRIVATE)
        val probe = QueuedWorkProbe()
        probe.hold()
        val applier = probe.writeInFlight(prefs)
        val result = AtomicReference<Boolean?>(null)
        val committer = Thread { result.set(prefs.edit().putInt("k", 1).commit()) }.apply { isDaemon = true; start() }
        try {
            probe.awaitQueuedBy(committer) // the commit did not write on its own thread: it is on the queue, and waits
            ShadowQueuedWork.reset() // the reset Robolectric runs between two tests
            probe.release()
            probe.awaitQueueRun() // anything that survived the reset has run by now, in order
            assertTrue("the dropped write is never counted down, so the committing thread is parked for good", committer.isAlive)
            assertNull(result.get())
            committer.interrupt() // commit() gives up on an interrupt and returns false
            committer.join(WAIT_MILLIS)
            assertFalse("an interrupt ends it", committer.isAlive)
            assertEquals(false, result.get())
        } finally { probe.release(); committer.interrupt(); applier.join(WAIT_MILLIS) }
    }

    @Test fun `the next wait interrupts a thread an earlier test left parked and passes`() {
        awaitStartupStamp(RuntimeEnvironment.getApplication()) // the real start up work first, with the full budget: the short one below is for the fake thread only
        val release = CountDownLatch(1)
        val ended = AtomicBoolean(false)
        // What a thread parked in a dropped commit() does: waits for a count that never comes, and gives up when it is interrupted.
        val parked = Thread { try { release.await() } catch (e: InterruptedException) { ended.set(true) } }.apply { isDaemon = true }
        BabbleFlowApplication.startupThreads.add(parked); parked.start()
        StartupThreads.markEarlier(parked)
        val reports = StartupThreads.reports.size
        try {
            awaitStartupWork(waitMillis = 100)
            assertTrue("the thread was interrupted and ended", ended.get())
            assertFalse(parked.isAlive)
            assertEquals("it was reported once, with its stack", reports + 1, StartupThreads.reports.size)
            awaitStartupWork(waitMillis = 100)
            assertEquals("and not again", reports + 1, StartupThreads.reports.size)
        } finally { release.countDown(); BabbleFlowApplication.startupThreads.remove(parked) }
    }

    @Test fun `the next wait leaves out an earlier thread that ignores the interrupt and still passes`() {
        awaitStartupStamp(RuntimeEnvironment.getApplication())
        val release = CountDownLatch(1)
        val interrupts = java.util.concurrent.atomic.AtomicInteger()
        val caught = CountDownLatch(1) // counts down once the thread has caught its first interrupt: the join of the wait does not say that
        val stubborn = Thread { while (true) { try { release.await(); return@Thread } catch (e: InterruptedException) { interrupts.incrementAndGet(); caught.countDown() } } }.apply { isDaemon = true }
        BabbleFlowApplication.startupThreads.add(stubborn); stubborn.start()
        StartupThreads.markEarlier(stubborn)
        val reports = StartupThreads.reports.size
        try {
            awaitStartupWork(waitMillis = 100, interruptMillis = 100) // it never ends, so a short budget cannot make this fail
            assertTrue(StartupThreads.isGivenUp(stubborn))
            assertTrue("it is still alive: only the wait for it was given up", stubborn.isAlive)
            assertEquals(reports + 1, StartupThreads.reports.size)
            awaitStartupWork(waitMillis = 100, interruptMillis = 100) // no new wait, no new report
            assertEquals(reports + 1, StartupThreads.reports.size)
            // The wait gave up on the thread after its join budget, which a starved runner can spend before the thread has run its catch block: wait for the signal, then count.
            assertTrue("the thread caught the interrupt", caught.await(WAIT_MILLIS, TimeUnit.MILLISECONDS))
            assertEquals("interrupted exactly once", 1, interrupts.get())
        } finally { release.countDown(); stubborn.join(WAIT_MILLIS); BabbleFlowApplication.startupThreads.remove(stubborn) }
    }

    @Test fun `the wait still fails loudly for a thread of the running test and does not interrupt it`() {
        awaitStartupStamp(RuntimeEnvironment.getApplication())
        val release = CountDownLatch(1)
        val interrupted = AtomicBoolean(false)
        val own = Thread { try { release.await() } catch (e: InterruptedException) { interrupted.set(true) } }.apply { isDaemon = true }
        BabbleFlowApplication.startupThreads.add(own); own.start()
        try {
            val failure = try { awaitStartupWork(waitMillis = 100); null } catch (e: IllegalStateException) { e }
            assertNotNull("a thread of this test that does not end fails the wait", failure)
            assertTrue(failure!!.message!!.startsWith("a startup thread was still running after 100 ms"))
            assertTrue("the failure shows the stack of the thread of this test, not another one", failure.message!!.contains("StartupThreadEndTest.kt"))
            assertTrue(own.isAlive)
            assertFalse("a thread of the running test is never interrupted by the wait", interrupted.get())
            assertFalse(StartupThreads.isGivenUp(own))
        } finally { release.countDown(); own.join(WAIT_MILLIS); BabbleFlowApplication.startupThreads.remove(own) }
    }

    @Test fun `the end of a test frees the usage log thread parked in a dropped commit and fails the test that owns it`() {
        val app = RuntimeEnvironment.getApplication()
        awaitStartupStamp(app)
        val prefs = app.getSharedPreferences("probe-${UUID.randomUUID()}", Context.MODE_PRIVATE)
        val probe = QueuedWorkProbe()
        probe.hold()
        val applier = probe.writeInFlight(prefs)
        val onUsageThread = AtomicReference<Thread?>(null)
        val started = CountDownLatch(1)
        // The usage log's own writes are commits too (the pending clear mark): this one runs on the shared usage log thread, behind the write in flight.
        val sink = UsageLogSink(UsageLog(UsageDatabase(app, "w-${UUID.randomUUID()}.db")), setLastPruned = { onUsageThread.set(Thread.currentThread()); started.countDown(); prefs.edit().putInt("k", 1).commit() })
        try {
            sink.pruneNow()
            assertTrue(started.await(WAIT_MILLIS, TimeUnit.MILLISECONDS))
            probe.awaitQueuedBy(onUsageThread.get()!!)
            ShadowQueuedWork.reset() // the write is dropped: the usage log thread would wait for ever, and so would every later drain of it
            probe.release()
            val reports = StartupThreads.reports.size
            // This test dropped the write itself in the middle of its body, so the thread that waits for it is the test's own: it is freed, and the test fails.
            val failure = try { StartupThreads.endThreadsOfThisTest(waitMillis = 100, drainMillis = 100); null } catch (e: AssertionError) { e }
            assertNotNull("a usage log thread that needed the interrupt fails the test that owns it", failure)
            assertTrue(failure!!.message!!.contains("usage log thread"))
            assertTrue("with its stack", failure.message!!.contains("StartupThreadEndTest.kt"))
            assertEquals("the usage log thread was reported once", reports + 1, StartupThreads.reports.size)
            assertTrue("the usage log thread takes work again", UsageLogSink.awaitQueuedWork(WAIT_MILLIS))
            assertFalse("it ended on the interrupt, so it is not given up", StartupThreads.usageLogStuck())
            StartupThreads.endThreadsOfThisTest() // not again: one incident fails one test
        } finally { probe.release(); applier.join(WAIT_MILLIS) }
    }

    @Test fun `the end of a test fails the test that owns a start up thread that needed an interrupt, once`() {
        awaitStartupStamp(RuntimeEnvironment.getApplication())
        val release = CountDownLatch(1)
        // Hung, but it gives up on an interrupt (a commit does): nothing was dropped here, so this is a hang of the test's own thread and not a reset.
        val hung = Thread { try { release.await() } catch (e: InterruptedException) { /* gives up */ } }.apply { isDaemon = true; name = "hung-start-up" }
        BabbleFlowApplication.startupThreads.add(hung); hung.start()
        try {
            val failure = try { StartupThreads.endThreadsOfThisTest(waitMillis = 100); null } catch (e: AssertionError) { e }
            assertNotNull("a thread of this test that is alive after its test ended fails the test, even when an interrupt frees it", failure)
            assertTrue(failure!!.message!!.contains("hung-start-up"))
            assertTrue("with its stack", failure.message!!.contains("StartupThreadEndTest.kt"))
            assertTrue(failure.message!!.contains("ended only after an interrupt"))
            assertFalse("the interrupt freed it", hung.isAlive)
            assertFalse("so it is not given up", StartupThreads.isGivenUp(hung))
            StartupThreads.endThreadsOfThisTest(waitMillis = 100) // not again
        } finally { release.countDown(); hung.join(WAIT_MILLIS); BabbleFlowApplication.startupThreads.remove(hung) }
    }

    @Test fun `the end of a test fails the test that owns a thread which ignores the interrupt, once, and the next wait passes`() {
        awaitStartupStamp(RuntimeEnvironment.getApplication())
        val release = CountDownLatch(1)
        val stubborn = Thread { while (true) { try { release.await(); return@Thread } catch (e: InterruptedException) { /* swallowed, as a thread that carries on would */ } } }
            .apply { isDaemon = true; name = "stubborn-start-up" }
        BabbleFlowApplication.startupThreads.add(stubborn); stubborn.start() // listed after this test's application was built: it belongs to this test
        try {
            val failure = try { StartupThreads.endThreadsOfThisTest(waitMillis = 100, interruptMillis = 100); null } catch (e: AssertionError) { e }
            assertNotNull("a thread that survives the interrupt fails the test that owns it", failure)
            assertTrue(failure!!.message!!.contains("stubborn-start-up"))
            assertTrue("with its stack", failure.message!!.contains("StartupThreadEndTest.kt"))
            assertTrue("it is left out of later waits", StartupThreads.isGivenUp(stubborn))
            StartupThreads.endThreadsOfThisTest(waitMillis = 100, interruptMillis = 100) // not again: one incident fails one test
            awaitStartupWork(waitMillis = 100, interruptMillis = 100) // and the next wait passes
        } finally { release.countDown(); stubborn.join(WAIT_MILLIS); BabbleFlowApplication.startupThreads.remove(stubborn) }
    }

    @Test fun `the end of a test fails the test that owns a usage log thread an interrupt cannot free, once, and the next wait passes`() {
        val app = RuntimeEnvironment.getApplication()
        awaitStartupStamp(app)
        val release = CountDownLatch(1)
        val started = CountDownLatch(1)
        // A task on the shared usage log thread that swallows the interrupt, as one waiting on a lock another thread holds would.
        val sink = UsageLogSink(UsageLog(UsageDatabase(app, "w-${UUID.randomUUID()}.db")), setLastPruned = {
            started.countDown()
            while (true) { try { release.await(); break } catch (e: InterruptedException) { /* swallowed */ } }
        })
        try {
            sink.pruneNow()
            assertTrue(started.await(WAIT_MILLIS, TimeUnit.MILLISECONDS))
            val failure = try { StartupThreads.endThreadsOfThisTest(waitMillis = 100, interruptMillis = 100, drainMillis = 100); null } catch (e: AssertionError) { e }
            assertNotNull("a usage log thread that survives the interrupt fails the test that owns it", failure)
            assertTrue(failure!!.message!!.contains("usage log thread"))
            assertTrue("with its stack", failure.message!!.contains("StartupThreadEndTest.kt"))
            assertTrue("the stuck worker is left out of later drains", StartupThreads.usageLogStuck())
            val reports = StartupThreads.reports.size
            StartupThreads.endThreadsOfThisTest(waitMillis = 100, interruptMillis = 100, drainMillis = 100) // not again: one incident fails one test
            awaitStartupWork(waitMillis = 100, interruptMillis = 100) // and the next wait passes: it does not drain behind the stuck worker, with the full budget
            assertEquals("and nothing is reported again", reports, StartupThreads.reports.size)
        } finally {
            release.countDown()
            assertTrue("the usage log thread takes work again once it is let go", UsageLogSink.awaitQueuedWork(WAIT_MILLIS))
            assertTrue("and the wait that left it out sees it free", StartupThreads.awaitUsageLogFreed(WAIT_MILLIS))
            assertFalse("so it is no longer left out", StartupThreads.usageLogStuck())
        }
    }

    @Test fun `the application of every test is the test application with the end of test hook`() {
        assertSame(TestBabbleFlowApplication::class.java, RuntimeEnvironment.getApplication().javaClass)
        assertTrue("it is still the application of the manifest", RuntimeEnvironment.getApplication() is BabbleFlowApplication)
    }

    @Test fun `the start up hook fails the test that owns a start up thread that needed an interrupt, before its body, and leaves the end seam alone`() {
        awaitStartupStamp(RuntimeEnvironment.getApplication())
        val release = CountDownLatch(1)
        val hung = Thread { try { release.await() } catch (e: InterruptedException) { /* gives up */ } }.apply { isDaemon = true; name = "hung-before-body" }
        BabbleFlowApplication.startupThreads.add(hung); hung.start()
        val endSeamCalls = java.util.concurrent.atomic.AtomicInteger()
        StartupThreads.beforeEnding = { endSeamCalls.incrementAndGet() }
        try {
            val failure = try { StartupThreads.awaitThreadsBeforeTest(waitMillis = 100); null } catch (e: AssertionError) { e }
            assertNotNull("a start up thread that is still alive when the test is about to start fails the test, even when an interrupt frees it", failure)
            assertTrue(failure!!.message!!.contains("hung-before-body"))
            assertTrue("with its stack", failure.message!!.contains("StartupThreadEndTest.kt"))
            assertTrue(failure.message!!.contains("ended only after an interrupt"))
            assertTrue("it says the thread was still running before the body, not after the test", failure.message!!.contains("before its test body ran"))
            assertFalse(failure.message!!.contains("after its test ended"))
            assertFalse("the interrupt freed it", hung.isAlive)
            assertEquals("the seam of the end of a test belongs to the end hook", 0, endSeamCalls.get())
            StartupThreads.awaitThreadsBeforeTest(waitMillis = 100) // not again
        } finally { StartupThreads.beforeEnding = null; release.countDown(); hung.join(WAIT_MILLIS); BabbleFlowApplication.startupThreads.remove(hung) }
    }

    @Test fun `the start up hook fails the test that owns a usage log thread that needed an interrupt, before its body`() {
        val app = RuntimeEnvironment.getApplication()
        awaitStartupStamp(app)
        val started = CountDownLatch(1)
        val gaveUp = AtomicBoolean(false)
        val release = CountDownLatch(1)
        // A task on the shared usage log thread that waits for ever and gives up on an interrupt, as a commit parked in a dropped write does.
        val sink = UsageLogSink(UsageLog(UsageDatabase(app, "w-${UUID.randomUUID()}.db")), setLastPruned = { started.countDown(); try { release.await() } catch (e: InterruptedException) { gaveUp.set(true) } })
        try {
            sink.pruneNow()
            assertTrue(started.await(WAIT_MILLIS, TimeUnit.MILLISECONDS))
            val failure = try { StartupThreads.awaitThreadsBeforeTest(waitMillis = 100, drainMillis = 100); null } catch (e: AssertionError) { e }
            assertNotNull("a usage log thread that is still busy when the test is about to start fails the test", failure)
            assertTrue(failure!!.message!!.contains("usage log thread"))
            assertTrue(failure.message!!.contains("before its test body ran"))
            assertTrue("the interrupt freed the task", gaveUp.get() || UsageLogSink.awaitQueuedWork(WAIT_MILLIS))
            assertFalse("it ended on the interrupt, so it is not left out", StartupThreads.usageLogStuck())
        } finally { release.countDown(); assertTrue(UsageLogSink.awaitQueuedWork(WAIT_MILLIS)) }
    }

    @Test fun `both hooks put the interrupt flag of the test thread back and do not throw on it`() {
        awaitStartupStamp(RuntimeEnvironment.getApplication())
        // A test can leave the flag set (it interrupted itself, or a runner did). join throws at once when it is, so the hook must wait with the flag cleared.
        for (hook in listOf("end", "start")) {
            val release = CountDownLatch(1)
            val worker = Thread { try { release.await() } catch (e: InterruptedException) { /* not expected */ } }.apply { isDaemon = true; name = "worker-$hook" }
            BabbleFlowApplication.startupThreads.add(worker); worker.start()
            // The hook reaches the thread, then the thread is let go: the join has to wait for a thread that is still running, which is what throws.
            if (hook == "end") StartupThreads.beforeEnding = { release.countDown() } else StartupThreads.beforeStarting = { if (it is Thread) release.countDown() }
            Thread.currentThread().interrupt()
            try {
                if (hook == "end") StartupThreads.endThreadsOfThisTest() else StartupThreads.awaitThreadsBeforeTest()
                assertTrue("the $hook hook gave the flag back", Thread.currentThread().isInterrupted)
                assertFalse("the $hook hook waited for the thread", worker.isAlive)
            } finally { Thread.interrupted(); release.countDown(); worker.join(WAIT_MILLIS); BabbleFlowApplication.startupThreads.remove(worker) }
        }
    }

    companion object {
        private var leftBehind: Thread? = null
        private var held: QueuedWorkProbe? = null
        private var reportsBefore = 0
        // Step 3 arms, step 4 reads.
        private var gatedWarm: AtomicReference<Thread?>? = null
        private var usageTaskDone: AtomicBoolean? = null
        private var releases: List<CountDownLatch> = emptyList()
    }

    @Test fun `step 1 a start up thread is queued behind another write when its test ends`() {
        val app = RuntimeEnvironment.getApplication()
        awaitStartupStamp(app)
        val prefs = app.getSharedPreferences(Prefs.FILE, Context.MODE_PRIVATE)
        prefs.edit().remove(NoteDeletion.NEWEST_PREF).commit() // so the scan of the application started below has a value to write
        val probe = QueuedWorkProbe()
        probe.hold()
        probe.writeInFlight(prefs)
        val other = startApplication()
        val scan = other.newestStampThread!!
        probe.awaitQueuedBy(scan) // its commit is on the queue behind the write above, which waits behind the held thread
        assertTrue("it waits there", scan.isAlive)
        // The end of the test gives the queue its turn: when it reaches this thread, the held thread is let go and runs the queued writes.
        StartupThreads.beforeEnding = { if (it === scan) probe.release() }
        reportsBefore = StartupThreads.reports.size
        leftBehind = scan
        held = probe
    }

    @Test fun `step 2 that thread ended before Robolectric reset its test`() {
        // Skipped, not failed, when it runs alone (a filter, an IDE): it looks at what step 1 left behind.
        val scan = leftBehind ?: run { Assume.assumeTrue("step 1 did not run before this test", false); return }
        try {
            assertFalse("the thread of the test before it was ended by its test, not left parked by the reset", scan.isAlive)
            assertEquals("it ended by finishing its write, not by an interrupt", reportsBefore, StartupThreads.reports.size)
        } finally { held?.release(); scan.interrupt() }
    }

    /** What the start up hook promises, as plain assertions about the state of the application of the running test. Called on the first line of a test. */
    private fun assertStartUpWorkEnded(app: BabbleFlowApplication) {
        val alive = BabbleFlowApplication.startupThreads.filter { it.isAlive && !StartupThreads.isEarlier(it) }
        assertTrue("start up threads of this application are still running: ${alive.map { it.name }}", alive.isEmpty())
        for ((name, thread) in listOf("stamp" to app.newestStampThread, "native warm" to app.nativeWarmThread)) {
            assertNotNull("the $name thread exists", thread)
            assertFalse("the $name thread has ended", thread!!.isAlive)
        }
    }

    @Test fun `step 3 the next application holds its start up work open until its test is about to start`() {
        val app = RuntimeEnvironment.getApplication()
        awaitStartupStamp(app)
        UsageSinks.resetForTest() // so the next application creates its sink at start and queues the retention run itself
        val warmRelease = CountDownLatch(1)
        val usageRelease = CountDownLatch(1)
        val gated = AtomicReference<Thread?>(null)
        val written = AtomicBoolean(false)
        // The native warm thread of the next application queues a task on the shared usage log thread, which holds until the hook reaches the drain, then holds itself.
        StartupThreads.armWarmGate { context ->
            gated.set(Thread.currentThread())
            UsageLogSink(UsageLog(UsageDatabase(context, "w-${UUID.randomUUID()}.db")), setLastPruned = { usageRelease.await(WAIT_MILLIS, TimeUnit.MILLISECONDS); written.set(true) }).pruneNow()
            warmRelease.await(WAIT_MILLIS, TimeUnit.MILLISECONDS)
        }
        // Only the start up hook of that test calls this: it is the signal that the hook is about to wait for the thread, or for the usage log.
        StartupThreads.beforeStarting = { if (it === UsageLogSink) usageRelease.countDown() else warmRelease.countDown() }
        gatedWarm = gated; usageTaskDone = written; releases = listOf(warmRelease, usageRelease)
    }

    @Test fun `step 4 no start up thread of the application is alive and the usage log is drained when the test starts`() {
        // Skipped, not failed, when it runs alone: it looks at the application step 3 armed.
        val gated = gatedWarm ?: run { Assume.assumeTrue("step 3 did not run before this test", false); return }
        val app = RuntimeEnvironment.getApplication() as BabbleFlowApplication
        try {
            // The first line of the body. Without the hook before the test, the warm thread is still parked at its gate and the queued usage task is still held:
            // nothing but the hook releases either, because the hook is what reaches them.
            assertStartUpWorkEnded(app)
            assertNotNull("the warm thread of this application ran the gate", gated.get())
            assertTrue("the usage log task queued ahead of the drain has run", usageTaskDone!!.get())
            assertTrue("and so has the retention run the application queued at start", app.appPrefs().getLong("usage_last_pruned", 0L) > 0L)
            assertNull("the hook took the seam", StartupThreads.beforeStarting)
            assertFalse("the gate was taken", StartupThreads.isWarmGateArmed())
        } finally { releases.forEach { it.countDown() }; UsageSinks.resetForTest() }
    }
}

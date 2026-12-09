package dev.sudharsana.babbleflow

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotNull
import android.app.Application
import android.content.Context
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.Description
import org.junit.runner.RunWith
import org.junit.runners.model.Statement
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * [awaitStartupStamp] is what keeps a test from racing the work the application starts on background threads, so it must wait for all of it:
 * every thread [BabbleFlowApplication.onCreate] starts, and the usage log thread's queue. These tests hold one of each open and prove the helper waits.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class StartupWaitTest {
    private val app get() = RuntimeEnvironment.getApplication() as BabbleFlowApplication

    /**
     * Runs the wait on its own thread and returns what it reported, in order, on [events]: `reached` when the wait is about to block on [target] (a thread, or
     * [UsageLogSink] for the drain of the usage log thread), `returned` when the wait is over. Nothing here looks at a thread state or waits for a
     * delay: the wait itself says where it is. A wait that never gets to [target] (it joins only some threads) returns first, and [expectBlockedOn] fails.
     */
    private class Waiter(val thread: Thread, val events: LinkedBlockingQueue<String>)

    private fun startWaiter(on: BabbleFlowApplication, target: Any): Waiter {
        val events = LinkedBlockingQueue<String>()
        val thread = Thread {
            try { awaitStartupStamp(on) { if (it === target) events.add("reached") } } finally { events.add("returned") }
        }.apply { isDaemon = true; start() }
        return Waiter(thread, events)
    }

    /** Waits for the signal that the wait reached the held [target]; then, with the hold still on, the wait must not have returned. */
    private fun expectBlockedOn(waiter: Waiter, what: String) {
        assertEquals("the wait must get to $what and block there, but it returned first", "reached", waiter.events.poll(WAIT_MILLIS, TimeUnit.MILLISECONDS))
        assertNull("the wait returned while $what was still held", waiter.events.peek())
        assertTrue(waiter.thread.isAlive)
    }

    private fun expectReturnedAfterRelease(waiter: Waiter, what: String) {
        assertEquals("the wait must return once $what is released", "returned", waiter.events.poll(WAIT_MILLIS, TimeUnit.MILLISECONDS))
        waiter.thread.join(WAIT_MILLIS)
        assertFalse("the wait returned", waiter.thread.isAlive)
    }

    @Test fun `the wait covers a startup thread that is not the stamp thread`() {
        val a = app
        awaitStartupStamp(a) // the real startup work is finished, so only the thread added below can hold the waiter
        val release = CountDownLatch(1)
        val finished = AtomicBoolean(false)
        val late = Thread { release.await(WAIT_MILLIS, TimeUnit.MILLISECONDS); finished.set(true) }.apply { isDaemon = true }
        BabbleFlowApplication.startupThreads.add(late); late.start()
        try {
            val waiter = startWaiter(a, late)
            expectBlockedOn(waiter, "the extra startup thread")
            assertFalse(finished.get())
            release.countDown()
            expectReturnedAfterRelease(waiter, "the extra startup thread")
            assertTrue("the extra thread had finished when the wait returned", finished.get())
        } finally { release.countDown() }
    }

    @Test fun `the wait covers work queued on the usage log thread`() {
        val a = app
        awaitStartupStamp(a)
        val release = CountDownLatch(1)
        val written = AtomicBoolean(false)
        val sink = UsageLogSink(UsageLog(UsageDatabase(a, "w-${UUID.randomUUID()}.db")), setLastPruned = { release.await(WAIT_MILLIS, TimeUnit.MILLISECONDS); written.set(true) })
        sink.pruneNow() // on the shared usage-log thread: the retention run, then the mark write, which holds there until released
        try {
            val waiter = startWaiter(a, UsageLogSink)
            expectBlockedOn(waiter, "the usage log thread")
            assertFalse(written.get())
            release.countDown()
            expectReturnedAfterRelease(waiter, "the usage log thread")
            assertTrue("the queued write had finished when the wait returned", written.get())
        } finally { release.countDown() }
    }

    /** An application built and started by hand, the way a test's own application would be, whose native warm check [hold]s until released. */
    private fun startAnother(hold: CountDownLatch): BabbleFlowApplication {
        val base = RuntimeEnvironment.getApplication()
        val other = object : BabbleFlowApplication() {
            override fun processNameOf() = base.packageName
            override fun phoneModelInstalled(): Boolean { hold.await(WAIT_MILLIS, TimeUnit.MILLISECONDS); return false }
        }
        Application::class.java.getDeclaredMethod("attach", Context::class.java).apply { isAccessible = true }.invoke(other, base)
        other.onCreate()
        return other
    }

    @Test fun `the wait covers a thread an earlier application started`() {
        awaitStartupStamp(app)
        val release = CountDownLatch(1)
        val earlier = startAnother(release) // its warm thread stays open, as an earlier test's late thread would
        val held = earlier.nativeWarmThread!!
        try {
            val waiter = startWaiter(app, held) // the wait of the application this test runs on, not of the earlier one
            expectBlockedOn(waiter, "the earlier application's thread")
            assertTrue(held.isAlive)
            release.countDown()
            expectReturnedAfterRelease(waiter, "the earlier application's thread")
            assertFalse("the earlier thread had ended when the wait returned", held.isAlive)
        } finally { release.countDown() }
    }

    @Test fun `the list forgets threads that ended`() {
        awaitStartupStamp(app)
        val ended = startAnother(CountDownLatch(0)).also { awaitStartupStamp(app) }.nativeWarmThread
        startAnother(CountDownLatch(0)) // starting a thread drops the ones that have ended
        assertFalse("an ended thread is not kept for the rest of the run", ended in BabbleFlowApplication.startupThreads)
        awaitStartupStamp(app)
    }

    @Test fun `the application keeps every thread it starts at launch`() {
        val a = app
        // A thread that has already ended is dropped when a later one starts, so "kept" means: in the list, or already finished.
        for ((name, thread) in listOf("stamp" to a.newestStampThread, "native warm" to a.nativeWarmThread)) {
            assertNotNull("the $name thread exists", thread)
            assertTrue("the $name thread is kept until it ends", thread in BabbleFlowApplication.startupThreads || thread!!.state == Thread.State.TERMINATED)
        }
        val source = File("src/main/kotlin/dev/sudharsana/babbleflow/BabbleFlowApplication.kt").readLines()
            .filterNot { it.contains("fun startDaemon") }.joinToString("\n") { it.substringBefore("//") }
        val created = Regex("""\bThread\s*[({]""").findAll(source).count()
        val kept = Regex("""startDaemon\(\s*Thread\s*[({]""").findAll(source).count()
        assertTrue("onCreate starts its threads: $created", created >= 5)
        assertEquals("every thread onCreate creates goes through startDaemon, so a test can wait for it", created, kept)
    }

    @Test fun `the clean usage sink rule gives each test a log of its own`() {
        val a = app
        val left = UsageSinks.log(a) // what an earlier test in this JVM left behind
        var inside: UsageLog? = null
        CleanUsageSinkRule().apply(object : Statement() { override fun evaluate() { inside = UsageSinks.log(a) } }, Description.EMPTY).evaluate()
        assertNotSame("the log of an earlier test is forgotten before the test", left, inside)
        assertNotSame("this test's log is forgotten after it", inside, UsageSinks.log(a))
        UsageSinks.resetForTest()
    }
}

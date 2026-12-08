package dev.sudharsana.babbleflow

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNotNull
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

    /** Runs the wait on its own thread and returns it once it is parked (or has already returned), so the test can see whether it blocks. */
    private fun startWaiter(on: BabbleFlowApplication): Thread {
        val waiter = Thread { awaitStartupStamp(on) }.apply { isDaemon = true; start() }
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(WAIT_MILLIS)
        while (waiter.state != Thread.State.TIMED_WAITING && waiter.state != Thread.State.TERMINATED && System.nanoTime() < deadline) Thread.yield()
        return waiter
    }

    @Test fun `the wait covers a startup thread that is not the stamp thread`() {
        val a = app
        awaitStartupStamp(a) // the real startup work is finished, so only the thread added below can hold the waiter
        val release = CountDownLatch(1)
        val finished = AtomicBoolean(false)
        val late = Thread { release.await(WAIT_MILLIS, TimeUnit.MILLISECONDS); finished.set(true) }.apply { isDaemon = true }
        a.startupThreads.add(late); late.start()
        try {
            val waiter = startWaiter(a)
            assertEquals("the wait must still be waiting for the extra startup thread", Thread.State.TIMED_WAITING, waiter.state)
            assertFalse(finished.get())
            release.countDown()
            waiter.join(WAIT_MILLIS)
            assertFalse("the wait returned", waiter.isAlive)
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
            val waiter = startWaiter(a)
            assertEquals("the wait must still be waiting for the usage log thread", Thread.State.TIMED_WAITING, waiter.state)
            assertFalse(written.get())
            release.countDown()
            waiter.join(WAIT_MILLIS)
            assertFalse("the wait returned", waiter.isAlive)
            assertTrue("the queued write had finished when the wait returned", written.get())
        } finally { release.countDown() }
    }

    @Test fun `the application keeps every thread it starts at launch`() {
        val a = app
        assertTrue("the stamp thread is kept", a.newestStampThread in a.startupThreads)
        assertTrue("the native warm thread is kept", a.nativeWarmThread in a.startupThreads)
        assertNotNull(a.newestStampThread)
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

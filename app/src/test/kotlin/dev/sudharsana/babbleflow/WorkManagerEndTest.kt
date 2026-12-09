package dev.sudharsana.babbleflow

import android.content.Context
import android.os.Looper
import androidx.work.CoroutineWorker
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkerParameters
import androidx.work.impl.WorkManagerImpl
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * A test's WorkManager work can run after the test ended, when Robolectric has dropped its application: a constraint tracker that starts then throws on a
 * coroutine nobody handles, and `runTest` throws it in the NEXT test of the JVM ([WorkManagerEnd] has the whole story). The hook ends the work before the
 * reset.
 *
 * Nothing here sleeps or polls a thread state. The work executor is held with a latch the test owns, so what is queued behind it stays queued until the
 * test lets it go; "after the test ended" is made by taking away the activity thread Robolectric takes away, for the time the held work runs.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WorkManagerEndTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private lateinit var manager: WorkManagerImpl
    /** What the hook knew about the SHARED WorkManager before this test: these tests clear it for their own WorkManager and put it back. */
    private var givenUpBefore = false

    /**
     * These tests run on a WorkManager of their own, set as the delegate for the length of a test: the one the other tests share is built by whichever test of
     * the JVM first needs it, with that test's configuration (the play backup tests give it a worker executor that runs inline), and a scheduler of it keeps
     * the answer to "am I in the app's own process" from that first call. What is tested here must not depend on which test came first.
     */
    @Before fun setup() {
        // `kotlinx-coroutines-test` keeps an exception thrown off the test thread only once some `runTest` has registered with it; before that the exception
        // goes to the thread's handler and is lost. Register now, so "the next runTest" sees a late exception whichever test of the class runs first.
        runTest {}
        givenUpBefore = WorkManagerEnd.isGivenUp()
        WorkManagerEnd.setGivenUp(false)
        // In the play flavor the scheduler's check "is this the app's default process" answered no here (seen, cause not looked into), and a scheduler that says
        // no ignores every job, so no tracker ever starts. Naming the default process makes the check agree in both flavors. (So the shared WorkManager's
        // trackers start in the oss flavor, which is where the failure was seen, and the play flavor is not exposed to it.)
        val config = androidx.work.Configuration.Builder().setDefaultProcessName(android.app.Application.getProcessName()).build()
        manager = WorkManagerImpl(app, config) // the factory function, which is `createWorkManager` to Java
        WorkManagerImpl.setDelegate(manager)
        BlockingWorker.reset()
        // The greedy scheduler asks once whether it runs in the app's own process and keeps the answer, and it answers no when nothing is installed: the first
        // enqueue of a WorkManager must happen with the application there, as it does in a real test. This one does it, then the hook leaves an empty, idle
        // WorkManager.
        MeetingPassWorker.enqueue(app, "prime")
        idle()
        WorkManagerEnd.endWorkOfThisTest()
    }

    @After fun tearDown() {
        WorkManagerEnd.beforeDraining = null; ActivityThreadsEnd.beforeJoining = null; ActivityThreadsEnd.names = listOf(ActivityThreadsEnd.SWEEP)
        // A test that made the hook give up left work queued on this WorkManager (its hold is released by now). Settle it before the application goes, as the
        // hook does for every other test: a tracker that starts after the reset would throw on a coroutine nobody handles, and the next runTest would hear of it.
        WorkManagerEnd.setGivenUp(false)
        try { WorkManagerEnd.endWorkOfThisTest() } finally { WorkManagerEnd.setGivenUp(givenUpBefore); WorkManagerImpl.setDelegate(null); manager.closeDatabase() }
    }

    /** The serial work executor is busy until [release]: everything the work does from now on queues behind it. */
    private inner class Hold {
        private val inside = CountDownLatch(1)
        private val freed = CountDownLatch(1)
        init {
            manager.workTaskExecutor.serialTaskExecutor.execute { inside.countDown(); freed.await(WAIT_MILLIS, TimeUnit.MILLISECONDS) }
            assertTrue("the work executor took the holding task", inside.await(WAIT_MILLIS, TimeUnit.MILLISECONDS))
        }
        fun release() = freed.countDown()
    }

    /** Runs [block] as the work executor would run a late task: no application, the way Robolectric leaves the process between two tests. */
    private fun <T> withoutApplication(block: () -> T): T {
        val thread = RuntimeEnvironment.getActivityThread()
        RuntimeEnvironment.setActivityThread(null)
        try { return block() } finally { RuntimeEnvironment.setActivityThread(thread) }
    }

    private fun idle() = assertTrue("the work executor ran everything queued", WorkManagerEnd.settle(manager, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(WAIT_MILLIS)))

    /** How many jobs the greedy scheduler still tracks the constraints of: each is a coroutine with a receiver or callback registered on the application's context. */
    private fun trackedJobs(): Int = manager.schedulers.sumOf { WorkManagerEnd.trackedJobs(it).size }

    @Test fun `a tracker that starts after the application is gone makes the next runTest fail`() {
        val hold = Hold()
        MeetingPassWorker.enqueue(app, "m1") // its charging tracker has not started: the enqueue is queued behind the hold
        withoutApplication { hold.release(); idle() }
        try {
            runTest {}
            fail("the tracker's failure after teardown was not reported by the next runTest")
        } catch (e: IllegalStateException) {
            assertEquals("kotlinx.coroutines.test.UncaughtExceptionsBeforeTest", e.javaClass.name)
            assertTrue(e.suppressed.joinToString { it.toString() }, e.suppressed.any { it is NullPointerException })
        }
    }

    @Test fun `the hook runs the queued tracker start while the application exists, so the next runTest passes`() {
        val hold = Hold()
        MeetingPassWorker.enqueue(app, "m1")
        var drained = false
        WorkManagerEnd.beforeDraining = { drained = true; hold.release() }
        WorkManagerEnd.endWorkOfThisTest()
        assertTrue("the hook ran", drained)
        withoutApplication { idle() } // anything the hook left queued or tracked would run now
        runTest {}
        assertEquals("no job is tracked any more: its tracker would keep a receiver on this application", 0, trackedJobs())
        assertTrue("the job was cancelled and pruned", manager.getWorkInfosForUniqueWork(MeetingPassWorker.uniqueName("m1")).get().isEmpty())
    }

    @Test fun `the hook stops a worker that is running and leaves no work behind`() {
        manager.enqueue(OneTimeWorkRequestBuilder<BlockingWorker>().build())
        // WorkManager starts a worker on the main looper, which Robolectric pauses: it starts when the test idles the looper, as a Compose wait does.
        awaitTrue("the worker started") { shadowOf(Looper.getMainLooper()).idle(); BlockingWorker.started.count == 0L }
        assertTrue(manager.processor.hasWork())
        WorkManagerEnd.endWorkOfThisTest()
        assertFalse("no worker is left", manager.processor.hasWork())
        // The hook waits for the processor, which lets a coroutine worker go as soon as it is cancelled; the worker's own finally block runs on another thread.
        assertTrue("the worker's coroutine was cancelled", BlockingWorker.ended.await(WAIT_MILLIS, TimeUnit.MILLISECONDS))
        assertFalse(manager.workTaskExecutor.serialTaskExecutor.hasPendingTasks())
        assertEquals(0, trackedJobs())
        assertTrue(manager.getWorkInfos(androidx.work.WorkQuery.fromStates(androidx.work.WorkInfo.State.values().toList())).get().isEmpty())
    }

    @Test fun `a wait that runs out fails the test with what was left, once, and the next hook does not wait again`() {
        val hold = Hold()
        try {
            MeetingPassWorker.enqueue(app, "m1")
            val failure = try { WorkManagerEnd.endWorkOfThisTest(waitMillis = 100); null } catch (e: AssertionError) { e }
            assertNotNull("the hook failed", failure)
            assertTrue(failure!!.message, failure.message!!.contains("the work executor did not run what was queued"))
            assertTrue(WorkManagerEnd.isGivenUp())
            WorkManagerEnd.endWorkOfThisTest(waitMillis = 100) // returns at once: it already gave up on this one
        } finally { hold.release() }
    }

    @Test fun `the end of a test waits for the activity's meeting sweep thread`() {
        val go = CountDownLatch(1)
        var finished = false
        val sweep = Thread({ go.await(WAIT_MILLIS, TimeUnit.MILLISECONDS); finished = true }, "activity-thread-probe").apply { start() }
        ActivityThreadsEnd.names = listOf("activity-thread-probe")
        ActivityThreadsEnd.beforeJoining = { go.countDown() } // the hook has reached the thread: let it finish
        try { ActivityThreadsEnd.endThreadsOfThisTest() } finally { ActivityThreadsEnd.names = listOf(ActivityThreadsEnd.SWEEP); go.countDown(); sweep.join(WAIT_MILLIS) }
        assertTrue("the hook returned only after the thread finished", finished)
        assertFalse(sweep.isAlive)
    }

    @Test fun `an activity thread that outlives the wait is interrupted, reported, and fails its test`() {
        val go = CountDownLatch(1)
        val sweep = Thread({ try { go.await(WAIT_MILLIS, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) {} }, "activity-thread-probe").apply { start() }
        ActivityThreadsEnd.names = listOf("activity-thread-probe")
        val failure = try { ActivityThreadsEnd.endThreadsOfThisTest(waitMillis = 100); null } catch (e: AssertionError) { e }
        ActivityThreadsEnd.names = listOf(ActivityThreadsEnd.SWEEP); go.countDown(); sweep.join(WAIT_MILLIS)
        assertNotNull("the hook failed the test", failure)
        assertTrue(failure!!.message, failure.message!!.contains("ended only after an interrupt"))
        assertFalse(sweep.isAlive)
    }

    @Test fun `an activity thread that ignores the interrupt fails its test once, and the next hook leaves it alone`() {
        val stop = CountDownLatch(1)
        val sweep = Thread({
            // swallows every interrupt and goes on until the test lets it go
            while (true) { try { if (stop.await(WAIT_MILLIS, TimeUnit.MILLISECONDS)) break } catch (_: InterruptedException) {} }
        }, "activity-thread-probe").apply { start() }
        ActivityThreadsEnd.names = listOf("activity-thread-probe")
        try {
            val failure = try { ActivityThreadsEnd.endThreadsOfThisTest(waitMillis = 100, interruptMillis = 100); null } catch (e: AssertionError) { e }
            assertNotNull("the hook failed the test", failure)
            assertTrue(failure!!.message, failure.message!!.contains("ignored the interrupt"))
            assertTrue("the thread is still running", sweep.isAlive)
            ActivityThreadsEnd.endThreadsOfThisTest(waitMillis = 100, interruptMillis = 100) // returns: the thread was given up on, so a later test is not failed for it
        } finally { ActivityThreadsEnd.names = listOf(ActivityThreadsEnd.SWEEP); stop.countDown(); sweep.join(WAIT_MILLIS) }
        assertFalse(sweep.isAlive)
    }

    /** Runs until it is cancelled. */
    class BlockingWorker(c: Context, params: WorkerParameters) : CoroutineWorker(c, params) {
        override suspend fun doWork(): Result {
            started.countDown()
            try { awaitCancellation() } finally { ended.countDown() }
        }
        companion object {
            @Volatile var started = CountDownLatch(1)
            @Volatile var ended = CountDownLatch(1)
            fun reset() { started = CountDownLatch(1); ended = CountDownLatch(1) }
        }
    }
}

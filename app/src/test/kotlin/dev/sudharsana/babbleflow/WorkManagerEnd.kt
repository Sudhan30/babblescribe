package dev.sudharsana.babbleflow

import android.os.Looper
import androidx.work.impl.ExecutionListener
import androidx.work.impl.WorkManagerImpl
import androidx.work.impl.model.WorkGenerationalId
import org.robolectric.Shadows.shadowOf
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * What a test leaves running in the real WorkManager, and the hook that ends it before Robolectric tears the test down ([TestBabbleFlowApplication.afterTest]).
 *
 * The project's tests use the real WorkManager with its real executors (the `work-testing` artifact is not a dependency). Two facts make a test's work
 * outlive the test:
 *
 * * `WorkManagerImpl` is a process wide singleton. Whichever test first calls `WorkManager.initialize` builds it with that test's application, and every
 *   later test of the sandbox uses the same instance, its database and its executors. Nothing resets it between tests.
 * * `enqueue*` returns at once. The row is written, the schedulers are told and a constraint tracker is started later, on the work executor (a serial
 *   executor over `Dispatchers.Default`), and a tracker's first step asks the application's context to register a receiver. When the executor is behind (a
 *   starved machine), that step runs after the test has ended and Robolectric has dropped its application: `ShadowContextImpl` finds no activity thread and
 *   throws a NullPointerException on a coroutine with no handler. `kotlinx-coroutines-test` keeps such an exception and throws it from the NEXT `runTest`
 *   of the JVM, so an unrelated test fails, and which one changes with the order of the classes.
 *
 * A job a test leaves behind keeps going for the same reason: a network job (`VoiceSyncWorker`) is eligible at once under Robolectric and starts a real
 * worker against the singletons of a test that is over.
 *
 * The hook, with the application of the test still installed:
 * 1. waits until the work executor has run everything queued so far (a marker through the same serial executor, repeated until nothing is queued behind
 *    it), so every enqueue, schedule and tracker start the test caused has happened while its application exists;
 * 2. cancels all work and prunes it, so the next test sees an empty WorkManager, as it would a fresh one; asks the running workers to stop; and tells the
 *    scheduler that each cancelled job "executed", which is what makes it stop tracking the job's constraints (see [end]);
 * 3. waits again, and then until the processor has no worker left, so nothing is queued or tracked when the hook returns, and the processor holds no worker.
 *
 * That is enough because WorkManager's own threads are reached only through the serial work executor (enqueue, schedule, tracker start and stop, cancel) and
 * the processor's workers (which step 3 waits for). A bounded wait that runs out fails the test loudly with what was still there, and the stuck state is
 * remembered so the tests after it do not each spend the budget again.
 *
 * Under Robolectric a worker starts, and leaves the processor, only when the test thread idles the main looper (WorkManager does both there). So step 3
 * idles it, but only while the processor still has a worker, which needs a test that already idled the looper to start one.
 *
 * What it does not cover, said plainly: the hook waits for the PROCESSOR to let a worker go, not for the worker's own code to return. On a cancel the
 * processor lets a `CoroutineWorker` go at once (WorkManager does not wait for its body), so a worker that is in blocking IO (`VoiceSyncWorker` inside
 * `VoiceDeletionQueue.drain`, for one) can keep running after the hook returned; the failure names a worker only while the processor still holds it. Nor
 * does it end what the main looper idle starts: the idle (step 3) runs every message the test left on the looper, not only the worker's, so it can start
 * threads and usage log writes of its own. That is why [TestBabbleFlowApplication.afterTest] runs this end FIRST and joins and drains afterwards. When the
 * processor holds no worker the looper is not idled, and Robolectric drops the messages when it resets the looper.
 */
internal object WorkManagerEnd {
    /** Test seam for [WorkManagerEndTest]: called once, right before the hook first waits for the work executor. Taken once. */
    @Volatile internal var beforeDraining: (() -> Unit)? = null

    /** Set when a wait ran out: later hooks of this JVM skip the work, which they could not end either. */
    @Volatile private var givenUp = false

    fun isGivenUp() = givenUp

    /** For tests of the hook: sets or clears "a wait ran out". A test that runs the hook on a WorkManager of its own clears it and puts back what it found. */
    internal fun setGivenUp(value: Boolean) { givenUp = value }

    /** Ends the real WorkManager's work, as described above. Throws an [AssertionError] naming what was still there when [waitMillis] ran out. */
    fun endWorkOfThisTest(waitMillis: Long = WAIT_MILLIS) {
        val seam = beforeDraining.also { beforeDraining = null }
        val manager = if (WorkManagerImpl.isInitialized()) WorkManagerImpl.getInstance() else null
        if (manager == null || givenUp) return
        // `get` and `await` throw at once when the calling thread's interrupt flag is set, and a test can leave it set. Take it off for the waits and put it back.
        val wasInterrupted = Thread.interrupted()
        try {
            seam?.invoke()
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(waitMillis)
            val problem = end(manager, deadline)
            if (problem != null) {
                givenUp = true
                throw AssertionError("WorkManager work of this test was still there $waitMillis ms after its test ended, and could run while a later test seeds or compares state: $problem")
            }
        } finally {
            if (wasInterrupted) Thread.currentThread().interrupt()
        }
    }

    /** Null when everything ended; otherwise what was left. */
    private fun end(manager: WorkManagerImpl, deadline: Long): String? {
        if (!settle(manager, deadline)) return "the work executor did not run what was queued: ${describe(manager)}"
        try {
            manager.cancelAllWork().result.get(left(deadline), TimeUnit.NANOSECONDS)
            manager.pruneWork().result.get(left(deadline), TimeUnit.NANOSECONDS)
            if (!settle(manager, deadline)) return "the work executor did not finish the cancel: ${describe(manager)}"
            // A cancelled job that never started is not taken out of the greedy scheduler by the cancel (nor is one that `REPLACE` cancelled): the processor
            // tells its listeners that the job "executed", on the main looper, and only then does the scheduler cancel the coroutine that tracks the job's
            // constraints (which unregisters the tracker's receiver). Robolectric pauses that looper, so the tracker would stay for the rest of the JVM. Say
            // it here, on this thread, with the application still installed. The scheduler's own list of tracked jobs is the one to ask: the database is
            // not (a row can be gone while its job is still tracked, because the test's data directory was deleted under the open database).
            for (scheduler in manager.schedulers.filterIsInstance<ExecutionListener>()) for (id in trackedJobs(scheduler)) scheduler.onExecuted(id, false)
        } catch (e: TimeoutException) {
            return "cancelling all work did not finish: ${describe(manager)}"
        } catch (e: ExecutionException) {
            // The shared WorkManager's database lives in the data directory of the first test that built it, which is deleted later: an operation on it can fail.
            // Say so through the same loud, give up once path, and do not let a raw error out of every later hook of the JVM.
            return "cancelling all work failed: ${e.cause}: ${describe(manager)}"
        }
        if (!settle(manager, deadline)) return "the work executor did not stop the trackers: ${describe(manager)}"
        // A worker that was running was asked to stop. WorkManager starts a worker, and takes it out of the processor when it ends, through the main looper,
        // which Robolectric pauses: the test thread runs those messages here, as a Compose wait does. Each round also goes through the work executor, so this
        // is a loop of signals, not a sleep, and a worker that ignores the cancel runs it out of budget.
        while (manager.processor.hasWork()) {
            shadowOf(Looper.getMainLooper()).idle()
            if (!settle(manager, deadline) || System.nanoTime() - deadline >= 0) return "a worker did not stop when its work was cancelled: ${describe(manager)}"
        }
        return null
    }

    /**
     * The jobs whose constraints the greedy [scheduler] tracks, read from its private map (WorkManager 2.12.0). A scheduler of another kind has none. A
     * rename in a later WorkManager fails every test, with this in the message, and does not silently leave trackers behind.
     */
    @Suppress("UNCHECKED_CAST")
    internal fun trackedJobs(scheduler: Any): List<WorkGenerationalId> {
        if (scheduler.javaClass.simpleName != "GreedyScheduler") return emptyList()
        try {
            val map = scheduler.javaClass.getDeclaredField("mConstrainedWorkSpecs").apply { isAccessible = true }.get(scheduler) as Map<WorkGenerationalId, *>
            val lock = scheduler.javaClass.getDeclaredField("mLock").apply { isAccessible = true }.get(scheduler)!!
            return synchronized(lock) { map.keys.toList() }
        } catch (e: ReflectiveOperationException) {
            throw AssertionError("WorkManager changed: GreedyScheduler no longer has mConstrainedWorkSpecs and mLock, which WorkManagerEnd reads to end the tracking of cancelled jobs", e)
        }
    }

    private fun left(deadline: Long) = maxOf(1L, deadline - System.nanoTime())

    private fun describe(manager: WorkManagerImpl) =
        "pendingTasks=${manager.workTaskExecutor.serialTaskExecutor.hasPendingTasks()} processorHasWork=${manager.processor.hasWork()}"

    /**
     * Returns true once the serial work executor ran a marker with nothing queued behind it. A marker runs after everything queued before it, but a task it
     * runs can queue another (an enqueue starts the schedulers, a scheduler starts a tracker coroutine), which lands behind the marker, so it repeats until a
     * marker finds the queue empty. False when [deadline] passes first.
     */
    internal fun settle(manager: WorkManagerImpl, deadline: Long): Boolean {
        val serial = manager.workTaskExecutor.serialTaskExecutor
        while (true) {
            val idle = AtomicBoolean(false)
            val ran = CountDownLatch(1)
            serial.execute { idle.set(!serial.hasPendingTasks()); ran.countDown() }
            if (!ran.await(left(deadline), TimeUnit.NANOSECONDS)) return false
            if (idle.get()) return true
            if (System.nanoTime() - deadline >= 0) return false
        }
    }
}

/**
 * Threads the app starts with no owner a test could join: `BabbleFlowActivity.onCreate` starts "babblescribe-meeting-sweep" (a plain, unnamed-owner
 * `Thread`) for every activity a test creates. It reads and may write the meeting and recording stores, which are process wide, so one that outlives its
 * test can write where a later test reads. The end of a test joins it, and a thread that is still there after [waitMillis] is interrupted, reported with
 * its stack, and fails the test that owns it. A thread that ignores the interrupt is left out of every later hook ([StartupThreads.isGivenUp]), so it
 * fails one test and not the rest of the JVM.
 */
internal object ActivityThreadsEnd {
    internal const val SWEEP = "babblescribe-meeting-sweep"
    /** Test seam for [WorkManagerEndTest]: the names the hook looks for. */
    @Volatile internal var names: List<String> = listOf(SWEEP)
    /** Test seam for [WorkManagerEndTest]: called with each thread right before the hook waits for it. Taken once. */
    @Volatile internal var beforeJoining: ((Thread) -> Unit)? = null

    fun endThreadsOfThisTest(waitMillis: Long = WAIT_MILLIS, interruptMillis: Long = StartupThreads.INTERRUPT_MILLIS) {
        val wasInterrupted = Thread.interrupted()
        try {
            val stuck = mutableListOf<String>()
            val seam = beforeJoining.also { beforeJoining = null }
            // A thread that ignored an interrupt was reported by the test that owned it: later tests leave it out, or each would wait for it and fail.
            for (thread in Thread.getAllStackTraces().keys.filter { it.name in names && it !== Thread.currentThread() && !StartupThreads.isGivenUp(it) }) {
                seam?.invoke(thread)
                thread.join(waitMillis)
                if (!thread.isAlive) continue
                val before = "${thread.name}\n" + thread.stackTrace.joinToString("\n") { "    at $it" }
                StartupThreads.interruptAndJoin(thread, "an activity thread was still running after its test ended", interruptMillis)
                stuck += "${if (thread.isAlive) "ignored the interrupt" else "ended only after an interrupt"}, $waitMillis ms after its test ended: $before"
            }
            if (stuck.isNotEmpty()) throw AssertionError("a thread the activity of this test started was still running after the test, and could write while a later test compares stored state:\n${stuck.joinToString("\n")}")
        } finally {
            if (wasInterrupted) Thread.currentThread().interrupt()
        }
    }
}

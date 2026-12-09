package dev.sudharsana.babbleflow

import android.content.Context
import org.robolectric.TestLifecycleApplication
import java.lang.reflect.Method
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The application Robolectric builds for every test of this project. Robolectric looks for a class named `Test` plus the manifest's application name
 * in the application's package and prefers it, so no test names it and no test needs to know it exists.
 *
 * It exists for two hooks, and both make every start up thread of this test's application end and drain the usage log, with the same bounds and the
 * same loud failure:
 *
 * * [beforeTest] runs before the test instance exists, so before its rules, its `@Before` methods and its body. Robolectric builds the application
 *   lazily and `RobolectricTestRunner.beforeTest` ends by calling `TestLifecycle.beforeTest`, which asks for the application (so [BabbleFlowApplication.onCreate]
 *   has run and has started its threads) and then calls this hook. A test body therefore never runs beside the start up work of its own application: what
 *   the start up threads write is written before the test seeds anything.
 * * [afterTest] runs after the test body and before Robolectric resets its state (the loopers and `QueuedWork`). [BabbleFlowApplication.onCreate] starts
 *   threads that write preferences with `commit()`. When another write to the same file is in flight, `commit()` does not write on its own thread: it queues
 *   the write on `android.app.QueuedWork` and waits for the write to be counted down. Robolectric's reset drops what is queued there, so a thread still
 *   waiting at that moment waits for ever, and the next [awaitStartupWork] in the same JVM failed after 20 seconds, for every test that called it. A test
 *   that starts more threads in its body (an application it builds by hand) is covered here.
 *
 * [afterTest] also ends what the test left in the real WorkManager and the activity's meeting sweep thread ([WorkManagerEnd], [ActivityThreadsEnd]): a
 * constraint tracker that starts after Robolectric dropped the application throws on a coroutine nobody handles, and the next `runTest` of the JVM reports it.
 *
 * The three ends of [afterTest] run in this order, and the order is the point:
 * 1. [WorkManagerEnd] first. Its last step idles the main looper while the processor still holds a worker, and that runs EVERY main looper message the test
 *    left, the app's own included. Such a message can start a thread, queue a usage log write, or call `commit()` (which goes through `QueuedWork`): it is
 *    the one end that creates work for the other two. Run after them, what it starts is never joined or drained before Robolectric resets `QueuedWork`,
 *    which is the hang the start up thread hook exists to prevent, and the failure lands on a later test.
 * 2. [ActivityThreadsEnd] second. A main looper message can create an activity, which starts the meeting sweep thread, so it is looked for after step 1; and
 *    that thread writes stores and can queue usage log tasks, so it is joined before the drain of step 3.
 * 3. [StartupThreads.endThreadsOfThisTest] last. It joins the start up threads and then drains the usage log, and the usage log thread is where every other
 *    end (and every main looper message) can queue a write, so the drain has to be the last thing that runs. What stays outside: a thread joined in step 2 or 3
 *    that itself enqueued WorkManager work after step 1. None of the app's start up or sweep threads enqueues (they cancel at most), and a test that builds
 *    such a thread by hand has to end its work itself.
 *
 * A failure of one end never skips the next.
 *
 * An interrupt does not always end a thread, and a thread that did not end can still reach a later test. `commit()` returns false on an interrupt, and a
 * thread with several steps then goes on to its remaining steps; through the process wide singletons (the usage sink, the share jobs, the native engine
 * state) it can write where a later test reads. And when a usage log worker is marked stuck (see [StartupThreads.usageLogStuck]), every usage log task
 * queued behind its stuck one, the running test's own included, can still write until the worker frees. The hooks bound the damage and name the test that
 * owns the thread; they do not make a thread that ignores an interrupt harmless.
 */
class TestBabbleFlowApplication : BabbleFlowApplication(), TestLifecycleApplication {
    init { StartupThreads.applicationBuilt() }

    /** Test seam for [StartupThreadEndTest]: the native warm check of the next application built waits in the gate [StartupThreads.armWarmGate] set, if any, first. */
    override fun phoneModelInstalled(): Boolean { StartupThreads.takeWarmGate()?.invoke(this); return super.phoneModelInstalled() }

    override fun beforeTest(method: Method) { StartupThreads.awaitThreadsBeforeTest() }
    override fun prepareTest(test: Any) {}
    override fun afterTest(method: Method) {
        // Each end runs whatever an earlier one found, and a later failure is attached to the first, so a test that leaves several behind hears about all of them.
        var first: Throwable? = null
        // The order is explained in the class comment: WorkManager (it idles the main looper, which can start anything), then activity threads, then start up threads and the usage log drain.
        val ends = listOf<() -> Unit>({ WorkManagerEnd.endWorkOfThisTest() }, { ActivityThreadsEnd.endThreadsOfThisTest() }, { StartupThreads.endThreadsOfThisTest() })
        for (end in ends) {
            try { end() } catch (e: Throwable) { first?.addSuppressed(e) ?: run { first = e } }
        }
        first?.let { throw it }
    }
}

/**
 * Test side bookkeeping for [BabbleFlowApplication.startupThreads], which is process wide and has no owner per thread. A thread is "earlier" when it
 * was already listed when the application of the running test was built: it belongs to a test that is over.
 */
internal object StartupThreads {
    /** How long a thread gets to end after an interrupt, once its budget ran out. A thread parked in a dropped `commit()` ends at once. */
    internal const val INTERRUPT_MILLIS = 5_000L

    @Volatile private var earlier: Set<Thread> = emptySet()
    private val givenUp: MutableSet<Thread> = Collections.newSetFromMap(ConcurrentHashMap())
    /**
     * Set when the usage log worker ignored an interrupt: counts down when a marker queued behind the stuck task has run, that is when the worker is free
     * again. Until then the drains are skipped, as [givenUp] does for start up threads. A signal and not a thread state: the worker is a pool thread that
     * never ends, so "alive" says nothing.
     */
    @Volatile private var usageLogFreed: CountDownLatch? = null

    /** One line per thread that had to be interrupted or given up, with its stack. [StartupThreadEndTest] reads it to tell a join from an interrupt. */
    internal val reports: MutableList<String> = CopyOnWriteArrayList()

    /** Test seam for [StartupThreadEndTest]: called with each thread right before the end of a test waits for it. */
    @Volatile internal var beforeEnding: ((Thread) -> Unit)? = null

    /**
     * Test seam for [StartupThreadEndTest]: called by the next start up hook with each thread right before it waits for it, and with [UsageLogSink] right
     * before it drains the usage log, then dropped. A test that holds start up work open uses it as the signal that the hook has reached that work.
     */
    @Volatile internal var beforeStarting: ((Any) -> Unit)? = null

    @Volatile private var warmGate: ((Context) -> Unit)? = null
    /** Test seam: the native warm thread of the next [TestBabbleFlowApplication] runs [gate] before its check. Taken once. */
    internal fun armWarmGate(gate: (Context) -> Unit) { warmGate = gate }
    internal fun takeWarmGate(): ((Context) -> Unit)? = warmGate.also { warmGate = null }
    internal fun isWarmGateArmed() = warmGate != null

    fun applicationBuilt() { earlier = BabbleFlowApplication.startupThreads.toSet() }

    /** For tests of the helper: lists [thread] as one an earlier test left behind. */
    fun markEarlier(thread: Thread) { earlier = earlier + thread }

    fun isEarlier(thread: Thread) = thread in earlier
    fun isGivenUp(thread: Thread) = thread in givenUp

    /** True while a usage log worker that ignored an interrupt has not finished its task: a drain would wait for it for ever, and it was reported when it was given up. */
    fun usageLogStuck() = usageLogFreed?.let { it.count > 0 } ?: false

    /** Blocks until the worker that was given up is free again; true at once when none was. For tests of the helper. */
    internal fun awaitUsageLogFreed(millis: Long) = usageLogFreed?.await(millis, TimeUnit.MILLISECONDS) ?: true

    private fun report(thread: Thread, why: String) {
        reports.add("$why: ${thread.name}\n${thread.stackTrace.joinToString("\n") { "    at $it" }}".also { System.err.println(it) })
    }

    /**
     * Interrupts [thread] and joins it. `SharedPreferences.Editor.commit()` returns false on an interrupt, so a thread parked in a dropped commit ends.
     * Says what it was doing first. A thread that ignores the interrupt is reported and left out of every later wait ([isGivenUp]).
     */
    fun interruptAndJoin(thread: Thread, why: String, waitMillis: Long = INTERRUPT_MILLIS) {
        report(thread, why)
        thread.interrupt()
        thread.join(minOf(waitMillis, INTERRUPT_MILLIS))
        if (thread.isAlive) {
            givenUp.add(thread)
            System.err.println("the thread ${thread.name} ignored the interrupt and is left out of the start up waits")
        }
    }

    private fun describe(thread: Thread) = "${thread.name}\n${thread.stackTrace.joinToString("\n") { "    at $it" }}"

    /** The usage log pool's workers that are running a task. Another Robolectric sandbox of this JVM has a pool of its own, named the same: an idle worker (waiting for a task) is left alone. */
    private fun busyUsageLogThreads() =
        Thread.getAllStackTraces().filter { (thread, stack) -> thread.name == "usage-log" && stack.none { it.methodName == "getTask" } }.keys

    /** Which side of the test body a hook runs on: only the words of its messages differ. */
    private enum class Phase(val timing: String, val ownerWords: String) {
        BEFORE("before its test body ran", "a thread of this test was still running before the test body, and could write while the test seeds or compares stored state"),
        AFTER("after its test ended", "a thread of this test was still running after the test ended, and could write while a later test compares stored state"),
    }

    /**
     * Ends the start up threads this test's application (and any application the test built by hand) started, and drains the usage log thread, so that
     * nothing is queued or waiting when Robolectric resets. A thread that is just slow is joined. One that is still alive after [waitMillis] is interrupted
     * (with [interruptMillis] to end), and so is a usage log thread that has not taken a marker within [drainMillis].
     *
     * This hook runs before Robolectric resets `QueuedWork`, so a thread that is still alive here is not waiting for a write the reset dropped: it is hung
     * (a lock, the paused main looper, a wait that never ends) or waits on a write the test dropped itself. The interrupt only frees it so it cannot poison
     * the tests after it; the test that owns it fails once, naming each such thread with the stack it had before the interrupt (Robolectric runs its
     * resetters after this throws).
     *
     * An interrupt frees a thread from a wait; it does not stop the thread. `commit()` returns false and a thread with several steps goes on to its remaining
     * steps, and through the process wide singletons it can reach a later test. A thread that is still alive after the interrupt cannot be freed from here: it
     * holds or waits for a lock, or it swallowed the interrupt and went on. It is left out of later waits (start up threads: [isGivenUp]; the usage log worker:
     * [usageLogStuck], until it takes work again), so one incident fails one test and not the JVM, and a later hook does not spend 25 seconds on it again.
     * While the worker is marked stuck the drains are skipped, so every usage log task queued behind the stuck one, the running test's own included, can
     * still write until the worker frees.
     */
    fun endThreadsOfThisTest(waitMillis: Long = WAIT_MILLIS, interruptMillis: Long = INTERRUPT_MILLIS, drainMillis: Long = WAIT_MILLIS) =
        endThreads(Phase.AFTER, waitMillis, interruptMillis, drainMillis)

    /**
     * The same wait, run before the test body (see [TestBabbleFlowApplication.beforeTest]): the application's start up threads have ended and the usage log
     * is drained before the test instance is built, so no test body, rule or `@Before` runs beside them. Same bounds, same failure, same report.
     */
    fun awaitThreadsBeforeTest(waitMillis: Long = WAIT_MILLIS, interruptMillis: Long = INTERRUPT_MILLIS, drainMillis: Long = WAIT_MILLIS) =
        endThreads(Phase.BEFORE, waitMillis, interruptMillis, drainMillis)

    private fun endThreads(phase: Phase, waitMillis: Long, interruptMillis: Long, drainMillis: Long) {
        // `join` and `await` throw at once when the calling thread's interrupt flag is set, and a test can leave it set. Take it off for the waits and put it back.
        val wasInterrupted = Thread.interrupted()
        try {
            endThreadsOf(phase, waitMillis, interruptMillis, drainMillis)
        } finally {
            if (wasInterrupted) Thread.currentThread().interrupt()
        }
    }

    private fun endThreadsOf(phase: Phase, waitMillis: Long, interruptMillis: Long, drainMillis: Long) {
        // Each hook takes its own seam, so one test's seam never fires in the other hook.
        val observer: ((Any) -> Unit)? = when (phase) {
            Phase.AFTER -> beforeEnding.also { beforeEnding = null }?.let { seam -> { thread: Any -> seam(thread as Thread) } }
            Phase.BEFORE -> beforeStarting.also { beforeStarting = null }
        }
        val stuck = mutableListOf<String>()
        for (thread in BabbleFlowApplication.startupThreads.toList()) {
            if (isEarlier(thread) || isGivenUp(thread)) continue
            observer?.invoke(thread)
            thread.join(waitMillis)
            if (thread.isAlive) {
                val before = describe(thread) // the stack it was hung in, before the interrupt frees it
                interruptAndJoin(thread, "a start up thread was still waiting ${phase.timing}", interruptMillis)
                stuck.add("start up thread ${if (thread.isAlive) "ignored the interrupt" else "ended only after an interrupt"}, $waitMillis ms ${phase.timing}: $before")
            }
        }
        if (phase == Phase.BEFORE && !usageLogStuck()) observer?.invoke(UsageLogSink)
        if (!usageLogStuck() && !UsageLogSink.awaitQueuedWork(drainMillis)) {
            // The usage log thread is a pool worker that never ends, so it is interrupted and not joined: the task it is stuck in (a commit) gives up and the queue
            // moves on.
            val busy = busyUsageLogThreads().toList()
            val before = busy.map { describe(it) }
            busy.forEach { report(it, "the usage log thread was still waiting ${phase.timing}"); it.interrupt() }
            if (before.isEmpty()) stuck.add("the usage log queue did not drain in $drainMillis ms, and no usage log thread was running a task")
            else before.forEach { stuck.add("usage log thread did not take a marker in $drainMillis ms ${phase.timing}: $it") }
            // The marker is posted from a watcher thread so that its latch is ours: when it runs, the worker is free, and until then later drains are skipped.
            val freed = CountDownLatch(1)
            Thread { if (UsageLogSink.awaitQueuedWork(Long.MAX_VALUE)) freed.countDown() }.apply { isDaemon = true; name = "usage-log-watch" }.start()
            if (!freed.await(interruptMillis, TimeUnit.MILLISECONDS)) {
                usageLogFreed = freed
                System.err.println("the usage log thread ignored the interrupt and is left out of the start up waits until it takes work again")
            }
        }
        if (stuck.isNotEmpty()) {
            throw AssertionError("${phase.ownerWords}:\n${stuck.joinToString("\n")}")
        }
    }
}

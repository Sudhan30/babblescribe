package dev.sudharsana.babbleflow

import org.robolectric.TestLifecycleApplication
import java.lang.reflect.Method
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The application Robolectric builds for every test of this project. Robolectric looks for a class named `Test` plus the manifest's application name
 * in the application's package and prefers it, so no test names it and no test needs to know it exists.
 *
 * It exists for one hook: [afterTest] runs after the test body and before Robolectric resets its state (the loopers and `QueuedWork`), and it makes
 * every start up thread of this test end first. [BabbleFlowApplication.onCreate] starts threads that write preferences with `commit()`. When another
 * write to the same file is in flight, `commit()` does not write on its own thread: it queues the write on `android.app.QueuedWork` and waits for
 * the write to be counted down. Robolectric's reset drops what is queued there, so a thread still waiting at that moment waits for ever, and the next
 * [awaitStartupWork] in the same JVM failed after 20 seconds, for every test that called it.
 */
class TestBabbleFlowApplication : BabbleFlowApplication(), TestLifecycleApplication {
    init { StartupThreads.applicationBuilt() }

    override fun beforeTest(method: Method) {}
    override fun prepareTest(test: Any) {}
    override fun afterTest(method: Method) { StartupThreads.endThreadsOfThisTest() }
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

    /** One line per thread that had to be interrupted or given up, with its stack. [StartupThreadEndTest] reads it to tell a join from an interrupt. */
    internal val reports: MutableList<String> = CopyOnWriteArrayList()

    /** Test seam for [StartupThreadEndTest]: called with each thread right before the end of a test waits for it. */
    @Volatile internal var beforeEnding: ((Thread) -> Unit)? = null

    fun applicationBuilt() { earlier = BabbleFlowApplication.startupThreads.toSet() }

    /** For tests of the helper: lists [thread] as one an earlier test left behind. */
    fun markEarlier(thread: Thread) { earlier = earlier + thread }

    fun isEarlier(thread: Thread) = thread in earlier
    fun isGivenUp(thread: Thread) = thread in givenUp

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

    /**
     * Ends the start up threads this test's application (and any application the test built by hand) started, and drains the usage log thread, so that
     * nothing is queued or waiting when Robolectric resets. A thread that is just slow is joined. One that is still alive after [waitMillis] is parked
     * (the test is over, so nothing it waits for can still arrive) and is interrupted, with [interruptMillis] to end.
     *
     * A thread that is still alive after the interrupt cannot be freed from here: it holds or waits for a lock, or it swallowed the interrupt and went on.
     * It could still write while a later test compares stored state, so this throws once, for the test that owns it, naming each such thread and its stack
     * (Robolectric runs its resetters after this throws). The thread is then left out of later waits, so one incident fails one test and not the JVM.
     */
    fun endThreadsOfThisTest(waitMillis: Long = WAIT_MILLIS, interruptMillis: Long = INTERRUPT_MILLIS) {
        val observer = beforeEnding
        beforeEnding = null
        val stuck = mutableListOf<String>()
        for (thread in BabbleFlowApplication.startupThreads.toList()) {
            if (isEarlier(thread) || isGivenUp(thread)) continue
            observer?.invoke(thread)
            thread.join(waitMillis)
            if (thread.isAlive) {
                interruptAndJoin(thread, "a start up thread was still waiting when its test ended", interruptMillis)
                if (thread.isAlive) stuck.add("start up thread ${describe(thread)}")
            }
        }
        if (!UsageLogSink.awaitQueuedWork(waitMillis)) {
            // The usage log thread is a pool worker that never ends, so it is interrupted and not joined: the task it is stuck in (a commit) gives up and the queue
            // moves on.
            busyUsageLogThreads().forEach { report(it, "the usage log thread was still waiting when a test ended"); it.interrupt() }
            if (!UsageLogSink.awaitQueuedWork(interruptMillis)) stuck.addAll(busyUsageLogThreads().map { "usage log thread ${describe(it)}" })
        }
        if (stuck.isNotEmpty()) {
            throw AssertionError("a thread of this test still ran after an interrupt and could write while a later test compares stored state:\n${stuck.joinToString("\n")}")
        }
    }
}

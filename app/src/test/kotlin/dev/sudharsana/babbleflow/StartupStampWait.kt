package dev.sudharsana.babbleflow

import android.content.Context

/**
 * Waits for all the startup work [BabbleFlowApplication.onCreate] runs on background threads. The Robolectric application starts that work before a
 * test body runs, and it can write at any moment after: the leftover cutoff and newest recording stamps, the cache and staging sweeps, the retired
 * model sweep, the share recovery, and the usage log's once a day retention run (the `usage_last_pruned` preference, queued on the shared usage-log
 * thread). A test that reads, clears or sets those values, or compares a snapshot of the preferences or the app's files, must call this first, or a
 * thread can write after the test's own write (or after the snapshot) and change the outcome.
 *
 * [TestBabbleFlowApplication] now ends the start up threads of the test's own application, and drains the usage log, before the test body, its rules and
 * its `@Before` methods run, so for the application Robolectric builds this call returns at once. It stays for what the hook does not cover: a thread
 * a test starts itself (an application built by hand, a thread added to the list), and a thread of an earlier test that is still alive.
 *
 * Joins every thread any application started in this process, kept in [BabbleFlowApplication.startupThreads], then waits for the usage-log thread to finish what is queued on
 * it. Each wait has the [WAIT_MILLIS] budget and fails loudly, naming where a stuck thread is, so a stuck scan is a clear failure and not a later
 * puzzle. The name stays `awaitStartupStamp` so every test that already calls it is covered.
 */
internal fun awaitStartupStamp(c: Context, beforeWaiting: (Any) -> Unit = {}) {
    c.applicationContext as? BabbleFlowApplication
        ?: error("awaitStartupStamp needs the BabbleFlowApplication, got ${c.applicationContext.javaClass.name}")
    awaitStartupWork(beforeWaiting = beforeWaiting)
}

/**
 * The join, check and drain loop of [awaitStartupStamp]. It covers the threads of every application this process started, not only the current one:
 * Robolectric builds a new application per test and most tests never wait, so an earlier test's startup thread can still be running now, and a late
 * one would rebuild the process wide usage sink or touch the share jobs under this test. It also covers applications a test built and started by hand.
 *
 * [beforeWaiting] is for [StartupWaitTest] only: it is called right before each wait, with the thread about to be joined, or with [UsageLogSink] before
 * the drain of the usage log thread. A test that holds one thread open uses it as a signal that the wait has reached that thread, so it never has to
 * guess from a thread state or a delay whether the wait is blocked on it.
 *
 * Every thread gets [waitMillis] (the drain of the usage log thread gets [drainMillis], which does not shrink with it: it has real work to do, so a test that
 * shortens [waitMillis] for a fake thread that never ends must not make that drain race the clock) and a thread of the running test that is still alive then fails the wait. [TestBabbleFlowApplication] already ends the
 * threads of a test before Robolectric resets, so a thread of an earlier test that is still alive here was parked in a write the reset dropped: it is
 * interrupted once and reported with its stack, and one that ignores the interrupt is left out of every later wait ([StartupThreads]). A thread that ends on the
 * interrupt gets [interruptMillis] to do so (it ends at once, so this is no margin a test depends on); only a test that holds a thread that never ends lowers it.
 *
 * An interrupt does not always end a thread. `commit()` returns false and a thread with several steps goes on to its remaining steps, and through the process
 * wide singletons it can reach a later test. While a usage log worker that an earlier test left stuck has not taken work again, the drain is skipped, and every
 * usage log task queued behind the stuck one, the running test's own included, can still write until the worker frees.
 */
internal fun awaitStartupWork(waitMillis: Long = WAIT_MILLIS, interruptMillis: Long = StartupThreads.INTERRUPT_MILLIS, drainMillis: Long = WAIT_MILLIS, beforeWaiting: (Any) -> Unit = {}) {
    for (thread in BabbleFlowApplication.startupThreads.toList()) {
        if (StartupThreads.isGivenUp(thread)) continue
        beforeWaiting(thread)
        thread.join(waitMillis)
        // A thread of a test that is over cannot be waited for any more: its test ended, and whatever it waits for was dropped with it (see
        // [TestBabbleFlowApplication]). It is interrupted once, and one that ignores that is left out. A thread of the running test fails loudly.
        if (thread.isAlive && StartupThreads.isEarlier(thread)) {
            StartupThreads.interruptAndJoin(thread, "a start up thread of an earlier test was still waiting", interruptMillis)
            if (StartupThreads.isGivenUp(thread)) continue
        }
        check(!thread.isAlive) { "a startup thread was still running after $waitMillis ms:\n${thread.stackTrace.joinToString("\n") { "    at $it" }}" }
    }
    // A usage log worker an earlier test left stuck (one an interrupt could not free) was reported when it was given up: a drain would wait for it for ever.
    if (StartupThreads.usageLogStuck()) return
    beforeWaiting(UsageLogSink)
    check(UsageLogSink.awaitQueuedWork(drainMillis)) { "the usage log thread did not finish its queued work in $drainMillis ms" }
}

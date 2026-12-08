package dev.sudharsana.babbleflow

import android.content.Context

/**
 * Waits for all the startup work [BabbleFlowApplication.onCreate] runs on background threads. The Robolectric application starts that work before a
 * test body runs, and it can write at any moment after: the leftover cutoff and newest recording stamps, the cache and staging sweeps, the retired
 * model sweep, the share recovery, and the usage log's once a day retention run (the `usage_last_pruned` preference, queued on the shared usage-log
 * thread). A test that reads, clears or sets those values, or compares a snapshot of the preferences or the app's files, must call this first, or a
 * thread can write after the test's own write (or after the snapshot) and change the outcome.
 *
 * Joins every thread any application started in this process, kept in [BabbleFlowApplication.startupThreads], then waits for the usage-log thread to finish what is queued on
 * it. Each wait has the [WAIT_MILLIS] budget and fails loudly, naming where a stuck thread is, so a stuck scan is a clear failure and not a later
 * puzzle. The name stays `awaitStartupStamp` so every test that already calls it is covered.
 */
internal fun awaitStartupStamp(c: Context, beforeWaiting: (Any) -> Unit = {}) {
    c.applicationContext as? BabbleFlowApplication
        ?: error("awaitStartupStamp needs the BabbleFlowApplication, got ${c.applicationContext.javaClass.name}")
    awaitStartupWork(beforeWaiting)
}

/**
 * The join, check and drain loop of [awaitStartupStamp]. It covers the threads of every application this process started, not only the current one:
 * Robolectric builds a new application per test and most tests never wait, so an earlier test's startup thread can still be running now, and a late
 * one would rebuild the process wide usage sink or touch the share jobs under this test. It also covers applications a test built and started by hand.
 *
 * [beforeWaiting] is for [StartupWaitTest] only: it is called right before each wait, with the thread about to be joined, or with [UsageLogSink] before
 * the drain of the usage log thread. A test that holds one thread open uses it as a signal that the wait has reached that thread, so it never has to
 * guess from a thread state or a delay whether the wait is blocked on it.
 */
internal fun awaitStartupWork(beforeWaiting: (Any) -> Unit = {}) {
    for (thread in BabbleFlowApplication.startupThreads.toList()) {
        beforeWaiting(thread)
        thread.join(WAIT_MILLIS)
        check(!thread.isAlive) { "a startup thread was still running after $WAIT_MILLIS ms:\n${thread.stackTrace.joinToString("\n") { "    at $it" }}" }
    }
    beforeWaiting(UsageLogSink)
    check(UsageLogSink.awaitQueuedWork(WAIT_MILLIS)) { "the usage log thread did not finish its queued work in $WAIT_MILLIS ms" }
}

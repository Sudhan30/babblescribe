package dev.sudharsana.babbleflow

import android.content.Context

/**
 * Waits for all the startup work [BabbleFlowApplication.onCreate] runs on background threads. The Robolectric application starts that work before a
 * test body runs, and it can write at any moment after: the leftover cutoff and newest recording stamps, the cache and staging sweeps, the retired
 * model sweep, the share recovery, and the usage log's once a day retention run (the `usage_last_pruned` preference, queued on the shared usage-log
 * thread). A test that reads, clears or sets those values, or compares a snapshot of the preferences or the app's files, must call this first, or a
 * thread can write after the test's own write (or after the snapshot) and change the outcome.
 *
 * Joins every thread the application kept in [BabbleFlowApplication.startupThreads], then waits for the usage-log thread to finish what is queued on
 * it. Each wait has the [WAIT_MILLIS] budget and fails loudly, naming where a stuck thread is, so a stuck scan is a clear failure and not a later
 * puzzle. The name stays `awaitStartupStamp` so every test that already calls it is covered.
 */
internal fun awaitStartupStamp(c: Context) {
    val app = c.applicationContext as? BabbleFlowApplication
        ?: error("awaitStartupStamp needs the BabbleFlowApplication, got ${c.applicationContext.javaClass.name}")
    awaitStartupWork(app)
}

/** The join, check and drain loop of [awaitStartupStamp], for an application a test built and started by hand (it has threads of its own). */
internal fun awaitStartupWork(app: BabbleFlowApplication) {
    for (thread in app.startupThreads.toList()) {
        thread.join(WAIT_MILLIS)
        check(!thread.isAlive) { "a startup thread was still running after $WAIT_MILLIS ms:\n${thread.stackTrace.joinToString("\n") { "    at $it" }}" }
    }
    check(UsageLogSink.awaitQueuedWork(WAIT_MILLIS)) { "the usage log thread did not finish its queued work in $WAIT_MILLIS ms" }
}

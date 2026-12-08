package dev.sudharsana.babbleflow

import android.content.Context

/**
 * Waits for the startup work that [BabbleFlowApplication] runs on a background thread: it stamps the leftover cutoff first, then the newest
 * recording time. The Robolectric application starts that thread before a test body runs, and it can write its values at any moment after.
 * A test that reads those stamps, clears or sets them, or compares a snapshot of the preferences, must call this first, or the thread can write
 * its value after the test's own (or after the snapshot) and change the outcome. Fails when the thread does not finish, so a stuck scan is a
 * clear failure and not a later puzzle.
 */
internal fun awaitStartupStamp(c: Context) {
    val thread = (c.applicationContext as? BabbleFlowApplication)?.newestStampThread ?: return
    thread.join(10_000)
    check(!thread.isAlive) { "the startup stamp thread did not finish in 10 seconds" }
}

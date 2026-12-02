package dev.sudharsana.babbleflow

import android.app.Application

/**
 * Waits for the startup scan that [BabbleFlowApplication] runs on a background thread (it stamps the newest recording time). A test that
 * clears or sets the leftover stamps must call this first, or the scan can write its value after the test's own and change the outcome.
 */
internal fun awaitStartupStamp(app: Application) {
    (app as? BabbleFlowApplication)?.newestStampThread?.join(10_000)
}

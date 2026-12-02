package dev.sudharsana.babbleflow

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** The overlay must never be left waiting for a command that was cancelled (U3 re-audit M2). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CommandRunTest {
    // Posted from whichever thread finishes the job, and read from the test thread, so it is a thread safe list.
    private val queue = java.util.concurrent.CopyOnWriteArrayList<Runnable>()
    private var resets = 0
    private val run = CommandRun({ queue += it }) { resets++ }
    private fun drain() { val tasks = queue.toList(); queue.clear(); tasks.forEach { it.run() } }
    /**
     * Waits until a cancelled job's completion handler has posted its task. `join` is not enough: a job is complete before its completion handlers
     * run, so `cancelAndJoin` can return while the handler is still on its way on the worker thread (seen about once in 50 000 runs under load).
     */
    private fun awaitPosted() {
        val end = System.nanoTime() + 10_000_000_000
        while (queue.isEmpty() && System.nanoTime() < end) Thread.sleep(1)
        assertTrue("the completion handler posted", queue.isNotEmpty())
    }
    private fun running() = CoroutineScope(Dispatchers.Default).launch { awaitCancellation() }

    @Test fun `a cancel nobody asked for puts the overlay back to idle once`() = runBlocking<Unit> {
        val job = running(); run.track(job)
        job.cancelAndJoin(); awaitPosted(); drain()
        assertEquals(1, resets); assertFalse(run.active)
        drain(); assertEquals(1, resets)
    }

    @Test fun `normal completion needs no reset because the callback goes idle itself`() = runBlocking<Unit> {
        val job = CoroutineScope(Dispatchers.Default).launch { }
        run.track(job); job.join(); drain()
        assertEquals(0, resets)
    }

    @Test fun `going idle or tearing down releases the job without asking for another reset`() = runBlocking<Unit> {
        val job = running(); run.track(job)
        run.release(); job.join(); drain()
        assertEquals(0, resets); assertFalse(job.isActive)
    }

    @Test fun `a cancelled old job cannot reset a newer command`() = runBlocking<Unit> {
        val old = running(); run.track(old)
        val newer = running(); run.track(newer)
        old.cancelAndJoin(); awaitPosted(); drain()
        assertEquals(0, resets); assertTrue(newer.isActive)
        newer.cancel()
    }

    @Test fun `onInterrupt leaves a running command running`() = runBlocking<Unit> {
        val service = Robolectric.buildService(DictationOverlayService::class.java).create().get()
        val job = running()
        try {
            service.commandRun.track(job)
            service.onInterrupt()
            shadowOf(android.os.Looper.getMainLooper()).idle()
            assertTrue("onInterrupt is not a teardown", job.isActive); assertTrue(service.commandRun.active)
            service.onDestroy()
            assertFalse("teardown does cancel it", job.isActive)
        } finally { job.cancel() }
    }

    @Test fun `a failure in the state collector releases a running command like going idle does`() = runBlocking<Unit> {
        val service = Robolectric.buildService(DictationOverlayService::class.java).create().get()
        val job = running()
        try {
            service.commandRun.track(job)
            service.recoverFromStateFailure()
            assertFalse("the command is released", service.commandRun.active)
            job.join()
            assertTrue("and cancelled", job.isCancelled)
        } finally { job.cancel() }
    }

    @Test fun `after a collector failure the overlay follows the recorder, not a stale transcribing state`() = runBlocking<Unit> {
        val service = Robolectric.buildService(DictationOverlayService::class.java).create().get()
        val field = DictationOverlayService::class.java.getDeclaredField("state").apply { isAccessible = true }
        val states = field.type.enumConstants!!
        field.set(service, states.first { it.toString() == "TRANSCRIBING" })
        assertTrue(service.isDictationBusy)
        service.recoverFromStateFailure()
        assertFalse("nothing is recording, so taps work again", service.isDictationBusy)
    }

    @Test fun `release also invalidates a completed response already posted to the UI`() {
        val ticket = run.begin()
        var edits = 0
        queue += Runnable { if (run.accepts(ticket)) edits++ }
        run.release()
        drain()
        assertEquals(0, edits)
        val next = run.begin()
        assertFalse(run.accepts(ticket)); assertTrue(run.accepts(next))
    }

    @Test fun `disabling and reenabling the floating mic cancels and invalidates the owned command`() = runBlocking<Unit> {
        val service = Robolectric.buildService(DictationOverlayService::class.java).create().get()
        val running = running()
        try {
            val ticket = service.commandRun.begin(); service.commandRun.track(running)
            DictationOverlayService::class.java.getDeclaredField("commandRunning").apply { isAccessible = true }.setBoolean(service, true)
            val state = DictationOverlayService::class.java.getDeclaredField("state").apply { isAccessible = true }
            state.set(service, state.type.enumConstants!!.first { it.toString() == "TRANSCRIBING" })
            service.appPrefs().edit().putBoolean("service_master_enabled", false).commit()
            service.refreshMasterEnabled()
            running.join()
            assertFalse(service.commandRun.accepts(ticket)); assertFalse(service.isDictationBusy)
            service.appPrefs().edit().putBoolean("service_master_enabled", true).commit()
            service.refreshMasterEnabled()
            assertFalse(service.commandRun.active); assertFalse(service.isDictationBusy)
        } finally { running.cancel(); service.onDestroy() }
    }
}

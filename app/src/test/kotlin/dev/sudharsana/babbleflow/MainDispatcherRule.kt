package dev.sudharsana.babbleflow

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.rules.TestWatcher
import org.junit.runner.Description

/**
 * Owns Dispatchers.Main for one test. A controller launches on Main.immediate, so a controller that outlives its test keeps resuming from
 * IO threads against whatever Main is next; that is what made "Dispatchers.Main is used concurrently with setting it" and a stale test Main
 * leak into later classes. Everything wrapped in [own] is closed and joined before Main is reset, and the reset runs even if a close throws. A
 * scope that has not finished by [WAIT_MILLIS] fails the test (after Main is reset) instead of being left behind. The job a take starts after READY
 * is not in the session scope (close never cancels it); it is waited for too.
 */
class MainDispatcherRule(val dispatcher: TestDispatcher, private val waitMillis: Long = WAIT_MILLIS) : TestWatcher() {
    private val owned = mutableListOf<Any>()

    /** Registers [item] (a [StudioController] or [StudioViewModel]) for teardown and returns it. */
    fun <T : Any> own(item: T): T = item.also { synchronized(owned) { owned += it } }

    override fun starting(description: Description) {
        Dispatchers.setMain(dispatcher)
        // Most controller tests assert right after recover(), so the note's source is read inline. SharedRecoverSourceTest turns the real path back on.
        StudioSeams.sourceReadOffMain = false
    }

    override fun finished(description: Description) {
        var unfinished: AssertionError? = null
        try {
            val items = synchronized(owned) { owned.toList().also { owned.clear() } }
            items.forEach { item ->
                try { close(item) } catch (e: AssertionError) { if (unfinished == null) unfinished = e } catch (_: Throwable) { }
            }
        } finally {
            StudioSeams.sourceReadOffMain = true
            Dispatchers.resetMain()
        }
        unfinished?.let { throw it }
    }

    private fun close(item: Any) {
        val controller = when (item) {
            is StudioController -> item
            is StudioViewModel -> field(item, "controller") as StudioController
            else -> error("cannot close ${item::class}")
        }
        val scope = field(controller, "sessionScope") as CoroutineScope
        val job = scope.coroutineContext[Job]
        controller.close()
        // Wait for the scope to finish so no late coroutine reaches a reset Main. A cancelled coroutine ends by being dispatched on the test
        // scheduler, and runTest has returned, so nothing else advances it: run what is due on every pass. A plain join would wait on a
        // scheduler that never runs. (Only what is due now is run: advancing to idle would loop on a delay that is never cancelled.)
        if (job != null) {
            awaitTrue("the session scope of ${item::class.simpleName} to finish after close", waitMillis, seen = { "isActive=${job.isActive} children=${job.children.count()}" }) {
                dispatcher.scheduler.runCurrent()
                job.isCompleted
            }
        }
        // The job that runs after READY (sync schedule, buffer wipe, private audio delete) lives in its own scope that close() never cancels, so it ends
        // by itself. Wait for it, so it cannot run after the test with this test's context and store.
        val after = (field(controller, "bookkeepingScope") as CoroutineScope).coroutineContext[Job]
        if (after != null) {
            awaitTrue("the work after READY of ${item::class.simpleName} to finish", waitMillis, seen = { "children=${after.children.count { it.isActive }}" }) {
                dispatcher.scheduler.runCurrent()
                after.children.none { it.isActive }
            }
        }
    }

    private fun field(target: Any, name: String): Any? =
        target::class.java.getDeclaredField(name).apply { isAccessible = true }.get(target)
}

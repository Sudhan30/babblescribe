package dev.sudharsana.babbleflow

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.rules.TestWatcher
import org.junit.runner.Description

/**
 * Owns Dispatchers.Main for one test. A controller launches on Main.immediate, so a controller that outlives its test keeps resuming from
 * IO threads against whatever Main is next; that is what made "Dispatchers.Main is used concurrently with setting it" and a stale test Main
 * leak into later classes. Everything wrapped in [own] is closed and joined before Main is reset, and the reset runs even if a close throws.
 */
class MainDispatcherRule(val dispatcher: TestDispatcher) : TestWatcher() {
    private val owned = mutableListOf<Any>()

    /** Registers [item] (a [StudioController] or [StudioViewModel]) for teardown and returns it. */
    fun <T : Any> own(item: T): T = item.also { synchronized(owned) { owned += it } }

    override fun starting(description: Description) {
        Dispatchers.setMain(dispatcher)
        // Most controller tests assert right after recover(), so the note's source is read inline. SharedRecoverSourceTest turns the real path back on.
        StudioSeams.sourceReadOffMain = false
    }

    override fun finished(description: Description) {
        try {
            val items = synchronized(owned) { owned.toList().also { owned.clear() } }
            items.forEach { runCatching { close(it) } }
        } finally {
            StudioSeams.sourceReadOffMain = true
            Dispatchers.resetMain()
        }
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
        // Wait for the scope to finish so no late coroutine reaches a reset Main.
        if (job != null) runBlocking { withTimeoutOrNull(5_000) { job.join() } }
    }

    private fun field(target: Any, name: String): Any? =
        target::class.java.getDeclaredField(name).apply { isAccessible = true }.get(target)
}

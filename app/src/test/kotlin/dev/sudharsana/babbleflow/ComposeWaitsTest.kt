package dev.sudharsana.babbleflow

import android.os.Handler
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Why the shared wait exists: a result that another thread posts to Robolectric's paused main looper after the first idle is delivered only if the
 * test thread idles the looper. Compose's own `waitUntil` does not, so the same wait times out there and passes with [waitUntilIdling].
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ComposeWaitsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun postFromAnotherThread(after: Long, flag: AtomicBoolean) {
        thread { Thread.sleep(after); Handler(Looper.getMainLooper()).post { flag.set(true) } }
    }

    @Test fun `the plain wait never sees a task posted from another thread after the first idle`() {
        val delivered = AtomicBoolean(false)
        postFromAnotherThread(100, delivered)
        // Plain waitUntil on purpose: this test proves it never idles the looper, so it is the one place that must not use waitUntilIdling.
        assertThrows(ComposeTimeoutException::class.java) { compose.waitUntil(1_500) { delivered.get() } }
    }

    @Test fun `the idling wait delivers it`() {
        val delivered = AtomicBoolean(false)
        postFromAnotherThread(100, delivered)
        compose.waitUntilIdling { delivered.get() }
        assertTrue(delivered.get())
    }

    @Test fun `the idling wait still fails when nothing ever arrives`() {
        assertThrows(ComposeTimeoutException::class.java) { compose.waitUntilIdling(300) { false } }
    }

    // ---- the waits that are not tied to a Compose rule ----

    @Test fun `awaitIdling delivers a task posted from another thread after the first idle`() {
        val delivered = AtomicBoolean(false)
        postFromAnotherThread(100, delivered)
        awaitIdling("the posted task") { delivered.get() }
        assertTrue(delivered.get())
    }

    @Test fun `awaitIdling fails with what it waited for and the state it last saw`() {
        val delivered = AtomicBoolean(false)
        val failure = assertThrows(AssertionError::class.java) { awaitIdling("a reply that never comes", 200, seen = { "flag=${delivered.get()}" }) { delivered.get() } }
        assertTrue(failure.message, failure.message!!.contains("a reply that never comes") && failure.message!!.contains("flag=false") && failure.message!!.contains("200 ms"))
    }

    @Test fun `awaitTrue returns as soon as the work is done, on a thread that never touches the looper`() {
        val done = AtomicBoolean(false)
        thread { Thread.sleep(100); done.set(true) }
        awaitTrue("the flag") { done.get() }
        assertTrue(done.get())
    }

    @Test fun `awaitTrue fails with what it waited for and the state it last saw`() {
        val failure = assertThrows(AssertionError::class.java) { awaitTrue("a counter to reach 3", 200, seen = { "counter=1" }) { false } }
        assertTrue(failure.message, failure.message!!.contains("a counter to reach 3") && failure.message!!.contains("counter=1") && failure.message!!.contains("200 ms"))
    }

    @Test fun `awaitTrue does not ask the main looper, so a posted task stays undelivered`() {
        val delivered = AtomicBoolean(false)
        postFromAnotherThread(50, delivered)
        assertThrows(AssertionError::class.java) { awaitTrue("a main looper task", 400) { delivered.get() } }
    }
}

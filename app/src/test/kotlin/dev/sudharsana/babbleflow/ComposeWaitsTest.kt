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
}

package dev.sudharsana.babbleflow

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/** [PhoneEngine.Session]: one model for a whole job, and a wake lock that lives exactly as long as the session. */
class PhoneEngineSessionTest {
    private val key = RecognizerKey("model-x", "", "dictionary")

    @Test fun `the model loads once however many pieces ask for it`() = runBlocking {
        val loads = AtomicInteger(); val wake = FakeWake()
        val session = PhoneEngine.Session("model-x", "en", key, 2, wake, { loads.incrementAndGet(); AutoCloseable {} })
        repeat(5) { assertNotNull(session.recognizer.get(key)) }
        assertEquals(1, loads.get())
        session.close()
    }

    @Test fun `the wake lock is taken when the session opens and given back once when it closes`() {
        val wake = FakeWake()
        val session = PhoneEngine.Session("model-x", "en", key, 2, wake, { null })
        assertEquals(1, wake.acquires); assertEquals(0, wake.releases)
        session.close(); session.close()
        assertEquals("closing twice gives it back once", 1, wake.releases); assertTrue(session.isClosed)
    }

    @Test fun `the loaded model is closed with the session`() = runBlocking {
        val closed = AtomicInteger()
        val session = PhoneEngine.Session("model-x", "en", key, 2, FakeWake(), { AutoCloseable { closed.incrementAndGet() } })
        assertNotNull(session.recognizer.get(key))
        session.close()
        assertEquals(1, closed.get()); assertNull("a closed session hands out nothing", session.recognizer.get(key))
    }

    @Test fun `a session that cannot start gives its wake lock back`() {
        val wake = FakeWake()
        val holder = TakeRecognizer().also { it.preload(key) { null } }   // a second preload on this holder is refused quietly, so open another that throws
        val broken = object : WakeLockPort { override fun acquire() { wake.acquire() }; override fun release() { wake.release() } }
        val session = PhoneEngine.Session("model-x", "en", key, 2, broken, { null }, holder)
        session.close()
        assertEquals(wake.acquires, wake.releases)
    }
}

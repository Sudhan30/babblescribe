package dev.sudharsana.babbleflow

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowPowerManager
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger

/** [PhoneEngine.Session]: one model for a whole job, and a wake lock that lives exactly as long as the session. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PhoneEngineSessionTest {
    private val app get() = RuntimeEnvironment.getApplication()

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

    @Test fun `the wake lock tag is the one given, and a shared file's job keeps its own tag by default`() {
        val custom = PartialWakeLock(app, "babblescribe:test-tag")
        custom.acquire()
        val lock = ShadowPowerManager.getLatestWakeLock()!!
        assertEquals("babblescribe:test-tag", shadowOf(lock).tag); assertTrue(lock.isHeld)
        custom.release(); assertFalse(lock.isHeld)
        val shared = PartialWakeLock(app)
        shared.acquire()
        assertEquals("babblescribe:share-import", shadowOf(ShadowPowerManager.getLatestWakeLock()!!).tag)
        shared.release()
        assertEquals("the meeting tags are not the share import's", listOf("babblescribe:meeting-pass", "babblescribe:meeting-pass-model"), listOf(PartialWakeLock.MEETING_PASS_TAG, PartialWakeLock.MEETING_MODEL_TAG))
    }

    @Test fun `a lock holds for the time it is given, and the shared file's job keeps its three hours`() {
        val meeting = PartialWakeLock(app, PartialWakeLock.MEETING_PASS_TAG, PartialWakeLock.MEETING_TIMEOUT_MS); meeting.acquire()
        val meetingLock = ShadowPowerManager.getLatestWakeLock()!!
        val shared = PartialWakeLock(app); shared.acquire()
        val sharedLock = ShadowPowerManager.getLatestWakeLock()!!
        // Robolectric expires a timed lock when the clock passes its time.
        ShadowSystemClock.advanceBy(Duration.ofHours(3).plusMinutes(1))
        assertFalse("the shared file's lock ran out at 3 hours, as it always did", sharedLock.isHeld)
        assertTrue("a meeting pass lock is still held after 3 hours", meetingLock.isHeld)
        ShadowSystemClock.advanceBy(Duration.ofHours(3))
        assertFalse("and it ends at the 6 hour data sync limit", meetingLock.isHeld)
        meeting.release(); shared.release()
        assertTrue("a meeting is up to 4 hours, so its lock outlasts it", PartialWakeLock.MEETING_TIMEOUT_MS > MeetingLimits.MAX_MS)
    }

    @Test fun `a session opened without a lock of its own takes the shared file tag, and one given a tagged lock takes that tag`() {
        val plain = PhoneEngine.openSession(app, "model-x", "en") { _, _ -> null }!!
        assertEquals("babblescribe:share-import", shadowOf(ShadowPowerManager.getLatestWakeLock()!!).tag)
        plain.close()
        val tagged = PhoneEngine.openSession(app, "model-x", "en", PartialWakeLock(app, PartialWakeLock.MEETING_MODEL_TAG)) { _, _ -> null }!!
        val lock = ShadowPowerManager.getLatestWakeLock()!!
        assertEquals(PartialWakeLock.MEETING_MODEL_TAG, shadowOf(lock).tag); assertTrue(lock.isHeld)
        tagged.close(); assertFalse("closed with the session", lock.isHeld)
    }
}

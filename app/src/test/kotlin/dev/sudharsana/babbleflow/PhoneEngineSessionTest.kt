package dev.sudharsana.babbleflow

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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
        // The lock goes back with the model, which here means once the load (that finds nothing) has ended on the shared load thread.
        runBlocking { withTimeout(WAIT_MILLIS) { session.recognizer.awaitReleased() } }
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
        runBlocking { withTimeout(WAIT_MILLIS) { holder.awaitReleased() } }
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
        tagged.close()
        runBlocking { withTimeout(WAIT_MILLIS) { tagged.recognizer.awaitReleased() } }   // the load finds nothing; the lock goes back with it
        assertFalse("closed with the session", lock.isHeld)
    }

    /** A loader that parks on [release] once it has started, so a test can close the session while the model is still loading. */
    private class SlowLoad {
        val started = CountDownLatch(1); val release = CountDownLatch(1); val freed = AtomicInteger()
        val load: () -> AutoCloseable? = { started.countDown(); release.await(); AutoCloseable { freed.incrementAndGet() } }
    }

    @Test fun `a close while the model is loading returns at once and keeps the lock until the late model is freed`() = runBlocking {
        val slow = SlowLoad(); val wake = FakeWake()
        val session = PhoneEngine.Session("model-x", "en", key, 2, wake, slow.load)
        try {
            assertTrue("the load is running", slow.started.await(20, TimeUnit.SECONDS))
            session.close()   // does not wait for the load
            assertEquals("the lock stays while a model can still be in memory", 0, wake.releases)
            assertTrue(PhoneEngine.Session.anyLate())
        } finally { slow.release.countDown() }
        withTimeout(WAIT_MILLIS) { session.recognizer.awaitReleased() }
        assertEquals("the late model was closed by its own load", 1, slow.freed.get())
        assertEquals("the lock goes back once the model is freed", 1, wake.releases)
        assertFalse(PhoneEngine.Session.anyLate())
    }

    @Test fun `waiting for closed models ends only when the late model is freed, and a cancel ends the wait at once`() = runBlocking {
        val slow = SlowLoad()
        val session = PhoneEngine.Session("model-x", "en", key, 2, FakeWake(), slow.load)
        try {
            assertTrue(slow.started.await(20, TimeUnit.SECONDS))
            session.close()
            // Unconfined: the wait runs to its first suspension before async returns, so isCompleted is read after the wait has started, never before.
            val waiting = async(Dispatchers.Unconfined) { PhoneEngine.Session.awaitClosedModels(60_000) }
            assertFalse("still waiting while the model loads", waiting.isCompleted)
            val cancelled = async(Dispatchers.Unconfined) { PhoneEngine.Session.awaitClosedModels(60_000) }
            // isCancelled turns true the moment cancel() is asked for, so it proves nothing: the wait must actually have finished while the load is still parked.
            cancelled.cancel(); withTimeout(WAIT_MILLIS) { cancelled.join() }
            assertTrue("a cancelled wait ends at once", cancelled.isCompleted)
            assertEquals("the model was not freed by a cancelled wait", 0, slow.freed.get())
            slow.release.countDown()
            withTimeout(WAIT_MILLIS) { waiting.await() }
            assertEquals("the wait ended after the late model was closed", 1, slow.freed.get())
        } finally { slow.release.countDown() }
    }

    @Test fun `waiting for closed models gives up after its time limit`() = runBlocking {
        val slow = SlowLoad()
        val session = PhoneEngine.Session("model-x", "en", key, 2, FakeWake(), slow.load)
        try {
            assertTrue(slow.started.await(20, TimeUnit.SECONDS))
            session.close()
            val start = System.nanoTime()
            PhoneEngine.Session.awaitClosedModels(50)
            assertEquals("it returned with the model still loading", 0, slow.freed.get())
            assertTrue((System.nanoTime() - start) < 20_000_000_000L)
        } finally { slow.release.countDown() }
        withTimeout(WAIT_MILLIS) { session.recognizer.awaitReleased() }
    }

    @Test fun `waiting for closed models returns at once when none is late`() = runBlocking {
        val session = PhoneEngine.Session("model-x", "en", key, 2, FakeWake(), { AutoCloseable {} })
        session.recognizer.get(key); session.close()
        PhoneEngine.Session.awaitClosedModels(60_000)
        assertFalse(PhoneEngine.Session.anyLate())
    }
}

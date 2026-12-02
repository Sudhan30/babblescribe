package dev.sudharsana.babbleflow

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/** G-014: the native engine loads on a worker thread, once, and the startup sweep never deletes a live private take. */
class NativeEngineTest {
    @Test fun `the work runs once, off the calling thread, and every caller gets its answer`() {
        val caller = Thread.currentThread()
        var ranOn: Thread? = null
        val runs = AtomicInteger()
        val once = OffThreadOnce(false) { ranOn = Thread.currentThread(); runs.incrementAndGet(); true }
        assertTrue(once.get()); assertTrue(once.get())
        assertEquals(1, runs.get())
        assertNotSame("never the caller's thread", caller, ranOn)
    }
    @Test fun `a load that throws reads as the fallback`() {
        assertFalse(OffThreadOnce(false) { throw UnsatisfiedLinkError("x") }.get())
    }
    @Test fun `NativeEngine runs its loader off the calling thread and caches the answer`() {
        val caller = Thread.currentThread()
        val runs = AtomicInteger()
        var ranOn: Thread? = null
        val old = NativeEngine.loader
        val oldAbis = NativeEngine.deviceAbis
        try {
            NativeEngine.deviceAbis = { listOf("arm64-v8a") }
            NativeEngine.loader = { ranOn = Thread.currentThread(); runs.incrementAndGet() }
            NativeEngine.resetForTest()
            assertTrue(NativeEngine.available); assertTrue(NativeEngine.available)
            assertEquals(1, runs.get())
            assertNotNull(ranOn); assertNotSame(caller, ranOn)
            NativeEngine.loader = { throw UnsatisfiedLinkError("x") }
            NativeEngine.resetForTest()
            assertFalse(NativeEngine.available)
        } finally { NativeEngine.loader = old; NativeEngine.deviceAbis = oldAbis; NativeEngine.resetForTest() }
    }
    @Test fun `a device whose primary ABI the build ships no libraries for is unavailable and never loads`() {
        val old = NativeEngine.loader
        val oldAbis = NativeEngine.deviceAbis
        val runs = AtomicInteger()
        try {
            NativeEngine.loader = { runs.incrementAndGet() }
            for (abis in listOf(listOf("x86_64", "arm64-v8a"), listOf("x86"), listOf("armeabi-v7a"), emptyList())) {
                NativeEngine.deviceAbis = { abis }
                NativeEngine.resetForTest()
                assertFalse("$abis", NativeEngine.available)
            }
            assertEquals("the library is never loaded", 0, runs.get())
            NativeEngine.deviceAbis = { listOf("arm64-v8a", "armeabi-v7a") }
            NativeEngine.resetForTest()
            assertTrue(NativeEngine.available); assertEquals(1, runs.get())
        } finally { NativeEngine.loader = old; NativeEngine.deviceAbis = oldAbis; NativeEngine.resetForTest() }
    }
    @Test fun `an interrupted wait still returns the real answer and keeps the interrupt`() {
        val gate = java.util.concurrent.CountDownLatch(1)
        val once = OffThreadOnce(false) { gate.await(); true }
        Thread.currentThread().interrupt()
        // The interrupt is pending, so the first wait is cut short; release the load so the retry gets the answer.
        Thread { Thread.sleep(50); gate.countDown() }.start()
        assertTrue(once.get())
        assertTrue("the interrupt flag is restored", Thread.interrupted())
    }
    @Test fun `the stale private take sweep keeps the folders this process made`() {
        val cache = File(System.getProperty("java.io.tmpdir"), "sweep-${System.nanoTime()}").apply { mkdirs() }
        try {
            val stale = File(cache, "private-voice-old").apply { mkdirs(); File(this, "x").writeText("y") }
            val live = File(cache, "private-voice-live-test").apply { mkdirs() }
            val other = File(cache, "keep-me").apply { mkdirs() }
            PrivateTakeRoots.claim(live.name)
            PrivateTakeRoots.sweepStale(cache)
            assertFalse(stale.exists()); assertTrue(live.exists()); assertTrue(other.exists())
        } finally { cache.deleteRecursively() }
    }
}

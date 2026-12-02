package dev.sudharsana.babbleflow

import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** onphone-speed S2a: the per take holder. A fake loader stands in for the native library. */
class TakeRecognizerTest {
    @org.junit.After fun noLeak() {
        val end = System.nanoTime() + HANG_NANOS
        while (TakeRecognizer.alive.get() != 0 && System.nanoTime() < end) Thread.sleep(10)
        assertEquals("recognizers still counted after the test", 0, TakeRecognizer.alive.get())
    }
    private companion object {
        /** Bounds a hang only. Every wait below ends as soon as its condition holds, so a busy machine never fails a test, it only waits longer. */
        const val HANG_SECONDS = 60L
        const val HANG_NANOS = HANG_SECONDS * 1_000_000_000L
    }
    private class Fake : AutoCloseable { @Volatile var closed = false; override fun close() { closed = true } }
    private val key = RecognizerKey("model", "en", "d1")

    @Test fun `one load per take, however many pieces ask`() = runBlocking {
        val take = TakeRecognizer(); val loads = AtomicInteger()
        take.preload(key) { loads.incrementAndGet(); Fake() }
        take.preload(key) { loads.incrementAndGet(); Fake() }       // a second preload of the same take does nothing
        val first = take.get(key); val second = take.get(key)
        assertNotNull(first); assertSame(first, second); assertEquals(1, loads.get())
        take.close()
    }

    @Test fun `a piece that arrives during the preload waits for it and does not load twice`() {
        val take = TakeRecognizer(); val loads = AtomicInteger(); val release = CountDownLatch(1); val entered = CountDownLatch(1)
        take.preload(key) { loads.incrementAndGet(); entered.countDown(); release.await(HANG_SECONDS * 2, TimeUnit.SECONDS); Fake() }
        assertTrue(entered.await(HANG_SECONDS, TimeUnit.SECONDS))
        var got: AutoCloseable? = null; val returned = CountDownLatch(1)
        Thread { got = runBlocking { take.get(key) }; returned.countDown() }.start()
        assertFalse("get must wait while the load runs", returned.await(300, TimeUnit.MILLISECONDS))
        release.countDown()
        assertTrue(returned.await(HANG_SECONDS, TimeUnit.SECONDS)); assertNotNull(got); assertEquals(1, loads.get())
        take.close()
    }

    @Test fun `a different key gets nothing and never triggers a second load`() = runBlocking {
        val take = TakeRecognizer(); val loads = AtomicInteger()
        take.preload(key) { loads.incrementAndGet(); Fake() }
        assertNotNull(take.get(key))      // the load has run once before the other keys ask
        assertNull(take.get(key.copy(language = "ta"))); assertNull(take.get(key.copy(dictionaryHash = "d2"))); assertNull(take.get(key.copy(model = "other")))
        assertEquals(1, loads.get())
        take.close()
    }

    @Test fun `closing during a load closes the recognizer when the load finishes`() {
        val take = TakeRecognizer(); val release = CountDownLatch(1); val entered = CountDownLatch(1); val made = Fake(); val finished = CountDownLatch(1)
        take.preload(key) { entered.countDown(); release.await(HANG_SECONDS * 2, TimeUnit.SECONDS); finished.countDown(); made }
        assertTrue(entered.await(HANG_SECONDS, TimeUnit.SECONDS))
        take.close()
        assertFalse(made.closed)
        release.countDown(); assertTrue(finished.await(HANG_SECONDS, TimeUnit.SECONDS))
        val deadline = System.nanoTime() + HANG_NANOS
        while (!made.closed && System.nanoTime() < deadline) Thread.sleep(10)
        assertTrue("closed as soon as the load finished", made.closed)
        assertNull(runBlocking { take.get(key) })
    }

    private fun await(what: String, check: () -> Boolean) {
        val end = System.nanoTime() + HANG_NANOS
        while (!check() && System.nanoTime() < end) Thread.sleep(10)
        assertTrue(what, check())
    }

    @Test fun `closing a loaded recognizer releases it, is repeatable, and later calls do nothing`() = runBlocking {
        val take = TakeRecognizer(); val loads = AtomicInteger(); val made = Fake()
        take.preload(key) { loads.incrementAndGet(); made }
        assertSame(made, take.get(key))
        take.close(); take.close()
        await("closed in the background") { made.closed }
        assertNull(take.get(key)); assertFalse(take.started)
        take.preload(key) { loads.incrementAndGet(); Fake() }
        assertEquals("no load after the take ended", 1, loads.get())
    }

    @Test fun `a load that fails leaves the piece to load its own`() = runBlocking {
        val take = TakeRecognizer()
        take.preload(key) { throw IllegalStateException("native error") }
        assertNull(take.get(key)); take.close()
    }

    @Test fun `the key never prints the dictionary and a different dictionary gives a different key`() {
        assertFalse(key.toString().contains("d1"))
        assertNotEquals(key, key.copy(dictionaryHash = "d2"))
    }

    // ---- review fixes ---------------------------------------------------------------------------------------------------------------
    private class Counting : AutoCloseable {
        companion object { val live = AtomicInteger(); val peak = AtomicInteger(); fun reset() { live.set(0); peak.set(0) } }
        init { peak.updateAndGet { maxOf(it, live.incrementAndGet()) } }
        @Volatile var closed = false
        override fun close() { if (!closed) { closed = true; live.decrementAndGet() } }
    }

    @Test fun `close returns at once even when the native close blocks, and the close still happens`() = runBlocking {
        val gate = CountDownLatch(1); val entered = CountDownLatch(1)
        val blocking = object : AutoCloseable { @Volatile var closed = false; override fun close() { entered.countDown(); gate.await(HANG_SECONDS * 2, TimeUnit.SECONDS); closed = true } }
        val take = TakeRecognizer(); take.preload(key) { blocking }; assertNotNull(take.get(key))
        take.close()
        // If close() had run the native close on this thread it would still be blocked on the gate, and entered would be set with closed already true.
        assertTrue(entered.await(HANG_SECONDS, TimeUnit.SECONDS)); assertFalse("close() waited for the native close", blocking.closed)
        gate.countDown(); await("the blocked close finished") { blocking.closed }
    }

    @Test fun `start and cancel in quick succession never run two loads at once, and a load for a cancelled take never starts`() {
        val gate = CountDownLatch(1); val entered = CountDownLatch(1)
        val calls = AtomicInteger(); val running = AtomicInteger(); val maxRunning = AtomicInteger()
        fun slow(): () -> AutoCloseable? = { calls.incrementAndGet(); entered.countDown(); maxRunning.updateAndGet { maxOf(it, running.incrementAndGet()) }
            gate.await(HANG_SECONDS * 2, TimeUnit.SECONDS); running.decrementAndGet(); Fake() }
        val holders = (1..5).map { TakeRecognizer() }
        holders[0].preload(key, loader = slow()); assertTrue(entered.await(HANG_SECONDS, TimeUnit.SECONDS))
        // Takes 2 to 4 start and are cancelled while the first load still holds the one load thread; take 5 stays open.
        holders[0].close()
        (1..3).forEach { holders[it].preload(key, loader = slow()); holders[it].close() }
        holders[4].preload(key, loader = slow())
        // The shared load thread runs jobs in the order they were queued. This marker runs after every job queued above, so no sleep is needed.
        val drained = CountDownLatch(1)
        kotlinx.coroutines.CoroutineScope(TakeRecognizer.LOAD_THREAD).launch { drained.countDown() }
        // The one load thread is blocked inside the first load, so nothing else can have called the loader yet.
        assertEquals("the open take's load is queued behind the running one", 1, calls.get())
        gate.countDown()
        assertTrue("the queue drained", drained.await(HANG_SECONDS, TimeUnit.SECONDS))
        await("the last open take loads") { calls.get() == 2 && running.get() == 0 }
        assertEquals("only the load already running and the open take's load called the loader", 2, calls.get())
        assertEquals(1, maxRunning.get())
        holders.forEach { it.close() }
    }

    @Test fun `a request for another key releases the held recognizer first, so only one model is ever in memory`() = runBlocking {
        Counting.reset()
        val take = TakeRecognizer(); take.preload(key) { Counting() }
        assertNull(take.get(key.copy(model = "second phone step")))        // the second step's own load follows only after the first is released
        assertEquals(0, Counting.live.get())
        val own = Counting()
        assertEquals("peak never above one model", 1, Counting.peak.get())
        own.close(); assertNull(take.get(key)); assertFalse(take.started)
    }

    @Test fun `a request for another key waits for a load that is still running and then releases it`() {
        Counting.reset()
        val gate = CountDownLatch(1); val entered = CountDownLatch(1)
        val take = TakeRecognizer(); take.preload(key) { entered.countDown(); gate.await(HANG_SECONDS * 2, TimeUnit.SECONDS); Counting() }
        assertTrue(entered.await(HANG_SECONDS, TimeUnit.SECONDS))
        var result: AutoCloseable? = Fake(); val back = CountDownLatch(1)
        Thread { result = runBlocking { take.get(key.copy(language = "ta")) }; back.countDown() }.start()
        assertFalse(back.await(300, TimeUnit.MILLISECONDS)); gate.countDown()
        assertTrue(back.await(HANG_SECONDS, TimeUnit.SECONDS)); assertNull(result)
        assertEquals(0, Counting.live.get()); assertEquals(1, Counting.peak.get())
    }

    @Test fun `the count goes up with a preload, down only after the native close returns, and back to zero on every path`() {
        val gate = CountDownLatch(1); val entered = CountDownLatch(1)
        val slowClose = object : AutoCloseable { override fun close() { entered.countDown(); gate.await(HANG_SECONDS * 2, TimeUnit.SECONDS) } }
        val take = TakeRecognizer(); take.preload(key) { slowClose }
        assertEquals(1, TakeRecognizer.alive.get()); runBlocking { take.get(key) }
        take.close(); assertTrue(entered.await(HANG_SECONDS, TimeUnit.SECONDS))
        assertEquals("still counted while the native close runs", 1, TakeRecognizer.alive.get())
        gate.countDown(); await("counted down after the close returned") { TakeRecognizer.alive.get() == 0 }
        // A failed load, a load that returns nothing, and a load that finishes after the take ended.
        TakeRecognizer().also { it.preload(key) { throw IllegalStateException("native") } }; await("failed load") { TakeRecognizer.alive.get() == 0 }
        TakeRecognizer().also { it.preload(key) { null } }; await("empty load") { TakeRecognizer.alive.get() == 0 }
        val release = CountDownLatch(1); val inLoad = CountDownLatch(1); val late = Fake()
        val ended = TakeRecognizer(); ended.preload(key) { inLoad.countDown(); release.await(HANG_SECONDS * 2, TimeUnit.SECONDS); late }
        assertTrue(inLoad.await(HANG_SECONDS, TimeUnit.SECONDS)); ended.close(); assertEquals(1, TakeRecognizer.alive.get())
        release.countDown(); await("late result closed and counted down") { TakeRecognizer.alive.get() == 0 && late.closed }
    }

    @Test fun `a load skipped because its take already ended is counted down without calling the loader`() {
        val busy = CountDownLatch(1); val release = CountDownLatch(1); val calls = AtomicInteger()
        kotlinx.coroutines.CoroutineScope(TakeRecognizer.LOAD_THREAD).launch { busy.countDown(); release.await(HANG_SECONDS * 2, TimeUnit.SECONDS) }
        assertTrue(busy.await(HANG_SECONDS, TimeUnit.SECONDS))
        val queued = TakeRecognizer(); queued.preload(key) { calls.incrementAndGet(); Fake() }
        assertEquals(1, TakeRecognizer.alive.get()); queued.close()
        release.countDown(); await("skipped load counted down") { TakeRecognizer.alive.get() == 0 }
        assertEquals(0, calls.get())
    }
}

/** onphone-speed S2a with the language toggle: the key keeps the language only for a model that reads it. */
@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [35])
class RecognizerKeyLanguageTest {
    private val c get() = org.robolectric.RuntimeEnvironment.getApplication()

    @Test fun `the key ignores the language for a model that does not read it`() {
        for (archive in listOf(ModelFixtures.PARAKEET_110M, ModelFixtures.PARAKEET_06B, ModelFixtures.INDIC_TA, ModelFixtures.WHISPER_BASE_EN)) {
            assertEquals(archive, RecognizerKey.of(c, archive, "en"), RecognizerKey.of(c, archive, "ta"))
            assertEquals(archive, "", RecognizerKey.of(c, archive, "ta").language)
        }
    }

    @Test fun `the key keeps the language for multilingual Whisper`() {
        val en = RecognizerKey.of(c, ModelFixtures.WHISPER_BASE, "en"); val ta = RecognizerKey.of(c, ModelFixtures.WHISPER_BASE, "ta")
        assertNotEquals(en, ta); assertEquals("ta", ta.language)
    }

    @Test fun `the key still follows the model and the dictionary`() {
        assertNotEquals(RecognizerKey.of(c, ModelFixtures.PARAKEET_06B, "en"), RecognizerKey.of(c, ModelFixtures.PARAKEET_110M, "en"))
        val before = RecognizerKey.of(c, ModelFixtures.PARAKEET_06B, "en")
        c.appPrefs().edit().putString(Dictionary.PREF_KEY, "Kubernetes").commit()
        assertNotEquals(before, RecognizerKey.of(c, ModelFixtures.PARAKEET_06B, "en"))
    }

    @Test fun `an unknown model keeps no language`() {
        assertEquals("", RecognizerKey.of(c, "no-such-model", "ta").language)
    }

    @Test fun `heldKey reports the load of the take and nothing after it ends`() {
        val take = TakeRecognizer(); val key = RecognizerKey("m", "", "d")
        assertNull(take.heldKey)
        take.preload(key) { AutoCloseable {} }
        assertEquals(key, take.heldKey)
        take.closeNow()
        assertNull(take.heldKey)
    }
}

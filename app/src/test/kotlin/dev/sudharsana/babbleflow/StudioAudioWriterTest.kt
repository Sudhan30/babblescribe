package dev.sudharsana.babbleflow

import android.Manifest
import androidx.test.core.app.ApplicationProvider
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.KeyGenerator
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAudioRecord
import org.robolectric.shadows.ShadowStatFs

/**
 * The thread that reads the microphone must not run the store writes (Keystore encryption, fsync, manifest rewrite): while it does, the
 * phone's small microphone buffer overflows and audio is dropped without a sign. Finished segments go to one writer thread instead.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class StudioAudioWriterTest {
    private val app = ApplicationProvider.getApplicationContext<android.app.Application>()
    private val rate = 48000
    private val segmentBytes = rate * 2 * 5

    /** A cipher that sleeps on every encrypt and can be told to fail the write of one audio part. */
    private class SlowCipher : HistoryCipher {
        private val inner = AesHistoryCipher { KeyGenerator.getInstance("AES").apply { init(256) }.generateKey() }
        @Volatile var delayMs = 0L
        @Volatile var failPart: String? = null
        @Volatile var failuresLeft = 0
        @Volatile var failure: IOException = IOException("write failed: ENOSPC (No space left on device)")
        /** When set, the first write of this audio part throws an [OutOfMemoryError] (an [Error], not an exception) once. */
        @Volatile var errorPart: String? = null
        /** When set, the write of this audio part stops in [entered] until [release] is counted down: one write held in progress. */
        @Volatile var holdPart: String? = null
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val encrypts = AtomicInteger()
        /** The associated data of every encrypt, so a test can tell which take and which part each write was for. */
        val written = java.util.concurrent.CopyOnWriteArrayList<String>()
        val failed = CountDownLatch(1)
        @Volatile var failedPlaintext: ByteArray? = null
        override fun encrypt(bytes: ByteArray, aad: ByteArray): ByteArray {
            encrypts.incrementAndGet()
            written.add(aad.decodeToString())
            if (delayMs > 0) Thread.sleep(delayMs)
            val hold = holdPart
            if (hold != null && aad.decodeToString().endsWith(":$hold")) {
                entered.countDown()
                check(release.await(30, TimeUnit.SECONDS)) { "the held write was never released" }
            }
            val error = errorPart
            if (error != null && aad.decodeToString().endsWith(":$error")) { errorPart = null; failed.countDown(); throw OutOfMemoryError("test: no memory for the ciphertext") }
            val part = failPart
            if (part != null && aad.decodeToString().endsWith(":$part") && failuresLeft != 0) {
                if (failuresLeft > 0) failuresLeft--
                failed.countDown()
                failedPlaintext = bytes
                throw failure
            }
            return inner.encrypt(bytes, aad)
        }
        override fun decrypt(bytes: ByteArray, aad: ByteArray) = inner.decrypt(bytes, aad)
    }

    /** Hands out [total] bytes of a known pattern as fast as it is asked, then reports that the last byte was read and returns nothing more. */
    private class Mic(private val total: Int) : ShadowAudioRecord.AudioRecordSource {
        val sent = ByteArrayOutputStream()
        val exhausted = CountDownLatch(1)
        @Volatile var onRead: (Int) -> Unit = {}
        private var reads = 0
        override fun readInByteArray(b: ByteArray, off: Int, len: Int, blocking: Boolean): Int {
            val left = total - sent.size()
            if (left <= 0) { exhausted.countDown(); Thread.sleep(5); return 0 }
            onRead(reads++)
            val n = minOf(len, left) and 1.inv()
            val position = sent.size()
            for (i in 0 until n) b[off + i] = ((position + i) * 7 + ((position + i) shr 8)).toByte()
            sent.write(b, off, n)
            return n
        }
    }

    private val cipher = SlowCipher()
    private lateinit var store: VoiceRecordingStore
    private val id = "take-writer-test"

    @Before fun setUp() {
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        val library = File(app.noBackupFilesDir, "voice-library").apply { mkdirs() }
        roomFor(app.noBackupFilesDir, library)
        store = VoiceRecordingStore.createForTest(library, cipher)
    }

    /** Everything a test started, so a failing test cannot leave the microphone, a thread or a held write behind for the next one. */
    private val started = java.util.concurrent.CopyOnWriteArrayList<AndroidStudioAudio>()
    private val writers = java.util.concurrent.CopyOnWriteArrayList<SegmentWriter>()
    private val recorders = java.util.concurrent.CopyOnWriteArrayList<android.media.AudioRecord>()
    /** True once the app released this recorder: the hardware is free for another app. */
    private fun released(r: android.media.AudioRecord) = r.state == android.media.AudioRecord.STATE_UNINITIALIZED

    @After fun tearDown() {
        // Let any write the cipher is holding go, then end every take and writer the test made, and wait for their threads, before the shared
        // state is reset: otherwise one failed test leaves the microphone leased and the next one fails with "Another dictation is using it".
        cipher.release.countDown()
        cipher.entered.countDown()
        started.forEach { runCatching { it.cancel() } }
        writers.forEach { runCatching { it.abandon(); it.finish() } }
        val clean = noCaptureThreads()
        ShadowAudioRecord.clearSource()
        ShadowStatFs.reset()
        VoiceRecordingStore.resetForTest()
        assertTrue("a capture or writer thread outlived the test", clean)
        assertFalse("the microphone is still leased after the test", RecordingLease.held())
    }

    private fun writer(
        capacity: Int = SegmentWriter.QUEUE_SEGMENTS,
        failureOf: (Throwable) -> Exception = SegmentWriter.Companion::asFailure,
        keepWith: (MutableList<ByteArray>, ByteArray) -> Unit = { list, bytes -> list.add(bytes) },
    ) = SegmentWriter(store, id, capacity, failureOf, keepWith).also { writers.add(it) }

    /** Waits until the capture thread is inside [SegmentWriter.finish]: the reader is done and the take is only waiting for its writes. */
    private fun awaitWaitingForWriter() {
        val deadline = System.currentTimeMillis() + 15_000
        while (System.currentTimeMillis() < deadline) {
            val waiting = threads("babblescribe-microphone").any { t -> t.stackTrace.any { it.className.endsWith("SegmentWriter") && it.methodName == "finish" } }
            if (waiting) return
            Thread.sleep(10)
        }
        throw AssertionError("the capture thread never started waiting for the writer")
    }
    private fun awaitLeaseFree() {
        val deadline = System.currentTimeMillis() + 15_000
        // Spins instead of sleeping: the caller checks what the take left behind the moment the lease is free, so it must not notice late.
        while (RecordingLease.held() && System.currentTimeMillis() < deadline) Thread.onSpinWait()
        assertFalse("the lease is free", RecordingLease.held())
    }

    private fun roomFor(vararg dirs: File) { dirs.forEach { ShadowStatFs.registerStats(it.path, 1_000_000, 900_000, 800_000) } }
    private fun lowRoom() { ShadowStatFs.registerStats(store.root.path, 1_000_000, 900_000, 100) }
    private fun storedParts() = File(store.root, id).listFiles().orEmpty().count { it.name.startsWith("audio-") && !it.name.endsWith(".tmp") }
    private fun threads(name: String) = Thread.getAllStackTraces().keys.filter { it.isAlive && it.name == name }
    private fun noCaptureThreads(): Boolean {
        val deadline = System.currentTimeMillis() + 15_000
        while (System.currentTimeMillis() < deadline) {
            if (threads("babblescribe-microphone").isEmpty() && threads("babblescribe-microphone-writer").isEmpty()) return true
            Thread.sleep(20)
        }
        return false
    }

    /** Starts a take on a [Mic] with [total] bytes. Every outcome lands in [outcomes]: a [CapturedAudio] or an error string. */
    private fun record(total: Int, outcomes: LinkedBlockingQueue<Any>, mic: Mic = Mic(total)): Pair<AndroidStudioAudio, Mic> {
        // The provider sees every AudioRecord the app really opens, so a test can ask whether the microphone was handed back.
        ShadowAudioRecord.setSourceProvider { opened -> recorders.add(opened); mic }
        val audio = AndroidStudioAudio(app).apply { configure(id, true) }
        started.add(audio)
        audio.start({ _, _ -> }, { outcomes.add(it) }, { outcomes.add(it) })
        return audio to mic
    }

    private fun storedPcm(done: CapturedAudio): ByteArray = ByteArrayOutputStream().also { out -> store.pcm(done.recording!!).forEach { out.write(it) } }.toByteArray()

    @Test fun `a slow store never holds up the microphone and every frame arrives in order`() {
        val total = 3 * segmentBytes + 16_384
        val outcomes = LinkedBlockingQueue<Any>()
        cipher.holdPart = "audio-0"   // the first part's write stops half way until released
        val (audio, mic) = record(total, outcomes)
        try {
            awaitTrue("the microphone was read to the end", seen = { "${mic.sent.size()} of $total bytes read, ${cipher.written.size} writes begun" }) { mic.exhausted.count == 0L }
            // The first write is held in progress and never ends until the test lets it go. If the reader stored the segments itself it would be
            // stuck in that write and could not have reached the end of the microphone. No clock decides this: the write is held, not slow.
            awaitTrue("the first write is in progress", seen = { cipher.written.toList() }) { cipher.entered.count == 0L }
            assertEquals("nothing is stored while the first write is held", 0, storedParts())
            cipher.release.countDown()
        } finally { audio.stop() }
        val done = outcomes.poll(60, TimeUnit.SECONDS) as CapturedAudio
        val record = done.recording!!
        assertEquals("saved", record.status)
        assertEquals("", record.message)
        assertEquals(4, record.chunks)   // 3 full 5 second segments and the tail
        assertEquals(total / 2L, record.frames)
        assertTrue("every byte that was read is stored, in the order it was read", mic.sent.toByteArray().contentEquals(storedPcm(done)))
        assertTrue(outcomes.isEmpty())
        assertTrue("no capture thread is left running", noCaptureThreads())
        assertFalse(RecordingLease.held())
    }

    @Test fun `the microphone buffer holds about one second of audio and never less than the phone asks for`() {
        assertEquals(96_000, AndroidStudioAudio.bufferBytes(minimum = 3_840, rate = 48000))
        assertEquals(32_000, AndroidStudioAudio.bufferBytes(minimum = 3_840, rate = 16000))
        assertEquals(200_000, AndroidStudioAudio.bufferBytes(minimum = 200_000, rate = 16000))
    }

    @Test fun `the recorder is opened with the one second buffer, not the phone's minimum`() {
        val opened = LinkedBlockingQueue<Int>()
        val mic = Mic(2_048)
        // The provider is handed the AudioRecord the app really built; its constructor stored the buffer size it was given.
        ShadowAudioRecord.setSourceProvider { record ->
            val field = android.media.AudioRecord::class.java.getDeclaredField("mNativeBufferSizeInBytes").apply { isAccessible = true }
            opened.add(field.getInt(record))
            mic
        }
        val outcomes = LinkedBlockingQueue<Any>()
        val audio = AndroidStudioAudio(app).apply { configure(id, true) }
        started.add(audio)
        audio.start({ _, _ -> }, { outcomes.add(it) }, { outcomes.add(it) })
        assertTrue(mic.exhausted.await(30, TimeUnit.SECONDS))
        audio.stop()
        val minimum = android.media.AudioRecord.getMinBufferSize(rate, android.media.AudioFormat.CHANNEL_IN_MONO, android.media.AudioFormat.ENCODING_PCM_16BIT)
        val size = opened.poll(5, TimeUnit.SECONDS)
        assertTrue("the recorder was opened", size != null)
        assertTrue("the test needs a minimum below one second, got $minimum", minimum in 1 until rate * 2)
        assertEquals(AndroidStudioAudio.bufferBytes(minimum, rate), size)
        assertEquals(rate * 2, size)
        assertTrue(outcomes.poll(60, TimeUnit.SECONDS) is CapturedAudio)
    }

    /** Hands [count] numbered segments of a known pattern to [writer] and returns them, each as handed over (the writer owns and may wipe the copy). */
    private fun pattern(count: Int) = List(count) { n -> ByteArray(segmentBytes) { (n * 31 + it + 1).toByte() } }
    private fun wiped(b: ByteArray) = b.all { it == 0.toByte() }
    private fun whole(parts: List<ByteArray>) = parts.fold(ByteArray(0)) { a, b -> a + b }

    @Test fun `a failure that cannot even be built still keeps the segment and everything after it in order`() {
        val originals = pattern(5)
        val handed = originals.map { it.copyOf() }
        store.create(id, rate)
        cipher.errorPart = "audio-1"   // the second segment's write runs out of memory
        val building = AtomicInteger()
        // Building the failure runs out of memory as well, every time: the segment in hand must already be kept when that happens.
        val writer = writer(capacity = 2, failureOf = { building.incrementAndGet(); throw OutOfMemoryError("test: no memory for the failure") }).also { it.start() }
        writer.submit(handed[0]); writer.submit(handed[1])
        assertTrue("the write ran out of memory", cipher.failed.await(30, TimeUnit.SECONDS))
        handed.drop(2).forEach { writer.submit(it) }
        writer.finish()
        assertTrue("the failure was being built when memory ran out", building.get() >= 1)
        assertTrue("the reader is still told the write failed", writer.error != null)
        // Everything is either stored (and wiped) or kept in unsaved, and nothing is both or neither.
        val kept = writer.unsaved
        assertEquals("the stored segments are an unbroken start of the take", handed.takeWhile { wiped(it) }.size, handed.size - kept.size)
        assertTrue("the unwiped segments are exactly the unsaved ones, in order", handed.filterNot { wiped(it) }.zip(kept).all { (a, b) -> a === b } && kept.size == handed.count { !wiped(it) })
        assertTrue("the segment whose write failed is kept intact", kept.isNotEmpty() && kept[0] === handed[1] && kept[0].contentEquals(originals[1]))
        // The owner of the take stores what is unsaved and wipes it, as the capture thread does.
        kept.forEach { store.append(id, it); it.fill(0) }
        assertTrue("nothing is left unwiped", handed.all { wiped(it) })
        val stored = ByteArrayOutputStream().also { out -> store.pcm(store.get(id)).forEach { out.write(it) } }.toByteArray()
        assertTrue("the stored audio is everything that was read, in order", stored.contentEquals(whole(originals)))
    }

    @Test fun `a segment that cannot be kept the first time is kept by the backstop, and nothing is lost or left unwiped`() {
        val originals = pattern(5)
        val handed = originals.map { it.copyOf() }
        store.create(id, rate)
        cipher.errorPart = "audio-1"   // the second segment's write runs out of memory, so that segment has to be kept
        val keepFailed = java.util.concurrent.atomic.AtomicBoolean(false)
        // Keeping runs out of memory once, the first time: the segment must stay in hand and be kept by the thread's last resort.
        val writer = writer(capacity = 2, keepWith = { list, bytes ->
            if (keepFailed.compareAndSet(false, true)) throw OutOfMemoryError("test: no memory to keep the segment")
            list.add(bytes)
        }).also { it.start() }
        writer.submit(handed[0]); writer.submit(handed[1])
        assertTrue("the write ran out of memory", cipher.failed.await(30, TimeUnit.SECONDS))
        handed.drop(2).forEach { writer.submit(it) }
        writer.finish()
        assertTrue("keeping failed once", keepFailed.get())
        assertTrue("the reader is told the take failed", writer.error != null)
        val kept = writer.unsaved
        // Stored plus unsaved is the whole take, in order: stored is an unbroken start, the rest is kept, each segment exactly once.
        val storedCount = handed.takeWhile { wiped(it) }.size
        assertEquals("the first segment was stored", 1, storedCount)
        assertEquals("every other segment is kept", handed.size - storedCount, kept.size)
        assertTrue("kept in the order they were handed over, none twice", kept.zip(handed.drop(storedCount)).all { (a, b) -> a === b })
        assertTrue("the segment whose write failed is kept intact", kept[0].contentEquals(originals[1]))
        assertTrue("the kept segments are untouched", kept.indices.all { kept[it].contentEquals(originals[storedCount + it]) })
        kept.forEach { store.append(id, it); it.fill(0) }
        assertTrue("nothing is left unwiped", handed.all { wiped(it) })
        val stored = ByteArrayOutputStream().also { out -> store.pcm(store.get(id)).forEach { out.write(it) } }.toByteArray()
        assertTrue("the stored audio is everything that was read, in order", stored.contentEquals(whole(originals)))
    }

    @Test fun `a writer that is gone keeps what is still queued ahead of the next segment`() {
        val originals = pattern(3)
        val handed = originals.map { it.copyOf() }
        store.create(id, rate)
        // A writer that was never started has no live thread, like one that died: the first two segments fit the queue, the third finds it full.
        val writer = writer(capacity = 2)
        handed.forEach { writer.submit(it) }
        writer.finish()
        assertEquals("every segment is kept", 3, writer.unsaved.size)
        assertTrue("in the order they were handed over", writer.unsaved.zip(handed).all { (a, b) -> a === b })
        assertTrue("none was wiped", handed.none { wiped(it) })
        assertNull(writer.error)
    }

    @Test fun `finish keeps a segment that was queued and never written`() {
        val original = pattern(1)[0]
        val handed = original.copyOf()
        store.create(id, rate)
        // Never started, so there is no thread to write it and nothing for submit to drain: the segment fits the queue and submit returns.
        val writer = writer(capacity = 2)
        writer.submit(handed)
        writer.finish()
        assertEquals("the queued segment is kept", 1, writer.unsaved.size)
        assertTrue("it is the segment that was handed over, intact", writer.unsaved[0] === handed && handed.contentEquals(original))
        assertNull(writer.error)
    }

    @Test fun `a write that fails once is retried and the take ends interrupted with the kept audio message`() {
        // Room for the segment in hand and a full queue beyond the failed write: the reader cannot run out of microphone before it sees the error.
        val total = (2 + SegmentWriter.QUEUE_SEGMENTS + 2) * segmentBytes
        cipher.failPart = "audio-1"; cipher.failuresLeft = 1
        val outcomes = LinkedBlockingQueue<Any>()
        val mic = Mic(total)
        // Hold the microphone back until the writer has hit the failure, so the reader is still mid take when it learns of it.
        mic.onRead = { if (it == 130) assertTrue(cipher.failed.await(20, TimeUnit.SECONDS)) }
        val (audio, _) = record(total, outcomes, mic)
        val done = outcomes.poll(60, TimeUnit.SECONDS) as CapturedAudio
        audio.stop()
        val record = done.recording!!
        assertEquals("interrupted", record.status)
        assertEquals(Problems.LOW_STORAGE_DURING, record.message)
        // The take ended early, at the failed write, and everything that had been read is stored.
        assertTrue(record.frames * 2 < total)
        assertTrue(mic.sent.toByteArray().contentEquals(storedPcm(done)))
        assertTrue(noCaptureThreads())
        assertFalse(RecordingLease.held())
    }

    @Test fun `a write that keeps failing ends in the save failed message and the stored audio stays`() {
        cipher.failPart = "audio-1"; cipher.failuresLeft = -1
        val outcomes = LinkedBlockingQueue<Any>()
        val (audio, _) = record(3 * segmentBytes, outcomes)
        val outcome = outcomes.poll(60, TimeUnit.SECONDS)
        audio.stop()
        assertEquals(Problems.lowStorageSave(true), outcome)
        assertTrue("the first segment is still in the library", File(File(store.root, id), "audio-0").isFile)
        assertTrue(noCaptureThreads())
        assertFalse(RecordingLease.held())
    }

    @Test fun `low storage noticed by the reader still stores everything read before it`() {
        val total = 3 * segmentBytes
        val outcomes = LinkedBlockingQueue<Any>()
        val mic = Mic(total)
        mic.onRead = { if (it == 80) lowRoom() }   // after the first segment was handed to the writer
        cipher.delayMs = 100
        val (audio, _) = record(total, outcomes, mic)
        val done = outcomes.poll(60, TimeUnit.SECONDS) as CapturedAudio
        audio.stop()
        val record = done.recording!!
        assertEquals("interrupted", record.status)
        assertEquals(Problems.LOW_STORAGE_DURING, record.message)
        val stored = storedPcm(done)
        val sent = mic.sent.toByteArray()
        assertTrue(record.chunks >= 2)
        assertTrue("the stored audio is the start of what was read, only the read that noticed is left out", stored.size >= sent.size - 8192 && stored.contentEquals(sent.copyOf(stored.size)))
        assertTrue(noCaptureThreads())
    }

    /** Starts a take with [takeId] on an instance a test already made, as the personal voice screen does when it reuses one. Every outcome lands in [outcomes]. */
    private fun startAgain(audio: AndroidStudioAudio, takeId: String, mic: Mic, outcomes: LinkedBlockingQueue<Any>, save: Boolean = true) {
        ShadowAudioRecord.setSourceProvider { opened -> recorders.add(opened); mic }
        audio.configure(takeId, save)
        audio.start({ _, _ -> }, { outcomes.add(it) }, { outcomes.add(it) })
    }

    /**
     * Starts the next take on another thread: opening it takes the store's lock, which the old take's held write has, so the call waits until
     * the test lets that write go. What the test needs from the start is that the second take got the lease while the old write was still held.
     */
    private fun startAsync(audio: AndroidStudioAudio, takeId: String, mic: Mic, outcomes: LinkedBlockingQueue<Any>): Pair<Thread, LinkedBlockingQueue<Throwable>> {
        val failures = LinkedBlockingQueue<Throwable>()
        val helper = Thread({ try { startAgain(audio, takeId, mic, outcomes) } catch (t: Throwable) { failures.add(t) } }, "test-start").apply { isDaemon = true; start() }
        return helper to failures
    }
    private fun awaitLeaseHeld(failures: LinkedBlockingQueue<Throwable>) {
        val deadline = System.currentTimeMillis() + 15_000
        while (!RecordingLease.held() && failures.isEmpty() && System.currentTimeMillis() < deadline) Thread.onSpinWait()
        assertTrue("the second take could not start: ${failures.peek()}", failures.isEmpty())
        assertTrue("the second take holds the lease", RecordingLease.held())
    }

    @Test fun `cancel with segments still queued gives the microphone and the lease back at once, then leaves no thread and no recording`() {
        val total = 3 * segmentBytes
        val outcomes = LinkedBlockingQueue<Any>()
        cipher.holdPart = "audio-0"   // the first write stops half way, so exactly one write is in progress and two segments wait behind it
        val (audio, mic) = record(total, outcomes)
        assertTrue(mic.exhausted.await(30, TimeUnit.SECONDS))
        assertTrue("the first write is in progress", cipher.entered.await(30, TimeUnit.SECONDS))
        val before = cipher.encrypts.get()
        audio.cancel()
        awaitWaitingForWriter()
        // The lease covers the microphone, not the store writes: the old take's writer may still be finishing while a new take records.
        assertFalse("the lease is free while the old take's write is still in progress", RecordingLease.held())
        assertTrue("the write is still held", cipher.release.count == 1L)
        assertTrue("the microphone is released although the write is still going", recorders.isNotEmpty() && recorders.all { released(it) })
        cipher.release.countDown()
        assertTrue("no capture thread is left running", noCaptureThreads())
        assertTrue("the take is deleted: ${store.ids()}", store.ids().isEmpty())
        assertFalse("the take's folder is gone", File(store.root, id).exists())
        assertNull("a cancelled take reports nothing", outcomes.poll(300, TimeUnit.MILLISECONDS))
        // Queued segments are dropped, not written: only the manifest update of the write in progress may follow (1 encrypt), not two more segments (4).
        assertTrue("the queued segments were still written: ${cipher.encrypts.get() - before} encrypts after cancel", cipher.encrypts.get() - before <= 2)
        // A second take works, and is stored whole.
        cipher.holdPart = null
        val second = LinkedBlockingQueue<Any>()
        val (again, secondMic) = record(4_096, second)
        assertTrue(secondMic.exhausted.await(30, TimeUnit.SECONDS))
        again.stop()
        val done = second.poll(60, TimeUnit.SECONDS) as CapturedAudio
        assertEquals("saved", done.recording!!.status)
        assertTrue(secondMic.sent.toByteArray().contentEquals(storedPcm(done)))
        assertTrue(noCaptureThreads())
        assertFalse(RecordingLease.held())
    }

    @Test fun `stopping while a write is in progress frees the microphone and the lease and reports only when every segment is stored`() {
        val total = 2 * segmentBytes + 4_096
        val outcomes = LinkedBlockingQueue<Any>()
        cipher.holdPart = "audio-0"
        val (audio, mic) = record(total, outcomes)
        assertTrue(mic.exhausted.await(30, TimeUnit.SECONDS))
        assertTrue("the first write is in progress", cipher.entered.await(30, TimeUnit.SECONDS))
        audio.stop()
        awaitWaitingForWriter()
        // As on main, where the lease was given back before the last write: the hardware and the lease are free while the disk catches up.
        assertFalse("the lease is free while the take's writes go on", RecordingLease.held())
        assertTrue("the microphone is released while a write is still in progress (${recorders.map { it.state }})", recorders.isNotEmpty() && recorders.all { released(it) })
        assertNull("nothing is reported before the writes are done", outcomes.poll(200, TimeUnit.MILLISECONDS))
        cipher.release.countDown()
        val done = outcomes.poll(60, TimeUnit.SECONDS) as CapturedAudio
        assertEquals("saved", done.recording!!.status)
        assertTrue(mic.sent.toByteArray().contentEquals(storedPcm(done)))
        assertTrue(noCaptureThreads())
        assertFalse(RecordingLease.held())
    }

    @Test fun `stop, cancel, then record again at once starts a whole second take while the first take's writer is still finishing`() {
        val first = LinkedBlockingQueue<Any>()
        val secondOutcomes = LinkedBlockingQueue<Any>()
        cipher.holdPart = "audio-0"   // the first take's first write is held in progress; two more segments wait behind it
        val (audio, mic) = record(3 * segmentBytes, first)
        assertTrue(mic.exhausted.await(30, TimeUnit.SECONDS))
        assertTrue("the first take's write is in progress", cipher.entered.await(30, TimeUnit.SECONDS))
        cipher.holdPart = null   // the held write stays held; the second take's writes are not held
        audio.stop()
        awaitWaitingForWriter()
        audio.cancel()           // a cancel on this AndroidStudioAudio after Stop (the personal voice screen's consentMic being disposed, for example), while the old take's writer is still working
        val oldThreads = threads("babblescribe-microphone")
        // Record again at once, on the same instance, with the old take's write still held.
        assertFalse("the lease is free for the next take", RecordingLease.held())
        val secondMic = Mic(segmentBytes + 4_096)
        val (starter, startFailures) = startAsync(audio, "take-writer-test-second", secondMic, secondOutcomes)
        awaitLeaseHeld(startFailures)
        assertTrue("the first take's write is still held when the second one has the lease", cipher.release.count == 1L)
        assertNull("the first take reports nothing", first.poll(200, TimeUnit.MILLISECONDS))
        cipher.release.countDown()
        starter.join(30_000)
        assertTrue("the second take started: ${startFailures.peek()}", startFailures.isEmpty())
        assertTrue("the second take is recording", secondMic.exhausted.await(30, TimeUnit.SECONDS))
        audio.stop()
        val done = secondOutcomes.poll(60, TimeUnit.SECONDS)
        assertTrue("the second take saved, got $done", done is CapturedAudio)
        val second = (done as CapturedAudio).recording!!
        assertEquals("take-writer-test-second", second.id)
        assertEquals("saved", second.status)
        assertEquals("", second.message)
        assertTrue("the second take is stored whole and in order", secondMic.sent.toByteArray().contentEquals(storedPcm(done)))
        oldThreads.forEach { it.join(15_000) }
        assertTrue("no capture thread is left running", noCaptureThreads())
        // The first take ends the way a cancel leaves it: deleted, nothing reported, and its writer touched nothing of the second take.
        assertNull("the cancelled first take reports nothing", first.poll(300, TimeUnit.MILLISECONDS))
        assertTrue("only the second take is in the store: ${store.ids()}", store.ids() == listOf("take-writer-test-second"))
        assertFalse(File(store.root, id).exists())
        assertTrue("the cancel dropped the queued segments of the first take: ${cipher.written}", cipher.written.none { it.contains(":$id:audio-1") || it.contains(":$id:audio-2") })
        assertEquals("saved", store.get("take-writer-test-second").status)
        assertTrue(secondOutcomes.isEmpty())
        assertFalse(RecordingLease.held())
    }

    @Test fun `a cancel of the old take is not undone by the next take on the same instance, which does not keep its audio in the library`() {
        // A take that is not kept uses a store of its own, so starting it does not wait for the old take's held write: it can start, and set its
        // own state, before the old take has even noticed the cancel. The old take must still end deleted, and the new one must still save whole.
        val first = LinkedBlockingQueue<Any>()
        val secondOutcomes = LinkedBlockingQueue<Any>()
        roomFor(app.cacheDir.apply { mkdirs() })   // the not kept take is recorded under the cache folder
        cipher.holdPart = "audio-0"
        val (audio, mic) = record(3 * segmentBytes, first)
        assertTrue(mic.exhausted.await(30, TimeUnit.SECONDS))
        assertTrue("the first take's write is in progress", cipher.entered.await(30, TimeUnit.SECONDS))
        cipher.holdPart = null
        audio.stop()
        awaitWaitingForWriter()
        audio.cancel()
        val secondMic = Mic(4_096)
        startAgain(audio, "take-writer-test-second", secondMic, secondOutcomes, save = false)
        assertTrue("the first take's write is still held when the second one is recording", cipher.release.count == 1L)
        assertTrue(RecordingLease.held())
        assertTrue(secondMic.exhausted.await(30, TimeUnit.SECONDS))
        cipher.release.countDown()
        audio.stop()
        val done = secondOutcomes.poll(60, TimeUnit.SECONDS)
        assertTrue("the second take saved, got $done", done is CapturedAudio)
        val kept = done as CapturedAudio
        assertEquals("saved", kept.recording!!.status)
        assertTrue("the second take is whole", secondMic.sent.toByteArray().contentEquals(ByteArrayOutputStream().also { out -> kept.store!!.pcm(kept.recording).forEach { out.write(it) } }.toByteArray()))
        assertTrue(noCaptureThreads())
        assertNull("the first take, cancelled, reports nothing", first.poll(300, TimeUnit.MILLISECONDS))
        assertTrue("the first take is deleted: ${store.ids()}", store.ids().isEmpty())
        kept.dispose()
        assertFalse(RecordingLease.held())
    }

    @Test fun `two takes back to back on the same instance both save whole, the second starting while the first is still writing`() {
        val firstOutcomes = LinkedBlockingQueue<Any>()
        val secondOutcomes = LinkedBlockingQueue<Any>()
        cipher.holdPart = "audio-0"
        val (audio, mic) = record(2 * segmentBytes + 4_096, firstOutcomes)
        assertTrue(mic.exhausted.await(30, TimeUnit.SECONDS))
        assertTrue("the first take's write is in progress", cipher.entered.await(30, TimeUnit.SECONDS))
        cipher.holdPart = null
        audio.stop()
        awaitLeaseFree()   // given back with the microphone, before the take's writes are done, as on main
        val secondMic = Mic(8_192)
        val (starter, startFailures) = startAsync(audio, "take-writer-test-second", secondMic, secondOutcomes)
        awaitLeaseHeld(startFailures)
        assertNull("the first take is still writing when the second one has the lease", firstOutcomes.poll(200, TimeUnit.MILLISECONDS))
        cipher.release.countDown()
        starter.join(30_000)
        assertTrue("the second take started: ${startFailures.peek()}", startFailures.isEmpty())
        assertTrue(secondMic.exhausted.await(30, TimeUnit.SECONDS))
        val firstDone = firstOutcomes.poll(60, TimeUnit.SECONDS) as CapturedAudio
        audio.stop()
        val secondDone = secondOutcomes.poll(60, TimeUnit.SECONDS) as CapturedAudio
        assertEquals("saved", firstDone.recording!!.status)
        assertEquals(id, firstDone.recording.id)
        assertEquals("saved", secondDone.recording!!.status)
        assertEquals("take-writer-test-second", secondDone.recording.id)
        assertTrue("the first take is stored whole", mic.sent.toByteArray().contentEquals(storedPcm(firstDone)))
        assertTrue("the second take is stored whole", secondMic.sent.toByteArray().contentEquals(storedPcm(secondDone)))
        assertTrue(noCaptureThreads())
        assertFalse(RecordingLease.held())
    }

    @Test fun `a take started from the callback of the one before is never released by the old capture thread`() {
        // Only the personal voice screen (consentMic) reuses one AndroidStudioAudio; Studio builds a new one for every take. On a reused instance
        // both takes share one owner id, so the old thread's last lease release must not free the lease the new take holds.
        val outcomes = LinkedBlockingQueue<Any>()
        val firstThread = LinkedBlockingQueue<Thread>()
        val startFailure = LinkedBlockingQueue<Throwable>()
        val mic = Mic(4_096)
        ShadowAudioRecord.setSourceProvider { opened -> recorders.add(opened); mic }
        val audio = AndroidStudioAudio(app).apply { configure(id, true) }
        started.add(audio)
        audio.start({ _, _ -> }, { done ->
            outcomes.add(done)
            firstThread.add(Thread.currentThread())
            // Synchronously, inside the callback: the lease was given back just before it, so this take gets it.
            try { audio.configure("take-writer-test-second", true); audio.start({ _, _ -> }, { outcomes.add(it) }, { outcomes.add(it) }) } catch (t: Throwable) { startFailure.add(t) }
        }, { outcomes.add(it) })
        assertTrue(mic.exhausted.await(30, TimeUnit.SECONDS))
        audio.stop()
        val old = firstThread.poll(60, TimeUnit.SECONDS)
        assertTrue("the first take completed", old != null)
        assertTrue("the second take started from the callback: ${startFailure.peek()}", startFailure.isEmpty())
        old!!.join(15_000)
        assertFalse("the first capture thread has ended", old.isAlive)
        assertTrue("the second take still holds the microphone lease", RecordingLease.held())
        assertTrue("the second take is still recording", threads("babblescribe-microphone").isNotEmpty())
        audio.cancel()   // ends the second take; the teardown checks that the lease is free after it
    }

    @Test fun `an error while writing is reported like a failed write and nothing that was read is lost`() {
        // More segments than the queue holds: a writer that died on the Error would leave the reader blocked for good.
        val total = 7 * segmentBytes + 4_096
        cipher.errorPart = "audio-0"
        val outcomes = LinkedBlockingQueue<Any>()
        val (audio, mic) = record(total, outcomes)
        val outcome = outcomes.poll(60, TimeUnit.SECONDS)
        audio.stop()
        assertTrue("the take ended with a stored recording, got $outcome", outcome is CapturedAudio)
        val record = (outcome as CapturedAudio).recording!!
        assertEquals("interrupted", record.status)
        assertEquals("Microphone interrupted; the captured audio has been kept.", record.message)
        val stored = storedPcm(outcome)
        val sent = mic.sent.toByteArray()
        assertTrue("everything that was stored is the start of what was read, in order", stored.isNotEmpty() && stored.contentEquals(sent.copyOf(stored.size)))
        assertTrue("every segment that was handed over is stored", stored.size >= segmentBytes)
        assertTrue(noCaptureThreads())
        assertFalse(RecordingLease.held())
    }

    @Test fun `an error on the capture thread itself still stores everything that was read`() {
        val total = 7 * segmentBytes + 4_096
        cipher.delayMs = 100   // the writer is behind, so segments are still queued when the error comes
        val outcomes = LinkedBlockingQueue<Any>()
        val mic = Mic(total)
        mic.onRead = { if (it == 300) throw OutOfMemoryError("test: no memory on the capture thread") }   // after about five segments were handed over
        val (audio, _) = record(total, outcomes, mic)
        val outcome = outcomes.poll(60, TimeUnit.SECONDS)
        audio.stop()
        assertTrue("the take ended with a stored recording, got $outcome", outcome is CapturedAudio)
        val record = (outcome as CapturedAudio).recording!!
        assertEquals("interrupted", record.status)
        assertEquals("Microphone interrupted; the captured audio has been kept.", record.message)
        val stored = storedPcm(outcome)
        val sent = mic.sent.toByteArray()
        assertTrue("the read that failed added nothing, so five segments or more were read", sent.size > 5 * segmentBytes)
        assertTrue("every byte that was read is stored, in the order it was read", stored.contentEquals(sent))
        assertTrue(noCaptureThreads())
        assertFalse(RecordingLease.held())
    }

    @Test fun `a full queue blocks the reader and no segment is dropped`() {
        val sentSegments = List(3) { n -> ByteArray(segmentBytes) { (n * 31 + it).toByte() } }
        store.create(id, rate)
        cipher.holdPart = "audio-0"
        val writer = writer(capacity = 1).also { it.start() }
        writer.submit(sentSegments[0].copyOf())
        assertTrue("the first write is in progress", cipher.entered.await(30, TimeUnit.SECONDS))
        writer.submit(sentSegments[1].copyOf())   // fills the queue
        val third = CountDownLatch(1)
        val helper = Thread({ writer.submit(sentSegments[2].copyOf()); third.countDown() }, "test-submit").apply { isDaemon = true; start() }
        assertFalse("a full queue holds the reader back", third.await(500, TimeUnit.MILLISECONDS))
        cipher.release.countDown()
        assertTrue("the reader goes on once there is room", third.await(30, TimeUnit.SECONDS))
        helper.join(10_000)
        writer.finish()
        assertNull(writer.error)
        assertTrue(writer.unsaved.isEmpty())
        val stored = ByteArrayOutputStream().also { out -> store.pcm(store.get(id)).forEach { out.write(it) } }.toByteArray()
        assertTrue("all three segments are stored in order", stored.contentEquals(sentSegments.fold(ByteArray(0)) { a, b -> a + b }))
    }

    @Test fun `stopping with segments still queued waits for all of them`() {
        val total = 2 * segmentBytes + 4_096
        val outcomes = LinkedBlockingQueue<Any>()
        val (audio, mic) = record(total, outcomes)
        cipher.delayMs = 300
        assertTrue(mic.exhausted.await(30, TimeUnit.SECONDS))
        audio.stop()
        val done = outcomes.poll(60, TimeUnit.SECONDS) as CapturedAudio
        assertEquals("saved", done.recording!!.status)
        assertEquals(3, done.recording.chunks)
        assertTrue(mic.sent.toByteArray().contentEquals(storedPcm(done)))
        assertTrue(noCaptureThreads())
    }

    @Test fun `a take whose audio is still being stored stays live work, so nothing marks it interrupted`() {
        val total = 2 * segmentBytes + 4_096
        cipher.holdPart = "audio-0"
        val outcomes = LinkedBlockingQueue<Any>()
        val (audio, mic) = record(total, outcomes)
        assertTrue(mic.exhausted.await(30, TimeUnit.SECONDS))
        assertTrue(cipher.entered.await(30, TimeUnit.SECONDS))
        // Stop, then Cancel on the processing screen: the controller clears its session, and the take's writer is still going.
        audio.stop()
        awaitLeaseFree()
        assertTrue("the take is live work until its status is written", LiveWork.isLive(id))
        cipher.release.countDown()
        val done = outcomes.poll(60, TimeUnit.SECONDS) as CapturedAudio
        assertEquals("saved", done.recording!!.status)
        assertFalse("a stored take is no longer live by the time it is reported", LiveWork.isLive(id))
        assertTrue(noCaptureThreads())
    }

    @Test fun `a cancelled take and a take that did not start leave no live work behind`() {
        val outcomes = LinkedBlockingQueue<Any>()
        val (audio, mic) = record(segmentBytes + 4_096, outcomes)
        assertTrue(mic.exhausted.await(30, TimeUnit.SECONDS))
        audio.cancel()
        assertTrue(noCaptureThreads())
        assertFalse(LiveWork.isLive(id))
        // The same id again while its folder exists: the start fails.
        store.create(id, rate)
        val failing = AndroidStudioAudio(app).apply { configure(id, true) }
        assertTrue(runCatching { failing.start({ _, _ -> }, { outcomes.add(it) }, { outcomes.add(it) }) }.isFailure)
        assertFalse(LiveWork.isLive(id))
    }

    @Test fun `a new take starts after the one write in progress, not after everything the old take has queued`() {
        val total = 3 * segmentBytes + 4_096
        cipher.holdPart = "audio-0"
        val outcomes = LinkedBlockingQueue<Any>()
        val (audio, mic) = record(total, outcomes)
        assertTrue(mic.exhausted.await(30, TimeUnit.SECONDS))
        assertTrue(cipher.entered.await(30, TimeUnit.SECONDS))
        audio.stop()
        awaitLeaseFree()
        val next = AndroidStudioAudio(app).apply { configure("take-writer-test-next", true) }
        started.add(next)
        ShadowAudioRecord.setSourceProvider { opened -> recorders.add(opened); Mic(4_096) }
        val failure = LinkedBlockingQueue<Throwable>()
        val starter = Thread({
            try { next.start({ _, _ -> }, {}, {}) } catch (t: Throwable) { failure.add(t) }
        }, "test-start").apply { isDaemon = true; start() }
        awaitTrue("the new take's start to wait for the store", seen = { starter.state }) { starter.state == Thread.State.BLOCKED }
        // Slow from here on, so a start that waits behind the queued parts is plainly late.
        cipher.delayMs = 100
        cipher.release.countDown()
        starter.join(30_000)
        assertTrue("the new take started: ${failure.peek()}", failure.isEmpty() && !starter.isAlive)
        assertTrue(outcomes.poll(60, TimeUnit.SECONDS) is CapturedAudio)
        val order = cipher.written.map { it.substringAfter(':') }
        val started = order.indexOf("take-writer-test-next:manifest")
        val queued = order.indexOf("$id:audio-1")
        assertTrue("both were written: $order", started >= 0 && queued >= 0)
        assertTrue("the new take's start write comes before the old take's next part: $order", started < queued)
    }

    @Test fun `while a take is starting an audio write stands aside instead of competing for the store`() {
        store.create(id, rate)
        val held = CountDownLatch(1)
        val letGo = CountDownLatch(1)
        val holder = Thread({ synchronized(store) { held.countDown(); letGo.await(30, TimeUnit.SECONDS) } }, "test-holder").apply { isDaemon = true; start() }
        assertTrue(held.await(30, TimeUnit.SECONDS))
        val starter = Thread({ store.ahead { store.create("take-writer-test-next", rate) } }, "test-start").apply { isDaemon = true; start() }
        awaitTrue("the start to wait for the store", seen = { starter.state }) { starter.state == Thread.State.BLOCKED }
        val append = Thread({ store.append(id, ByteArray(64)) }, "test-append").apply { isDaemon = true; start() }
        // Sleeping, not queued on the lock: a write queued there could be given it before the start is.
        awaitTrue("the write to stand aside", seen = { append.state }) { append.state == Thread.State.TIMED_WAITING }
        letGo.countDown()
        listOf(holder, starter, append).forEach { it.join(30_000) }
        assertEquals("the write is stored once the start is done", 1, store.get(id).chunks)
    }

    @Test fun `a take that history no longer allows is never written as saved`() {
        val outcomes = LinkedBlockingQueue<Any>()
        var allowed = true
        val mic = Mic(4_096)
        ShadowAudioRecord.setSourceProvider { opened -> recorders.add(opened); mic }
        val audio = AndroidStudioAudio(app).apply { configure(id, true, keep = { allowed }) }
        started.add(audio)
        audio.start({ _, _ -> }, { outcomes.add(it) }, { outcomes.add(it) })
        assertTrue(mic.exhausted.await(30, TimeUnit.SECONDS))
        allowed = false
        audio.stop()
        val done = outcomes.poll(60, TimeUnit.SECONDS) as CapturedAudio
        assertEquals(VoiceRecording.DISCARDED, done.recording!!.status)
        assertEquals(VoiceRecording.DISCARDED, store.get(id).status)
    }

    // ---- the server's name on a new recording means a copy may exist, so only the paired server's is ever written ----
    private fun select(kind: String) {
        app.appPrefs().edit().clear().commit()
        fun mirrored(id: String, url: String, http: Boolean) = app.appPrefs().edit().putString("selected_speech_profile", id).putString("server_url", url)
            .putBoolean("server_allow_http", http).putBoolean("server_allow_no_key", true).putBoolean("server_enabled", true).commit()
        when (kind) {
            "cloud" -> mirrored("cloud", "https://api.example.com/v1", false)
            "gpu" -> mirrored("my-gpu", "http://192.168.1.5:8000/v1", true)
            else -> {
                Connections.pairServer(app, "GPU", "https://speech.example", "", false, "whisper", "auto", allowNoKey = true)
                SpeechFlows.useFirst(app, PAIRED_SERVER_ID)
            }
        }
    }
    /** One take from start to Stop; [allowed] false stands for history switched off while it ran. */
    private fun takeWith(kind: String, allowed: Boolean, configure: (AndroidStudioAudio) -> Unit = {}): VoiceRecording {
        select(kind)
        val outcomes = LinkedBlockingQueue<Any>()
        val mic = Mic(4_096)
        ShadowAudioRecord.setSourceProvider { opened -> recorders.add(opened); mic }
        val audio = AndroidStudioAudio(app).apply { configure(id, true, keep = { allowed }); configure(this) }
        started.add(audio)
        audio.start({ _, _ -> }, { outcomes.add(it) }, { outcomes.add(it) })
        assertTrue(mic.exhausted.await(30, TimeUnit.SECONDS))
        audio.stop()
        return (outcomes.poll(60, TimeUnit.SECONDS) as CapturedAudio).recording!!
    }
    private val unpaired: (VoiceRecording) -> Unit = { throw NotPairedException("unpaired") }

    @Test fun `history off during a take with a cloud service deletes it at once`() {
        assertEquals("", takeWith("cloud", allowed = false).serverUrl)
        assertTrue(DiscardedTakes.purge(store, id, unpaired))
        assertFalse(store.exists(id))
    }
    @Test fun `history off during a take with a speech server that is not paired deletes it at once`() {
        assertEquals("", takeWith("gpu", allowed = false).serverUrl)
        assertTrue(DiscardedTakes.purge(store, id, unpaired))
        assertFalse(store.exists(id))
    }
    /** Nothing is sent before sync writes the address, so a take as it ends names no server. */
    @Test fun `history off during a take with the paired server deletes it with nothing to queue`() {
        assertEquals("", takeWith("paired", allowed = false).serverUrl)
        assertTrue(DiscardedTakes.purge(store, id, { throw AssertionError("nothing was ever sent") }))
        assertFalse(store.exists(id))
    }
    @Test fun `continuing a meeting never rewrites the server already on the recording`() {
        store.create(id, 16000)
        store.modify(id) { it.copy(status = "interrupted", serverUrl = "https://library.example/v1") }
        val done = takeWith("paired", allowed = true) { it.configure(id, true, MeetingCapture(16000)) }
        assertEquals("https://library.example/v1", done.serverUrl)
    }

    @Test fun `a cancelled take that cannot be deleted is left marked`() {
        val outcomes = LinkedBlockingQueue<Any>()
        val mic = Mic(4_096)
        ShadowAudioRecord.setSourceProvider { opened -> recorders.add(opened); mic }
        val tried = CountDownLatch(1)
        val audio = AndroidStudioAudio(app, deleteRecording = { _, _ -> tried.countDown(); throw IOException("locked") }).apply { configure(id, true) }
        started.add(audio)
        audio.start({ _, _ -> }, { outcomes.add(it) }, { outcomes.add(it) })
        assertTrue(mic.exhausted.await(30, TimeUnit.SECONDS))
        audio.cancel()
        assertTrue(tried.await(30, TimeUnit.SECONDS))
        awaitTrue("the take to be marked", seen = { store.get(id).status }) { store.get(id).status == VoiceRecording.DISCARDED }
    }

    @Test fun `the copy of the last piece is wiped when its write fails`() {
        cipher.failPart = "audio-0"; cipher.failuresLeft = -1
        val outcomes = LinkedBlockingQueue<Any>()
        val (audio, mic) = record(4_096, outcomes)
        assertTrue(mic.exhausted.await(30, TimeUnit.SECONDS))
        audio.stop()
        outcomes.poll(60, TimeUnit.SECONDS)
        val failed = cipher.failedPlaintext!!
        assertEquals(4_096, failed.size)
        assertTrue("wiped", failed.all { it == 0.toByte() })
    }

    @Test fun `an Error while the capture thread is started gives back the microphone, the lease and the live mark`() {
        ShadowAudioRecord.setSourceProvider { opened -> recorders.add(opened); Mic(4_096) }
        val audio = AndroidStudioAudio(app, startThread = { throw OutOfMemoryError("no thread") }).apply { configure(id, true) }
        started.add(audio)
        assertTrue(runCatching { audio.start({ _, _ -> }, {}, {}) }.isFailure)
        assertFalse("the lease is free", RecordingLease.held())
        assertFalse("the take is not live work", LiveWork.isLive(id))
    }

    @Test fun `a take whose last save fails with history off is left marked for sync to skip`() {
        cipher.failPart = "audio-0"; cipher.failuresLeft = -1
        val outcomes = LinkedBlockingQueue<Any>()
        var allowed = true
        val mic = Mic(4_096)
        ShadowAudioRecord.setSourceProvider { opened -> recorders.add(opened); mic }
        val audio = AndroidStudioAudio(app).apply { configure(id, true, keep = { allowed }) }
        started.add(audio)
        audio.start({ _, _ -> }, { outcomes.add(it) }, { outcomes.add(it) })
        assertTrue(mic.exhausted.await(30, TimeUnit.SECONDS))
        allowed = false
        audio.stop()
        assertTrue("the save failed", outcomes.poll(60, TimeUnit.SECONDS) is String)
        assertEquals(VoiceRecording.DISCARDED, store.get(id).status)
    }
}

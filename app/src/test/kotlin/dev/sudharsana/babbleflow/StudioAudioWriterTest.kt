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
        val failed = CountDownLatch(1)
        override fun encrypt(bytes: ByteArray, aad: ByteArray): ByteArray {
            encrypts.incrementAndGet()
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

    @After fun tearDown() {
        ShadowAudioRecord.clearSource()
        ShadowStatFs.reset()
        VoiceRecordingStore.resetForTest()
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
        ShadowAudioRecord.setSource(mic)
        val audio = AndroidStudioAudio(app).apply { configure(id, true) }
        audio.start({ _, _ -> }, { outcomes.add(it) }, { outcomes.add(it) })
        return audio to mic
    }

    private fun storedPcm(done: CapturedAudio): ByteArray = ByteArrayOutputStream().also { out -> store.pcm(done.recording!!).forEach { out.write(it) } }.toByteArray()

    @Test fun `a slow store never holds up the microphone and every frame arrives in order`() {
        val total = 3 * segmentBytes + 16_384
        val outcomes = LinkedBlockingQueue<Any>()
        val (audio, mic) = record(total, outcomes)
        cipher.delayMs = 500   // set after start, which already wrote the first manifest
        try {
            assertTrue("the microphone was read to the end", mic.exhausted.await(30, TimeUnit.SECONDS))
            // A segment takes a second to store (two encrypts), so with the three full segments queued the store is far behind the reader.
            // If the reader wrote the segments itself it could not have read this far before they were all stored.
            val storedWhenReadEnded = storedParts()
            assertTrue("the reader waited for the store: $storedWhenReadEnded parts were stored", storedWhenReadEnded < 3)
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

    @Test fun `a write that fails once is retried and the take ends interrupted with the kept audio message`() {
        val total = 3 * segmentBytes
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

    @Test fun `cancel with segments still queued leaves no thread and no recording`() {
        val total = 3 * segmentBytes
        val outcomes = LinkedBlockingQueue<Any>()
        cipher.holdPart = "audio-0"   // the first write stops half way, so exactly one write is in progress and two segments wait behind it
        val (audio, mic) = record(total, outcomes)
        assertTrue(mic.exhausted.await(30, TimeUnit.SECONDS))
        assertTrue("the first write is in progress", cipher.entered.await(30, TimeUnit.SECONDS))
        val before = cipher.encrypts.get()
        audio.cancel()
        // The capture thread drops the queue before it frees the microphone, so once the lease is free the held write may go on.
        val deadline = System.currentTimeMillis() + 15_000
        while (RecordingLease.held() && System.currentTimeMillis() < deadline) Thread.sleep(10)
        assertFalse(RecordingLease.held())
        cipher.release.countDown()
        assertTrue("no capture thread is left running", noCaptureThreads())
        assertTrue("the take is gone", store.ids().isEmpty())
        assertFalse(File(store.root, id).exists())
        assertNull("a cancelled take reports nothing", outcomes.poll(300, TimeUnit.MILLISECONDS))
        // Queued segments are dropped, not written: only the manifest update of the write in progress may follow (1 encrypt), not two more segments (4).
        assertTrue("the queued segments were still written: ${cipher.encrypts.get() - before} encrypts after cancel", cipher.encrypts.get() - before <= 2)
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

    @Test fun `a full queue blocks the reader and no segment is dropped`() {
        val sentSegments = List(3) { n -> ByteArray(segmentBytes) { (n * 31 + it).toByte() } }
        store.create(id, rate)
        cipher.holdPart = "audio-0"
        val writer = SegmentWriter(store, id, capacity = 1).also { it.start() }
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
}

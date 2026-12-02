package dev.sudharsana.babbleflow

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.InputStream
import java.security.SecureRandom
import java.util.SplittableRandom

/**
 * A recording of 2 GB, generated on the fly (nothing of it is kept), backed up across many 9 minute slices on a fake clock: each slice
 * continues the blob from the offset Drive reports, no slice reads the recording from its start again, and the finished blob is the one an
 * uninterrupted upload would have made.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class GoogleBackupLargeRecordingTest {
    /** 5 second segments at 48 kHz, `chunks` of them: [bytesGenerated] counts every audio byte produced, so a re-read shows up. */
    private class SyntheticRecording(override val id: String, override val chunks: Int, private val segmentBytes: Int = 480_000) : BackupRecording {
        override val createdAt = 1_700_000_000_000L
        override val sampleRate = 48000
        override val frames get() = chunks.toLong() * segmentBytes / 2
        var bytesGenerated = 0L
        private val offsets = LongArray(chunks + 1).also { o -> for (i in 0 until chunks) o[i + 1] = o[i] + RecordingFrames.frameSize("audio-$i", segmentBytes) }
        val totalBytes get() = offsets[chunks]

        override fun details(): InputStream = RecordingFrames.encode(listOf("manifest" to """{"id":"$id"}""".toByteArray()).iterator())

        override fun audio(): InputStream = object : InputStream() {
            private var position = 0L
            private var frameIndex = -1
            private var frame = ByteArray(0)

            private fun load(i: Int) {
                val name = "audio-$i".toByteArray()
                val head = ByteArray(2 + name.size + 4)
                head[0] = (name.size shr 8).toByte(); head[1] = name.size.toByte()
                name.copyInto(head, 2)
                for (k in 0..3) head[2 + name.size + k] = (segmentBytes shr (24 - 8 * k)).toByte()
                frame = ByteArray(head.size + segmentBytes)
                head.copyInto(frame)
                val random = SplittableRandom(i * 7919L + id.hashCode())
                var at = head.size
                while (at + 8 <= frame.size) { val v = random.nextLong(); for (k in 0..7) frame[at + k] = (v shr (8 * k)).toByte(); at += 8 }
                bytesGenerated += segmentBytes
                frameIndex = i
            }

            private fun frameAt(p: Long): Int {
                var lo = 0; var hi = chunks - 1
                while (lo < hi) { val mid = (lo + hi + 1) / 2; if (offsets[mid] <= p) lo = mid else hi = mid - 1 }
                return lo
            }

            override fun read(): Int { val one = ByteArray(1); return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xff }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (len == 0) return 0
                if (position >= totalBytes) return -1
                val i = frameAt(position)
                if (i != frameIndex) load(i)
                val inFrame = (position - offsets[i]).toInt()
                val count = minOf(len, frame.size - inFrame)
                System.arraycopy(frame, inFrame, b, off, count)
                position += count
                return count
            }

            /** Jumping is free: a resumed upload does not need the bytes it skips. */
            override fun skip(n: Long): Long { val step = minOf(n.coerceAtLeast(0), totalBytes - position); position += step; return step }
        }
    }

    @Test fun `two gigabytes of audio go up over many slices, each continuing where Drive stopped, and no slice reads it from the start`() {
        var now = 1_700_000_000_000L
        val drive = FakeDrive { now }
        val keystore = FakeKeystore()
        val index = BackupIndex(BackupIndexTest.MemoryStore(), { keystore.cipher() }, { keystore.delete() }, { now })
        val link = GoogleAccountLink(GrantingAuthorizer(), index, { true }, { DriveAbout("me@example.com", null, null) }, {}, lock = Mutex())
        assertTrue(index.connect("me@example.com", "me@example.com"))
        val password = "correct horse battery staple".toCharArray()
        val recording = SyntheticRecording("big-one", chunks = 4480)
        assertTrue("about 2 GB", recording.totalBytes > 2_000_000_000L)
        val source = RecordingSource(listOf(recording))
        fun engine() = GoogleBackup(index, link, source, { drive }, "Test phone", "1.2.3", { now }, SecureRandom(), Mutex()) // a fresh object per slice: the process may have died
        assertEquals(SetUpResult.DONE, runBlocking { engine().setUp(password.copyOf(), true, true) })
        BackupLedger(index).setComponents(true, true, true)
        val mib = 1024 * 1024
        drive.partBytes = 8 * mib                // the real client's part size
        drive.discardBodiesOver = 64L * mib      // the 2 GB body is only counted and summed
        drive.afterPart = { now += 30_000 }      // 30 seconds a part: a slice of 9 minutes sends 18 parts (144 MiB)

        val codes = ArrayList<String>()
        val left = ArrayList<Int>()
        var guard = 0
        while (guard++ < 60) {
            val result = runBlocking { engine().run() }
            codes += result.code
            left.add(result.remaining)
            if (result.code == "OK") break
            assertEquals("CONTINUE", result.code)
            now += 20 * 60_000L // the next slice starts later
        }
        assertEquals("OK", codes.last())
        assertTrue("many slices: ${codes.size}", codes.count { it == "CONTINUE" } in 10..20)
        assertTrue("the first slices still had the recording to go", left.dropLast(1).all { it == 1 })

        // One session for the whole blob.
        val vault = BackupVault.fromMasterKey(BackupLedger(index).masterKey()!!)
        val manifest = drive.files.values.filter { it.name.startsWith("M-") }.map { JSONObject(String(vault.openManifest(it.name, it.bytes))) }.maxByOrNull { it.getLong("seq") }!!
        val entry = manifest.getJSONArray("recordings").getJSONObject(0)
        val audio = entry.getJSONObject("audio")
        assertEquals(RecordingFrames.audioSize(recording.chunks, recording.frames), recording.totalBytes)
        assertEquals(recording.totalBytes, audio.getLong("plain_size"))
        assertEquals(SealedStream.sealedSize(recording.totalBytes), audio.getLong("sealed_size"))
        assertEquals("one session started for the audio", 1, drive.log.count { it == "start:" + audio.getString("blob") })
        val onDrive = drive.files.values.first { it.name == audio.getString("blob") }
        assertEquals(audio.getLong("sealed_size"), onDrive.declaredSize)
        assertEquals("Drive's checksum is the one this phone recorded", onDrive.declaredMd5, BackupLedger(index).blob(onDrive.name)!!.md5)
        assertNull(BackupLedger(index).session())
        assertEquals(0, BackupLedger(index).recordingsLeft())

        // The recording was produced about three times (plan, seal, the final checksum pass), never once per slice.
        val timesRead = recording.bytesGenerated.toDouble() / recording.totalBytes
        assertTrue("read $timesRead times over ${codes.size} slices", timesRead in 2.0..3.5)
        vault.close()
    }
}

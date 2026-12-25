package dev.sudharsana.babbleflow

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import javax.crypto.KeyGenerator

/** Which recordings of the voice library a Google backup may take, and the frames it makes of them. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RepositoryRecordingSourceTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private fun source(kit: LibraryKit) = RepositoryBackupSource(app, { kit.store }) { error("the notes are not part of this test") }

    @Test fun `only saved recordings are listed, newest first`() {
        val kit = LibraryKit(app)
        kit.add("saved", FakeBackupRecording.pcm(1, 2), status = "saved", createdAt = 1_700_000_001_000L)
        kit.add("done", FakeBackupRecording.pcm(2, 2), status = "complete", createdAt = 1_700_000_003_000L)
        kit.add("busy", FakeBackupRecording.pcm(3, 2), status = "transcribing", createdAt = 1_700_000_002_000L)
        kit.add("live", FakeBackupRecording.pcm(4, 2), status = "recording")
        kit.add("returning", FakeBackupRecording.pcm(5, 2), status = "restoring")
        kit.add("generated", FakeBackupRecording.pcm(6, 2), status = "synthetic")
        kit.add("discarded", FakeBackupRecording.pcm(7, 2), status = VoiceRecording.DISCARDED)
        kit.store.create("empty", 48000); kit.store.update(kit.store.get("empty").copy(status = "saved"))
        val listed = runBlocking { source(kit).recordings() }
        assertEquals(listOf("done", "busy", "saved"), listed.map { it.id })
        kit.delete()
    }

    @Test fun `with history off a recording that is not settled is listed as held, a settled one and a meeting are not`() {
        val kit = LibraryKit(app)
        kit.add("done", FakeBackupRecording.pcm(1, 2), status = "complete")
        kit.add("cut", FakeBackupRecording.pcm(2, 2), status = "interrupted")
        kit.add("busy", FakeBackupRecording.pcm(3, 2), status = "transcribing")
        kit.add("meeting", FakeBackupRecording.pcm(4, 2), status = "transcribing")
        val source = RepositoryBackupSource(app, { kit.store }, isMeeting = { it == "meeting" }) { error("the notes are not part of this test") }
        fun held() = runBlocking { source.recordings() }.filter { it.held }.map { it.id }.toSet()
        assertEquals(emptySet<String>(), held())
        app.appPrefs().edit().putBoolean("save_history", false).commit()
        try {
            assertEquals(setOf("cut", "busy"), held())
            assertEquals(4, runBlocking { source.recordings() }.size)
        } finally { app.appPrefs().edit().putBoolean("save_history", true).commit() }
        kit.delete()
    }

    @Test fun `a private take is never in the library, so it is never listed`() {
        val kit = LibraryKit(app)
        kit.add("kept", FakeBackupRecording.pcm(1, 2))
        // What Studio does for a private take: a throwaway store in the cache directory with its own key, and its audio dropped afterwards.
        // The folder comes from privateTakeRoot, which claims its name: the application's startup sweep deletes every private folder it does not know.
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val privateStore = VoiceRecordingStore(privateTakeRoot(app), AesHistoryCipher { key })
        privateStore.create("private-take", 48000)
        privateStore.append("private-take", ByteArray(1000))
        privateStore.update(privateStore.get("private-take").copy(status = "saved"))
        privateStore.discardAudio("private-take")
        assertEquals(listOf("kept"), runBlocking { source(kit).recordings() }.map { it.id })
        assertFalse("the take is not under the library", File(kit.root, "private-take").exists())
        kit.delete()
    }

    @Test fun `a damaged recording folder is skipped without failing the listing`() {
        val kit = LibraryKit(app)
        kit.add("good", FakeBackupRecording.pcm(1, 2))
        File(kit.root, "broken").mkdirs(); File(kit.root, "broken/manifest").writeBytes(ByteArray(40) { 7 })
        File(kit.root, "stray-file").writeText("x")
        assertEquals(listOf("good"), runBlocking { source(kit).recordings() }.map { it.id })
        kit.delete()
    }

    @Test fun `the frames are the audio segments in order, and the details are the manifest, the text parts and the cleaned parts`() {
        val kit = LibraryKit(app)
        val segments = FakeBackupRecording.pcm(1, 3)
        val record = kit.add("r", segments, texts = 2)
        val revision = "cd".repeat(32)
        kit.store.clean("r", revision, 0, "cleaned")
        kit.store.update(kit.store.get("r").copy(cleanupOutcome = "cleaned", cleanupRevision = revision, cleanupParts = 1))
        val rec = runBlocking { source(kit).recordings() }.single()
        assertEquals(record.id, rec.id); assertEquals(3, rec.chunks); assertEquals(record.frames, rec.frames)
        fun read(input: java.io.InputStream): List<String> {
            val names = ArrayList<String>()
            val reader = RecordingFrames.Reader(Regex(".*"), 1000) { n, _ -> names += n }
            val bytes = input.use { it.readBytes() }; reader.write(bytes, 0, bytes.size); reader.finish()
            return names
        }
        assertEquals(listOf("audio-0", "audio-1", "audio-2"), read(rec.audio()))
        assertEquals(listOf("manifest", "text-0", "text-1", "clean-$revision-0"), read(rec.details()))
        assertEquals("the audio is exactly as long as the formula says", RecordingFrames.audioSize(rec.chunks, rec.frames), rec.audio().use { it.readBytes() }.size.toLong())
        // A recording that is not cleaned has no cleaned members even if some are on disk.
        kit.store.update(kit.store.get("r").copy(cleanupOutcome = "none"))
        assertEquals(listOf("manifest", "text-0", "text-1"), read(runBlocking { source(kit).recordings() }.single().details()))
        kit.delete()
    }

    @Test fun `the on disk summary counts recordings and bytes without decrypting anything`() {
        val kit = LibraryKit(app)
        kit.add("a", FakeBackupRecording.pcm(1, 2, 4000)); kit.add("b", FakeBackupRecording.pcm(2, 1, 4000))
        kit.cipher.clear()
        val (count, bytes) = localRecordingSummary(kit.root)
        assertEquals(2, count); assertTrue(bytes > 12_000)
        assertEquals(0, kit.cipher.reads.size)
        assertEquals(0 to 0L, localRecordingSummary(File(app.cacheDir, "nothing-here")))
        kit.delete()
    }
}

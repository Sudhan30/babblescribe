package dev.sudharsana.babbleflow

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import java.util.UUID
import javax.crypto.KeyGenerator

/** What a voice archive holds is what it can restore: one snapshot of each recording, and the polished parts a partly polished one has. */
@RunWith(RobolectricTestRunner::class)
class VoiceArchiveSnapshotTest {
    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private fun store() = VoiceRecordingStore(File(RuntimeEnvironment.getApplication().cacheDir, "archive-${UUID.randomUUID()}"), AesHistoryCipher { key })
    private val revision = "a".repeat(64)

    private fun VoiceRecordingStore.recording(id: String, createdAt: Long, status: String) {
        create(id, 16000); append(id, ByteArray(3200) { 1 })
        modify(id) { it.copy(createdAt = createdAt, status = status) }
    }
    private fun words(t: String) = StudioText(t, t, "en")

    /** Exports [store], running [during] at the first byte written: the list of recordings is taken, the older one is not yet read. */
    private fun export(store: VoiceRecordingStore, during: () -> Unit = {}): Pair<ByteArray, String> {
        val bytes = ByteArrayOutputStream()
        var ran = false
        val out = object : OutputStream() {
            private fun first() { if (!ran) { ran = true; during() } }
            override fun write(b: Int) { first(); bytes.write(b) }
            override fun write(b: ByteArray, off: Int, len: Int) { first(); bytes.write(b, off, len) }
        }
        val recovery = BackupRecoveryKey.generate()
        VoiceArchive.export(store, out, recovery)
        return bytes.toByteArray() to recovery
    }
    private fun restore(archive: Pair<ByteArray, String>): VoiceRecordingStore =
        store().also { assertTrue(VoiceArchive.restore(it, ByteArrayInputStream(archive.first), archive.second) > 0) }
    private fun VoiceRecordingStore.polished(id: String) = ByteArrayOutputStream().also { exportText(id, it) }.toString("UTF-8")

    @Test fun `a text part filed during the export does not spoil the archive`() {
        val source = store()
        source.recording("newer", 2, "complete"); source.recording("older", 1, "transcribing")
        source.text("older", 0, words("one"))
        source.append("older", ByteArray(3200))
        val restored = restore(export(source) { source.text("older", 1, words("two")) })
        assertEquals("one", restored.polished("older"))
        assertEquals(1, restored.get("older").transcriptChunks)
    }

    @Test fun `polishing that finishes during the export does not spoil the archive`() {
        val source = store()
        source.recording("newer", 2, "complete"); source.recording("older", 1, "complete")
        source.text("older", 0, words("one"))
        val restored = restore(export(source) {
            source.clean("older", revision, 0, "One.")
            source.modify("older") { it.copy(cleanupRevision = revision, cleanupParts = 1, cleanupOutcome = "cleaned") }
        })
        assertEquals("one", restored.polished("older"))
    }

    private fun partial(filed: List<Int>): VoiceRecordingStore {
        val source = store()
        source.recording("take", 1, "complete"); source.text("take", 0, words("raw words"))
        filed.forEach { source.clean("take", revision, it, "Part $it.") }
        source.modify("take") { it.copy(cleanupRevision = revision, cleanupParts = 2, cleanupOutcome = "partial") }
        return source
    }

    @Test fun `a partly polished recording with every part filed reads the same after a restore`() {
        val source = partial(listOf(0, 1))
        val restored = restore(export(source))
        assertEquals("Part 0.\nPart 1.", restored.polished("take"))
        assertEquals(source.polished("take"), restored.polished("take"))
    }

    @Test fun `a partly polished recording with a part missing carries the others`() {
        val source = partial(listOf(0))
        val restored = restore(export(source))
        assertEquals("Part 0.", restored.clean("take", revision, 0))
        assertEquals(source.polished("take"), restored.polished("take"))
    }

    private fun large(chars: Int): VoiceRecordingStore {
        val source = store()
        source.recording("take", 7, "complete"); source.text("take", 0, words("x".repeat(chars)))
        return source
    }

    @Test fun `a part larger than other members is archived and restored`() {
        val source = large(1_600_000)
        assertTrue(source.read("take", "text-0").size > 3_000_000)
        assertEquals(1_600_000, restore(export(source)).text("take", 0).original.length)
    }

    @Test fun `an export stops at a part no restore would read, and says which recording`() {
        val refused = assertThrows(ArchivePartTooLarge::class.java) { export(large(5_100_000)) }
        assertEquals(7L, refused.createdAt)
    }

    @Test fun `the backup screen names the recording that stopped an export`() {
        val c = RuntimeEnvironment.getApplication()
        val model = VoiceArchiveViewModel()
        model.perform { throw ArchivePartTooLarge(0) }
        val date = java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.MEDIUM, java.text.DateFormat.SHORT, c.resources.configuration.locales[0]).format(java.util.Date(0))
        assertEquals(c.getString(R.string.archive_part_too_large, date), model.message!!(c))
    }
}

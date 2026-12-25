package dev.sudharsana.babbleflow

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import javax.crypto.KeyGenerator

/** A recording marked [VoiceRecording.DISCARDED] is one history no longer allows: nothing exports it or lists it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DiscardedRecordingTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private lateinit var store: VoiceRecordingStore

    @Before fun setup() {
        app.appPrefs().edit().clear().commit()
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        store = VoiceRecordingStore(File(app.cacheDir, "discarded-${UUID.randomUUID()}"), AesHistoryCipher { key })
    }

    private fun recording(id: String, chunks: Int = 2, parts: Int = 2): String {
        store.create(id, 16000)
        repeat(chunks) { store.append(id, ByteArray(3200) { 1 }) }
        repeat(parts) { store.text(id, it, StudioText("words")) }
        store.modify(id) { it.copy(status = "saved") }
        return id
    }
    private fun discard(id: String) { store.modify(id) { it.copy(status = VoiceRecording.DISCARDED) } }

    @Test fun theSampleListLeavesItOut() {
        recording("a"); recording("b"); discard("a")
        assertEquals(listOf("b"), voiceSampleCandidates(store.entries(), emptySet()).map { it.id })
    }
    @Test fun theNotesListLeavesItOut() {
        recording("a"); recording("b"); discard("a")
        val byId = store.entries().associateBy { it.id }
        val rows = NotesIndex.build(emptyList(), byId.keys.toList(), { byId[it] }, emptyMap()) { false }
        assertEquals(listOf("b"), rows.mapNotNull { it.recordingId })
    }
    @Test fun theArchiveLeavesItOut() {
        recording("a"); recording("b"); discard("a")
        val phrase = BackupRecoveryKey.generate()
        val out = ByteArrayOutputStream()
        VoiceArchive.export(store, out, phrase)
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val other = VoiceRecordingStore(File(app.cacheDir, "restored-${UUID.randomUUID()}"), AesHistoryCipher { key })
        VoiceArchive.restore(other, ByteArrayInputStream(out.toByteArray()), phrase)
        assertEquals(listOf("b"), other.entries().map { it.id })
    }
}

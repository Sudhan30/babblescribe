package dev.sudharsana.babbleflow

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.UUID
import javax.crypto.KeyGenerator

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class VoiceSyncWorkerTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private fun store(vararg ids: String): VoiceRecordingStore {
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val s = VoiceRecordingStore(File(app.cacheDir, "sync-${UUID.randomUUID()}"), AesHistoryCipher { key })
        ids.forEach { s.create(it, 48000); s.modify(it) { r -> r.copy(status = "complete") } }
        return s
    }

    @Test fun `a recording deleted after the snapshot is skipped and the rest sync`() {
        val s = store("a", "b", "c")
        val synced = mutableListOf<String>()
        val done = runBlocking {
            VoiceSyncWorker.syncRecords(s, { false }) { id ->
                // The snapshot was taken; the note is deleted before its upload starts.
                if (id == "b") { s.delete("b"); error("no such recording") }
                synced += id
            }
        }
        assertTrue(done)
        assertEquals(setOf("a", "c"), synced.toSet())
    }

    @Test fun `a failure on a recording that still exists still fails the run`() {
        val s = store("a", "b")
        try {
            runBlocking { VoiceSyncWorker.syncRecords(s, { false }) { if (it == "a") error("server down") } }
            fail("the failure must surface")
        } catch (e: IllegalStateException) { assertEquals("server down", e.message) }
    }

    @Test fun `a stop request ends the pass`() {
        val s = store("a", "b")
        assertFalse(runBlocking { VoiceSyncWorker.syncRecords(s, { true }) { fail("nothing uploads after a stop") } })
    }
}

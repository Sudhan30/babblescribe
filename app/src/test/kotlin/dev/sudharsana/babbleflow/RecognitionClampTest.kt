package dev.sudharsana.babbleflow

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A slow phone run on a long shared file must not make every later backup fail: processing times are stored at most one hour. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RecognitionClampTest {
    private val hour = 3_600_000L
    private val seventyMinutes = 70L * 60_000
    private fun note(recognition: Long?, processing: Long? = null) =
        TranscriptEntry(id = "n", createdAt = 1_000, text = "hello there", recognitionMs = recognition, textProcessingMs = processing)
    private fun stored(e: TranscriptEntry) = TranscriptEntry.fromJson(org.json.JSONObject(e.json(withTimings = true).toString()))

    @Test fun `70 minutes is stored as 60`() {
        assertEquals(hour, stored(note(seventyMinutes)).recognitionMs)
        assertEquals(hour, stored(note(0, seventyMinutes)).textProcessingMs)
    }
    @Test fun `a time within the hour and a missing time are kept as they are`() {
        assertEquals(hour, stored(note(hour)).recognitionMs)
        assertEquals(5_000L, stored(note(5_000)).recognitionMs)
        assertNull(stored(note(null)).recognitionMs)
    }
    @Test fun `the exported json never holds more than an hour`() {
        assertEquals(hour, note(seventyMinutes).json().getLong("recognition_ms"))
    }
    @Test fun `a note saved with 70 minutes reads back as 60 from the history`() {
        val key = javax.crypto.KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        TranscriptRepository.resetForTest()
        val repo = TranscriptRepository.createForTest(org.robolectric.RuntimeEnvironment.getApplication(), AesHistoryCipher { key })
        try {
            kotlinx.coroutines.runBlocking {
                repo.save(note(seventyMinutes), repo.policy())
                assertEquals(hour, repo.entries().single().recognitionMs)
            }
        } finally { TranscriptRepository.resetForTest() }
    }
    @Test fun `a backup of a note saved with 70 minutes validates and restores`() {
        val key = javax.crypto.KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        TranscriptRepository.resetForTest()
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        val repo = TranscriptRepository.createForTest(app, AesHistoryCipher { key })
        try {
            val recovery = BackupRecoveryKey.generate()
            kotlinx.coroutines.runBlocking {
                repo.save(note(seventyMinutes, seventyMinutes), repo.policy())
                val snapshot = BackupSnapshot(1_700_000_000_100, repo.entries())
                BackupArchive.validate(snapshot)
                val restored = BackupArchive.decrypt(BackupArchive.encrypt(snapshot, recovery), recovery)
                assertEquals(hour, restored.entries.single().recognitionMs)
                // The same note straight from a take, before it was stored, is what the clamp protects the backup from.
                val exported = BackupArchive.noteJson(note(seventyMinutes), emptyList())
                assertEquals(hour, exported.getLong("recognition_ms"))
            }
        } finally { TranscriptRepository.resetForTest() }
    }
}

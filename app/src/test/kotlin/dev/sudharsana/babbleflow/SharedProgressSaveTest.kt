package dev.sudharsana.babbleflow

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.UUID
import javax.crypto.KeyGenerator

/** [TranscriptRepository.saveProgress]: how a shared file's note grows piece by piece without versions and without overwriting the user. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SharedProgressSaveTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private lateinit var repo: TranscriptRepository

    @Before fun setUp() {
        app.appPrefs().edit().clear().commit()
        val cipher = AesHistoryCipher { KEY }
        repo = TranscriptRepository(app, TranscriptStore(TranscriptDatabase(app, "sp-${UUID.randomUUID()}.db"), cipher), null,
            NoteVersions(NoteVersionDatabase(app, "spv-${UUID.randomUUID()}.db"), cipher))
    }

    private fun entry(text: String, id: String = "n1") = TranscriptEntry(id = id, createdAt = 5_000, text = text, original = text, title = "Shared voice note, 1 min", source = TranscriptSource.SHARED_LOCAL)
    private fun save(e: TranscriptEntry, expected: String?, policy: HistoryPolicy = repo.policy()) = runBlocking { repo.saveProgress(e, policy, expected) }

    @Test fun `the first call creates the note and each later call grows it without a single version`() = runBlocking {
        assertEquals(TranscriptRepository.ProgressSave.SAVED, save(entry("one"), null))
        assertEquals(TranscriptRepository.ProgressSave.SAVED, save(entry("one\ntwo"), "one"))
        assertEquals(TranscriptRepository.ProgressSave.SAVED, save(entry("one\ntwo\nthree"), "one\ntwo"))
        assertEquals("one\ntwo\nthree", repo.entry("n1")!!.text)
        assertTrue("a half finished transcript is not a version", repo.versionsOf("n1").isEmpty())
    }

    @Test fun `a note the user edited meanwhile is left alone`() = runBlocking {
        save(entry("one"), null)
        repo.update("n1", "one, corrected by me", "Shared voice note, 1 min", false)
        assertEquals(TranscriptRepository.ProgressSave.CHANGED, save(entry("one\ntwo"), "one"))
        assertEquals("one, corrected by me", repo.entry("n1")!!.text)
    }

    @Test fun `a note that is gone is not brought back`() = runBlocking {
        assertEquals(TranscriptRepository.ProgressSave.CHANGED, save(entry("two"), "one"))
        assertNull(repo.entry("n1"))
    }

    @Test fun `title, pin and date the user set stay as they are`() = runBlocking {
        save(entry("one"), null)
        repo.update("n1", "one", "My own title", true)
        save(entry("one\ntwo").copy(createdAt = 9_999), "one")
        val note = repo.entry("n1")!!
        assertEquals("My own title", note.title); assertTrue(note.pinned); assertEquals(5_000, note.createdAt); assertEquals("one\ntwo", note.text)
    }

    @Test fun `history off refuses and writes nothing`() = runBlocking {
        app.appPrefs().edit().putBoolean("save_history", false).commit()
        assertEquals(TranscriptRepository.ProgressSave.REFUSED, save(entry("one"), null, HistoryPolicy(true, 0)))
        assertNull(repo.entry("n1"))
    }

    @Test fun `history turned off never touches a note that already exists`() = runBlocking {
        save(entry("one"), null)
        app.appPrefs().edit().putBoolean("save_history", false).commit()
        assertEquals(TranscriptRepository.ProgressSave.REFUSED, save(entry("one\ntwo"), "one", HistoryPolicy(true, 0)))
        app.appPrefs().edit().putBoolean("save_history", true).commit()
        assertEquals("one", repo.entry("n1")!!.text)
    }

    @Test fun `a policy that Clear history overtook refuses and a note it wrote is removed`() = runBlocking {
        val stale = repo.policy()
        app.appPrefs().edit().putLong("history_epoch", 7).commit()
        assertEquals(TranscriptRepository.ProgressSave.REFUSED, save(entry("one"), null, stale))
        assertNull(repo.entry("n1"))
    }

    companion object { private val KEY = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey() }
}

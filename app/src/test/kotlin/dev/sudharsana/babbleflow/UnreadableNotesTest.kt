package dev.sudharsana.babbleflow

import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import java.io.File
import java.util.UUID
import javax.crypto.KeyGenerator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** A repeat restore after the person changed a restored copy, and a stored note that will not open. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class UnreadableNotesTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = compose.activity

    private fun cipher(): AesHistoryCipher {
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        return AesHistoryCipher { key }
    }
    private val name = "unreadable-${UUID.randomUUID()}.db"
    private val store by lazy { TranscriptStore(TranscriptDatabase(app, name), cipher()) }
    private val repo by lazy { TranscriptRepository(app, store) }

    /** Writes a row under another key into the same database: there, but it will not open. */
    private val lostKey by lazy { TranscriptStore(TranscriptDatabase(app, name), cipher()) }
    private fun lost(id: String) = lostKey.put(note(id, "lost words"))

    private fun note(id: String, text: String = "words of $id", at: Long = 1_700_000_000_000) =
        TranscriptEntry(id = id, createdAt = at, text = text, original = text, provider = "Groq", model = "whisper-large-v3")

    @Before fun clear() { app.appPrefs().edit().clear().commit() }

    // Restoring the same backup again

    private fun repeatRestoreAfter(change: (TranscriptEntry) -> TranscriptEntry) = runBlocking {
        val backup = listOf(note("a", "from the backup"), note("b"))
        store.put(note("a", "edited on the phone"))
        repo.importBackup(backup)
        val copy = store.ids().single { it.startsWith(RESTORE_PREFIX) }
        val changed = change(store.get(copy)!!)
        store.put(changed)
        store.delete("b")
        val result = repo.importBackup(backup)
        assertEquals(backup[1], store.get("b"))
        assertEquals("the changed copy is left as it is", changed, store.get(copy))
        assertEquals(setOf("a", "b", copy), store.ids())
        assertEquals(1, result.added); assertEquals(1, result.skipped); assertEquals(0, result.conflicts)
    }
    @Test fun `a repeat restore keeps an edited copy and brings back a deleted note`() = repeatRestoreAfter { it.copy(text = "changed again") }
    @Test fun `a repeat restore keeps a renamed copy and brings back a deleted note`() = repeatRestoreAfter { it.copy(title = "My title") }
    @Test fun `a repeat restore keeps a pinned copy and brings back a deleted note`() = repeatRestoreAfter { it.copy(pinned = true) }

    // A note that will not open

    @Test fun `readable notes are listed and the others counted, while backup stays strict`() = runBlocking {
        store.put(note("good")); lost("bad")
        val read = repo.readable()
        assertEquals(listOf("good"), read.notes.map { it.id })
        assertEquals(setOf("bad"), read.unreadableIds)
        assertEquals(setOf("good", "bad"), repo.ids())
        assertTrue(runCatching { repo.entries() }.isFailure)
        assertTrue(runCatching { repo.backupData(false) }.isFailure)
    }

    @Test fun `the newest readable note is still the newest after a row that will not open`() {
        store.put(note("good", at = 1))
        lostKey.put(note("bad", at = 2))
        assertEquals("good", store.latestOwnVoice()?.id)
    }

    @Test fun `restore adds the backup note beside a row that will not open`() = runBlocking {
        lost("a")
        val before = store.rows().single().payload
        val result = repo.importBackup(listOf(note("a"), note("b")))
        assertEquals(2, result.added)
        val read = repo.readable()
        assertEquals(setOf("words of a", "words of b"), read.notes.map { it.text }.toSet())
        assertTrue(read.notes.any { it.id.startsWith(RESTORE_PREFIX) })
        assertEquals(setOf("a"), read.unreadableIds)
        assertArrayEquals("the bad row is left as it was", before, store.rows().single { it.id == "a" }.payload)
        val again = repo.importBackup(listOf(note("a"), note("b")))
        assertEquals(0, again.added); assertEquals(2, again.skipped)
    }

    @Test fun `a restore copy that will not open does not fail the restore and gets no versions`() = runBlocking {
        val key = cipher()
        val notes = TranscriptStore(TranscriptDatabase(app, name), key)
        val versions = NoteVersions(NoteVersionDatabase(app, "v-$name"), key)
        val history = TranscriptRepository(app, notes, null, versions)
        notes.put(note("a", "edited on the phone"))
        history.importBackup(listOf(note("a", "from the backup")))
        val copy = notes.ids().single { it.startsWith(RESTORE_PREFIX) }
        lost(copy)
        val pointed = note("a", "from the backup").copy(activeVersionId = "v1")
        val incoming = NoteVersion("v1", "a", VersionKind.EDIT, raw = "from the backup", text = "from the backup", createdAt = 1_700_000_000_000)
        val result = history.importBackup(listOf(pointed, note("b")), mapOf("a" to listOf(incoming)))
        assertEquals(1, result.added); assertEquals(1, result.skipped)
        assertEquals("words of b", notes.get("b")!!.text)
        assertTrue(versions.list(copy, history.policy().epoch).isEmpty())
    }

    @Test fun `one label of a note that will not open is kept and hides no other`() = runBlocking {
        val labels = NoteLabels(NoteLabelDatabase(app, "l-$name"), cipher())
        val history = TranscriptRepository(app, store, labels)
        store.put(note("good")); lost("bad")
        fun label(id: String, text: String) = NoteLabel(id, NoteLabels.hash(text), ok = true)
        labels.put(label("good", "words of good"), 0); labels.put(label("bad", "lost words"), 0)
        assertEquals(listOf("good"), history.sweepLabels().map { it.noteId })
        assertEquals(setOf("good", "bad"), labels.all().map { it.noteId }.toSet())
    }

    // The screens

    @Test fun `Notes and Home say how many notes could not be read`() {
        compose.setContent { BabbleFlowTheme(false) { HistoryScreen(app, app.appPrefs(), repo, emptyList(), WeeklyScorecard(), false, "", {}, unreadable = 2) } }
        compose.onNodeWithText(app.resources.getQuantityString(R.plurals.notes_unreadable, 2, 2)).assertIsDisplayed()
        compose.onNodeWithText(app.getString(R.string.history_empty_body)).assertDoesNotExist()
    }

    @Test fun `the app lists what opens on Home and says one note could not be read`() {
        store.put(note("good")); lost("bad")
        app.appPrefs().edit().putString(FirstRun.KEY, "phone").commit()
        compose.setContent { BabbleFlowApp(app, repository = repo) }
        val line = app.resources.getQuantityString(R.plurals.notes_unreadable, 1, 1)
        compose.waitUntilIdling { compose.onAllNodesWithText(line).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("words of good").assertExists()
        compose.onNodeWithText(app.getString(R.string.l10n_dr_app_history_unreadable)).assertDoesNotExist()
    }

    private val scope = CoroutineScope(Dispatchers.Unconfined)
    @After fun stop() { scope.cancel() }

    @Test fun `the recording of a note that will not open is not offered as audio only`() = runBlocking {
        val recordings = VoiceRecordingStore(File(app.cacheDir, "unr-${UUID.randomUUID()}"), cipher())
        try {
            for (id in listOf("bad", "loose")) recordings.create(id, 16000).also { recordings.update(it.copy(status = "saved")) }
            lost("bad")
            val meetings = MeetingStore(MeetingDatabase(app, "m-$name"), cipher())
            val source = NotesIndexSources.of(repo, recordings, meetings, { false }, MutableStateFlow(false) as StateFlow<Boolean>)
            val holder = NotesIndexHolder(scope, source, 10, Dispatchers.Unconfined)
            holder.refresh()
            assertEquals(listOf("take:loose"), holder.rows.value!!.map { it.key })
            assertNull(holder.error.value)
        } finally { recordings.root.deleteRecursively() }
    }

    @Test fun `a restore that fails says so inside its dialog`() {
        val recovery = BackupRecoveryKey.generate()
        val file = File(app.cacheDir, "${UUID.randomUUID()}.babbleflow")
        file.writeBytes(BackupArchive.encrypt(BackupSnapshot(1, listOf(note("a"))), recovery))
        val broken = TranscriptRepository(app, TranscriptStore(TranscriptDatabase(app, "broken-$name"), AesHistoryCipher { error("no key") }))
        val controller = BackupViewModel(app, broken, object : BackupKeyStore { override fun read() = ""; override fun write(key: String) {} })
        compose.setContent { BabbleFlowTheme(false) { BackupScreen(app, controller, cloud = null) } }
        compose.runOnIdle { controller.selectFile(Uri.fromFile(file)); controller.unlock(recovery) }
        compose.waitUntilIdling { controller.state.value.preview != null }
        compose.onNodeWithText(app.getString(R.string.l10n_bk_restore_confirm)).performClick()
        compose.waitUntilIdling { controller.state.value.problem && !controller.state.value.busy }
        val message = app.getString(R.string.l10n_bk_op_failed)
        compose.onNode(hasText(message) and hasAnyAncestor(isDialog())).assertExists()
    }
}

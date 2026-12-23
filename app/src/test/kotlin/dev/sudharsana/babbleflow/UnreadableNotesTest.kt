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
    @get:Rule val freshPageRead = FreshNotePageReadMemory()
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

    /** A Keystore that can be told to fail: every time while [down], or for the next [failures] reads. */
    private class Flaky(private val real: HistoryCipher) : HistoryCipher {
        var down = false
        var failures = 0
        var reads = 0
        override fun encrypt(plain: ByteArray, aad: ByteArray) = real.encrypt(plain, aad)
        override fun decrypt(encrypted: ByteArray, aad: ByteArray): ByteArray {
            reads++
            if (down || failures-- > 0) error("keystore busy")
            return real.decrypt(encrypted, aad)
        }
    }

    @Test fun `a label is kept while neither it nor its note opens`() = runBlocking {
        val keystore = Flaky(cipher())
        val notes = TranscriptStore(TranscriptDatabase(app, name), keystore)
        val labels = NoteLabels(NoteLabelDatabase(app, "l2-$name"), keystore)
        val history = TranscriptRepository(app, notes, labels)
        notes.put(note("a"))
        labels.put(NoteLabel("a", NoteLabels.hash("words of a"), ok = true), 0)
        keystore.down = true
        assertTrue(history.sweepLabels().isEmpty())
        keystore.down = false
        assertEquals(listOf("a"), history.sweepLabels().map { it.noteId })
    }

    @Test fun `a row that fails to open once is not treated as unreadable by a restore`() = runBlocking {
        val keystore = Flaky(cipher())
        val notes = TranscriptStore(TranscriptDatabase(app, name), keystore)
        val history = TranscriptRepository(app, notes)
        notes.put(note("a"))
        keystore.failures = 1
        val same = history.importBackup(listOf(note("a")))
        assertEquals(0, same.added); assertEquals(1, same.skipped)
        notes.put(note("b", "edited"))
        history.importBackup(listOf(note("b", "from the backup")))
        val copy = notes.ids().single { it.startsWith(RESTORE_PREFIX) }
        // The note on the phone opens, then its copy fails once.
        keystore.reads = 0
        val pointed = object : HistoryCipher by keystore {
            override fun decrypt(encrypted: ByteArray, aad: ByteArray): ByteArray {
                if (String(aad).contains(copy) && failOnCopy) { failOnCopy = false; error("keystore busy") }
                return keystore.decrypt(encrypted, aad)
            }
            var failOnCopy = true
        }
        val second = TranscriptStore(TranscriptDatabase(app, name), pointed)
        second.importBackupMapped(listOf(note("b", "from the backup"))).let { (result, targets) ->
            assertEquals(0, result.added)
            assertEquals("the copy keeps its target, so its versions still merge", copy, targets["b"])
        }
    }

    // The open page and the other screens

    private fun setUpDone() { app.appPrefs().edit().putBoolean("provider_profiles_migrated", true).putString(FirstRun.KEY, "phone").commit() }
    private fun line(count: Int = 1) = app.resources.getQuantityString(R.plurals.notes_unreadable, count, count)
    private fun waitFor(text: String) = compose.waitUntilIdling { compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }

    @Test fun `an open note keeps its typing when its row stops opening`() {
        setUpDone()
        val keystore = Flaky(cipher())
        val notes = TranscriptStore(TranscriptDatabase(app, name), keystore)
        val history = TranscriptRepository(app, notes)
        notes.put(note("n", "Original words."))
        OpenNote.request("n")
        compose.setContent { BabbleFlowApp(app, Routes.HISTORY, history) }
        compose.waitUntilIdling { compose.onAllNodesWithTag("transcript-text").fetchSemanticsNodes().isNotEmpty() }
        compose.awaitNotePageSettled()
        compose.onNodeWithTag("transcript-text").performTextReplacement("Typed and not saved.")
        lost("n")
        val before = keystore.reads
        runBlocking { history.save(note("other"), history.policy()) }
        compose.waitUntilIdling { keystore.reads > before + 1 }
        repeat(20) { compose.waitForIdle(); Thread.sleep(25) }
        compose.onNodeWithTag("transcript-text").assertTextContains("Typed and not saved.")
    }

    @Test fun `an open take whose note will not open is not reported as removed`() {
        setUpDone()
        store.put(note("good")); lost("bad")
        val studio = androidx.lifecycle.ViewModelProvider(app, StudioViewModel.Factory(app, repo))[StudioViewModel::class.java]
        openTake(studio, "bad")
        compose.setContent { BabbleFlowApp(app, repository = repo, studioController = studio) }
        waitFor(line())
        repeat(10) { compose.waitForIdle(); Thread.sleep(25) }
        assertEquals("bad", studio.state.value.entryId)
    }

    /** Puts a saved take on the recorder without running one. */
    private fun openTake(studio: StudioViewModel, id: String) {
        fun field(target: Any, name: String) = target.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(target)
        @Suppress("UNCHECKED_CAST") val state = field(field(studio, "controller")!!, "mutable") as MutableStateFlow<StudioState>
        state.value = state.value.copy(entryId = id)
    }

    @Test fun `Insights and Recap say how many notes could not be read`() {
        compose.setContent { BabbleFlowTheme(false) { InsightsScreen(app, app.appPrefs(), listOf(note("a")), 0, false, "", {}, unreadable = 1) } }
        waitFor(line())
    }

    @Test fun `the recap says how many notes could not be read`() {
        compose.setContent { BabbleFlowTheme(false) { RecapScreen(app, app.appPrefs(), listOf(note("a")), false, "", unreadable = 1) } }
        waitFor(line())
    }

    @Test fun `when nothing opens the app keeps the history error`() {
        setUpDone(); lost("bad")
        compose.setContent { BabbleFlowApp(app, repository = repo) }
        waitFor(app.getString(R.string.l10n_dr_app_history_unreadable))
        waitFor(line())
    }

    @Test fun `a backup says the saved history could not be read`() {
        store.put(note("good")); lost("bad")
        val controller = BackupViewModel(app, repo, object : BackupKeyStore { override fun read() = BackupRecoveryKey.generate(); override fun write(key: String) {} })
        compose.runOnIdle { controller.exportFile(Uri.fromFile(File(app.cacheDir, "${UUID.randomUUID()}.babbleflow"))) }
        compose.waitUntilIdling { controller.state.value.problem && !controller.state.value.busy }
        assertEquals(app.getString(R.string.l10n_dr_app_history_unreadable), controller.state.value.message)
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

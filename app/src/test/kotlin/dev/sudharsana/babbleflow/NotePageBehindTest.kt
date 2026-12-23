package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.crypto.KeyGenerator

/** A note page shows the note as it is now while nothing is typed, however late the list of notes is, and never goes back to older words. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
class NotePageBehindTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val freshPageRead = FreshNotePageReadMemory()
    private val app get() = compose.activity

    /** Holds every read of a note off the test thread while closed, so a test can put the list's reload after whatever it likes. */
    private class Held(private val inner: HistoryCipher) : HistoryCipher {
        @Volatile private var gate: CountDownLatch? = null
        private val testThread = Thread.currentThread()
        override fun encrypt(bytes: ByteArray, aad: ByteArray) = inner.encrypt(bytes, aad)
        override fun decrypt(bytes: ByteArray, aad: ByteArray): ByteArray {
            if (Thread.currentThread() !== testThread) gate?.await(30, TimeUnit.SECONDS)
            return inner.decrypt(bytes, aad)
        }
        fun close() { gate = CountDownLatch(1) }
        fun open() { gate?.countDown(); gate = null }
    }
    private val reads = Held(KeyGenerator.getInstance("AES").apply { init(256) }.generateKey().let { key -> AesHistoryCipher { key } })
    private lateinit var repo: TranscriptRepository
    private var list by mutableStateOf(emptyList<TranscriptEntry>())

    @Before fun setup() {
        awaitStartupStamp(app)
        app.appPrefs().edit().clear().putBoolean("provider_profiles_migrated", true).putString(FirstRun.KEY, "phone").commit()
        repo = TranscriptRepository(app, TranscriptStore(TranscriptDatabase(app, "npb-h-${UUID.randomUUID()}.db"), reads), null,
            NoteVersions(NoteVersionDatabase(app, "npb-v-${UUID.randomUUID()}.db"), reads))
        runBlocking { repo.save(TranscriptEntry(id = "n", text = OLD, original = OLD, title = "Mine"), repo.policy()) }
        list = listOf(entry())
    }
    @After fun cleanup() = reads.open()

    private fun entry() = runBlocking { repo.entry("n")!! }
    private fun editor() = compose.onAllNodesWithTag("transcript-text").fetchSemanticsNodes().firstOrNull()?.config?.getOrNull(SemanticsProperties.EditableText)?.text.orEmpty()
    private fun saveDrawn() = compose.onAllNodesWithTag("note-save").fetchSemanticsNodes().isNotEmpty()
    private fun type(words: String) = compose.onNodeWithTag("transcript-text").performTextReplacement(words)
    private fun save() { compose.tapSaveOnNotePage(); compose.waitUntilIdling { !saveDrawn() } }
    private fun changedElsewhere(words: String) = runBlocking { repo.update("n", words, "Mine", false, "elsewhere") }
    private fun page(): StateRestorationTester {
        val tester = StateRestorationTester(compose)
        tester.setContent { BabbleFlowTheme(false) { NotePage(app, repo, list, "n", {}, {}) } }
        compose.awaitNotePageSettled(); compose.awaitBackgroundWorkDone()
        return tester
    }

    @Test fun `a page back before the list has reloaded catches up when it does`() {
        val requests = MutableSharedFlow<String>(extraBufferCapacity = 4)
        fun ask(screen: String) { compose.runOnIdle { requests.tryEmit(screen) }; compose.waitForIdle() }
        OpenNote.request("n")
        compose.setContent { BabbleFlowApp(compose.activity, Routes.HISTORY, repo, screenRequests = requests) }
        compose.waitUntilIdling { editor() == OLD }
        compose.awaitNotePageSettled()
        ask(Routes.STUDIO)
        compose.waitUntilIdling { compose.onAllNodesWithTag("note-dock").fetchSemanticsNodes().isEmpty() }
        changedElsewhere(NEW)
        reads.close(); compose.waitForIdle()
        OpenNote.request("n"); ask(Routes.HISTORY)
        compose.waitUntilIdling { editor().isNotEmpty() }
        assertEquals("the reload is still held, so the page shows what it had", OLD, editor())
        reads.open()
        compose.waitUntilIdling { editor() == NEW }
        assertFalse("nothing was typed", saveDrawn())
    }

    @Test fun `an open page with nothing typed shows words saved elsewhere`() {
        page()
        changedElsewhere(NEW); list = listOf(entry())
        compose.waitUntilIdling { editor() == NEW }
        compose.awaitBackgroundWorkDone()
        assertFalse(saveDrawn())
    }

    @Test fun `a list that is behind the page's own save does not bring older words back`() {
        page()
        type("first save"); save()
        val behind = entry()
        type("second save"); save()
        list = listOf(behind); compose.awaitBackgroundWorkDone()
        assertEquals("second save", editor()); assertFalse(saveDrawn())
        list = listOf(entry()); compose.awaitBackgroundWorkDone()
        assertEquals("second save", editor()); assertFalse(saveDrawn())
    }

    @Test fun `a page that returns before the list has its own save keeps it`() {
        val tester = page()
        type("first save"); save()
        // Held, so what is on screen is what the page itself brought back.
        reads.close()
        tester.emulateSavedInstanceStateRestore()
        compose.waitUntilIdling { editor().isNotEmpty() }
        assertEquals("first save", editor()); assertFalse("it is saved", saveDrawn())
        reads.open(); compose.awaitBackgroundWorkDone()
        assertEquals("first save", editor()); assertFalse(saveDrawn())
    }

    @Test fun `words being typed stay when the note changes elsewhere, and Save keeps both`() {
        page()
        type("words I typed")
        changedElsewhere(NEW); list = listOf(entry()); compose.awaitBackgroundWorkDone()
        assertEquals("words I typed", editor()); assertTrue(saveDrawn())
        save()
        assertEquals("words I typed", entry().text)
        assertTrue(runBlocking { repo.versionsOf("n") }.any { it.text == NEW })
    }

    @Test fun `typing the old words back after the note changed elsewhere shows the new ones`() {
        page()
        type("words I typed")
        changedElsewhere(NEW); list = listOf(entry()); compose.awaitBackgroundWorkDone()
        assertEquals("words I typed", editor())
        type(OLD)
        compose.waitUntilIdling { editor() == NEW }
        compose.awaitBackgroundWorkDone()
        assertFalse("nothing is typed", saveDrawn())
    }

    @Test fun `a page ahead of its list follows the store back to what the list shows`() {
        val behind = entry()
        changedElsewhere(NEW)
        list = listOf(behind)
        page()
        compose.waitUntilIdling { editor() == NEW }
        // The note goes back before the list ever showed the newer words, so the list's text never changes.
        changedElsewhere(OLD)
        compose.waitUntilIdling { editor() == OLD }
        compose.awaitBackgroundWorkDone()
        assertFalse(saveDrawn())
    }

    private companion object { const val OLD = "um hello there"; const val NEW = "newer words" }
}

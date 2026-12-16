package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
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
import java.util.UUID
import javax.crypto.KeyGenerator

/**
 * The note page with a rewrite chip running (finished look PR 7 review fixes): the page's busy state comes from the state that outlives the page,
 * so a rotation keeps every guard on, and switching notes leaves the other note's busy flag and message alone.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class NoteToolsPageTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val freshPageRead = FreshNotePageReadMemory()
    private val app get() = compose.activity
    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private val cipher = AesHistoryCipher { key }
    private lateinit var repo: TranscriptRepository
    private lateinit var a: TranscriptEntry
    private lateinit var b: TranscriptEntry
    private var oldCleaner: ((android.content.Context) -> DictationCleaner)? = null
    private var shown by mutableStateOf("")

    /** A run that stays "still running" until the test completes [gate]: no delay, so no clock decides whether the page still sees it in flight. */
    private class Fake : DictationCleaner {
        @Volatile var calls = 0
        @Volatile var cancelled = false
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        override suspend fun clean(document: CleanupDocument, route: DictationCleanupRoute, language: String, dictionary: List<String>, progress: (Int) -> Unit): DictationCleanupResult {
            calls++
            try { gate.await() } catch (e: kotlinx.coroutines.CancellationException) { cancelled = true; throw e }
            return DictationCleanupResult("Hello there.", "cleaned", style = PolishStyles.LIGHT, cleanedSections = 1, totalSections = 1)
        }
    }

    @Before fun setup() {
        app.appPrefs().edit().clear().putBoolean("provider_profiles_migrated", true).commit()
        oldCleaner = PolishSample.cleanerFor
        app.saveConnection(ProviderProfile("or", "OpenRouter", "text", "chat", "https://openrouter.ai/api/v1", "m", allowNoKey = true), "")
        PolishFlows.choose(app, true, "or", "m")
        app.saveConnection(ProviderProfile("sp", "Speech", "speech", "transcription", "https://nas.local/v1", "w", allowNoKey = true), "")
        SpeechFlows.save(app, SpeechFlow(2, listOf(FlowStep("sp", addedAt = 1, model = "w")), cloudAllowed = true))
        repo = TranscriptRepository(app, TranscriptStore(TranscriptDatabase(app, "ntp-${UUID.randomUUID()}.db"), cipher), null,
            NoteVersions(NoteVersionDatabase(app, "ntv-${UUID.randomUUID()}.db"), cipher))
        a = TranscriptEntry(id = "note-a", text = "um hello there", original = "um hello there", title = "A")
        b = TranscriptEntry(id = "note-b", text = "other words here", original = "other words here", title = "B")
        runBlocking { assertTrue(repo.save(a, repo.policy())); assertTrue(repo.save(b, repo.policy())) }
        shown = a.id
    }
    @After fun teardown() { oldCleaner?.let { PolishSample.cleanerFor = it } }

    private fun host(c: ComponentActivity) = c.let {
        compose.setContent { BabbleFlowTheme(false) { NotePage(it, repo, listOf(a, b), shown, {}, {}) } }
        compose.awaitNotePageSettled()
    }
    private fun chipReady() = compose.waitUntilIdling { compose.onAllNodes(hasTestTag("tidy-light") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
    private fun holder() = androidx.lifecycle.ViewModelProvider(compose.activity)[NoteToolsHolder::class.java]
    // The editor is off while any change on the page runs (Save is also off with no edits, so it cannot show busy).
    private fun editorEnabled() = compose.onAllNodes(hasTestTag("transcript-text") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
    // The chips live in the Tools sheet. It guards its first double tap window, so the clock runs past it before a tool is tapped.
    private fun openTools() {
        compose.onNodeWithTag("dock-tools").performClick()
        compose.waitUntilIdling { compose.onAllNodesWithTag("note-tools-sheet").fetchSemanticsNodes().isNotEmpty() }
        compose.mainClock.advanceTimeBy(1_000)
    }

    @Test fun `a rotation during a chip run keeps the page guards on and sends nothing again`() {
        val fake = Fake()
        PolishSample.cleanerFor = { fake }
        host(app); openTools(); chipReady()
        compose.onNodeWithTag("tidy-light").performClick()
        compose.waitUntilIdling { fake.calls == 1 }
        compose.activityRule.scenario.recreate()
        host(compose.activity)
        compose.waitUntilIdling { compose.onAllNodesWithTag("tidy-light").fetchSemanticsNodes().isNotEmpty() }
        assertTrue("the run is still in flight", holder().peek(a.id)!!.tidy.busy)
        compose.onNodeWithTag("tidy-light").assertIsNotEnabled()
        compose.onNodeWithTag("tidy-polished").assertIsNotEnabled()
        assertFalse("the editor stays off while the chip runs", editorEnabled())
        fake.gate.complete(Unit)   // the run ends only now, after every check above, however long they took
        compose.waitUntilIdling { compose.onAllNodesWithTag("tidy-keep").fetchSemanticsNodes().isNotEmpty() }
        assertEquals("one tap, one call", 1, fake.calls)
        compose.onNodeWithTag("tidy-discard").performClick()
        compose.waitUntilIdling { editorEnabled() }
    }

    @Test fun `switching notes during a chip run leaves the other note's busy flag and message alone`() {
        val fake = Fake()
        PolishSample.cleanerFor = { fake }
        host(app); openTools(); chipReady()
        compose.onNodeWithTag("tidy-light").performClick()
        compose.waitUntilIdling { fake.calls == 1 }
        shown = b.id
        compose.waitUntilIdling { editorEnabled() }
        assertTrue("note B is free to work", editorEnabled())
        val other = holder().peek(b.id)!!
        assertFalse(other.tidy.held); assertEquals("", other.tidy.message); assertNull(other.tidy.preview)
        // The run is cancelled with its note: wait for that cancel to reach it, then let it end if it were still going and look at the screen.
        compose.waitUntilIdling { fake.cancelled }
        fake.gate.complete(Unit)
        compose.waitForIdle()
        compose.onAllNodesWithTag("tidy-keep").assertCountEquals(0)
        assertNull("A's run was cancelled with its note", other.tidy.preview)
        assertEquals(1, fake.calls)
    }
}

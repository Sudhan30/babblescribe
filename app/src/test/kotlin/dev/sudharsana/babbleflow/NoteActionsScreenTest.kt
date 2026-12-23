package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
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

/** ADR-010 H4: the Keep my words chips in note detail. Waits are in real time, because the plan and the run happen off the main thread. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class NoteActionsScreenTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = compose.activity
    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private val cipher = AesHistoryCipher { key }
    private lateinit var repo: TranscriptRepository
    private lateinit var note: TranscriptEntry
    private var oldCleaner: ((android.content.Context) -> DictationCleaner)? = null
    private val toolsNow get() = androidx.lifecycle.ViewModelProvider(app)[NoteToolsHolder::class.java].stateFor(note.id)
    /** What a finished Keep handed back (the page applies and clears it in the app). */
    private val kept: String? get() = toolsNow.keptText
    /** The last message a chip run or Keep left in the state (the page shows and clears it in the app). */
    private val messages: List<String> get() = listOfNotNull(toolsNow.tidy.message.takeIf { it.isNotBlank() })

    private class Fake(val answer: DictationCleanupResult) : DictationCleaner {
        @Volatile var calls = 0
        /** When set, a run stays "still running" until the test completes it: no delay, so no clock decides whether the next tap sees a run in flight. */
        var gate: kotlinx.coroutines.CompletableDeferred<Unit>? = null
        override suspend fun clean(document: CleanupDocument, route: DictationCleanupRoute, language: String, dictionary: List<String>, progress: (Int) -> Unit): DictationCleanupResult {
            calls++; gate?.await(); return answer
        }
    }

    @Before fun setup() {
        app.appPrefs().edit().clear().putBoolean("provider_profiles_migrated", true).commit()
        oldCleaner = PolishSample.cleanerFor
        app.saveConnection(ProviderProfile("or", "OpenRouter", "text", "chat", "https://openrouter.ai/api/v1", "m", allowNoKey = true), "")
        PolishFlows.choose(app, true, "or", "m")
        app.saveConnection(ProviderProfile("sp", "Speech", "speech", "transcription", "https://nas.local/v1", "w", allowNoKey = true), "")
        SpeechFlows.save(app, SpeechFlow(2, listOf(FlowStep("sp", addedAt = 1, model = "w")), cloudAllowed = true))
        repo = TranscriptRepository(app, TranscriptStore(TranscriptDatabase(app, "na-${UUID.randomUUID()}.db"), cipher), null,
            NoteVersions(NoteVersionDatabase(app, "nv-${UUID.randomUUID()}.db"), cipher))
        note = TranscriptEntry(text = "um hello there", original = "um hello there", title = "Mine")
        runBlocking { assertTrue(repo.save(note, repo.policy())) }
    }
    private val oldRewrite = RewriteRun.call
    @After fun teardown() { oldCleaner?.let { PolishSample.cleanerFor = it }; RewriteRun.call = oldRewrite }

    private var editor by mutableStateOf("um hello there")
    private fun show(fake: Fake, saved: String = "um hello there", lead: @androidx.compose.runtime.Composable () -> Unit = {}, private: Boolean = false) {
        PolishSample.cleanerFor = { fake }
        compose.setContent {
            BabbleFlowTheme(false) {
                val tools = rememberNoteToolsState(note.id)
                NoteTidyActions(app, repo, note.id, saved, editor, tools.tidy.held, privateSession = private, leadingChip = lead, tools = tools)
            }
        }
    }
    private fun lineReady() = compose.waitUntilIdling { compose.onAllNodes(hasTestTag("tidy-line") and !hasText("")).fetchSemanticsNodes().isNotEmpty() }

    @Test fun `the chips name the destination before the tap and are enabled on a saved note`() {
        show(Fake(DictationCleanupResult("Hello there.", "cleaned", style = PolishStyles.LIGHT)))
        lineReady()
        compose.onNodeWithTag("tidy-line").assertTextContains("Sends this note to OpenRouter (openrouter.ai)", substring = true)
        compose.onNodeWithTag("tidy-light").assertIsEnabled(); compose.onNodeWithTag("tidy-polished").assertIsEnabled()
    }
    @Test fun `unsaved edits disable both chips and say why`() {
        editor = "um hello there, edited"
        show(Fake(DictationCleanupResult("x", "cleaned")))
        lineReady()
        compose.onNodeWithTag("tidy-line").assertTextEquals("Save your changes first")
        compose.onNodeWithTag("tidy-light").assertIsNotEnabled(); compose.onNodeWithTag("tidy-polished").assertIsNotEnabled()
    }
    @Test fun `a chip opens a review and nothing changes until Keep`() {
        val fake = Fake(DictationCleanupResult("Hello there.", "cleaned", style = PolishStyles.LIGHT, cleanedSections = 1, totalSections = 1))
        show(fake); lineReady()
        compose.onNodeWithTag("tidy-light").performClick()
        compose.waitUntilIdling { compose.onAllNodesWithTag("tidy-keep").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("tidy-preview").assertTextEquals("Hello there.")
        assertEquals("the note is untouched while the review is open", "um hello there", runBlocking { repo.entry(note.id)!!.text })
        assertTrue(runBlocking { repo.versionsOf(note.id) }.isEmpty())
        compose.onNodeWithTag("tidy-discard").performClick()
        compose.waitUntilIdling { compose.onAllNodesWithTag("tidy-keep").fetchSemanticsNodes().isEmpty() }
        assertEquals("discard writes nothing", "um hello there", runBlocking { repo.entry(note.id)!!.text }); assertNull(kept)
        assertEquals(1, fake.calls)
    }
    @Test fun `Keep writes a light rewrite version and hands the text back`() {
        show(Fake(DictationCleanupResult("Hello there.", "cleaned", style = PolishStyles.LIGHT, cleanedSections = 1, totalSections = 1)))
        lineReady()
        compose.onNodeWithTag("tidy-light").performClick()
        compose.waitUntilIdling { compose.onAllNodesWithTag("tidy-keep").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("tidy-keep").performClick()
        compose.waitUntilIdling { kept != null }
        assertEquals("Hello there.", kept)
        val saved = runBlocking { repo.entry(note.id)!! }
        assertEquals("Hello there.", saved.text); assertEquals("Mine", saved.title)
        val versions = runBlocking { repo.versionsOf(note.id) }
        assertEquals(listOf(VersionKind.TRANSCRIPTION, VersionKind.REWRITE).sorted(), versions.map { it.kind }.sorted()); assertEquals(PolishStyles.LIGHT, versions.inUse(saved).style)
    }
    @Test fun `a raw fallback result shows why and offers no Keep`() {
        show(Fake(DictationCleanupResult("um hello there", "raw_fallback", "Polishing changed too much, so your original words were kept")))
        lineReady()
        compose.onNodeWithTag("tidy-polished").performClick()
        compose.waitUntilIdling { compose.onAllNodesWithTag("tidy-verdict").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("tidy-verdict").assertTextContains("Nothing changed", substring = true)
        compose.onNodeWithTag("tidy-keep").assertDoesNotExist()
        assertEquals("um hello there", runBlocking { repo.entry(note.id)!!.text })
    }
    @Test fun `a note that changed since the screen last read it is not sent`() {
        runBlocking { repo.update(note.id, "um hello there, changed elsewhere", "Mine", false) }
        val fake = Fake(DictationCleanupResult("Hello there.", "cleaned", style = PolishStyles.LIGHT))
        show(fake); lineReady()
        compose.onNodeWithTag("tidy-light").performClick()
        compose.waitUntilIdling { messages.isNotEmpty() }
        assertEquals("Save your changes first", messages.single()); assertEquals("nothing was sent", 0, fake.calls)
        compose.onNodeWithTag("tidy-keep").assertDoesNotExist()
    }
    @Test fun `Keep refuses a note that changed after the run started and writes nothing`() {
        show(Fake(DictationCleanupResult("Hello there.", "cleaned", style = PolishStyles.LIGHT, cleanedSections = 1, totalSections = 1)))
        lineReady()
        compose.onNodeWithTag("tidy-light").performClick()
        compose.waitUntilIdling { compose.onAllNodesWithTag("tidy-keep").fetchSemanticsNodes().isNotEmpty() }
        runBlocking { repo.update(note.id, "um hello there, edited meanwhile", "Mine", false) }
        val versionsBefore = runBlocking { repo.versionsOf(note.id) }.size
        compose.onNodeWithTag("tidy-keep").performClick()
        compose.waitUntilIdling { messages.isNotEmpty() }
        assertEquals("The note changed while this ran. Try again.", messages.last()); assertNull(kept)
        assertEquals("um hello there, edited meanwhile", runBlocking { repo.entry(note.id)!!.text })
        assertEquals(versionsBefore, runBlocking { repo.versionsOf(note.id) }.size)
    }
    @Test fun `a double tap sends once`() {
        val fake = Fake(DictationCleanupResult("Hello there.", "cleaned", style = PolishStyles.LIGHT, cleanedSections = 1, totalSections = 1)).also { it.gate = kotlinx.coroutines.CompletableDeferred() }
        show(fake); lineReady()
        compose.onNodeWithTag("tidy-light").performClick(); compose.onNodeWithTag("tidy-polished").performClick(); compose.onNodeWithTag("tidy-light").performClick()
        fake.gate!!.complete(Unit)   // the first run ends only now, after all three taps, however long they took
        compose.waitUntilIdling { compose.onAllNodesWithTag("tidy-keep").fetchSemanticsNodes().isNotEmpty() }
        assertEquals(1, fake.calls)
    }
    @Test fun `As recognised sits first in the Keep my words row`() {
        show(Fake(DictationCleanupResult("x", "cleaned")), lead = { androidx.compose.material3.AssistChip({}, { androidx.compose.material3.Text("As recognised") }, androidx.compose.ui.Modifier.then(androidx.compose.ui.Modifier.semantics { testTag = "lead" })) })
        lineReady()
        val lead = compose.onNodeWithTag("lead").fetchSemanticsNode().boundsInRoot; val light = compose.onNodeWithTag("tidy-light").fetchSemanticsNode().boundsInRoot
        assertTrue(lead.top < light.top || (lead.top == light.top && lead.left < light.left))
    }
    @Test fun `a note over the limit disables the chips with the reason`() {
        val big = "a".repeat(TidyRun.MAX_CHARS + 1)
        editor = big
        show(Fake(DictationCleanupResult("x", "cleaned")), saved = big)
        lineReady()
        compose.onNodeWithTag("tidy-line").assertTextEquals("This note is too long to polish at once"); compose.onNodeWithTag("tidy-light").assertIsNotEnabled()
    }
    @Test fun `the screen's Private session flag disables a cloud step with its reason`() {
        show(Fake(DictationCleanupResult("x", "cleaned")), private = true)
        lineReady()
        compose.onNodeWithTag("tidy-line").assertTextEquals("Cloud polishing is off while a Private session is on. Finish or discard the recording, or turn the switch off on the Recorder, choose a polishing step on your own network, or choose Remove fillers only."); compose.onNodeWithTag("tidy-light").assertIsNotEnabled()
    }
    private fun writingModel() {
        val p = ProviderProfile("w", "Groq", "text", "chat", "https://api.groq.com/openai/v1", "wm", allowNoKey = true)
        app.saveConnection(p, ""); app.activateText(p, true)
    }
    private fun rewriteReady() = compose.waitUntilIdling { compose.onAllNodes(hasTestTag("rewrite-line") and !hasText("")).fetchSemanticsNodes().isNotEmpty() }

    @Test fun `the Rewrite chips say why they are off when there is no route`() {
        show(Fake(DictationCleanupResult("x", "cleaned")))
        rewriteReady()
        compose.onNodeWithTag("rewrite-line").assertTextEquals(RewriteRun.NEEDS_SERVER)
        compose.onNodeWithTag("rewrite-concise").assertIsNotEnabled(); compose.onNodeWithTag("rewrite-summary").assertIsNotEnabled()
    }
    @Test fun `the Rewrite chips name the destination before the tap`() {
        writingModel()
        show(Fake(DictationCleanupResult("x", "cleaned")))
        rewriteReady()
        compose.onNodeWithTag("rewrite-line").assertTextContains("Make concise and Summarize: Sends this note to Groq (api.groq.com)", substring = true)
        compose.onNodeWithTag("rewrite-concise").assertIsEnabled(); compose.onNodeWithTag("rewrite-summary").assertIsEnabled()
    }
    @Test fun `Make concise reviews, and Keep writes a concise rewrite version`() {
        writingModel()
        RewriteRun.call = { _, _, format, _, _ -> assertEquals("concise", format); "Hello." }
        show(Fake(DictationCleanupResult("x", "cleaned")))
        rewriteReady()
        compose.onNodeWithTag("rewrite-concise").performClick()
        compose.waitUntilIdling { compose.onAllNodesWithTag("tidy-keep").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("tidy-preview").assertTextEquals("Hello.")
        assertEquals("um hello there", runBlocking { repo.entry(note.id)!!.text })
        compose.onNodeWithTag("tidy-keep").performClick()
        compose.waitUntilIdling { kept != null }
        val versions = runBlocking { repo.versionsOf(note.id) }
        val inUse = versions.inUse(runBlocking { repo.entry(note.id)!! })
        assertEquals("concise", inUse.style); assertEquals(VersionKind.REWRITE, inUse.kind)
        assertEquals("Hello.", runBlocking { repo.entry(note.id)!!.text })
    }
    @Test fun `a refused Summarize shows why and offers no Keep`() {
        writingModel()
        RewriteRun.call = { _, _, _, _, _ -> throw IllegalArgumentException(TranscriptRewrite.DROPPED_NEGATION) }
        show(Fake(DictationCleanupResult("x", "cleaned")))
        rewriteReady()
        compose.onNodeWithTag("rewrite-summary").performClick()
        compose.waitUntilIdling { compose.onAllNodesWithTag("tidy-verdict").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("tidy-verdict").assertTextEquals(TranscriptRewrite.DROPPED_NEGATION); compose.onNodeWithTag("tidy-keep").assertDoesNotExist()
    }
}

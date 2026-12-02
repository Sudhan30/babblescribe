package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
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
 * Design share-audio-in, Q5: a note kept off the cloud (`shared_local`) asks "This note was kept off the cloud. Send it to X?" before any tool sends
 * its words to a cloud connection, and asks for nothing else. The rule is one object ([SharedNoteSend]); these tests pin it for every source and for
 * the Keep my words chips, Create draft and Transcribe again on the real screens.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SharedNoteToolsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = compose.activity
    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private val cipher = AesHistoryCipher { key }
    private lateinit var repo: TranscriptRepository
    private lateinit var note: TranscriptEntry
    private var oldCleaner: ((android.content.Context) -> DictationCleaner)? = null
    private val oldRewrite = RewriteRun.call
    private var rewrites = 0

    private class Fake : DictationCleaner {
        @Volatile var calls = 0
        override suspend fun clean(document: CleanupDocument, route: DictationCleanupRoute, language: String, dictionary: List<String>, progress: (Int) -> Unit): DictationCleanupResult {
            calls++; return DictationCleanupResult("Hello there.", "cleaned", style = PolishStyles.LIGHT, cleanedSections = 1, totalSections = 1)
        }
    }

    @Before fun setup() {
        app.appPrefs().edit().clear().putBoolean("provider_profiles_migrated", true).commit()
        oldCleaner = PolishSample.cleanerFor
        app.saveConnection(ProviderProfile("sp", "Speech", "speech", "transcription", "https://nas.local/v1", "w", allowNoKey = true), "")
        SpeechFlows.save(app, SpeechFlow(2, listOf(FlowStep("sp", addedAt = 1, model = "w")), cloudAllowed = true))
        repo = TranscriptRepository(app, TranscriptStore(TranscriptDatabase(app, "snt-${UUID.randomUUID()}.db"), cipher), null, NoteVersions(NoteVersionDatabase(app, "snv-${UUID.randomUUID()}.db"), cipher))
        note = TranscriptEntry(text = "um hello there", original = "um hello there", title = "Mine", source = TranscriptSource.SHARED_LOCAL)
        runBlocking { assertTrue(repo.save(note, repo.policy())) }
        rewrites = 0
        RewriteRun.call = { _, _, _, _, _ -> rewrites++; "Hello." }
    }
    @After fun teardown() { oldCleaner?.let { PolishSample.cleanerFor = it }; RewriteRun.call = oldRewrite }

    private fun cloudPolish() { app.saveConnection(ProviderProfile("or", "OpenRouter", "text", "chat", "https://openrouter.ai/api/v1", "m", allowNoKey = true), ""); PolishFlows.choose(app, true, "or", "m") }
    private fun ownNetworkPolish() { app.saveConnection(ProviderProfile("home", "Home box", "text", "chat", "https://192.168.1.20:8000/v1", "m", allowNoKey = true), ""); PolishFlows.choose(app, true, "home", "m") }
    private fun cloudWriting() { val p = ProviderProfile("w", "Groq", "text", "chat", "https://api.groq.com/openai/v1", "wm", allowNoKey = true); app.saveConnection(p, ""); app.activateText(p, true) }

    private var editor by mutableStateOf("um hello there")
    private fun showChips(fake: Fake, source: String) {
        PolishSample.cleanerFor = { fake }
        compose.setContent {
            BabbleFlowTheme(false) {
                val tools = rememberNoteToolsState(note.id)
                NoteTidyActions(app, repo, note.id, "um hello there", editor, tools.tidy.held, tools = tools, source = source)
            }
        }
        compose.waitUntilIdling { compose.onAllNodes(hasTestTag("tidy-line") and !hasText("")).fetchSemanticsNodes().isNotEmpty() }
        compose.waitUntilIdling { compose.onAllNodes(hasTestTag("rewrite-line") and !hasText("")).fetchSemanticsNodes().isNotEmpty() }
    }
    private fun exists(tag: String) = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
    private fun text(tag: String) = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().firstOrNull()?.config?.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }.orEmpty()
    private fun armed(tag: String) = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().firstOrNull()?.config?.contains(SemanticsProperties.Disabled) == false

    // ---- the rule itself, for every source and destination ----

    @Test fun `the question applies to shared_local and to no other source`() {
        val sources = listOf("studio", "overlay", "keyboard", "meeting", TranscriptSource.SHARED, TranscriptSource.SHARED_LOCAL, "something_new", "")
        sources.forEach { source -> assertEquals(source, source == TranscriptSource.SHARED_LOCAL, SharedNoteSend.needsConfirm(source, "Groq")) }
        assertFalse("a null source is an ordinary note", SharedNoteSend.needsConfirm(null, "Groq"))
    }
    @Test fun `no cloud destination never asks, even on shared_local`() {
        assertFalse(SharedNoteSend.needsConfirm(TranscriptSource.SHARED_LOCAL, null))
        assertFalse(SharedNoteSend.needsConfirm(TranscriptSource.SHARED_LOCAL, ""))
        // The phone, the paired server and an address on the user's own network name no cloud connection.
        assertNull(SharedNoteSend.cloudName(DictationCleanupRoute(onPhone = true)))
        assertNull(SharedNoteSend.cloudName(DictationCleanupRoute(phoneModel = true)))
        assertNull(SharedNoteSend.cloudName(DictationCleanupRoute(paired = ServerConfig("http://192.168.1.5:8000", allowHttp = true))))
        assertNull(SharedNoteSend.cloudName(ProviderProfile("home", "Home box", "text", "chat", "https://192.168.1.20:8000/v1", "m", allowNoKey = true)))
        assertNull(SharedNoteSend.cloudName(ProviderProfile(PAIRED_SERVER_ID, "My server", "text", "chat", "https://example.com/v1", "m", allowNoKey = true)))
        assertEquals("OpenRouter (openrouter.ai)", SharedNoteSend.cloudName(ProviderProfile("or", " OpenRouter ", "text", "chat", "https://openrouter.ai/api/v1", "m", allowNoKey = true)))
        assertEquals("Groq (api.groq.com)", SharedNoteSend.cloudName(DictationCleanupRoute(profile = ProviderProfile("w", "Groq", "text", "chat", "https://api.groq.com/openai/v1", "m", allowNoKey = true))))
    }
    @Test fun `a destination checked again at send time must be no cloud or the one the user agreed to`() {
        assertTrue(SharedNoteSend.sameAsConfirmed("Groq", "Groq"))
        assertTrue(SharedNoteSend.sameAsConfirmed("Groq", null))
        assertFalse(SharedNoteSend.sameAsConfirmed("Groq", "OpenRouter"))
        assertFalse(SharedNoteSend.sameAsConfirmed(null, "OpenRouter"))
    }

    // ---- Keep my words chips ----

    @Test fun `Polish on a shared_local note asks first, sends nothing before Send, then sends once`() {
        cloudPolish(); val fake = Fake(); showChips(fake, TranscriptSource.SHARED_LOCAL)
        compose.onNodeWithTag("tidy-polished").performClick()
        compose.waitUntilIdling { exists("shared-send-line") }
        assertEquals("This note was kept off the cloud. Send it to OpenRouter (openrouter.ai)?", text("shared-send-text"))
        assertEquals("nothing leaves before the answer", 0, fake.calls)
        compose.waitUntilIdling { armed("shared-send-yes") }
        compose.onNodeWithTag("shared-send-yes").performClick()
        compose.waitUntilIdling { exists("tidy-keep") }
        assertEquals(1, fake.calls); assertFalse(exists("shared-send-line"))
    }
    @Test fun `Cancel sends nothing and closes the question`() {
        cloudPolish(); val fake = Fake(); showChips(fake, TranscriptSource.SHARED_LOCAL)
        compose.onNodeWithTag("tidy-light").performClick()
        compose.waitUntilIdling { exists("shared-send-line") }
        compose.onNodeWithTag("shared-send-cancel").performClick()
        compose.waitForIdle()
        assertFalse(exists("shared-send-line")); assertEquals(0, fake.calls); assertFalse(exists("tidy-keep"))
    }
    @Test fun `Summarize and Make concise ask on shared_local and send only after Send`() {
        cloudWriting(); val fake = Fake(); showChips(fake, TranscriptSource.SHARED_LOCAL)
        compose.onNodeWithTag("rewrite-summary").performClick()
        compose.waitUntilIdling { exists("shared-send-line") }
        assertEquals("This note was kept off the cloud. Send it to Groq (api.groq.com)?", text("shared-send-text")); assertEquals(0, rewrites)
        compose.waitUntilIdling { armed("shared-send-yes") }
        compose.onNodeWithTag("shared-send-yes").performClick()
        compose.waitUntilIdling { exists("tidy-keep") }
        assertEquals(1, rewrites)
    }
    @Test fun `a chip that goes to an address on the user's own network sends without the question on shared_local`() {
        ownNetworkPolish(); val fake = Fake(); showChips(fake, TranscriptSource.SHARED_LOCAL)
        compose.onNodeWithTag("tidy-polished").performClick()
        compose.waitUntilIdling { exists("tidy-keep") }
        assertFalse(exists("shared-send-line")); assertEquals(1, fake.calls)
    }
    private fun ordinarySource(source: String) {
        cloudPolish(); val fake = Fake(); showChips(fake, source)
        compose.onNodeWithTag("tidy-polished").performClick()
        compose.waitUntilIdling { exists("tidy-keep") }
        assertFalse("no question for $source", exists("shared-send-line")); assertEquals(source, 1, fake.calls)
    }
    @Test fun `a studio note sends a cloud chip without the question`() = ordinarySource("studio")
    @Test fun `an overlay note sends a cloud chip without the question`() = ordinarySource("overlay")
    @Test fun `a keyboard note sends a cloud chip without the question`() = ordinarySource("keyboard")
    @Test fun `a shared note that may use the cloud sends a cloud chip without the question`() = ordinarySource(TranscriptSource.SHARED)

    // ---- Create draft ----

    @Test fun `Create draft on a shared_local note asks before sending to a cloud writing connection`() {
        cloudWriting()
        compose.setContent { BabbleFlowTheme(false) { TextTools(app, "um hello there", {}, privateSession = false, source = TranscriptSource.SHARED_LOCAL) } }
        compose.onNodeWithText("Create email draft").performClick()
        compose.waitUntilIdling { exists("shared-send-line") }
        assertEquals("This note was kept off the cloud. Send it to Groq (api.groq.com)?", text("shared-send-text"))
        compose.onNodeWithTag("shared-send-cancel").performClick()
        compose.waitForIdle()
        assertFalse(exists("shared-send-line"))
        compose.onNodeWithText("Create email draft").assertIsEnabled()
    }
    @Test fun `Create draft on an ordinary note does not ask`() {
        cloudWriting()
        compose.setContent { BabbleFlowTheme(false) { TextTools(app, "um hello there", {}, privateSession = false, source = "studio") } }
        compose.onNodeWithText("Create email draft").performClick()
        compose.waitForIdle()
        assertFalse(exists("shared-send-line"))
    }

    // ---- Transcribe again ----

    private val record = VoiceRecording("rec-1", 1_700_000_000_000, 16000, frames = 16000L * 270, status = "complete")
    private fun showSheet(source: String) { compose.setContent { BabbleFlowTheme(false) { TranscribeAgainSheetFor(app, record, source, {}, {}) } } }

    @Test fun `Transcribe again on shared_local names the cloud connections of the setup it will use, and Send replaces the label`() {
        Connections.save(app, Connection("groq", "Groq", ConnectionKind.OPENAI_COMPATIBLE, "https://api.groq.com/openai/v1", allowNoKey = true, preset = "Groq"), "")
        SpeechFlows.save(app, SpeechFlow(2, listOf(FlowStep("sp", addedAt = 1, model = "w"), FlowStep("groq", addedAt = 2, model = "m")), cloudAllowed = true))
        showSheet(TranscriptSource.SHARED_LOCAL)
        compose.onNodeWithText("Use current setup").performClick()
        compose.onNodeWithTag("shared-send-line").assertTextEquals("This note was kept off the cloud. Send it to Groq (api.groq.com)?")
        compose.onAllNodesWithText("Send").filterToOne(hasClickAction()).assertExists()
    }
    @Test fun `Transcribe again on shared_local with no cloud connection shows no question`() {
        showSheet(TranscriptSource.SHARED_LOCAL)
        compose.onNodeWithText("Use current setup").performClick()
        compose.onNodeWithTag("shared-send-line").assertDoesNotExist()
        compose.onAllNodesWithText("Transcribe again").filterToOne(hasClickAction()).assertExists()
    }
    @Test fun `Transcribe again on an ordinary note never shows the question`() {
        Connections.save(app, Connection("groq", "Groq", ConnectionKind.OPENAI_COMPATIBLE, "https://api.groq.com/openai/v1", allowNoKey = true, preset = "Groq"), "")
        SpeechFlows.save(app, SpeechFlow(2, listOf(FlowStep("sp", addedAt = 1, model = "w"), FlowStep("groq", addedAt = 2, model = "m")), cloudAllowed = true))
        showSheet("studio")
        compose.onNodeWithText("Use current setup").performClick()
        compose.onNodeWithTag("shared-send-line").assertDoesNotExist()
    }
    @Test fun `a shared note starts Transcribe again with polishing off`() {
        var ran: RouteOverride? = null
        compose.setContent { BabbleFlowTheme(false) { TranscribeAgainSheetFor(app, record, TranscriptSource.SHARED, {}, { ran = it }) } }
        compose.onNodeWithText("Use current setup").performClick()
        compose.mainClock.advanceTimeBy(400); compose.waitForIdle()
        compose.onAllNodesWithText("Transcribe again").filterToOne(hasClickAction()).performClick()
        assertEquals(PolishChoice.Off, ran!!.polish)
    }

    @Test fun `Studio gives its tools the source of the note, so Create draft asks there too`() {
        // Studio passes state.source to TextTools: a state for a shared_local note asks, one for a recorded take does not.
        cloudWriting()
        compose.setContent { BabbleFlowTheme(false) { TextTools(app, "um hello there", {}, privateSession = false, source = StudioState(source = TranscriptSource.SHARED_LOCAL).source) } }
        compose.onNodeWithText("Create email draft").performClick()
        compose.waitUntilIdling { exists("shared-send-line") }
    }
}

package dev.sudharsana.babbleflow

import android.Manifest
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.text.AnnotatedString
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.crypto.KeyGenerator

/** Words typed on the Recorder and not saved stay until a save, a close or a new recording the person agreed to. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class RecorderDraftTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private lateinit var history: TranscriptRepository
    private lateinit var studio: StudioViewModel
    private lateinit var route: StudioRoute
    private val gate = Gate()

    /** The history's cipher, able to hold one call until the test lets it go, so a save or a read is caught in the middle. */
    private class Gate : HistoryCipher {
        private val inner = AesHistoryCipher(KeyGenerator.getInstance("AES").apply { init(256) }.generateKey().let { key -> { key } })
        @Volatile private var holds: String? = null
        var reached = CountDownLatch(1); private set
        private var release = CountDownLatch(1)
        @Volatile private var fails = false
        fun hold(call: String) { reached = CountDownLatch(1); release = CountDownLatch(1); fails = false; holds = call }
        fun letGo() = release.countDown()
        /** The held call throws once let go, as a full disk would. */
        fun letGoAndFail() { fails = true; release.countDown() }
        private fun pass(call: String) {
            if (holds != call) return
            holds = null; reached.countDown(); check(release.await(20, TimeUnit.SECONDS))
            if (fails) { fails = false; throw java.io.IOException("disk full") }
        }
        override fun encrypt(bytes: ByteArray, aad: ByteArray): ByteArray { pass("write"); return inner.encrypt(bytes, aad) }
        override fun decrypt(bytes: ByteArray, aad: ByteArray): ByteArray { pass("read"); return inner.decrypt(bytes, aad) }
    }
    private val originalExpansions = CorrectionOffers.expansionSource
    private val spoken = "Hello world."
    private val database = "rd-${UUID.randomUUID()}.db"

    private class Mic : StudioAudioSource {
        var complete: ((CapturedAudio) -> Unit)? = null
        override fun start(onLevel: (Float, Long) -> Unit, onComplete: (CapturedAudio) -> Unit, onError: (String) -> Unit) { complete = onComplete; onLevel(.65f, 1000) }
        override fun stop() { complete!!(CapturedAudio(TestPcm.speech1s())) }
        override fun cancel() {}
    }

    @Before fun setup() {
        val c = compose.activity; c.appPrefs().edit().clear().commit()
        shadowOf(c.application).grantPermissions(Manifest.permission.RECORD_AUDIO)
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        history = TranscriptRepository(c, TranscriptStore(TranscriptDatabase(c, database), gate), null,
            NoteVersions(NoteVersionDatabase(c, "rdv-${UUID.randomUUID()}.db"), AesHistoryCipher { key }))
        val profile = ProviderProfile("fixture", "My GPU", "speech", "transcription", "https://speech.example/v1", "whisper-large-v3", allowNoKey = true)
        c.saveConnection(profile, ""); c.activateSpeech(profile)
        route = StudioRoute(false, profile.model, profile.name, profile.speechConfig())
        studio = StudioViewModel(c, history, { Mic() }, StudioSpeechProcessor { _, _ -> StudioText(spoken, language = "en") }, { route }, { true })
    }
    @After fun restore() { gate.letGo(); CorrectionOffers.expansionSource = originalExpansions }

    private var shown by mutableStateOf(true)
    private fun screen() {
        compose.setContent { BabbleFlowTheme(false) { if (shown) StudioScreen(compose.activity, compose.activity.appPrefs(), history, studio, true, {}, {}) } }
        take()
    }
    private fun take() {
        compose.startRecordingOnScreen(compose.activity, studio)
        compose.onNodeWithContentDescription("Stop and transcribe").performScrollTo().performClick()
        compose.waitUntilIdling { studio.state.value.phase == StudioPhase.READY && studio.state.value.entryId != null }
        compose.waitUntilIdling { editor() == spoken }
    }
    private fun editor() = compose.onAllNodesWithTag("result-text").fetchSemanticsNodes().firstOrNull()?.config?.getOrNull(SemanticsProperties.EditableText)?.text
    private fun type(words: String) { compose.onNodeWithTag("result-text").performScrollTo().performTextReplacement(words); compose.waitForIdle() }
    private fun leaveAndReturn() {
        compose.runOnIdle { shown = false }; compose.waitUntilIdling { editor() == null }
        compose.runOnIdle { shown = true }; compose.waitForIdle()
    }
    private fun noteText() = runBlocking { history.entry(studio.state.value.entryId!!)!!.text }
    private fun saveChanges() {
        compose.onNodeWithText("Save changes").performScrollTo().performClick()
        compose.waitUntilIdling { !studio.state.value.draftDirty }
    }

    private fun historyOn(on: Boolean) { compose.activity.appPrefs().edit().putBoolean("save_history", on).commit() }
    /** A finished take that is not a note yet (history was off for it), its words edited, so the screen offers Save as note. */
    private fun unsavedTake() {
        historyOn(false)
        compose.setContent { BabbleFlowTheme(false) { if (shown) StudioScreen(compose.activity, compose.activity.appPrefs(), history, studio, true, {}, {}) } }
        compose.startRecordingOnScreen(compose.activity, studio)
        compose.onNodeWithContentDescription("Stop and transcribe").performScrollTo().performClick()
        compose.waitUntilIdling { studio.state.value.phase == StudioPhase.READY && editor() == spoken }
        assertNull(studio.state.value.entryId)
        historyOn(true)
    }
    /** Taps [button] and returns once its write is held in the history. */
    private fun tapAndHold(button: String) {
        gate.hold("write")
        compose.onNodeWithText(button).performScrollTo().performClick()
        compose.waitUntilIdling { gate.reached.count == 0L }
    }
    private fun entries() = runBlocking { history.entries() }
    private fun assertStillUnsaved(words: String) {
        compose.waitForIdle()
        assertEquals(words, editor())
        assertEquals(words, studio.state.value.draft)
        assertTrue(studio.state.value.draftDirty)
        assertEquals(TakeHold.DRAFT, studio.takeHeldFor(""))
    }
    /** The controller's running coroutines: a save tapped now is the one that is added to them. */
    private fun jobs(): Set<Job> {
        fun field(target: Any, name: String) = target::class.java.getDeclaredField(name).apply { isAccessible = true }.get(target)
        val scope = field(field(studio, "controller")!!, "sessionScope") as CoroutineScope
        return scope.coroutineContext[Job]!!.children.toSet()
    }

    @Test fun `words typed while Save as note runs stay on screen as unsaved, and the note holds what was being saved`() {
        unsavedTake(); type("first fix")
        tapAndHold("Save as note")
        type("first fix and more")
        gate.letGo()
        compose.waitUntilIdling { !studio.state.value.saving && studio.state.value.entryId != null }
        assertStillUnsaved("first fix and more")
        assertEquals("first fix", noteText())
        assertEquals("first fix", studio.state.value.text?.text)
        assertEquals(NoteLabels.hash("first fix"), studio.state.value.draftBase)
        saveChanges()
        assertEquals("first fix and more", noteText())
    }

    @Test fun `words typed while a failing Save as note runs stay on screen as unsaved`() {
        unsavedTake(); type("first fix")
        tapAndHold("Save as note")
        type("first fix and more")
        gate.letGoAndFail()
        compose.waitUntilIdling { !studio.state.value.saving }
        assertStillUnsaved("first fix and more")
        assertNull(studio.state.value.entryId)
        assertEquals("the take keeps its own text", spoken, studio.state.value.text?.text)
        assertTrue(entries().isEmpty())
        compose.onNodeWithText("Save as note").performScrollTo().performClick()
        compose.waitUntilIdling { studio.state.value.entryId != null }
        assertEquals("first fix and more", noteText())
    }

    @Test fun `words typed while Save changes runs stay on screen as unsaved, and the note holds what was being saved`() {
        screen(); type("first fix")
        tapAndHold("Save changes")
        type("first fix and more")
        gate.letGo()
        compose.waitUntilIdling { studio.state.value.text?.text == "first fix" }
        assertStillUnsaved("first fix and more")
        assertEquals("first fix", noteText())
    }

    @Test fun `words typed while a failing Save changes runs stay on screen as unsaved`() {
        screen(); type("first fix")
        tapAndHold("Save changes")
        type("first fix and more")
        gate.letGoAndFail()
        val failed = compose.activity.getString(R.string.l10n_dr_st_save_failed)
        compose.waitUntilIdling { compose.onAllNodesWithText(failed).fetchSemanticsNodes().isNotEmpty() }
        assertStillUnsaved("first fix and more")
        assertEquals(spoken, noteText())
        assertEquals(spoken, studio.state.value.text?.text)
    }

    @Test fun `words put back while Save changes runs stay as unsaved, not replaced by what was saved`() {
        screen(); type("first fix")
        tapAndHold("Save changes")
        type(spoken)
        gate.letGo()
        compose.waitUntilIdling { studio.state.value.text?.text == "first fix" }
        assertStillUnsaved(spoken)
        assertEquals("first fix", noteText())
        saveChanges()
        assertEquals(spoken, noteText())
    }

    @Test fun `words put back during a save are still asked about before Close result or New recording drops them`() {
        screen(); type("first fix")
        tapAndHold("Save changes")
        type(spoken)
        for (button in listOf(R.string.l10n_st_close_result, R.string.l10n_st_new_recording)) {
            compose.onNodeWithText(compose.activity.getString(button)).performScrollTo().performClick()
            compose.waitForIdle()
            val question = if (button == R.string.l10n_st_close_result) "close-result-keep" else "new-recording-keep"
            compose.onNodeWithTag(question).performClick()
            compose.waitForIdle()
            assertEquals(StudioPhase.READY, studio.state.value.phase)
        }
        gate.letGo()
        compose.waitUntilIdling { studio.state.value.text?.text == "first fix" }
        assertStillUnsaved(spoken)
    }

    @Test fun `words put back while a failing Save changes runs leave nothing unsaved`() {
        screen(); type("first fix")
        tapAndHold("Save changes")
        type(spoken)
        gate.letGoAndFail()
        val failed = compose.activity.getString(R.string.l10n_dr_st_save_failed)
        compose.waitUntilIdling { compose.onAllNodesWithText(failed).fetchSemanticsNodes().isNotEmpty() }
        compose.waitForIdle()
        assertEquals(spoken, editor())
        assertFalse(studio.state.value.draftDirty)
        assertNull(studio.state.value.pendingSave)
    }

    @Test fun `words put back while Save as note runs stay as unsaved, not replaced by what was saved`() {
        unsavedTake(); type("first fix")
        tapAndHold("Save as note")
        type(spoken)
        gate.letGo()
        compose.waitUntilIdling { !studio.state.value.saving && studio.state.value.entryId != null }
        assertStillUnsaved(spoken)
        assertEquals("first fix", noteText())
    }

    @Test fun `one note that cannot be read does not stop Save changes`() {
        screen()
        val lostKey = AesHistoryCipher(KeyGenerator.getInstance("AES").apply { init(256) }.generateKey().let { key -> { key } })
        TranscriptStore(TranscriptDatabase(compose.activity, database), lostKey)
            .put(TranscriptEntry(id = UUID.randomUUID().toString(), createdAt = 1, text = "lost words", original = "lost words", provider = "Groq", model = "whisper-large-v3"))
        type("first fix")
        saveChanges()
        assertEquals("first fix", noteText())
    }

    private fun aSaveEndsInANewTake(fail: Boolean) {
        unsavedTake(); type("first fix")
        val before = jobs()
        tapAndHold("Save as note")
        val save = (jobs() - before).single()
        compose.runOnUiThread { studio.start() }
        compose.waitUntilIdling { studio.state.value.phase == StudioPhase.RECORDING }
        val taking = studio.state.value
        if (fail) gate.letGoAndFail() else gate.letGo()
        compose.waitUntilIdling { save.isCompleted }
        compose.waitForIdle()
        assertEquals("nothing of the new take changed", taking, studio.state.value)
        assertEquals(if (fail) emptyList<String>() else listOf("first fix"), entries().map { it.text })
    }
    @Test fun `a save that finishes after a new take began changes nothing of it`() = aSaveEndsInANewTake(fail = false)
    @Test fun `a save that fails after a new take began changes nothing of it`() = aSaveEndsInANewTake(fail = true)

    @Test fun `typed words outlast the screen and still hold off a new take`() {
        screen(); type("words I typed")
        leaveAndReturn()
        assertEquals("words I typed", editor())
        assertEquals(TakeHold.DRAFT, studio.takeHeldFor(""))
        assertTrue(studio.state.value.holdsUnsavedText)
        assertEquals("nothing was saved without asking", spoken, noteText())
        saveChanges()
        assertEquals("words I typed", noteText())
        assertEquals(TakeHold.NONE, studio.takeHeldFor(""))
    }

    @Test fun `an edit on a saved take can be dropped with Close result`() {
        screen()
        val id = studio.state.value.entryId!!
        compose.onAllNodesWithTag("close-result").assertCountEquals(0)
        type("")
        compose.onNodeWithTag("close-result").performScrollTo().performClick()
        compose.onNodeWithTag("close-result-confirm").performClick()
        compose.waitUntilIdling { editor() == null }
        assertEquals(TakeHold.NONE, studio.takeHeldFor(""))
        assertEquals(spoken, runBlocking { history.entry(id)!!.text })
    }

    @Test fun `a meeting does not replace words typed on the Recorder and not saved`() {
        val c = compose.activity
        val controller = StudioController(c, history, { Mic() }, StudioSpeechProcessor { _, _ -> StudioText(spoken, language = "en") }, { route }, { true },
            meetingStore = { MeetingTestSupport.meetings(c) }, recordings = { MeetingTestSupport.library() }, visible = { true })
        studio = StudioViewModel(controller, false)
        try {
            screen(); type("words I typed")
            var result: MeetingStart? = null
            compose.runOnUiThread { result = controller.startMeeting() }
            assertEquals(MeetingStart.Refused("Finish the last take in BabbleScribe first"), result)
            assertEquals("words I typed", controller.state.value.draft)
            type(spoken)
            compose.runOnUiThread { result = controller.startMeeting() }
            assertEquals(MeetingStart.Started, result)
        } finally { compose.runOnUiThread { controller.close() } }
    }

    @Test fun `leaving while Save changes runs still leaves the words saved, not held`() {
        screen(); type("words I typed")
        gate.hold("write")
        compose.onNodeWithText("Save changes").performScrollTo().performClick()
        compose.waitUntilIdling { gate.reached.count == 0L }
        compose.runOnIdle { shown = false }; compose.waitUntilIdling { editor() == null }
        gate.letGo()
        compose.waitUntilIdling { !studio.state.value.draftDirty }
        assertEquals("words I typed", noteText())
        assertEquals("words I typed", studio.state.value.text?.text)
    }

    @Test fun `Save changes writes the note that was tapped, also when the take is gone by the time it is read`() {
        screen(); type("words I typed")
        val tapped = studio.state.value.entryId!!
        gate.hold("read")
        compose.onNodeWithText("Save changes").performScrollTo().performClick()
        compose.waitUntilIdling { gate.reached.count == 0L }
        compose.runOnUiThread { studio.cancel() }; compose.waitUntilIdling { editor() == null }
        gate.letGo()
        compose.waitUntilIdling { runBlocking { history.entry(tapped)!!.text } == "words I typed" }
    }

    @Test fun `words the take did not keep do not stay in the box`() {
        screen()
        val box = compose.onNodeWithTag("result-text").fetchSemanticsNode()
        compose.runOnUiThread { studio.cancel(); box.config[SemanticsActions.SetText].action!!(AnnotatedString("late words")) }
        compose.waitForIdle()
        assertNull(studio.state.value.draft)
        take()
        assertEquals(spoken, editor())
    }

    @Test fun `typing the words back after a rewrite counts as typing again`() {
        screen()
        val id = studio.state.value.sessionId
        compose.runOnUiThread { studio.setDraft(id, "A rewrite.", typed = false) }
        assertTrue(studio.state.value.draftRewritten)
        compose.runOnUiThread { studio.setDraft(id, spoken) }
        assertFalse(studio.state.value.draftRewritten)
    }

    @Test fun `Save after Retry polishing keeps the polished words as their own version`() {
        val c = compose.activity
        val text = ProviderProfile("cleanup", "Cleanup", "text", "chat", "https://cleanup.local/v1", "model", allowNoKey = true)
        c.saveConnection(text, ""); PolishFlows.choose(c, true, text.id, text.model)
        val polishing = route.copy(automaticCleanup = CleanupRouting.capture(c))
        val polished = "Polished words."
        var runs = 0
        val controller = StudioController(c, history, { Mic() }, StudioSpeechProcessor { _, _ -> StudioText(spoken, language = "en") }, { polishing }, { true },
            DictationCleaner { doc, _, _, _, _ -> if (++runs == 1) DictationCleanupResult(doc.preview(true), "raw_fallback", "Polishing unavailable") else DictationCleanupResult(polished, "cleaned") })
        studio = StudioViewModel(controller, false)
        try {
            screen()
            val id = studio.state.value.entryId!!
            // The polished words are an edit version of the note first, so the polish that follows lands on an edit a later save could merge into.
            type(polished); saveChanges()
            type(spoken); saveChanges()
            type("words I typed")
            compose.runOnUiThread { studio.retryCleanup() }
            compose.waitUntilIdling { studio.state.value.phase == StudioPhase.READY && studio.state.value.text?.text == polished }
            compose.waitUntilIdling { editor() == "words I typed" }
            saveChanges()
            val versions = runBlocking { history.versionsOf(id) }.map { it.text }
            assertEquals("words I typed", noteText())
            assertTrue(versions.toString(), polished in versions)
        } finally { controller.close() }
    }

    @Test fun `typed words outlast a rotation`() {
        val restoration = StateRestorationTester(compose)
        restoration.setContent { BabbleFlowTheme(false) { StudioScreen(compose.activity, compose.activity.appPrefs(), history, studio, true, {}, {}) } }
        take(); type("words I typed")
        restoration.emulateSavedInstanceStateRestore(); compose.waitForIdle()
        assertEquals("words I typed", editor())
    }

    @Test fun `typing the saved words back is no draft, and a cancel or a new take ends one`() {
        screen(); type("words I typed"); type(spoken)
        assertFalse(studio.state.value.draftDirty); assertNull(studio.state.value.draft)
        type("words I typed")
        compose.runOnUiThread { studio.cancel() }; compose.waitForIdle()
        assertNull(studio.state.value.draft); assertFalse(studio.state.value.draftDirty)
        take()
        assertEquals(spoken, editor())
    }

    @Test fun `a draft of an earlier take never lands on the take that is shown`() {
        screen()
        val old = studio.state.value.sessionId
        compose.runOnUiThread { studio.cancel() }; compose.waitForIdle(); take()
        compose.runOnUiThread { studio.setDraft(old, "stale words") }; compose.waitForIdle()
        assertNull(studio.state.value.draft); assertEquals(spoken, editor())
    }

    @Test fun `words typed while a save runs stay a draft`() {
        screen(); type("first fix")
        compose.runOnUiThread { studio.setDraft(studio.state.value.sessionId, "second fix") }
        compose.runOnUiThread { studio.acceptEdits("first fix") }; compose.waitForIdle()
        assertEquals("second fix", editor())
        assertTrue(studio.state.value.draftDirty)
        assertEquals(NoteLabels.hash("first fix"), studio.state.value.draftBase)
    }

    @Test fun `words the app put in the box are still not mined for corrections after the screen was left`() {
        CorrectionOffers.expansionSource = { emptyList() }
        screen()
        val words = "Hello Rosewood."
        compose.runOnUiThread { studio.setDraft(studio.state.value.sessionId, words, typed = false) }
        leaveAndReturn()
        saveChanges()
        compose.waitUntilIdling { compose.onAllNodesWithText("Changes saved", substring = true).fetchSemanticsNodes().isNotEmpty() }
        compose.onAllNodesWithTag("correction-card").assertCountEquals(0)
    }

    @Test fun `Save after words were saved elsewhere keeps them, also when the screen was left`() {
        screen(); type("words I typed")
        leaveAndReturn()
        val id = studio.state.value.entryId!!
        runBlocking { history.update(id, "Words saved on the note page", "", false, "note") }
        saveChanges()
        assertTrue("Words saved on the note page" in runBlocking { history.versionsOf(id) }.map { it.text })
    }
}

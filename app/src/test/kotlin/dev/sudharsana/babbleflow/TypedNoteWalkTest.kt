@file:Suppress("ViewModelConstructorInComposable")

package dev.sudharsana.babbleflow

import android.Manifest
import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.UUID
import javax.crypto.KeyGenerator
import kotlin.random.Random

/** Wherever a note with typed words was opened from, opening that note again shows those words, never the saved text. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TypedNoteWalkTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val freshPageRead = FreshNotePageReadMemory()
    private val app get() = compose.activity
    private val cipher = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey().let { key -> AesHistoryCipher { key } }
    private val requests = MutableSharedFlow<String>(extraBufferCapacity = 4)

    private class Mic : StudioAudioSource {
        var complete: ((CapturedAudio) -> Unit)? = null
        override fun start(onLevel: (Float, Long) -> Unit, onComplete: (CapturedAudio) -> Unit, onError: (String) -> Unit) { complete = onComplete; onLevel(.65f, 1000) }
        override fun stop() { complete!!(CapturedAudio(TestPcm.speech1s())) }
        override fun cancel() {}
    }

    /** Note id to the title that names it on screen. "mt1" is a meeting, whose transcript is typed on through "Open as note". */
    private val titles = mapOf("n" to "Mine", "m" to "Other", "mt1" to "Planning")

    @After fun reset() { MeetingRuntime.resetForTest(); TranscriptRepository.resetForTest(); VoiceRecordingStore.resetForTest() }

    @Before fun setup() {
        awaitStartupStamp(app)
        MeetingRuntime.createForTest(app, cipher)
        VoiceRecordingStore.createForTest(java.io.File(app.noBackupFilesDir, "walk-${UUID.randomUUID()}/voice-library"), cipher)
        app.appPrefs().edit().clear().putBoolean("provider_profiles_migrated", true).putString(FirstRun.KEY, "phone").commit()
        TranscriptRepository.createForTest(app, cipher)
        val repo = TranscriptRepository.get(app)
        runBlocking {
            // A polishing trace puts this note on the Polishing flow page's recent list, whose breakdown opens it.
            repo.save(TranscriptEntry(id = "n", text = "um hello there", title = "Mine", polishSteps = listOf(PolishStepRow("My GPU", "model", "ok", null, 1)),
                speechSteps = listOf(SpeechStepRow(1, 1, "My GPU", "model", SpeechStepRow.OK, null, null, 100, 1000, false))), repo.policy())
            repo.save(TranscriptEntry(id = "m", text = "the other note", title = "Other"), repo.policy())
        }
        VoiceRecordingStore.get(app).let { r -> r.create("mt1", 16000); r.append("mt1", ByteArray(9600)); r.modify("mt1") { it.copy(status = "complete") } }
        runBlocking { repo.save(TranscriptEntry(id = "mt1", text = "Plain meeting words", recordingId = "mt1", source = "meeting", title = "Planning", activeVersionId = "v-first"), repo.policy()) }
        MeetingRuntime.get(app).putMeeting(MeetingRecord("mt1", MeetingStatus.READY, updatedAt = 5), runBlocking { repo.policy() }.epoch)
        shadowOf(app.application).grantPermissions(Manifest.permission.RECORD_AUDIO)
        val profile = ProviderProfile("fixture", "My GPU", "speech", "transcription", "https://speech.example/v1", "whisper-large-v3", allowNoKey = true)
        app.saveConnection(profile, ""); app.activateSpeech(profile)
        // A second step that was never agreed to, so the Speech page shows the row that leads to the flow page.
        app.saveConnection(ProviderProfile("held", "Waiting", "speech", "transcription", "https://held.example.com/v1", "whisper-1", allowNoKey = true), "")
        SpeechFlows.save(app, SpeechFlows.load(app).let { it.copy(steps = it.steps + FlowStep("held", addedAt = 1, model = "whisper-1")) })
        val route = StudioRoute(false, profile.model, profile.name, profile.speechConfig())
        val studio = StudioViewModel(app, repo, { Mic() }, StudioSpeechProcessor { _, _ -> StudioText("Hello world.", language = "en") }, { route }, { true })
        compose.setContent { BabbleFlowApp(compose.activity, Routes.HOME, repo, studio, screenRequests = requests) }
        compose.waitUntilIdling { exists("home-week-card") }
    }

    private fun exists(tag: String) = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
    private fun hasText(text: String) = compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
    private fun field(tag: String) = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().singleOrNull()?.config?.getOrNull(SemanticsProperties.EditableText)?.text
    private fun editor() = field("transcript-text")
    /** The id of the note whose editor is on screen, or null. */
    private fun openId() = field("transcript-title")?.let { title -> titles.entries.firstOrNull { it.value == title }?.key }

    /** Lets page transitions and reads finish, so one step never runs into the next. */
    private fun settle() {
        repeat(4) { compose.waitForIdle(); compose.mainClock.advanceTimeBy(400); Thread.sleep(10); shadowOf(android.os.Looper.getMainLooper()).idle() }
        compose.waitUntilIdling { !exists("meeting-view-loading") }
        if (exists("transcript-text")) compose.awaitNotePageSettled()
        compose.waitForIdle()
    }
    private fun ask(screen: String) { compose.runOnIdle { requests.tryEmit(screen) }; settle() }
    private fun askNote(id: String) { OpenNote.request(id); ask(Routes.HISTORY) }
    private fun canTab(title: Int) = compose.onAllNodes(androidx.compose.ui.test.hasText(app.getString(title)) and hasClickAction()).fetchSemanticsNodes().isNotEmpty()
    private fun tab(title: Int) { compose.onAllNodes(androidx.compose.ui.test.hasText(app.getString(title)) and hasClickAction()).onLast().performClick(); settle() }
    private fun back() {
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }; settle()
        if (hasText(app.getString(R.string.note_unsaved_keep))) { compose.onNodeWithText(app.getString(R.string.note_unsaved_keep)).performClick(); settle() }
    }
    private fun row(title: String) {
        compose.waitUntilIdling { hasText(title) }
        compose.onAllNodesWithText(title).onFirst().performScrollTo().performClick(); settle()
    }
    private fun openAsNote() {
        compose.waitUntilIdling { exists("meeting-view-open-note") }
        compose.onNodeWithTag("meeting-view-open-note").performClick(); settle()
    }
    private fun tapRow(text: Int) {
        compose.waitUntilIdling { hasText(app.getString(text)) }
        compose.onAllNodesWithText(app.getString(text)).onFirst().performScrollTo().performClick(); settle()
    }
    /**
     * Settings, Advanced, Polishing flow, the recent dictation, then Open note: the note page lands on top of the Settings tab. Nothing is opened when
     * Settings stays on a page with typed words and does not show its first page.
     */
    private fun openFromFlowPage() {
        ask(Routes.SETTINGS)
        if (!exists("settings-step-speech")) return
        tapRow(R.string.settings_more_advanced_title); tapRow(R.string.settings_polishing_flow_title)
        compose.waitUntilIdling { exists("breakdown-row-0") }
        compose.onNodeWithTag("breakdown-row-0").performScrollTo().performClick(); settle()
        compose.onNodeWithText(app.getString(R.string.l10n_st_bd_open_note)).performClick(); settle()
    }
    /** The Speech page's one row for a flow of two steps. */
    private fun openSpeechFlow() {
        val row = { compose.onAllNodesWithText("then Waiting", substring = true) }
        compose.waitUntilIdling { row().fetchSemanticsNodes().isNotEmpty() }
        row().onFirst().performScrollTo().performClick(); settle()
    }
    private fun type(words: String) {
        compose.waitUntilIdling { exists("transcript-text") }; compose.awaitNotePageSettled()
        compose.onNodeWithTag("transcript-text").performTextReplacement(words); compose.waitUntilIdling { exists("note-save") }
    }
    private fun shows(words: String) { settle(); assertEquals(words, editor()) }

    /** Types on the meeting's transcript under Notes, then leaves it under the Recorder. */
    private fun typedMeeting() {
        tab(R.string.bar_notes); row("Planning"); openAsNote(); type("words I typed"); ask(Routes.STUDIO)
    }

    // Home rows and requests from outside ask for the note, so the typed words come up at once, with no stop on the meeting view.
    @Test fun `typed meeting words show as soon as the meeting is tapped on Home`() {
        typedMeeting(); tab(R.string.bar_home); row("Planning")
        shows("words I typed")
    }

    @Test fun `typed meeting words show when the meeting is asked for while on the Recorder`() {
        typedMeeting(); askNote("mt1")
        shows("words I typed")
    }

    @Test fun `typed meeting words show when the meeting is asked for while on Settings`() {
        typedMeeting(); tab(R.string.bar_home); tab(R.string.bar_settings); askNote("mt1")
        shows("words I typed")
    }

    /** The Notes list opens the meeting view, which is already under the typed page: the app goes down to it and stops at the typed words. */
    @Test fun `typed meeting words show when the meeting is tapped on the Notes list`() {
        typedMeeting(); tab(R.string.bar_notes)
        OpenNote.requestList(); ask(Routes.HISTORY); row("Planning")
        if (exists("meeting-view-open-note")) openAsNote()
        shows("words I typed")
    }

    /** A note opened from the breakdown on a flow page sits in the Settings tab. */
    private fun typedUnderSettings() {
        tab(R.string.bar_settings); openFromFlowPage(); type("words I typed")
        ask(Routes.STUDIO); tab(R.string.bar_home)
    }

    @Test fun `words typed on a flow page note show when the note is opened from Notes`() {
        typedUnderSettings(); tab(R.string.bar_notes); row("Mine")
        shows("words I typed")
    }

    @Test fun `words typed on a flow page note show when the note is opened from Home`() {
        typedUnderSettings(); row("Mine")
        shows("words I typed")
    }

    /** A page of the note opened before any typing stays behind under Home. It must not come back showing the saved text. */
    @Test fun `an untouched page of a note gives way to the one that holds its typing, and Back does not loop`() {
        row("Mine"); ask(Routes.STUDIO)
        tab(R.string.bar_notes); row("Mine"); type("words I typed"); ask(Routes.STUDIO)
        tab(R.string.bar_home); back()
        shows("words I typed")
        // Leaving the typed page for good ends on the list, not on the untouched page again.
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }; settle()
        compose.mainClock.advanceTimeBy(1_000)
        compose.onNodeWithText(app.getString(R.string.note_unsaved_discard)).performClick(); settle()
        assertEquals(null, editor())
    }

    @Test fun `Connections asked for under a typed note above a typed connection form says to save first`() {
        tab(R.string.bar_settings); ask(Routes.PROVIDERS)
        tapRow(R.string.flowscr_add_connection)
        compose.onNodeWithText("My GPU / compatible speech server").performScrollTo().performClick()
        compose.onNodeWithText("Base URL").performTextInput("https://gpu.example.com/v1"); settle()
        ask(Routes.SPEECH); openSpeechFlow()
        compose.waitUntilIdling { exists("breakdown-row-0") }
        compose.onNodeWithTag("breakdown-row-0").performScrollTo().performClick(); settle()
        compose.onNodeWithText(app.getString(R.string.l10n_st_bd_open_note)).performClick(); settle()
        type("words I typed")
        ask(Routes.PROVIDERS)
        compose.waitUntilIdling { hasText(app.getString(R.string.na_save_first)) }
        shows("words I typed")
    }

    // ---- the random walk ----

    private val typed = mutableMapOf<String, String>()
    private val trail = mutableListOf<String>()

    /** A note on screen with typed words shows them. */
    private fun check() {
        val id = openId() ?: return
        typed[id]?.let { assertEquals("note $id after ${trail.joinToString()}", it, editor()) }
    }

    private fun step(random: Random, number: Int) {
        val moves = mutableListOf<Pair<String, () -> Unit>>()
        for ((name, title) in listOf("home" to R.string.bar_home, "notes" to R.string.bar_notes, "settings" to R.string.bar_settings))
            if (canTab(title)) repeat(2) { moves += name to { tab(title) } }
        if (!exists("home-week-card")) moves += "back" to { back() }
        moves += "recorder" to { ask(Routes.STUDIO) }
        moves += "ask-settings" to { ask(Routes.SETTINGS) }
        moves += "ask-notes" to { OpenNote.requestList(); ask(Routes.HISTORY) }
        moves += "ask-insights" to { ask(Routes.INSIGHTS) }
        moves += "flow-note" to { openFromFlowPage() }
        for (id in titles.keys) {
            moves += "ask-$id" to { askNote(id); if (exists("meeting-view-open-note")) openAsNote() }
            val title = titles.getValue(id)
            if ((exists("home-week-card") || exists("swipe-note:n")) && hasText(title))
                moves += "row-$id" to { row(title); if (exists("meeting-view-open-note")) openAsNote() }
        }
        val id = openId()
        if (id != null) repeat(4) { moves += "type-$id" to { val words = "typed $number"; type(words); typed[id] = words; settle() } }
        val (name, move) = moves[random.nextInt(moves.size)]
        trail += name
        move()
        check()
    }

    /** Every note with typed words is asked for at the end. A typed note stacked over it is saved first, which the app asks the person to do. */
    private fun openEveryTypedNote() {
        while (typed.isNotEmpty()) {
            val id = typed.keys.first()
            trail += "final-$id"
            askNote(id); if (exists("meeting-view-open-note")) openAsNote()
            val shown = openId()
            assertEquals("a note is shown after ${trail.joinToString()}", true, shown != null)
            check()
            if (shown != id) assertEquals("only unsaved words may stay on top, after ${trail.joinToString()}", true, shown in typed)
            compose.tapSaveOnNotePage(); compose.waitUntilIdling { !exists("note-save") }
            assertEquals(typed.remove(shown), runBlocking { TranscriptRepository.get(app).entry(shown!!)!!.text })
        }
    }

    private fun walk(seed: Int) {
        val random = Random(seed)
        repeat(40) { step(random, it) }
        openEveryTypedNote()
    }

    @Test fun `random walk 1`() = walk(1)
    @Test fun `random walk 2`() = walk(2)
    @Test fun `random walk 3`() = walk(3)
    @Test fun `random walk 4`() = walk(4)
    @Test fun `random walk 5`() = walk(5)
    @Test fun `random walk 6`() = walk(6)
}

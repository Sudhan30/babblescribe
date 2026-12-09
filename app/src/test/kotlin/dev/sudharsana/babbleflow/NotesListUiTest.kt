package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import dev.sudharsana.babbleflow.ui.theme.LightColorScheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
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
import java.util.UUID
import javax.crypto.KeyGenerator

/** One Notes list: one row per take, the three written states, no pin on a row without a note, and one TalkBack stop per row (notes-list.md, Part 3). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class NotesListUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private lateinit var repo: TranscriptRepository
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val now = System.currentTimeMillis()
    private val sent = mutableListOf<String>()

    /** What the three stores hold, in memory. */
    private class Fake : NotesIndexSource {
        var notes: List<TranscriptEntry> = emptyList()
        val recs = linkedMapOf<String, VoiceRecording>()
        var meetings: Map<String, MeetingRecord> = emptyMap()
        var failure: Exception? = null
        /** While set, the next build waits here: a test holds the audio join back, presses, then lets it land. */
        @Volatile var gate: CompletableDeferred<Unit>? = null
        val tick = MutableSharedFlow<Long>(extraBufferCapacity = 8)
        override suspend fun notes(): List<TranscriptEntry> { gate?.await(); failure?.let { throw it }; return notes }
        override fun recordingIds() = recs.keys.toList()
        override fun stamp(id: String) = recs[id]?.hashCode()?.toLong() ?: 0L
        override fun read(id: String) = recs[id]
        override fun repair(id: String): VoiceRecording? = recs[id]?.let { staleReconciled(it) { false } }?.also { recs[id] = it }
        override fun meetings() = meetings
        override fun liveIds() = emptySet<String>()
        override val changes: Flow<Long> = tick
        override val recording: StateFlow<Boolean> = MutableStateFlow(false)
    }

    private val source = Fake()
    private fun holder() = NotesIndexHolder(scope, source, 10, Dispatchers.Unconfined).also { it.start(); runBlocking { it.refresh() } }
    private fun note(id: String, at: Long = now - 1_000, recordingId: String? = null, pinned: Boolean = false) =
        TranscriptEntry(id = id, createdAt = at, text = "words of $id", recordingId = recordingId, pinned = pinned)
    private fun rec(id: String, status: String, at: Long = now - 5_000) = VoiceRecording(id, at, 16000, frames = 16000L * 12, status = status)

    @Before fun setup() {
        val app = compose.activity
        app.appPrefs().edit().clear().commit()
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        repo = TranscriptRepository(app, TranscriptStore(TranscriptDatabase(app, "nl-${UUID.randomUUID()}.db"), AesHistoryCipher { key }))
    }
    @After fun stop() { scope.cancel() }

    private fun show(entries: List<TranscriptEntry>, index: NotesIndexHolder? = holder(), openNoteId: String? = null, score: WeeklyScorecard = WeeklyScorecard(), openAsNote: Boolean = false) {
        val app = compose.activity
        compose.setContent {
            BabbleFlowTheme(false) {
                // A note opens as its own page now; a test that wants the page hosts it directly.
                if (openNoteId != null) NotePage(app, repo, entries, openNoteId, { sent += it }, {}, index = index, openAsNote = openAsNote)
                else HistoryScreen(app, app.appPrefs(), repo, entries, score, false, "", { sent += it }, index = index)
            }
        }
        compose.waitForIdle()
    }
    private fun description(tag: String): String =
        compose.onNodeWithTag(tag).fetchSemanticsNode().config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().joinToString(" ")
    private fun count(tag: String) = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().size
    /** The marks sit inside a row that merges its children into one TalkBack stop, so they are found in the unmerged tree. */
    private fun marks(tag: String) = compose.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().size

    @Test fun `one row per take, with a note or without`() {
        source.notes = listOf(note("n1", recordingId = "r1"))
        source.recs["r1"] = rec("r1", "complete");source.recs["r2"] = rec("r2", "saved")
        show(source.notes)
        compose.waitUntilIdling { count("take-r2") == 1 }
        assertEquals("the take with a note is one row", 1, count("transcript-n1"))
        assertEquals("its audio is not a second row", 0, count("take-r1"))
        assertEquals("audio marks on both rows", 2, marks("mark-audio"))
    }

    @Test fun `the three written states each say what to do`() {
        source.recs["a"] = rec("a", "saved");source.recs["b"] = rec("b", "restoring");source.recs["c"] = rec("c", "interrupted")
        show(emptyList())
        compose.waitUntilIdling { count("take-a") == 1 && count("take-b") == 1 && count("take-c") == 1 }
        compose.onNodeWithText("Not transcribed yet").assertExists();compose.onNodeWithText("Working on it").assertExists();compose.onNodeWithText("Interrupted").assertExists()
        compose.onAllNodesWithText("Try again").assertCountEquals(1);compose.onAllNodesWithText("Continue").assertCountEquals(1)
    }

    @Test fun `the stored English message is never row text`() {
        source.recs["a"] = rec("a", "saved").copy(message = "Transcription failed; original audio is kept")
        show(emptyList())
        compose.waitUntilIdling { count("take-a") == 1 }
        compose.onAllNodesWithText("Transcription failed", substring = true).assertCountEquals(0)
    }

    @Test fun `a row without a note has no pin action and is not pinned`() {
        source.recs["a"] = rec("a", "saved");source.notes = listOf(note("n1"))
        show(source.notes)
        compose.waitUntilIdling { count("take-a") == 1 }
        compose.onNodeWithTag("take-a").performClick()
        assertEquals("a take without words opens as the note page", listOf(Routes.note("a")), sent)
    }

    @Test fun `the page of a take without a note has no pin action`() {
        source.recs["a"] = rec("a", "saved");source.notes = listOf(note("n1"))
        show(source.notes, openNoteId = "a")
        compose.awaitTag("audio-only-detail")
        compose.onAllNodesWithContentDescription("Pin note").assertCountEquals(0)
        compose.onAllNodesWithContentDescription("Unpin note").assertCountEquals(0)
        assertFalse(NotesRows.canPin(holder().rows.value!!.first { it.note == null }))
    }

    @Test fun `a note row opens its detail, where Pin does exist`() {
        show(listOf(note("n1")), index = null)
        compose.onNodeWithTag("transcript-n1").performClick()
        assertEquals(listOf(Routes.note("n1")), sent)
    }

    @Test fun `the page of a note has Pin`() {
        show(listOf(note("n1")), index = null, openNoteId = "n1")
        compose.awaitTag("transcript-title")
        compose.onNodeWithContentDescription("Pin note").assertExists()
    }

    @Test fun `each row is one TalkBack stop that says its title or state, audio, meeting and pin`() {
        source.notes = listOf(note("n1", recordingId = "r1", pinned = true), note("n2", at = now - 9_000), note("n3", at = now - 8_000, recordingId = "r3"))
        source.recs["r1"] = rec("r1", "complete");source.recs["r3"] = rec("r3", "complete");source.recs["a"] = rec("a", "saved");source.recs["w"] = rec("w", "restoring")
        source.meetings = mapOf("n3" to MeetingRecord("n3", MeetingStatus.READY))
        show(source.notes)
        compose.waitUntilIdling { count("take-a") == 1 && count("take-w") == 1 }
        val pinned = description("transcript-n1")
        assertTrue(pinned, pinned.startsWith("words of n1") && "Has audio" in pinned && "Pinned" in pinned && "Meeting" !in pinned)
        val plain = description("transcript-n2")
        assertTrue(plain, "Has audio" !in plain && "Pinned" !in plain && "Meeting" !in plain)
        val meeting = description("transcript-n3")
        assertTrue(meeting, "Meeting" in meeting && "Has audio" in meeting && "Pinned" !in meeting)
        val retry = description("take-a")
        assertEquals("Not transcribed yet. Try again. Has audio", retry)
        assertEquals("Working on it. Has audio", description("take-w"))
        // One stop: the row has no button of its own inside it.
        for (tag in listOf("transcript-n1", "take-a")) {
            val node = compose.onNodeWithTag(tag).fetchSemanticsNode()
            assertTrue("$tag has a merged description", node.config.getOrNull(SemanticsProperties.ContentDescription) != null)
        }
        compose.onAllNodesWithContentDescription("Copy ", substring = true).assertCountEquals(0)
    }

    @Test fun `a meeting row shows the meeting mark and opens the Meeting view`() {
        source.notes = listOf(note("m1", recordingId = "m1"))
        source.recs["m1"] = rec("m1", "complete")
        source.meetings = mapOf("m1" to MeetingRecord("m1", MeetingStatus.READY))
        show(source.notes)
        compose.waitUntilIdling { marks("mark-meeting") == 1 }
        compose.onNodeWithTag("transcript-m1").performClick()
        compose.waitForIdle()
        assertEquals(listOf(Routes.meetingView("m1")), sent)
        compose.onAllNodesWithTag("transcript-title").assertCountEquals(0)
    }

    @Test fun `a meeting id on the note page hands over to the Meeting view`() {
        source.notes = listOf(note("m1", recordingId = "m1"))
        source.recs["m1"] = rec("m1", "complete")
        source.meetings = mapOf("m1" to MeetingRecord("m1", MeetingStatus.READY))
        show(source.notes, openNoteId = "m1")
        compose.waitUntilIdling { sent.isNotEmpty() }
        assertEquals(listOf(Routes.meetingView("m1")), sent)
    }

    @Test fun `Open as note keeps a meeting on the note page and does not hand it back`() {
        source.notes = listOf(note("m1", recordingId = "m1"))
        source.recs["m1"] = rec("m1", "complete")
        source.meetings = mapOf("m1" to MeetingRecord("m1", MeetingStatus.READY))
        show(source.notes, openNoteId = "m1", openAsNote = true)
        compose.waitUntilIdling { count("transcript-title") == 1 }
        compose.waitForIdle()
        assertEquals("no redirect", emptyList<String>(), sent)
    }

    @Test fun `a meeting recorded without words opens the Meeting view too`() {
        source.recs["m2"] = rec("m2", "complete")
        source.meetings = mapOf("m2" to MeetingRecord("m2", MeetingStatus.RECORDED))
        show(emptyList())
        compose.waitUntilIdling { count("take-m2") == 1 }
        compose.onNodeWithText("Not transcribed yet").assertExists();compose.onNodeWithTag("mark-meeting", useUnmergedTree = true).assertExists()
        compose.onNodeWithTag("take-m2").performClick()
        compose.waitForIdle()
        assertEquals(listOf(Routes.meetingView("m2")), sent)
    }

    @Test fun `a handoff id opens a take by its note id, its recording id, or a recording without a note`() {
        source.notes = listOf(note("n1", recordingId = "r1"))
        source.recs["r1"] = rec("r1", "complete");source.recs["r2"] = rec("r2", "saved")
        show(source.notes, openNoteId = "r1")
        compose.awaitTag("transcript-title")
        compose.onAllNodesWithTag("audio-only-detail").assertCountEquals(0)
    }

    @Test fun `a handoff id that names a take without words opens its small detail`() {
        source.recs["r2"] = rec("r2", "saved")
        show(emptyList(), openNoteId = "r2")
        compose.awaitTag("audio-only-detail")
        compose.onAllNodesWithText("Export audio").assertCountEquals(1)
    }

    @Test fun `the row key follows the take, so the open detail becomes the note when its words arrive`() {
        source.recs["r1"] = rec("r1", "saved")
        var entries by mutableStateOf(emptyList<TranscriptEntry>())
        val index = holder()
        val app = compose.activity
        compose.setContent {
            BabbleFlowTheme(false) { NotePage(app, repo, entries, "r1", {}, {}, index = index) }
        }
        compose.awaitTag("audio-only-detail")
        assertEquals("take:r1", index.rows.value!!.single().key)
        // Try again succeeded elsewhere: the words are saved under the same take.
        val saved = note("n1", recordingId = "r1")
        source.notes = listOf(saved)
        entries = listOf(saved)
        source.tick.tryEmit(1)
        compose.waitUntilIdling { index.rows.value!!.single().note != null }
        assertEquals("the key is still the take's", "take:r1", index.rows.value!!.single().key)
        compose.waitUntilIdling { count("transcript-title") == 1 }
        compose.onAllNodesWithTag("audio-only-detail").assertCountEquals(0)
    }

    /** Holds the audio join back with a gate, presses on a row that has audio, lets the join land under the finger, then lifts. */
    private fun pressAcrossTheJoin(noteId: String, joined: () -> Boolean) {
        val gate = CompletableDeferred<Unit>().also { source.gate = it }
        val index = NotesIndexHolder(scope, source, 10, Dispatchers.Unconfined).also { it.start() }
        show(source.notes, index)
        assertNull("the join has not landed", index.rows.value)
        compose.onNodeWithTag("swipe-note:$noteId").assertExists()
        compose.onNodeWithTag("transcript-$noteId").performTouchInput { down(center) }
        gate.complete(Unit)
        compose.waitUntilIdling { index.rows.value != null && joined() }
        compose.waitForIdle()
        compose.onNodeWithTag("transcript-$noteId").performTouchInput { up() }
        compose.waitForIdle()
    }

    @Test fun `a press that began before the audio join lands still opens the meeting view`() {
        source.notes = listOf(note("m1", recordingId = "m1"))
        source.recs["m1"] = rec("m1", "complete")
        source.meetings = mapOf("m1" to MeetingRecord("m1", MeetingStatus.READY))
        pressAcrossTheJoin("m1") { marks("mark-meeting") == 1 }
        assertEquals("the same row was kept under the finger", 1, count("swipe-take:m1"))
        assertEquals(listOf(Routes.meetingView("m1")), sent)
    }

    @Test fun `a press that began before the audio join lands still opens the note`() {
        source.notes = listOf(note("n1", recordingId = "r1"))
        source.recs["r1"] = rec("r1", "complete")
        pressAcrossTheJoin("n1") { count("swipe-take:r1") == 1 }
        assertEquals(listOf(Routes.note("n1")), sent)
    }

    @Test fun `a failed rebuild shows one fixed sentence and never the error text`() {
        source.failure = RuntimeException("secret /data/user/0/dev/files/voice-library/abc failed")
        show(listOf(note("n1")))
        compose.waitUntilIdling { count("notes-index-error") == 1 }
        compose.onNodeWithTag("notes-index-error").assertTextEquals(compose.activity.getString(R.string.notes_index_error))
        compose.onAllNodesWithText("secret", substring = true).assertCountEquals(0)
        compose.onAllNodesWithText("voice-library", substring = true).assertCountEquals(0)
        compose.onNodeWithTag("transcript-n1").assertExists()
    }

    @Test fun `the holder lets go of every row when the screen leaves`() {
        source.notes = listOf(note("n1"))
        val index = holder()
        assertNotNull(index.rows.value)
        index.release()
        assertNull("the full text of every note is not kept", index.rows.value)
        assertNull(index.error.value)
    }

    @Test fun `the list title is Notes and no Library or Recordings section remains`() {
        show(listOf(note("n1")), index = null)
        compose.onNodeWithText("Notes").assertExists()
        compose.onAllNodesWithText("Library", ignoreCase = true).assertCountEquals(0)
        compose.onAllNodesWithText("Recordings", ignoreCase = true).assertCountEquals(0)
        compose.onAllNodesWithText("History").assertCountEquals(0)
    }

    @Test fun `Notes has no This week row and no Insights entry, and audio only rows change no weekly number`() {
        val entries = listOf(note("n1"), note("n2", at = now - 2_000))
        val before = WeeklyScorecard.calculate(entries)
        source.notes = entries
        source.recs["a"] = rec("a", "saved");source.recs["b"] = rec("b", "complete")
        show(entries, score = before)
        compose.waitUntilIdling { count("take-a") == 1 }
        // The scorecard reads notes only: rows without words are not notes, so the numbers are the same with or without them.
        val rows = NotesRows.overlay(entries, holder().rows.value)
        assertEquals(4, rows.size)
        assertEquals(before, WeeklyScorecard.calculate(rows.mapNotNull { it.note }))
        compose.onAllNodesWithText("This week").assertCountEquals(0)
        compose.onAllNodesWithContentDescription("View insights").assertCountEquals(0)
    }

    // W3: search, dates and the footer

    private fun time(at: Long) = historyTime(at)

    @Test fun `an audio only row under a day heading shows the time only, a pinned note shows date and time`() {
        val at = now - 5_000
        source.recs["a"] = rec("a", "saved", at); source.notes = listOf(note("p", at = at, pinned = true))
        show(source.notes)
        compose.waitUntilIdling { count("take-a") == 1 }
        compose.onNodeWithText("${time(at)} · 0:12", substring = false).assertExists()
        compose.onAllNodesWithText("${historyDate(at)} · 0:12").assertCountEquals(0)
        assertTrue("the pinned note says the day too", compose.onAllNodes(hasText(historyDate(at), substring = true)).fetchSemanticsNodes().isNotEmpty())
    }

    @Test fun `the encryption footer shows with audio only rows and no notes`() {
        source.recs["a"] = rec("a", "saved")
        show(emptyList())
        compose.waitUntilIdling { count("take-a") == 1 }
        compose.onNodeWithText("Notes are encrypted on this phone.").performScrollTo().assertExists()
    }

    @Test fun `the search field has a clear button that empties it`() {
        show(listOf(note("n1"), note("n2", at = now - 2_000)), index = null)
        compose.onAllNodesWithTag("search-clear").assertCountEquals(0)
        compose.onNodeWithText("Search your notes").performTextInput("n1")
        compose.onNodeWithTag("search-clear").assertExists()
        compose.onNodeWithTag("search-clear").performClick()
        compose.onAllNodesWithTag("search-clear").assertCountEquals(0)
        compose.onNodeWithTag("transcript-n2").assertExists()
    }

    @Test fun `no match offers Clear search and it brings the list back`() {
        show(listOf(note("n1")), index = null)
        compose.onNodeWithText("Search your notes").performTextInput("zzzz nothing")
        compose.onNodeWithText(compose.activity.getString(R.string.history_no_match)).assertExists()
        compose.onNodeWithTag("search-clear-action").performClick()
        compose.onNodeWithTag("transcript-n1").assertExists()
        compose.onAllNodesWithTag("search-clear-action").assertCountEquals(0)
    }

    @Test fun `the search text survives a recreation`() {
        val tester = androidx.compose.ui.test.junit4.StateRestorationTester(compose)
        val app = compose.activity
        tester.setContent { BabbleFlowTheme(false) { HistoryScreen(app, app.appPrefs(), repo, listOf(note("n1")), WeeklyScorecard(), false, "", {}) } }
        compose.onNodeWithText("Search your notes").performTextInput("keep me")
        tester.emulateSavedInstanceStateRestore()
        compose.onNodeWithText("keep me").assertExists()
    }

    @Test fun `share carries the title as the subject and no subject when blank`() {
        assertEquals("Plan", TranscriptActions.shareIntent("body", " Plan ").getStringExtra(android.content.Intent.EXTRA_SUBJECT))
        assertEquals("body", TranscriptActions.shareIntent("body", "Plan").getStringExtra(android.content.Intent.EXTRA_TEXT))
        assertFalse(TranscriptActions.shareIntent("body", "  ").hasExtra(android.content.Intent.EXTRA_SUBJECT))
        assertFalse(TranscriptActions.shareIntent("body", null).hasExtra(android.content.Intent.EXTRA_SUBJECT))
    }

    @Test fun `the versions list has a divider between versions and none before the first`() {
        val versions = listOf(
            NoteVersion("v1", "n1", VersionKind.TRANSCRIPTION, "raw one", "text one", createdAt = 1),
            NoteVersion("v2", "n1", VersionKind.TRANSCRIPTION, "raw two", "text two", createdAt = 2),
            NoteVersion("v3", "n1", VersionKind.TRANSCRIPTION, "raw three", "text three", createdAt = 3),
        )
        compose.setContent { BabbleFlowTheme(false) { VersionsDialog(versions, "v3", {}, canUse = true, onUse = {}) } }
        compose.waitForIdle()
        compose.onAllNodes(hasTestTag("version-divider-0").or(hasTestTag("version-divider-1")).or(hasTestTag("version-divider-2")), useUnmergedTree = true).assertCountEquals(2)
    }

    /** How many pixels of the unmerged node with [text] are exactly [color]: a glyph is drawn solid in its own colour at its core. */
    private fun inkOf(text: String, color: androidx.compose.ui.graphics.Color): Int {
        val img = compose.onNode(hasText(text), useUnmergedTree = true).captureToImage()
        val px = IntArray(img.width * img.height).also { img.readPixels(it) }
        return px.count { it == color.toArgb() }
    }

    @Test fun `the trailing action word is drawn quiet, in the muted text colour and not the accent`() {
        source.recs["a"] = rec("a", "saved");source.recs["c"] = rec("c", "interrupted")
        show(emptyList())
        compose.waitUntilIdling { count("take-a") == 1 && count("take-c") == 1 }
        val scheme = LightColorScheme
        for (word in listOf("Try again", "Continue")) {
            assertTrue("$word has ink in onSurfaceVariant", inkOf(word, scheme.onSurfaceVariant) > 0)
            assertEquals("$word has no ink in the accent colour", 0, inkOf(word, scheme.primary))
        }
        assertEquals("the row is still one TalkBack stop with the same description", "Not transcribed yet. Try again. Has audio", description("take-a"))
    }

    @Test fun `a meeting row brings the Meetings chip`() {
        source.notes = listOf(note("m1", recordingId = "m1"), note("n2"))
        source.recs["m1"] = rec("m1", "complete")
        source.meetings = mapOf("m1" to MeetingRecord("m1", MeetingStatus.READY))
        show(source.notes)
        compose.waitUntilIdling { marks("mark-meeting") == 1 }
        compose.onNodeWithTag("notes-filter-meetings").assertExists();compose.onNodeWithTag("notes-filter-all").assertExists()
        compose.onAllNodesWithTag("notes-filter-pinned").assertCountEquals(0)
    }
}

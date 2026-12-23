package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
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

/** The Meeting view's page: real headings, a speaker row that shows it can be renamed, the bottom bar and the More menu, as the note page has them. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h780dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MeetingViewPageUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val key = MeetingTestSupport.key()

    @Before fun setup() {
        val app = compose.activity
        app.appPrefs().edit().clear().commit()
        TranscriptRepository.createForTest(app, AesHistoryCipher { key })
        MeetingRuntime.createForTest(app, AesHistoryCipher { key })
        VoiceRecordingStore.createForTest(java.io.File(app.noBackupFilesDir, "mvp-${UUID.randomUUID()}/voice-library"), AesHistoryCipher { key })
    }
    @After fun tearDown() { MeetingRuntime.resetForTest(); TranscriptRepository.resetForTest(); VoiceRecordingStore.resetForTest() }

    /** A finished meeting. [lines] speaker turns, alternating A and B; [withPass] false leaves only the plain transcript. [edited] moves the note on after the pass. */
    private fun seed(lines: Int = 2, withPass: Boolean = true, edited: Boolean = false): String {
        val app = compose.activity
        val id = "m" + UUID.randomUUID().toString().take(8)
        val repo = TranscriptRepository.get(app)
        val epoch = runBlocking { repo.policy() }.epoch
        VoiceRecordingStore.get(app).let { r -> r.create(id, 16000); r.append(id, ByteArray(9600)); r.modify(id) { it.copy(status = "complete") } }
        val segments = List(lines) { SpeakerSegment(if (it % 2 == 0) "A" else "B", it * 6_000L, it * 6_000L + 5_000, "Line number $it.") }
        runBlocking { repo.save(TranscriptEntry(id = id, text = if (withPass) MeetingNoteText.build(segments) else "Plain meeting words", recordingId = id, source = "meeting", title = "Planning", activeVersionId = "v-first"), repo.policy()) }
        val meetings = MeetingRuntime.get(app)
        meetings.putMeeting(MeetingRecord(id, MeetingStatus.READY, updatedAt = 5), epoch)
        if (withPass) meetings.putPass(id, SpeakerPass("p1", 1, versionId = if (edited) "v-old" else "v-first", speakers = listOf(SpeakerInfo("A", "s0", 5_000), SpeakerInfo("B", "s1", 3_000)),
            segments = segments), epoch, emptySet())
        return id
    }

    private fun open(id: String) {
        val app = compose.activity
        compose.setContent { BabbleFlowTheme(false) { MeetingViewScreen(app, id) { } } }
        compose.waitUntilIdling { compose.onAllNodesWithTag("meeting-view-title").fetchSemanticsNodes().isNotEmpty() }
    }

    private fun heading(text: String) = compose.onNode(hasText(text) and SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))

    @Test fun `the meeting title is a heading`() {
        open(seed())
        compose.onNodeWithTag("meeting-view-title").assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
    }

    @Test fun `Speakers and Transcript are section headings`() {
        open(seed())
        heading("SPEAKERS").assertExists()
        heading("TRANSCRIPT").assertExists()
    }

    @Test fun `Transcript without speakers is a section heading`() {
        open(seed(withPass = false))
        heading("TRANSCRIPT WITHOUT SPEAKERS").assertExists()
    }

    @Test fun `a speaker row is a button that says what it does`() {
        open(seed())
        val row = compose.onNodeWithTag("speaker-A").fetchSemanticsNode()
        assertEquals(Role.Button, row.config.getOrNull(SemanticsProperties.Role))
        assertEquals("Rename Speaker A", row.config.getOrNull(SemanticsActions.OnClick)?.label)
        assertEquals("Rename Speaker B", compose.onNodeWithTag("speaker-B").fetchSemanticsNode().config.getOrNull(SemanticsActions.OnClick)?.label)
        // The pencil is what makes the rename visible.
        compose.onNodeWithTag("speaker-edit-A", useUnmergedTree = true).assertExists()
        compose.onNodeWithTag("speaker-edit-B", useUnmergedTree = true).assertExists()
    }

    @Test fun `a meeting whose note was edited offers no rename`() {
        open(seed(edited = true))
        compose.onNodeWithTag("speaker-A").assertExists()
        assertNull(compose.onNodeWithTag("speaker-A").fetchSemanticsNode().config.getOrNull(SemanticsActions.OnClick))
        compose.onAllNodesWithTag("speaker-edit-A", useUnmergedTree = true).assertCountEquals(0)
    }

    @Test fun `Copy, Share and Open as note are in the bottom bar and Delete meeting is in the More menu`() {
        open(seed())
        val dock = compose.onNodeWithTag("meeting-view-dock")
        dock.assertExists()
        for (tag in listOf("meeting-view-copy", "meeting-view-share", "meeting-view-open-note")) compose.onNode(hasTestTag(tag) and hasAnyAncestor(hasTestTag("meeting-view-dock"))).assertExists()
        compose.onAllNodesWithTag("meeting-view-delete").assertCountEquals(0)
        compose.onNodeWithContentDescription("More options").performClick()
        compose.onNodeWithTag("meeting-view-delete").assertExists()
        compose.onNodeWithText("Delete meeting").assertExists()
    }

    @Test fun `the bottom bar does not cover the last lines of the transcript`() {
        val lines = 40
        open(seed(lines = lines))
        // The items before the lines: title, status, buttons, speakers and the Transcript heading.
        compose.onNodeWithTag("meeting-view").performScrollToIndex(5 + lines - 1)
        compose.waitForIdle()
        val last = compose.onAllNodesWithTag("line").onLast().getBoundsInRoot()
        val dockTop = compose.onNodeWithTag("meeting-view-dock").getBoundsInRoot().top
        assertTrue("the last line ends at ${last.bottom}, below the bar's top at $dockTop", last.bottom <= dockTop)
    }
}

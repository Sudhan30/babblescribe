package dev.sudharsana.babbleflow

import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.UUID

/** Renaming a speaker from the Meeting view: the dialog, TalkBack, and the text Copy and Share send. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h780dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MeetingRenameUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val key = MeetingTestSupport.key()
    private val id = "m1"
    private val segments = listOf(SpeakerSegment("A", 0, 5_000, "Hello all."), SpeakerSegment("B", 6_000, 9_000, "Hi there."), SpeakerSegment("A", 10_000, 12_000, "Shall we start?"))

    @Before fun setup() {
        val app = compose.activity
        app.appPrefs().edit().clear().commit()
        TranscriptRepository.createForTest(app, AesHistoryCipher { key })
        MeetingRuntime.createForTest(app, AesHistoryCipher { key })
        VoiceRecordingStore.createForTest(java.io.File(app.noBackupFilesDir, "mru-${UUID.randomUUID()}/voice-library"), AesHistoryCipher { key })
        val repo = TranscriptRepository.get(app)
        val recordings = VoiceRecordingStore.get(app)
        recordings.create(id, 16000); recordings.append(id, ByteArray(9600)); recordings.modify(id) { it.copy(status = "complete") }
        val text = MeetingNoteText.build(segments)
        runBlocking { repo.save(TranscriptEntry(id = id, text = text, original = text, source = "meeting", recordingId = id, speechMode = "meeting_speakers"), repo.policy()) }
        val epoch = runBlocking { repo.policy() }.epoch
        val pass = SpeakerPass("p1", 1, runBlocking { repo.entry(id) }!!.activeVersionId, PassMode.PHONE_WORDS,
            speakers = listOf(SpeakerInfo("A", "s0", 7_000), SpeakerInfo("B", "s1", 3_000)), segments = segments)
        MeetingRuntime.get(app).putPass(id, pass, epoch, emptySet())
        MeetingRuntime.get(app).putMeeting(MeetingRecord(id, MeetingStatus.READY, 5), epoch)
        compose.setContent { BabbleFlowTheme(false) { MeetingViewScreen(app, id) { } } }
        compose.waitUntilIdling { compose.onAllNodesWithTag("speaker-A").fetchSemanticsNodes().isNotEmpty() }
    }
    @After fun tearDown() { MeetingRuntime.resetForTest(); TranscriptRepository.resetForTest(); VoiceRecordingStore.resetForTest() }

    private fun app(): Context = compose.activity
    private fun noteText() = runBlocking { TranscriptRepository.get(app()).entry(id)!!.text }
    private fun field() = compose.onNodeWithTag("rename-field")
    private fun open(tag: String = "speaker-A") { compose.onNodeWithTag(tag).performClick(); compose.waitUntilIdling { compose.onAllNodesWithTag("rename-dialog").fetchSemanticsNodes().isNotEmpty() } }
    private fun save() { compose.onNodeWithText("Save").performClick(); compose.waitUntilIdling { compose.onAllNodesWithTag("rename-dialog").fetchSemanticsNodes().isEmpty() } }
    private fun shows(text: String) = compose.waitUntilIdling { compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty() }

    @Test fun `a speaker label is a button that says Rename Speaker A to TalkBack`() {
        val node = compose.onNodeWithTag("speaker-A").fetchSemanticsNode()
        assertEquals(Role.Button, node.config.getOrNull(SemanticsProperties.Role))
        assertEquals("Rename Speaker A", node.config.getOrNull(SemanticsActions.OnClick)?.label)
        val line = compose.onAllNodesWithTag("line-label")[0].fetchSemanticsNode()
        assertEquals(Role.Button, line.config.getOrNull(SemanticsProperties.Role)); assertEquals("Rename Speaker A", line.config.getOrNull(SemanticsActions.OnClick)?.label)
    }

    @Test fun `the dialog opens with the current name, saves a new one and shows it on every line`() {
        open(); field().assertTextContains("Speaker A")
        field().performTextReplacement("  Priya  "); save()
        shows("Priya · under 1 min"); compose.waitUntilIdling { noteText().startsWith("Priya · 00:00:00") }
        assertTrue(compose.onAllNodesWithText("00:00:00 · Priya").fetchSemanticsNodes().isNotEmpty() && compose.onAllNodesWithText("00:00:10 · Priya").fetchSemanticsNodes().isNotEmpty())
        open(); field().assertTextContains("Priya"); compose.onNodeWithText("Cancel").performClick()
        compose.waitUntilIdling { compose.onAllNodesWithTag("rename-dialog").fetchSemanticsNodes().isEmpty() }
        assertTrue("Cancel changes nothing", noteText().startsWith("Priya"))
    }

    @Test fun `the field holds at most 40 characters`() {
        open(); field().performTextReplacement("n".repeat(60))
        assertEquals("n".repeat(40), field().fetchSemanticsNode().config.getOrNull(SemanticsProperties.EditableText)?.text)
        save(); shows("n".repeat(40))
    }

    @Test fun `an empty name returns the speaker to the default label`() {
        open(); field().performTextReplacement("Priya"); save(); shows("Priya")
        open(); field().performTextReplacement("   "); save()
        compose.waitUntilIdling { compose.onAllNodesWithText("Priya", substring = true).fetchSemanticsNodes().isEmpty() }
        compose.waitUntilIdling { noteText() == MeetingNoteText.build(segments) }
        shows("Speaker A")
    }

    @Test fun `Cancel and Back change nothing`() {
        open(); field().performTextReplacement("Nobody"); compose.onNodeWithText("Cancel").performClick()
        compose.waitUntilIdling { compose.onAllNodesWithTag("rename-dialog").fetchSemanticsNodes().isEmpty() }
        assertTrue(compose.onAllNodesWithText("Nobody", substring = true).fetchSemanticsNodes().isEmpty()); assertEquals(MeetingNoteText.build(segments), noteText())
    }

    @Test fun `Copy and Share send the new names`() {
        open(); field().performTextReplacement("Priya"); save(); shows("Priya · under 1 min")
        compose.waitUntilIdling { compose.onAllNodesWithTag("meeting-view-copy").fetchSemanticsNodes().isNotEmpty() && noteText().startsWith("Priya") }
        compose.onNodeWithTag("meeting-view-copy").performClick()
        val copied = (app().getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).primaryClip!!.getItemAt(0).text.toString()
        assertTrue(copied.startsWith("Priya · 00:00:00\nHello all.")); assertTrue(copied.contains("Speaker B · 00:00:06")); assertFalse(copied.contains("Speaker A"))
        compose.onNodeWithTag("meeting-view-share").performClick()
        val chooser = shadowOf(compose.activity).nextStartedActivity
        val shared = chooser.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)!!.getStringExtra(Intent.EXTRA_TEXT)!!
        assertEquals(copied, shared)
    }
}

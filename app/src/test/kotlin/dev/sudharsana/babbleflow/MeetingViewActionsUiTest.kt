package dev.sudharsana.babbleflow

import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.activity.ComponentActivity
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

/** A finished meeting can be copied, shared and opened as a note, with speaker names, and none of it is offered before the transcript exists (G-001). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h780dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MeetingViewActionsUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val sent = mutableListOf<String>()
    private val key = MeetingTestSupport.key()

    @Before fun setup() {
        val app = compose.activity
        app.appPrefs().edit().clear().commit()
        TranscriptRepository.createForTest(app, AesHistoryCipher { key })
        MeetingRuntime.createForTest(app, AesHistoryCipher { key })
        VoiceRecordingStore.createForTest(java.io.File(app.noBackupFilesDir, "mva-${UUID.randomUUID()}/voice-library"), AesHistoryCipher { key })
    }
    @After fun tearDown() { AppVisibility.visible(compose.activity, false); MeetingPassRuntime.resetForTest(); MeetingRuntime.resetForTest(); TranscriptRepository.resetForTest(); VoiceRecordingStore.resetForTest() }

    private fun seed(status: String, withPass: Boolean, plainText: String = "Plain meeting words"): String {
        val app = compose.activity
        val id = "m" + UUID.randomUUID().toString().take(8)
        val repo = TranscriptRepository.get(app)
        val epoch = runBlocking { repo.policy() }.epoch
        VoiceRecordingStore.get(app).let { r -> r.create(id, 16000); r.append(id, ByteArray(9600)); r.modify(id) { it.copy(status = "complete") } }
        if (status == MeetingStatus.READY) runBlocking { repo.save(TranscriptEntry(id = id, text = plainText, recordingId = id, source = "meeting", title = "Planning"), repo.policy()) }
        val meetings = MeetingRuntime.get(app)
        meetings.putMeeting(MeetingRecord(id, status, updatedAt = 5, names = if (withPass) mapOf("p1" to mapOf("A" to "Priya")) else emptyMap()), epoch)
        if (withPass) meetings.putPass(id, SpeakerPass("p1", 1, speakers = listOf(SpeakerInfo("A", "s0", 5_000), SpeakerInfo("B", "s1", 3_000)),
            segments = listOf(SpeakerSegment("A", 0, 5_000, "Hello all."), SpeakerSegment("B", 6_000, 9_000, "Hi Priya."))), epoch, emptySet())
        return id
    }

    private fun open(id: String) {
        val app = compose.activity
        compose.setContent { BabbleFlowTheme(false) { MeetingViewScreen(app, id) { sent += it } } }
        compose.waitUntilIdling { compose.onAllNodesWithTag("meeting-view-title").fetchSemanticsNodes().isNotEmpty() }
    }
    private fun clip() = (compose.activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).primaryClip!!.getItemAt(0).text.toString()
    private val expected = "Priya · 00:00:00\nHello all.\n\nSpeaker B · 00:00:06\nHi Priya."

    @Test fun `Copy puts the whole meeting with speaker names on the clipboard`() {
        open(seed(MeetingStatus.READY, withPass = true))
        compose.onNodeWithTag("meeting-view-copy").performClick()
        assertEquals(expected, clip())
    }

    @Test fun `Share offers the same text through the share sheet and nothing else`() {
        open(seed(MeetingStatus.READY, withPass = true))
        compose.onNodeWithTag("meeting-view-share").performClick()
        val chooser = shadowOf(compose.activity).nextStartedActivity
        assertEquals(Intent.ACTION_CHOOSER, chooser.action)
        val send = chooser.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)!!
        assertEquals(Intent.ACTION_SEND, send.action); assertEquals("text/plain", send.type)
        assertEquals(expected, send.getStringExtra(Intent.EXTRA_TEXT)); assertNull("text only, no stream", send.getParcelableExtra(Intent.EXTRA_STREAM, android.net.Uri::class.java))
    }

    @Test fun `Open as note navigates to the note route that stays a note`() {
        val id = seed(MeetingStatus.READY, withPass = true)
        open(id)
        compose.onNodeWithTag("meeting-view-open-note").performClick()
        assertEquals(listOf(Routes.meetingNote(id)), sent)
    }

    @Test fun `a meeting without speaker labels copies its plain transcript`() {
        open(seed(MeetingStatus.READY, withPass = false))
        compose.onNodeWithTag("meeting-view-copy").performClick()
        assertEquals("Plain meeting words", clip())
        compose.onNodeWithTag("meeting-view-open-note").assertExists()
    }

    @Test fun `none of the three is offered before the transcript exists`() {
        open(seed(MeetingStatus.RECORDED, withPass = false))
        for (t in listOf("meeting-view-copy", "meeting-view-share", "meeting-view-open-note")) compose.onAllNodesWithTag(t).assertCountEquals(0)
    }

    @Test fun `a recorded meeting offers the transcript without speakers and sends nothing until the confirm button`() {
        val id = seed(MeetingStatus.RECORDED, withPass = false)
        // With the speaker pack installed a speaker step can run, so the speaker line and the plain line differ and the sheet must pick the plain one.
        SpeakerPack.dir(compose.activity).let { dir -> dir.mkdirs(); SpeakerPack.FILES.forEach { f -> java.io.RandomAccessFile(java.io.File(dir, f.name), "rw").use { it.setLength(f.bytes) } } }
        val profile = ProviderProfile("fixture", "My GPU", "speech", "transcription", "https://speech.example/v1", "whisper-large-v3", allowNoKey = true)
        compose.activity.saveConnection(profile, ""); compose.activity.activateSpeech(profile)
        AppVisibility.visible(compose.activity, true)
        open(id)
        compose.onNodeWithTag("meeting-view-find").assertExists()
        compose.onNodeWithTag("meeting-view-plain").performScrollTo().assertIsDisplayed().performClick()
        compose.waitUntilIdling { compose.onAllNodesWithTag("confirm-line").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("confirm-sheet").assertExists()
        val line = compose.onNodeWithTag("confirm-line").fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.Text].joinToString("") { it.text }
        val audioMs = VoiceRecordingStore.get(compose.activity).get(id).durationMs
        val plan = MeetingPassPlanner.describe(compose.activity, audioMs, MeetingPassPlanner.languageOf(compose.activity, id))
        assertNotEquals("the two lines differ here, so this test can tell them apart", plan.line, plan.plainLine)
        assertEquals("the sheet shows the plain flow's own line before anything is sent", plan.plainLine, line)
        assertFalse("nothing runs before the confirm button", MeetingPassRuntime.state.value.running)
        assertNull("no pass is queued before the confirm button", shadowOf(compose.activity).nextStartedService)
        compose.onNodeWithTag("confirm-go").performClick()
        compose.waitUntilIdling { MeetingPassRuntime.state.value.running && MeetingPassRuntime.state.value.noteId == id }
        assertTrue("the plain flow was the one started", MeetingPassRuntime.state.value.plain)
        assertNotNull("the pass service was asked to run", shadowOf(compose.activity).nextStartedService)
    }

    @Test fun `a slow read shows a loading bar before the title`() {
        val id = seed(MeetingStatus.RECORDED, withPass = false)
        val app = compose.activity
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        compose.setContent { BabbleFlowTheme(false) { MeetingViewScreen(app, id, load = { c, n -> gate.await(); loadMeetingView(c, n) }) { sent += it } } }
        compose.onNodeWithTag("meeting-view-loading").assertIsDisplayed()
        compose.onAllNodesWithTag("meeting-view-title").assertCountEquals(0)
        gate.complete(Unit)
        compose.waitUntilIdling { compose.onAllNodesWithTag("meeting-view-title").fetchSemanticsNodes().isNotEmpty() }
        compose.onAllNodesWithTag("meeting-view-loading").assertCountEquals(0)
    }

    @Test fun `the text helper applies moves and merges and names`() {
        val pass = SpeakerPass("p", 1, speakers = listOf(SpeakerInfo("A", "s", 1), SpeakerInfo("B", "t", 1)),
            segments = listOf(SpeakerSegment("A", 0, 1, "one"), SpeakerSegment("B", 61_000, 62_000, "two")), moves = listOf(SpeakerMove(1, "A")))
        assertEquals("Ann · 00:00:00\none\n\nAnn · 00:01:01\ntwo", MeetingViewModel.text(pass) { if (it == "A") "Ann" else "x" })
    }

    /** The real NavHost: a tap on a meeting row in Notes must open the Meeting view and stay there, not fall back to Home. */
    @Test fun `tapping a meeting row in Notes opens the Meeting view and stays on it`() {
        val id = seed(MeetingStatus.READY, withPass = false)
        val app = compose.activity
        compose.setContent { BabbleFlowApp(app, "history") }
        compose.waitUntilIdling { compose.onAllNodesWithTag("transcript-$id").fetchSemanticsNodes().isNotEmpty() }
        // The list first draws the note alone (key "note:<id>"); then the join with the audio and the meeting lands from an IO thread and the same row comes back under
        // another key ("take:<id>", now with the meeting mark). A tap pressed on the first row and released on the second is dropped, because the row it started on is
        // gone. The row under its final key (swipe-take:<id>, tagged by SwipeToPinRow) exists only after the join, so tap only once it is there.
        compose.awaitTag("swipe-take:$id")
        compose.onNodeWithTag("transcript-$id").performClick()
        try {
            compose.waitUntilIdling { compose.onAllNodesWithTag("meeting-view-title").fetchSemanticsNodes().isNotEmpty() }
        } catch (timeout: androidx.compose.ui.test.ComposeTimeoutException) {
            // Say which step did not happen: the joined row was there and was tapped, and the Meeting view did not open.
            throw AssertionError("tapped the joined meeting row, the Meeting view did not open; the row is still in Notes: ${compose.onAllNodesWithTag("transcript-$id").fetchSemanticsNodes().isNotEmpty()}", timeout)
        }
        compose.waitForIdle()
        // Still there after the navigation settles: it did not bounce to Home.
        compose.onNodeWithTag("meeting-view-title").assertExists()
        // The page draws its own top bar, so the shell draws none: one back arrow, which names where it goes.
        compose.onAllNodesWithContentDescription("Back to notes").assertCountEquals(1)
        assertEquals(0, compose.onAllNodesWithTag("transcript-$id").fetchSemanticsNodes().size)
    }
}

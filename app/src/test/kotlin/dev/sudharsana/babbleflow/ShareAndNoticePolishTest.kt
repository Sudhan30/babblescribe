package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.onAllNodesWithText
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** W-007, W-013, W-014 and W-021 of the walkthrough: shared note titles, failure reasons, the failure tap and the stale banner. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ShareAndNoticePolishTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val c get() = RuntimeEnvironment.getApplication()

    @After fun clean() { ShareStepFailures.reset(); OpenNote.take(); OpenNote.takeList() }

    // W-007
    @Test fun `the title carries the exact length, in seconds under a minute`() {
        assertEquals("0:02", ShareTitles.clock(2_000)); assertEquals("0:11", ShareTitles.clock(11_000)); assertEquals("0:25", ShareTitles.clock(25_000))
        assertEquals("0:01", ShareTitles.clock(0)); assertEquals("0:12", ShareTitles.clock(11_200))
        assertEquals("1:05", ShareTitles.clock(65_000)); assertEquals("1:02:03", ShareTitles.clock(3_723_000))
        assertEquals("Shared voice note, 0:11", ShareTitles.title(c, 11_000))
        assertNotEquals(ShareTitles.title(c, 6_000), ShareTitles.title(c, 20_000))
    }

    @Test fun `the Notes row of a running job uses the same length title`() {
        val job = ShareJob("j", ShareDestination.NO_CLOUD, "en", 1, ShareState.RUNNING, durationMs = 6_000)
        assertEquals("Shared voice note, 0:06", ShareJobRows.rows(c, listOf(job)).single().title)
    }

    // W-013
    @Test fun `each failure kind has its own sentence and keeps Retry`() {
        val codes = listOf(ShareFailure.ROUTE_KEY_REJECTED, ShareFailure.ROUTE_OFFLINE, ShareFailure.ROUTE_QUOTA, ShareFailure.ROUTE_SERVER)
        val lines = codes.map { ShareText.failure(c, it) }
        assertEquals(4, lines.toSet().size)
        assertFalse(lines.contains(ShareText.failure(c, ShareFailure.ROUTE_ALL_FAILED)))
        codes.forEach { assertTrue(it, ShareText.canRetry(ShareJob("j", ShareDestination.FLOW, "en", 1, ShareState.FAILED, failure = it))) }
        assertTrue(ShareFailure.ALL.containsAll(codes)); assertTrue(ShareTrouble.CODES.containsAll(codes))
    }

    @Test fun `a shared file that failed on a step makes the flow say so until a newer dictation or a success`() {
        val row = SpeechStepRow(1, 1, "OpenAI", "gpt", SpeechStepRow.FAILED, "KEY_REJECTED", 401, 10, 1000, false)
        var clock = 5_000L
        ShareStepFailures.now = { clock }
        try {
            assertNull(lastFailureFor("OpenAI", emptyList(), "gpt"))
            ShareStepFailures.record(listOf(row))
            assertEquals("KEY_REJECTED", lastFailureFor("OpenAI", emptyList(), "gpt"))
            assertNull("another step is untouched", lastFailureFor("Groq", emptyList(), "gpt"))
            val older = TranscriptEntry(text = "t", createdAt = 1_000, speechSteps = listOf(row.copy(outcome = SpeechStepRow.OK, failure = null)))
            assertEquals("a dictation older than the failure does not hide it", "KEY_REJECTED", lastFailureFor("OpenAI", listOf(older), "gpt"))
            val newer = TranscriptEntry(text = "t", createdAt = 9_000, speechSteps = listOf(row.copy(outcome = SpeechStepRow.OK, failure = null)))
            assertNull("a newer working dictation does", lastFailureFor("OpenAI", listOf(newer), "gpt"))
            ShareStepFailures.clear("OpenAI")
            assertNull(lastFailureFor("OpenAI", emptyList(), "gpt"))
        } finally { ShareStepFailures.now = { System.currentTimeMillis() } }
    }

    @Test fun `the Speech flow status reads Key rejected after a rejected shared file`() {
        val step = FlowStep("openai-profile", addedAt = 1)
        val profile = ProviderProfile("openai-profile", "OpenAI", "speech", "transcription", "https://speech.example/v1", "gpt", allowNoKey = true)
        ShareStepFailures.record(listOf(SpeechStepRow(1, 1, "OpenAI", "gpt", SpeechStepRow.FAILED, "KEY_REJECTED", 401, 10, 1000, false)))
        val (status, problem) = stepStatus(c, step, profile, "k", true, true, lastFailureFor("OpenAI", emptyList(), "gpt"))
        assertEquals(c.getString(R.string.flowscr_status_key_rejected), status); assertTrue(problem)
    }

    // W-014
    @Test fun `the failure notice opens the Notes list through the app's own opener, never a note`() {
        val pending = ShareImportService.openList(c)
        val intent = shadowOf(pending).savedIntent
        assertEquals(OpenNoteActivity::class.java.name, intent.component!!.className)
        assertTrue(intent.getBooleanExtra(OpenNoteActivity.EXTRA_LIST, false))
        assertNull(intent.getStringExtra(OpenNoteActivity.EXTRA_NOTE))
        assertTrue(shadowOf(pending).flags and android.app.PendingIntent.FLAG_IMMUTABLE != 0)
    }

    @Test fun `the opener asks for the list once, and an outside intent cannot`() {
        OpenNote.takeList()
        org.robolectric.Robolectric.buildActivity(OpenNoteActivity::class.java, android.content.Intent().putExtra(OpenNoteActivity.EXTRA_LIST, true)).create()
        assertTrue(OpenNote.takeList()); assertFalse(OpenNote.takeList())
        // MainActivity is exported: a list extra on its intent must not reach the in process request.
        requestedScreen("home", android.content.Intent().putExtra("screen", Routes.HISTORY).putExtra(OpenNoteActivity.EXTRA_LIST, true))
        assertFalse(OpenNote.takeList())
    }

    @Test fun `an open note is behind the list and the list itself is not`() {
        assertTrue(noteOpenOverList(Routes.note("abc"))); assertTrue(noteOpenOverList(Routes.NOTE))
        assertFalse(noteOpenOverList(Routes.HISTORY)); assertFalse(noteOpenOverList(Routes.HOME)); assertFalse(noteOpenOverList(null))
    }

    @Test fun `the failure notice that the service posts carries that opener`() {
        val service = org.robolectric.Robolectric.buildService(ShareImportService::class.java).create().get()
        c.getSystemService(android.app.NotificationManager::class.java).createNotificationChannel(
            android.app.NotificationChannel(ShareImportService.CHANNEL, "x", android.app.NotificationManager.IMPORTANCE_DEFAULT))
        service.onJob(ShareJob("fail-1", ShareDestination.NO_CLOUD, "en", 1, ShareState.FAILED, failure = ShareFailure.ROUTE_KEY_REJECTED))
        val posted = c.getSystemService(android.app.NotificationManager::class.java).activeNotifications.single { it.tag == "fail-1" }.notification
        val intent = shadowOf(posted.contentIntent).savedIntent
        assertEquals(OpenNoteActivity::class.java.name, intent.component!!.className)
        assertTrue(intent.getBooleanExtra(OpenNoteActivity.EXTRA_LIST, false))
        assertEquals(c.getString(R.string.share_import_failed_key), posted.extras.getCharSequence(android.app.Notification.EXTRA_TEXT).toString())
    }

    @Test fun `with a note open, a request for the list closes the note, and without the request nothing moves`() {
        val key = javax.crypto.KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val repo = TranscriptRepository(c, TranscriptStore(TranscriptDatabase(c, "w014-${java.util.UUID.randomUUID()}.db"), AesHistoryCipher { key }))
        kotlinx.coroutines.runBlocking { repo.save(TranscriptEntry(id = "n1", text = "an old note", title = "Old note"), repo.policy()) }
        val requests = kotlinx.coroutines.flow.MutableSharedFlow<String>(extraBufferCapacity = 4)
        c.appPrefs().edit().clear().putString(FirstRun.KEY, "phone").commit()
        val studio = null
        compose.setContent { BabbleFlowApp(compose.activity, Routes.HISTORY, repository = repo, studioController = studio, screenRequests = requests) }
        compose.waitUntilIdling { compose.onAllNodesWithText("Old note", substring = true).fetchSemanticsNodes().isNotEmpty() }
        OpenNote.request("n1")
        compose.runOnIdle { requests.tryEmit(Routes.HISTORY) }
        compose.waitUntilIdling { compose.onAllNodesWithTag("note-dock").fetchSemanticsNodes().isNotEmpty() }
        // An ordinary request for Notes, as before, leaves the open note where it is.
        compose.runOnIdle { requests.tryEmit(Routes.HISTORY) }
        compose.waitForIdle()
        assertTrue(compose.onAllNodesWithTag("note-dock").fetchSemanticsNodes().isNotEmpty())
        // The failure notice asks for the list: the note closes and the list shows.
        OpenNote.requestList()
        compose.runOnIdle { requests.tryEmit(Routes.HISTORY) }
        compose.waitUntilIdling { compose.onAllNodesWithTag("note-dock").fetchSemanticsNodes().isEmpty() }
    }

    // W-021
    @Test fun `only a take that heard nothing has a banner that expires`() {
        val none = StudioState(phase = StudioPhase.ERROR, source = "studio", sessionId = "s", failure = StudioFailure(fault = StudioFault.NO_SPEECH))
        assertEquals(NO_SPEECH_BANNER_MS, errorBannerLifetimeMs(none))
        assertNull(errorBannerLifetimeMs(none.copy(failure = StudioFailure(kind = FailureKind.OFFLINE))))
        assertNull(errorBannerLifetimeMs(none.copy(phase = StudioPhase.READY)))
    }

    private fun bar(state: StudioState, dismissed: MutableList<String>) {
        compose.setContent { BabbleFlowTheme { BottomBar(Routes.HOME, state, {}, { false }, {}, {}, dismissError = { dismissed += it }) } }
    }

    @Test fun `the no speech banner ends the failure by itself after its time`() {
        val dismissed = mutableListOf<String>()
        bar(StudioState(phase = StudioPhase.ERROR, source = "studio", sessionId = "s1", message = "No speech", failure = StudioFailure(fault = StudioFault.NO_SPEECH)), dismissed)
        compose.waitForIdle()
        assertTrue(dismissed.isEmpty())
        compose.mainClock.advanceTimeBy(NO_SPEECH_BANNER_MS + 100)
        compose.waitForIdle()
        assertEquals(listOf("s1"), dismissed)
    }

    @Test fun `a failure that can be retried never expires, and Dismiss ends a failure for real`() {
        val kept = mutableListOf<String>()
        bar(StudioState(phase = StudioPhase.ERROR, source = "studio", sessionId = "s2", message = "Offline", retry = true, failure = StudioFailure(kind = FailureKind.OFFLINE)), kept)
        compose.waitForIdle(); compose.mainClock.advanceTimeBy(NO_SPEECH_BANNER_MS * 4); compose.waitForIdle()
        assertTrue(kept.isEmpty())
        compose.onNodeWithTag("bar-banner-dismiss").performClick()
        compose.waitForIdle()
        assertEquals(listOf("s2"), kept)
        assertTrue(compose.onAllNodesWithTag("bar-banner").fetchSemanticsNodes().isEmpty())
    }
}

package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Running and waiting shared files on Home and in Notes (design share-audio-in, sections 4 and 5), with Cancel, Continue, Retry and Dismiss. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ShareJobRowsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = compose.activity
    private fun job(id: String, state: ShareState, created: Long = 1, extra: ShareJob.() -> ShareJob = { this }) =
        ShareJob(id, ShareDestination.NO_CLOUD, "ta", created, state, piecesDone = 2, piecesTotal = 9, durationMs = 5 * 60_000L).extra()

    @Test fun `rows list what is running, waiting, paused or failed, and not what is done`() {
        val rows = ShareJobRows.rows(app, listOf(
            job("done", ShareState.DONE, 1), job("failed", ShareState.FAILED, 2) { copy(failure = ShareFailure.ROUTE_ALL_FAILED) },
            job("run", ShareState.RUNNING, 3), job("wait", ShareState.WAITING_FOR_SERVER, 4), job("paused", ShareState.PAUSED_ASK, 5), job("q", ShareState.QUEUED, 6),
        ))
        assertEquals("failed ones last, the rest oldest first", listOf("run", "wait", "paused", "q", "failed"), rows.map { it.id })
        assertEquals(listOf("Transcribing, 3 of 9", "Waiting for your server", "Tap to continue", "Waiting for its turn"), rows.take(4).map { it.line })
        assertEquals("Shared voice note, 5:00", rows.first().title)
        assertEquals(app.getString(R.string.share_import_failed_route), rows.last().line)
    }
    @Test fun `each row offers the actions that can help`() {
        assertEquals(listOf(ShareJobAction.CANCEL), ShareJobRows.actionsFor(job("a", ShareState.RUNNING)))
        assertEquals(listOf(ShareJobAction.CANCEL), ShareJobRows.actionsFor(job("a", ShareState.WAITING_FOR_SERVER)))
        assertEquals(listOf(ShareJobAction.CONTINUE, ShareJobAction.CANCEL), ShareJobRows.actionsFor(job("a", ShareState.PAUSED_ASK)))
        assertEquals(listOf(ShareJobAction.RETRY, ShareJobAction.DISMISS), ShareJobRows.actionsFor(job("a", ShareState.FAILED) { copy(failure = ShareFailure.ROUTE_ALL_FAILED) }))
        assertEquals("a file that cannot be read again has no Retry", listOf(ShareJobAction.DISMISS), ShareJobRows.actionsFor(job("a", ShareState.FAILED) { copy(failure = ShareFailure.DECODE_FAILED) }))
    }
    @Test fun `a row holds no file name, sender or text`() {
        val row = ShareJobRows.rows(app, listOf(job("secret-id-123", ShareState.RUNNING) { copy(provider = "Groq") })).single()
        assertFalse((row.title + row.line).contains("secret-id-123"))
    }

    private fun home(rows: List<ShareJobRow>, onAction: (ShareJobAction, String) -> Unit = { _, _ -> }) =
        compose.setContent { BabbleFlowTheme(false) { HomeContent(HomeUiState(), shareRows = rows, onShareAction = onAction) } }

    @Test fun `Home shows the rows with their lines and sends each tap with its id`() {
        val taps = mutableListOf<Pair<ShareJobAction, String>>()
        home(ShareJobRows.rows(app, listOf(job("a", ShareState.RUNNING), job("b", ShareState.PAUSED_ASK, 2), job("c", ShareState.FAILED, 3) { copy(failure = ShareFailure.ROUTE_ALL_FAILED) })), { a, id -> taps += a to id })
        compose.onNodeWithTag("share-job-a").assertExists()
        compose.onNodeWithText("Transcribing, 3 of 9").assertExists()
        compose.onNodeWithTag("share-job-cancel-a").performScrollTo().performClick()
        compose.onNodeWithTag("share-job-continue-b").performScrollTo().performClick()
        compose.onNodeWithTag("share-job-retry-c").performScrollTo().performClick()
        compose.onNodeWithTag("share-job-dismiss-c").performScrollTo().performClick()
        assertEquals(listOf(ShareJobAction.CANCEL to "a", ShareJobAction.CONTINUE to "b", ShareJobAction.RETRY to "c", ShareJobAction.DISMISS to "c"), taps)
    }
    @Test fun `Home draws nothing for shared files when there are none`() {
        home(emptyList())
        compose.onNodeWithTag("share-jobs").assertDoesNotExist()
    }

    @Test fun `Notes shows the same rows above the list`() {
        awaitStartupStamp(app) // the startup share recovery must not flip the job seeded below
        val repo = TranscriptRepository(app, TranscriptStore(TranscriptDatabase(app, "sjr-${java.util.UUID.randomUUID()}.db"), AesHistoryCipher { javax.crypto.KeyGenerator.getInstance("AES").generateKey() }), null, null)
        ShareJobs.resetForTest(); java.io.File(app.noBackupFilesDir, "share-jobs.json").delete()
        ShareJobs.get(app).add(job("n1", ShareState.RUNNING))
        compose.setContent { BabbleFlowTheme(false) { HistoryScreen(app, app.appPrefs(), repo, emptyList(), WeeklyScorecard(0, 0, 0), false, "", {}) } }
        compose.waitUntilIdling { compose.onAllNodesWithTag("share-job-n1").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("share-job-cancel-n1").assertExists()
        ShareJobs.get(app).remove("n1"); ShareJobs.resetForTest(); java.io.File(app.noBackupFilesDir, "share-jobs.json").delete()
    }
}

package dev.sudharsana.babbleflow

import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import dev.sudharsana.babbleflow.ui.components.GroupStyle
import dev.sudharsana.babbleflow.ui.components.ListRow
import dev.sudharsana.babbleflow.ui.components.Section
import dev.sudharsana.babbleflow.ui.components.SectionTone
import dev.sudharsana.babbleflow.ui.components.TextAction
import dev.sudharsana.babbleflow.ui.theme.Spacing
import androidx.compose.material3.Text

/** What one tap on a shared file's row does. */
internal enum class ShareJobAction { CANCEL, CONTINUE, RETRY, DISMISS }

/**
 * One shared file as Home and Notes show it (design share-audio-in, sections 4 and 5): a title, one line of where it stands and the actions that can
 * help. It holds no file name, no sender and no text: [title] is the fixed "Shared voice note" with its length when known.
 */
internal data class ShareJobRow(val id: String, val title: String, val line: String, val actions: List<ShareJobAction>)

internal object ShareJobRows {
    /** Running, waiting and paused jobs, then failed ones. A finished job that made its note is not listed: the note is. Oldest first within each. */
    fun rows(c: Context, jobs: List<ShareJob>): List<ShareJobRow> =
        jobs.filter { it.state != ShareState.DONE }.sortedWith(compareBy({ it.state == ShareState.FAILED }, { it.createdAt })).map { job ->
            ShareJobRow(
                job.id,
                if (job.durationMs > 0) ShareTitles.title(c, job.durationMs) else c.getString(R.string.share_job_row_title),
                ShareText.rowLine(c, job), actionsFor(job),
            )
        }

    /** Cancel for a job that has not finished, Continue for one that waits for the user's tap, Retry where retrying can help, Dismiss for a failure. */
    fun actionsFor(job: ShareJob): List<ShareJobAction> = when {
        job.state == ShareState.FAILED -> listOfNotNull(ShareJobAction.RETRY.takeIf { ShareText.canRetry(job) }, ShareJobAction.DISMISS)
        job.state == ShareState.PAUSED_ASK -> listOf(ShareJobAction.CONTINUE, ShareJobAction.CANCEL)
        else -> listOf(ShareJobAction.CANCEL)
    }

    /** Runs [action] for [id]. Android may refuse to start the service; the user is told in one sentence. */
    fun perform(c: Context, action: ShareJobAction, id: String) {
        val app = c.applicationContext
        val refused = when (action) {
            ShareJobAction.CANCEL -> { ShareImportRuntime.cancel(app, id); null }
            ShareJobAction.CONTINUE -> ShareImportRuntime.resume(app, id)
            ShareJobAction.RETRY -> ShareImportRuntime.retry(app, id)
            ShareJobAction.DISMISS -> { ShareImportRuntime.dismiss(app, id); null }
        }
        if (refused != null) Toast.makeText(app, R.string.share_start_refused, Toast.LENGTH_LONG).show()
    }
}

/** The rows of every shared file that is running, waiting, paused or failed, read again whenever the job list changes. */
@Composable internal fun rememberShareJobRows(c: Context): List<ShareJobRow> {
    val jobs = remember { ShareJobs.get(c) }
    val revision by jobs.changes.collectAsState()
    return remember(revision) { ShareJobRows.rows(c, jobs.all()) }
}

@Composable private fun actionLabel(action: ShareJobAction): String = stringResource(when (action) {
    ShareJobAction.CANCEL -> R.string.share_import_cancel
    ShareJobAction.CONTINUE -> R.string.notes_action_continue
    ShareJobAction.RETRY -> R.string.share_job_retry
    ShareJobAction.DISMISS -> R.string.share_job_dismiss
})

/** The group of rows. Nothing is drawn when there is none, so an empty list adds no gap. */
@Composable internal fun ShareJobsSection(rows: List<ShareJobRow>, onAction: (ShareJobAction, String) -> Unit, modifier: Modifier = Modifier) {
    if (rows.isEmpty()) return
    Section(stringResource(R.string.share_import_channel), modifier.testTag("share-jobs"), tone = SectionTone.CAPTURE, style = GroupStyle.Quiet) {
        rows.forEachIndexed { index, row ->
            ListRow(
                row.title, Modifier.testTag("share-job-${row.id}"), supporting = row.line, supportingMaxLines = 2, divider = index != rows.lastIndex, trailingBelow = true,
                trailing = {
                    Row(horizontalArrangement = Arrangement.spacedBy(Spacing.s12)) {
                        row.actions.forEach { action ->
                            TextAction({ onAction(action, row.id) }, Modifier.testTag("share-job-${action.name.lowercase()}-${row.id}")) { Text(actionLabel(action)) }
                        }
                    }
                },
            )
        }
    }
}

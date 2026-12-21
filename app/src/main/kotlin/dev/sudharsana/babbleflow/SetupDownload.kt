package dev.sudharsana.babbleflow

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.sudharsana.babbleflow.ui.components.InlineStatus
import dev.sudharsana.babbleflow.ui.components.SecondaryButton
import dev.sudharsana.babbleflow.ui.components.StatusKind
import dev.sudharsana.babbleflow.ui.theme.Spacing

/** A speech model that is not on the phone yet although its download was started. [stopped] means it needs a Retry. */
internal class PhoneDownload(val model: Model, val stopped: Boolean)

/**
 * The speech model download to tell the person about, read from the downloader alone (nothing extra is stored). A running one wins
 * over a stopped one, and the chosen model over the others. A cancel is not a download.
 */
internal fun phoneDownload(c: Context): PhoneDownload? {
    val chosen = c.appPrefs().getString("model_name", "").orEmpty()
    // Another model downloading from Models says nothing about the chosen one, unless any phone model can serve the take.
    val any = chosen.isBlank() || LanguagePair.current(c) != null || PhoneOnly.isOn(c)
    val missing = MODEL_CATALOG.filter { any || it.archive == chosen }.sortedByDescending { it.archive == chosen }.filterNot { ModelDownloader.isInstalled(c, it) }
    missing.firstOrNull { ModelDownloader.state(it).let { s -> s is DownloadState.Downloading || s is DownloadState.Extracting } }
        ?.let { return PhoneDownload(it, stopped = false) }
    val pending = ModelDownloader.pending(c)
    return missing.firstOrNull {
        val state = ModelDownloader.state(it)
        state is DownloadState.Paused || (state == null && it.archive in pending) ||
            (it.archive == chosen && state is DownloadState.Error && state.kind != DownloadFailure.CANCELLED)
    }?.let { PhoneDownload(it, stopped = true) }
}

/** The download line of a first run step, shown under its header. Null on the steps that show none. */
internal val LocalSetupDownload = compositionLocalOf<(@Composable () -> Unit)?> { null }

/**
 * Whether a later step has something to say about the model. On the cloud key and GPU server path nobody is waiting for it, so only
 * a download that runs or broke is shown there.
 */
internal fun setupDownloadShows(phase: ModelPhase, viaProvider: Boolean): Boolean = when (phase) {
    is ModelPhase.Downloading, ModelPhase.Installing, ModelPhase.Paused, is ModelPhase.Failed -> true
    ModelPhase.Offer, ModelPhase.Cancelled, is ModelPhase.LowStorage -> !viaProvider
    ModelPhase.Ready, ModelPhase.Unsupported -> false
}

/** The speech model's state in one quiet block: progress with Cancel, or what stopped it with one Retry. */
@Composable internal fun SetupDownloadStatus(phase: ModelPhase, onRetry: () -> Unit, onCancel: () -> Unit) {
    if (phase is ModelPhase.Ready || phase is ModelPhase.Unsupported) return
    val running = phase is ModelPhase.Downloading || phase is ModelPhase.Installing
    Column(Modifier.fillMaxWidth().testTag("setup-download"), verticalArrangement = Arrangement.spacedBy(if (running) Spacing.s4 else Spacing.s12)) {
        if (running) {
            val progress = (phase as? ModelPhase.Downloading)?.progress
            Text(
                when {
                    phase is ModelPhase.Installing -> stringResource(R.string.setup_dl_installing)
                    progress == null -> stringResource(R.string.setup_dl_starting)
                    else -> stringResource(R.string.setup_dl_progress, (progress * 100).toInt())
                },
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (progress != null) LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
            else LinearProgressIndicator(Modifier.fillMaxWidth())
            TextButton(onCancel, Modifier.heightIn(min = 48.dp).testTag("setup-download-cancel"), contentPadding = PaddingValues(0.dp)) {
                Text(stringResource(R.string.l10n_su_g_cancel_download), style = MaterialTheme.typography.labelLarge)
            }
        } else {
            val message = when (phase) {
                is ModelPhase.Failed -> failureText(phase)
                ModelPhase.Paused -> stringResource(R.string.setup_dl_paused)
                ModelPhase.Cancelled -> stringResource(R.string.l10n_su_g_cancelled)
                is ModelPhase.LowStorage -> stringResource(R.string.l10n_su_g_fail_storage)
                else -> stringResource(R.string.setup_dl_missing)
            }
            InlineStatus(message, kind = if (phase is ModelPhase.Cancelled) StatusKind.Neutral else StatusKind.Problem)
            SecondaryButton(stringResource(R.string.l10n_su_g_retry_download), onRetry, Modifier.fillMaxWidth().testTag("setup-download-retry"))
        }
    }
}

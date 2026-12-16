package dev.sudharsana.babbleflow

import android.content.Context
import android.net.ConnectivityManager
import android.text.format.Formatter
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import dev.sudharsana.babbleflow.ui.components.GroupStyle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import dev.sudharsana.babbleflow.ui.components.DialogText
import dev.sudharsana.babbleflow.ui.components.EditorialDialog
import dev.sudharsana.babbleflow.ui.components.InlineStatus
import dev.sudharsana.babbleflow.ui.components.ListRow
import dev.sudharsana.babbleflow.ui.components.PrimaryButton
import dev.sudharsana.babbleflow.ui.components.SecondaryButton
import dev.sudharsana.babbleflow.ui.components.Section
import dev.sudharsana.babbleflow.ui.components.StatusKind
import dev.sudharsana.babbleflow.ui.theme.Spacing
import java.io.File

internal enum class PhoneUnavailable { MEMORY, ABI }

/** What the This phone step and its model are in right now, for the Polishing flow screen. */
internal sealed interface PhoneModelState {
    /** No catalog model can run here: [why], and for memory the smallest amount a model needs. */
    data class Unavailable(val why: PhoneUnavailable, val needBytes: Long) : PhoneModelState
    data class NeedsDownload(val partialBytes: Long) : PhoneModelState
    data class Downloading(val progress: Float) : PhoneModelState
    /** The system stopped the download (no network, time budget). The partial file stays and the queue continues it. */
    data object Paused : PhoneModelState
    /** All bytes are in and the whole file is being hashed (15 to 30 seconds). */
    data object Checking : PhoneModelState
    data object Ready : PhoneModelState
    /** The last try in this process stopped: [kind] says why (network, storage, checksum). */
    data class Failed(val kind: DownloadFailure) : PhoneModelState
}

/** Pure: the state from what the phone is, what is on it and what the downloader last said. [model] is the one chosen for this phone, null when none fits. */
internal fun phoneModelState(device: LocalPolishDevice, model: LocalPolishModel?, ready: Boolean, partialBytes: Long, download: DownloadState?, models: List<LocalPolishModel> = LocalPolishModels.ALL): PhoneModelState {
    if (LocalPolishGate.ABI !in device.abis) return PhoneModelState.Unavailable(PhoneUnavailable.ABI, 0)
    if (model == null) return PhoneModelState.Unavailable(PhoneUnavailable.MEMORY, models.minOfOrNull { it.minTotalMemBytes } ?: 0)
    if (ready) return PhoneModelState.Ready
    return when {
        download is DownloadState.Downloading -> if (download.progress >= 0.999f) PhoneModelState.Checking else PhoneModelState.Downloading(download.progress)
        download is DownloadState.Paused -> PhoneModelState.Paused
        download is DownloadState.Error && download.kind != DownloadFailure.CANCELLED -> PhoneModelState.Failed(download.kind)
        else -> PhoneModelState.NeedsDownload(partialBytes)
    }
}

/** What a failed polishing model download says: storage, a failed integrity check (it starts again), or the connection. */
internal fun failedTextRes(kind: DownloadFailure): Int = when (kind) {
    DownloadFailure.STORAGE -> R.string.phone_model_notice_storage
    DownloadFailure.CHECKSUM -> R.string.phone_model_notice_checksum
    else -> R.string.phone_model_failed_network
}

/** The one status word of the step's row. A problem is something the user can act on. */
internal fun phoneStatusLabel(c: Context, state: PhoneModelState): Pair<String, Boolean> = when (state) {
    is PhoneModelState.Unavailable -> c.getString(R.string.phone_status_unavailable) to true
    is PhoneModelState.NeedsDownload -> c.getString(R.string.phone_status_needs_model) to true
    is PhoneModelState.Downloading -> c.getString(R.string.phone_model_downloading, (state.progress * 100).toInt().coerceIn(0, 99)) to false
    PhoneModelState.Checking -> c.getString(R.string.phone_model_checking) to false
    PhoneModelState.Paused -> c.getString(R.string.phone_model_paused) to false
    PhoneModelState.Ready -> c.getString(R.string.phone_model_ready) to false
    is PhoneModelState.Failed -> c.getString(failedTextRes(state.kind)) to true
}

/** Why a phone cannot run the model, in words: "Needs about 5.5 GB of memory". */
internal fun phoneUnavailableReason(c: Context, state: PhoneModelState.Unavailable): String = when (state.why) {
    PhoneUnavailable.ABI -> c.getString(R.string.phone_unavailable_abi)
    PhoneUnavailable.MEMORY -> c.getString(R.string.phone_unavailable_memory, gigabytes(state.needBytes))
}

internal fun gigabytes(bytes: Long): String = String.format(java.util.Locale.getDefault(), "%.1f GB", bytes / (1024.0 * 1024 * 1024))
internal fun sizeText(c: Context, bytes: Long): String = Formatter.formatShortFileSize(c, bytes)

/** The model of this phone with what the screen needs to know about it. Reads files (a stat and a small marker): call it off the composition's hot path. */
internal class PhoneModelInfo(val device: LocalPolishDevice, val model: LocalPolishModel?, val ready: Boolean, val partialBytes: Long, val storageOk: Boolean) {
    companion object {
        fun read(c: Context, downloader: LocalModelDownloader = LocalModelDownloader(c.filesDir, File(c.cacheDir, "litertlm"))): PhoneModelInfo {
            val device = LocalPhoneModel.deviceProvider(c)
            val model = LocalPhoneModel.choose(device, savedId = LocalPhoneModel.savedId(c)) { downloader.isReady(it) }
            val ready = model != null && downloader.isReady(model)
            val storage = model == null || ready || LocalPolishGate.check(model, device) != LocalPolishGateResult.NOT_ENOUGH_STORAGE
            return PhoneModelInfo(device, model, ready, model?.let(downloader::partialBytes) ?: 0L, storage)
        }
    }
}

/** Starts the download of this phone's polishing model and says nothing else: it never adds a step to the polishing flow. The error text when the download cannot start, else null. */
internal fun startPhoneModelDownload(c: Context, model: LocalPolishModel): String? =
    if (LocalPolishDownloads.start(c, model)) null else c.getString(R.string.phone_model_failed_network)

/** The question before a download on mobile data. */
@Composable internal fun PhoneMeteredDialog(
    c: Context, bytes: Long, onDismiss: () -> Unit, onConfirm: () -> Unit,
    /** The dialog title; the polishing model's "This phone" unless a caller (the speech model download) names its own. */
    title: String = stringResource(R.string.phone_dialog_title),
) = EditorialDialog(
    title, onDismiss = onDismiss,
    confirmText = stringResource(R.string.phone_dialog_download_mobile), dismissText = stringResource(R.string.phone_model_cancel),
    onConfirm = onConfirm,
) { DialogText(stringResource(R.string.phone_dialog_metered, sizeText(c, bytes))) }

/**
 * The mobile data question before a speech model or the speaker pack downloads (the polishing model has its own). Returns the function a Download button
 * calls: on an unmetered network it runs [start] at once, on mobile data it shows the question first and runs [start] only after the confirm tap.
 * A restart that resumes a download never goes through here, so it never asks.
 */
@Composable internal fun rememberSpeechDownloadGate(c: Context, onDismiss: () -> Unit = {}, start: (Model) -> Unit): (Model) -> Unit {
    var pending by remember { mutableStateOf<Model?>(null) }
    pending?.let { model ->
        PhoneMeteredDialog(
            c, model.sizeMb * 1024L * 1024L, onDismiss = { pending = null; onDismiss() }, onConfirm = { pending = null; start(model) },
            title = stringResource(if (model.archive == SpeakerPack.ARCHIVE) R.string.speaker_dialog_title else R.string.speech_download_title),
        )
    }
    return { model -> if (isMetered(c)) pending = model else start(model) }
}

internal fun isMetered(c: Context): Boolean = runCatching { (c.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager).isActiveNetworkMetered }.getOrDefault(false)

/**
 * "Add a step", This phone: says what the step is (it runs on this phone, nothing is sent, it works under On this phone only), which model it uses and
 * how big the download is, and starts the download with the add. A phone that cannot run a model gets the reason and no button to add.
 */
@Composable internal fun AddPhoneStepDialog(c: Context, info: PhoneModelInfo, metered: Boolean = isMetered(c), onAdd: (download: Boolean) -> Unit, onClose: () -> Unit) {
    val model = info.model
    val state = phoneModelState(info.device, model, info.ready, info.partialBytes, null)
    val needsDownload = model != null && !info.ready
    val canDownload = needsDownload && info.storageOk
    EditorialDialog(
        stringResource(R.string.phone_dialog_title), onDismiss = onClose,
        confirmText = when {
            state is PhoneModelState.Unavailable -> stringResource(R.string.phone_dialog_close)
            canDownload && metered -> stringResource(R.string.phone_dialog_download_mobile)
            canDownload -> stringResource(R.string.phone_dialog_add_download)
            else -> stringResource(R.string.phone_dialog_add)
        },
        onConfirm = { if (state is PhoneModelState.Unavailable) onClose() else onAdd(canDownload) },
        dismissText = if (state is PhoneModelState.Unavailable) null else stringResource(R.string.phone_model_cancel),
    ) {
        if (state is PhoneModelState.Unavailable) {
            DialogText(
                if (state.why == PhoneUnavailable.ABI) stringResource(R.string.phone_dialog_unavailable_abi)
                else stringResource(R.string.phone_dialog_unavailable_memory, gigabytes(state.needBytes)),
            )
        } else if (model != null) {
            DialogText(stringResource(R.string.phone_dialog_body, model.displayName))
            // A model that can do full polishing follows the style the user picks; only a Light only model always uses light polishing.
            DialogText(stringResource(if (PolishStyles.POLISHED in model.styles) R.string.phone_dialog_styles else R.string.phone_dialog_light))
            if (needsDownload) {
                DialogText(stringResource(R.string.phone_dialog_size, sizeText(c, (model.bytes - info.partialBytes).coerceAtLeast(0))))
                if (metered) InlineStatus(stringResource(R.string.phone_dialog_metered, sizeText(c, model.bytes)), kind = StatusKind.Problem)
                if (!info.storageOk) InlineStatus(stringResource(R.string.phone_dialog_storage, sizeText(c, model.bytes + LocalPolishGate.SPARE_STORAGE_BYTES)), kind = StatusKind.Problem)
            }
        }
    }
}

/**
 * The model on this phone: its name and size, the state of the download with progress and Cancel, and Remove and Check once it is there. Shown when
 * the flow has the This phone step, or a model is on the phone. The text says plainly that only the download reaches the internet.
 */
@Composable internal fun PhoneModelSection(
    c: Context, info: PhoneModelInfo, download: DownloadState?, onDownload: () -> Unit, onCancel: () -> Unit, onChanged: () -> Unit,
) {
    val model = info.model ?: return
    val state = phoneModelState(info.device, model, info.ready, info.partialBytes, download)
    var message by remember { mutableStateOf("") }
    var messageKind by remember { mutableStateOf(StatusKind.Problem) }
    var checking by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    Section(stringResource(R.string.phone_model_section), Modifier.testTag("phone-model-section"), style = GroupStyle.Primary) {
        ListRow(
            stringResource(R.string.phone_model_name_size, model.displayName, sizeText(c, model.bytes)), Modifier.testTag("phone-model-row"),
            supporting = phoneStatusLabel(c, state).first, divider = false,
        )
        when (state) {
            is PhoneModelState.Downloading -> LinearProgressIndicator(progress = { state.progress }, Modifier.fillMaxWidth().padding(bottom = Spacing.s12).testTag("phone-model-progress"))
            PhoneModelState.Checking, PhoneModelState.Paused -> LinearProgressIndicator(Modifier.fillMaxWidth().padding(bottom = Spacing.s12).testTag("phone-model-progress"))
            is PhoneModelState.NeedsDownload -> if (state.partialBytes > 0) Text(
                stringResource(R.string.phone_model_partial, sizeText(c, state.partialBytes)), Modifier.padding(bottom = Spacing.s8),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            else -> {}
        }
        Row(Modifier.fillMaxWidth().padding(bottom = Spacing.s12), horizontalArrangement = Arrangement.spacedBy(Spacing.s8)) {
            when (state) {
                is PhoneModelState.NeedsDownload, is PhoneModelState.Failed ->
                    PrimaryButton(stringResource(R.string.phone_model_download), onDownload, Modifier.testTag("phone-model-download"), enabled = info.storageOk)
                is PhoneModelState.Downloading, PhoneModelState.Checking, PhoneModelState.Paused ->
                    SecondaryButton(stringResource(R.string.phone_model_cancel), onCancel, Modifier.testTag("phone-model-cancel"), enabled = state !is PhoneModelState.Checking)
                PhoneModelState.Ready -> {
                    SecondaryButton(stringResource(R.string.phone_model_check), {
                        if (!checking) { checking = true; message = NO_MESSAGE; scope.launch {
                            val r = withContext(Dispatchers.IO) { LocalModelDownloader(c.filesDir, File(c.cacheDir, "litertlm")).checkResult(model) }
                            checking = false
                            // A check that removed the marker leaves no model: the finished download it followed must not keep reading as a model that runs.
                            if (r != CheckResult.OK && r != CheckResult.BUSY) LocalPolishDownloads.forget(model.id)
                            // Busy is not a failed check: the model is untouched, so it must not say the file failed.
                            messageKind = if (r == CheckResult.OK) StatusKind.Success else StatusKind.Problem
                            message = when (r) {
                                CheckResult.BUSY -> c.getString(R.string.phone_model_busy)
                                CheckResult.OK -> c.getString(R.string.phone_model_check_ok)
                                else -> c.getString(R.string.phone_model_check_failed)
                            }
                            onChanged()
                        } }
                    }, Modifier.testTag("phone-model-check"), enabled = !checking)
                    SecondaryButton(stringResource(R.string.phone_model_remove), {
                        message = NO_MESSAGE; messageKind = StatusKind.Problem
                        when (LocalModelDownloader(c.filesDir, File(c.cacheDir, "litertlm")).removeResult(model)) {
                            RemoveResult.REMOVED -> { LocalPolishDownloads.forget(model.id); onChanged() }
                            RemoveResult.BUSY -> message = c.getString(R.string.phone_model_busy)
                            RemoveResult.INCOMPLETE -> { LocalPolishDownloads.forget(model.id); message = c.getString(R.string.phone_model_remove_failed); onChanged() }
                        }
                    }, Modifier.testTag("phone-model-remove"))
                }
                is PhoneModelState.Unavailable -> {}
            }
        }
        if (!info.storageOk && state is PhoneModelState.NeedsDownload) InlineStatus(stringResource(R.string.phone_dialog_storage, sizeText(c, model.bytes + LocalPolishGate.SPARE_STORAGE_BYTES)), kind = StatusKind.Problem)
        InlineStatus(message, Modifier.testTag("phone-model-message"), kind = messageKind)
        Text(stringResource(R.string.phone_model_privacy), Modifier.padding(bottom = Spacing.s12), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}


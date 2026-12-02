package dev.sudharsana.babbleflow

import androidx.compose.ui.res.stringResource
import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import dev.sudharsana.babbleflow.ui.components.AppSheet
import dev.sudharsana.babbleflow.ui.components.Card
import dev.sudharsana.babbleflow.ui.components.GroupStyle
import dev.sudharsana.babbleflow.ui.components.InlineStatus
import dev.sudharsana.babbleflow.ui.components.ListRow
import dev.sudharsana.babbleflow.ui.components.NavRow
import dev.sudharsana.babbleflow.ui.components.Section
import dev.sudharsana.babbleflow.ui.components.StatusKind
import dev.sudharsana.babbleflow.ui.theme.Spacing
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/** What one row of the Polishing list is in right now. */
internal sealed interface PolishingRowState {
    /** This phone cannot run the model: [reason] says why (memory or processor). No Download is offered. */
    data class Unavailable(val reason: PhoneModelState.Unavailable) : PolishingRowState
    data class NeedsDownload(val storageOk: Boolean) : PolishingRowState
    data class Downloading(val progress: Float) : PolishingRowState
    data object Checking : PolishingRowState
    data object Paused : PolishingRowState
    data class Failed(val kind: DownloadFailure, val storageOk: Boolean) : PolishingRowState
    /** The file is on the phone. [inUse] is true when the This phone step of the flow uses it. */
    data class Installed(val inUse: Boolean) : PolishingRowState
}

/** One row of the Polishing list: a catalog model, its speed label, whether it is the recommended one for this phone and language, and its state. */
internal class PolishingRow(val model: LocalPolishModel, val speed: LocalPolishSpeed, val recommended: Boolean, val state: PolishingRowState)

/** What the Models screen's Polishing section reads from disk: this phone, the models on it, and what the This phone step of the flow holds. */
internal class PolishingModels(val device: LocalPolishDevice, val installedIds: Set<String>, val savedId: String?, val phoneStepId: String?) {
    val flowHasPhone get() = phoneStepId != null

    companion object {
        /** Reads files (a stat and a small marker each): call it off the main thread. */
        fun read(c: Context, downloader: LocalModelDownloader = LocalModelDownloader(c.filesDir, File(c.cacheDir, "litertlm"))): PolishingModels {
            val step = PolishFlows.load(c).steps.firstOrNull { it.isPhone }
            return PolishingModels(
                LocalPhoneModel.deviceProvider(c), LocalPolishModels.ALL.filter { downloader.isReady(it) }.map { it.id }.toSet(),
                step?.model?.takeIf { it.isNotBlank() }, step?.id,
            )
        }
    }
}

/** The pure rules of the Polishing list (design polish-model-choice section 4.5). */
internal object PolishingList {
    /** One row per catalog model in speed order. [language] is the app language code, for the Recommended badge. */
    fun rows(
        data: PolishingModels, downloads: Map<String, DownloadState>, language: String?, models: List<LocalPolishModel> = LocalPolishModels.ALL,
    ): List<PolishingRow> {
        val device = data.device
        val chosen = LocalPhoneModel.choose(device, models, data.savedId) { it.id in data.installedIds }
        val recommended = LocalPolishChoice.recommended(device, language, models)
        return models.sortedBy { it.speedRank }.map { m ->
            val installed = m.id in data.installedIds
            val gate = LocalPolishGate.check(m, device, modelAlreadyOnPhone = true)
            val download = downloads[m.id]
            val storageOk = LocalPolishGate.check(m, device) != LocalPolishGateResult.NOT_ENOUGH_STORAGE
            val state: PolishingRowState = when {
                installed && gate == LocalPolishGateResult.OK -> PolishingRowState.Installed(data.flowHasPhone && chosen?.id == m.id)
                gate == LocalPolishGateResult.UNSUPPORTED_ABI -> PolishingRowState.Unavailable(PhoneModelState.Unavailable(PhoneUnavailable.ABI, 0))
                gate == LocalPolishGateResult.NOT_ENOUGH_MEMORY -> PolishingRowState.Unavailable(PhoneModelState.Unavailable(PhoneUnavailable.MEMORY, m.minTotalMemBytes))
                download is DownloadState.Downloading -> if (download.progress >= 0.999f) PolishingRowState.Checking else PolishingRowState.Downloading(download.progress)
                download is DownloadState.Paused -> PolishingRowState.Paused
                download is DownloadState.Error && download.kind != DownloadFailure.CANCELLED -> PolishingRowState.Failed(download.kind, storageOk)
                else -> PolishingRowState.NeedsDownload(storageOk)
            }
            PolishingRow(m, LocalPolishChoice.speedLabel(m, models), recommended?.id == m.id, state)
        }
    }

    /**
     * A tap on a downloaded model makes it the model of the This phone step and changes nothing else. False when the flow has no This phone step,
     * the model is not on the phone, or the phone cannot run it: the caller then shows the model's sheet instead.
     */
    fun use(c: Context, data: PolishingModels, model: LocalPolishModel): Boolean {
        val stepId = data.phoneStepId ?: return false
        if (model.id !in data.installedIds || !LocalPhoneModel.fits(model, data.device)) return false
        PolishFlows.updateStep(c, stepId, model.id)
        return true
    }

    /** The styles a model offers. A null [c] gives the English names; the screens pass a context for the phone's language. */
    fun stylesText(model: LocalPolishModel, c: Context? = null): String =
        PolishStyles.IDS.filter { it in model.styles }.joinToString(", ") { styleName(it, c) }

    private fun styleName(id: String, c: Context?): String {
        val (english, res) = when (id) {
            PolishStyles.FILLERS -> "Fillers only" to R.string.l10n_fin_c_pstyle_fillers
            PolishStyles.LIGHT -> "Light" to R.string.l10n_fin_c_pstyle_light
            PolishStyles.POLISHED -> "Polished" to R.string.l10n_fin_c_pstyle_polished
            else -> "Custom" to R.string.l10n_fin_c_pstyle_custom
        }
        return c?.getString(res) ?: english
    }

    /** "All languages" for an empty set, else the names in the phone's language. */
    fun languagesText(model: LocalPolishModel, locale: java.util.Locale = java.util.Locale.getDefault(), c: Context? = null): String =
        if (model.languages.isEmpty()) (c?.getString(R.string.l10n_fin_c_all_languages) ?: "All languages") else model.languages.map { TranscriptionLanguages.displayName(it, locale) }.sorted().joinToString(", ")

    fun summary(c: Context, model: LocalPolishModel, speed: LocalPolishSpeed): String = "${speed.label(c)} · ${sizeText(c, model.bytes)} · ${stylesText(model, c)}"
}

/** How many models are on the phone and how much space they use, over speech, speaker label and polishing models. */
internal class ModelStorage(val count: Int, val usedBytes: Long) {
    companion object {
        /** Bytes of every file under [dir]; 0 for a folder that is not there. */
        fun dirBytes(dir: File): Long = if (!dir.exists()) 0L else dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }

        /** The sum over the folders of installed speech models, the speaker pack's folder (null when not installed) and the files of ready polishing models. */
        fun total(speechDirs: List<File>, speakerDir: File?, polishFiles: List<File>): Long =
            speechDirs.sumOf(::dirBytes) + (speakerDir?.let(::dirBytes) ?: 0L) + polishFiles.sumOf { if (it.isFile) it.length() else 0L }

        /** Reads files: call it off the main thread. */
        fun read(c: Context, downloader: LocalModelDownloader = LocalModelDownloader(c.filesDir, File(c.cacheDir, "litertlm"))): ModelStorage {
            val speech = MODEL_CATALOG.filter { ModelDownloader.isInstalled(c, it) }
            val pack = SpeakerPack.isInstalled(c)
            val polish = LocalPolishModels.ALL.filter { downloader.isReady(it) }
            val bytes = total(speech.map { ModelDownloader.modelDir(c, it) }, if (pack) ModelDownloader.modelDir(c, SpeakerPack.MODEL) else null, polish.map { downloader.file(it) })
            return ModelStorage(speech.size + (if (pack) 1 else 0) + polish.size, bytes)
        }
    }
}

/**
 * The Polishing part of the Models screen: one row per catalog model in speed order, each with its speed label, size and styles, a Recommended badge,
 * and Download, progress, In use or the reason the phone cannot run it. A tap on a downloaded model chooses it for the This phone step; a flow without
 * that step keeps the "Use it for polishing" row. Details opens the model's sheet. Downloading here never adds a step to the polishing flow.
 */
@Composable internal fun PolishingModelsSection(c: Context, revision: Int, navigate: (String) -> Unit, onChanged: () -> Unit) {
    val downloads by LocalPolishDownloads.states.collectAsState()
    // The files are read when a download ends or something changes, not on every progress tick, and never on the main thread.
    val settled = downloads.mapValues { it.value !is DownloadState.Downloading }
    var tick by remember { mutableIntStateOf(0) }
    var read by remember { mutableStateOf<PolishingModels?>(null) }
    LaunchedEffect(revision, settled, tick) { read = withContext(Dispatchers.IO) { PolishingModels.read(c) } }
    var message by remember { mutableStateOf("") }
    var meteredFor by remember { mutableStateOf<LocalPolishModel?>(null) }
    var sheetFor by rememberSaveable { mutableStateOf<String?>(null) }

    Column(verticalArrangement = Arrangement.spacedBy(Spacing.s8)) {
        Text(stringResource(R.string.l10n_set_polish_title), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
        Text(
            stringResource(R.string.l10n_set_polish_desc),
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    val data = read ?: return
    val language = androidx.compose.ui.platform.LocalConfiguration.current.locales[0].language
    val rows = PolishingList.rows(data, downloads, language)
    fun download(m: LocalPolishModel) { message = startPhoneModelDownload(c, m).orEmpty(); tick++ }
    fun remove(m: LocalPolishModel) {
        message = NO_MESSAGE
        when (LocalModelDownloader(c.filesDir, File(c.cacheDir, "litertlm")).removeResult(m)) {
            RemoveResult.REMOVED -> { LocalPolishDownloads.forget(m.id); tick++; onChanged() }
            RemoveResult.BUSY -> message = c.getString(R.string.phone_model_busy)
            RemoveResult.INCOMPLETE -> { message = c.getString(R.string.phone_model_remove_failed); tick++; onChanged() }
        }
    }
    val unavailableAll = rows.isNotEmpty() && rows.all { it.state is PolishingRowState.Unavailable }
    if (unavailableAll) {
        // No model runs here: one reason (the smallest memory need, or the processor), not a list of rows that all say no.
        val reasons = rows.map { (it.state as PolishingRowState.Unavailable).reason }
        val reason = reasons.firstOrNull { it.why == PhoneUnavailable.ABI } ?: reasons.minBy { it.needBytes }
        Text(phoneUnavailableReason(c, reason), Modifier.testTag("polishing-unavailable"), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    } else Section(stringResource(R.string.l10n_set_polish_models), Modifier.testTag("polishing-models"), style = GroupStyle.Primary) {
        rows.forEachIndexed { i, row ->
            val m = row.model
            val state = row.state
            ListRow(
                m.displayName, Modifier.testTag("polishing-row-${m.id}"), supporting = PolishingList.summary(c, m, row.speed),
                supportingMaxLines = 2, divider = i < rows.lastIndex, trailingBelow = true,
                onClick = {
                    message = NO_MESSAGE
                    if (PolishingList.use(c, data, m)) { tick++; onChanged() } else sheetFor = m.id
                },
                trailing = {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.s8)) {
                        Column(Modifier.weight(1f)) {
                            if (row.recommended) Text(stringResource(R.string.l10n_set_polish_recommended), Modifier.testTag("polishing-recommended-${m.id}"), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                            when (state) {
                                is PolishingRowState.Unavailable -> Text(phoneUnavailableReason(c, state.reason), Modifier.testTag("polishing-reason-${m.id}"), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                is PolishingRowState.Downloading -> Text(c.getString(R.string.phone_model_downloading, (state.progress * 100).toInt().coerceIn(0, 99)), Modifier.testTag("polishing-status-${m.id}"), style = MaterialTheme.typography.labelLarge)
                                PolishingRowState.Checking -> Text(c.getString(R.string.phone_model_checking), Modifier.testTag("polishing-status-${m.id}"), style = MaterialTheme.typography.labelLarge)
                                PolishingRowState.Paused -> Text(c.getString(R.string.phone_model_paused), Modifier.testTag("polishing-status-${m.id}"), style = MaterialTheme.typography.labelLarge)
                                is PolishingRowState.Failed -> Text(
                                    c.getString(failedTextRes(state.kind)),
                                    Modifier.testTag("polishing-status-${m.id}"), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error,
                                )
                                is PolishingRowState.Installed -> Text(stringResource(if (state.inUse) R.string.l10n_dr_md_in_use else R.string.settings_speech_route_phone), Modifier.testTag("polishing-status-${m.id}"), style = MaterialTheme.typography.labelLarge)
                                is PolishingRowState.NeedsDownload -> {}
                            }
                        }
                        val storageOk = when (state) { is PolishingRowState.NeedsDownload -> state.storageOk; is PolishingRowState.Failed -> state.storageOk; else -> true }
                        when (state) {
                            is PolishingRowState.NeedsDownload, is PolishingRowState.Failed -> TextButton({
                                if (!storageOk) message = c.getString(R.string.phone_dialog_storage, sizeText(c, m.bytes + LocalPolishGate.SPARE_STORAGE_BYTES))
                                else if (isMetered(c)) meteredFor = m else download(m)
                            }, Modifier.testTag("polishing-download-${m.id}")) { Text(c.getString(R.string.phone_model_download), style = MaterialTheme.typography.labelLarge) }
                            is PolishingRowState.Downloading, PolishingRowState.Paused -> TextButton({ LocalPolishDownloads.cancel(m.id, c) }, Modifier.testTag("polishing-cancel-${m.id}")) { Text(c.getString(R.string.phone_model_cancel), style = MaterialTheme.typography.labelLarge) }
                            else -> {}
                        }
                        TextButton({ sheetFor = m.id }, Modifier.testTag("polishing-details-${m.id}")) { Text(stringResource(R.string.l10n_set_polish_details), style = MaterialTheme.typography.labelLarge) }
                    }
                },
            )
        }
    }
    if (!data.flowHasPhone && !unavailableAll) {
        Card {
            NavRow(
                stringResource(R.string.l10n_set_polish_use_it), stringResource(R.string.l10n_set_polish_use_it_desc),
                { navigate(Routes.POLISH_FLOW) }, Modifier.testTag("polishing-use-it"), divider = false,
            )
        }
    }
    InlineStatus(message, kind = StatusKind.Problem)
    meteredFor?.let { m -> PhoneMeteredDialog(c, m.bytes, onDismiss = { meteredFor = null }, onConfirm = { meteredFor = null; download(m) }) }
    rows.firstOrNull { it.model.id == sheetFor }?.let { row ->
        PolishingModelSheet(c, row, onDismiss = { sheetFor = null }, onRemove = { remove(row.model); sheetFor = null })
    }
}

/** The sheet of one model: size, speed, languages, styles, licence and Remove (only when its file is on the phone). */
@OptIn(ExperimentalMaterial3Api::class)
@Composable internal fun PolishingModelSheet(c: Context, row: PolishingRow, onDismiss: () -> Unit, onRemove: () -> Unit) {
    val m = row.model
    AppSheet(onDismiss, Modifier.testTag("polishing-sheet"), title = m.displayName) {
        SheetFact(c.getString(R.string.l10n_fin_c_fact_size), sizeText(c, m.bytes), "polishing-sheet-size")
        SheetFact(c.getString(R.string.l10n_fin_c_fact_speed), row.speed.label(c), "polishing-sheet-speed")
        SheetFact(c.getString(R.string.l10n_fin_c_fact_languages), PolishingList.languagesText(m, c = c), "polishing-sheet-languages")
        SheetFact(c.getString(R.string.l10n_fin_c_fact_styles), PolishingList.stylesText(m, c), "polishing-sheet-styles")
        SheetFact(c.getString(R.string.l10n_fin_c_fact_licence), ModelLicences.name(m.licence), "polishing-sheet-licence")
        if (row.state is PolishingRowState.Installed) {
            TextButton(onRemove, Modifier.testTag("polishing-sheet-remove")) { Text(c.getString(R.string.phone_model_remove), style = MaterialTheme.typography.labelLarge) }
        }
    }
}

@Composable private fun SheetFact(label: String, value: String, tag: String) {
    Column(Modifier.testTag(tag)) {
        Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
    }
}


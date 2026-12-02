package dev.sudharsana.babbleflow

import androidx.compose.material.icons.rounded.SearchOff
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import android.content.Context
import android.content.SharedPreferences
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.Spacer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.dp
import dev.sudharsana.babbleflow.ui.components.Card
import dev.sudharsana.babbleflow.ui.components.DialogText
import dev.sudharsana.babbleflow.ui.components.EditorialDialog
import dev.sudharsana.babbleflow.ui.components.EmptyState
import dev.sudharsana.babbleflow.ui.components.InlineStatus
import dev.sudharsana.babbleflow.ui.components.LearnMoreSettings
import dev.sudharsana.babbleflow.ui.components.NavRow
import dev.sudharsana.babbleflow.ui.components.SecondaryButton
import dev.sudharsana.babbleflow.ui.components.SettingsColumn
import dev.sudharsana.babbleflow.ui.components.StatusKind
import dev.sudharsana.babbleflow.ui.components.StatusLine
import dev.sudharsana.babbleflow.ui.components.StatusSegment
import dev.sudharsana.babbleflow.ui.theme.BabbleScribe
import dev.sudharsana.babbleflow.ui.theme.Spacing
import androidx.compose.runtime.collectAsState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.isActive

/** The whisper-base multilingual model is the suggested first download. */
private const val FITS_FILTER = "Fits my languages"
/** The chip that shows only the models listing one language, present when the screen was opened for a language. */
private const val LANGUAGE_FILTER = "language"

/**
 * The languages of the toggle's pair that [model] is the speech model for right now: [ModelForLanguage.pick] over what is [installed] gives it. Empty
 * while the feature is off or the pair is not active, and for the speaker pack.
 */
internal fun pairLanguagesServedBy(c: Context, model: Model, installed: List<Model>): List<String> {
    val pair = LanguagePair.current(c) ?: return emptyList()
    val active = ModelForLanguage.active(c)
    return listOf(pair.first, pair.second).filter { ModelForLanguage.pick(it, installed, active)?.archive == model.archive }
}

/**
 * The pair languages that would have no speech model left on this phone if [model] were deleted: [pairLanguagesServedBy] it, and the pick over the
 * other installed models gives nothing. A language another installed model can still read is not named.
 */
internal fun pairLanguagesLostWith(c: Context, model: Model, installed: List<Model>): List<String> {
    val others = installed.filter { it.archive != model.archive }
    val active = ModelForLanguage.active(c)
    return pairLanguagesServedBy(c, model, installed).filter { ModelForLanguage.pick(it, others, active) == null }
}

/** Whether the language filter lists [model]: its language list contains [language]. */
internal fun languageFilterShows(model: Model, language: String): Boolean = language in model.languages

internal const val RECOMMENDED_ARCHIVE = "sherpa-onnx-whisper-base"

/**
 * The one fact that decides which model to pick, relative to the languages the user chose:
 * "English only", "Missing X, Y", "Covers your languages", or "N languages" with Auto detect.
 */
internal fun modelLanguageSummary(c: Context, model: Model, chosen: Set<String> = emptySet()): String {
    val missing = missingLanguages(model, chosen)
    return when {
        missing.isNotEmpty() -> c.getString(R.string.l10n_fin_c_lang_missing, missing.joinToString(", ") { TranscriptionLanguages.displayName(it) })
        chosen.isNotEmpty() -> c.getString(R.string.l10n_fin_c_lang_covers)
        model.languages.size == 1 -> c.getString(R.string.l10n_fin_c_lang_only, TranscriptionLanguages.displayName(model.languages.single()))
        else -> c.resources.getQuantityString(R.plurals.l10n_fin_c_lang_count, model.languages.size, model.languages.size)
    }
}

/** The installed speech model to switch to when the active one is deleted: one that covers every chosen language first, else any other. Null when none is left. */
internal fun fallbackSpeechModel(installed: List<Model>, deleted: Model, chosen: Set<String>): Model? {
    val others = installed.filter { it.archive != deleted.archive }
    return others.firstOrNull { missingLanguages(it, chosen).isEmpty() } ?: others.firstOrNull()
}

@Composable internal fun ModelsScreen(c: Context, prefs: SharedPreferences, revision: Int, navigate: (String) -> Unit) = ModelsScreenFor(c, prefs, revision, null, navigate)

/** The Models screen. [initialLanguage] shows only the models that list that code (the language toggle's "not downloaded" marker opens this); null shows all. */
@OptIn(ExperimentalLayoutApi::class)
@Composable internal fun ModelsScreenFor(c: Context, prefs: SharedPreferences, revision: Int, initialLanguage: String?, navigate: (String) -> Unit) {
    var pulse by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) {
        while (isActive) {
            delay(400)
            pulse++
        }
    }
    var filter by remember(initialLanguage) { mutableStateOf(if (initialLanguage != null) LANGUAGE_FILTER else "All") }
    val chosen = TranscriptionLanguages.saved(prefs)
    var deleting by remember { mutableStateOf<Model?>(null) }
    var languageWarning by remember { mutableStateOf<Model?>(null) }
    var message by remember { mutableStateOf("") }
    var messageKind by remember { mutableStateOf(StatusKind.Success) }
    val installed = remember(pulse, revision) { MODEL_CATALOG.filter { ModelDownloader.isInstalled(c, it) } }
    // How many models are on the phone and how much room they use, for all three kinds. Read off the main thread when something changes.
    val packReadyNow = remember(pulse, revision) { SpeakerPack.isInstalled(c) }
    val polishDownloads by LocalPolishDownloads.states.collectAsStateWithLifecycle()
    val polishSettled = polishDownloads.mapValues { it.value !is DownloadState.Downloading }
    var storage by remember { mutableStateOf<ModelStorage?>(null) }
    var polishTick by remember { mutableIntStateOf(0) }
    LaunchedEffect(installed.map { it.archive }, packReadyNow, polishSettled, polishTick, revision) { storage = withContext(Dispatchers.IO) { ModelStorage.read(c) } }

    fun notify(text: String, kind: StatusKind = StatusKind.Success) {
        message = text
        messageKind = kind
    }

    fun activate(model: Model) {
        if (DictationOverlayService.instance?.isDictationBusy == true) {
            notify(c.getString(R.string.l10n_dr_md_finish_dictation), StatusKind.Problem)
            return
        }
        prefs.edit().putString("model_name", model.archive).apply()
        SpeechFlows.usePhone(c)
        notify(c.getString(R.string.l10n_dr_md_using, model.name))
    }

    // A model picked on the first-run chooser but not downloaded yet is the one to start with.
    val pending = MODEL_CATALOG.firstOrNull { it.archive == prefs.getString("model_name", "") && it !in installed }
    val startHere = pending?.archive ?: RECOMMENDED_ARCHIVE
    val catalog = MODEL_CATALOG.sortedBy { if (it.archive == startHere) 0 else 1 }
        .filter { filter == "All" || (filter == "Downloaded" && it in installed) || (filter == FITS_FILTER && fitsLanguages(it, chosen)) || (filter == LANGUAGE_FILTER && initialLanguage != null && languageFilterShows(it, initialLanguage)) }

    // Speech models and the speaker pack ask first on mobile data, like the polishing model does.
    val downloadGate = rememberSpeechDownloadGate(c) { ModelDownloader.download(c.applicationContext, it); pulse++ }
    SettingsColumn {
        Column(verticalArrangement = Arrangement.spacedBy(Spacing.s8)) {
            Text(
                stringResource(R.string.l10n_set_models_intro),
                style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            val summary = storage
            StatusLine(
                listOf(StatusSegment(stringResource(R.string.l10n_set_models_downloaded, summary?.count ?: installed.size + (if (packReadyNow) 1 else 0)))) +
                    (summary?.let { listOf(StatusSegment(stringResource(R.string.l10n_set_models_used, sizeText(c, it.usedBytes)))) } ?: emptyList()) +
                    StatusSegment(stringResource(R.string.l10n_set_models_free, sizeText(c, c.filesDir.usableSpace))),
            )
        }
        Column(verticalArrangement = Arrangement.spacedBy(Spacing.s8)) {
            Text(stringResource(R.string.l10n_set_models_speech), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
            Text(
                stringResource(R.string.l10n_set_models_speech_desc),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            (listOf("All", "Downloaded", FITS_FILTER) + listOfNotNull(LANGUAGE_FILTER.takeIf { initialLanguage != null })).forEach { value ->
                FilterChip(
                    selected = filter == value, onClick = { filter = value },
                    label = { Text(when (value) { LANGUAGE_FILTER -> TranscriptionLanguages.displayName(initialLanguage.orEmpty()); "All" -> stringResource(R.string.l10n_fin_a_filter_all); "Downloaded" -> stringResource(R.string.l10n_fin_a_filter_downloaded); FITS_FILTER -> stringResource(R.string.l10n_fin_a_filter_fits); else -> value }, style = MaterialTheme.typography.labelLarge) },
                    shape = MaterialTheme.shapes.small,
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                        selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer,
                    ),
                    border = FilterChipDefaults.filterChipBorder(
                        enabled = true, selected = filter == value,
                        borderColor = MaterialTheme.colorScheme.outline, selectedBorderColor = MaterialTheme.colorScheme.primary,
                    ),
                )
            }
        }
        // A device the on phone engine cannot run on (x86_64) cannot use any of these models: say so once, and each row stops offering Download.
        val phoneUnsupported = remember { !NativeEngine.abiSupported() }
        if (phoneUnsupported) InlineStatus(stringResource(R.string.phone_speech_unsupported), kind = StatusKind.Problem, modifier = Modifier.testTag("models-phone-unsupported"))
        Card {
            if (catalog.isEmpty()) {
                EmptyState(stringResource(R.string.l10n_set_models_none_body), title = stringResource(R.string.l10n_set_models_none_title), icon = Icons.Rounded.SearchOff)
            }
            val totalMem = remember { ModelMemory.totalBytes(c) }
            for ((index, model) in catalog.withIndex()) {
                val has = model in installed
                val active = has && prefs.getBoolean("use_local", true) && prefs.getString("model_name", "") == model.archive
                ModelRow(
                    model, chosen, has, active, divider = index < catalog.lastIndex, startHere = model.archive == startHere,
                    memoryShort = !has && !ModelMemory.fits(model, totalMem), unsupported = phoneUnsupported,
                    onPrimary = {
                        if (!has) { downloadGate(model) }
                        else if (missingLanguages(model, chosen).isNotEmpty()) languageWarning = model
                        else activate(model)
                        pulse++
                    },
                    onDelete = { deleting = model },
                )
            }
        }
        // The speaker pack is not a speech model: no "Use", no language list. It is the files that tell voices apart in a meeting (ADR-011).
        Column(verticalArrangement = Arrangement.spacedBy(Spacing.s8)) {
            Text(stringResource(R.string.l10n_set_models_speaker), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
            Text(
                stringResource(R.string.l10n_set_models_speaker_desc),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Card {
            val packReady = remember(pulse, revision) { SpeakerPack.isInstalled(c) }
            ModelRow(
                SpeakerPack.MODEL, chosen, packReady, active = false, divider = false, startHere = false, pack = true, unsupported = phoneUnsupported,
                onPrimary = { if (!packReady) downloadGate(SpeakerPack.MODEL); pulse++ },
                onDelete = { deleting = SpeakerPack.MODEL },
            )
        }
        PolishingModelsSection(c, revision, navigate, onChanged = { polishTick++ })
        InlineStatus(message, kind = messageKind)
        Card {
            LearnMoreSettings(
                stringResource(R.string.l10n_set_models_learn),
            )
        }
    }

    deleting?.let { model ->
        EditorialDialog(
            stringResource(R.string.l10n_set_models_delete_title, model.name), onDismiss = { deleting = null },
            confirmText = stringResource(R.string.l10n_set_models_delete), dismissText = stringResource(R.string.l10n_set_models_keep),
            onConfirm = {
                if (DictationOverlayService.instance?.isDictationBusy == true) {
                    notify(c.getString(R.string.l10n_set_models_finish_dictation), StatusKind.Problem)
                } else {
                    val wasActive = prefs.getString("model_name", "") == model.archive
                    if (wasActive) {
                        prefs.edit().remove("model_name").apply()
                        DictationOverlayService.instance?.reloadModel()
                    }
                    if (ModelDownloader.delete(c, model)) {
                        // The active speech model is gone: move to another one that is on the phone (one that covers the chosen languages first) so dictation is not left without one.
                        val next = if (wasActive) fallbackSpeechModel(installed, model, chosen) else null
                        if (next != null) {
                            // Only the model changes: a phone step the user switched off or left held stays as it is, so this never moves dictation onto the phone.
                            prefs.edit().putString("model_name", next.archive).apply()
                            DictationOverlayService.instance?.reloadModel()
                            notify(c.getString(R.string.l10n_dr_md_deleted_now_using, next.name))
                        } else notify(c.getString(if (wasActive) R.string.l10n_dr_md_deleted_choose else R.string.l10n_dr_md_deleted))
                    } else notify(c.getString(R.string.l10n_dr_md_delete_failed), StatusKind.Problem)
                }
                deleting = null
                pulse++
            },
        ) {
            // A model that serves a language of the toggle's pair gets one more line naming it (feature on and the pair active only).
            val served = remember(model) { pairLanguagesLostWith(c, model, installed) }
            if (served.isNotEmpty()) DialogText(stringResource(R.string.pair_models_delete_note, served.joinToString(", ") { TranscriptionLanguages.displayName(it) }), Modifier.testTag("pair-delete-note"))
            DialogText(
                stringResource(if (model.archive == SpeakerPack.ARCHIVE) R.string.l10n_dr_md_remove_pack_body else R.string.l10n_dr_md_remove_model_body),
            )
        }
    }
    languageWarning?.let { model ->
        val missing = missingLanguages(model, chosen).joinToString(", ") { TranscriptionLanguages.displayName(it) }
        EditorialDialog(
            stringResource(R.string.l10n_set_models_lang_title), onDismiss = { languageWarning = null },
            confirmText = stringResource(R.string.l10n_set_models_use_anyway),
            onConfirm = { activate(model); languageWarning = null },
        ) {
            DialogText(stringResource(R.string.l10n_set_models_lang_body, missing))
        }
    }
}

@Composable private fun ModelRow(model: Model, chosen: Set<String>, has: Boolean, active: Boolean, divider: Boolean, startHere: Boolean, onPrimary: () -> Unit, onDelete: () -> Unit, pack: Boolean = false, memoryShort: Boolean = false, unsupported: Boolean = false) {
    // Collected with the lifecycle: the row follows the engine while it is on screen and reads the current value when it returns.
    val state = ModelDownloader.states.collectAsStateWithLifecycle().value[model.archive]
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val busy = state is DownloadState.Downloading || state is DownloadState.Extracting || state is DownloadState.Paused
    val hairline = BabbleScribe.colors.hairline
    Column(
        Modifier.fillMaxWidth()
            .drawBehind { if (divider) drawLine(hairline, Offset(0f, size.height - 0.5f), Offset(size.width, size.height - 0.5f), 1.dp.toPx()) }
            .padding(vertical = Spacing.s12),
        verticalArrangement = Arrangement.spacedBy(Spacing.s8),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(model.name, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
                val tag = if (startHere && !has) stringResource(R.string.l10n_set_models_start_here) + " · " else ""
                Text(
                    tag + stringResource(R.string.l10n_set_models_size_line, model.sizeMb, if (pack) stringResource(R.string.l10n_set_models_tells_voices) else modelLanguageSummary(ctx, model, chosen)) +
                        if (memoryShort) "\n" + stringResource(R.string.model_needs_memory, ModelMemory.gigabytes(model)) else "",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 3,
                )
            }
            if (!busy) {
                TextButton(onPrimary, enabled = !active && !(pack && has) && !memoryShort && !(unsupported && !has)) {
                    if (active) {
                        Icon(Icons.Rounded.Check, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                    }
                    Text(
                        when {
                            active -> stringResource(R.string.l10n_dr_md_in_use)
                            pack && has -> stringResource(R.string.phone_model_ready)
                            has -> stringResource(R.string.l10n_dr_md_use)
                            state is DownloadState.Error -> stringResource(R.string.share_job_retry)
                            else -> stringResource(R.string.phone_model_download)
                        },
                        style = MaterialTheme.typography.labelLarge,
                    )
                }
                if (has) IconButton(onDelete) {
                    Icon(Icons.Rounded.DeleteOutline, stringResource(R.string.l10n_dr_md_delete_cd, model.name), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        if (busy) {
            val percent = (state as? DownloadState.Downloading)?.progress
            val label = if (state is DownloadState.Paused) stringResource(R.string.l10n_set_models_paused) else if (state is DownloadState.Extracting) stringResource(R.string.l10n_set_models_verifying) else stringResource(R.string.l10n_set_models_downloading, ((percent ?: 0f) * 100).toInt(), (((percent ?: 0f) * model.sizeMb).toInt()), model.sizeMb)
            Text(label, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurface)
            if (percent != null && percent > 0) LinearProgressIndicator(progress = { percent }, modifier = Modifier.fillMaxWidth())
            else LinearProgressIndicator(Modifier.fillMaxWidth())
            SecondaryButton(stringResource(R.string.l10n_set_models_cancel_download), { ModelDownloader.cancel(model, ctx) }, Modifier.fillMaxWidth())
        } else if (!has && state is DownloadState.Error) {
            Text(DownloadMessages.text(ctx, state), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
        }
    }
}

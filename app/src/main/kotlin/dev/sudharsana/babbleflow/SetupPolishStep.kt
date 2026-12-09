package dev.sudharsana.babbleflow

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import dev.sudharsana.babbleflow.ui.components.ChoiceListDialog
import dev.sudharsana.babbleflow.ui.components.Card
import dev.sudharsana.babbleflow.ui.components.InlineStatus
import dev.sudharsana.babbleflow.ui.components.PrimaryButton
import dev.sudharsana.babbleflow.ui.components.SettingsColumn
import dev.sudharsana.babbleflow.ui.components.StatusKind
import dev.sudharsana.babbleflow.ui.theme.Spacing
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/** The three styles of the setup step. Off switches the polishing flow off; the other two are the styles stored under [PolishStyles.PREF_STYLE]. */
internal enum class SetupStyle(val label: String, val detail: String, val styleId: String?, val labelRes: Int, val detailRes: Int?) {
    OFF("Off", "", null, R.string.l10n_su_p_style_off, null),
    LIGHT("Light", "fillers, punctuation, capitals", PolishStyles.LIGHT, R.string.l10n_fin_c_style_light, R.string.l10n_su_p_style_light_d),
    POLISHED("Polished", "also fixes grammar and smooths sentences", PolishStyles.POLISHED, R.string.l10n_fin_c_style_polished, R.string.l10n_su_p_style_polished_d),
}

/** What the download of the chosen phone model looks like on the step. */
internal sealed interface SetupDownload {
    data object Offer : SetupDownload
    /** [progress] is null until the first bytes arrive. */
    data class Downloading(val progress: Float?) : SetupDownload
    data object Checking : SetupDownload
    data object Ready : SetupDownload
    data class Failed(val kind: DownloadFailure) : SetupDownload
}

/** The model row of "Polish on this phone". */
internal data class SetupPhoneRow(val model: LocalPolishModel, val recommended: Boolean, val download: SetupDownload, val storageOk: Boolean)

/** The phone block: a model row, or the reason this phone runs no model. */
internal sealed interface SetupPhoneBlock {
    data class Unavailable(val reason: String) : SetupPhoneBlock
    data class Model(val row: SetupPhoneRow) : SetupPhoneBlock
}

/**
 * The fastest catalog model this phone can run in [language] ([LocalPolishChoice.recommended]): ABI and memory rules, storage ignored (a full phone
 * still gets the recommendation, and the row says it needs space). Null off arm64 or below every memory floor.
 */
internal fun setupRecommendedModel(device: LocalPolishDevice, language: String? = java.util.Locale.getDefault().language, models: List<LocalPolishModel> = LocalPolishModels.ALL): LocalPolishModel? =
    LocalPolishChoice.recommended(device, language, models)

/** The logic of the setup step, kept apart from the screen so it runs without Compose. */
internal object SetupPolish {
    const val NO_NETWORK = "Nothing is sent anywhere."

    /** Models this phone can run, smallest download first. Storage is ignored. */
    fun fitting(device: LocalPolishDevice, models: List<LocalPolishModel> = LocalPolishModels.ALL): List<LocalPolishModel> {
        val roomy = device.copy(freeStorageBytes = Long.MAX_VALUE)
        return models.filter { LocalPolishGate.check(it, roomy) == LocalPolishGateResult.OK }.sortedBy { it.bytes }
    }

    /** Why no model runs here, or null when one does. */
    fun unavailable(device: LocalPolishDevice, models: List<LocalPolishModel> = LocalPolishModels.ALL): PhoneModelState.Unavailable? = when {
        LocalPolishGate.ABI !in device.abis -> PhoneModelState.Unavailable(PhoneUnavailable.ABI, 0)
        fitting(device, models).isEmpty() -> PhoneModelState.Unavailable(PhoneUnavailable.MEMORY, models.minOfOrNull { it.minTotalMemBytes } ?: 0)
        else -> null
    }

    /** The radio to show first: a flow that has steps and is off reads Off, else the stored style (Light unless Polished is saved). */
    fun initialStyle(flow: PolishFlow, storedStyleId: String?): SetupStyle = when {
        flow.steps.isNotEmpty() && !flow.enabled -> SetupStyle.OFF
        storedStyleId == PolishStyles.POLISHED -> SetupStyle.POLISHED
        else -> SetupStyle.LIGHT
    }

    /**
     * Applies the user's pick. Off switches the polishing flow off. Light and Polished write the style and turn a flow that has steps back on;
     * a flow with no step stays off until a step is added.
     */
    fun applyStyle(c: Context, choice: SetupStyle) {
        val id = choice.styleId
        if (id == null) { PolishFlows.setEnabled(c, false); return }
        PolishStyles.save(c, id)
        if (PolishFlows.load(c).steps.isNotEmpty()) PolishFlows.setEnabled(c, true)
    }

    /**
     * Continue with the chosen style. A model that is already on the phone ("Ready", often downloaded earlier on Models, which never adds a step)
     * joins the flow as the This phone step and polishing turns on. Off, or no model on the phone, changes nothing here.
     */
    fun continueWith(c: Context, style: SetupStyle, model: LocalPolishModel?, ready: Boolean) {
        if (style != SetupStyle.OFF && ready && model != null) PolishFlows.addPhone(c, model.id, enable = true)
    }

    /** True when a style is chosen but nothing would polish yet: the flow has no step. The step then says polishing stays off. */
    fun staysOff(style: SetupStyle, flowHasStep: Boolean, ready: Boolean): Boolean = style != SetupStyle.OFF && !flowHasStep && !ready

    fun download(ready: Boolean, state: DownloadState?): SetupDownload = when {
        ready -> SetupDownload.Ready
        state is DownloadState.Downloading -> if (state.progress >= 0.999f) SetupDownload.Checking else SetupDownload.Downloading(state.progress.takeIf { it > 0f })
        state is DownloadState.Error && state.kind != DownloadFailure.CANCELLED -> SetupDownload.Failed(state.kind)
        else -> SetupDownload.Offer
    }

    /** The model to show first: the one the flow's phone step names when this phone can run it, else the recommended one. */
    fun initialModel(flow: PolishFlow, fitting: List<LocalPolishModel>, recommended: LocalPolishModel?): LocalPolishModel? =
        flow.steps.firstOrNull { it.isPhone }?.model?.let { id -> fitting.firstOrNull { it.id == id } } ?: recommended

    /** Points at Settings, Writing, where the writing connection is chosen. */
    fun writingText(c: Context, choice: WritingChoice?, nameOf: (String) -> String?): String =
        if (choice == null) c.getString(R.string.setup_polish_no_writing)
        else c.getString(R.string.setup_polish_writing_uses, nameOf(choice.target) ?: c.getString(R.string.setup_polish_writing_removed))

    fun modelLabel(c: Context, model: LocalPolishModel, models: List<LocalPolishModel> = LocalPolishModels.ALL) =
        "${model.displayName} · ${LocalPolishChoice.speedLabel(model, models).label(c)} · ${sizeText(c, model.bytes)}"
}

/** Step 3 of 6, stateful: reads and writes the polishing flow, the style and the phone download, and reports Continue and Back. */
@Composable internal fun SetupPolishStep(c: Context, onContinue: () -> Unit, onBack: () -> Unit) {
    val device = remember(c) { LocalPhoneModel.deviceProvider(c) }
    val fitting = remember(device) { SetupPolish.fitting(device) }
    val recommended = remember(device) { setupRecommendedModel(device) }
    val flow0 = remember(c) { PolishFlows.load(c) }
    var style by rememberSaveable { mutableStateOf(SetupPolish.initialStyle(flow0, c.appPrefs().getString(PolishStyles.PREF_STYLE, null)).name) }
    var chosenId by rememberSaveable { mutableStateOf(SetupPolish.initialModel(flow0, fitting, recommended)?.id.orEmpty()) }
    var choosing by rememberSaveable { mutableStateOf(false) }
    var metered by rememberSaveable { mutableStateOf(false) }
    var error by rememberSaveable { mutableStateOf("") }
    val states by LocalPolishDownloads.states.collectAsState()
    val model = fitting.firstOrNull { it.id == chosenId }
    val ready by produceState(false, model?.id, states[model?.id]) {
        value = model != null && withContext(Dispatchers.IO) { LocalModelDownloader(c.filesDir, File(c.cacheDir, "litertlm")).isReady(model) }
    }
    val writing = remember(c) { SetupPolish.writingText(c, WritingChoices.load(c)) { id -> Connections.get(c, id)?.name } }
    val unavailable = remember(device) { SetupPolish.unavailable(device) }
    val flowHasStep = remember(style, ready, states[model?.id], error) { PolishFlows.load(c).steps.isNotEmpty() }

    fun start() {
        val m = model ?: return
        error = startPhoneModelDownload(c, m).orEmpty()
        if (error.isEmpty()) PolishFlows.addPhone(c, m.id, enable = style != SetupStyle.OFF.name)
    }
    val block: SetupPhoneBlock? = when {
        unavailable != null -> SetupPhoneBlock.Unavailable(phoneUnavailableReason(c, unavailable))
        model != null -> SetupPhoneBlock.Model(SetupPhoneRow(
            model, model.id == recommended?.id, SetupPolish.download(ready, states[model.id]),
            ready || LocalPolishGate.check(model, device) != LocalPolishGateResult.NOT_ENOUGH_STORAGE,
        ))
        else -> null
    }
    SetupPolishStepContent(
        style = SetupStyle.valueOf(style),
        onStyle = { style = it.name; SetupPolish.applyStyle(c, it) },
        phone = block,
        error = error,
        writing = writing,
        onDownload = { if (isMetered(c)) metered = true else start() },
        onChooseOther = { choosing = true },
        onContinue = { SetupPolish.continueWith(c, SetupStyle.valueOf(style), model, ready); onContinue() },
        onBack = onBack,
        staysOff = SetupPolish.staysOff(SetupStyle.valueOf(style), flowHasStep, ready),
    )
    if (metered && model != null) PhoneMeteredDialog(c, model.bytes, onDismiss = { metered = false }, onConfirm = { metered = false; start() })
    if (choosing) ChoiceListDialog(
        c.getString(R.string.l10n_su_p_choose_model), fitting.map { it.id to (SetupPolish.modelLabel(c, it) + if (it.id == recommended?.id) c.getString(R.string.l10n_su_p_recommended_dot) else "") }, chosenId,
        { chosenId = it; error = "" }, { choosing = false },
    )
}

/** The "Polishing and writing" step. Stateless: every tap reports to the caller. A null [phone] hides the phone block. */
@Composable internal fun SetupPolishStepContent(
    style: SetupStyle,
    onStyle: (SetupStyle) -> Unit,
    phone: SetupPhoneBlock?,
    error: String,
    writing: String,
    onDownload: () -> Unit,
    onChooseOther: () -> Unit,
    onContinue: () -> Unit,
    onBack: () -> Unit,
    staysOff: Boolean = false,
) {
    SettingsColumn {
        StepHeader(
            SetupStage.POLISH, stringResource(R.string.l10n_su_p_head),
            stringResource(R.string.l10n_su_p_body),
        )
        Text(stringResource(R.string.l10n_su_p_style), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
        Card {
            for (option in SetupStyle.entries) {
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 56.dp).testTag("setup-style-${option.name.lowercase()}")
                        .selectable(selected = option == style, onClick = { onStyle(option) }, role = Role.RadioButton),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(selected = option == style, onClick = null)
                    Column(Modifier.weight(1f)) {
                        Text(stringResource(option.labelRes) + if (option == SetupStyle.LIGHT) stringResource(R.string.l10n_su_p_recommended_paren) else "", style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
                        option.detailRes?.let { Text(stringResource(it), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                    }
                }
            }
        }
        if (style == SetupStyle.POLISHED && phone is SetupPhoneBlock.Model && PolishStyles.POLISHED !in phone.row.model.styles) {
            Text(stringResource(R.string.l10n_su_p_phone_light, phone.row.model.displayName), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Text(stringResource(R.string.l10n_su_p_polish_phone), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
        when (phone) {
            is SetupPhoneBlock.Unavailable -> InlineStatus(phone.reason, Modifier.testTag("setup-phone-unavailable"), kind = StatusKind.Problem)
            is SetupPhoneBlock.Model -> PhoneRow(phone.row, error, onDownload, onChooseOther)
            null -> {}
        }
        Text(stringResource(R.string.l10n_su_p_writing_tools), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
        Text(writing, Modifier.testTag("setup-writing"), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (staysOff) InlineStatus(stringResource(R.string.setup_polish_stays_off), Modifier.testTag("setup-polish-stays-off"), kind = StatusKind.Problem)
        PrimaryButton(stringResource(R.string.l10n_su_g_continue), onContinue, Modifier.fillMaxWidth().testTag("setup-polish-continue"))
        BackAction(onBack)
    }
}

@Composable private fun PhoneRow(row: SetupPhoneRow, error: String, onDownload: () -> Unit, onChooseOther: () -> Unit) {
    val c = androidx.compose.ui.platform.LocalContext.current
    val d = row.download
    Card {
        Column(Modifier.padding(vertical = Spacing.s12), verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(Spacing.s8)) {
            Text(
                row.model.displayName + " · " + LocalPolishChoice.speedLabel(row.model).label(c) + " · " + sizeText(c, row.model.bytes) + if (row.recommended) stringResource(R.string.l10n_su_p_recommended_dot) else "",
                Modifier.testTag("setup-phone-model"), style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface,
            )
            when (d) {
                is SetupDownload.Offer, is SetupDownload.Failed -> {
                    if (d is SetupDownload.Failed) InlineStatus(
                        stringResource(if (d.kind == DownloadFailure.STORAGE) R.string.phone_model_notice_storage else R.string.phone_model_failed_network), kind = StatusKind.Problem,
                    )
                    if (!row.storageOk) InlineStatus(stringResource(R.string.phone_dialog_storage, sizeText(c, row.model.bytes + LocalPolishGate.SPARE_STORAGE_BYTES)), kind = StatusKind.Problem)
                    PrimaryButton(stringResource(R.string.phone_model_download), onDownload, Modifier.fillMaxWidth().testTag("setup-phone-download"), enabled = row.storageOk)
                }
                is SetupDownload.Downloading -> {
                    Text(
                        if (d.progress == null) stringResource(R.string.phone_model_notice_starting) else stringResource(R.string.phone_model_downloading, (d.progress * 100).toInt().coerceIn(0, 99)),
                        Modifier.testTag("setup-phone-status"), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurface,
                    )
                    if (d.progress == null) LinearProgressIndicator(Modifier.fillMaxWidth()) else LinearProgressIndicator(progress = { d.progress }, modifier = Modifier.fillMaxWidth())
                    Text(stringResource(R.string.l10n_su_p_keep_going), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                SetupDownload.Checking -> {
                    Text(stringResource(R.string.phone_model_checking), Modifier.testTag("setup-phone-status"), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurface)
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
                SetupDownload.Ready -> InlineStatus(stringResource(R.string.phone_model_ready), Modifier.testTag("setup-phone-status"), kind = StatusKind.Success)
            }
            InlineStatus(error, kind = StatusKind.Problem)
        }
    }
    TextButton(onClick = onChooseOther, Modifier.heightIn(min = 48.dp).testTag("setup-phone-other")) {
        Text(stringResource(R.string.l10n_su_p_other_model), style = MaterialTheme.typography.labelLarge)
    }
    Text(stringResource(R.string.l10n_su_p_nothing_sent), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

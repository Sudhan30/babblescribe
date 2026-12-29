package dev.sudharsana.babbleflow

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import dev.sudharsana.babbleflow.ui.components.ChoiceListDialog
import dev.sudharsana.babbleflow.ui.components.DialogText
import dev.sudharsana.babbleflow.ui.components.EditorialDialog
import dev.sudharsana.babbleflow.ui.components.GroupStyle
import dev.sudharsana.babbleflow.ui.components.InlineStatus
import dev.sudharsana.babbleflow.ui.components.LearnMoreSettings
import dev.sudharsana.babbleflow.ui.components.NavRow
import dev.sudharsana.babbleflow.ui.components.SecondaryButton
import dev.sudharsana.babbleflow.ui.components.Section
import dev.sudharsana.babbleflow.ui.components.StatusKind
import dev.sudharsana.babbleflow.ui.components.SwitchRow
import dev.sudharsana.babbleflow.ui.theme.Spacing
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The "Polish my dictation" switch, its one action with the hint, and the progress line of a running download, declared together here
 * so Settings, Polishing and the first run polishing stage share them. The switch is declared once in the whole app (see PolishSwitchOnePlaceTest).
 */
@Composable internal fun PolishingSwitchControl(
    c: Context,
    flow: PolishFlow,
    selectedStyle: String,
    phoneOnly: Boolean,
    phoneInfo: PhoneModelInfo?,
    /** Whether the first read of the phone has ended, also when it failed: [phoneInfo] is null both then and before. */
    phoneRead: Boolean,
    downloads: Map<String, DownloadState>,
    revision: Int,
    version: Int,
    onChanged: () -> Unit,
    onOpenFlow: () -> Unit,
    firstRun: Boolean = false,
    body: @Composable (switchBlock: @Composable () -> Unit, hintAndAction: @Composable () -> Unit, progressLine: @Composable () -> Unit) -> Unit = { switchBlock, hintAndAction, progressLine ->
        switchBlock()
        progressLine()
        hintAndAction()
    },
) {
    var declined by remember { mutableStateOf(false) }
    var errorNotice by remember { mutableStateOf("") }
    var joining by remember { mutableStateOf<Pair<Connection, String>?>(null) }
    var addPhoneOpen by remember { mutableStateOf(false) }
    // A tap that turns polishing on while the phone is still being read, to be decided when the read ends. Not saved: a page that is recreated or
    // left drops it, and so does a pause, since a page on its way out stays composed while the next one comes in.
    var wanted by remember { mutableStateOf(false) }
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) { wanted = false }

    var writeFailed by remember { mutableStateOf(false) }
    // Every write on this page goes through here: a flow that no longer validates (a connection that is gone) must show a notice, never crash or report success.
    fun write(block: () -> Unit): Boolean = runCatching(block).fold(
        { writeFailed = false; true },
        // Always the one translated line: PolishFlow.problem is English text that userText cannot translate.
        { errorNotice = c.getString(R.string.polishscr_err_settings); writeFailed = true; false },
    )

    val phoneStep = flow.steps.firstOrNull { it.enabled && !it.held && it.isPhone }
    val stepModel = phoneStep?.model?.takeIf { it.isNotBlank() }?.let(LocalPolishModels::find) ?: phoneInfo?.model
    val stepDownload = stepModel?.let { downloads[it.id] }
    // Two facts kept apart. What RUNS is phoneInfo: the app runs the named model if installed, else the largest installed one that fits (LocalPhoneModel.choose),
    // so a phone step can run whenever phoneInfo.ready is true. What to OFFER is phoneChoice, used only when nothing can run: the step's own model, for the
    // dialog and the download. Nothing here changes the step's model by itself.
    // Kept with the read it was made from: the choice follows a new read one step later, and a tap must not be decided on the old one.
    val produced by produceState<Pair<PhoneModelInfo?, PhoneModelInfo?>?>(
        initialValue = phoneInfo?.takeIf { phoneStep == null || stepModel == null || it.model?.id == stepModel.id }?.let { it to it },
        phoneInfo, stepModel?.id, stepDownload?.javaClass, version, revision,
    ) {
        val base = phoneInfo
        value = base to if (phoneStep == null || stepModel == null || base?.model?.id == stepModel.id) base else withContext(Dispatchers.IO) {
            runCatching {
                val downloader = LocalModelDownloader(c.filesDir, java.io.File(c.cacheDir, "litertlm"))
                val device = base?.device ?: LocalPhoneModel.deviceProvider(c)
                // The step's own model is offered only when it fits this phone; otherwise the model the phone would pick is.
                if (!LocalPhoneModel.fits(stepModel, device)) return@runCatching base
                val ready = downloader.isReady(stepModel)
                PhoneModelInfo(device, stepModel, ready, downloader.partialBytes(stepModel), ready || LocalPolishGate.check(stepModel, device) != LocalPolishGateResult.NOT_ENOUGH_STORAGE)
            }.getOrNull()
        }
    }
    val phoneChoice = produced?.second
    val choiceRead = produced.let { it != null && it.first === phoneInfo }
    // Only a step that can run now counts, by the rule CleanupRouting.cloudBlocked uses and the facts the Polishing flow screen shows (polishStepCanRun):
    // under On this phone only no step off the phone runs; with Phone and my server only on a public cloud connection does not; a missing key, a connection
    // that cannot polish, a profile that does not validate or a step never agreed to does not run either.
    // A phone step counts once its model is installed, or while its download runs or is paused (a pause resumes by itself), and until the phone is read.
    // The polish downloader emits only Downloading, Paused, Done and Error: it never extracts.
    val cloudAllowed = remember(revision, version) { SpeechFlows.load(c).cloudAllowed }
    val connections = remember(revision, version) { Connections.all(c) }
    val runnable = remember(flow, connections, cloudAllowed, phoneOnly) {
        flow.steps.filter { !it.isPhone }.filter { step ->
            val connection = connections.firstOrNull { it.id == step.target }
            val key = connection?.let { runCatching { SecureKeyStorage.profileApiKey(c, it.id) }.getOrDefault("") }.orEmpty()
            polishStepCanRun(step, connection, key, cloudAllowed, phoneOnly)
        }.map { it.id }.toSet()
    }
    val choice = phoneChoice
    // A download that runs or is paused (it resumes by itself) counts as running, whichever polishing model it is: a step naming E4B is not offered E4B on top of an
    // E2B download, which will run once it ends. The model shown for it is the one downloading.
    val activeModel = (listOfNotNull(stepModel) + LocalPolishModels.ALL).firstOrNull { downloads[it.id].let { st -> st is DownloadState.Downloading || st is DownloadState.Paused } }
    val activeDownload = activeModel?.let { downloads[it.id] }
    // A download that has just finished counts as running until the phone has been read again: the read after Done is a new object, so a Done seen
    // before it ends the allowance, and an old Done entry (a model since removed) never counts.
    val doneIds = LocalPolishModels.ALL.filter { downloads[it.id] is DownloadState.Done }.map { it.id }
    val infoWhenDone = remember(doneIds) { phoneInfo }
    val justFinished = doneIds.isNotEmpty() && phoneInfo === infoWhenDone
    val phoneDownloading = activeDownload != null || justFinished
    val stepRuns = { step: FlowStep ->
        if (step.isPhone) step.enabled && !step.held && (phoneInfo == null || phoneInfo.ready || phoneDownloading)
        else step.id in runnable
    }
    val hasStep = when (selectedStyle) {
        PolishStyles.FILLERS -> true
        PolishStyles.CUSTOM -> flow.steps.any { !it.isPhone && stepRuns(it) }
        else -> flow.steps.any(stepRuns)
    }
    // A phone step whose model is missing, failed or cancelled: its own model is offered first, also under On this phone only (a model download is exempt).
    val phoneStepNeedsModel = phoneStep != null && selectedStyle in setOf(PolishStyles.LIGHT, PolishStyles.POLISHED) &&
        phoneInfo?.let { !it.ready } == true && choice?.model != null && !phoneDownloading
    val nowhereToRun = !hasStep

    val caseA = selectedStyle in setOf(PolishStyles.LIGHT, PolishStyles.POLISHED) &&
        phoneInfo != null && phoneInfo.ready && phoneInfo.model != null
    val speechFirst = remember(revision, version, phoneOnly) { SpeechFlows.choice(c).first }
    val speechConnection = remember(revision, version, speechFirst) {
        speechFirst?.takeIf { !it.isPhone }?.let { step -> connections.firstOrNull { it.id == step.target } }
    }
    val caseBConnection = if (!phoneOnly && speechConnection != null && speechConnection.supports(Task.POLISH) && (cloudAllowed || speechConnection.isPrivate())) speechConnection else null
    val caseBModel = caseBConnection?.let { if (it.kind == ConnectionKind.PAIRED) PAIRED_DEFAULT_MODEL else defaultModel(it, Task.POLISH) }?.takeIf { it.isNotBlank() }
    val caseB = if (caseBConnection != null && caseBModel != null) caseBConnection to caseBModel else null
    val caseC = !phoneOnly && selectedStyle in setOf(PolishStyles.LIGHT, PolishStyles.POLISHED) &&
        choice != null && choice.model != null &&
        phoneModelState(choice.device, choice.model, choice.ready, choice.partialBytes, null) !is PhoneModelState.Unavailable

    /** What a tap that turns polishing on does: turn it on, ask first, or say there is nowhere to run it yet. */
    fun turnOn() {
        if (!nowhereToRun) {
            errorNotice = setPolishing(c, true)
            writeFailed = errorNotice.isNotBlank()
            declined = false
            onChanged()
        } else if (caseA) {
            if (write { PolishFlows.addPhone(c, phoneInfo!!.model!!.id, enable = true) }) declined = false
            onChanged()
        } else if (phoneStepNeedsModel) {
            addPhoneOpen = true
        } else if (phoneOnly) {
            declined = true
        } else if (caseB != null) {
            joining = caseB
        } else if (caseC) {
            addPhoneOpen = true
        } else {
            declined = true
            if (!firstRun) onOpenFlow()
        }
    }
    // Fillers and Custom never run on the phone's model. A step off the phone that can run now settles it whatever the phone holds, and so does a phone
    // step while a model downloads.
    val canDecide = selectedStyle !in setOf(PolishStyles.LIGHT, PolishStyles.POLISHED) ||
        flow.steps.any { (!it.isPhone || activeDownload != null) && stepRuns(it) } || (phoneRead && choiceRead)
    LaunchedEffect(wanted, canDecide) {
        if (!wanted || !canDecide) return@LaunchedEffect
        wanted = false
        if (!flow.enabled && joining == null && !addPhoneOpen) turnOn()
    }

    val switchBlock: @Composable () -> Unit = {
        Section(label = "", style = GroupStyle.Quiet) {
            SwitchRow(
                c.getString(R.string.settings_polishing_switch_title),
                stringResource(if (flow.enabled) R.string.polishing_switch_summary else R.string.polishing_switch_summary_off),
                flow.enabled,
                { on ->
                    errorNotice = ""
                    if (!on) {
                        wanted = false
                        errorNotice = setPolishing(c, false)
                        writeFailed = errorNotice.isNotBlank()
                        declined = false
                        onChanged()
                    } else if (canDecide) {
                        wanted = false
                        turnOn()
                    } else {
                        // The switch still shows off while the tap waits, so another tap means on as well and changes nothing.
                        wanted = true
                    }
                },
            )
            if (errorNotice.isNotBlank()) InlineStatus(errorNotice, Modifier.padding(bottom = Spacing.s12), StatusKind.Problem)
        }
    }

    val progressLine: @Composable () -> Unit = {
        if (phoneStep != null && stepModel != null) {
            if (activeModel != null && activeDownload != null) {
                val state = when {
                    activeDownload is DownloadState.Paused -> PhoneModelState.Paused
                    (activeDownload as DownloadState.Downloading).progress >= 0.999f -> PhoneModelState.Checking
                    else -> PhoneModelState.Downloading(activeDownload.progress)
                }
                val label = "${activeModel.displayName} · ${phoneStatusLabel(c, state).first}"
                InlineStatus(label, kind = StatusKind.Neutral, modifier = Modifier.testTag("polish-phone-progress"))
                if (firstRun) {
                    androidx.compose.material3.Text(
                        stringResource(R.string.l10n_su_p_keep_going),
                        style = androidx.compose.material3.MaterialTheme.typography.bodySmall,
                        color = androidx.compose.material3.MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else if (phoneInfo != null && !phoneInfo.ready && phoneInfo.model != null && !justFinished) {
                // The model the button offers, which is the step's own only when it fits this phone.
                val label = "${(choice?.model ?: stepModel).displayName} · ${stringResource(R.string.phone_status_needs_model)}"
                InlineStatus(label, kind = StatusKind.Neutral, modifier = Modifier.testTag("polish-phone-progress"))
            }
        }
    }

    val hintAndAction: @Composable () -> Unit = {
        if (firstRun) {
            if (nowhereToRun && declined) {
                InlineStatus(stringResource(R.string.setup_polish_later), kind = StatusKind.Neutral, modifier = Modifier.testTag("setup-polish-later"))
            }
        } else if (writeFailed && !firstRun) {
            // The flow could not be saved: say so (the notice is under the switch) and offer the one place that can mend it.
            SecondaryButton(stringResource(R.string.polish_style_open_flow), onOpenFlow, Modifier.testTag("polish-action"))
        } else if (nowhereToRun && (flow.enabled || declined)) {
            if (phoneOnly && !caseA && !phoneStepNeedsModel) {
                InlineStatus(stringResource(R.string.settings_polishing_paused), kind = StatusKind.Neutral, modifier = Modifier.testTag("polish-paused"))
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(Spacing.s8)) {
                    InlineStatus(PolishStyleCopy.needsConnection(c, selectedStyle), kind = StatusKind.Neutral, modifier = Modifier.testTag("polish-hint"))
                    when {
                        phoneStepNeedsModel -> SecondaryButton(
                            stringResource(R.string.phone_dialog_title),
                            { addPhoneOpen = true },
                            Modifier.testTag("polish-action"),
                        )
                        caseA -> SecondaryButton(
                            stringResource(R.string.phone_dialog_title),
                            { if (write { PolishFlows.addPhone(c, phoneInfo!!.model!!.id, enable = true) }) declined = false; onChanged() },
                            Modifier.testTag("polish-action"),
                        )
                        caseB != null -> SecondaryButton(
                            stringResource(R.string.polish_with, caseB.first.name),
                            { wanted = false; joining = caseB },
                            Modifier.testTag("polish-action"),
                        )
                        caseC -> SecondaryButton(
                            stringResource(R.string.phone_dialog_title),
                            { addPhoneOpen = true },
                            Modifier.testTag("polish-action"),
                        )
                        else -> SecondaryButton(
                            stringResource(R.string.polish_style_open_flow),
                            onOpenFlow,
                            Modifier.testTag("polish-action"),
                        )
                    }
                }
            }
        }
    }

    body(switchBlock, hintAndAction, progressLine)

    joining?.let { (connection, model) ->
        var confirmed = false
        AddToPolishFlowDialog(
            c, connection, model, savedNow = false, simple = true,
            // The flow could not take the step (a connection in it is gone): the one translated line and the way to mend it, never an English error.
            onFailed = { errorNotice = c.getString(R.string.polishscr_err_settings); writeFailed = true },
            onConfirm = {
                confirmed = true
                if (write { PolishFlows.setEnabled(c, true) }) declined = false
                onChanged()
            },
            onDone = {
                if (!confirmed) declined = true
                joining = null
            },
        )
    }

    if (addPhoneOpen && choice != null && choice.model != null) {
        AddPhoneStepDialog(
            c, choice,
            onAdd = { download ->
                if (write { PolishFlows.addPhone(c, choice.model.id, enable = true) }) {
                    if (download) errorNotice = startPhoneModelDownload(c, choice.model).orEmpty()
                    declined = false
                }
                addPhoneOpen = false
                onChanged()
            },
            onClose = {
                declined = true
                addPhoneOpen = false
            },
        )
    }
}

/**
 * Settings, Polishing: one page with the "Polish my dictation" switch, the four styles, one action when the chosen style has nowhere to run,
 * Try it on a sample, and Learn more.
 */
@Composable internal fun PolishingSettingsScreen(
    c: Context, prefs: SharedPreferences, revision: Int, privateSession: Boolean = false, navigate: (String) -> Unit,
) {
    var version by remember { mutableIntStateOf(0) }
    val flow = remember(revision, version) { PolishFlows.load(c) }
    // An unsaved choice (Custom before a prompt is saved) lives until the person saves or picks again; a resume or a preference write must not drop it.
    // Saved with the page. It holds a style id, never words, so a Private session saves it too (the text beside it is not saved there).
    var chosen by rememberSaveable { mutableStateOf<String?>(null) }
    val storedId = remember(revision, version) { PolishStyles.storedId(c) }
    val selected = chosen ?: storedId
    var saved by remember(revision, version) { mutableStateOf(PolishStyles.customPromptText(c)) }
    var text by textState(privateSession, saved)
    var notice by remember { mutableStateOf("") }
    var presetPicker by remember { mutableStateOf(false) }
    var pendingPreset by remember { mutableStateOf<String?>(null) }
    var capability by remember { mutableStateOf<CleanupCapability?>(null) }
    var phoneInfo by remember { mutableStateOf<PhoneModelInfo?>(null) }
    var phoneModel by remember { mutableStateOf<LocalPolishModel?>(null) }
    var phoneRead by remember { mutableStateOf(false) }
    val phoneOnly by PhoneOnly.state.collectAsState()
    val downloads by LocalPolishDownloads.states.collectAsState()

    // A download that ends changes what is installed: read the phone again then, so the page never keeps the state from before it.
    val finished = downloads.filterValues { it is DownloadState.Done }.keys
    LaunchedEffect(revision, version, finished) {
        val info = withContext(Dispatchers.IO) { runCatching { PhoneModelInfo.read(c) }.getOrNull() }
        phoneInfo = info
        phoneRead = true
        phoneModel = withContext(Dispatchers.IO) {
            runCatching {
                val step = flow.steps.firstOrNull { it.enabled && !it.held }
                // The app runs the largest installed model that fits, whichever the step names; with nothing installed the step's own model is what would run.
                if (step?.isPhone == true) info?.takeIf { it.ready }?.model ?: step.model.takeIf { it.isNotBlank() }?.let(LocalPolishModels::find) ?: info?.model else null
            }.getOrNull()
        }
    }
    LaunchedEffect(revision, version) {
        capability = withContext(Dispatchers.IO) {
            runCatching {
                if (flow.steps.firstOrNull { it.enabled && !it.held }?.target != PAIRED_SERVER_ID) null
                else CleanupRouting.captureUngated(c, PolishStyle(PolishStyles.LIGHT))?.takeIf { it.paired != null }?.let { AndroidDictationCleaner(c).knownCapability(it) }
            }.getOrNull()
        }
    }

    val resolved = remember(revision, version) { PolishStyles.read(c) }
    val problem = PolishStyleCopy.problem(c, text)
    val canSave = problem == null && (CustomPrompt.normalize(text) != saved || storedId != PolishStyles.CUSTOM)

    val scope = rememberCoroutineScope()
    var sampleText by textState(privateSession, PolishSample.EXAMPLE)
    var running by remember { mutableStateOf(false) }
    var last by remember { mutableStateOf<Pair<String, SampleResult>?>(null) }
    val testStyle = if (selected == PolishStyles.CUSTOM) PolishStyle(PolishStyles.CUSTOM, CustomPrompt.normalize(text)) else PolishStyle(selected)
    val plan by produceState<SamplePlan?>(null, selected, version, revision, privateSession) {
        value = null
        value = withContext(Dispatchers.IO) { PolishSample.plan(c, PolishStyle(selected), privateSession) }
    }
    val busy = remember { java.util.concurrent.atomic.AtomicBoolean(false) }
    val rawRefusal = (plan as? SamplePlan.Refused)?.reason
    val sampleRefusal = when {
        selected == PolishStyles.CUSTOM && problem != null -> if (problem == PolishStyleCopy.emptyPrompt(c)) c.getString(R.string.lo_style_write_to_try) else problem
        rawRefusal == PolishStyleCopy.polishingOff(c) -> c.getString(R.string.settings_polishing_off)
        // The hint above the styles already says it, but only for the style that really runs.
        rawRefusal == PolishStyleCopy.needsConnection(c, selected) && selected == resolved.id -> ""
        rawRefusal != null -> rawRefusal
        else -> null
    }
    val sampleKey = "$selected\u0000${testStyle.customPrompt}\u0000$sampleText"
    val openFlow = { navigate(Routes.POLISH_FLOW) }

    fun applyPreset(id: String) {
        text = PolishPrompts.presetText(id)
        notice = PolishStyleCopy.presetNote(c)
    }

    PolishingSwitchControl(
        c, flow, resolved.id, phoneOnly, phoneInfo, phoneRead, downloads, revision, version,
        onChanged = { version++ }, onOpenFlow = openFlow,
    ) { switchBlock, hintAndAction, progressLine ->
        PolishStyleContent(
            selected, PolishStyleCopy.statuses(c, flow, selected, storedId, resolved, capability, phoneModel), text, notice, problem, canSave, saved,
            onSelect = { id ->
                chosen = id
                if (id != PolishStyles.CUSTOM || (saved.isNotEmpty() && CustomPrompt.problem(saved) == null)) {
                    PolishStyles.save(c, id); chosen = null; version++
                }
            },
            onText = { value ->
                val stripped = CustomPrompt.strip(value)
                text = stripped.text
                notice = if (stripped.removed > 0) PolishStyleCopy.hiddenNotice(c, stripped.removed) else ""
            },
            onPreset = { presetPicker = true },
            onSave = {
                runCatching { PolishStyles.saveCustom(c, text) }.onSuccess { saved = it; text = it; chosen = null; notice = c.getString(R.string.lo_style_saved_custom); version++ }
                    .onFailure { notice = PolishStyleCopy.problem(c, text) ?: it.message.orEmpty() }
            },
            onClear = { PolishStyles.clearCustomPrompt(c); saved = ""; text = ""; notice = ""; version++ },
            sample = SampleUi(
                sampleText, (plan as? SamplePlan.Ready)?.line.orEmpty(), sampleRefusal, running, last?.takeIf { it.first == sampleKey }?.second,
                onText = { sampleText = PolishSample.clip(it) }, onExample = { sampleText = PolishSample.EXAMPLE },
                onRun = {
                    if (!busy.compareAndSet(false, true)) return@SampleUi
                    val key = sampleKey
                    running = true
                    scope.launch {
                        val result = withContext(Dispatchers.IO) { PolishSample.run(c, testStyle, sampleText, privateSession) }
                        last = key to result; running = false; busy.set(false)
                    }
                },
            ),
            header = {
                switchBlock()
                if (flow.steps.any { it.enabled && it.held }) {
                    Section(label = "", style = GroupStyle.Quiet) {
                        NavRow(
                            stringResource(R.string.settings_polishing_held), supporting = null, onClick = openFlow,
                            modifier = Modifier.testTag("polish-held"), divider = false,
                        )
                    }
                }
            },
            afterStatuses = {
                progressLine()
                hintAndAction()
            },
            footer = {
                LearnMoreSettings(c.getString(R.string.settings_polishing_learn_more))
            },
        )
    }

    if (presetPicker) {
        ChoiceListDialog(
            stringResource(R.string.l10n_set_style_start_preset), listOf(PolishStyles.FILLERS, PolishStyles.LIGHT, PolishStyles.POLISHED).map { it to PolishStyles.displayName(androidx.compose.ui.platform.LocalContext.current, it) }, "",
            { id -> if (text.isBlank()) applyPreset(id) else pendingPreset = id },
            { presetPicker = false }, plain = true,
        )
    }
    pendingPreset?.let { id ->
        EditorialDialog(stringResource(R.string.l10n_set_style_replace_title), onDismiss = { pendingPreset = null }, confirmText = stringResource(R.string.l10n_set_replace), onConfirm = { applyPreset(id); pendingPreset = null },
            modifier = Modifier.testTag("preset-confirm"), protectTaps = true) {
            DialogText(stringResource(R.string.l10n_set_style_replace_body, PolishStyles.displayName(androidx.compose.ui.platform.LocalContext.current, id)))
        }
    }
}

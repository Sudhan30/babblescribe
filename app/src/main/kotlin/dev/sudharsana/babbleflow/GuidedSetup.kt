package dev.sudharsana.babbleflow

import android.Manifest
import android.content.Context
import android.content.SharedPreferences
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.core.app.ActivityCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.sudharsana.babbleflow.ui.components.Card
import dev.sudharsana.babbleflow.ui.components.InlineStatus
import dev.sudharsana.babbleflow.ui.components.PrimaryButton
import dev.sudharsana.babbleflow.ui.components.SecondaryButton
import dev.sudharsana.babbleflow.ui.components.SettingsColumn
import dev.sudharsana.babbleflow.ui.components.StatusKind
import dev.sudharsana.babbleflow.ui.theme.Spacing
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import androidx.compose.runtime.produceState
import kotlinx.coroutines.isActive
import java.util.Locale

/** The six steps of the on-phone first run. The first is the chooser itself; the other five live here. */
internal enum class SetupStage(val titleRes: Int) {
    CHOICE(R.string.l10n_su_g_stage_choice), MODEL(R.string.l10n_su_model_title),
    POLISH(R.string.l10n_su_p_head), MIC(R.string.l10n_su_mic_title),
    PRACTICE(R.string.l10n_su_g_stage_practice), FLOATING(R.string.setup_stage_other_apps);

    val number get() = ordinal + 1

    /** The step shown to the user: on the cloud key and GPU server path the model and practice steps are not on the way, so the rest count 1 to 4. */
    fun position(viaProvider: Boolean): Int = if (viaProvider) PROVIDER_PATH.indexOf(this) + 1 else number

    companion object {
        const val COUNT = 6
        /** The stages a person on the cloud key or GPU server path actually sees, in order. */
        val PROVIDER_PATH = listOf(CHOICE, POLISH, MIC, FLOATING)
        fun total(viaProvider: Boolean): Int = if (viaProvider) PROVIDER_PATH.size else COUNT
    }
}

/** True while setup runs on the cloud key or GPU server path, so every step header counts only the steps that path shows. */
internal val LocalSetupViaProvider = androidx.compose.runtime.compositionLocalOf { false }

/** Where the microphone request stands. Each state offers exactly one way forward, so the request can never loop. */
internal enum class MicStep { ASK, RETRY, SETTINGS, GRANTED }

/** What the model step shows. Derived from the downloader, never stored. */
internal sealed interface ModelPhase {
    data object Offer : ModelPhase
    data object Cancelled : ModelPhase
    data class LowStorage(val needBytes: Long, val freeBytes: Long) : ModelPhase
    /** [progress] is null until the first bytes arrive. */
    data class Downloading(val progress: Float?) : ModelPhase
    data object Installing : ModelPhase
    /** Started and then stopped by the system, or left pending by a process that died. Retry continues it. */
    data object Paused : ModelPhase
    data class Failed(val kind: DownloadFailure, val message: String) : ModelPhase
    data object Ready : ModelPhase
    /** This device cannot run phone models (x86_64): nothing is offered to download. */
    data object Unsupported : ModelPhase
}

internal object GuidedSetup {
    fun micStep(granted: Boolean, asked: Boolean, canExplain: Boolean): MicStep = when {
        granted -> MicStep.GRANTED
        !asked -> MicStep.ASK
        canExplain -> MicStep.RETRY
        else -> MicStep.SETTINGS
    }

    /**
     * Makes the downloaded [model] the phone route and records that setup chose the phone. `model_name` goes first: from then on
     * the route works and [FirstRun.needed] is false, so a crash before the last write still leaves a complete phone route.
     * The chosen flag is only the record of the choice. Idempotent.
     */
    fun activate(c: Context, prefs: SharedPreferences, model: Model) {
        if (prefs.getString("model_name", null) == model.archive && prefs.getString(FirstRun.KEY, null) == FirstRunChoice.PHONE.key) {
            prefs.edit().remove(FirstRun.PENDING_KEY).apply()
            return
        }
        prefs.edit().putString("model_name", model.archive).putBoolean("use_local", true).commit()
        SpeechFlows.usePhone(c)
        prefs.edit().putString(FirstRun.KEY, FirstRunChoice.PHONE.key).remove(FirstRun.PENDING_KEY).commit()
    }

    /** True when every active speech step runs on this phone, which is what the practice take requires. */
    fun phoneOnly(c: Context): Boolean {
        val steps = SpeechFlows.load(c).steps.filter { it.active }
        return steps.isNotEmpty() && steps.all { it.isPhone }
    }

    fun formatSize(bytes: Long): String {
        val mb = bytes / (1024 * 1024)
        return if (mb >= 1024) String.format(Locale.US, "%.1f GB", mb / 1024.0) else "$mb MB"
    }
}

/**
 * Drives the model step. Nothing here touches the network until [download], which only the Download button calls. The
 * storage check runs before the downloader is asked to start.
 */
internal class ModelSetup(
    private val c: Context,
    private val freeBytes: () -> Long = { c.filesDir.usableSpace },
    private val starter: (Model) -> Boolean = { ModelDownloader.download(c.applicationContext, it) },
) {
    fun phase(model: Model): ModelPhase {
        if (!NativeEngine.abiSupported()) return ModelPhase.Unsupported
        val state = ModelDownloader.state(model)
        if (state is DownloadState.Paused) return ModelPhase.Paused
        if (ModelDownloader.isBusy(model)) {
            return if (state is DownloadState.Extracting) ModelPhase.Installing
            else ModelPhase.Downloading((state as? DownloadState.Downloading)?.progress?.takeIf { it > 0f })
        }
        if (ModelDownloader.isInstalled(c, model)) return ModelPhase.Ready
        // A new process knows no state yet: the pending entry says a download was started and not finished.
        if (state == null && model.archive in ModelDownloader.pending(c)) return ModelPhase.Paused
        val free = freeBytes()
        if (!ModelDownloader.hasSpace(free, model)) return ModelPhase.LowStorage(ModelDownloader.requiredBytes(model), free)
        if (state is DownloadState.Error) {
            return if (state.kind == DownloadFailure.CANCELLED) ModelPhase.Cancelled else ModelPhase.Failed(state.kind, DownloadMessages.text(c, state))
        }
        return ModelPhase.Offer
    }

    /** Starts the download after the explicit tap. Returns the phase to show next. */
    fun download(model: Model): ModelPhase {
        val before = phase(model)
        if (before is ModelPhase.Unsupported || before is ModelPhase.LowStorage || before is ModelPhase.Ready || before is ModelPhase.Downloading || before is ModelPhase.Installing) return before
        starter(model)
        return phase(model)
    }

    fun cancel(model: Model) = ModelDownloader.cancel(model, c)
    fun busy(model: Model) = ModelDownloader.isBusy(model)
}

/**
 * First run, phone path: choice, model, microphone, practice. [onOther] receives the cloud and server choices, which keep
 * their existing screens. [onFinished] ends setup. Nothing is persisted until the model is installed, or the person continues
 * past a download that has started: both activate the phone route. The download belongs to [ModelDownloader], so nothing here
 * stops it except an explicit Cancel.
 */
@Composable internal fun FirstRunFlow(
    activity: ComponentActivity,
    prefs: SharedPreferences,
    studio: StudioViewModel,
    studioState: StudioState,
    onOther: (FirstRunChoice) -> Unit,
    onFinished: () -> Unit,
    setup: ModelSetup = remember(activity) { ModelSetup(activity) },
    /**
     * True when a cloud key or a GPU server was just saved from the chooser. Setup then continues at polishing and goes on through the microphone
     * and the floating mic, like the phone path, without the steps that cannot apply: the model download and the practice take (it needs a phone
     * only flow). Back from the first of them returns to the chooser through [onRestart].
     */
    viaProvider: Boolean = false,
    onRestart: () -> Unit = {},
) {
    var stage by rememberSaveable { mutableStateOf(SetupStage.CHOICE.name) }
    var guidedPath by rememberSaveable { mutableStateOf("") }
    // Empty until the user picks another model: the model on offer follows the language pair, which can be set on the first screen.
    var archive by rememberSaveable { mutableStateOf("") }
    var micAsked by rememberSaveable { mutableStateOf(false) }
    // The id of the practice take this flow started. Only a take with this id (and the studio source) is ever shown or cancelled.
    var practiceId by rememberSaveable { mutableStateOf("") }
    var startError by rememberSaveable { mutableStateOf("") }
    var disclosure by rememberSaveable { mutableStateOf(false) }
    // True once the user agreed and was sent to Android settings, so coming back without the switch on reads as "try again".
    var sentToSettings by rememberSaveable { mutableStateOf(false) }
    val restrictedHelp = remember(activity) { FloatingMicSetup.restrictedHelpApplies(activity) }
    var floatingOn by remember { mutableStateOf(FloatingMicSetup.enabled(activity)) }
    // A start that fails at once (for example an expired one time microphone grant) writes ERROR with no session id.
    var failedStart by rememberSaveable { mutableStateOf(false) }
    val model = MODEL_CATALOG.firstOrNull { it.archive == archive } ?: FirstRun.suggestedModel(prefs = prefs)
    // The chooser's own saved state comes back when the provider screen is left; in provider mode that position means "continue".
    val current = SetupStage.valueOf(stage).let { if (viaProvider && it == SetupStage.CHOICE) SetupStage.POLISH else it }
    val isProviderPath = remember(stage, viaProvider) {
        viaProvider || (stage != SetupStage.CHOICE.name &&
            activity.appPrefs().contains(SpeechFlows.KEY) &&
            SpeechFlows.choice(activity).card.let { it == SpeechCard.CLOUD || it == SpeechCard.SERVER })
    }

    var pulse by remember { mutableIntStateOf(0) }
    val downloads by ModelDownloader.states.collectAsState()
    val phase = remember(pulse, archive, stage, downloads[model.archive]) { setup.phase(model) }
    // Mobile data asks first. The storage check still runs inside ModelSetup.download after the confirm.
    val downloadGate = rememberSpeechDownloadGate(activity) { setup.download(it); pulse++ }
    // Poll while a download runs: the job can outlive its last published state. Every other change is a state or a tap.
    val downloading = phase is ModelPhase.Downloading || phase is ModelPhase.Installing
    LaunchedEffect(downloading) {
        while (downloading && isActive) {
            delay(400)
            pulse++
        }
    }
    // Keyed on the step too: a download that finished while the chooser was showing still activates when the user comes back.
    val ready = phase is ModelPhase.Ready
    // A recommended model that is already installed is activated on entering the model step. No network is involved.
    LaunchedEffect(ready, archive, stage, isProviderPath) {
        if (ready && !isProviderPath && current != SetupStage.CHOICE) GuidedSetup.activate(activity, prefs, model)
    }

    var granted by remember { mutableStateOf(micGranted(activity)) }
    var canExplain by remember { mutableStateOf(ActivityCompat.shouldShowRequestPermissionRationale(activity, Manifest.permission.RECORD_AUDIO)) }
    fun refreshMic() {
        granted = micGranted(activity)
        canExplain = ActivityCompat.shouldShowRequestPermissionRationale(activity, Manifest.permission.RECORD_AUDIO)
    }
    val micLauncher = rememberMicLauncher(activity) { refreshMic() }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var keyboard by remember { mutableStateOf(ImeSetup.status(activity)) }
    // The keyboard picker is a dialog that does not pause the activity, so the keyboard settings are watched.
    DisposableEffect(activity) { val stop = ImeSetup.observe(activity) { keyboard = ImeSetup.status(activity) }; onDispose(stop) }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_RESUME) { refreshMic(); floatingOn = FloatingMicSetup.enabled(activity); keyboard = ImeSetup.status(activity); pulse++ } }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }

    fun ours(s: StudioState) =
        (practiceId.isNotEmpty() && s.sessionId == practiceId && s.source == "studio" && s.ephemeral) ||
            (failedStart && s.phase == StudioPhase.ERROR && s.sessionId.isEmpty())
    // The recorder is shared with the keyboard and the overlay, so only our own take is ever cancelled. Leaving the
    // composition (rotation) does not cancel it: the take belongs to the app, and Skip, Back and Done end it.
    fun discardPractice() {
        if (ours(studio.state.value)) studio.cancel()
        practiceId = ""; startError = ""; failedStart = false
    }
    // Swiping the app away mid practice must not leave the take to finish and show up on Home. Rotation is not finishing.
    DisposableEffect(activity) { onDispose { if (activity.isFinishing && ours(studio.state.value)) studio.cancel() } }
    val phoneOnly by produceState<Boolean?>(null, current) {
        value = if (current == SetupStage.PRACTICE) withContext(Dispatchers.IO) { GuidedSetup.phoneOnly(activity) } else null
    }

    fun go(next: SetupStage) { stage = next.name }
    fun backOut() {
        when (current) {
            SetupStage.CHOICE -> Unit
            SetupStage.MODEL -> go(SetupStage.CHOICE)
            SetupStage.POLISH -> if (isProviderPath) { onRestart(); go(SetupStage.CHOICE) } else go(SetupStage.MODEL)
            SetupStage.MIC -> go(SetupStage.POLISH)
            SetupStage.PRACTICE -> { discardPractice(); go(SetupStage.MIC) }
            SetupStage.FLOATING -> go(if (isProviderPath) SetupStage.MIC else SetupStage.PRACTICE)
        }
    }
    fun finish() { discardPractice(); onFinished() }
    // Practice and the microphone step both lead on to the floating mic, which is the last step.
    fun toFloating() { if (FloatingMicSetup.skipped(prefs)) finish() else { discardPractice(); go(SetupStage.FLOATING) } }
    if (disclosure) AccessibilityDisclosureDialog(activity, afterAgree = { sentToSettings = true }, direct = true) { disclosure = false }
    BackHandler(enabled = current != SetupStage.CHOICE) { backOut() }

    fun cancelDownload() { setup.cancel(model); pulse++ }
    // The quiet line of the steps after the model step. The practice step shows the same state itself, because it is the one that waits.
    val downloadLine: (@Composable () -> Unit)? =
        if (current in setOf(SetupStage.POLISH, SetupStage.MIC, SetupStage.FLOATING) && setupDownloadShows(phase, isProviderPath)) {
            { SetupDownloadStatus(phase, onRetry = { downloadGate(model) }, onCancel = ::cancelDownload) }
        } else null

    androidx.compose.runtime.CompositionLocalProvider(LocalSetupViaProvider provides isProviderPath, LocalSetupDownload provides downloadLine) {
    when (current) {
        // Choosing cloud or server after the phone model was activated is consistent: the phone stays the route until a provider is added.
        SetupStage.CHOICE -> {
            SpeechChoiceContent({ choice ->
                when (choice) {
                    FirstRunChoice.PHONE -> go(SetupStage.MODEL)
                    FirstRunChoice.CLOUD -> {
                        val activeCard = if (prefs.contains(SpeechFlows.KEY)) SpeechFlows.choice(activity).card else null
                        if (activeCard == SpeechCard.CLOUD) go(SetupStage.POLISH) else guidedPath = "cloud"
                    }
                    FirstRunChoice.SERVER -> {
                        val activeCard = if (prefs.contains(SpeechFlows.KEY)) SpeechFlows.choice(activity).card else null
                        if (activeCard == SpeechCard.SERVER) go(SetupStage.POLISH) else guidedPath = "server"
                    }
                }
            })
            if (guidedPath == "cloud") {
                GuidedCloudPath(
                    c = activity,
                    prefs = prefs,
                    selectedCloudId = null,
                    inFirstRun = true,
                    onOther = { guidedPath = ""; onOther(FirstRunChoice.CLOUD) },
                    onConfirmed = { guidedPath = ""; go(SetupStage.POLISH) },
                    onClose = { guidedPath = "" },
                )
            }
            if (guidedPath == "server") {
                GuidedServerPath(
                    c = activity,
                    prefs = prefs,
                    onByHand = { guidedPath = ""; onOther(FirstRunChoice.SERVER) },
                    onConfirmed = { guidedPath = ""; go(SetupStage.POLISH) },
                    onClose = { guidedPath = "" },
                )
            }
        }
        SetupStage.MODEL -> ModelStepContent(
            model = model, phase = phase, alternatives = remember(activity) { MODEL_CATALOG.filter { ModelMemory.fits(it, ModelMemory.totalBytes(activity)) } }, recommended = FirstRun.suggestedModel(prefs = prefs),
            onPick = { archive = it.archive; pulse++ },
            onDownload = { downloadGate(model) },
            onCancel = ::cancelDownload,
            onRecheck = { pulse++ },
            // The model is pinned before the route is stored, so a later change of the suggestion cannot move the progress to another model.
            onContinue = { archive = model.archive; GuidedSetup.activate(activity, prefs, model); go(SetupStage.POLISH) },
            onBack = ::backOut,
            alreadyChosen = prefs.getString("model_name", null) == model.archive && FirstRun.saved(prefs) == FirstRunChoice.PHONE,
        )
        SetupStage.POLISH -> SetupPolishStep(activity, onContinue = { go(SetupStage.MIC) }, onBack = ::backOut)
        SetupStage.MIC -> MicStepContent(
            step = GuidedSetup.micStep(granted, micAsked, canExplain),
            onAsk = { micAsked = true; micLauncher.launch(Manifest.permission.RECORD_AUDIO) },
            onSettings = { activity.openSystem(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, appDetails = true) },
            onContinue = { if (isProviderPath) toFloating() else go(SetupStage.PRACTICE) },
            onSkip = ::toFloating,
            onBack = ::backOut,
            practiceOnPath = !isProviderPath,
        )
        SetupStage.PRACTICE -> {
            val mine = ours(studioState)
            PracticeStepContent(
                state = if (mine) studioState else StudioState(),
                phoneOnly = phoneOnly,
                foreignBusy = !mine && studioState.phase != StudioPhase.IDLE && startError.isEmpty(),
                startError = startError,
                onStart = {
                    startError = ""
                    val before = studio.state.value.phase
                    studio.start(ephemeral = true)
                    val s = studio.state.value
                    if (s.ephemeral && s.source == "studio" && s.phase == StudioPhase.RECORDING) practiceId = s.sessionId
                    else if (before == StudioPhase.IDLE && s.phase == StudioPhase.ERROR) {
                        failedStart = true // adopt the failure so Try again can clear it and start over
                        startError = s.message.ifBlank { activity.getString(R.string.l10n_su_g_rec_start_failed) }
                    }
                },
                onStop = studio::stop,
                onRetry = { discardPractice() },
                onDone = ::toFloating,
                onSkip = ::toFloating,
                onBack = ::backOut,
                floatingFollows = !FloatingMicSetup.skipped(prefs),
                download = phase,
                onRetryDownload = { downloadGate(model) },
                onCancelDownload = ::cancelDownload,
                modelName = model.name,
            )
        }
        SetupStage.FLOATING -> FloatingMicStepContent(
            on = floatingOn,
            triedSettings = sentToSettings,
            restrictedHelp = restrictedHelp,
            onTurnOn = { disclosure = true },
            onNotNow = { FloatingMicSetup.markSkipped(prefs); finish() },
            onAppInfo = { activity.openSystem(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, appDetails = true) },
            onFinish = ::finish,
            onBack = ::backOut,
            keyboard = keyboard,
            onKeyboard = { if (keyboard == ImeStatus.OFF) ImeSetup.openSettings(activity) else ImeSetup.showPicker(activity) },
        )
    }
    }
}

@Composable internal fun StepHeader(stage: SetupStage, title: String, body: String) {
    val viaProvider = LocalSetupViaProvider.current
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.s8)) {
        Text(
            stringResource(R.string.l10n_su_g_step_of, stage.position(viaProvider), SetupStage.total(viaProvider), stringResource(stage.titleRes)),
            style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            title, Modifier.semantics { heading() },
            style = MaterialTheme.typography.headlineMedium, color = MaterialTheme.colorScheme.onSurface,
        )
        Text(body, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        LocalSetupDownload.current?.invoke()
    }
}

@Composable internal fun BackAction(onBack: () -> Unit, label: String = stringResource(R.string.l10n_su_g_back)) {
    TextButton(onBack, Modifier.heightIn(min = 48.dp)) { Text(label, style = MaterialTheme.typography.labelLarge) }
}

@Composable private fun Fact(label: String, value: String) {
    // At large text a 38% column is too narrow for a label such as "Space needed" and breaks it mid word, so the value goes under its label.
    if (LocalDensity.current.fontScale >= 1.5f) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Spacing.s4)) {
            Text(label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(value, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
        }
        return
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Spacing.s16)) {
        Text(label, Modifier.weight(0.38f), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, Modifier.weight(0.62f), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
    }
}

/** Step 2. Stateless: every button reports to the caller. */
@Composable internal fun ModelStepContent(
    model: Model,
    phase: ModelPhase,
    alternatives: List<Model>,
    recommended: Model,
    onPick: (Model) -> Unit,
    onDownload: () -> Unit,
    onCancel: () -> Unit,
    onRecheck: () -> Unit,
    onContinue: () -> Unit,
    onBack: () -> Unit,
    /** The person already continued with this model, so a download that broke or was cancelled must not trap them here. */
    alreadyChosen: Boolean = false,
) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    var choosing by rememberSaveable { mutableStateOf(false) }
    val busy = phase is ModelPhase.Downloading || phase is ModelPhase.Installing || phase is ModelPhase.Paused
    @Composable fun continueSetup() {
        Text(stringResource(R.string.l10n_su_p_keep_going), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        PrimaryButton(stringResource(R.string.l10n_su_g_continue), onContinue, Modifier.fillMaxWidth())
    }
    @Composable fun goOnAgain() {
        if (alreadyChosen) SecondaryButton(stringResource(R.string.l10n_su_g_continue), onContinue, Modifier.fillMaxWidth())
    }
    SettingsColumn {
        StepHeader(
            SetupStage.MODEL, stringResource(R.string.l10n_su_g_model_head),
            stringResource(R.string.l10n_su_g_model_body),
        )
        Card {
            Text(model.name, Modifier.padding(top = Spacing.s12), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
            Column(Modifier.padding(vertical = Spacing.s12), verticalArrangement = Arrangement.spacedBy(Spacing.s8)) {
                Fact(stringResource(R.string.l10n_su_g_fact_download), stringResource(R.string.l10n_su_g_fact_download_v, model.sizeMb))
                Fact(stringResource(R.string.l10n_su_g_fact_space), stringResource(R.string.l10n_su_g_fact_space_v, GuidedSetup.formatSize(ModelDownloader.requiredBytes(model))))
                Fact(stringResource(R.string.l10n_su_g_fact_languages), modelLanguageSummary(ctx, model))
                Fact(stringResource(R.string.l10n_su_g_fact_offline), stringResource(R.string.l10n_su_g_fact_offline_v))
                Fact(stringResource(R.string.l10n_su_g_fact_source), ModelDownloader.sourceSummary(model))
            }
        }
        when (phase) {
            is ModelPhase.Offer -> {
                PrimaryButton(downloadLabel(model, recommended), onDownload, Modifier.fillMaxWidth())
                goOnAgain()
            }
            is ModelPhase.Cancelled -> {
                InlineStatus(stringResource(R.string.l10n_su_g_cancelled))
                PrimaryButton(downloadLabel(model, recommended), onDownload, Modifier.fillMaxWidth())
                goOnAgain()
            }
            is ModelPhase.LowStorage -> {
                InlineStatus(
                    stringResource(R.string.l10n_su_g_low_storage, GuidedSetup.formatSize(phase.needBytes), GuidedSetup.formatSize(phase.freeBytes)),
                    kind = StatusKind.Problem,
                )
                SecondaryButton(stringResource(R.string.l10n_su_g_check_again), onRecheck, Modifier.fillMaxWidth())
                goOnAgain()
            }
            is ModelPhase.Downloading -> {
                val percent = phase.progress
                Text(
                    if (percent == null) stringResource(R.string.l10n_su_g_starting) else stringResource(R.string.l10n_su_g_downloading, (percent * 100).toInt()),
                    style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurface,
                )
                if (percent != null) LinearProgressIndicator(progress = { percent }, modifier = Modifier.fillMaxWidth())
                else LinearProgressIndicator(Modifier.fillMaxWidth())
                continueSetup()
                SecondaryButton(stringResource(R.string.l10n_su_g_cancel_download), onCancel, Modifier.fillMaxWidth())
            }
            is ModelPhase.Installing -> {
                Text(stringResource(R.string.l10n_su_g_installing), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurface)
                LinearProgressIndicator(Modifier.fillMaxWidth())
                continueSetup()
                SecondaryButton(stringResource(R.string.l10n_su_g_cancel), onCancel, Modifier.fillMaxWidth())
            }
            is ModelPhase.Paused -> {
                InlineStatus(stringResource(R.string.setup_dl_paused), kind = StatusKind.Problem)
                SecondaryButton(stringResource(R.string.l10n_su_g_retry_download), onDownload, Modifier.fillMaxWidth())
                PrimaryButton(stringResource(R.string.l10n_su_g_continue), onContinue, Modifier.fillMaxWidth())
                SecondaryButton(stringResource(R.string.l10n_su_g_cancel_download), onCancel, Modifier.fillMaxWidth())
            }
            is ModelPhase.Failed -> {
                InlineStatus(failureText(phase), kind = StatusKind.Problem)
                PrimaryButton(stringResource(R.string.l10n_su_g_retry_download), onDownload, Modifier.fillMaxWidth())
                goOnAgain()
            }
            is ModelPhase.Ready -> {
                InlineStatus(stringResource(R.string.l10n_su_g_installed, model.name), kind = StatusKind.Success)
                PrimaryButton(stringResource(R.string.l10n_su_g_continue), onContinue, Modifier.fillMaxWidth())
            }
            is ModelPhase.Unsupported -> InlineStatus(stringResource(R.string.phone_speech_unsupported), kind = StatusKind.Problem, modifier = Modifier.testTag("setup-phone-unsupported"))
        }
        if (!busy && phase !is ModelPhase.Ready && phase !is ModelPhase.Unsupported) {
            // With the language toggle on, the same optional two language choice is offered next to the link below (it hides itself while the feature is off).
            TwoLanguagesRow()
            // One button toggles the list. A model that speaks one language says why another might suit better, as text above it.
            if (model.languages.size == 1 && !choosing) {
                Text(stringResource(R.string.l10n_su_g_other_lang), Modifier.testTag("setup-other-language-hint"), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            TextButton(onClick = { choosing = !choosing }, Modifier.heightIn(min = 48.dp)) {
                Text(stringResource(if (choosing) R.string.l10n_su_g_hide_models else R.string.l10n_su_g_other_model), style = MaterialTheme.typography.labelLarge)
            }
            if (choosing) Card {
                for (option in alternatives.sortedBy { if (it.archive == recommended.archive) 0 else if (it.archive == RECOMMENDED_ARCHIVE) 1 else 2 }) {
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 56.dp)
                            .selectable(selected = option.archive == model.archive, onClick = { onPick(option) }, role = Role.RadioButton)
                            .padding(horizontal = Spacing.s12),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = option.archive == model.archive, onClick = null)
                        Column(Modifier.weight(1f).padding(start = Spacing.s12)) {
                            Text(option.name, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
                            Text(
                                (if (option.archive == RECOMMENDED_ARCHIVE && option.archive != recommended.archive) stringResource(R.string.l10n_su_g_suggested_many) + " · " else "") +
                                    "~${option.sizeMb} MB · ${modelLanguageSummary(ctx, option)}",
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }
        BackAction(onBack)
    }
}

@Composable private fun downloadLabel(model: Model, recommended: Model) =
    if (model.archive == recommended.archive) stringResource(R.string.l10n_su_g_download_recommended) else stringResource(R.string.l10n_su_g_download_named, model.name)

@Composable internal fun failureText(failed: ModelPhase.Failed) = when (failed.kind) {
    DownloadFailure.NETWORK -> stringResource(R.string.l10n_su_g_fail_network)
    DownloadFailure.CHECKSUM -> stringResource(R.string.l10n_su_g_fail_checksum)
    DownloadFailure.STORAGE -> stringResource(R.string.l10n_su_g_fail_storage)
    // The message is already a sentence in the phone's language and ends in its own mark (the model messages end with "Try again."), and the template adds the next one.
    else -> stringResource(R.string.l10n_su_g_fail_other, failed.message.trimEnd('.', '。'))
}

/** Step 3. One action per state; denial is explained and never re-requested without a tap. */
@Composable internal fun MicStepContent(
    step: MicStep,
    onAsk: () -> Unit,
    onSettings: () -> Unit,
    onContinue: () -> Unit,
    onSkip: () -> Unit,
    onBack: () -> Unit,
    /** False on the cloud key and GPU server path, where there is no practice step to skip: the button then says "Skip for now". */
    practiceOnPath: Boolean = true,
) {
    SettingsColumn {
        StepHeader(
            SetupStage.MIC, stringResource(R.string.l10n_su_g_mic_head),
            stringResource(R.string.l10n_su_g_mic_body),
        )
        when (step) {
            MicStep.ASK -> PrimaryButton(stringResource(R.string.l10n_su_allow_mic), onAsk, Modifier.fillMaxWidth())
            MicStep.RETRY -> {
                InlineStatus(stringResource(R.string.l10n_su_g_mic_retry), kind = StatusKind.Problem)
                PrimaryButton(stringResource(R.string.l10n_su_g_try_again), onAsk, Modifier.fillMaxWidth())
            }
            MicStep.SETTINGS -> {
                InlineStatus(stringResource(R.string.l10n_su_g_mic_settings), kind = StatusKind.Problem)
                PrimaryButton(stringResource(R.string.l10n_su_g_open_app_settings), onSettings, Modifier.fillMaxWidth())
                SecondaryButton(stringResource(R.string.l10n_su_g_try_again), onAsk, Modifier.fillMaxWidth())
            }
            MicStep.GRANTED -> {
                InlineStatus(stringResource(R.string.l10n_su_g_mic_allowed), kind = StatusKind.Success)
                PrimaryButton(stringResource(R.string.l10n_su_g_continue), onContinue, Modifier.fillMaxWidth())
            }
        }
        if (step != MicStep.GRANTED) SecondaryButton(stringResource(if (practiceOnPath) R.string.l10n_su_g_skip_practice else R.string.l10n_su_g_skip_for_now), onSkip, Modifier.fillMaxWidth())
        BackAction(onBack)
    }
}

/** Step 4. The take runs through the app's one recorder; the words show here and are never saved. */
@Composable internal fun PracticeStepContent(
    state: StudioState,
    phoneOnly: Boolean?,
    foreignBusy: Boolean,
    startError: String,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onRetry: () -> Unit,
    onDone: () -> Unit,
    onSkip: () -> Unit,
    onBack: () -> Unit,
    /** The floating mic step comes next, so this step says Continue. False when it will not show and setup ends here. */
    floatingFollows: Boolean = true,
    /** Where the speech model stands. Until it is [ModelPhase.Ready] this step waits, and [onSkip] goes on without the practice. */
    download: ModelPhase = ModelPhase.Ready,
    onRetryDownload: () -> Unit = {},
    onCancelDownload: () -> Unit = {},
    /** Named when the model becomes ready while this step is waiting for it. */
    modelName: String = "",
) {
    // A take that is already running or done is shown as it is; only a take that has not begun waits.
    val waiting = phoneOnly != false && download !is ModelPhase.Ready && state.phase == StudioPhase.IDLE && startError.isEmpty()
    var waited by rememberSaveable { mutableStateOf(false) }
    if (waiting) SideEffect { waited = true }
    SettingsColumn {
        StepHeader(
            SetupStage.PRACTICE, stringResource(R.string.l10n_su_g_pr_head),
            stringResource(R.string.l10n_su_g_pr_body),
        )
        // A live region, so a screen reader hears that the wait is over.
        if (waited && !waiting && download is ModelPhase.Ready && state.phase == StudioPhase.IDLE) InlineStatus(stringResource(R.string.l10n_su_g_installed, modelName), kind = StatusKind.Success)
        when {
            phoneOnly == false -> InlineStatus(stringResource(R.string.l10n_su_g_pr_not_phone), kind = StatusKind.Problem)
            waiting -> {
                Text(stringResource(R.string.setup_dl_wait), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                SetupDownloadStatus(download, onRetryDownload, onCancelDownload)
            }
            foreignBusy -> InlineStatus(stringResource(R.string.l10n_su_g_pr_busy), kind = StatusKind.Problem)
            startError.isNotEmpty() -> {
                InlineStatus(startError, kind = StatusKind.Problem)
                PrimaryButton(stringResource(R.string.l10n_su_g_try_again), onRetry, Modifier.fillMaxWidth())
            }
            state.phase == StudioPhase.IDLE -> PrimaryButton(stringResource(R.string.l10n_su_g_start_rec), onStart, Modifier.fillMaxWidth(), enabled = phoneOnly == true)
            state.phase == StudioPhase.RECORDING -> {
                Text(stringResource(R.string.l10n_su_g_listening, (state.durationMs / 1000).toInt()), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurface)
                LinearProgressIndicator(progress = { state.level.coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
                PrimaryButton(stringResource(R.string.l10n_su_g_stop), onStop, Modifier.fillMaxWidth())
            }
            state.phase == StudioPhase.PROCESSING -> {
                Text(state.message.ifBlank { stringResource(R.string.l10n_su_g_turning) }, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurface)
                LinearProgressIndicator(Modifier.fillMaxWidth())
            }
            state.phase == StudioPhase.READY -> {
                Card {
                    Column(Modifier.padding(vertical = Spacing.s12), verticalArrangement = Arrangement.spacedBy(Spacing.s4)) {
                        Text(stringResource(R.string.l10n_su_g_words_here), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(state.text?.text.orEmpty(), style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
                    }
                }
                InlineStatus(stringResource(if (floatingFollows) R.string.l10n_su_g_pr_more else R.string.l10n_su_g_pr_finish), kind = StatusKind.Success)
                PrimaryButton(stringResource(if (floatingFollows) R.string.l10n_su_g_continue else R.string.l10n_su_g_done), onDone, Modifier.fillMaxWidth().testTag("setup-practice-next"))
                SecondaryButton(stringResource(R.string.l10n_su_g_try_again), onRetry, Modifier.fillMaxWidth())
            }
            else -> {
                InlineStatus(state.message.ifBlank { stringResource(R.string.l10n_su_g_pr_failed) }, kind = StatusKind.Problem)
                PrimaryButton(stringResource(R.string.l10n_su_g_try_again), onRetry, Modifier.fillMaxWidth())
            }
        }
        if (state.phase != StudioPhase.READY) SecondaryButton(stringResource(R.string.l10n_su_g_skip_practice), onSkip, Modifier.fillMaxWidth())
        BackAction(onBack)
    }
}

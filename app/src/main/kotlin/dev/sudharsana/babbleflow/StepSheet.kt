package dev.sudharsana.babbleflow

import dev.sudharsana.babbleflow.ui.components.QuietButton
import android.content.Context
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import android.view.ViewConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import dev.sudharsana.babbleflow.ui.components.AppSheet
import dev.sudharsana.babbleflow.ui.components.DialogText
import dev.sudharsana.babbleflow.ui.components.FormField
import dev.sudharsana.babbleflow.ui.components.InlineStatus
import dev.sudharsana.babbleflow.ui.components.ModelPickerBody
import dev.sudharsana.babbleflow.ui.components.PrimaryButton
import dev.sudharsana.babbleflow.ui.components.SecondaryButton
import dev.sudharsana.babbleflow.ui.components.StatusKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * The models a connection offers for [task]. ElevenLabs lists only text to speech models, so Scribe comes from a fixed list with no request; Sarvam has no list at all.
 * Listing on OpenRouter is public, so [browse] needs no key there; saving a step and real requests still do.
 */
internal suspend fun discoverModelsFor(connection: Connection, task: Task, key: String, browse: Boolean = false): List<DiscoveredModel> =
    discoverModelListFor(connection, task, key, browse).models

/** Like [discoverModelsFor], and also says whether the answer was in a format this app reads. */
internal suspend fun discoverModelListFor(connection: Connection, task: Task, key: String, browse: Boolean = false): ModelList {
    if (connection.kind == ConnectionKind.ELEVENLABS) return ModelList(ElevenLabsSpeechEngine.MODELS.map { DiscoveredModel(it, it) })
    // Sarvam's speech endpoint has no model list, so its models are a short built in list with no request.
    if (connection.kind == ConnectionKind.SARVAM) return ModelList(SarvamSpeechEngine.MODELS.map { DiscoveredModel(it, it) })
    var profile = connection.asProfile(task, "discovery")
    if (browse && key.isBlank() && profile.isOpenRouter()) profile = profile.copy(allowNoKey = true)
    profile.validate(key.trim())
    return discoverModelList(profile, key.trim())
}

/** HTTP answers that mean "this address has no model list". */
internal val NO_LIST_CODES = setOf(404, 405, 501)

/** Said when a service has no model list we can read. The Model ID field takes the name instead. */
internal const val MODEL_LIST_HINT = "This service does not list its models. Type the model name from its website."

/**
 * The state of one step's model form: the model, the speech language, the lookup of the connection's model list and the problem line.
 * It lives apart from the screen so a bigger sheet (Transcribe again) can show the form as one of its pages, with no second sheet on top.
 * [models] is non null while the model list page is showing.
 */
internal class ModelStepState(
    val c: Context, val connection: Connection, val task: Task, initialModel: String, val initialLanguage: String?, private val scope: CoroutineScope,
) {
    // The paired server polishes with the cleanup model it advertises, so a polishing step has nothing to choose.
    val pairedPolish = connection.kind == ConnectionKind.PAIRED && task != Task.SPEECH
    var model by mutableStateOf(initialModel)
    var language by mutableStateOf(initialLanguage ?: "auto")
    var models by mutableStateOf<List<DiscoveredModel>?>(null)
    var loading by mutableStateOf(false)
    var error by mutableStateOf("")
    var noList by mutableStateOf(false)
    val modelFocus = FocusRequester()
    var gate: (url: String, proceed: () -> Unit) -> Unit = { _, proceed -> proceed() }

    fun browse() {
        scope.launch {
            loading = true
            error = ""
            noList = false
            runCatching { discoverModelListFor(connection, task, SecureKeyStorage.profileApiKey(c, connection.id), browse = true) }
                .onSuccess { found ->
                    if (found.recognized && found.models.isNotEmpty()) models = found.models else noList = true
                }
                // A failed lookup (key rejected, no network, a server error) says why and nothing more. The "this service does not list its models" hint
                // is only true when the address answers that it has no such list (404, 405, 501) or the answer was readable but empty.
                // The words come from the resource files by the kind of failure, never from the answer or the exception. A "no list here" answer shows the hint alone.
                .onFailure {
                    noList = (it as? ModelListHttpException)?.code in NO_LIST_CODES
                    error = if (noList) "" else it.connectionProblem(c, connection.name, R.string.l10n_dr_ss_load_failed)
                }
            loading = false
        }
    }

    /** The model and language to save, or null with the reason in [error]. Saves nothing itself. */
    fun confirm(): Pair<String, String>? {
        val chosen = model.trim()
        return when {
            !pairedPolish && chosen.isBlank() && connection.kind != ConnectionKind.PAIRED -> { error = c.getString(R.string.l10n_dr_ss_choose_model); null }
            initialLanguage != null && !ServerConfig.validLanguage(language.trim().ifBlank { "auto" }) -> { error = c.getString(R.string.l10n_dr_ss_enter_language); null }
            else -> (if (pairedPolish) "" else chosen) to language.trim().ifBlank { "auto" }
        }
    }
}

@Composable internal fun rememberModelStepState(c: Context, connection: Connection, task: Task, initialModel: String, initialLanguage: String?): ModelStepState {
    val scope = rememberCoroutineScope()
    val state = remember(connection.id, task) { ModelStepState(c, connection, task, initialModel, initialLanguage, scope) }
    state.gate = rememberLocalNetworkGate(c) { state.error = c.getString(R.string.l10n_fin_c_net_denied) }
    // The list could not help: put the cursor where the name goes.
    LaunchedEffect(state.noList) { if (state.noList && !state.pairedPolish) runCatching { state.modelFocus.requestFocus() } }
    return state
}

/** The body of the step sheet: the form, or the model list page while [ModelStepState.models] is set. Needs a sheet with `scrollBody = state.models == null`. */
@Composable internal fun ColumnScope.ModelStepBody(s: ModelStepState) {
    val found = s.models
    if (found != null) {
        ModelPickerBody(found, s.model, { s.model = it; s.error = ""; s.models = null }, allowCustom = true)
        return
    }
    if (s.pairedPolish) {
        DialogText(stringResource(R.string.step_paired_polish, s.connection.name))
    } else {
        FormField(stringResource(R.string.step_model_id), s.model, { s.model = it; s.error = "" }, Modifier.focusRequester(s.modelFocus), hint = defaultModel(s.connection, s.task).ifBlank { stringResource(R.string.step_model_hint) })
        SecondaryButton(
            stringResource(if (s.loading) R.string.step_loading else if (!s.connection.kind.hasModelList) R.string.step_choose_speech_model else R.string.step_choose_latest),
            { s.gate(s.connection.baseUrl) { s.browse() } }, Modifier, enabled = !s.loading,
        )
    }
    if (s.noList) InlineStatus(userText(s.c, MODEL_LIST_HINT))
    if (s.task == Task.SPEECH && !s.pairedPolish) SpeechSampleTest(s.c, { s.connection }, { SecureKeyStorage.profileApiKey(s.c, s.connection.id) }, { s.model }, { s.language })
    if (s.initialLanguage != null) FormField(stringResource(R.string.step_language_code), s.language, { s.language = it; s.error = "" }, hint = "auto / en / ta")
    InlineStatus(userText(s.c, s.error), kind = StatusKind.Problem)
}

/**
 * False until [active] has held for the double tap timeout. A confirm button that appears in the slot where the previous page's button was must
 * not take the second tap of a double tap meant for that earlier button, before the user has seen the page it confirms.
 */
@Composable internal fun rememberArmedAfterTap(active: Boolean = true): Boolean {
    var armed by remember { mutableStateOf(false) }
    LaunchedEffect(active) {
        armed = false
        if (active) {
            // Counted in frames of the composition clock (not a wall clock delay), so a test that drives the clock drives this too.
            val start = withFrameNanos { it }
            val wait = ViewConfiguration.getDoubleTapTimeout() * 1_000_000L
            while (withFrameNanos { it } - start < wait) Unit
            armed = true
        }
    }
    return armed
}

/** The pinned buttons of the form page: [confirmText] hands the choice to [onConfirm] (it saves nothing by itself), [cancelText] leaves it. */
@Composable internal fun ColumnScope.ModelStepActions(
    s: ModelStepState, confirmText: String, onConfirm: (model: String, language: String) -> Unit, cancelText: String, onCancel: () -> Unit,
) {
    val armed = rememberArmedAfterTap()
    PrimaryButton(confirmText, { if (armed) s.confirm()?.let { (model, language) -> onConfirm(model, language) } }, Modifier.fillMaxWidth(), enabled = armed)
    QuietButton(cancelText, onCancel, Modifier.fillMaxWidth())
}

/**
 * The step sheet (ADR-004 section 4): the model a step runs, and for speech its language. [initialLanguage] is null for
 * a text step. Used to edit a step and to pick the model of a step that is about to be added. Saving changes only the
 * step it was opened for. The model list is a page of the same sheet, with a back arrow. Swiping the sheet away, tapping outside or Back
 * on the form page call [onDismiss] and never [onConfirm].
 */
@Composable internal fun ModelStepDialog(
    c: Context, connection: Connection, task: Task, title: String, initialModel: String, initialLanguage: String?, confirmText: String,
    onDismiss: () -> Unit, onConfirm: (model: String, language: String) -> Unit,
) = ModelStepDialog(c, connection, task, title, initialModel, initialLanguage, confirmText, browseOnOpen = false, onDismiss = onDismiss, onConfirm = onConfirm)

@Composable internal fun ModelStepDialog(
    c: Context, connection: Connection, task: Task, title: String, initialModel: String, initialLanguage: String?, confirmText: String,
    browseOnOpen: Boolean,
    onDismiss: () -> Unit, onConfirm: (model: String, language: String) -> Unit,
) {
    val s = rememberModelStepState(c, connection, task, initialModel, initialLanguage)
    LaunchedEffect(browseOnOpen) { if (browseOnOpen) s.gate(s.connection.baseUrl) { s.browse() } }
    val listing = s.models != null
    AppSheet(
        onDismiss, Modifier.testTag("step-sheet"), title = if (listing) stringResource(R.string.rerun_choose_model) else title,
        onBack = if (listing) ({ s.models = null }) else null, backDescription = stringResource(R.string.sheet_back),
        scrollBody = !listing,
        actions = if (listing) null else ({ ModelStepActions(s, confirmText, onConfirm, stringResource(R.string.cancel), onDismiss) }), protectTaps = true
    ) { ModelStepBody(s) }
}

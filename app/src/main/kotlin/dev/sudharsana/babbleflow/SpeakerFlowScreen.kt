package dev.sudharsana.babbleflow

import android.content.Context
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.unit.dp
import dev.sudharsana.babbleflow.ui.components.ChoiceListDialog
import dev.sudharsana.babbleflow.ui.components.DialogText
import dev.sudharsana.babbleflow.ui.components.EditorialDialog
import dev.sudharsana.babbleflow.ui.components.GroupStyle
import dev.sudharsana.babbleflow.ui.components.InlineStatus
import dev.sudharsana.babbleflow.ui.components.LearnMoreSettings
import dev.sudharsana.babbleflow.ui.components.ListRow
import dev.sudharsana.babbleflow.ui.components.Section
import dev.sudharsana.babbleflow.ui.components.SettingsColumn
import dev.sudharsana.babbleflow.ui.components.SecondaryButton
import dev.sudharsana.babbleflow.ui.components.StatusKind
import dev.sudharsana.babbleflow.ui.theme.Spacing

/**
 * The consent sentence for a cloud speaker step (ADR-011 section 6). The whole recording of a meeting goes there, so it says so. The first step has
 * nothing above it to fall back from, so it says when speaker labels run instead.
 */
internal fun speakerConsentText(c: Context, name: String, host: String, stepAbove: Boolean): String =
    c.getString(if (stepAbove) R.string.speakerscr_consent_above else R.string.speakerscr_consent_first, name, host)

/** One status word per speaker step, from data the app already holds. Pure, so the rules can be checked without a screen. */
internal fun speakerStepStatus(
    c: Context, step: FlowStep, connection: Connection?, key: String, cloudAllowed: Boolean, packReady: Boolean, phoneOnly: Boolean,
): Pair<String, Boolean> {
    if (step.isPhone) {
        if (!step.enabled) return c.getString(R.string.flowscr_status_off) to false
        return if (packReady) c.getString(R.string.flowscr_status_ready) to false else c.getString(R.string.speakerscr_status_pack_missing) to true
    }
    val profile = connection?.takeIf { it.kind.speakers }?.asProfile(Task.SPEECH, step.model)
    val (status, problem) = stepStatus(c, step, profile, key, cloudAllowed, phoneReady = true, phoneOnly = phoneOnly)
    // Only a kind with a speaker engine can run (see hasSpeakerEngine). A Deepgram step is saved with its consent but cannot run yet, and the row does not claim "Ready".
    return if (status == c.getString(R.string.flowscr_status_ready) && (!CLOUD_SPEAKER_ENGINES || connection == null || !hasSpeakerEngine(connection.kind))) c.getString(R.string.speakerscr_status_pending) to false else status to problem
}

/**
 * The Speaker labels screen (ADR-011 section 2): ordered steps like the speech flow, each with a switch, reorder and remove, and a sheet for its
 * model. Every change saves at once. Changing a model saves only that step and asks for no new consent; a held step is released only by its own
 * consent tap. This phone needs no consent and works under Phone and my server only; a cloud step is filtered out by that switch, which is the
 * speech flow's switch and is shown here, not copied.
 */
@Composable internal fun SpeakerFlowScreen(c: Context, revision: Int, navigate: (String) -> Unit) {
    var version by remember { mutableIntStateOf(0) }
    val flow = remember(revision, version) { SpeakerFlows.load(c) }
    val connections = remember(revision, version) { Connections.all(c) }
    val cloudAllowed = remember(revision, version) { SpeechFlows.load(c).cloudAllowed }
    val packReady = remember(revision, version) { SpeakerPack.isInstalled(c) }
    val phoneOnly by PhoneOnly.state.collectAsState()
    var message by remember { mutableStateOf("") }
    // Saved, so the add flow and its connection editor reopen if Android closes the app while a browser panel is in front.
    var adding by rememberSaveable { mutableStateOf(false) }
    var picking by remember { mutableStateOf<Connection?>(null) }
    var pickedFresh by remember { mutableStateOf(false) }
    var joining by remember { mutableStateOf<StepDraft?>(null) }
    var editing by remember { mutableStateOf<FlowStep?>(null) }
    val effective = withSpeakerLastResort(flow, packReady)
    val rows = flow.steps.map { step ->
        val connection = connections.firstOrNull { it.id == step.target }
        if (step.isPhone) {
            val (status, problem) = speakerStepStatus(c, step, null, "", cloudAllowed, packReady, phoneOnly)
            return@map FlowRowModel(c.getString(R.string.flowscr_this_phone), c.getString(R.string.speakerscr_row_model), status, problem, c.getString(R.string.speakerscr_row_note), step.enabled)
        }
        val (status, problem) = speakerStepStatus(c, step, connection, connection?.let { SecureKeyStorage.profileApiKey(c, it.id) }.orEmpty(), cloudAllowed, packReady, phoneOnly)
        FlowRowModel(connection?.name ?: c.getString(R.string.flowscr_removed_connection), step.model, status, problem, null, step.enabled, step.held)
    }
    val waiting = connections.filter { hasSpeakerEngine(it.kind) && flow.steps.none { s -> s.target == it.id } }

    fun change(next: SpeakerFlow) {
        runCatching { SpeakerFlows.save(c, next) }
            .onSuccess { message = String(); version++ }
            .onFailure { message = it.message ?: c.getString(R.string.speakerscr_err_check); version++ }
    }

    SettingsColumn {
        Section(c.getString(R.string.speakerscr_section), style = GroupStyle.Primary) {
            Text(
                c.getString(R.string.speakerscr_intro),
                Modifier.padding(vertical = Spacing.s12), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                c.getString(if (phoneOnly) R.string.speakerscr_gate_phone_only else if (!cloudAllowed) R.string.speakerscr_gate_on else R.string.speakerscr_gate_off),
                Modifier.padding(bottom = Spacing.s12).semantics { testTag = "speaker-gate-note" },
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (rows.isEmpty() && effective.steps.isEmpty()) {
                Text(
                    c.getString(R.string.speakerscr_no_steps),
                    Modifier.padding(bottom = Spacing.s12), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            val lastResort = effective.steps.size > flow.steps.size
            rows.forEachIndexed { i, row ->
                val step = flow.steps[i]
                val connection = connections.firstOrNull { it.id == step.target }
                FlowStepRow(
                    i, rows.size, row, divider = lastResort || i < rows.lastIndex,
                    onToggle = { change(flow.withEnabled(i, it)) },
                    onMove = { by -> change(flow.moved(i, i + by)) },
                    onRemove = { change(flow.without(i)) },
                    onHeld = { connection?.let { joining = StepDraft(it, step.model) } },
                    onOpen = if (step.isPhone) ({ navigate(Routes.MODELS) }) else if (connection != null) ({ editing = step }) else null,
                )
            }
            if (lastResort) {
                ListRow(
                    c.getString(R.string.flowscr_last_resort_title, rows.size + 1), supporting = c.getString(R.string.flowscr_last_resort_supporting), divider = false,
                    modifier = Modifier.semantics { contentDescription = c.getString(R.string.flowscr_last_resort_desc) },
                )
            }
            InlineStatus(message, Modifier.padding(top = Spacing.s12), kind = StatusKind.Problem)
            if (!packReady) SecondaryButton(c.getString(R.string.speakerscr_open_models), { navigate(Routes.MODELS) }, Modifier.padding(top = Spacing.s8).semantics { testTag = "speaker-open-models" })
        }

        Section(c.getString(R.string.flowscr_add_section), style = GroupStyle.Primary) {
            ListRow(c.getString(R.string.flowscr_add_connection), leadingIcon = Icons.Rounded.Add, onClick = { adding = true }, divider = waiting.isNotEmpty() || flow.steps.none { it.isPhone })
            // Judged on the stored flow: the virtual last-resort row of an installed pack is not a step the user can move.
            if (flow.steps.none { it.isPhone }) {
                ListRow(
                    c.getString(R.string.flowscr_this_phone), Modifier.semantics { testTag = "add-phone-speaker-step" },
                    supporting = c.getString(R.string.speakerscr_add_phone_supporting),
                    leadingIcon = Icons.Rounded.PhoneAndroid, onClick = { runCatching { SpeakerFlows.addPhone(c) }.onFailure { message = it.message ?: c.getString(R.string.flowscr_err_add) }; version++ },
                    divider = waiting.isNotEmpty(),
                )
            }
            waiting.forEachIndexed { i, connection ->
                ListRow(connection.name, supporting = c.getString(R.string.speakerscr_waiting_supporting), divider = i < waiting.lastIndex, onClick = { picking = connection; pickedFresh = false })
            }
        }

        LearnMoreSettings(c.getString(R.string.speakerscr_learn_more))
    }

    if (adding) AddSpeakerStep(c, onPicked = { picking = it; pickedFresh = true; adding = false }, onClose = { adding = false })
    picking?.let { connection ->
        ModelStepDialog(
            c, connection, Task.SPEECH, c.getString(R.string.flowscr_model_choose, connection.name), defaultModel(connection, Task.SPEECH), null, c.getString(R.string.flowscr_next),
            onDismiss = { picking = null },
            onConfirm = { model, _ -> joining = StepDraft(connection, model, justSaved = pickedFresh); picking = null },
        )
    }
    joining?.let { draft -> AddToSpeakerFlowDialog(c, draft.connection, draft.model, savedNow = draft.justSaved) { joining = null; version++ } }
    editing?.let { step ->
        val connection = connections.firstOrNull { it.id == step.target }
        if (connection == null) editing = null
        else ModelStepDialog(
            c, connection, Task.SPEECH, connection.name, step.model, null, c.getString(R.string.flowscr_save),
            onDismiss = { editing = null },
            onConfirm = { model, _ ->
                runCatching { SpeakerFlows.updateStep(c, step.id, model) }
                    .onSuccess { message = String(); editing = null; version++ }
                    .onFailure { message = it.message ?: c.getString(R.string.flowscr_err_save_step); editing = null; version++ }
            },
        )
    }
}

/** "Add a connection": pick an existing connection that can find speakers, or a new one (preset, then the connection editor). */
@Composable internal fun AddSpeakerStep(c: Context, onPicked: (Connection) -> Unit, onClose: () -> Unit) {
    val existing = remember { Connections.all(c).filter { hasSpeakerEngine(it.kind) } }
    var presetPicker by rememberSaveable { mutableStateOf(existing.isEmpty()) }
    // Only the preset title is saved (never a key), so the open editor comes back after the app was closed.
    var presetTitle by rememberSaveable { mutableStateOf<String?>(null) }
    val presets = offeredPresets.filter { hasSpeakerEngine(it.kind) }
    val preset = presets.firstOrNull { it.title == presetTitle }
    when {
        preset != null -> ConnectionEditor(c, null, preset, save = { connection, _ -> onPicked(connection) }, close = onClose)
        presetPicker -> ChoiceListDialog(c.getString(R.string.flowscr_new_connection), presets.mapIndexed { i, p -> i.toString() to p.title }, "", { presetTitle = presets[it.toInt()].title },
            { if (presetTitle == null) onClose() }, plain = true,
        )
        else -> ChoiceListDialog(
            c.getString(R.string.speakerscr_add_connection_title), existing.map { it.id to it.name } + (NEW_SPEAKER_CONNECTION to c.getString(R.string.flowscr_new_connection_more)), "",
            { id -> if (id == NEW_SPEAKER_CONNECTION) presetPicker = true else existing.firstOrNull { it.id == id }?.let(onPicked) },
            { if (!presetPicker) onClose() }, plain = true,
        )
    }
}

private const val NEW_SPEAKER_CONNECTION = "new-connection"

/** The consent sheet (ADR-002 section 8, for speaker labels). Nothing joins the flow, and no held step is released, without the primary tap. */
@Composable internal fun AddToSpeakerFlowDialog(c: Context, connection: Connection, model: String, savedNow: Boolean = true, onDone: () -> Unit) {
    val steps = remember(connection.id, model) { SpeakerFlows.load(c).steps }
    val own = steps.indexOfFirst { it.target == connection.id && it.model == model && it.held }
    val before = if (own >= 0) steps.take(own) else steps.filterNot { it.target == connection.id && it.model == model }
    val position = if (own >= 0) own + 1 else before.size + 1
    // A step is "above" when it is on, not held and sits before this one (a new step goes last).
    val stepAbove = before.any { it.active }
    var error by remember { mutableStateOf("") }
    EditorialDialog(
        c.getString(R.string.speakerscr_join_title, connection.name, position), onDismiss = onDone,
        confirmText = c.getString(R.string.speakerscr_join_confirm), dismissText = c.getString(if (savedNow) R.string.flowscr_join_dismiss_saved else R.string.flowscr_join_dismiss_not_now),
        onConfirm = {
            runCatching { SpeakerFlows.addToFlow(c, connection.id, model) }.onSuccess { onDone() }.onFailure { error = it.message ?: c.getString(R.string.flowscr_err_add) }
        }, protectTaps = true
    ) {
        DialogText(speakerConsentText(c, connection.name, connectionHost(connection.baseUrl), stepAbove))
        DataUse.chip(c, connection)?.let { chip ->
            Surface(
                shape = MaterialTheme.shapes.small, color = MaterialTheme.colorScheme.surfaceContainerHigh,
                modifier = Modifier.border(1.dp, MaterialTheme.colorScheme.outline, MaterialTheme.shapes.small),
            ) { Text(chip, Modifier.padding(horizontal = Spacing.s12, vertical = Spacing.s8), style = MaterialTheme.typography.labelLarge) }
        }
        InlineStatus(error, kind = StatusKind.Problem)
    }
}

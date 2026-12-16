package dev.sudharsana.babbleflow

import android.content.Context
import androidx.compose.foundation.border
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.res.stringResource
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
import dev.sudharsana.babbleflow.ui.components.ChoiceListDialog
import dev.sudharsana.babbleflow.ui.components.DialogText
import dev.sudharsana.babbleflow.ui.components.EditorialDialog
import dev.sudharsana.babbleflow.ui.components.GroupStyle
import dev.sudharsana.babbleflow.ui.components.InlineStatus
import dev.sudharsana.babbleflow.ui.components.LearnMoreSettings
import dev.sudharsana.babbleflow.ui.components.ListRow
import dev.sudharsana.babbleflow.ui.components.SecondaryButton
import dev.sudharsana.babbleflow.ui.components.Section
import dev.sudharsana.babbleflow.ui.components.SettingsColumn
import dev.sudharsana.babbleflow.ui.components.StatusKind
import dev.sudharsana.babbleflow.ui.theme.Spacing

/**
 * Turns "Polish my dictation" on or off from the polishing flow as it is now, refusing a flow that cannot run. Returns the problem to show, or "" when it worked.
 * The one switch lives on the Polishing page; this screen offers the same action as "Turn on polishing" when steps wait.
 */
internal fun setPolishing(c: Context, on: Boolean): String {
    val flow = PolishFlows.load(c)
    val first = flow.steps.firstOrNull { it.active } ?: flow.steps.firstOrNull { it.enabled }
    val fillersOnly = PolishStyles.read(c).id == PolishStyles.FILLERS
    return runCatching {
        resolveCleanupRoute(on, first?.target.orEmpty(), first?.model.orEmpty(), Connections.all(c), fillersOnly)
        PolishFlows.setEnabled(c, on)
    }.fold({ "" }, { it.message?.let { m -> userText(c, m) } ?: c.getString(R.string.polishscr_err_settings) })
}

/** The consent sentence. The first step has nothing above it to fall back from, so it says when polishing runs instead. */
internal fun polishConsentText(c: Context, name: String, host: String, stepAbove: Boolean): String =
    c.getString(if (stepAbove) R.string.polishscr_consent_above else R.string.polishscr_consent_first, name, host)

/** What a polishing step is called in a note's trace and here: its connection name, or "GPU server". Matches [AndroidDictationCleaner]. */
internal fun polishStepName(connection: Connection): String = if (connection.kind == ConnectionKind.PAIRED) "GPU server" else connection.name.trim().take(PolishStepRow.MAX_TEXT)

/**
 * One status word per polishing step, from data the app already holds ([stepStatus] with a text profile). The paired server is never "cloud",
 * as in [CleanupRouting.cloudBlocked], so the gate never reads as skipping it.
 */
internal fun polishStepStatus(c: Context, step: FlowStep, connection: Connection?, key: String, cloudAllowed: Boolean, lastFailure: String? = null, phoneOnly: Boolean = false): Pair<String, Boolean> {
    val paired = connection?.kind == ConnectionKind.PAIRED
    // A step the person never agreed to does not run, so it reads as waiting for their OK, as a held step does.
    if (!step.isPhone && step.enabled && !step.held && step.addedAt <= 0L) return c.getString(R.string.flowscr_status_needs_ok) to true
    return stepStatus(c, step, polishStepProfile(connection, step), key, cloudAllowed || paired, phoneReady = true, lastFailure = lastFailure, phoneOnly = phoneOnly)
}

/** The text profile a polishing step runs with, or null when its connection is gone or cannot polish. */
internal fun polishStepProfile(connection: Connection?, step: FlowStep): ProviderProfile? {
    val paired = connection?.kind == ConnectionKind.PAIRED
    return connection?.takeIf { it.supports(Task.POLISH) }?.asProfile(Task.POLISH, step.model.ifBlank { if (paired) PAIRED_DEFAULT_MODEL else "" })
}

/**
 * True when a step that is not on the phone can run a polishing now: the same facts [polishStepStatus] reads (the connection exists and polishes, a key or
 * allowNoKey, a profile that validates, the cloud gate), plus the step was agreed to. The Polishing page and the Polishing flow screen share it.
 */
internal fun polishStepCanRun(step: FlowStep, connection: Connection?, key: String, cloudAllowed: Boolean, phoneOnly: Boolean): Boolean {
    if (step.isPhone || !step.enabled || step.held || step.addedAt <= 0L || phoneOnly) return false
    val profile = polishStepProfile(connection, step) ?: return false
    if (key.isBlank() && !profile.allowNoKey) return false
    if (runCatching { profile.validate(key) }.isFailure) return false
    return cloudAllowed || connection?.kind == ConnectionKind.PAIRED || profile.isPrivateStep()
}

/**
 * The failure kind of the newest note whose polishing asked the connection [connectionId] and did not succeed, or null when the newest try worked
 * or none exists. Rows are matched by the connection's id, never by its name, so two connections with one name cannot show each other's status.
 */
internal fun lastPolishFailureFor(connectionId: String, entries: List<TranscriptEntry>, model: String? = null): String? {
    for (entry in entries.sortedByDescending { it.createdAt }) {
        val rows = entry.polishSteps.filter { it.connection == connectionId && connectionId.isNotEmpty() && (model == null || it.model == model) && it.outcome != PolishStepRow.SKIPPED }
        if (rows.isEmpty()) continue
        return rows.last().takeIf { it.outcome == PolishStepRow.FAILED }?.failure
    }
    return null
}

/** One line for "Recent notes": who polished it and who had trouble first. Never the note's words. */
internal fun polishTraceLine(c: Context, entry: TranscriptEntry): String {
    val time = java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT).format(java.util.Date(entry.createdAt))
    // Grouped by connection id (a row from an older build has none, so its name stands in); the name is only what is shown.
    fun key(r: PolishStepRow) = r.connection.ifEmpty { "name:" + r.profile }
    val ok = entry.polishSteps.filter { it.outcome == PolishStepRow.OK }
    val doneKeys = ok.map(::key).toSet()
    val done = ok.distinctBy(::key).map { it.profile }
    val trouble = entry.polishSteps.filter { it.outcome == PolishStepRow.FAILED && key(it) !in doneKeys }.distinctBy(::key).map { it.profile }
    val what = when {
        done.isEmpty() -> c.getString(R.string.polishscr_trace_none)
        trouble.isEmpty() -> done.joinToString(", ")
        else -> c.getString(R.string.flowscr_trace_trouble, trouble.joinToString(", "), done.joinToString(", "))
    }
    return "$time · $what"
}

/**
 * The Polishing flow screen (ADR-004 section 4): ordered steps like the Speech flow, each with a switch, reorder, remove and a sheet for its model.
 * Every change saves at once. Changing a model saves only that step and asks for no new consent; a held step is released only by its own consent tap.
 * A This phone step runs a model on the phone (design onphone-polishing): it is added from "Add", shows the model, its download and its state, and
 * stays on the phone, so it also works under On this phone only. Remove fillers only needs no step.
 */
@Composable internal fun PolishFlowScreen(c: Context, revision: Int, entries: List<TranscriptEntry>, navigate: (String) -> Unit) {
    var version by remember { mutableIntStateOf(0) }
    val flow = remember(revision, version) { PolishFlows.load(c) }
    val connections = remember(revision, version) { Connections.all(c) }
    val cloudAllowed = remember(revision, version) { SpeechFlows.load(c).cloudAllowed }
    val fillersOnly = remember(revision, version) { PolishStyles.read(c).id == PolishStyles.FILLERS }
    val phoneOnly by PhoneOnly.state.collectAsState()
    var message by remember { mutableStateOf("") }
    // Saved, so the add flow and its connection editor reopen if Android closes the app while a browser panel is in front.
    var adding by rememberSaveable { mutableStateOf(false) }
    var picking by remember { mutableStateOf<Connection?>(null) }
    var pickedFresh by remember { mutableStateOf(false) }
    var joining by remember { mutableStateOf<StepDraft?>(null) }
    var editing by remember { mutableStateOf<FlowStep?>(null) }
    var detailsId by remember { mutableStateOf<String?>(null) }
    val downloads by LocalPolishDownloads.states.collectAsState()
    // The files are read when a download ends or something changes, not on every progress tick.
    val settled = downloads.mapValues { it.value !is DownloadState.Downloading }
    val phone = remember(revision, version, settled) { PhoneModelInfo.read(c) }
    val phoneDownload = phone.model?.let { downloads[it.id] }
    val phoneState = phoneModelState(phone.device, phone.model, phone.ready, phone.partialBytes, phoneDownload)
    var addingPhone by remember { mutableStateOf(false) }
    var meteredAsk by remember { mutableStateOf(false) }
    val rows = flow.steps.map { step ->
        if (step.isPhone) {
            val (status, problem) = phoneStatusLabel(c, phoneState)
            return@map FlowRowModel(c.getString(R.string.phone_this_phone), LocalPolishModels.find(step.model)?.displayName ?: c.getString(R.string.phone_model_automatic), status, problem, c.getString(R.string.phone_step_note), step.enabled, false)
        }
        val connection = connections.firstOrNull { it.id == step.target }
        val name = connection?.let(::polishStepName) ?: c.getString(R.string.flowscr_removed_connection)
        val (status, problem) = polishStepStatus(
            c, step, connection, connection?.let { SecureKeyStorage.profileApiKey(c, it.id) }.orEmpty(), cloudAllowed,
            lastPolishFailureFor(step.target, entries, step.model.ifBlank { null }), phoneOnly,
        )
        val paired = connection?.kind == ConnectionKind.PAIRED
        FlowRowModel(name, if (paired) "" else step.model, status, problem, if (paired) c.getString(R.string.polishscr_paired_note) else null, step.enabled, step.held || (step.enabled && step.addedAt <= 0L))
    }
    val waiting = connections.filter { it.supports(Task.POLISH) && flow.steps.none { s -> s.target == it.id } }
    val recent = entries.filter { it.polishSteps.isNotEmpty() }.sortedByDescending { it.createdAt }.take(5)

    fun startDownload() {
        val model = phone.model ?: return
        startPhoneModelDownload(c, model)?.let { message = it }
    }

    fun change(next: PolishFlow) {
        runCatching { PolishFlows.save(c, next) }
            .onSuccess { message = String(); version++ }
            .onFailure { message = it.message ?: c.getString(R.string.flowscr_err_check); version++ }
    }

    SettingsColumn {
        // Adding a step (cloud or phone) never switches polishing on by itself, so say it plainly and offer the switch when steps wait on it.
        if (!flow.enabled && flow.steps.any { it.enabled }) {
            InlineStatus(stringResource(R.string.phone_polishing_off), kind = StatusKind.Problem)
            ListRow(
                stringResource(R.string.phone_polishing_turn_on), Modifier.semantics { testTag = "turn-on-polishing" },
                onClick = { message = setPolishing(c, true); version++ },
                divider = false,
            )
        }
        if (phoneOnly) {
            Text(
                stringResource(R.string.polish_flow_phone_only_note),
                Modifier.semantics { testTag = "polish-phone-only-note" },
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (fillersOnly) {
            Text(
                c.getString(R.string.polishscr_fillers_only),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        Section(c.getString(R.string.flowscr_your_flow), style = GroupStyle.Primary) {
            Text(
                c.getString(R.string.polishscr_flow_intro),
                Modifier.padding(vertical = Spacing.s12), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (rows.isEmpty()) {
                Text(
                    c.getString(R.string.polishscr_no_steps),
                    Modifier.padding(bottom = Spacing.s12), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            rows.forEachIndexed { i, row ->
                val step = flow.steps[i]
                val connection = connections.firstOrNull { it.id == step.target }
                FlowStepRow(
                    i, rows.size, row, divider = i < rows.lastIndex,
                    onToggle = { change(flow.withEnabled(i, it)) },
                    onMove = { by -> change(flow.moved(i, i + by)) },
                    onRemove = { change(flow.without(i)) },
                    onHeld = { connection?.let { joining = StepDraft(it, step.model) } },
                    onOpen = if (step.isPhone) ({ navigate(Routes.MODELS) }) else if (connection != null && connection.kind != ConnectionKind.PAIRED) ({ editing = step }) else null,
                )
            }
            InlineStatus(message, Modifier.padding(top = Spacing.s12), kind = StatusKind.Problem)
        }

        if (phone.model != null && (flow.steps.any { it.isPhone } || phone.ready || phoneDownload is DownloadState.Downloading)) {
            PhoneModelSection(
                c, phone, phoneDownload,
                onDownload = { if (isMetered(c)) meteredAsk = true else startDownload() },
                onCancel = { phone.model?.let { LocalPolishDownloads.cancel(it.id, c) } },
                onChanged = { version++ },
            )
        }

        Section(c.getString(R.string.flowscr_add_section), style = GroupStyle.Primary) {
            ListRow(c.getString(R.string.polishscr_add_step), leadingIcon = Icons.Rounded.Add, onClick = { adding = true }, divider = waiting.isNotEmpty() || flow.steps.none { it.isPhone })
            if (flow.steps.none { it.isPhone }) {
                ListRow(
                    stringResource(R.string.phone_this_phone), Modifier.semantics { testTag = "add-phone-step" },
                    supporting = when (val st = phoneState) {
                        is PhoneModelState.Unavailable -> phoneUnavailableReason(c, st)
                        PhoneModelState.Ready -> stringResource(R.string.phone_add_supporting_ready, phone.model?.displayName.orEmpty())
                        else -> stringResource(R.string.phone_add_supporting, phone.model?.displayName.orEmpty(), sizeText(c, phone.model?.bytes ?: 0L))
                    },
                    leadingIcon = Icons.Rounded.PhoneAndroid, supportingMaxLines = Int.MAX_VALUE, onClick = { addingPhone = true }, divider = waiting.isNotEmpty(),
                )
            }
            waiting.forEachIndexed { i, connection ->
                ListRow(connection.name, supporting = c.getString(R.string.flowscr_waiting_supporting), divider = i < waiting.lastIndex, onClick = { picking = connection; pickedFresh = false })
            }
        }

        Section(c.getString(R.string.polishscr_recent_section), style = GroupStyle.Primary) {
            if (recent.isEmpty()) {
                Text(
                    c.getString(R.string.polishscr_recent_empty), Modifier.padding(vertical = Spacing.s12),
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            recent.forEachIndexed { i, entry ->
                ListRow(
                    polishTraceLine(c, entry), Modifier.semantics { testTag = "breakdown-row-$i" }, divider = i < recent.lastIndex, titleMaxLines = 2,
                    onClick = { detailsId = entry.id }, onClickLabel = c.getString(R.string.flowscr_show_time_cost), trailing = { BreakdownArrow() },
                )
            }
        }

        LearnMoreSettings(c.getString(R.string.polishscr_learn_more))
    }

    if (addingPhone) AddPhoneStepDialog(
        c, phone, onClose = { addingPhone = false },
        onAdd = { download ->
            addingPhone = false
            change(flow.copy(steps = flow.steps + FlowStep(PHONE_TARGET, addedAt = System.currentTimeMillis(), id = "phone-polish")))
            if (download) startDownload()
        },
    )
    if (meteredAsk) PhoneMeteredDialog(c, phone.model?.bytes ?: 0L, onDismiss = { meteredAsk = false }, onConfirm = { meteredAsk = false; startDownload() })

    entries.firstOrNull { it.id == detailsId }?.let { entry ->
        DictationBreakdownSheet(c, entry, onOpenNote = { detailsId = null; navigate(Routes.note(entry.id)) }, onClose = { detailsId = null })
    }
    if (adding) AddPolishStep(c, onPicked = { picking = it; pickedFresh = true; adding = false }, onClose = { adding = false })
    picking?.let { connection ->
        ModelStepDialog(
            c, connection, Task.POLISH, c.getString(R.string.flowscr_model_choose, connection.name), defaultModel(connection, Task.POLISH), null, c.getString(R.string.flowscr_next),
            onDismiss = { picking = null },
            onConfirm = { model, _ -> joining = StepDraft(connection, model, justSaved = pickedFresh); picking = null },
        )
    }
    joining?.let { draft -> AddToPolishFlowDialog(c, draft.connection, draft.model, savedNow = draft.justSaved) { joining = null; version++ } }
    editing?.let { step ->
        val connection = connections.firstOrNull { it.id == step.target }
        if (connection == null) editing = null
        else ModelStepDialog(
            c, connection, Task.POLISH, connection.name, step.model, null, c.getString(R.string.flowscr_save),
            onDismiss = { editing = null },
            onConfirm = { model, _ ->
                runCatching { PolishFlows.updateStep(c, step.id, model) }
                    .onSuccess { message = String(); editing = null; version++ }
                    .onFailure { message = it.message ?: c.getString(R.string.flowscr_err_save_step); editing = null; version++ }
            },
        )
    }
}

/** "Add a step": pick an existing connection that can polish, or a new one (preset, then the connection editor). [onPicked] hands it on for the model choice and consent. */
@Composable internal fun AddPolishStep(c: Context, onPicked: (Connection) -> Unit, onClose: () -> Unit) {
    val existing = remember { Connections.all(c).filter { it.supports(Task.POLISH) } }
    var presetPicker by rememberSaveable { mutableStateOf(existing.isEmpty()) }
    // Only the preset title is saved (never a key), so the open editor comes back after the app was closed.
    var presetTitle by rememberSaveable { mutableStateOf<String?>(null) }
    val presets = offeredPresets.filter { it.kind.text }
    val preset = presets.firstOrNull { it.title == presetTitle }
    when {
        preset != null -> ConnectionEditor(c, null, preset, save = { connection, _ -> onPicked(connection) }, close = onClose)
        presetPicker -> ChoiceListDialog(c.getString(R.string.flowscr_new_connection), presets.mapIndexed { i, p -> i.toString() to p.title }, "", { presetTitle = presets[it.toInt()].title },
            { if (presetTitle == null) onClose() }, plain = true,
        )
        else -> ChoiceListDialog(
            c.getString(R.string.polishscr_add_connection_title), existing.map { it.id to it.name } + (NEW_POLISH_CONNECTION to c.getString(R.string.flowscr_new_connection_more)), "",
            { id -> if (id == NEW_POLISH_CONNECTION) presetPicker = true else existing.firstOrNull { it.id == id }?.let(onPicked) },
            { if (!presetPicker) onClose() }, plain = true,
        )
    }
}

private const val NEW_POLISH_CONNECTION = "new-connection"

/** The consent sheet (ADR-002 section 8, for polishing). Nothing joins the flow, and no held step is released, without the primary tap. */
@Composable internal fun AddToPolishFlowDialog(
    c: Context, connection: Connection, model: String, savedNow: Boolean = true,
    simple: Boolean = false, onFailed: (() -> Unit)? = null, onConfirm: () -> Unit = {}, onDone: () -> Unit,
) {
    val step = remember(connection.id, model) {
        PolishFlows.load(c).steps.let { steps -> steps.indexOfFirst { it.target == connection.id && it.model == model && it.held }.takeIf { it >= 0 }?.plus(1) ?: (steps.count { !(it.target == connection.id && it.model == model) } + 1) }
    }
    // A step is "above" when it is on, not held and sits before this one (a new step goes last).
    val stepAbove = remember(connection.id, model) {
        val steps = PolishFlows.load(c).steps
        val own = steps.indexOfFirst { it.target == connection.id && it.model == model && it.held }
        val before = if (own >= 0) steps.take(own) else steps.filterNot { it.target == connection.id && it.model == model }
        // Only a step that may run counts: one the person never agreed to is not above anything.
        before.any { it.active && (it.isPhone || it.addedAt > 0) }
    }
    var error by remember { mutableStateOf("") }
    EditorialDialog(
        if (simple) c.getString(R.string.polish_use_title, connection.name) else c.getString(R.string.polishscr_join_title, connection.name, step),
        onDismiss = onDone,
        confirmText = c.getString(if (simple) R.string.polish_use_confirm else R.string.flowscr_join_confirm),
        dismissText = c.getString(if (simple || !savedNow) R.string.flowscr_join_dismiss_not_now else R.string.flowscr_join_dismiss_saved),
        onConfirm = {
            runCatching { PolishFlows.addToFlow(c, connection.id, model) }.onSuccess { onConfirm(); onDone() }.onFailure { if (onFailed != null) { onFailed(); onDone() } else error = it.message ?: c.getString(R.string.flowscr_err_add) }
        },
    ) {
        DialogText(polishConsentText(c, connection.name, connectionHost(connection.baseUrl), if (simple) false else stepAbove))
        DataUse.chip(c, connection, words = true, simple = simple)?.let { chip ->
            Surface(
                shape = MaterialTheme.shapes.small, color = MaterialTheme.colorScheme.surfaceContainerHigh,
                modifier = Modifier.border(1.dp, MaterialTheme.colorScheme.outline, MaterialTheme.shapes.small),
            ) { Text(chip, Modifier.padding(horizontal = Spacing.s12, vertical = Spacing.s8), style = MaterialTheme.typography.labelLarge) }
        }
        InlineStatus(error, kind = StatusKind.Problem)
    }
}

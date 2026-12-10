package dev.sudharsana.babbleflow


import androidx.compose.foundation.layout.RowScope

import androidx.compose.foundation.layout.BoxWithConstraints

import android.content.Context
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.border
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.DragHandle
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import dev.sudharsana.babbleflow.ui.components.ChoiceListDialog
import dev.sudharsana.babbleflow.ui.components.DialogText
import dev.sudharsana.babbleflow.ui.components.EditorialDialog
import dev.sudharsana.babbleflow.ui.components.GroupStyle
import dev.sudharsana.babbleflow.ui.components.InlineStatus
import dev.sudharsana.babbleflow.ui.components.LearnMoreSettings
import dev.sudharsana.babbleflow.ui.components.ListRow
import dev.sudharsana.babbleflow.ui.components.Section
import dev.sudharsana.babbleflow.ui.components.SettingsColumn
import dev.sudharsana.babbleflow.ui.components.StatusKind
import dev.sudharsana.babbleflow.ui.components.StepMarker
import dev.sudharsana.babbleflow.ui.components.SwitchRow
import dev.sudharsana.babbleflow.ui.theme.BabbleScribe
import dev.sudharsana.babbleflow.ui.theme.Spacing
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.text.DateFormat
import java.util.Date
import kotlin.math.roundToInt

/** What the Flow screen knows about one step, resolved once so the row stays dumb. */
internal data class FlowRowModel(val name: String, val model: String, val status: String, val problem: Boolean, val note: String?, val enabled: Boolean, val held: Boolean = false,
    /** Whether a cloud speech step sits out private takes; null when the choice does not apply (phone and polishing steps). */
    val skipPrivate: Boolean? = null,
)

/**
 * One status word per step, from data the app already holds. [lastFailure] is the failure kind this step hit the last
 * time a dictation tried it, so it says "last time" rather than claiming a live state.
 */
internal fun stepStatus(
    c: Context, step: FlowStep, profile: ProviderProfile?, key: String, cloudAllowed: Boolean, phoneReady: Boolean, lastFailure: String? = null,
    phoneOnly: Boolean = false,
    /** False on a device the on phone engine cannot run on (x86_64): the This phone step says so instead of "No model yet". */
    phoneSupported: Boolean = NativeEngine.abiSupported(),
): Pair<String, Boolean> {
    if (!step.enabled) return c.getString(R.string.flowscr_status_off) to false
    if (step.held) return c.getString(R.string.flowscr_status_needs_ok) to true
    // On this phone only skips every step that is not this phone, whatever its address.
    if (phoneOnly && !step.isPhone) return c.getString(R.string.flowscr_status_skipped_phone_only) to false
    if (step.isPhone && !phoneSupported) return c.getString(R.string.phone_speech_unsupported_short) to true
    if (step.isPhone) return if (phoneReady) c.getString(R.string.flowscr_status_ready) to false else c.getString(R.string.flowscr_status_no_model) to true
    if (profile == null) return c.getString(R.string.flowscr_status_removed) to true
    if (key.isBlank() && !profile.allowNoKey) return c.getString(R.string.flowscr_status_key_missing) to true
    if (runCatching { profile.validate(key) }.isFailure) return c.getString(R.string.flowscr_status_needs_setup) to true
    if (!cloudAllowed && !profile.isPrivateStep()) return c.getString(R.string.flowscr_status_skipped_private) to false
    return when (lastFailure) {
        "OFFLINE" -> c.getString(R.string.flowscr_status_unreachable) to true
        "KEY_REJECTED" -> c.getString(R.string.flowscr_status_key_rejected) to true
        "QUOTA_EXHAUSTED" -> c.getString(R.string.flowscr_status_used_up) to true
        else -> c.getString(R.string.flowscr_status_ready) to false
    }
}

/**
 * The failure kind of the newest dictation that tried [name] and did not succeed, or null when the newest try worked or none exists.
 * A connection can hold several steps, so [model] narrows the rows to the step being asked about.
 */
internal fun lastFailureFor(name: String, entries: List<TranscriptEntry>, model: String? = null, shared: List<ShareStepFailures.Entry> = ShareStepFailures.all()): String? {
    var seenAt = Long.MIN_VALUE
    var failure: String? = null
    for (entry in entries.sortedByDescending { it.createdAt }) {
        val rows = entry.speechSteps.filter { it.profile == name && (model == null || it.model == model) && it.outcome != SpeechStepRow.SKIPPED }
        if (rows.isEmpty()) continue
        seenAt = entry.createdAt
        failure = rows.lastOrNull { it.outcome == SpeechStepRow.FAILED }?.takeIf { rows.last().outcome == SpeechStepRow.FAILED }?.failure
        break
    }
    // A shared file that failed on this step after the newest dictation that tried it (W-013): the flow says why, as it does after a dictation.
    val sharedFailure = shared.filter { it.profile == name && (model == null || it.model == model) && it.at > seenAt }.maxByOrNull { it.at }
    return sharedFailure?.kind ?: failure
}

/** One line for "Recent dictations": who handled it, and who had trouble first. Never the transcript. */
internal fun traceLine(c: Context, entry: TranscriptEntry): String {
    val time = DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(entry.createdAt))
    val done = entry.speechSteps.filter { it.outcome == SpeechStepRow.OK }.map { it.profile }.distinct()
    val trouble = entry.speechSteps.filter { it.outcome == SpeechStepRow.FAILED }.map { it.profile }.distinct().filter { it !in done }
    val what = when {
        done.isEmpty() -> c.getString(R.string.flowscr_trace_none)
        trouble.isEmpty() -> done.joinToString(", ")
        else -> c.getString(R.string.flowscr_trace_trouble, trouble.joinToString(", "), done.joinToString(", "))
    }
    return "$time · $what"
}

/** Where a provider says it may use audio. Seed list: confirm each entry against the provider's current terms before relying on it. */
internal object DataUse {
    /**
     * Keep this table small and recheck it against each provider's current terms before relying on it.
     * TRAINS: hosts that use audio to improve models on free plans. DEPENDS: routers whose answer depends on the upstream model.
     */
    private val TRAINS = setOf("generativelanguage.googleapis.com")
    private val DEPENDS = setOf("openrouter.ai")
    /** Sarvam's privacy policy: content is used to improve its models unless the user opts out in account settings, or by writing to Sarvam. */
    private const val SARVAM_HOST = SarvamSpeechEngine.HOST
    /** Deepgram keeps requests for model improvement by default. Every BabbleScribe request opts out (`mip_opt_out=true`), after which Deepgram keeps no audio or text. */
    private val DEEPGRAM_HOSTS = DeepgramSpeechEngine.HOSTS
    private val PRESET_HOSTS: Set<String> by lazy {
        CONNECTION_PRESETS.filter { it.kind.speech }.mapNotNull { it.baseUrl.toHttpUrlOrNull()?.host }.toSet()
    }

    private val TEXT_PRESET_HOSTS: Set<String> by lazy {
        CONNECTION_PRESETS.mapNotNull { it.baseUrl.toHttpUrlOrNull()?.host }.toSet()
    }

    /** [words] is true when the connection receives text (polishing) rather than audio. */
    fun chip(c: Context, connection: Connection, words: Boolean = false): String? = chipRes(connection, words)?.let { c.getString(it) }

    @androidx.annotation.StringRes fun chipRes(connection: Connection, words: Boolean = false): Int? {
        val host = connection.baseUrl.trim().toHttpUrlOrNull()?.host.orEmpty()
        return when {
            connection.isPrivate() -> null
            host in TRAINS -> if (words) R.string.flowscr_chip_google_words else R.string.flowscr_chip_google_audio
            host == SARVAM_HOST -> if (words) null else R.string.flowscr_chip_sarvam
            host in DEEPGRAM_HOSTS && connection.kind == ConnectionKind.DEEPGRAM -> if (words) null else R.string.flowscr_chip_deepgram
            host in DEPENDS -> R.string.flowscr_chip_depends
            host in (if (words) TEXT_PRESET_HOSTS else PRESET_HOSTS) -> null
            else -> R.string.flowscr_chip_unknown
        }
    }
}

/** A step that is about to join the flow: the connection, the model chosen for it and its language. [justSaved] is true when the connection was created a moment ago, so declining still keeps something. */
internal data class StepDraft(val connection: Connection, val model: String, val language: String = "auto", val justSaved: Boolean = false)

@Composable internal fun FlowScreen(
    c: Context, revision: Int, entries: List<TranscriptEntry>, navigate: (String) -> Unit,
    phoneAvailable: Boolean = remember { SpeechFlows.phoneModelAvailable(c) },
) {
    var version by remember { mutableIntStateOf(0) }
    val flow = remember(revision, version) { SpeechFlows.load(c) }
    val connections = remember(revision, version) { Connections.all(c) }
    var message by remember { mutableStateOf("") }
    var switchMessage by remember { mutableStateOf("") }
    // Saved, so the add flow and its connection editor reopen if Android closes the app while a browser panel is in front.
    var adding by rememberSaveable { mutableStateOf(false) }
    var picking by remember { mutableStateOf<Connection?>(null) }
    var pickedFresh by remember { mutableStateOf(false) }
    var joining by remember { mutableStateOf<StepDraft?>(null) }
    var editing by remember { mutableStateOf<FlowStep?>(null) }
    var detailsId by remember { mutableStateOf<String?>(null) }
    val phoneOnly by PhoneOnly.state.collectAsState()
    val effective = withLastResort(flow, phoneAvailable)
    val rows = flow.steps.map { step ->
        val connection = connections.firstOrNull { it.id == step.target }
        val profile = connection?.takeIf { it.supports(Task.SPEECH) }?.let { speechProfile(it, step) }
        val name = if (step.isPhone) c.getString(R.string.flowscr_this_phone) else connection?.name ?: c.getString(R.string.flowscr_removed_connection)
        val (status, problem) = stepStatus(
            c, step, profile, connection?.let { SecureKeyStorage.profileApiKey(c, it.id) }.orEmpty(), flow.cloudAllowed, phoneAvailable,
            lastFailureFor(name, entries, profile?.model), phoneOnly,
        )
        val model = if (step.isPhone) c.appPrefs().getString("model_name", "").orEmpty().let { archive -> MODEL_CATALOG.firstOrNull { it.archive == archive }?.name?.substringBefore(" (").orEmpty() } else profile?.model.orEmpty()
        FlowRowModel(name, model, status, problem, if (connection?.id == PAIRED_SERVER_ID) c.getString(R.string.flowscr_paired_note) else null, step.enabled, step.held,
            skipPrivate = if (step.isPhone) null else step.skipInPrivate)
    }
    val waiting = connections.filter { it.supports(Task.SPEECH) && flow.steps.none { s -> s.target == it.id } }
    val addPhoneRow = phoneAvailable && flow.steps.none { it.isPhone }
    val recent = entries.filter { it.speechSteps.isNotEmpty() }.sortedByDescending { it.createdAt }.take(5)

    fun change(next: SpeechFlow) {
        runCatching { SpeechFlows.save(c, next) }
            .onSuccess { message = String(); version++ }
            .onFailure { message = it.message ?: c.getString(R.string.flowscr_err_check); version++ }
    }

    SettingsColumn {
        Column {
            SwitchRow(
                c.getString(R.string.flowscr_phone_only_title), c.getString(R.string.flowscr_phone_only_body),
                !flow.cloudAllowed, { phoneOnlyOn ->
                    switchMessage = if (SpeechFlows.setCloudAllowed(c, !phoneOnlyOn)) String() else c.getString(R.string.l10n_fin_c_bk_save_change)
                    version++
                }, divider = false,
            )
            InlineStatus(switchMessage, kind = StatusKind.Problem)
            Text(
                if (phoneOnly) c.getString(R.string.flowscr_phone_only_override, c.getString(R.string.tdy_relationship))
                else c.getString(R.string.tdy_relationship),
                Modifier.padding(top = Spacing.s8).semantics { testTag = "flow-phone-only-note" },
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                c.getString(R.string.flowscr_https_note),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        Section(c.getString(R.string.flowscr_your_flow), style = GroupStyle.Primary) {
            Text(
                c.getString(R.string.flowscr_flow_intro),
                Modifier.padding(vertical = Spacing.s12), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            val lastResort = effective.steps.size > flow.steps.size
            rows.forEachIndexed { i, row ->
                val step = flow.steps[i]
                val connection = connections.firstOrNull { it.id == step.target }
                FlowStepRow(
                    i, rows.size, row, divider = lastResort || i < rows.lastIndex,
                    onToggle = { change(flow.withEnabled(i, it)) },
                    onMove = { by -> change(flow.moved(i, i + by)) },
                    onRemove = { change(flow.without(i)) },
                    onHeld = { connection?.let { joining = StepDraft(it, step.model, step.language) } },
                    onOpen = if (step.isPhone) ({ navigate(Routes.MODELS) }) else if (connection != null) ({ editing = step }) else null,
                    onSkipPrivate = if (step.isPhone) null else ({ on -> change(flow.withSkipInPrivate(i, on)) }),
                )
            }
            if (lastResort) {
                ListRow(
                    c.getString(R.string.flowscr_last_resort_title, rows.size + 1), supporting = c.getString(R.string.flowscr_last_resort_supporting), divider = false,
                    modifier = Modifier.semantics { contentDescription = c.getString(R.string.flowscr_last_resort_desc) },
                )
            }
            InlineStatus(message, Modifier.padding(top = Spacing.s12), kind = StatusKind.Problem)
        }

        Section(c.getString(R.string.flowscr_add_section), style = GroupStyle.Primary) {
            ListRow(c.getString(R.string.flowscr_add_connection), leadingIcon = Icons.Rounded.Add, onClick = { adding = true }, divider = waiting.isNotEmpty() || addPhoneRow)
            // A stored This phone step can be moved, so it can be put above a cloud step. Without one the virtual last-resort row stays last.
            if (addPhoneRow) {
                ListRow(
                    c.getString(R.string.flowscr_this_phone), Modifier.semantics { testTag = "add-phone-speech-step" },
                    supporting = c.getString(R.string.flowscr_add_phone_supporting),
                    leadingIcon = Icons.Rounded.PhoneAndroid, onClick = { runCatching { SpeechFlows.usePhone(c) }.onFailure { message = it.message ?: c.getString(R.string.flowscr_err_add) }; version++ },
                    divider = waiting.isNotEmpty(),
                )
            }
            waiting.forEachIndexed { i, connection ->
                ListRow(
                    connection.name, supporting = c.getString(R.string.flowscr_waiting_supporting), divider = i < waiting.lastIndex,
                    onClick = { picking = connection; pickedFresh = false },
                )
            }
        }

        Section(c.getString(R.string.flowscr_recent_section), style = GroupStyle.Primary) {
            if (recent.isEmpty()) {
                Text(
                    c.getString(R.string.flowscr_recent_empty), Modifier.padding(vertical = Spacing.s12),
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            recent.forEachIndexed { i, entry ->
                ListRow(
                    traceLine(c, entry), Modifier.semantics { testTag = "breakdown-row-$i" }, divider = i < recent.lastIndex, titleMaxLines = 2,
                    onClick = { detailsId = entry.id }, onClickLabel = c.getString(R.string.flowscr_show_time_cost), trailing = { BreakdownArrow() },
                )
            }
        }

        LearnMoreSettings(c.getString(R.string.flowscr_learn_more))
    }

    entries.firstOrNull { it.id == detailsId }?.let { entry ->
        DictationBreakdownSheet(c, entry, onOpenNote = { detailsId = null; navigate(Routes.note(entry.id)) }, onClose = { detailsId = null })
    }
    if (adding) AddSpeechStep(c, onPicked = { picking = it; pickedFresh = true; adding = false }, onClose = { adding = false })
    picking?.let { connection ->
        ModelStepDialog(
            c, connection, Task.SPEECH, c.getString(R.string.flowscr_model_choose, connection.name), defaultModel(connection, Task.SPEECH), "auto", c.getString(R.string.flowscr_next),
            onDismiss = { picking = null },
            onConfirm = { model, language -> joining = StepDraft(connection, model, language, pickedFresh); picking = null },
        )
    }
    joining?.let { draft -> AddToFlowDialog(c, draft.connection, draft.model, draft.language, savedNow = draft.justSaved) { joining = null; version++ } }
    editing?.let { step ->
        val connection = connections.firstOrNull { it.id == step.target }
        if (connection == null) editing = null
        else ModelStepDialog(
            c, connection, Task.SPEECH, connection.name, step.model, step.language, c.getString(R.string.flowscr_save),
            onDismiss = { editing = null },
            onConfirm = { model, language ->
                runCatching { SpeechFlows.updateStep(c, step.id, model, language) }
                    .onSuccess { message = String(); editing = null; version++ }
                    .onFailure { message = it.message ?: c.getString(R.string.flowscr_err_save_step); editing = null; version++ }
            },
        )
    }
}

/**
 * A compact status pill for one flow step. The words carry the meaning; the tint only backs them up, so a problem reads as a problem in
 * greyscale too (the text names it). The pill hugs its words and wraps them at large text sizes instead of clipping.
 */
@Composable internal fun StatusPill(text: String, problem: Boolean, modifier: Modifier = Modifier) {
    val scheme = MaterialTheme.colorScheme
    Box(
        modifier.clip(CircleShape).background(if (problem) scheme.errorContainer else scheme.surfaceContainerHigh)
            .padding(horizontal = Spacing.s8, vertical = 2.dp),
    ) {
        Text(text, style = MaterialTheme.typography.labelSmall, color = if (problem) scheme.onErrorContainer else scheme.onSurfaceVariant)
    }
}

/**
 * One step of the speech flow. The number sits in the same ring that leads a [dev.sudharsana.babbleflow.ui.components.SetupStep], and a
 * decorative line joins it to the rings of the steps above and below, ending at each ring's edge so it never shows through. The line is hidden
 * from screen readers; the order is already spoken.
 */
@Composable internal fun FlowStepRow(
    index: Int, count: Int, row: FlowRowModel, divider: Boolean,
    onToggle: (Boolean) -> Unit, onMove: (Int) -> Unit, onRemove: () -> Unit, onHeld: () -> Unit, onOpen: (() -> Unit)? = null, onSkipPrivate: ((Boolean) -> Unit)? = null,
) {
    val hairline = BabbleScribe.colors.hairline
    val line = MaterialTheme.colorScheme.outlineVariant
    val moveUpText = stringResource(R.string.flowscr_move_up)
    val moveDownText = stringResource(R.string.flowscr_move_down)
    val removeFromFlowText = stringResource(R.string.flowscr_remove_from_flow)
    val reviewLabel = stringResource(R.string.flowscr_review_row, row.name)
    val changeModelLabel = stringResource(R.string.flowscr_change_model_of, row.name)
    val inFlowText = stringResource(R.string.flowscr_in_flow_switch, row.name)
    // The ring's centre in the row's own coordinates, found after layout because the ring sits in a nested row.
    val coordinates = remember { arrayOfNulls<androidx.compose.ui.layout.LayoutCoordinates>(2) }
    var ring by remember { mutableStateOf<Offset?>(null) }
    fun locate() {
        val rowBox = coordinates[0]; val marker = coordinates[1]
        if (rowBox != null && marker != null && rowBox.isAttached && marker.isAttached) {
            ring = rowBox.localPositionOf(marker, Offset(marker.size.width / 2f, marker.size.height / 2f))
        }
    }
    var menu by remember { mutableStateOf(false) }
    var dragY by remember { mutableFloatStateOf(0f) }
    var height by remember { mutableFloatStateOf(1f) }
    val move by rememberUpdatedState(onMove)
    val rowModifier = Modifier.fillMaxWidth()
            .onSizeChanged { height = it.height.toFloat().coerceAtLeast(1f) }
            .zIndex(if (dragY != 0f) 1f else 0f).graphicsLayer { translationY = dragY }
            .onGloballyPositioned { coordinates[0] = it; locate() }
            .drawBehind {
                val centre = ring
                if (centre != null) {
                    val reach = 16.dp.toPx()
                    if (index > 0) drawLine(line, Offset(centre.x, 0f), Offset(centre.x, centre.y - reach), 1.dp.toPx())
                    if (index < count - 1) drawLine(line, Offset(centre.x, centre.y + reach), Offset(centre.x, size.height), 1.dp.toPx())
                }
            }
            .drawBehind { if (divider) drawLine(hairline, Offset(0f, size.height - 0.5f), Offset(size.width, size.height - 0.5f), 1.dp.toPx()) }
            .then(
                if (row.held) Modifier.clickable(onClickLabel = reviewLabel, onClick = onHeld)
                else if (onOpen != null) Modifier.clickable(onClickLabel = changeModelLabel, onClick = onOpen) else Modifier,
            )
            .heightIn(min = 72.dp).padding(vertical = Spacing.s12)
            .semantics {
                customActions = buildList {
                    if (index > 0) add(CustomAccessibilityAction(moveUpText) { onMove(-1); true })
                    if (index < count - 1) add(CustomAccessibilityAction(moveDownText) { onMove(1); true })
                    add(CustomAccessibilityAction(removeFromFlowText) { onRemove(); true })
                }
            }
    val labels: @Composable RowScope.() -> Unit = {
        // Touch only: TalkBack users have the custom actions and the menu, so the handle stays out of the semantics tree.
        Icon(
            Icons.Rounded.DragHandle, null,
            Modifier.size(32.dp).padding(4.dp).clearAndSetSemantics { testTag = "flow-handle-$index" }.pointerInput(count) {
                detectDragGestures(
                    onDragStart = { dragY = 0f },
                    onDrag = { change, amount -> change.consume(); dragY += amount.y },
                    onDragEnd = { val by = (dragY / height).roundToInt(); dragY = 0f; if (by != 0) move(by) },
                    onDragCancel = { dragY = 0f },
                )
            },
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        StepMarker(index + 1, done = false, Modifier.semantics { testTag = "flow-marker-$index" }.onGloballyPositioned { coordinates[1] = it; locate() })
        Column(Modifier.weight(1f)) {
            Text(row.name, style = MaterialTheme.typography.bodyLarge)
            if (row.model.isNotBlank()) Text(row.model, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            row.note?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            if (row.skipPrivate == true) Text(stringResource(R.string.flowscr_skipped_private_note), Modifier.semantics { testTag = "flow-skip-private-$index" }, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            StatusPill(row.status, row.problem, Modifier.padding(top = Spacing.s4).semantics { testTag = "flow-status-$index" })
        }
    }
    val controls: @Composable RowScope.() -> Unit = {
        Switch(
            row.enabled, onToggle, Modifier.semantics { contentDescription = inFlowText },
            colors = SwitchDefaults.colors(
                checkedTrackColor = MaterialTheme.colorScheme.primary,
                checkedThumbColor = MaterialTheme.colorScheme.onPrimary,
                uncheckedTrackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                uncheckedThumbColor = MaterialTheme.colorScheme.onSurfaceVariant,
                uncheckedBorderColor = MaterialTheme.colorScheme.outline,
            ),
        )
        Box {
            IconButton({ menu = true }) { Icon(Icons.Rounded.MoreVert, stringResource(R.string.flowscr_more_for, row.name)) }
            DropdownMenu(menu, { menu = false }) {
                DropdownMenuItem({ Text(moveUpText) }, { menu = false; onMove(-1) }, enabled = index > 0)
                DropdownMenuItem({ Text(moveDownText) }, { menu = false; onMove(1) }, enabled = index < count - 1)
                if (onSkipPrivate != null && row.skipPrivate != null) DropdownMenuItem(
                    { Text(stringResource(if (row.skipPrivate) R.string.flowscr_use_for_private else R.string.flowscr_skip_for_private)) }, { menu = false; onSkipPrivate(!row.skipPrivate) },
                )
                DropdownMenuItem({ Text(stringResource(R.string.flowscr_remove)) }, { menu = false; onRemove() })
            }
        }
    }
    BoxWithConstraints(rowModifier) {
        if (maxWidth < 300.dp || androidx.compose.ui.platform.LocalDensity.current.fontScale > 1.3f) {
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.s8)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Spacing.s12), content = labels)
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.End, content = controls)
            }
        } else Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Spacing.s12)) { labels(); controls() }
    }
}

/**
 * "Add a provider": pick an existing speech connection or a new one (preset, then the connection editor). [onPicked] hands the
 * connection on for the model choice and the consent sheet.
 */
@Composable internal fun AddSpeechStep(c: Context, onPicked: (Connection) -> Unit, onClose: () -> Unit) {
    val existing = remember { Connections.all(c).filter { it.supports(Task.SPEECH) } }
    var presetPicker by rememberSaveable { mutableStateOf(existing.isEmpty()) }
    // Only the preset title is saved (never a key), so the open editor comes back after the app was closed.
    var presetTitle by rememberSaveable { mutableStateOf<String?>(null) }
    val presets = offeredPresets.filter { it.kind.speech }
    val preset = presets.firstOrNull { it.title == presetTitle }
    when {
        preset != null -> ConnectionEditor(c, null, preset, save = { connection, _ ->
            // A pending cloud First Run finishes here too. The caller is already adding the connection to a flow, so nothing more is offered.
            if (connection.supports(Task.SPEECH)) FirstRun.completeSaved(c.appPrefs(), FirstRunChoice.CLOUD)
            onPicked(connection)
        }, close = onClose)
        presetPicker -> ChoiceListDialog(c.getString(R.string.flowscr_new_connection), presets.mapIndexed { i, p -> i.toString() to p.title }, "", { presetTitle = presets[it.toInt()].title },
            // The list also closes itself after a pick; only a dismissal without a pick ends the add flow. Read the saved state here, not a value captured earlier.
            { if (presetTitle == null) onClose() },
            plain = true,
        )
        else -> ChoiceListDialog(
            c.getString(R.string.flowscr_add_speech_connection), existing.map { it.id to it.name } + (NEW_CONNECTION to c.getString(R.string.flowscr_new_connection_more)), "",
            { id -> if (id == NEW_CONNECTION) presetPicker = true else existing.firstOrNull { it.id == id }?.let(onPicked) },
            { if (!presetPicker) onClose() },
            plain = true,
        )
    }
}

private const val NEW_CONNECTION = "new-connection"

/**
 * The consent sentence: a connection on your own network gets no "Their terms apply", since nobody else receives the audio.
 * A step that lands [first] (the first active step of the flow: no step above it is switched on and not held) gets every dictation, so it reads
 * "When you dictate" and not "When the steps above can't take a dictation".
 */
@androidx.annotation.StringRes internal fun joinBodyRes(connection: Connection, first: Boolean): Int = when {
    connection.isPrivate() -> if (first) R.string.flowscr_join_body_first_private else R.string.flowscr_join_body_private
    connection.kind == ConnectionKind.GEMINI -> if (first) R.string.flowscr_join_body_first_gemini else R.string.flowscr_join_body_gemini
    else -> if (first) R.string.flowscr_join_body_first else R.string.flowscr_join_body
}

/** The consent sheet (ADR-002 section 8). Nothing joins the flow without the primary tap. The number is the position the step really gets ([SpeechFlows.joinPosition]). */
@Composable internal fun AddToFlowDialog(c: Context, connection: Connection, model: String, language: String = "auto", savedNow: Boolean = true, onDone: () -> Unit) {
    val step = remember(connection.id, model, language) { SpeechFlows.joinPosition(c, connection.id, model, language) }
    val first = remember(connection.id, model, language) { SpeechFlows.joinsAsFirstActive(c, connection.id, model, language) }
    val skipsPrivate = remember(connection.id, model, language) { SpeechFlows.addedSkipInPrivate(SpeechFlows.load(c), connection, connection.id, model, language) }
    var error by remember { mutableStateOf("") }
    EditorialDialog(
        c.getString(R.string.flowscr_join_title, connection.name, step), onDismiss = onDone,
        confirmText = c.getString(R.string.flowscr_join_confirm), dismissText = c.getString(if (savedNow) R.string.flowscr_join_dismiss_saved else R.string.flowscr_join_dismiss_not_now),
        onConfirm = {
            runCatching { SpeechFlows.addToFlow(c, connection.id, model, language) }.onSuccess { onDone() }.onFailure { error = it.message ?: c.getString(R.string.flowscr_err_add) }
        },
    ) {
        DialogText(c.getString(joinBodyRes(connection, first = first), connection.name, connectionHost(connection.baseUrl)))
        DataUse.chip(c, connection)?.let { chip ->
            Surface(
                shape = MaterialTheme.shapes.small, color = MaterialTheme.colorScheme.surfaceContainerHigh,
                modifier = Modifier.border(1.dp, MaterialTheme.colorScheme.outline, MaterialTheme.shapes.small),
            ) { Text(chip, Modifier.padding(horizontal = Spacing.s12, vertical = Spacing.s8), style = MaterialTheme.typography.labelLarge) }
        }
        if (connection.kind == ConnectionKind.GEMINI) DialogText(
            c.getString(if (skipsPrivate) R.string.flowscr_join_private_skip else R.string.flowscr_join_private_use),
        )
        InlineStatus(error, kind = StatusKind.Problem)
    }
}

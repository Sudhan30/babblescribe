@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package dev.sudharsana.babbleflow

import androidx.compose.foundation.layout.FlowRow

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.res.stringResource
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.getValue
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import dev.sudharsana.babbleflow.ui.components.ChoiceListDialog
import dev.sudharsana.babbleflow.ui.components.DialogText
import dev.sudharsana.babbleflow.ui.components.EditorialDialog
import dev.sudharsana.babbleflow.ui.components.FormField
import dev.sudharsana.babbleflow.ui.components.GroupStyle
import dev.sudharsana.babbleflow.ui.components.InlineStatus
import dev.sudharsana.babbleflow.ui.components.ListRow
import dev.sudharsana.babbleflow.ui.components.PrimaryButton
import dev.sudharsana.babbleflow.ui.components.Section
import dev.sudharsana.babbleflow.ui.components.SectionTone
import dev.sudharsana.babbleflow.ui.components.SecondaryButton
import dev.sudharsana.babbleflow.ui.components.SettingsColumn
import dev.sudharsana.babbleflow.ui.components.StatusKind
import dev.sudharsana.babbleflow.ui.components.TextAction
import dev.sudharsana.babbleflow.ui.theme.Spacing
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

/** Every sentence of the Polishing style screen (ADR-009 section 9), so tests read the same words the screen shows. */
internal object PolishStyleCopy {
    /** Names where the switch is now: Settings, Polishing, Polishing flow. Read from resources so every locale shows it. */
    fun polishingOff(c: Context): String = c.getString(R.string.polish_style_off)
    fun pairedNoPolished(c: Context): String = c.getString(R.string.lo_paired_no_polished)
    fun pairedNoCustom(c: Context): String = c.getString(R.string.lo_paired_no_custom)
    fun customAttention(c: Context): String = c.getString(R.string.lo_custom_attention)
    fun sendsNote(c: Context): String = c.getString(R.string.lo_style_sends_note)
    fun emptyPrompt(c: Context): String = c.getString(R.string.lo_style_empty_prompt)
    fun presetNote(c: Context): String = c.getString(R.string.lo_style_preset_note)
    fun fillersOnPhone(c: Context): String = c.getString(R.string.lo_style_fillers_on_phone)

    fun description(c: Context, id: String): String = c.getString(when (id) {
        PolishStyles.FILLERS -> R.string.lo_style_desc_fillers
        PolishStyles.LIGHT -> R.string.lo_style_desc_light
        PolishStyles.POLISHED -> R.string.lo_style_desc_polished
        else -> R.string.lo_style_desc_custom
    })

    /** The one line shown under the Settings row. */
    fun summary(c: Context, storedId: String, resolved: PolishStyle): String = c.getString(when {
        storedId == PolishStyles.CUSTOM && resolved.id != PolishStyles.CUSTOM -> R.string.settings_polishing_style_custom_attention
        else -> when (resolved.id) {
            PolishStyles.FILLERS -> R.string.settings_polishing_style_fillers
            PolishStyles.POLISHED -> R.string.settings_polishing_style_polished
            PolishStyles.CUSTOM -> R.string.settings_polishing_style_custom
            else -> R.string.settings_polishing_style_light
        }
    })

    fun needsConnection(c: Context, id: String) = c.getString(R.string.lo_style_needs_connection, PolishStyles.displayName(c, id))

    /** Counts are grouped the way the phone's language groups them. */
    private fun grouped(n: Int): String = java.text.NumberFormat.getIntegerInstance(Locale.getDefault()).format(n)

    fun counter(c: Context, text: String) = c.getString(R.string.lo_style_counter, grouped(text.codePointCount(0, text.length)), grouped(CustomPrompt.MAX_CODE_POINTS))

    fun hiddenNotice(c: Context, removed: Int) = c.resources.getQuantityString(R.plurals.lo_style_hidden_removed, removed, removed)

    /** Why [text] cannot be saved, or null when it can. An empty box is not an error, only a prompt to write. */
    fun problem(c: Context, text: String): String? = when (CustomPrompt.problem(CustomPrompt.normalize(text))) {
        null -> null
        CustomPrompt.Problem.EMPTY -> emptyPrompt(c)
        CustomPrompt.Problem.TOO_LONG -> c.getString(R.string.lo_style_too_long, grouped(CustomPrompt.MAX_CODE_POINTS))
        CustomPrompt.Problem.HIDDEN_CHARACTERS -> c.getString(R.string.lo_style_hidden_not_allowed)
        CustomPrompt.Problem.MARKER -> c.getString(R.string.lo_style_marker, CustomPrompt.START_MARKER, CustomPrompt.END_MARKER)
    }

    /**
     * The notices at the top of the screen. [step] is the polishing flow's first usable step. [capability] is the paired server's answer
     * when step 1 is the paired server and it could be read, otherwise null.
     */
    fun statuses(c: Context, flow: PolishFlow, selected: String, storedId: String, resolved: PolishStyle, capability: CleanupCapability?, phoneModel: LocalPolishModel? = null): List<String> = buildList {
        if (!flow.enabled) add(polishingOff(c))
        val step = flow.steps.firstOrNull { it.enabled && !it.held }
        if (flow.enabled && selected != PolishStyles.FILLERS && step == null) add(needsConnection(c, selected))
        if (capability != null && step?.target == PAIRED_SERVER_ID) {
            if (selected == PolishStyles.POLISHED && PolishStyles.POLISHED !in capability.styles) add(pairedNoPolished(c))
            if (selected == PolishStyles.CUSTOM && PolishStyles.CUSTOM !in capability.styles) add(pairedNoCustom(c))
        }
        // The This phone step runs Light when its model never passed the chosen style (the take says so too); say it before the take.
        if (phoneModel != null && step?.isPhone == true && selected in setOf(PolishStyles.POLISHED, PolishStyles.CUSTOM) && selected !in phoneModel.styles) {
            add(
                if (selected == PolishStyles.CUSTOM) c.getString(R.string.polish_style_phone_custom_light, phoneModel.displayName)
                else c.getString(R.string.polish_style_phone_light_only, phoneModel.displayName, PolishStyles.displayName(c, selected)),
            )
        }
        if (storedId == PolishStyles.CUSTOM && resolved.id != PolishStyles.CUSTOM) add(customAttention(c))
    }
}

/** What the sample panel shows and does (ADR-009 S6). [refusal] disables Try it and says why. [result] is the last run for this exact sample and style. */
internal class SampleUi(
    val text: String, val line: String, val refusal: String?, val running: Boolean, val result: SampleResult?,
    val onText: (String) -> Unit, val onExample: () -> Unit, val onRun: () -> Unit,
)

@Composable internal fun SamplePanel(ui: SampleUi) {
    val c = androidx.compose.ui.platform.LocalContext.current
    Section(stringResource(R.string.l10n_set_sample_title), tone = SectionTone.WRITING, style = GroupStyle.Primary) {
        Column(verticalArrangement = Arrangement.spacedBy(Spacing.s12), modifier = Modifier.padding(vertical = Spacing.s12)) {
            FormField(stringResource(R.string.l10n_set_sample_label), ui.text, ui.onText, Modifier.testTag("sample-input"), singleLine = false, minLines = 3)
            Text(
                userText(c, if (ui.refusal != null) ui.refusal else ui.line), Modifier.testTag(if (ui.refusal != null) "sample-refusal" else "sample-line"),
                style = MaterialTheme.typography.bodyMedium, color = if (ui.refusal != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            )
            FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.s12), verticalArrangement = Arrangement.spacedBy(Spacing.s8)) {
                PrimaryButton(if (ui.running) stringResource(R.string.l10n_set_sample_trying) else stringResource(R.string.l10n_set_sample_try), ui.onRun, Modifier.testTag("sample-run"), enabled = ui.refusal == null && ui.line.isNotEmpty() && !ui.running && ui.text.isNotBlank())
                TextAction(ui.onExample, Modifier.testTag("sample-example"), enabled = !ui.running) { Text(stringResource(R.string.l10n_set_sample_use_example)) }
            }
            ui.result?.let { r ->
                Text(stringResource(R.string.l10n_set_sample_before), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(r.before, Modifier.testTag("sample-before"), style = MaterialTheme.typography.bodyMedium)
                // A failed run has no "after": its own notice already says the words are kept, so the row would say it a second time.
                r.after?.let { after ->
                    Text(stringResource(R.string.l10n_set_sample_after), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(after.ifEmpty { userText(c, PolishSample.NOTHING_LEFT) }, Modifier.testTag("sample-after"), style = MaterialTheme.typography.bodyMedium)
                }
                InlineStatus(userText(c, r.verdict), Modifier.testTag("sample-verdict"), kind = if (r.accepted) StatusKind.Success else StatusKind.Problem)
            }
            Text(stringResource(R.string.l10n_set_sample_not_saved), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** The screen body without any state of its own, so a test can render and drive each part. */
@Composable internal fun PolishStyleContent(
    selected: String, statuses: List<String>, text: String, notice: String, problem: String?, canSave: Boolean, saved: String,
    onSelect: (String) -> Unit, onText: (String) -> Unit, onPreset: () -> Unit, onSave: () -> Unit, onClear: () -> Unit,
    sample: SampleUi? = null, onOpenFlow: (() -> Unit)? = null,
) {
    val c = androidx.compose.ui.platform.LocalContext.current
    SettingsColumn {
        Column(verticalArrangement = Arrangement.spacedBy(Spacing.s8)) {
            statuses.forEach { InlineStatus(it, kind = StatusKind.Neutral, modifier = Modifier.testTag("polish-status")) }
            // Every notice except "custom needs attention" is fixed in the Polishing flow, so the way there is one tap.
            if (onOpenFlow != null && statuses.any { it != PolishStyleCopy.customAttention(c) }) {
                SecondaryButton(stringResource(R.string.polish_style_open_flow), onOpenFlow, Modifier.testTag("polish-status-action"))
            }
        }
        Section(stringResource(R.string.l10n_set_style_title), tone = SectionTone.WRITING, style = GroupStyle.Primary) {
            PolishStyles.IDS.forEachIndexed { index, id ->
                ListRow(
                    PolishStyles.displayName(androidx.compose.ui.platform.LocalContext.current, id), Modifier.testTag("polish-style-$id"), supporting = PolishStyleCopy.description(c, id), supportingMaxLines = 3,
                    divider = index < PolishStyles.IDS.lastIndex, onClick = { onSelect(id) },
                    trailing = {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.s8)) {
                            if (id == PolishStyles.LIGHT) Text(stringResource(R.string.l10n_set_style_default), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            if (id == selected) Icon(Icons.Rounded.CheckCircle, stringResource(R.string.l10n_set_style_selected), Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary)
                        }
                    },
                )
            }
        }
        if (selected == PolishStyles.FILLERS) {
            Text(PolishStyleCopy.fillersOnPhone(c), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (selected == PolishStyles.CUSTOM) {
            Section(stringResource(R.string.l10n_set_style_custom_title), tone = SectionTone.WRITING, style = GroupStyle.Primary) {
                Column(verticalArrangement = Arrangement.spacedBy(Spacing.s12), modifier = Modifier.padding(vertical = Spacing.s12)) {
                    FormField(
                        stringResource(R.string.l10n_set_style_instructions), text, onText, Modifier.testTag("custom-editor"), hint = stringResource(R.string.l10n_set_style_instructions_hint),
                        singleLine = false, minLines = 6, isError = problem != null && problem != PolishStyleCopy.emptyPrompt(c),
                    )
                    Text(
                        PolishStyleCopy.counter(c, text), Modifier.testTag("custom-counter"), style = MaterialTheme.typography.bodySmall,
                        color = if (text.codePointCount(0, text.length) > CustomPrompt.MAX_CODE_POINTS) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (notice.isNotBlank()) InlineStatus(notice, Modifier.testTag("custom-notice"))
                    if (problem != null) {
                        Text(problem, Modifier.testTag("custom-problem"), style = MaterialTheme.typography.bodyMedium,
                            color = if (problem == PolishStyleCopy.emptyPrompt(c)) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error)
                    }
                    Text(PolishStyleCopy.sendsNote(c), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.s12), verticalArrangement = Arrangement.spacedBy(Spacing.s8)) {
                        SecondaryButton(stringResource(R.string.l10n_set_style_start_preset), onPreset, Modifier.testTag("custom-preset"))
                        TextAction(onClear, Modifier.testTag("custom-clear"), enabled = text.isNotEmpty() || saved.isNotEmpty()) { Text(stringResource(R.string.l10n_set_clear)) }
                    }
                    PrimaryButton(stringResource(R.string.l10n_set_save), onSave, Modifier.fillMaxWidth().testTag("custom-save"), enabled = canSave)
                }
            }
        }
        if (sample != null) SamplePanel(sample)
    }
}

/** Saved across rotation, except in a Private session, where the words stay out of the saved state. */
@Composable private fun textState(privateSession: Boolean, initial: String): MutableState<String> =
    if (privateSession) remember { mutableStateOf(initial) } else rememberSaveable { mutableStateOf(initial) }

/** Settings, Polishing style (ADR-009 section 9). A preset applies the moment it is tapped; Custom applies when its text is saved. */
@Composable internal fun PolishStyleScreen(c: Context, privateSession: Boolean = false, revision: Int = 0, navigate: (String) -> Unit = {}) {
    val flow = remember(revision) { PolishFlows.load(c) }
    var selected by remember { mutableStateOf(PolishStyles.storedId(c)) }
    var saved by remember { mutableStateOf(PolishStyles.customPromptText(c)) }
    var text by textState(privateSession, saved)
    var notice by remember { mutableStateOf("") }
    var version by remember { mutableStateOf(0) }
    var presetPicker by remember { mutableStateOf(false) }
    var pendingPreset by remember { mutableStateOf<String?>(null) }
    var capability by remember { mutableStateOf<CleanupCapability?>(null) }
    var phoneModel by remember { mutableStateOf<LocalPolishModel?>(null) }
    // The model the This phone step would run, read off the main thread: it decides whether Polished and Custom fall back to Light.
    LaunchedEffect(revision) {
        phoneModel = withContext(Dispatchers.IO) {
            runCatching { if (flow.steps.firstOrNull { it.enabled && !it.held }?.isPhone == true) LocalPolishModels.find(LocalPhoneModel.chooseId(c)) else null }.getOrNull()
        }
    }
    // Said once, when the screen opens: ask the paired server what it can follow (the answer is cached for a minute).
    LaunchedEffect(revision) {
        capability = withContext(Dispatchers.IO) {
            runCatching {
                if (flow.steps.firstOrNull { it.enabled && !it.held }?.target != PAIRED_SERVER_ID) null
                else CleanupRouting.captureUngated(c, PolishStyle(PolishStyles.LIGHT))?.takeIf { it.paired != null }?.let { AndroidDictationCleaner(c).knownCapability(it) }
            }.getOrNull()
        }
    }
    val resolved = remember(version) { PolishStyles.read(c) }
    val storedId = remember(version) { PolishStyles.storedId(c) }
    val problem = PolishStyleCopy.problem(c, text)
    val canSave = problem == null && (CustomPrompt.normalize(text) != saved || storedId != PolishStyles.CUSTOM)

    // Try it on a sample tests the style on screen. For Custom that is the draft in the box, saved or not, so the words can be tuned before saving.
    val scope = rememberCoroutineScope()
    // In a Private session the sample stays out of the saved state Bundle.
    var sampleText by textState(privateSession, PolishSample.EXAMPLE)
    var running by remember { mutableStateOf(false) }
    var last by remember { mutableStateOf<Pair<String, SampleResult>?>(null) }
    val testStyle = if (selected == PolishStyles.CUSTOM) PolishStyle(PolishStyles.CUSTOM, CustomPrompt.normalize(text)) else PolishStyle(selected)
    // Reading the flow and keys is disk work, so it runs off the main thread. Until it answers the button stays disabled.
    val plan by produceState<SamplePlan?>(null, selected, version, privateSession) {
        value = null
        value = withContext(Dispatchers.IO) { PolishSample.plan(c, PolishStyle(selected), privateSession) }
    }
    val busy = remember { java.util.concurrent.atomic.AtomicBoolean(false) }
    val sampleRefusal = when {
        selected == PolishStyles.CUSTOM && problem != null -> if (problem == PolishStyleCopy.emptyPrompt(c)) c.getString(R.string.lo_style_write_to_try) else problem
        (plan as? SamplePlan.Refused) != null -> (plan as SamplePlan.Refused).reason
        else -> null
    }
    val sampleKey = "$selected\u0000${testStyle.customPrompt}\u0000$sampleText"

    fun applyPreset(id: String) {
        text = PolishPrompts.presetText(id)
        notice = PolishStyleCopy.presetNote(c)
    }

    PolishStyleContent(
        selected, PolishStyleCopy.statuses(c, flow, selected, storedId, resolved, capability, phoneModel), text, notice, problem, canSave, saved,
        onSelect = { id ->
            selected = id
            // Custom is written only with a valid saved prompt; until then the stored style stays as it was.
            if (id != PolishStyles.CUSTOM || (saved.isNotEmpty() && CustomPrompt.problem(saved) == null)) {
                PolishStyles.save(c, id);version++
            }
        },
        onText = { value ->
            val stripped = CustomPrompt.strip(value)
            text = stripped.text
            notice = if (stripped.removed > 0) PolishStyleCopy.hiddenNotice(c, stripped.removed) else ""
        },
        onPreset = { presetPicker = true },
        onSave = {
            runCatching { PolishStyles.saveCustom(c, text) }.onSuccess { saved = it;text = it;notice = c.getString(R.string.lo_style_saved_custom);version++ }
                .onFailure { notice = PolishStyleCopy.problem(c, text) ?: it.message.orEmpty() }
        },
        onClear = { PolishStyles.clearCustomPrompt(c);saved = "";text = "";notice = "";version++ },
        onOpenFlow = { navigate(Routes.POLISH_FLOW) },
        sample = SampleUi(
            sampleText, (plan as? SamplePlan.Ready)?.line.orEmpty(), sampleRefusal, running, last?.takeIf { it.first == sampleKey }?.second,
            onText = { sampleText = PolishSample.clip(it) }, onExample = { sampleText = PolishSample.EXAMPLE },
            onRun = {
                if (!busy.compareAndSet(false, true)) return@SampleUi
                val key = sampleKey
                running = true
                scope.launch {
                    val result = withContext(Dispatchers.IO) { PolishSample.run(c, testStyle, sampleText, privateSession) }
                    last = key to result;running = false;busy.set(false)
                }
            },
        ),
    )

    if (presetPicker) {
        ChoiceListDialog(
            stringResource(R.string.l10n_set_style_start_preset), listOf(PolishStyles.FILLERS, PolishStyles.LIGHT, PolishStyles.POLISHED).map { it to PolishStyles.displayName(androidx.compose.ui.platform.LocalContext.current, it) }, "",
            { id -> if (text.isBlank()) applyPreset(id) else pendingPreset = id },
            { presetPicker = false }, plain = true,
        )
    }
    pendingPreset?.let { id ->
        EditorialDialog(stringResource(R.string.l10n_set_style_replace_title), onDismiss = { pendingPreset = null }, confirmText = stringResource(R.string.l10n_set_replace), onConfirm = { applyPreset(id);pendingPreset = null },
            modifier = Modifier.testTag("preset-confirm")) {
            DialogText(stringResource(R.string.l10n_set_style_replace_body, PolishStyles.displayName(androidx.compose.ui.platform.LocalContext.current, id)))
        }
    }
}

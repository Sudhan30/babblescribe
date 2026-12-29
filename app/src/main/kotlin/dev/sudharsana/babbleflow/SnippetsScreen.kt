@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package dev.sudharsana.babbleflow

import dev.sudharsana.babbleflow.ui.components.AppProgress
import dev.sudharsana.babbleflow.ui.components.GroupStyle
import dev.sudharsana.babbleflow.ui.components.SectionTone
import androidx.compose.material.icons.rounded.TextSnippet
import androidx.compose.foundation.layout.FlowRow

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import dev.sudharsana.babbleflow.ui.components.DialogText
import dev.sudharsana.babbleflow.ui.components.EditorialDialog
import dev.sudharsana.babbleflow.ui.components.EmptyState
import dev.sudharsana.babbleflow.ui.components.FormField
import dev.sudharsana.babbleflow.ui.components.InlineStatus
import dev.sudharsana.babbleflow.ui.components.ListRow
import dev.sudharsana.babbleflow.ui.components.NavRow
import dev.sudharsana.babbleflow.ui.components.PrimaryButton
import dev.sudharsana.babbleflow.ui.components.SecondaryButton
import dev.sudharsana.babbleflow.ui.components.Section
import dev.sudharsana.babbleflow.ui.components.SettingsColumn
import dev.sudharsana.babbleflow.ui.components.StatusKind
import dev.sudharsana.babbleflow.ui.components.SwitchRow
import dev.sudharsana.babbleflow.ui.theme.Spacing
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.UUID

/**
 * ADR-010 BW-006: the words the Snippets screen shows, as resource ids, so every sentence is translated and tests read what the screen reads.
 * Pure: it maps the rules' answers to words and never touches storage.
 */
internal object SnippetsCopy {
    @StringRes fun triggerProblem(p: SnippetRules.Problem): Int = when (p) {
        SnippetRules.Problem.EMPTY -> R.string.snippets_problem_empty
        SnippetRules.Problem.TOO_SHORT -> R.string.snippets_problem_too_short
        SnippetRules.Problem.TOO_LONG -> R.string.snippets_problem_too_long
        SnippetRules.Problem.TOO_MANY_WORDS -> R.string.snippets_problem_too_many_words
        SnippetRules.Problem.ONLY_DIGITS_OR_PUNCTUATION -> R.string.snippets_problem_digits
        SnippetRules.Problem.HIDDEN_CHARACTERS -> R.string.snippets_problem_hidden
        SnippetRules.Problem.LINE_BREAK -> R.string.snippets_problem_line_break
        SnippetRules.Problem.DUPLICATE -> R.string.snippets_problem_duplicate
        SnippetRules.Problem.CONTAINS_CUE -> R.string.snippets_problem_contains_cue
        SnippetRules.Problem.CONTAINS_COMMAND -> R.string.snippets_problem_contains_command
        SnippetRules.Problem.EXPANSION_HAS_COMMAND -> R.string.snippets_problem_expansion_command
        SnippetRules.Problem.TOO_MANY_SNIPPETS -> R.string.snippets_problem_too_many
        SnippetRules.Problem.TOO_LARGE -> R.string.snippets_problem_too_large
        SnippetRules.Problem.CUE_COLLIDES -> R.string.snippets_problem_cue_collides
        SnippetRules.Problem.CUE_IS_COMMAND -> R.string.snippets_problem_cue_command
    }
    /** The number a limit message names, when it names one. */
    fun limit(p: SnippetRules.Problem, field: Field): Int? = when (p) {
        SnippetRules.Problem.TOO_SHORT -> if (field == Field.CUE) SnippetRules.CUE_MIN else SnippetRules.TRIGGER_MIN
        SnippetRules.Problem.TOO_LONG -> when (field) { Field.CUE -> SnippetRules.CUE_MAX; Field.TRIGGER -> SnippetRules.TRIGGER_MAX; Field.EXPANSION -> SnippetRules.EXPANSION_MAX }
        SnippetRules.Problem.TOO_MANY_WORDS -> if (field == Field.CUE) SnippetRules.CUE_MAX_WORDS else SnippetRules.TRIGGER_MAX_WORDS
        SnippetRules.Problem.TOO_MANY_SNIPPETS -> SnippetRules.MAX_SNIPPETS
        else -> null
    }
    enum class Field { CUE, TRIGGER, EXPANSION }
    @StringRes fun warning(w: SnippetRules.Warning): Int = when (w) {
        SnippetRules.Warning.LONGER_WINS -> R.string.snippets_warning_longer_wins
        SnippetRules.Warning.ONE_WORD -> R.string.snippets_warning_one_word
    }

    /** The first line of an expansion for the list, cut so a long address never makes a tall row. */
    fun preview(expansion: String): String = expansion.lineSequence().firstOrNull { it.isNotBlank() }.orEmpty().trim().let { if (it.length > 80) it.take(79) + "…" else it }

    /** What the editor says about the typed values: a message per field, and whether Save may be tapped. Empty fields stay quiet until typed in. */
    class Verdict(val trigger: SnippetRules.Problem?, val expansion: SnippetRules.Problem?, val warnings: List<SnippetRules.Warning>, val canSave: Boolean)

    fun verdict(id: String, trigger: String, expansion: String, items: List<Snippet>, cue: String, command: String?): Verdict {
        val candidate = Snippet(id, SnippetRules.stored(trigger), SnippetRules.stored(expansion), 0, 0)
        val whole = SnippetRules.check(candidate, items, cue, command)
        val triggerOwn = SnippetRules.checkTrigger(trigger)
        val expansionOwn = SnippetRules.checkExpansion(expansion)
        val size = if (whole.ok && SnippetRules.encodedSize(SnippetSet(cue, items.filter { it.id != id } + candidate)) > SnippetRules.FILE_MAX_BYTES) SnippetRules.Problem.TOO_LARGE else null
        // A collision belongs under the field it is about; a clash inside the saved file belongs under the text.
        val triggerSide = triggerOwn ?: whole.problem?.takeIf { it != SnippetRules.Problem.EXPANSION_HAS_COMMAND && it != SnippetRules.Problem.TOO_MANY_SNIPPETS }
        val carriesCommand = SnippetRules.expansionCarriesCommand(candidate.expansion, command)
        val expansionSide = expansionOwn ?: (if (carriesCommand) SnippetRules.Problem.EXPANSION_HAS_COMMAND else null) ?: whole.problem?.takeIf { it == SnippetRules.Problem.TOO_MANY_SNIPPETS } ?: size
        return Verdict(
            triggerSide.takeIf { trigger.isNotEmpty() || it != SnippetRules.Problem.EMPTY },
            expansionSide.takeIf { expansion.isNotEmpty() || it != SnippetRules.Problem.EMPTY },
            if (whole.ok) whole.warnings else emptyList(), whole.ok && size == null && !carriesCommand,
        )
    }
}

private const val TRY_MAX = 2_000
/** [text] cut to [max] code points, never inside a surrogate pair. */
private fun clip(text: String, max: Int): String = if (text.codePointCount(0, text.length) <= max) text else text.substring(0, text.offsetByCodePoints(0, max))

/** What the screen is showing and can do. A test builds one without any storage. */
internal class SnippetsUi(
    val items: List<Snippet>, val cue: String, val enabled: Boolean, val unreadable: Boolean, val command: String?, val failed: Boolean,
    /** A save is running: the form's Save is off until it ends, so one tap is one save. */
    val saving: Boolean = false,
    val onEnabled: (Boolean) -> Unit,
    /** Saves the cue off the main thread, then reports null when it is saved, else the problem. */
    val onCue: (String, (SnippetRules.Problem?) -> Unit) -> Unit,
    /** Saves a new snippet (null id) or an edit off the main thread, then reports whether it was saved. */
    val onSave: (id: String?, trigger: String, expansion: String, done: (Boolean) -> Unit) -> Unit,
    val onDelete: (String) -> Unit,
)

@Composable private fun problemText(p: SnippetRules.Problem, field: SnippetsCopy.Field): String {
    val limit = SnippetsCopy.limit(p, field)
    return if (limit != null) stringResource(SnippetsCopy.triggerProblem(p), limit) else stringResource(SnippetsCopy.triggerProblem(p))
}

/** The screen body without any state of its own, apart from open dialogs and typed text. */
@Composable internal fun SnippetsContent(ui: SnippetsUi) {
    var editing by rememberSaveable { mutableStateOf<String?>(null) }
    var adding by rememberSaveable { mutableStateOf(false) }
    var deleting by rememberSaveable { mutableStateOf<String?>(null) }
    var cueDialog by rememberSaveable { mutableStateOf(false) }
    // Typed words are never put in saved instance state: only which form is open survives a recreation.
    var tryText by remember { mutableStateOf("") }
    val atLimit = ui.items.size >= SnippetRules.MAX_SNIPPETS

    val formOpen = adding || editing != null || cueDialog
    val closeForm = { adding = false; editing = null; cueDialog = false }
    BackHandler(enabled = formOpen) { closeForm() }
    if (cueDialog) { SettingsColumn { CuePanel(ui, closeForm) } }
    else if (adding || editing != null) {
        val existing = ui.items.firstOrNull { it.id == editing }
        if (adding || existing != null) SettingsColumn { SnippetEditor(ui, existing, closeForm) } else editing = null
    } else
    SettingsColumn {
        if (ui.unreadable) InlineStatus(stringResource(R.string.snippets_unreadable), Modifier.testTag("snippets-unreadable"), StatusKind.Problem)
        if (ui.failed) InlineStatus(stringResource(R.string.snippets_save_failed), Modifier.testTag("snippets-failed"), StatusKind.Problem)
        Section(stringResource(R.string.snippets_title), style = GroupStyle.Primary) {
            SwitchRow(stringResource(R.string.snippets_use), stringResource(R.string.snippets_use_summary), ui.enabled, ui.onEnabled, Modifier.testTag("snippets-enabled"))
            NavRow(stringResource(R.string.snippets_cue_row), ui.cue, { cueDialog = true }, Modifier.testTag("snippets-cue"), divider = false)
        }
        Section(stringResource(R.string.snippets_list_title), style = GroupStyle.Primary) {
            if (ui.items.isEmpty()) {
                EmptyState(stringResource(R.string.snippets_empty_body), title = stringResource(R.string.snippets_empty_title), icon = Icons.Rounded.TextSnippet, tone = SectionTone.WRITING, modifier = Modifier.testTag("snippets-empty"))
            } else {
                ui.items.forEachIndexed { index, item ->
                    ListRow(
                        item.trigger, Modifier.testTag("snippet-${item.id}"), supporting = SnippetsCopy.preview(item.expansion),
                        divider = index < ui.items.lastIndex, onClick = { editing = item.id },
                        trailing = {
                            IconButton({ deleting = item.id }, Modifier.size(48.dp).testTag("snippet-delete-${item.id}")) {
                                Icon(Icons.Rounded.Delete, stringResource(R.string.snippets_delete_description, item.trigger))
                            }
                        },
                    )
                }
            }
            Column(Modifier.padding(vertical = Spacing.s12), verticalArrangement = Arrangement.spacedBy(Spacing.s8)) {
                PrimaryButton(stringResource(R.string.snippets_add), { adding = true }, Modifier.testTag("snippets-add"), enabled = !atLimit)
                if (atLimit) Text(stringResource(R.string.snippets_problem_too_many, SnippetRules.MAX_SNIPPETS), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        TryPanel(ui, tryText) { tryText = clip(it, TRY_MAX) }
        Text(stringResource(R.string.snippets_privacy_note), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }

    deleting?.let { id ->
        val item = ui.items.firstOrNull { it.id == id }
        if (item == null) deleting = null else EditorialDialog(
            stringResource(R.string.snippets_delete_title), onDismiss = { deleting = null }, confirmText = stringResource(R.string.snippets_delete),
            onConfirm = { ui.onDelete(id); deleting = null }, dismissText = stringResource(R.string.cancel), modifier = Modifier.testTag("snippet-delete-confirm"), protectTaps = true
        ) { DialogText(stringResource(R.string.snippets_delete_body, item.trigger)) }
    }
}

/** Save and Cancel under a form. Inline, not a dialog, so the keyboard never covers the buttons and TalkBack reads the form as the screen. */
@Composable private fun FormButtons(canSave: Boolean, onSave: () -> Unit, onCancel: () -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.s12), verticalArrangement = Arrangement.spacedBy(Spacing.s8)) {
        PrimaryButton(stringResource(R.string.snippets_save), onSave, Modifier.testTag("snippets-form-save"), enabled = canSave)
        SecondaryButton(stringResource(R.string.cancel), onCancel, Modifier.testTag("snippets-form-cancel"))
    }
}

@Composable private fun CuePanel(ui: SnippetsUi, onClose: () -> Unit) {
    var value by remember { mutableStateOf(ui.cue) }
    val check = remember(value, ui.items, ui.command) { SnippetRules.checkCue(value, ui.items, ui.command) }
    Section(stringResource(R.string.snippets_cue_dialog_title), style = GroupStyle.Primary) {
        Column(verticalArrangement = Arrangement.spacedBy(Spacing.s12), modifier = Modifier.padding(vertical = Spacing.s12).testTag("snippets-cue-dialog")) {
            FormField(
                stringResource(R.string.snippets_cue_label), value, { value = it }, Modifier.testTag("snippets-cue-input"),
                error = check.problem?.let { problemText(it, SnippetsCopy.Field.CUE) },
                supporting = stringResource(R.string.snippets_cue_hint),
            )
            if (ui.failed) InlineStatus(stringResource(R.string.snippets_save_failed), Modifier.testTag("snippets-cue-failed"), StatusKind.Problem)
            FormButtons(check.ok && !ui.saving, { ui.onCue(value) { problem -> if (problem == null) onClose() } }, onClose)
        }
    }
}

@Composable private fun SnippetEditor(ui: SnippetsUi, existing: Snippet?, onClose: () -> Unit) {
    var trigger by remember { mutableStateOf(existing?.trigger.orEmpty()) }
    var expansion by remember { mutableStateOf(existing?.expansion.orEmpty()) }
    val verdict = remember(trigger, expansion, ui.items, ui.cue, ui.command) { SnippetsCopy.verdict(existing?.id ?: "new", trigger, expansion, ui.items, ui.cue, ui.command) }
    val points = expansion.codePointCount(0, expansion.length)
    Section(stringResource(if (existing == null) R.string.snippets_new_title else R.string.snippets_edit_title), style = GroupStyle.Primary) {
        Column(verticalArrangement = Arrangement.spacedBy(Spacing.s12), modifier = Modifier.padding(vertical = Spacing.s12).testTag("snippet-editor")) {
            FormField(
                stringResource(R.string.snippets_trigger_label), trigger, { trigger = it }, Modifier.testTag("snippet-trigger"),
                error = verdict.trigger?.let { problemText(it, SnippetsCopy.Field.TRIGGER) },
            )
            FormField(
                stringResource(R.string.snippets_expansion_label), expansion, { expansion = clip(it, SnippetRules.EXPANSION_MAX) }, Modifier.testTag("snippet-expansion"), singleLine = false, minLines = 3,
                error = verdict.expansion?.let { problemText(it, SnippetsCopy.Field.EXPANSION) },
                supporting = stringResource(R.string.snippets_counter, points, SnippetRules.EXPANSION_MAX),
            )
            verdict.warnings.forEach { Text(stringResource(SnippetsCopy.warning(it)), Modifier.testTag("snippet-warning"), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            if (SnippetRules.checkTrigger(trigger) == null) {
                Text(stringResource(R.string.snippets_say_inside, ui.cue, trigger.trim()), Modifier.testTag("snippet-say-inside"), style = MaterialTheme.typography.bodyMedium)
                Text(stringResource(R.string.snippets_say_alone, trigger.trim()), Modifier.testTag("snippet-say-alone"), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (ui.failed) InlineStatus(stringResource(R.string.snippets_save_failed), Modifier.testTag("snippet-editor-failed"), StatusKind.Problem)
            FormButtons(verdict.canSave && !ui.saving, { ui.onSave(existing?.id, trigger, expansion) { saved -> if (saved) onClose() } }, onClose)
        }
    }
}

/** A local box: the matcher runs on the typed words and nothing is sent, saved or logged. */
@Composable private fun TryPanel(ui: SnippetsUi, text: String, onText: (String) -> Unit) {
    val index = remember(ui.items, ui.cue, ui.command) { SnippetIndex.build(ui.items, ui.cue, ui.command) }
    val result = remember(text, index) { if (text.isBlank() || index.isEmpty) null else SnippetMatcher.expand(text, index) }
    Section(stringResource(R.string.snippets_try_title), style = GroupStyle.Primary) {
      // Nothing can expand while snippets are off or the list is empty: say that, instead of a box that never answers.
      if (!ui.enabled || ui.items.isEmpty()) {
        Text(
            stringResource(if (!ui.enabled) R.string.snippets_try_off else R.string.snippets_try_empty),
            Modifier.padding(vertical = Spacing.s12).testTag(if (!ui.enabled) "snippets-try-off" else "snippets-try-empty"),
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      } else
        Column(verticalArrangement = Arrangement.spacedBy(Spacing.s12), modifier = Modifier.padding(vertical = Spacing.s12)) {
            FormField(stringResource(R.string.snippets_try_label), text, onText, Modifier.testTag("snippets-try-input"), singleLine = false, minLines = 2)
            if (result != null) {
                if (result.changed) {
                    Text(stringResource(R.string.snippets_try_result), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(result.text, Modifier.testTag("snippets-try-result"), style = MaterialTheme.typography.bodyMedium)
                } else Text(stringResource(R.string.snippets_try_none), Modifier.testTag("snippets-try-none"), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Text(stringResource(R.string.snippets_try_note), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** The voice command trigger phrase while voice commands are on, read for the rules; the same reading a take uses. */
internal fun snippetCommandPhrase(c: Context): String? {
    val prefs = c.appPrefs()
    return if (prefs.getBoolean("voice_commands_enabled", false)) prefs.getString("command_trigger_phrase", c.getString(R.string.default_trigger_phrase)) else null
}

/** Settings, Dictation, Snippets (ADR-010 section 3). Storage work runs off the main thread; every save goes through [SnippetRules]. */
@Composable internal fun SnippetsScreen(c: Context, store: SnippetStore = remember { SnippetStore.get(c) }) {
    var load by remember { mutableStateOf<SnippetLoad?>(null) }
    var enabled by remember { mutableStateOf(c.appPrefs().getBoolean(SnippetPrefs.ENABLED, SnippetPrefs.DEFAULT_ENABLED)) }
    var failed by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val command = remember { snippetCommandPhrase(c) }
    LaunchedEffect(Unit) { load = withContext(Dispatchers.IO) { store.load() } }
    val current = load ?: run {
        // The list is read off the main thread: say so, instead of a blank screen.
        SettingsColumn { AppProgress(Modifier.fillMaxWidth().testTag("snippets-loading")) }
        return
    }
    // A file that could not be read stays untouched until the user saves; the first save then replaces it.
    var saving by remember { mutableStateOf(false) }
    // One write at a time. The file write and its encryption run off the main thread.
    val lock = remember { Mutex() }
    suspend fun persist(next: SnippetSet): Boolean {
        saving = true
        failed = false
        val ok = withContext(Dispatchers.IO) { runCatching { store.save(next, command) }.isSuccess }
        if (ok) { load = SnippetLoad(next.copy(cue = SnippetRules.stored(next.cue), items = next.items.map { it.copy(trigger = SnippetRules.stored(it.trigger), expansion = SnippetRules.stored(it.expansion)) }), false); failed = false } else failed = true
        saving = false
        return ok
    }
    // A form save while another write runs is ignored (its Save is off); a delete confirmed meanwhile waits its turn and works on the newest list.
    fun write(next: SnippetSet, done: (Boolean) -> Unit) {
        if (lock.isLocked) { done(false); return }
        scope.launch { done(lock.withLock { persist(next) }) }
    }
    SnippetsContent(SnippetsUi(
        current.set.items, current.set.cue, enabled, current.unreadable, command, failed, saving,
        onEnabled = { enabled = it; c.appPrefs().edit().putBoolean(SnippetPrefs.ENABLED, it).apply() },
        onCue = { cue, done ->
            val check = SnippetRules.checkCue(cue, current.set.items, command)
            if (!check.ok) done(check.problem) else write(current.set.copy(cue = SnippetRules.stored(cue).trim())) { ok -> done(if (ok) null else SnippetRules.Problem.TOO_LARGE) }
        },
        onSave = { id, trigger, expansion, done ->
            val now = System.currentTimeMillis()
            val old = current.set.items.firstOrNull { it.id == id }
            val item = Snippet(old?.id ?: UUID.randomUUID().toString(), SnippetRules.stored(trigger).trim(), SnippetRules.stored(expansion), old?.createdAt ?: now, now)
            val items = if (old == null) current.set.items + item else current.set.items.map { if (it.id == old.id) item else it }
            write(current.set.copy(items = items), done)
        },
        onDelete = { id -> scope.launch { lock.withLock { load?.set?.let { latest -> persist(latest.copy(items = latest.items.filter { it.id != id })) } } } },
    ))
}

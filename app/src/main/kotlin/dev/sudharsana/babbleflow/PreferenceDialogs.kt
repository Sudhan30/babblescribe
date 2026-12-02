package dev.sudharsana.babbleflow

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.foundation.selection.selectable
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import dev.sudharsana.babbleflow.ui.components.appSwitchColors
import dev.sudharsana.babbleflow.ui.components.AppSheet
import dev.sudharsana.babbleflow.ui.components.DialogText
import dev.sudharsana.babbleflow.ui.components.PrimaryButton
import dev.sudharsana.babbleflow.ui.components.SecondaryButton
import dev.sudharsana.babbleflow.ui.components.EditorialDialog
import dev.sudharsana.babbleflow.ui.components.FormField
import dev.sudharsana.babbleflow.ui.components.LearnMoreSettings
import dev.sudharsana.babbleflow.ui.components.SwitchRow
import dev.sudharsana.babbleflow.ui.theme.Spacing

/** Dialog kinds opened from Settings (and from Home's language segment). Info kinds only have a Close button. */
private val INFO_DIALOGS = setOf("privacy", "licences")

/** The pickers: they open as a bottom sheet. The rest stay centred dialogs. */
private val SHEET_DIALOGS = setOf("languages", "bubble")

private fun dialogTitle(c: Context, kind: String) = c.getString(when (kind) {
    "languages" -> R.string.l10n_dr_dlg_languages
    "instructions" -> R.string.l10n_dr_dlg_instructions
    "commands" -> R.string.settings_typing_commands_title
    "privacy" -> R.string.settings_more_privacy_title
    "licences" -> R.string.settings_more_licences_title
    else -> R.string.l10n_dr_dlg_floating
})

/**
 * The rules of the Dictation languages dialog while the language toggle is available (design language-toggle section 8). Pure, so they are tested without a screen.
 */
internal object PairDialogRules {
    /** The switch can be on only with exactly two known languages ticked. */
    fun canSwitch(languages: Set<String>): Boolean = languages.size == 2 && languages.all { it in TranscriptionLanguages.CODES }

    /**
     * What ticking or unticking [code] does, as the new languages and the new switch. While the switch is on a third language cannot be ticked (nothing
     * changes), and unticking one of the two turns the switch off.
     */
    fun tick(languages: Set<String>, pairOn: Boolean, code: String, on: Boolean): Pair<Set<String>, Boolean> {
        if (on) return if (pairOn && code !in languages && languages.size >= 2) languages to pairOn else (languages + code) to pairOn
        val next = languages - code
        return next to (pairOn && canSwitch(next))
    }

    /** Language 1 for [languages]: the stored choice when it is one of them, else the first in the usual order. */
    fun first(languages: Set<String>, stored: String?): String? =
        stored?.takeIf { it in languages } ?: TranscriptionLanguages.ordered(languages).firstOrNull { it in languages }

    /** The languages of the pair that have no installed speech model, in pair order. */
    fun missing(c: Context, first: String, second: String): List<String> = listOf(first, second).filter { ModelForLanguage.pickInstalled(c, it) == null }
}

@Composable internal fun PreferencesDialog(c: Context, prefs: SharedPreferences, kind: String, openLicences: () -> Unit = {}, openModels: (String) -> Unit = {}, close: () -> Unit) {
    if (kind == "dictionary") {
        DictionaryEditorDialog(Dictionary.load(prefs), onSave = { words ->
            Dictionary.save(prefs, words)
            DictationOverlayService.instance?.reloadModel()
            close()
        }, onDismiss = close)
        return
    }
    var value by remember(kind) {
        mutableStateOf(
            when (kind) {
                "instructions" -> prefs.getString("custom_instructions", "") ?: ""
                "commands" -> prefs.getString("command_trigger_phrase", c.getString(R.string.default_trigger_phrase)) ?: ""
                else -> ""
            },
        )
    }
    var enabled by remember { mutableStateOf(prefs.getBoolean("voice_commands_enabled", false)) }
    var languages by remember { mutableStateOf(TranscriptionLanguages.saved(prefs)) }
    var query by remember { mutableStateOf("") }
    // The language toggle (behind the feature flag): the switch, which language is Language 1, and a link to Models for a language with no model.
    var pairOn by remember { mutableStateOf(BilingualFlags.feature && prefs.getBoolean(LanguagePair.ON_KEY, false) && PairDialogRules.canSwitch(languages)) }
    var pairFirst by remember { mutableStateOf(prefs.getString(LanguagePair.FIRST_KEY, null)) }
    var size by remember { mutableFloatStateOf(BubbleSize.preferencePercent(prefs.getInt(BubbleSize.PREFERENCE_KEY, BubbleSize.DEFAULT_PERCENT)).toFloat()) }
    var seeThrough by remember {
        mutableFloatStateOf(
            BubbleOpacity.seeThroughPercent(
                BubbleOpacity.preferencePercent(prefs.getInt(BubbleOpacity.PREFERENCE_KEY, BubbleOpacity.DEFAULT_PERCENT))
            ).toFloat()
        )
    }
    var position by remember { mutableFloatStateOf(BubbleSize.positionPercent(prefs.getInt(BubbleSize.POSITION_PERCENT_KEY, BubbleSize.DEFAULT_POSITION_PERCENT)).toFloat()) }
    var left by remember { mutableStateOf(prefs.getBoolean(BubbleSize.ON_LEFT_KEY, false)) }

    fun save() {
        when (kind) {
            "languages" -> {
                prefs.edit().putStringSet(TranscriptionLanguages.PREF_KEY, languages.toSet()).apply()
                if (BilingualFlags.feature) {
                    val first = PairDialogRules.first(languages, pairFirst)
                    if (pairOn && PairDialogRules.canSwitch(languages) && first != null) LanguagePair.setPair(c, first, languages.first { it != first })
                    else if (prefs.getBoolean(LanguagePair.ON_KEY, false)) LanguagePair.setOn(c, false)
                }
                DictationOverlayService.instance?.reloadModel()
            }
            "instructions" -> prefs.edit().putString("custom_instructions", value.trim()).apply()
            "commands" -> prefs.edit()
                .putBoolean("voice_commands_enabled", enabled)
                .putString("command_trigger_phrase", value.trim().ifBlank { c.getString(R.string.default_trigger_phrase) })
                .apply()
            "bubble" -> {
                prefs.edit()
                    .putInt(BubbleSize.PREFERENCE_KEY, BubbleSize.sliderPercent(size.toInt()))
                    .putInt(BubbleOpacity.PREFERENCE_KEY, BubbleOpacity.opacityForSeeThrough(seeThrough.toInt()))
                    .putInt(BubbleSize.POSITION_PERCENT_KEY, position.toInt())
                    .putBoolean(BubbleSize.ON_LEFT_KEY, left)
                    .apply()
                DictationOverlayService.instance?.refreshBubbleSize()
                DictationOverlayService.instance?.refreshOpacity()
                DictationOverlayService.instance?.refreshPosition()
            }
        }
        close()
    }

    val info = kind in INFO_DIALOGS
    val body: @Composable ColumnScope.() -> Unit = {
        when (kind) {
            "languages" -> {
                LanguagesBody(
                    languages, query, { query = it },
                    onLanguages = { languages = it; if (!PairDialogRules.canSwitch(it)) pairOn = false },
                    onTick = { code, on ->
                        // With the feature off the dialog is today's: a stored switch must not block a third language in a release build.
                        if (!BilingualFlags.feature) languages = if (on) languages + code else languages - code
                        else PairDialogRules.tick(languages, pairOn, code, on).let { (l, p) -> languages = l; pairOn = p }
                    },
                )
                if (BilingualFlags.feature) PairSection(
                    c, languages, pairOn, { pairOn = it }, pairFirst, { pairFirst = it },
                    onModels = { code -> save(); openModels(code) },
                )
            }
            "commands" -> {
                SwitchRow(stringResource(R.string.l10n_set_cmd_enable), stringResource(R.string.l10n_set_cmd_uses_text_model), enabled, { enabled = it }, divider = false)
                DialogText(c.getString(R.string.command_source_help))
                DialogText(stringResource(R.string.l10n_set_cmd_reads))
                LearnMoreSettings(stringResource(R.string.l10n_set_cmd_learn))
                // The phrase only matters while commands are on: off, the field is read only and the default shows as its hint.
                FormField(stringResource(R.string.l10n_set_cmd_trigger), value, { value = it }, Modifier.testTag("command-trigger"), enabled = enabled, hint = c.getString(R.string.default_trigger_phrase))
            }
            "bubble" -> {
                val sizeShown = BubbleSize.sliderPercent(size.toInt())
                Text(stringResource(R.string.l10n_set_bubble_size, BubbleSize.valueLabel(sizeShown)), style = MaterialTheme.typography.labelLarge)
                Slider(
                    size, { size = it },
                    modifier = Modifier.semantics { stateDescription = BubbleSize.accessibilityDescription(sizeShown) },
                    valueRange = BubbleSize.MIN_PERCENT.toFloat()..BubbleSize.MAX_PERCENT.toFloat(),
                    steps = (BubbleSize.MAX_PERCENT - BubbleSize.MIN_PERCENT) / BubbleSize.STEP_PERCENT - 1,
                )
                val seeThroughShown = BubbleOpacity.opacityForSeeThrough(seeThrough.toInt())
                Text(
                    stringResource(R.string.l10n_set_bubble_see_through, BubbleOpacity.valueLabel(seeThroughShown)),
                    style = MaterialTheme.typography.labelLarge,
                )
                Slider(
                    seeThrough, { seeThrough = it },
                    modifier = Modifier.semantics { stateDescription = BubbleOpacity.accessibilityDescription(seeThroughShown) },
                    valueRange = BubbleOpacity.SEE_THROUGH_MIN.toFloat()..BubbleOpacity.SEE_THROUGH_MAX.toFloat(),
                    steps = (BubbleOpacity.SEE_THROUGH_MAX - BubbleOpacity.SEE_THROUGH_MIN) / BubbleOpacity.STEP_PERCENT - 1,
                )
                Text(stringResource(R.string.l10n_set_bubble_height, position.toInt()), style = MaterialTheme.typography.labelLarge)
                Slider(position, { position = it }, valueRange = 0f..100f)
                SwitchRow(stringResource(R.string.l10n_set_bubble_left), stringResource(R.string.l10n_set_bubble_left_off), left, { left = it }, divider = false)
                DialogText(stringResource(R.string.l10n_set_bubble_drag))
            }
            "instructions" -> {
                DialogText(stringResource(R.string.l10n_set_instr_guidance))
                LearnMoreSettings(stringResource(R.string.l10n_set_instr_learn))
                FormField(stringResource(R.string.l10n_set_instr_label), value, { value = it }, singleLine = false, minLines = 5)
            }
            "privacy" -> {
                DialogText(stringResource(R.string.l10n_set_privacy_1))
                DialogText(stringResource(R.string.l10n_set_privacy_2))
                DialogText(stringResource(R.string.l10n_set_privacy_3))
            }
            "licences" -> {
                DialogText(stringResource(R.string.l10n_set_licences_1))
                DialogText(stringResource(R.string.l10n_set_licences_2))
                DialogText(stringResource(R.string.l10n_set_licences_3))
            }
        }
    }
    // Pickers open as a sheet whose Save button is the only thing that stores a choice; swiping it away, tapping outside or Back only close it.
    // Info pages stay centred dialogs.
    if (kind in SHEET_DIALOGS) {
        AppSheet(
            close, Modifier.testTag("prefs-sheet"), title = dialogTitle(c, kind),
            actions = {
                PrimaryButton(c.getString(R.string.save), ::save, Modifier.fillMaxWidth())
                SecondaryButton(c.getString(R.string.cancel), close, Modifier.fillMaxWidth())
            },
            content = body,
        )
    } else EditorialDialog(
        dialogTitle(c, kind), close,
        confirmText = c.getString(if (kind == "licences") R.string.l10n_dr_dlg_full_licences else if (info) R.string.na_close else R.string.save),
        onConfirm = if (kind == "licences") openLicences else if (info) close else ::save,
        dismissText = if (kind == "licences") c.getString(R.string.na_close) else if (info) null else c.getString(R.string.cancel),
        content = body,
    )
}

/** The switch, the Language 1 choice and the Models links of the Dictation languages dialog. The switch is enabled only with exactly two languages ticked. */
@Composable private fun PairSection(
    c: Context, languages: Set<String>, on: Boolean, onSwitch: (Boolean) -> Unit,
    stored: String?, onFirst: (String) -> Unit, onModels: (String) -> Unit,
) {
    val can = PairDialogRules.canSwitch(languages)
    val title = stringResource(R.string.pair_dialog_switch)
    Row(
        Modifier.fillMaxWidth().heightIn(min = 56.dp).testTag("pair-switch-row")
            .toggleable(on && can, enabled = can, role = Role.Switch) { onSwitch(it) },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(
                stringResource(if (can) R.string.pair_dialog_switch_ready else R.string.pair_dialog_switch_hint),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(on && can, null, enabled = can, modifier = Modifier.testTag("pair-switch"), colors = appSwitchColors())
    }
    if (on && can) {
        val first = PairDialogRules.first(languages, stored)
        Text(stringResource(R.string.pair_dialog_first), style = MaterialTheme.typography.labelLarge)
        for (code in TranscriptionLanguages.ordered(languages).filter { it in languages }) {
            Row(
                Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("pair-first-$code")
                    .selectable(selected = code == first, role = Role.RadioButton) { onFirst(code) },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(code == first, null)
                Text(TranscriptionLanguages.displayName(code), Modifier.padding(start = Spacing.s12), style = MaterialTheme.typography.bodyLarge)
            }
        }
        val ordered = listOfNotNull(first).let { it + languages.filter { l -> l !in it } }
        for (code in PairDialogRules.missing(c, ordered[0], ordered[1])) {
            TextButton({ onModels(code) }, Modifier.testTag("pair-models-$code")) {
                Text(stringResource(R.string.pair_dialog_models_link, TranscriptionLanguages.displayName(code)))
            }
        }
    }
}

@Composable private fun LanguagesBody(
    languages: Set<String>,
    query: String,
    onQuery: (String) -> Unit,
    onLanguages: (Set<String>) -> Unit,
    onTick: (String, Boolean) -> Unit,
) {
    DialogText(stringResource(R.string.l10n_set_lang_choose))
    LearnMoreSettings(stringResource(R.string.l10n_set_lang_learn))
    FormField(stringResource(R.string.l10n_set_lang_search), query, onQuery)
    TextButton({ onLanguages(emptySet()) }) { Text(stringResource(R.string.l10n_set_lang_detect_auto)) }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(0.dp)) {
        TranscriptionLanguages.ordered(languages)
            .filter { query.isBlank() || TranscriptionLanguages.displayName(it).contains(query, true) || it.contains(query, true) }
            .forEach { code ->
                val checked = code in languages
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("lang-row-$code")
                        .toggleable(checked, role = Role.Checkbox) { on -> onTick(code, on) },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(checked, null)
                    Text(TranscriptionLanguages.displayName(code), Modifier.padding(start = Spacing.s12), style = MaterialTheme.typography.bodyLarge)
                }
            }
    }
}

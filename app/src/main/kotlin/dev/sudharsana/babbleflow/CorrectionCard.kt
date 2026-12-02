@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package dev.sudharsana.babbleflow

import androidx.compose.foundation.layout.FlowRow

import android.content.SharedPreferences
import androidx.annotation.StringRes
import dev.sudharsana.babbleflow.ui.components.GroupStyle
import java.util.Locale
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import dev.sudharsana.babbleflow.ui.components.DialogText
import dev.sudharsana.babbleflow.ui.components.EditorialDialog
import dev.sudharsana.babbleflow.ui.components.FormField
import dev.sudharsana.babbleflow.ui.components.InlineStatus
import dev.sudharsana.babbleflow.ui.components.PrimaryButton
import dev.sudharsana.babbleflow.ui.components.SecondaryButton
import dev.sudharsana.babbleflow.ui.components.Section
import dev.sudharsana.babbleflow.ui.components.StatusKind
import dev.sudharsana.babbleflow.ui.components.TextAction
import dev.sudharsana.babbleflow.ui.theme.Spacing

/**
 * ADR-010 BW-007 H13: what the person fixed in a transcript becomes an offer to add the corrected spelling to the dictionary. Nothing is saved until
 * they tap Add or Save; dismissing changes nothing. The pure parts live here so both the Studio and History screens gate the same way.
 */
internal object CorrectionOffers {
    /**
     * The offers after an explicit save that changed the text, or none. A private take (a Private session or an incognito field) never offers anything,
     * neither does a save that left the text as it was, and neither does a note that holds snippet expansions ([snippetsUsed] over 0): an address or a
     * link is not a misheard word. Every offer must also pass [DictionaryRules.check] now, so the card never shows what it could not save.
     */
    fun forSave(
        before: String, after: String, privateTake: Boolean, prefs: SharedPreferences, snippetsUsed: Int = 0, expansions: List<String> = emptyList(),
    ): List<CorrectionFinder.Correction> {
        if (privateTake || snippetsUsed > 0 || after.isBlank() || before == after) return emptyList()
        val existing = entries(prefs)
        return CorrectionFinder.find(before, after, existing)
            // The snippet count is reset by the first edit, so the stored expansions are also checked: words inside one are an address or a link, not a mishearing.
            .filterNot { c -> expansions.any { e -> e.lowercase(Locale.ROOT).let { it.contains(c.term.lowercase(Locale.ROOT)) || it.contains(c.heard.lowercase(Locale.ROOT)) } } }
            .filter { DictionaryRules.check(Dictionary.Entry(it.term, emptyList()), existing).ok }
    }

    /** The stored snippet expansions, from the prepared index (a stat, or one decrypt after a change). Empty when there are none or they cannot be read. */
    fun expansions(c: android.content.Context): List<String> = expansionSource(c)
    /** A seam so a test can supply stored expansions without the Keystore backed file. */
    internal var expansionSource: (android.content.Context) -> List<String> = { c ->
        runCatching { SnippetStore.get(c).index(null).entries.map { it.snippet.expansion } }.getOrDefault(emptyList())
    }

    fun entries(prefs: SharedPreferences): List<Dictionary.Entry> = Dictionary.parseEntries(prefs.getString(Dictionary.PREF_KEY, null))

    /** The entry to save for [correction] with [term], and the heard spelling as an alias only when [withAlias]. */
    fun entry(correction: CorrectionFinder.Correction, term: String, withAlias: Boolean) = Dictionary.Entry(term, if (withAlias) listOf(correction.heard) else emptyList())

    /** The line the dictionary will hold for this term after saving [entry]: exactly what [Dictionary.save] writes, with the aliases of a replaced spelling kept. */
    fun previewLine(entry: Dictionary.Entry, existing: List<Dictionary.Entry>): String {
        val after = DictionaryRules.apply(entry, existing)
        val term = DictionaryRules.normalized(entry).canonical
        return Dictionary.parseEntries(after.joinToString("\n") { it.asLine() }).firstOrNull { it.canonical.equals(term, ignoreCase = true) }?.asLine().orEmpty()
    }

    /** Saves [entry] through [Dictionary.save]. Returns false, saving nothing, when the rules refuse it. */
    fun save(prefs: SharedPreferences, entry: Dictionary.Entry): Boolean {
        val existing = entries(prefs)
        if (!DictionaryRules.check(entry, existing).ok) return false
        Dictionary.save(prefs, DictionaryRules.apply(entry, existing).map { it.asLine() })
        DictationOverlayService.instance?.reloadModel()
        return true
    }

    @StringRes fun problemText(check: DictionaryRules.Check): Int = when (check.problem) {
        DictionaryRules.Problem.ALREADY_THERE -> R.string.corr_problem_already
        DictionaryRules.Problem.ALIAS_IS_ANOTHER_TERM, DictionaryRules.Problem.ALIAS_ALREADY_USED -> R.string.corr_problem_other
        DictionaryRules.Problem.TOO_LARGE -> R.string.corr_problem_large
        else -> R.string.corr_problem_invalid
    }
}

/** The card under Save. [onDone] runs when no offer is left or the person taps Not now. */
@Composable internal fun CorrectionCard(offers: List<CorrectionFinder.Correction>, prefs: SharedPreferences, onDone: () -> Unit, modifier: Modifier = Modifier) {
    var remaining by remember(offers) { mutableStateOf(offers) }
    var editing by remember(offers) { mutableStateOf<CorrectionFinder.Correction?>(null) }
    var added by remember(offers) { mutableStateOf(false) }
    var dictionary by remember { mutableStateOf(false) }
    var confirm by remember(offers) { mutableStateOf<Pair<CorrectionFinder.Correction, Dictionary.Entry>?>(null) }
    var problem by remember(offers) { mutableStateOf<DictionaryRules.Check?>(null) }
    // The offer the problem belongs to: it shows under that row only, not under every row of the card.
    var problemFor by remember(offers) { mutableStateOf<CorrectionFinder.Correction?>(null) }
    val context = LocalContext.current
    val addedText = stringResource(R.string.corr_added)

    fun finish(correction: CorrectionFinder.Correction) {
        remaining = remaining - correction; editing = null; confirm = null; problem = null; problemFor = null; added = true
        // The card goes away with its last offer, and so would its "added" line: say it once more where it stays.
        if (remaining.isEmpty()) { context.notice(addedText); onDone() }
    }
    /** Checks, asks before a replace, and saves. */
    fun tryAdd(correction: CorrectionFinder.Correction, entry: Dictionary.Entry) {
        val check = DictionaryRules.check(entry, CorrectionOffers.entries(prefs))
        when {
            !check.ok -> { problem = check; problemFor = correction }
            check.replace -> confirm = correction to entry
            CorrectionOffers.save(prefs, entry) -> finish(correction)
        }
    }

    Section(stringResource(R.string.corr_title), modifier.testTag("correction-card"), style = GroupStyle.Primary) {
        Column(verticalArrangement = Arrangement.spacedBy(Spacing.s12), modifier = Modifier.padding(vertical = Spacing.s12)) {
            if (added) InlineStatus(stringResource(R.string.corr_added), Modifier.testTag("correction-added"), StatusKind.Success)
            remaining.forEachIndexed { index, correction ->
                Column(verticalArrangement = Arrangement.spacedBy(Spacing.s8), modifier = Modifier.testTag("correction-$index")) {
                    Text(correction.term, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.testTag("correction-term-$index"))
                    Text(stringResource(R.string.corr_changed, correction.heard), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (editing == correction) {
                        EditRow(correction, prefs, problem.takeIf { problemFor == correction }, onSave = { entry -> tryAdd(correction, entry) }, onCancel = { editing = null; problem = null; problemFor = null })
                    } else {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.s12), verticalArrangement = Arrangement.spacedBy(Spacing.s8)) {
                            PrimaryButton(stringResource(R.string.corr_add), { tryAdd(correction, CorrectionOffers.entry(correction, correction.term, false)) }, Modifier.testTag("correction-add-$index"))
                            SecondaryButton(stringResource(R.string.corr_edit), { editing = correction; problem = null; problemFor = null }, Modifier.testTag("correction-edit-$index"))
                        }
                        if (problem != null && problemFor == correction && editing == null) InlineStatus(stringResource(CorrectionOffers.problemText(problem!!), problem!!.other.orEmpty()), Modifier.testTag("correction-problem"), StatusKind.Problem)
                    }
                }
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.s12), verticalArrangement = Arrangement.spacedBy(Spacing.s8)) {
                TextAction(onDone, Modifier.testTag("correction-not-now")) { Text(stringResource(R.string.corr_not_now)) }
                TextAction({ dictionary = true }, Modifier.testTag("correction-open")) { Text(stringResource(R.string.corr_open_dictionary)) }
            }
        }
    }

    confirm?.let { (correction, entry) ->
        val existing = CorrectionOffers.entries(prefs).firstOrNull { it.canonical.equals(DictionaryRules.normalized(entry).canonical, ignoreCase = true) }
        // The word the replace was about is gone (the dictionary changed meanwhile): nothing is left to replace, so it is a plain add.
        if (existing == null) LaunchedEffect(confirm) { if (CorrectionOffers.save(prefs, entry)) finish(correction) else confirm = null }
        else EditorialDialog(
            stringResource(R.string.corr_replace_title, existing.canonical, DictionaryRules.normalized(entry).canonical), onDismiss = { confirm = null },
            confirmText = stringResource(R.string.corr_replace), onConfirm = { if (CorrectionOffers.save(prefs, entry)) finish(correction) else confirm = null },
            dismissText = stringResource(R.string.cancel), modifier = Modifier.testTag("correction-replace"),
        ) { DialogText(stringResource(R.string.corr_replace_body)) }
    }
    if (dictionary) {
        DictionaryEditorDialog(Dictionary.load(prefs), onSave = { words ->
            Dictionary.save(prefs, words); DictationOverlayService.instance?.reloadModel(); dictionary = false
        }, onDismiss = { dictionary = false })
    }
}

/** The term (editable), the off by default sounds-like box, and the exact line that will be saved. */
@Composable private fun EditRow(
    correction: CorrectionFinder.Correction, prefs: SharedPreferences, problem: DictionaryRules.Check?,
    onSave: (Dictionary.Entry) -> Unit, onCancel: () -> Unit,
) {
    var term by remember { mutableStateOf(correction.term) }
    var alias by remember { mutableStateOf(false) }
    val entry = CorrectionOffers.entry(correction, term, alias)
    val existing = CorrectionOffers.entries(prefs)
    val check = remember(term, alias) { DictionaryRules.check(entry, existing) }
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.s8)) {
        FormField(stringResource(R.string.corr_term_label), term, { term = it }, Modifier.testTag("correction-term-input"))
        Row(
            Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(alias, role = Role.Checkbox) { alias = it }.testTag("correction-alias"),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Checkbox(alias, null)
            Text(stringResource(R.string.corr_alias_check, correction.heard), Modifier.padding(start = Spacing.s12), style = MaterialTheme.typography.bodyMedium)
        }
        if (check.ok || check.replace) Text(stringResource(R.string.corr_preview, CorrectionOffers.previewLine(entry, existing)), Modifier.testTag("correction-preview"), style = MaterialTheme.typography.bodyMedium)
        val shown = if (!check.ok) check else problem
        if (shown != null && !shown.ok) InlineStatus(stringResource(CorrectionOffers.problemText(shown), shown.other.orEmpty()), Modifier.testTag("correction-problem"), StatusKind.Problem)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.s12), verticalArrangement = Arrangement.spacedBy(Spacing.s8)) {
            PrimaryButton(stringResource(R.string.corr_save), { onSave(entry) }, Modifier.testTag("correction-save"), enabled = check.ok)
            SecondaryButton(stringResource(R.string.cancel), onCancel, Modifier.testTag("correction-cancel"))
        }
    }
}

@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
package dev.sudharsana.babbleflow

import dev.sudharsana.babbleflow.ui.components.QuietButton
import androidx.compose.foundation.layout.FlowRow
import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.ui.Alignment
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.RadioButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import dev.sudharsana.babbleflow.ui.components.AppSheet
import dev.sudharsana.babbleflow.ui.components.FormField
import dev.sudharsana.babbleflow.ui.components.InlineStatus
import dev.sudharsana.babbleflow.ui.components.NavRow
import dev.sudharsana.babbleflow.ui.components.PrimaryButton
import dev.sudharsana.babbleflow.ui.components.SecondaryButton
import dev.sudharsana.babbleflow.ui.components.StatusKind
import dev.sudharsana.babbleflow.ui.theme.Spacing
import java.util.Locale

/**
 * The pure rules of the optional "I dictate in two languages" row in first-run setup (design language-toggle section 8, decisions D4 and D5):
 * which two languages, which models they need, how big that is, and the one explicit action that sets the pair and starts the downloads.
 */
internal object PairSetup {
    /** Language 1 starts on the phone's language when it is one the app knows, else English. */
    fun defaultFirst(locale: Locale = Locale.getDefault()): String =
        (LEGACY_CODES[locale.language] ?: locale.language).takeIf { it in TranscriptionLanguages.CODES } ?: "en"

    /** Android still reports some phones in the retired ISO 639 codes; these are the codes the app uses. */
    private val LEGACY_CODES = mapOf("iw" to "he", "in" to "id", "ji" to "yi", "nb" to "no", "nn" to "no")

    /** Language 2 starts as English, or the first other known language when Language 1 is English, so the pickers never open on a refused pair. */
    fun defaultSecond(first: String): String = if (first != "en") "en" else TranscriptionLanguages.CODES.first { it != "en" }

    /** Two known, different languages. The same language twice is refused. */
    fun valid(first: String, second: String): Boolean =
        first != second && first in TranscriptionLanguages.CODES && second in TranscriptionLanguages.CODES

    /** The models a pair needs that are not on the phone: [first] and [second] are null when that language already has one. */
    class Plan(val first: Model?, val second: Model?) {
        /** The distinct models to download, Language 1's first. */
        val models: List<Model> get() = listOfNotNull(first, second).distinctBy { it.archive }
        val bytes: Long get() = models.sumOf { it.sizeMb * 1024L * 1024L }
        val nothing: Boolean get() = models.isEmpty()
    }

    /** What setting the pair would download, or null for a pair that is refused. */
    fun plan(c: Context, first: String, second: String): Plan? =
        if (!valid(first, second)) null else Plan(ModelForLanguage.toDownload(c, first), ModelForLanguage.toDownload(c, second))

    /** Whether the models of [plan] fit in [freeBytes]: the first needs its own room, the second needs its own room plus what the first keeps once installed. */
    fun fits(plan: Plan, freeBytes: Long): Boolean {
        // The models download one after the other, so each needs room on top of what the ones before it keep once installed.
        var kept = 0L
        for (model in plan.models) {
            if (!ModelDownloader.hasSpace(freeBytes - kept, model)) return false
            kept += ModelDownloader.installedBytes(model)
        }
        return true
    }

    /**
     * The explicit tap: stores the pair (both languages, Language 1, switch on, in one write) and starts the downloads, Language 1's model first and
     * Language 2's queued after it. Returns false, and writes nothing, when the pair is refused. With the feature off it does nothing.
     */
    fun apply(c: Context, first: String, second: String): Boolean {
        if (!BilingualFlags.feature || !valid(first, second)) return false
        val plan = plan(c, first, second) ?: return false
        if (!LanguagePair.setPair(c, first, second)) return false
        val head = plan.first ?: plan.second
        if (head != null) ModelDownloader.downloadInOrder(c, head, if (plan.first == null) null else plan.second)
        return true
    }
}

/**
 * The collapsed, optional row on the setup screens. Opening it shows two language pickers, the combined download size and two buttons; Skip is the
 * filled one. Nothing is stored or downloaded until Download is tapped, and a download on mobile data asks first. Hidden while the feature is off.
 */
@Composable internal fun TwoLanguagesRow(modifier: Modifier = Modifier) {
    if (!BilingualFlags.feature) return
    val c = LocalContext.current
    var open by rememberSaveable { mutableStateOf(false) }
    var first by rememberSaveable { mutableStateOf(PairSetup.defaultFirst()) }
    var second by rememberSaveable { mutableStateOf(PairSetup.defaultSecond(PairSetup.defaultFirst())) }
    var message by rememberSaveable { mutableStateOf("") }
    var metered by remember { mutableStateOf(false) }
    val noSpace = stringResource(R.string.pair_setup_no_space)
    val startedText = stringResource(R.string.pair_setup_started)
    val startedOneText = stringResource(R.string.pair_setup_started_one)
    val doneText = stringResource(R.string.pair_setup_done)
    Column(modifier.fillMaxWidth().testTag("pair-setup"), verticalArrangement = Arrangement.spacedBy(Spacing.s8)) {
        NavRow(
            stringResource(R.string.pair_setup_row_title), stringResource(R.string.pair_setup_row_body), { open = !open },
            Modifier.testTag("pair-setup-row"), divider = false, expanded = open,
        )
        if (open) {
            val valid = PairSetup.valid(first, second)
            val plan = if (valid) PairSetup.plan(c, first, second) else null
            LanguagePicker(stringResource(R.string.pair_setup_first), first, "pair-first") { first = it }
            LanguagePicker(stringResource(R.string.pair_setup_second), second, "pair-second") { second = it }
            when {
                !valid -> InlineStatus(stringResource(R.string.pair_setup_same), kind = StatusKind.Problem, modifier = Modifier.testTag("pair-same"))
                plan != null && plan.nothing -> InlineStatus(stringResource(R.string.pair_setup_nothing), modifier = Modifier.testTag("pair-size"))
                plan != null -> Text(
                    stringResource(R.string.pair_setup_size, sizeText(c, plan.bytes)), Modifier.testTag("pair-size"),
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            InlineStatus(message, kind = StatusKind.Problem)
            fun go() {
                val p = plan ?: return
                if (!PairSetup.fits(p, c.filesDir.usableSpace)) { message = noSpace; return }
                message = NO_MESSAGE
                if (PairSetup.apply(c, first, second)) { open = false; c.notice(if (p.nothing) doneText else if (p.models.size == 1) startedOneText else startedText) }
            }
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Spacing.s8), verticalArrangement = Arrangement.spacedBy(Spacing.s8)) {
                SecondaryButton(stringResource(R.string.pair_setup_download), { if (plan?.nothing == false && isMetered(c)) metered = true else go() }, Modifier.testTag("pair-download"), enabled = valid)
                PrimaryButton(stringResource(R.string.pair_setup_skip), { open = false; message = NO_MESSAGE }, Modifier.testTag("pair-skip"))
            }
        }
    }
    if (metered) {
        val plan = PairSetup.plan(c, first, second)
        if (plan != null) PhoneMeteredDialog(
            c, plan.bytes, onDismiss = { metered = false },
            onConfirm = {
                metered = false
                if (!PairSetup.fits(plan, c.filesDir.usableSpace)) message = noSpace
                else if (PairSetup.apply(c, first, second)) { open = false; c.notice(if (plan.models.size == 1) startedOneText else startedText) }
            },
            title = stringResource(R.string.speech_download_title),
        )
    }
}

/** The languages a search matches: the name as the phone shows it or the code, in any case. A blank search keeps all of them, the picked one first. */
internal fun pairLanguageMatches(code: String, query: String): List<String> =
    TranscriptionLanguages.ordered(setOf(code)).filter {
        query.isBlank() || TranscriptionLanguages.displayName(it).contains(query.trim(), true) || it.contains(query.trim(), true)
    }

/**
 * One language chosen from the app's known languages: a button with the current name that opens a sheet with a search field and the list.
 * Picking a row closes the sheet; swiping it away, tapping outside and Back only close it.
 */
@Composable private fun LanguagePicker(label: String, code: String, tag: String, onPick: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    SecondaryButton(stringResource(R.string.l10n_srv_label_value, label, TranscriptionLanguages.displayName(code)), { open = true }, Modifier.fillMaxWidth().testTag(tag))
    if (open) LanguagePickerSheet(label, code, tag, { open = false }) { open = false; onPick(it) }
}

/** The sheet of [LanguagePicker]: the search field above the languages, the picked one first. [onDismiss] only closes it; only a tapped row calls [onPick]. */
@Composable internal fun LanguagePickerSheet(label: String, code: String, tag: String, onDismiss: () -> Unit, onPick: (String) -> Unit) {
    var query by remember { mutableStateOf("") }
    val shown = pairLanguageMatches(code, query)
    AppSheet(
        onDismiss, Modifier.testTag("$tag-sheet"), title = label,
        actions = { QuietButton(stringResource(R.string.cancel), onDismiss, Modifier.fillMaxWidth()) },
    ) {
        FormField(stringResource(R.string.l10n_set_lang_search), query, { query = it }, Modifier.testTag("$tag-search"))
        if (shown.isEmpty()) {
            Text(stringResource(R.string.pair_setup_no_language), Modifier.testTag("$tag-none"), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        for (option in shown) {
            Row(
                Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("$tag-$option")
                    .selectable(selected = option == code, role = Role.RadioButton) { onPick(option) },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(option == code, null)
                Text(TranscriptionLanguages.displayName(option), Modifier.padding(start = Spacing.s12), style = MaterialTheme.typography.bodyLarge)
            }
        }
    }
}

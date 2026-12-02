package dev.sudharsana.babbleflow

import android.content.Context
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.sudharsana.babbleflow.ui.components.AppSheet
import dev.sudharsana.babbleflow.ui.components.DialogText
import dev.sudharsana.babbleflow.ui.components.PrimaryButton
import dev.sudharsana.babbleflow.ui.theme.Spacing
import kotlin.math.ceil

/** Why a destination row cannot be chosen. A blocked row is greyed out with this reason and is never offered and then refused (design share-audio-in, section 2). */
internal enum class ShareBlock {
    /** "On this phone only" is on: nothing may leave the phone, so the speech flow cannot be used. */
    PHONE_ONLY_ON,
    /** "Phone and my server only" is on: cloud connections are off, so the speech flow cannot be used. */
    PHONE_AND_SERVER_ONLY_ON,
    /** No installed model on this phone covers the language, and no paired server can be asked. */
    NO_PHONE_MODEL,
    /** The effective speech flow has no step that can run now (a fresh install: the default phone step but no model, and no connection). */
    NO_RUNNABLE_STEP,
}

/** Who would transcribe the file for the no cloud row. */
internal enum class NoCloudWhere {
    /** The paired server first, then this phone. */
    SERVER_THEN_PHONE,
    /** This phone only: no paired server is set up, or On this phone only is on. */
    PHONE,
    /** The paired server only: no model on this phone covers the language, so the job waits for the server. */
    SERVER,
}

/**
 * Everything the switch table needs, as plain values, so [shareOptions] is a pure function.
 * [totalMs] is the length the sending app reports, or null when it reports none: the file is never opened before Start to find out.
 */
internal data class ShareSheetState(
    /** "On this phone only" is on. */
    val phoneOnly: Boolean,
    /** "Phone and my server only" is on (cloud connections off). */
    val phoneAndServerOnly: Boolean,
    val hasPairedServer: Boolean,
    /** An installed model on this phone covers the chosen language. */
    val phoneCoversLanguage: Boolean,
    /** The last choice, preselected when it can still be used. */
    val preferred: ShareDestination?,
    val totalMs: Long?,
    /** At least one step of the effective speech flow can run now for the chosen language. */
    val flowRunnable: Boolean = true,
)

internal class DestinationOption(val destination: ShareDestination, val enabled: Boolean, val block: ShareBlock?)

/** What the sheet offers: the two rows, the one selected (null when neither can be used) and the phone time estimate. */
internal data class ShareOptions(
    val noCloud: DestinationOption,
    /** Null when the no cloud row is blocked. */
    val noCloudWhere: NoCloudWhere?,
    val flow: DestinationOption,
    val selected: ShareDestination?,
    /** "On this phone, about N minutes": only when this phone alone would run the file and its length is known. */
    val phoneMinutes: Int?,
) {
    val canStart: Boolean get() = selected != null
}

/** Provisional: how long this phone takes per minute of audio. The device gate (PR 7) measures it on the reference phone and replaces this number. */
internal const val PHONE_REALTIME_FACTOR = 0.5

/**
 * The switch table of design section 2, every switch against every destination.
 *
 * | Switch | On this phone or my server | My speech flow |
 * |---|---|---|
 * | none on | paired server, then the phone | the flow |
 * | Phone and my server only | paired server, then the phone | blocked |
 * | On this phone only | the phone only | blocked |
 * | no paired server | the phone only | as above |
 * | no phone model for the language, no server | blocked | as above |
 *
 * "On this phone only" also removes the paired server from the no cloud row, so a phone model is then the only way it can run.
 */
internal fun shareOptions(s: ShareSheetState): ShareOptions {
    val serverUsable = s.hasPairedServer && !s.phoneOnly
    val where = when {
        serverUsable && s.phoneCoversLanguage -> NoCloudWhere.SERVER_THEN_PHONE
        s.phoneCoversLanguage -> NoCloudWhere.PHONE
        serverUsable -> NoCloudWhere.SERVER
        else -> null
    }
    val noCloud = DestinationOption(ShareDestination.NO_CLOUD, where != null, if (where == null) ShareBlock.NO_PHONE_MODEL else null)
    val flowBlock = when {
        s.phoneOnly -> ShareBlock.PHONE_ONLY_ON
        s.phoneAndServerOnly -> ShareBlock.PHONE_AND_SERVER_ONLY_ON
        !s.flowRunnable -> ShareBlock.NO_RUNNABLE_STEP
        else -> null
    }
    val flow = DestinationOption(ShareDestination.FLOW, flowBlock == null, flowBlock)
    // The last choice first when it still works; the no cloud row is the safer default for a first share.
    val selected = (listOfNotNull(s.preferred) + listOf(ShareDestination.NO_CLOUD, ShareDestination.FLOW))
        .firstOrNull { if (it == ShareDestination.NO_CLOUD) noCloud.enabled else flow.enabled }
    val minutes = s.totalMs?.takeIf { where == NoCloudWhere.PHONE && it > 0 }
        ?.let { ceil(it * PHONE_REALTIME_FACTOR / 60_000.0).toInt().coerceAtLeast(1) }
    return ShareOptions(noCloud, where, flow, selected, minutes)
}

/** The facts the sheet reads from the phone. A seam: the sheet's own test passes fixed ones. */
internal interface ShareFacts {
    fun phoneOnly(): Boolean
    fun phoneAndServerOnly(): Boolean
    fun hasPairedServer(): Boolean
    /** An installed model on this phone covers [language] ("" is auto detect). */
    fun phoneCovers(language: String): Boolean
    /** Some step of the speech flow that would run for [language] can run now: an installed model for a phone step, or a usable connection. */
    fun flowRunnable(language: String): Boolean
    /** The user's languages; empty means auto detect. */
    fun languages(): List<String>
    /** The speech flow's steps by name, in order, for [language]. The phone is [phoneName]. */
    fun flowSteps(language: String, phoneName: String): List<String>
    /** The list price estimate of the flow's first step when that step is a cloud connection with a known price, else null. */
    fun flowPriceMicros(language: String, totalMs: Long): Long?
}

/** The real facts, from the same settings the runner reads, so the sheet and the route agree. */
internal class RealShareFacts(private val c: Context) : ShareFacts {
    override fun phoneOnly() = PhoneOnly.isOn(c)
    override fun phoneAndServerOnly() = !SpeakerFlows.cloudAllowed(c)
    override fun hasPairedServer() = runCatching { Connections.get(c, PAIRED_SERVER_ID) != null }.getOrDefault(false)

    // The very construction the no cloud route does for its phone side, so the row never promises a phone run the route would refuse.
    override fun phoneCovers(language: String): Boolean = runCatching {
        val lang = language.takeIf { it.isNotBlank() }
        SpeechFlows.routeStep(c, FlowStep(PHONE_TARGET, addedAt = 0, id = "share-phone", language = lang ?: "auto"), emptyList(), lang).engine !is NoLanguageModelEngine
    }.getOrDefault(false)

    override fun flowRunnable(language: String): Boolean = runCatching {
        val lang = language.takeIf { it.isNotBlank() }
        SpeechFlows.resolve(c, SpeechFlows.effective(c, lang), null, lang).any { it.engine !is NoLanguageModelEngine }
    }.getOrDefault(false)

    override fun languages(): List<String> = TranscriptionLanguages.saved(c.appPrefs()).sortedBy { TranscriptionLanguages.displayName(it) }

    override fun flowSteps(language: String, phoneName: String): List<String> = runCatching {
        SpeechFlows.effective(c, language.takeIf { it.isNotBlank() }).steps.filter { it.active }
            .mapNotNull { step -> if (step.isPhone) phoneName else Connections.get(c, step.target)?.name?.trim()?.take(40)?.takeIf { it.isNotEmpty() } }
    }.getOrDefault(emptyList())

    override fun flowPriceMicros(language: String, totalMs: Long): Long? = runCatching {
        val lang = language.takeIf { it.isNotBlank() }
        val first = SpeechFlows.resolve(c, SpeechFlows.effective(c, lang), null, lang).firstOrNull() ?: return null
        if (first.engine.caps.network != EngineNetwork.CLOUD) return null
        UsageSinks.prices(c)()?.estimateAudio(first.usage?.preset, first.model, totalMs)?.micros
    }.getOrNull()
}

/** What the user chose last time, kept so the sheet starts on it. The values are validated on read: a stored value is never trusted blindly. */
internal object ShareChoices {
    const val DESTINATION_KEY = "share_audio_destination"
    const val LANGUAGE_KEY = "share_audio_language"

    fun destination(p: android.content.SharedPreferences): ShareDestination? = ShareDestination.parse(p.getString(DESTINATION_KEY, null))

    /** The language last used for a share when the user still has it, else the first language, else "" (auto detect). */
    fun language(p: android.content.SharedPreferences, languages: List<String>): String {
        val last = p.getString(LANGUAGE_KEY, null)
        return if (languages.isEmpty()) "" else if (last != null && last in languages) last else languages.first()
    }

    fun save(p: android.content.SharedPreferences, destination: ShareDestination, language: String) {
        p.edit().putString(DESTINATION_KEY, destination.wire).putString(LANGUAGE_KEY, language.take(16)).apply()
    }
}

/** One selectable row. A blocked row stays visible and greyed, with its reason where the hint would be. */
@Composable private fun ColumnScope.DestinationRow(
    title: String, hint: String, selected: Boolean, enabled: Boolean, blockedReason: String?, tag: String, onSelect: () -> Unit,
) {
    val reason = blockedReason
    Row(
        Modifier.fillMaxWidth().heightIn(min = 56.dp).testTag(tag)
            .semantics(mergeDescendants = true) {
                role = Role.RadioButton
                this.selected = selected
                if (!enabled) disabled()
                if (reason != null) stateDescription = reason
            }
            .clickable(enabled = enabled, role = Role.RadioButton, onClick = onSelect)
            .padding(vertical = Spacing.s8),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected, null, enabled = enabled)
        Column(Modifier.weight(1f).padding(start = Spacing.s12)) {
            Text(
                title, style = MaterialTheme.typography.bodyLarge,
                color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                reason ?: hint, style = MaterialTheme.typography.bodySmall,
                color = if (reason != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/**
 * The share sheet (design share-audio-in, section 2), one sheet over the sharing app: where the audio goes, the language, the length and estimate,
 * and Start. Start is the only action. Swiping the sheet away, tapping outside or Back call [onDismiss] and nothing else, so nothing is staged.
 *
 * [count] is how many files will be added, [notFitting] how many more were shared than the queue has room for, [totalMs] the length the sending app
 * reports (null when it reports none). [busy] is true while the files are being copied: Start is off, so one tap cannot add them twice.
 */
@Composable internal fun ShareSheet(
    c: Context, count: Int, notFitting: Int, totalMs: Long?, busy: Boolean,
    onStart: (ShareDestination, String) -> Unit, onDismiss: () -> Unit,
    facts: ShareFacts = remember { RealShareFacts(c) },
) {
    val prefs = remember { c.appPrefs() }
    val languages = remember { facts.languages() }
    var language by remember { mutableStateOf(ShareChoices.language(prefs, languages)) }
    var chosen by remember { mutableStateOf<ShareDestination?>(null) }
    val phoneOnly = remember { facts.phoneOnly() }
    val phoneAndServerOnly = remember { facts.phoneAndServerOnly() }
    val hasServer = remember { facts.hasPairedServer() }
    val covers = remember(language) { facts.phoneCovers(language) }
    val flowRunnable = remember(language) { facts.flowRunnable(language) }
    val options = shareOptions(ShareSheetState(phoneOnly, phoneAndServerOnly, hasServer, covers, chosen ?: ShareChoices.destination(prefs), totalMs, flowRunnable))
    val selected = options.selected
    val languageName = if (language.isBlank()) c.getString(R.string.share_sheet_language_auto) else TranscriptionLanguages.displayName(language)
    // Start is not under the finger that tapped the chooser's entry for a moment: a double tap on that entry must not land on Start and send audio.
    val armed = rememberArmedAfterTap()

    AppSheet(
        onDismiss, Modifier.testTag("share-sheet"), title = c.resources.getQuantityString(R.plurals.share_sheet_title, count, count),
        actions = {
            PrimaryButton(
                if (busy) stringResource(R.string.share_sheet_working) else stringResource(R.string.share_sheet_start),
                { if (armed && !busy && selected != null) onStart(selected, language) },
                Modifier.fillMaxWidth().testTag("share-start"), enabled = armed && !busy && selected != null,
            )
        },
    ) {
        // The sheet is a window of its own: another app's window drawn over it must not receive the user's taps for Start.
        val dialogView = androidx.compose.ui.platform.LocalView.current
        androidx.compose.runtime.SideEffect { dialogView.filterTouchesWhenObscured = true }
        Text(stringResource(R.string.share_sheet_where), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
        val noCloudTitle = when (options.noCloudWhere) {
            NoCloudWhere.PHONE -> R.string.share_sheet_dest_phone
            NoCloudWhere.SERVER -> R.string.share_sheet_dest_server
            else -> R.string.share_sheet_dest_both
        }
        val noCloudHint = when (options.noCloudWhere) {
            NoCloudWhere.PHONE -> R.string.share_sheet_dest_phone_hint
            NoCloudWhere.SERVER -> R.string.share_sheet_dest_server_hint
            else -> R.string.share_sheet_dest_both_hint
        }
        DestinationRow(
            c.getString(noCloudTitle), c.getString(noCloudHint), selected == ShareDestination.NO_CLOUD, options.noCloud.enabled,
            blockText(c, options.noCloud.block, languageName, language.isBlank()), "share-dest-no-cloud",
        ) { chosen = ShareDestination.NO_CLOUD }
        val steps = remember(language) { facts.flowSteps(language, c.getString(R.string.share_sheet_this_phone)) }
        DestinationRow(
            c.getString(R.string.share_sheet_dest_flow),
            if (steps.isEmpty()) c.getString(R.string.share_sheet_dest_flow_hint_plain) else c.getString(R.string.share_sheet_dest_flow_hint, joinSteps(c, steps)),
            selected == ShareDestination.FLOW, options.flow.enabled, blockText(c, options.flow.block, languageName, language.isBlank()), "share-dest-flow",
        ) { chosen = ShareDestination.FLOW }
        // Backup and library sync follow the recording settings whichever row is chosen (Q4). The line is under all the choices it covers, not between two of
        // them, where it read as a caption of the row above (W-024).
        DialogText(stringResource(R.string.share_sheet_backup_note), Modifier.testTag("share-backup-note"))

        if (languages.size > 1) {
            Text(stringResource(R.string.share_sheet_language), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
            languages.forEach { code ->
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("share-lang-$code")
                        .selectable(selected = language == code, role = Role.RadioButton) { language = code },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(language == code, null)
                    Text(TranscriptionLanguages.displayName(code), Modifier.weight(1f).padding(start = Spacing.s12), style = MaterialTheme.typography.bodyLarge)
                }
            }
        } else {
            DialogText(c.getString(R.string.share_sheet_language_line, languageName), Modifier.testTag("share-language-line"))
        }

        // The length is what the sending app reports. The file is not opened before Start, so with no report there is no length and no estimate.
        if (totalMs == null || totalMs <= 0) {
            DialogText(stringResource(R.string.share_sheet_length_unknown), Modifier.testTag("share-length"))
        } else {
            DialogText(c.getString(R.string.share_sheet_length, minutesOf(totalMs)), Modifier.testTag("share-length"))
            if (selected == ShareDestination.NO_CLOUD && options.phoneMinutes != null) {
                DialogText(c.getString(R.string.share_sheet_estimate_phone, options.phoneMinutes), Modifier.testTag("share-estimate"))
            }
            if (selected == ShareDestination.FLOW) {
                val micros = remember(language, totalMs) { facts.flowPriceMicros(language, totalMs) }
                if (micros != null) DialogText(c.getString(R.string.share_sheet_estimate_price, UsageFormat().usd(micros)), Modifier.testTag("share-estimate"))
            }
        }
        if (notFitting > 0) DialogText(c.getString(R.string.share_sheet_queue_limit, count, ShareJobs.MAX_OPEN), Modifier.testTag("share-queue-limit"))
    }
}

private fun minutesOf(ms: Long): Int = ceil(ms / 60_000.0).toInt().coerceAtLeast(1)

private fun joinSteps(c: Context, steps: List<String>): String = steps.drop(1).fold(steps.first()) { acc, next -> c.getString(R.string.share_sheet_step_then, acc, next) }

private fun blockText(c: Context, block: ShareBlock?, languageName: String, auto: Boolean): String? = when (block) {
    null -> null
    ShareBlock.PHONE_ONLY_ON -> c.getString(R.string.share_sheet_block_phone_only)
    ShareBlock.PHONE_AND_SERVER_ONLY_ON -> c.getString(R.string.share_sheet_block_cloud_off)
    ShareBlock.NO_RUNNABLE_STEP -> c.getString(R.string.share_sheet_block_no_runnable_step)
    ShareBlock.NO_PHONE_MODEL -> if (auto) c.getString(R.string.share_sheet_block_no_model_auto) else c.getString(R.string.share_sheet_block_no_model, languageName)
}

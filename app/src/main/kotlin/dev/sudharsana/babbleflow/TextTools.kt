@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
package dev.sudharsana.babbleflow

import androidx.compose.foundation.layout.FlowRow
import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import dev.sudharsana.babbleflow.ui.components.AdaptiveAlertDialog
import dev.sudharsana.babbleflow.ui.components.CardBody
import dev.sudharsana.babbleflow.ui.components.ChoiceTabs
import dev.sudharsana.babbleflow.ui.components.FormField
import dev.sudharsana.babbleflow.ui.components.GroupStyle
import dev.sudharsana.babbleflow.ui.components.ListRow
import dev.sudharsana.babbleflow.ui.components.NoteSwitchRow
import dev.sudharsana.babbleflow.ui.components.PrimaryButton
import dev.sudharsana.babbleflow.ui.components.Section
import dev.sudharsana.babbleflow.ui.components.TextAction
import dev.sudharsana.babbleflow.ui.components.documentBodyStyle
import dev.sudharsana.babbleflow.ui.theme.BabbleScribe
import dev.sudharsana.babbleflow.ui.theme.Spacing
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * [privateSession] is true while the Private session switch is on: the rewrite then adds to the usage totals only.
 * In note detail, [base] and [keep] are set: "Use draft" then keeps the draft as a `rewrite` version of the saved note instead of
 * filling the editor. [base] reads, when a draft starts, what the saved note was then; [keep] gets the draft, its format id, the model name captured at that moment and that base, and returns null on success or the message to show.
 */
@Composable internal fun TextTools(
    c: Context, text: String, apply: (String) -> Unit, privateSession: Boolean, originalText: String = text,
    base: (suspend () -> DraftBase?)? = null, keep: (suspend (draft: String, style: String, model: String, base: DraftBase) -> String?)? = null,
    /** In note detail: the text the note has saved. While the editor differs from it Create draft waits, because keeping the draft would overwrite the edits. */
    savedText: String? = null,
    /** In note detail: the note page's state, so a running rewrite and its result outlive these controls. Null keeps the work local to this composable. */
    tools: NoteToolsState? = null,
    /** The note's source. On a `shared_local` note Create draft asks before sending the words to a cloud connection (design share-audio-in, Q5). */
    source: String = "studio",
) {
    val confirm = rememberSendConfirm()
    // The button below names its own input `source`; this is the note's.
    val noteSource = source
    val prefs = c.appPrefs()
    val pairedServer = remember { WritingChoices.paired(c) }
    var routeVersion by remember { mutableStateOf(0) }
    var changingConnection by remember { mutableStateOf(false) }
    val textProfile = remember(routeVersion) { WritingChoices.profile(c) }
    var useServerChoice by remember { mutableStateOf(prefs.getBoolean("rewrite_use_server", textProfile == null)) }
    // The switch can only be on when a server is paired: it must never claim a server that is not there.
    val useServer = useServerChoice && pairedServer != null
    var format by remember { mutableStateOf(DraftFormat.fromId(prefs.getString("draft_format", "email").orEmpty())) }
    var tone by remember {
        mutableStateOf(prefs.getString("draft_tone", "formal").takeIf { it in setOf("clean", "casual", "formal") } ?: "formal")
    }
    var instructions by remember { mutableStateOf(prefs.getString("custom_instructions", "").orEmpty().take(2000)) }
    val localTools = rememberLocalToolsState()
    val state = tools ?: localTools
    val lane = state.draft
    val useOriginal = state.useOriginal
    val input = if (useOriginal) originalText else text
    val unsaved = if (keep != null && savedText != null) unsavedDraftMessage(text, savedText) else null
    // The state outlives this composable, so it carries the latest input for the "input changed while writing" check. In a note the page writes it
    // (the tools may be closed while the note changes); here it is written only when the state is this composable's own.
    if (tools == null) SideEffect { state.editorText = input }
    // A question that waits on Send holds what was chosen when it was asked. A change drops it, so nothing is made from old settings.
    LaunchedEffect(format, tone, instructions, useServer, useOriginal, routeVersion) { confirm.pending = null }
    var choosingFormat by remember { mutableStateOf(false) }
    var before by remember { mutableStateOf<String?>(null) }
    val busy = lane.busy
    val message = lane.message
    var speak by remember { mutableStateOf(false) }

    val formatLabel = c.getString(format.labelRes)
    val locale = androidx.compose.ui.platform.LocalConfiguration.current.locales[0]
    val formatLower = formatLabel.lowercase(locale)
    Section(c.getString(R.string.tt_section), style = GroupStyle.Primary) {
        CardBody(spacing = Spacing.s16) {
            Text(
                c.getString(R.string.tt_intro),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Box {
                ListRow(
                    c.getString(R.string.tt_format), Modifier.testTag("draft-format"), supporting = c.getString(format.hintRes), leadingIcon = Icons.Rounded.Description,
                    onClick = { if (!busy) choosingFormat = true }, supportingMaxLines = if (LocalDensity.current.fontScale > 1.3f) Int.MAX_VALUE else 2,
                    // At a large font the title and the chosen format cannot share a line without cutting a word, so the format goes below.
                    trailingBelow = LocalDensity.current.fontScale > 1.3f,
                    trailing = {
                        Text(formatLabel, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                        Icon(Icons.Rounded.ExpandMore, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    },
                )
                DropdownMenu(choosingFormat, { choosingFormat = false }) {
                    DraftFormat.picker.forEach { option ->
                        DropdownMenuItem(
                            text = { Text(c.getString(option.labelRes)) },
                            onClick = {
                                format = option
                                choosingFormat = false
                                prefs.edit().putString("draft_format", format.id).apply()
                            },
                        )
                    }
                }
            }
            Column {
                Text(c.getString(R.string.tt_tone), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                ChoiceTabs(
                    listOf("clean" to c.getString(R.string.tt_tone_natural), "casual" to c.getString(R.string.tt_tone_casual), "formal" to c.getString(R.string.tt_tone_formal)),
                    selected = tone, enabled = !busy,
                    onSelect = {
                        tone = it
                        prefs.edit().putString("draft_tone", it).apply()
                    },
                )
            }
            FormField(
                c.getString(R.string.tt_instructions), instructions, { instructions = it.take(2000) },
                singleLine = false, enabled = !busy, hint = c.getString(R.string.tt_instructions_hint),
            )
            Column {
                if (originalText != text) {
                    NoteSwitchRow(
                        c.getString(R.string.tt_use_original), useOriginal, { if (!busy) state.useOriginal = it },
                        supporting = c.getString(R.string.tt_use_original_supporting),
                    )
                }
                val serverSubtitle = if (pairedServer != null) {
                    c.getString(R.string.tt_server_paired, pairedServer.first.baseUrl.removePrefix("http://").removePrefix("https://"))
                } else {
                    c.getString(R.string.tt_server_none)
                }
                val profileSubtitle = textProfile?.name ?: c.getString(R.string.tt_no_writing_connection)
                NoteSwitchRow(
                    c.getString(R.string.tt_use_server), useServer,
                    {
                        if (!busy) {
                            useServerChoice = it
                            prefs.edit().putBoolean("rewrite_use_server", it).apply()
                        }
                    },
                    supporting = if (pairedServer == null) serverSubtitle else if (useServer) serverSubtitle else profileSubtitle,
                    enabled = pairedServer != null && !busy,
                )
                ListRow(
                    if (textProfile != null) c.getString(R.string.tt_writing_connection, textProfile.name) else c.getString(R.string.tt_choose_writing_connection),
                    supporting = if (textProfile != null) c.getString(R.string.tt_change) else c.getString(R.string.tt_pick_in_connections),
                    leadingIcon = Icons.Rounded.Tune, supportingMaxLines = 2,
                    onClick = { if (!busy) changingConnection = true },
                    divider = false,
                )
            }
            PrimaryButton(
                if (busy) c.getString(R.string.tt_writing_draft) else c.getString(R.string.tt_create_draft, formatLower),
                {
                    val source = input
                    val requestedFormat = format
                    val modelAtStart = if (useServer) "GPU server" else WritingChoices.profile(c)?.model.orEmpty()
                    val toneAtStart = tone
                    val instructionsAtStart = instructions
                    val serverAtStart = useServer
                    val appContext = c.applicationContext
                    // The claim is taken here, on the tap, and nowhere else: recomposition never reaches this line.
                    if (lane.busy) return@PrimaryButton
                    // The connection the words would go to, read now: the paired server and a connection on the user's own network name none.
                    val cloudAtTap = if (serverAtStart) null else SharedNoteSend.cloudName(WritingChoices.profile(c))
                    confirm.gate(noteSource, cloudAtTap) {
                    if (lane.busy) return@gate
                    lane.preview = null
                    lane.message = String()
                    lane.launch {
                        try {
                            // The question was answered for this connection: if the choice moved meanwhile, nothing is sent.
                            if (SharedNoteSend.applies(noteSource) && !SharedNoteSend.sameAsConfirmed(cloudAtTap, if (serverAtStart) null else SharedNoteSend.cloudName(WritingChoices.profile(appContext)))) {
                                lane.message = c.getString(R.string.shared_destination_changed)
                                return@launch
                            }
                            val baseAtStart = base?.invoke()
                            val output = TranscriptRewrite.rewrite(appContext, source, toneAtStart, serverAtStart, requestedFormat.id, instructionsAtStart, privateSession)
                            currentCoroutineContext().ensureActive()
                            if (state.editorText == source) {
                                lane.preview = DraftPreview(output, requestedFormat, source, baseAtStart, modelAtStart)
                                lane.message = appContext.getString(R.string.tt_draft_ready)
                            } else {
                                lane.message = appContext.getString(R.string.tt_input_changed)
                            }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (e: Exception) {
                            lane.message = e.message ?: appContext.getString(R.string.tt_draft_failed)
                        }
                    }
                    }
                },
                Modifier.fillMaxWidth(),
                enabled = !busy && input.isNotBlank() && unsaved == null,
            )
            SendConfirmLine(confirm)
            if (unsaved != null) Text(userText(c, unsaved), Modifier.testTag("draft-save-first"), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (busy) {
                LinearProgressIndicator(Modifier.fillMaxWidth(), color = MaterialTheme.colorScheme.primary, trackColor = BabbleScribe.colors.hairline)
            }
            if (message.isNotBlank()) {
                Text(userText(c, message), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (before != null) {
                TextAction({ apply(before!!); before = null }) { Text(c.getString(R.string.tt_revert)) }
            }
        }
        SpeechFeature(rememberSpeechEnabled(c)) {
            ListRow(
                c.getString(R.string.tt_speak), leadingIcon = Icons.AutoMirrored.Rounded.VolumeUp, onClick = { speak = !speak },
                trailing = { Icon(if (speak) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, null, tint = MaterialTheme.colorScheme.onSurfaceVariant) },
                divider = false,
            )
            if (speak) SpeakButton(c, text)
        }
    }

    lane.preview?.let { shown ->
        val result = shown.text
        var showOriginal by remember(result) { mutableStateOf(false) }
        AdaptiveAlertDialog(
            onDismissRequest = { lane.preview = null },
            title = { Text(c.getString(R.string.tt_review_title, c.getString(shown.format.labelRes).lowercase(locale))) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(Spacing.s8)) {
                    ChoiceTabs(
                        listOf("draft" to c.getString(R.string.tt_tab_draft), "original" to c.getString(R.string.tt_tab_original)),
                        selected = if (showOriginal) "original" else "draft",
                        onSelect = { showOriginal = it == "original" },
                    )
                    SelectionContainer(Modifier.fillMaxWidth().heightIn(max = 360.dp).verticalScroll(rememberScrollState())) {
                        Text(
                            if (showOriginal) shown.input else result,
                            Modifier.testTag("draft-preview"), style = documentBodyStyle(),
                        )
                    }
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.s8), verticalArrangement = Arrangement.spacedBy(Spacing.s8)) {
                        TextAction({ TranscriptActions.copy(c, result) }) { Text(c.getString(R.string.tt_copy_draft)) }
                        TextAction({ TranscriptActions.share(c, result) }) { Text(c.getString(R.string.tt_share_draft)) }
                    }
                    if (shown.format == DraftFormat.EMAIL) {
                        TextAction({ TranscriptRewrite.openEmail(c, result) }) { Text(c.getString(R.string.tt_open_email)) }
                    }
                }
            },
            confirmButton = {
                TextButton({
                    val draftBase = shown.base
                    if (keep != null && base != null) {
                        // Edits that are not saved yet would be overwritten by the kept text, whichever input the draft used.
                        val block = if (draftBase == null) c.getString(R.string.tt_cannot_keep) else unsavedDraftMessage(text, draftBase.text)
                        val draftText = result
                        val format = shown.format
                        val model = shown.model
                        lane.preview = null
                        if (block != null || draftBase == null) lane.message = block.orEmpty()
                        else lane.launch(showsBusy = false) {
                            val failure = keep(draftText, format.id, model, draftBase)
                            if (failure == null) { apply(draftText); before = null; lane.message = c.applicationContext.getString(R.string.tt_kept_version) }
                            else lane.message = failure
                        }
                    } else {
                        before = text
                        apply(result)
                        lane.preview = null
                        lane.message = c.getString(R.string.tt_applied)
                    }
                }) { Text(c.getString(R.string.tt_use_draft)) }
            },
            dismissButton = { TextButton({ lane.preview = null }) { Text(c.getString(R.string.tt_keep_original)) } },
        )
    }
    if (changingConnection) {
        // The same chooser the note's Polished tabs open, so "Change" is one step and the choice is saved where the rewrite reads it.
        val choice = remember { WritingChoices.load(c) }
        WritingConnectionChooser(
            c, choice?.target.orEmpty(), choice?.model.orEmpty(),
            onSave = { picked ->
                runCatching { WritingChoices.save(c, picked) }.onFailure { c.notice(it.message ?: c.getString(R.string.tt_check_settings)) }
                routeVersion++
            },
            onDismiss = { changingConnection = false },
        )
    }
}

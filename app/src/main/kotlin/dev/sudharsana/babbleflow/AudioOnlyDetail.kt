@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package dev.sudharsana.babbleflow

import android.content.Context
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.produceState
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import dev.sudharsana.babbleflow.ui.components.AppTopBar
import androidx.activity.compose.BackHandler
import dev.sudharsana.babbleflow.ui.components.NotesPage
import dev.sudharsana.babbleflow.ui.components.PrimaryButton
import dev.sudharsana.babbleflow.ui.components.SecondaryButton
import dev.sudharsana.babbleflow.ui.components.TextAction
import dev.sudharsana.babbleflow.ui.components.dialogNavigationBarsInsets
import dev.sudharsana.babbleflow.ui.components.documentBodyStyle
import dev.sudharsana.babbleflow.ui.theme.Spacing
import dev.sudharsana.babbleflow.ui.theme.tabular
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The small detail of a Notes row that has audio but no words: playback, Try again or Continue, Export and Delete
 * (notes-list.md, Part 3). It is the old Library recording detail without "Save part edits": a note's text is the one editable
 * copy, so saved parts are read only here. The stored English message of the recording is never shown.
 *
 * Delete keeps what Library's delete did: this phone only, or this phone and the user's own server copy through [VoiceDeletionQueue].
 */
@Composable internal fun AudioOnlyDetail(
    c: Context, record: VoiceRecording, state: RowState?, controller: StudioViewModel?, navigate: (String) -> Unit, close: () -> Unit,
) {
    val store = remember { VoiceRecordingStore.get(c) }
    val studio = controller?.state?.collectAsState()?.value
    val studioBusy = studio?.phase in ACTIVE_PHASES
    val privateSession = studio?.blocksRecover == true
    // A new transcription replaces what the Recorder holds, so a draft or an unsaved take there comes first.
    val recorderHolds = studio != null && controller.takeHeldFor("") != TakeHold.NONE
    val historyOff = record.status == "complete" && !c.appPrefs().getBoolean("save_history", true)
    val playable = record.status !in BUSY_STATES
    var message by remember(record.id) { mutableStateOf("") }
    // The id, not the recording: it is saved across a recreation or process death, and the recording is read from the one this screen shows (as NotePage does).
    var rerunningId by rememberSaveable { mutableStateOf<String?>(null) }
    val rerunning = record.takeIf { it.id == rerunningId }
    var deleting by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    fun perform(work: suspend () -> String) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                message = work()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                message = c.getString(R.string.recordings_action_failed)
            } finally {
                busy = false
            }
        }
    }

    val exportAudio = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("audio/wav")) { uri ->
        if (uri != null) {
            perform {
                withContext(Dispatchers.IO) { c.contentResolver.openOutputStream(uri)!!.use { store.exportWav(record.id, it) } }
                c.getString(R.string.notes_audio_exported)
            }
        }
    }
    val exportText = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        if (uri != null) {
            perform {
                withContext(Dispatchers.IO) { c.contentResolver.openOutputStream(uri)!!.use { store.exportText(record.id, it, lines = MeetingRuntime.get(c).hasMeetingRow(record.id)) } }
                c.getString(R.string.notes_audio_transcript_exported)
            }
        }
    }
    // Read again at the moment a new transcription runs: a take can finish while the sheet is open.
    fun recorderFree(): Boolean {
        val free = controller == null || controller.takeHeldFor("") == TakeHold.NONE
        if (!free) message = c.getString(R.string.vk_finish_last_take)
        return free
    }
    // The action is Try again or Continue, never both, and none while the take is still working.
    val actionLabel = state?.let(::rowActionLabelRes)
    fun act() {
        // A finished recording asks which route to use. An unfinished one continues with the saved flow and no sheet.
        if (record.status == "complete") rerunningId = record.id else if (recorderFree()) { controller?.recover(record); close(); navigate(Routes.STUDIO) }
    }

    BackHandler(onBack = close)
    Box(Modifier.fillMaxSize()) {
        Scaffold(
            modifier = Modifier.testTag("audio-only-detail"),
            containerColor = MaterialTheme.colorScheme.background,
            contentWindowInsets = WindowInsets(0, 0, 0, 0),
            topBar = { AppTopBar(stringResource(R.string.notes_audio_detail_title), onBack = close, backDescription = stringResource(R.string.notes_back_to_list)) },
        ) { padding ->
            Box(Modifier.padding(padding)) {
                NotesPage(lifts = true) {
                    Column(verticalArrangement = Arrangement.spacedBy(Spacing.s16)) {
                        Column(verticalArrangement = Arrangement.spacedBy(Spacing.s4)) {
                            if (state != null) Text(rowStateLabel(state), style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.onSurface)
                            Text(
                                listOf(historyDate(record.createdAt), recordingTime(record.durationMs)).joinToString(" · "),
                                style = MaterialTheme.typography.bodySmall.tabular(), color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        if (playable) RecordingPlayer(store, record)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.s12), verticalArrangement = Arrangement.spacedBy(Spacing.s8)) {
                            if (actionLabel != null) {
                                PrimaryButton(
                                    stringResource(actionLabel), ::act, Modifier.testTag("audio-action"),
                                    enabled = controller != null && !busy && !studioBusy && !privateSession && !historyOff && !recorderHolds,
                                )
                            }
                            SecondaryButton(stringResource(R.string.notes_audio_export), { exportAudio.launch("BabbleScribe-${record.id}.wav") }, enabled = record.status != "recording")
                            TextAction(
                                { deleting = true },
                                Modifier.testTag("audio-delete"),
                                enabled = studio?.sessionId != record.id || !studioBusy,
                            ) { Text(stringResource(R.string.notes_audio_delete), color = MaterialTheme.colorScheme.error) }
                        }
                        if (actionLabel != null && controller != null && studioBusy && !busy && !privateSession && !historyOff) {
                            Text(stringResource(R.string.notes_audio_wait), Modifier.testTag("audio-wait"), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        if (actionLabel != null && recorderHolds) {
                            Text(stringResource(R.string.vk_finish_last_take), Modifier.testTag("audio-held"), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        if (historyOff) {
                            Text(TranscribeAgainPlan.historyOff(c), Modifier.testTag("rerun-history-off"), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        if (privateSession) {
                            Text(userText(c, StudioController.PRIVATE_RECOVER_MESSAGE), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        if (message.isNotBlank()) {
                            Text(message, Modifier.semantics { contentDescription = message }, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        if (record.transcriptChunks > 0) SavedParts(store, record, { exportText.launch("BabbleScribe-${record.id}.txt") }, c)
                    }
                }
            }
        }
    }

    rerunning?.let { target ->
        // A recording of a shared file whose note was never written is still another person's voice: the sheet asks and polishes accordingly.
        // The read takes the repository lock and decrypts a row, so it runs off the main thread. Until it answers no sheet is shown, so nothing can be sent
        // before the source is known (fail closed); a read that fails answers as shared, the strictest source.
        val source by produceState<String?>(null, target.id) {
            value = withContext(Dispatchers.IO) { runCatching { SharedSources.of(TranscriptRepository.get(c), c, target.id, target.id) }.getOrDefault(TranscriptSource.SHARED_LOCAL) }
        }
        source?.let { resolved ->
            TranscribeAgainSheetFor(c, target, resolved, { rerunningId = null }) { override ->
                rerunningId = null
                if (recorderFree()) {
                    controller?.recover(target, override)
                    close()
                    navigate(Routes.STUDIO)
                }
            }
        }
    }
    if (deleting) {
        // The server choice shows when the manifest names a server (or one is paired and sync is on), as for a note.
        val facts by produceState<NoteDeletion.Facts?>(null, record.id) { value = NoteDeletion.takeFacts(c, record.id) }
        var alsoServer by remember { mutableStateOf(false) }
        var refusal by remember { mutableStateOf<DeleteRefusal?>(null) }
        var working by remember { mutableStateOf(false) }
        val phoneOnly = remember { PhoneOnly.isOn(c) }
        // The menu's Delete item sits where this dialog's button can land, so the confirm waits out the double tap timeout (as for a note).
        val armed = rememberArmedAfterTap()
        NoteDeleteDialog(
            offerServer = facts?.offerServer == true, alsoServer = alsoServer, refusal = refusal, enabled = facts != null && !working && armed, working = working,
            onAlsoServer = { if (armed) { alsoServer = it; refusal = null } }, serverWaits = phoneOnly,
            titleRes = R.string.notes_audio_delete_title, bodyRes = R.string.notes_audio_delete_body, keepRes = R.string.notes_audio_delete_keep,
            onConfirm = {
                working = true
                scope.launch {
                    runCatching { NoteDeletion.deleteTake(c, record.id, alsoServer, controller?.state?.value ?: RecordingRuntime.peek()?.state?.value) }
                        .onSuccess { result -> if (result == null) close() else { refusal = result; working = false } }
                        .onFailure { message = c.getString(R.string.recordings_action_failed); deleting = false }
                }
            },
            onDismiss = { deleting = false },
        )
    }
}

/** The transcript parts a recording kept, one page at a time and read only. Copy and Export stay; editing a part does not. */
@Composable private fun SavedParts(store: VoiceRecordingStore, record: VoiceRecording, onExportText: () -> Unit, c: Context) {
    var page by remember(record.id) { mutableIntStateOf(0) }
    var pageText by remember(record.id) { mutableStateOf("") }
    var pieces by remember(record.id) { mutableStateOf(listOf("")) }
    var piece by remember(record.id) { mutableIntStateOf(0) }
    // Set by Previous at the first piece of a part: the earlier part opens at its last one.
    var atEnd by remember(record.id) { mutableStateOf(false) }
    LaunchedEffect(record.id, page, record.transcriptChunks) {
        val (whole, split) = withContext(Dispatchers.IO) {
            val text = runCatching { store.text(record.id, page).text }.getOrDefault("")
            text to drawnPieces(text)
        }
        pageText = whole; pieces = split; piece = if (atEnd) split.lastIndex else 0; atEnd = false
    }
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.s8)) {
        Text(
            stringResource(R.string.notes_audio_part, page + 1, record.transcriptChunks),
            style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurface,
        )
        if (pieces.size > 1) Text(
            stringResource(R.string.notes_audio_piece, piece + 1, pieces.size),
            style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(pieces[piece.coerceIn(pieces.indices)], Modifier.testTag("audio-part-text"), style = documentBodyStyle())
        FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.s24), verticalArrangement = Arrangement.spacedBy(Spacing.s8)) {
            TextAction({ if (piece > 0) piece-- else { atEnd = true; page-- } }, enabled = piece > 0 || page > 0) { Text(stringResource(R.string.notes_audio_previous)) }
            TextAction({ if (piece + 1 < pieces.size) piece++ else page++ }, enabled = piece + 1 < pieces.size || page + 1 < record.transcriptChunks) { Text(stringResource(R.string.notes_audio_next)) }
            TextAction({ TranscriptActions.copy(c, pageText) }, enabled = pageText.isNotBlank()) { Text(stringResource(R.string.notes_audio_copy_part)) }
        }
        TextAction(onExportText) { Text(stringResource(R.string.notes_audio_export_transcript)) }
    }
}

/** The most of a part drawn at once. A stored part can be far longer than one text can be laid out. */
internal const val DRAWN_PIECE = 5_000

/** [text] in pieces of at most [limit] characters, cut after a space or a line break where one is near, and never inside a surrogate pair. */
internal fun drawnPieces(text: String, limit: Int = DRAWN_PIECE): List<String> {
    if (text.length <= limit) return listOf(text)
    val pieces = ArrayList<String>()
    var from = 0
    while (text.length - from > limit) {
        var end = from + limit
        var space = end - 1
        while (space > from + limit / 2 && !text[space].isWhitespace()) space--
        if (text[space].isWhitespace()) end = space + 1 else if (text[end - 1].isHighSurrogate()) end--
        pieces += text.substring(from, end)
        from = end
    }
    pieces += text.substring(from)
    return pieces
}

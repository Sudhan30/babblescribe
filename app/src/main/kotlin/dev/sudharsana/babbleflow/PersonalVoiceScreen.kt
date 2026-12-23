@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package dev.sudharsana.babbleflow

import dev.sudharsana.babbleflow.ui.components.GroupStyle
import dev.sudharsana.babbleflow.ui.components.SectionTone
import androidx.compose.material.icons.rounded.MicOff
import androidx.compose.material.icons.rounded.Mic
import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.RecordVoiceOver
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.ui.platform.testTag
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import dev.sudharsana.babbleflow.ui.components.ChoiceTabs
import dev.sudharsana.babbleflow.ui.components.EmptyState
import dev.sudharsana.babbleflow.ui.components.FormField
import dev.sudharsana.babbleflow.ui.components.ListRow
import dev.sudharsana.babbleflow.ui.components.NoteSwitchRow
import dev.sudharsana.babbleflow.ui.components.PrimaryButton
import dev.sudharsana.babbleflow.ui.components.Section
import dev.sudharsana.babbleflow.ui.components.SettingsColumn
import dev.sudharsana.babbleflow.ui.components.TextAction
import dev.sudharsana.babbleflow.ui.theme.Spacing
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

/**
 * Personal voice (oss only, behind [Distribution.personalVoice]): pick a saved recording, approve a clean sample of your own voice,
 * and listen to the speech generated with it. It holds what Library used to hold for the voice: [VoiceReferenceReview], [SpeechJobs]
 * and the generated speech list. Nothing here is reachable in the Play build.
 */
@Composable internal fun PersonalVoiceScreen(c: Context) {
    if (!Distribution.personalVoice) {
        SettingsColumn { EmptyState(stringResource(R.string.personal_voice_unavailable), icon = Icons.Rounded.MicOff) }
        return
    }
    val store = remember { VoiceRecordingStore.get(c) }
    val speechOn = rememberSpeechEnabled(c)
    var records by remember { mutableStateOf<List<VoiceRecording>>(emptyList()) }
    var picked by remember { mutableStateOf<String?>(null) }
    val revision by store.changes.collectAsState()
    LaunchedEffect(revision) {
        records = withContext(Dispatchers.IO) {
            runCatching {
                // Fails closed: if the notes cannot be read, nothing is offered rather than a recording that may be a shared one.
                val jobs = ShareJobs.get(c)
                // An unreadable origin list means no recording can be told from a shared one: nothing is offered.
                val known = jobs.knownIds()   // reading it is what sets an unreadable list aside
                if (jobs.originsUnreadable()) return@runCatching emptyList<VoiceRecording>()
                val shared = sharedRecordingIds(TranscriptRepository.get(c).entries()) + known
                voiceSampleCandidates(store.entries().filter { it.status !in BUSY_STATES }, shared)
            }.getOrDefault(emptyList())
        }
    }
    SettingsColumn {
        // While the server has personal voice off there is nothing to choose, so the prompt to choose a recording is not shown.
        Section(if (speechOn) stringResource(R.string.personal_voice_pick_title) else "", style = GroupStyle.Primary) {
            when {
                !speechOn -> Text(
                    stringResource(R.string.personal_voice_off),
                    Modifier.padding(vertical = Spacing.s16).testTag("personal-voice-off"),
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                records.isEmpty() -> EmptyState(stringResource(R.string.personal_voice_no_recordings), icon = Icons.Rounded.Mic, tone = SectionTone.CAPTURE)
                else -> for (record in records) {
                    val open = picked == record.id
                    ListRow(
                        historyDate(record.createdAt),
                        Modifier.semantics { stateDescription = if (open) "Expanded" else "Collapsed" },
                        supporting = recordingTime(record.durationMs),
                        onClick = { picked = if (open) null else record.id },
                        divider = !open,
                        trailing = {
                            Icon(
                                if (open) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        },
                    )
                    if (open) VoiceReferenceReview(c, store, record)
                }
            }
        }
        SpeechJobs(c, speechOn)
    }
}

/** The recordings named by a shared note. Their voice is another person's, so a voice sample is never taken from them. */
internal fun sharedRecordingIds(notes: List<TranscriptEntry>): Set<String> =
    notes.filter { !TranscriptSource.isOwnVoice(it.source) }.flatMap { listOfNotNull(it.id, it.recordingId) }.toSet()

/** The recordings the picker offers: those no shared note names. */
internal fun voiceSampleCandidates(records: List<VoiceRecording>, shared: Set<String>): List<VoiceRecording> = records.filter { it.id !in shared && it.status != VoiceRecording.DISCARDED }

/** What is still to do before "Approve my voice sample" turns on, as string ids in the order a person does them. Empty when it is ready. */
internal fun approveMissing(listened: Boolean, confirmed: Boolean, transcript: String, sentenceReady: Boolean, consentRecorded: Boolean): List<Int> = buildList {
    if (!listened) add(R.string.personal_voice_need_listen)
    if (transcript.isBlank()) add(R.string.personal_voice_need_words)
    if (!confirmed) add(R.string.personal_voice_need_confirm)
    if (!sentenceReady) add(R.string.personal_voice_need_sentence)
    else if (!consentRecorded) add(R.string.personal_voice_need_recording)
}

/** The reference languages the voice server accepts in `language`, in the order shown. The first is the default. */
internal val VOICE_REFERENCE_LANGUAGES = listOf("en", "ta")

@OptIn(ExperimentalLayoutApi::class)
@Composable internal fun VoiceReferenceReview(c: Context, store: VoiceRecordingStore, record: VoiceRecording) {
    // null while the clips are being looked for, so "No clean sample found" is only said once the search has ended.
    var candidates by remember(record.id) { mutableStateOf<List<VoiceCandidate>?>(null) }
    var selected by remember(record.id) { mutableStateOf<VoiceCandidate?>(null) }
    var transcript by remember(record.id) { mutableStateOf("") }
    var referenceLanguage by remember(record.id) { mutableStateOf(VOICE_REFERENCE_LANGUAGES.first()) }
    var confirmed by remember(record.id) { mutableStateOf(false) }
    var listened by remember(record.id) { mutableStateOf(false) }
    var message by remember(record.id) { mutableStateOf("") }
    var busy by remember(record.id) { mutableStateOf(false) }
    var challenge by remember(record.id) { mutableStateOf<ConsentChallenge?>(null) }
    var consentAudio by remember(record.id) { mutableStateOf<ByteArray?>(null) }
    var consentMs by remember(record.id) { mutableLongStateOf(0) }
    var recordingConsent by remember(record.id) { mutableStateOf(false) }
    val consentMic = remember(record.id) { AndroidStudioAudio(c) }
    val player = remember(record.id) { VoicePlayer(store, record) }
    val scope = rememberCoroutineScope()
    DisposableEffect(player) { onDispose { player.close() } }
    DisposableEffect(consentMic) { onDispose { consentMic.cancel() } }
    fun resetConsent() {
        challenge = null; consentAudio = null; consentMs = 0; recordingConsent = false
    }

    // The recording row above is the one accordion: opening it shows this review directly.
    LaunchedEffect(record.id) { candidates = withContext(Dispatchers.IO) { voiceCandidates(store, record) } }
    run {
        Column(verticalArrangement = Arrangement.spacedBy(Spacing.s12)) {
            Text(
                stringResource(R.string.l10n_st_pv_pick_clip),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.s8)) {
                for (candidate in candidates.orEmpty()) {
                    FilterChip(
                        selected == candidate,
                        { selected = candidate; confirmed = false; listened = false; player.close() },
                        label = { Text(stringResource(R.string.l10n_st_pv_range, recordingTime(candidate.startMs), recordingTime(candidate.endMs))) },
                    )
                }
            }
            if (candidates == null) {
                LinearProgressIndicator(Modifier.fillMaxWidth().testTag("voice-candidates-loading"))
                Text(stringResource(R.string.personal_voice_looking), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else if (candidates.isNullOrEmpty()) {
                Text(
                    stringResource(R.string.l10n_st_pv_no_sample),
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            selected?.let { sample ->
                val approveMissing = approveMissing(listened, confirmed, transcript, challenge?.expired() == false, consentAudio != null)
                TextAction({
                    player.close()
                    player.play(sample.startMs, sample.endMs, onError = { message = it })
                    listened = true
                }) { Text(stringResource(R.string.l10n_st_pv_listen)) }
                Text(stringResource(R.string.l10n_st_pv_language), style = MaterialTheme.typography.labelLarge)
                ChoiceTabs(
                    VOICE_REFERENCE_LANGUAGES.map { it to TranscriptionLanguages.displayName(it) },
                    referenceLanguage, { referenceLanguage = it },
                )
                FormField(stringResource(R.string.l10n_st_pv_exact_words), transcript, { transcript = it }, singleLine = false)
                NoteSwitchRow(
                    stringResource(R.string.l10n_st_pv_only_my_voice), confirmed, { confirmed = it },
                    supporting = stringResource(R.string.l10n_st_pv_reviewed),
                )
                ConsentStep(
                    challenge, recordingConsent, consentMs, busy,
                    onRequest = {
                        busy = true
                        scope.launch {
                            try {
                                resetConsent()
                                challenge = VoiceServerClient(c).consentChallenge("en")
                                message = NO_MESSAGE
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (e: Exception) {
                                message = e.userProblem(c)
                            } finally {
                                busy = false
                            }
                        }
                    },
                    onToggleRecord = {
                        if (recordingConsent) {
                            consentMic.stop()
                        } else if (challenge?.expired() == true) {
                            resetConsent()
                            message = voiceErrorMessage("consent_expired", null).orEmpty()
                        } else {
                            try {
                                consentAudio = null; consentMs = 0
                                consentMic.configure(UUID.randomUUID().toString(), false)
                                consentMic.start(
                                    onLevel = { _, ms -> consentMs = ms; if (ms >= CONSENT_STOP_MS) consentMic.stop() },
                                    onComplete = { captured ->
                                        try {
                                            consentAudio = consentWav(captured)
                                            consentMs = captured.durationMs
                                        } catch (e: Exception) {
                                            message = e.userProblem(c)
                                        } finally {
                                            captured.dispose()
                                            recordingConsent = false
                                        }
                                    },
                                    onError = { recordingConsent = false; consentMs = 0; message = it },
                                )
                                recordingConsent = true
                            } catch (e: Exception) {
                                recordingConsent = false
                                message = e.userProblem(c)
                            }
                        }
                    },
                )
                PrimaryButton(
                    if (busy) "Creating voice…" else "Approve my voice sample",
                    {
                        busy = true
                        scope.launch {
                            try {
                                val client = VoiceServerClient(c)
                                client.sync(store, record.id)
                                client.approveVoice(
                                    record, sample.startMs, sample.endMs, referenceLanguage, transcript,
                                    challenge!!.id, consentAudio!!,
                                )
                                resetConsent()
                                message = c.getString(R.string.l10n_st_pv_created)
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (_: DiscardedRecording) {
                                // It has just left the list, so there is nothing to say.
                            } catch (e: Exception) {
                                message = e.userProblem(c)
                                // The server uses the sentence up on these errors, so a fresh one is needed.
                                if (e is VoiceServerError && consumesChallenge(e.code)) resetConsent()
                            } finally {
                                busy = false
                            }
                        }
                    },
                    Modifier.fillMaxWidth(),
                    enabled = !busy && approveMissing.isEmpty() && !recordingConsent,
                )
                // Why Approve is off: what is still to do, in the order a person does it.
                if (!busy && !recordingConsent && approveMissing.isNotEmpty()) {
                    Text(
                        stringResource(R.string.personal_voice_needs, approveMissing.map { stringResource(it) }.joinToString(", ")),
                        Modifier.testTag("voice-approve-needs"), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (message.isNotBlank()) {
                Text(userText(c, message), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

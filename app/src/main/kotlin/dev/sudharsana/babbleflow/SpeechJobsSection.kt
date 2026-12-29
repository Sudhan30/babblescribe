@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package dev.sudharsana.babbleflow

import androidx.compose.material.icons.Icons
import dev.sudharsana.babbleflow.ui.components.GroupStyle
import dev.sudharsana.babbleflow.ui.components.SectionTone
import androidx.compose.material.icons.rounded.RecordVoiceOver
import android.content.Context
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.core.content.FileProvider
import dev.sudharsana.babbleflow.ui.components.EmptyState
import dev.sudharsana.babbleflow.ui.components.PrimaryButton
import dev.sudharsana.babbleflow.ui.components.Section
import dev.sudharsana.babbleflow.ui.components.TextAction
import dev.sudharsana.babbleflow.ui.theme.BabbleScribe
import dev.sudharsana.babbleflow.ui.theme.Spacing
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

private fun speechJobs(c: Context) = VoiceRecordingStore(File(c.noBackupFilesDir, "voice-jobs"), AesHistoryCipher.android())

/** The plain copy of a generated clip that Share hands to another app. Delete removes it too. */
private fun sharedSpeechFile(c: Context, id: String) = File(c.cacheDir, "voice-exports/BabbleScribe-generated-$id.wav")

private fun savedSpeechJobs(c: Context): List<JSONObject> {
    val store = speechJobs(c)
    return store.root.listFiles().orEmpty()
        .filter { it.isDirectory }
        .map { JsonGuard.objectValue(String(store.read(it.name, "manifest"))) }
        .sortedByDescending { it.optLong("created_at") }
}

/** The words shown for a job's state. The stored value stays the raw one; an unknown or empty value reads "unknown". */
internal fun jobStatusLabel(status: String) = when (status) {
    "pending" -> R.string.l10n_st_sj_status_pending
    "queued" -> R.string.l10n_st_sj_status_queued
    "running" -> R.string.l10n_st_sj_status_running
    "complete" -> R.string.l10n_st_sj_status_complete
    "failed" -> R.string.l10n_st_sj_status_failed
    "interrupted" -> R.string.l10n_st_sj_status_interrupted
    "cancelled" -> R.string.l10n_st_sj_status_cancelled
    else -> R.string.l10n_st_sj_status_unknown
}

/** The label of the Generate speech button: the busy wording while the job is being queued. */
internal fun speakButtonLabel(busy: Boolean) = if (busy) R.string.l10n_st_sj_queuing else R.string.l10n_st_sj_generate

/** What the section says when a check or download fails. A job that failed or ran out of time has its own sentence, never the server's words. */
internal fun jobProblem(c: Context, e: Throwable): String =
    if (e is JobNotDone) c.getString(if (e.timedOut) R.string.l10n_st_sj_job_slow else R.string.l10n_st_sj_job_failed) else e.shownProblem(c)

/** The label of the check button on a saved job: "Download again" once the audio is already on the phone. */
internal fun fetchButtonLabel(hasAudio: Boolean) = if (hasAudio) R.string.l10n_st_sj_again else R.string.l10n_st_sj_check

@OptIn(ExperimentalLayoutApi::class)
@Composable internal fun SpeakButton(c: Context, text: String) {
    var voices by remember { mutableStateOf<List<JSONObject>>(emptyList()) }
    var selected by remember { mutableStateOf<JSONObject?>(null) }
    var message by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(Unit) {
        try {
            voices = VoiceServerClient(c).voices()
            selected = voices.firstOrNull()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            message = e.shownProblem(c)
        }
    }
    Column(Modifier.padding(top = Spacing.s8), verticalArrangement = Arrangement.spacedBy(Spacing.s12)) {
        if (voices.isEmpty()) {
            Text(
                stringResource(R.string.personal_voice_sample_empty),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.s8)) {
            for (voice in voices) {
                FilterChip(
                    selected?.optString("id") == voice.getString("id"), { selected = voice },
                    label = { Text(voice.getString("name")) },
                )
            }
        }
        PrimaryButton(
            stringResource(speakButtonLabel(busy)),
            {
                busy = true
                scope.launch {
                    try {
                        val voice = selected!!
                        val id = UUID.randomUUID().toString()
                        val client = VoiceServerClient(c)
                        val local = JSONObject().put("id", id).put("text", text).put("voice_id", voice.getString("id"))
                            .put("language", voice.getString("language")).put("server", client.serverUrl)
                            .put("status", "pending").put("created_at", System.currentTimeMillis())
                        speechJobs(c).importMember(id, "manifest", local.toString().toByteArray())
                        client.submit("speech", text, voice.getString("language"), voice.getString("id"), id = id)
                        message = c.getString(R.string.personal_voice_queued)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (e: Exception) {
                        message = e.shownProblem(c)
                    } finally {
                        busy = false
                    }
                }
            },
            Modifier.fillMaxWidth(),
            enabled = selected != null && !busy && text.isNotBlank(),
        )
        if (message.isNotBlank()) {
            Text(message, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable internal fun SpeechJobs(c: Context, speechOn: Boolean, loadJobs: (Context) -> List<JSONObject> = ::savedSpeechJobs) {
    var jobs by remember { mutableStateOf<List<JSONObject>>(emptyList()) }
    var message by remember { mutableStateOf("") }
    var revision by remember { mutableIntStateOf(0) }
    val scope = rememberCoroutineScope()
    val generated = remember { VoiceRecordingStore(File(c.noBackupFilesDir, "generated-speech"), AesHistoryCipher.android()) }
    var exporting by remember { mutableStateOf<String?>(null) }
    // A check or download still running for a deleted job is stopped, and writes nothing back.
    val fetches = remember { mutableMapOf<String, Job>() }
    val deleted = remember { mutableSetOf<String>() }
    var serverCopy by remember { mutableStateOf("") }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("audio/wav")) { uri ->
        val id = exporting
        if (uri != null && id != null) {
            scope.launch {
                runCatching {
                    withContext(Dispatchers.IO) { c.contentResolver.openOutputStream(uri)!!.use { generated.exportWav(id, it) } }
                }.onFailure { message = it.shownProblem(c) }
            }
        }
    }
    LaunchedEffect(revision) { jobs = withContext(Dispatchers.IO) { loadJobs(c) } }
    // Hidden while the server has speech off, unless speech made earlier is still on this phone.
    if (!Distribution.personalVoice || (!speechOn && jobs.isEmpty() && serverCopy.isBlank())) return

    Section(
        stringResource(R.string.l10n_st_sj_title),
        action = { TextAction({ revision++ }) { Text(stringResource(R.string.l10n_st_sj_refresh)) } }, style = GroupStyle.Primary,
    ) {
        if (message.isNotBlank()) {
            Text(
                message, Modifier.padding(top = Spacing.s12),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (serverCopy.isNotBlank()) {
            Text(
                serverCopy, Modifier.padding(top = Spacing.s12),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (jobs.isEmpty()) {
            EmptyState(stringResource(R.string.l10n_st_sj_empty), icon = Icons.Rounded.RecordVoiceOver, tone = SectionTone.WRITING)
        }
        for (job in jobs) {
            val id = job.getString("id")
            var status by remember(id) { mutableStateOf(job.optString("status")) }
            var local by remember(id, revision) { mutableStateOf(runCatching { generated.get(id) }.getOrNull()) }
            Column(Modifier.padding(vertical = Spacing.s16), verticalArrangement = Arrangement.spacedBy(Spacing.s8)) {
                Text(
                    stringResource(R.string.l10n_st_sj_synthetic, job.optString("language"), stringResource(jobStatusLabel(status))),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(job.getString("text").take(160), style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
                if (local?.status == "synthetic") {
                    RecordingPlayer(generated, local!!)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.s8), verticalArrangement = Arrangement.spacedBy(Spacing.s8)) {
                        TextAction({ exporting = id; export.launch("BabbleScribe-generated-$id.wav") }) { Text(stringResource(R.string.l10n_st_sj_save)) }
                        TextAction({
                            scope.launch {
                                try {
                                    val file = withContext(Dispatchers.IO) {
                                        sharedSpeechFile(c, id).also { file ->
                                            file.parentFile?.mkdirs()
                                            file.outputStream().use { generated.exportWav(id, it) }
                                        }
                                    }
                                    val uri = FileProvider.getUriForFile(c, "${c.packageName}.fileprovider", file)
                                    if (id in deleted) return@launch
                                    c.startActivity(
                                        Intent.createChooser(
                                            Intent(Intent.ACTION_SEND).setType("audio/wav")
                                                .putExtra(Intent.EXTRA_STREAM, uri)
                                                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),
                                            c.getString(R.string.l10n_st_sj_share_chooser),
                                        ),
                                    )
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (e: Exception) {
                                    message = e.shownProblem(c)
                                } finally {
                                    // A Share that was still writing when Delete was tapped leaves no plain copy.
                                    if (id in deleted) sharedSpeechFile(c, id).delete()
                                }
                            }
                        }) { Text(stringResource(R.string.l10n_st_sj_share)) }
                    }
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.s8), verticalArrangement = Arrangement.spacedBy(Spacing.s8)) {
                    TextAction({
                        fetches[id] = scope.launch {
                            try {
                                val client = VoiceServerClient(c)
                                if (client.serverUrl != job.getString("server")) throw UserFacing(c.getString(R.string.l10n_st_sj_pair_original))
                                client.submit("speech", job.getString("text"), job.getString("language"), job.getString("voice_id"), id = id)
                                val done = client.waitForJob(id) { status = it.takeIf { s -> s in KNOWN_JOB_STATUSES } ?: "unknown" }
                                status = done.getString("status").takeIf { it in KNOWN_JOB_STATUSES } ?: "unknown"
                                local = client.downloadSpeech(id)
                                job.put("status", status)
                                speechJobs(c).importMember(id, "manifest", job.toString().toByteArray())
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (e: Exception) {
                                message = jobProblem(c, e)
                            } finally {
                                // A download that was already writing when Delete was tapped leaves nothing behind.
                                if (id in deleted) runCatching { generated.delete(id); speechJobs(c).delete(id) }
                            }
                        }
                    }) { Text(stringResource(fetchButtonLabel(local != null))) }
                    TextAction({
                        scope.launch {
                            runCatching {
                                val client = VoiceServerClient(c)
                                if (client.serverUrl != job.getString("server")) throw UserFacing(c.getString(R.string.l10n_st_sj_pair_original))
                                client.cancel(id)
                                status = "cancelled"
                                job.put("status", status)
                                if (id !in deleted) speechJobs(c).importMember(id, "manifest", job.toString().toByteArray())
                            }.onFailure { message = it.shownProblem(c) }
                        }
                    }) { Text(stringResource(R.string.l10n_st_sj_cancel)) }
                    TextAction({
                        deleted += id
                        fetches.remove(id)?.cancel()
                        scope.launch {
                            // The phone's copies go first: no server, pairing or network can keep them here.
                            runCatching {
                                generated.delete(id)
                                val shared = sharedSpeechFile(c, id)
                                // A plain copy that cannot be removed keeps the job, so Delete can be tapped again.
                                if (!shared.delete() && shared.exists()) {
                                    deleted -= id
                                    message = c.getString(R.string.recordings_action_failed)
                                    revision++
                                    return@launch
                                }
                                speechJobs(c).delete(id)
                            }.onFailure {
                                deleted -= id
                                message = it.shownProblem(c)
                                return@launch
                            }
                            revision++
                            try {
                                val client = VoiceServerClient(c)
                                check(client.serverUrl == job.getString("server"))
                                client.cancel(id)
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (_: Exception) {
                                serverCopy = c.getString(R.string.speech_server_copy_may_remain)
                            }
                        }
                    }) { Text(stringResource(if (local != null) R.string.l10n_st_sj_delete else R.string.delete)) }
                }
            }
            HorizontalDivider(color = BabbleScribe.colors.hairline)
        }
    }
}

/** Job states the app understands. Anything else a server sends is shown as "unknown", never as raw text. */
internal val KNOWN_JOB_STATUSES=setOf("queued","running","complete","failed","interrupted","cancelled")

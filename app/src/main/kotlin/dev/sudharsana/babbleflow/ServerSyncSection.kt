@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package dev.sudharsana.babbleflow

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import dev.sudharsana.babbleflow.ui.components.CardBody
import dev.sudharsana.babbleflow.ui.components.GroupStyle
import dev.sudharsana.babbleflow.ui.components.NoteSwitchRow
import dev.sudharsana.babbleflow.ui.components.SecondaryButton
import dev.sudharsana.babbleflow.ui.components.Section
import dev.sudharsana.babbleflow.ui.components.TextAction
import dev.sudharsana.babbleflow.ui.theme.BabbleScribe
import dev.sudharsana.babbleflow.ui.theme.Spacing
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/**
 * Saved recordings and the user's own GPU server: the sync switch, Sync now and Restore. It lives on the GPU server screen
 * (it was Library's "Private server" section). Every call goes through [VoiceServerClient], which refuses under On this phone only
 * ([PhoneOnly.require]), so this section needs no gate of its own.
 */
@Composable internal fun ServerSyncSection(c: Context) {
    val store = remember { VoiceRecordingStore.get(c) }
    var syncEnabled by remember { mutableStateOf(c.appPrefs().getBoolean("voice_server_sync", true)) }
    var message by remember { mutableStateOf("") }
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
                message = e.userProblem(c)
            } finally {
                busy = false
            }
        }
    }

    Section(stringResource(R.string.server_sync_section), style = GroupStyle.Primary) {
        CardBody(spacing = Spacing.s12) {
            NoteSwitchRow(
                stringResource(R.string.server_sync_title), syncEnabled,
                { enabled ->
                    syncEnabled = enabled
                    c.appPrefs().edit().putBoolean("voice_server_sync", enabled).apply()
                },
                supporting = stringResource(R.string.server_sync_needs),
            )
            if (busy) {
                LinearProgressIndicator(
                    Modifier.fillMaxWidth(), color = MaterialTheme.colorScheme.primary,
                    trackColor = BabbleScribe.colors.hairline,
                )
            }
            if (message.isNotBlank()) {
                Text(
                    message,
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(Spacing.s12), verticalArrangement = Arrangement.spacedBy(Spacing.s8),
            ) {
                SecondaryButton(
                    stringResource(R.string.server_sync_now),
                    {
                        perform {
                            VoiceDeletionQueue.drain(c)
                            val client = VoiceServerClient(c)
                            // The count is how many recordings were checked and brought up to date in this run (the server skips chunks it already has); with syncing switched off none are, and it says 0.
                            var synced = 0
                            var skipped = 0
                            if (c.appPrefs().getBoolean("voice_server_sync", true)) {
                                val staying = NoteDeletion.stayingFromSync(c)
                                // Not told apart yet (the first start after an update): nothing goes now, and a later pass takes it up.
                                if (staying == null) runCatching { VoiceSyncWorker.schedule(c) }
                                else VoiceSyncWorker.syncRecords(store, { false }, staying) { id ->
                                    try { client.sync(store, id); synced++ }
                                    catch (elsewhere: OtherServerRecording) { skipped++; throw elsewhere }
                                }
                            }
                            if (skipped == 0) c.getString(R.string.server_synced_count, synced)
                            else c.getString(R.string.server_synced_some_skipped, synced, skipped)
                        }
                    },
                    enabled = !busy,
                )
                TextAction(
                    {
                        perform {
                            val client = VoiceServerClient(c)
                            val remote = client.remoteRecordings()
                            // A recording queued for server delete is not restored: the user deleted it.
                            val wanted = VoiceDeletionQueue.restorable(remote, VoiceDeletionQueue.queuedIds(c))
                            // One that fails does not stop the rest; the count of those that did is told.
                            var failed = 0
                            for (record in wanted) {
                                try { client.restore(store, record) }
                                catch (cancelled: CancellationException) { throw cancelled }
                                catch (e: Exception) { failed++ }
                            }
                            if (failed == 0) c.getString(R.string.server_restored, wanted.size)
                            else c.getString(R.string.server_restore_some_failed, wanted.size - failed, failed)
                        }
                    },
                    enabled = !busy,
                ) { Text(stringResource(R.string.server_restore_button)) }
            }
        }
    }
}

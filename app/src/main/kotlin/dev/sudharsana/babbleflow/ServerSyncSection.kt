@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package dev.sudharsana.babbleflow

import dev.sudharsana.babbleflow.ui.components.AppProgress
import android.content.Context
import android.content.SharedPreferences
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import dev.sudharsana.babbleflow.ui.components.CardBody
import dev.sudharsana.babbleflow.ui.components.GroupStyle
import dev.sudharsana.babbleflow.ui.components.NoteSwitchRow
import dev.sudharsana.babbleflow.ui.components.SecondaryButton
import dev.sudharsana.babbleflow.ui.components.Section
import dev.sudharsana.babbleflow.ui.components.TextAction
import dev.sudharsana.babbleflow.ui.theme.Spacing
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Saved recordings and the user's own GPU server: the sync switch, Sync now and Restore. It lives on the GPU server screen
 * (it was Library's "Private server" section). Every call goes through [VoiceServerClient], which refuses under On this phone only
 * ([PhoneOnly.require]), so this section needs no gate of its own.
 */
@Composable internal fun ServerSyncSection(c: Context) {
    val app = c.applicationContext
    val store = remember { VoiceRecordingStore.get(c) }
    var syncEnabled by remember { mutableStateOf(c.appPrefs().getBoolean("voice_server_sync", true)) }
    val busy = ServerJobs.busy
    val message = ServerJobs.message?.invoke(c).orEmpty()
    // The OK can be given while this screen is up, so the line follows the stored flows.
    var waitsForOk by remember { mutableStateOf(VoiceSyncWorker.awaitsOk(c)) }
    var needsTap by remember { mutableStateOf(UnattendedSync.pairedNeedsTap(c)) }
    DisposableEffect(Unit) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
            waitsForOk = VoiceSyncWorker.awaitsOk(c)
            needsTap = UnattendedSync.pairedNeedsTap(c)
        }
        c.appPrefs().registerOnSharedPreferenceChangeListener(listener)
        onDispose { c.appPrefs().unregisterOnSharedPreferenceChangeListener(listener) }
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
            // With an http address nothing syncs by itself, OK or not, so only that is said.
            if (syncEnabled && (needsTap || waitsForOk)) {
                Text(
                    stringResource(if (needsTap) R.string.server_sync_needs_https else R.string.server_sync_waits_ok),
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (busy) {
                AppProgress(Modifier.fillMaxWidth())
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
                        ServerJobs.start {
                            VoiceDeletionQueue.drain(app, acting = true)
                            val client = VoiceServerClient(app)
                            // The count is how many recordings were checked and brought up to date in this run (the server skips chunks it already has); with syncing switched off none are, and it says 0.
                            var synced = 0
                            var skipped = 0
                            var notTold = false
                            if (app.appPrefs().getBoolean("voice_server_sync", true)) {
                                val staying = NoteDeletion.stayingFromSync(app)
                                // Not told apart yet (the first start after an update): nothing goes now, and a later pass takes it up.
                                if (staying == null) {
                                    notTold = true
                                    runCatching { VoiceSyncWorker.schedule(app) }
                                } else VoiceSyncWorker.syncRecords(store, { false }, staying) { id ->
                                    try { client.sync(store, id); synced++ }
                                    catch (elsewhere: OtherServerRecording) { skipped++; throw elsewhere }
                                }
                            }
                            val said: (Context) -> String = { shown ->
                                if (notTold) shown.getString(R.string.server_sync_not_ready)
                                else if (skipped == 0) shown.getString(R.string.server_synced_count, synced)
                                else shown.getString(R.string.server_synced_some_skipped, synced, skipped)
                            }
                            said
                        }
                    },
                    enabled = !busy,
                )
                TextAction(
                    {
                        ServerJobs.start {
                            val wipes = store.wipes
                            val client = VoiceServerClient(app)
                            val remote = client.remoteRecordings()
                            // A recording queued for server delete is not restored: the user deleted it.
                            val wanted = VoiceDeletionQueue.restorable(remote, VoiceDeletionQueue.queuedIds(app))
                            // One that fails does not stop the rest; the count of those that did is told.
                            var restored = 0
                            var failed = 0
                            for (record in wanted) {
                                // Delete all ends it. A recording deleted while it runs stays deleted.
                                if (store.wipes != wipes) break
                                if (record.id in VoiceDeletionQueue.queuedIds(app)) continue
                                try { client.restore(store, record, wipes); restored++ }
                                catch (cancelled: CancellationException) { throw cancelled }
                                catch (e: Exception) { failed++ }
                            }
                            val deleted = store.wipes != wipes
                            val said: (Context) -> String = { shown ->
                                if (deleted) ""
                                else if (failed == 0) shown.getString(R.string.server_restored, restored)
                                else shown.getString(R.string.server_restore_some_failed, restored, failed)
                            }
                            said
                        }
                    },
                    enabled = !busy,
                ) { Text(stringResource(R.string.server_restore_button)) }
            }
        }
    }
}

/**
 * Sync now and Restore run here and not in the screen's scope, so leaving the screen or rotating the phone does not stop them, and the result
 * shows on return. It does not outlive the process: tapping the button again then does the rest.
 */
internal object ServerJobs {
    var busy by mutableStateOf(false)
        private set
    /** What the last run said, worded when it is shown. */
    var message by mutableStateOf<((Context) -> String)?>(null)
        private set
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /** Runs [work] off the screen thread. Ignored while a run is under way. */
    fun start(work: suspend () -> (Context) -> String) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                message = withContext(Dispatchers.IO) { work() }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                message = { e.userProblem(it) }
            } finally {
                busy = false
            }
        }
    }

    /** Test only: tests share one process. */
    @androidx.annotation.VisibleForTesting internal fun resetForTest() {
        scope.coroutineContext.cancelChildren()
        busy = false
        message = null
    }
}

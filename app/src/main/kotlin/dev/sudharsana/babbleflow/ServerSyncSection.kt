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
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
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
            // With an http address nothing syncs by itself, OK or not, so only that is said. A server delete waits for the tap with the switch off too.
            // A delete can also be held for an earlier server with an http address.
            val heldDeletes = remember(busy, needsTap) { VoiceDeletionQueue.heldForTap(c) }
            val deletesWait = heldDeletes || remember(busy, needsTap) { needsTap && VoiceDeletionQueue.queuedIds(c).isNotEmpty() }
            if ((syncEnabled && (needsTap || waitsForOk)) || deletesWait) {
                Text(
                    stringResource(if (needsTap || heldDeletes) R.string.server_sync_needs_https else R.string.server_sync_waits_ok),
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
                            val deleted = VoiceDeletionQueue.drain(app, acting = true)
                            // Stopped since the tap (the address changed): no client is built with what is paired now.
                            currentCoroutineContext().ensureActive()
                            val client = VoiceServerClient(app)
                            // The count is how many recordings were checked and brought up to date in this run (the server skips chunks it already has); with syncing switched off none are, and it says 0.
                            var synced = 0
                            var skipped = 0
                            var notTold = false
                            var failure: Exception? = null
                            if (app.appPrefs().getBoolean("voice_server_sync", true)) {
                                val staying = NoteDeletion.stayingFromSync(app)
                                // Not told apart yet (the first start after an update): nothing goes now, and a later pass takes it up.
                                if (staying == null) {
                                    notTold = true
                                    runCatching { VoiceSyncWorker.schedule(app) }
                                } else try {
                                    VoiceSyncWorker.syncRecords(store, { false }, staying) { id ->
                                        try { client.sync(store, id); synced++ }
                                        catch (elsewhere: OtherServerRecording) { skipped++; throw elsewhere }
                                    }
                                }
                                catch (cancelled: CancellationException) { throw cancelled }
                                catch (e: Exception) { failure = e }
                            }
                            val said: (Context) -> String = { shown ->
                                val failed = failure
                                listOfNotNull(
                                    if (notTold) shown.getString(R.string.server_sync_not_ready)
                                    // After a failure the count is said only when it says something.
                                    else if (failed != null && synced == 0) null
                                    else if (skipped == 0) shown.getString(R.string.server_synced_count, synced)
                                    else shown.getString(R.string.server_synced_some_skipped, synced, skipped),
                                    failed?.userProblem(shown),
                                    // Last, so a run that left a delete behind never ends in what was synced.
                                    if (deleted) null else shown.getString(R.string.server_deletes_waiting),
                                ).joinToString("\n")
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
                            val deletions = store.deletionMark()
                            val client = VoiceServerClient(app)
                            val remote = client.remoteRecordings()
                            // A recording queued for server delete is not restored: the user deleted it.
                            val wanted = VoiceDeletionQueue.restorable(remote, VoiceDeletionQueue.queuedIds(app))
                            // One that fails does not stop the rest; the count of those that did is told.
                            var restored = 0
                            var failed = 0
                            var stopped: Exception? = null
                            for (record in wanted) {
                                // Delete all ends it. A recording deleted while it runs stays deleted.
                                if (store.wipes != wipes) break
                                if (record.id in VoiceDeletionQueue.queuedIds(app) || store.deletedSince(record.id, deletions)) continue
                                try {
                                    client.restore(store, record, wipes, deletions = deletions)
                                    if (!store.deletedSince(record.id, deletions)) restored++
                                }
                                catch (cancelled: CancellationException) { throw cancelled }
                                catch (e: Exception) {
                                    // No room, no network or a server that takes nothing: the next recording would only meet the same. A 404 here is
                                    // this recording's own (a part of it never arrived): the list was just answered, so the library is there.
                                    val ownGap = e is VoiceServerError && e.status == 404
                                    if (e is LowStorage || !ownGap && VoiceSyncWorker.meetsEveryRecording(e)) { stopped = e; break }
                                    failed++
                                }
                            }
                            val wiped = store.wipes != wipes
                            val said: (Context) -> String = { shown ->
                                if (wiped) ""
                                else listOfNotNull(
                                    if (failed == 0) shown.getString(R.string.server_restored, restored)
                                    else shown.getString(R.string.server_restore_some_failed, restored, failed),
                                    stopped?.let { why -> if (why is LowStorage) shown.localProblem(why.message.orEmpty()) else why.userProblem(shown) },
                                ).joinToString("\n")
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

    /** Ends a run under way: what it was started for is no longer there. */
    fun stop() { scope.coroutineContext.cancelChildren() }

    /** Test only: tests share one process. */
    @androidx.annotation.VisibleForTesting internal fun resetForTest() {
        scope.coroutineContext.cancelChildren()
        busy = false
        message = null
    }
}

package dev.sudharsana.babbleflow

import android.content.Context
import androidx.work.*
import kotlinx.coroutines.CancellationException
import java.util.concurrent.TimeUnit

/** Durable network-constrained retry. No foreground microphone is held while a backup waits for Wi-Fi. */
class VoiceSyncWorker(c:Context,params:WorkerParameters):CoroutineWorker(c,params) {
    override suspend fun doWork():Result=sync(applicationContext) {isStopped}
    companion object {
        const val WORK_NAME="voice-sync"
        /** Answers that trying again will not change: the token is refused, or the server has no such route. */
        private val NOT_OFFERED=setOf(401,403,404)
        /**
         * One pass of the recording sync. On this phone only pauses it: nothing is uploaded or deleted, no client is built, and the work ends
         * as a success so it does not back off and retry; turning the switch off schedules it again ([PhoneOnly.set]).
         *
         * It runs for whoever has a paired server, whichever speech service they use. A pass that cannot succeed as things are (no server paired,
         * no usable token, a token the server refuses, a server without the recordings feature) ends as a success, so it does not back off and retry:
         * the next recording or app start schedules another. While a server delete still waits, such a pass is retried, so the delete is not left behind.
         * Nothing is uploaded while a step of the paired server waits for the person's OK ([awaitsOk]); waiting deletes are still sent.
         */
        internal suspend fun sync(c:Context,stopped:()->Boolean):Result {
            if(PhoneOnly.isOn(c))return Result.success()
            var deletionsComplete=false
            /** The end of a pass that uploads nothing more: finished, unless a server delete still waits. */
            fun ended()=if(deletionsComplete)Result.success() else Result.retry()
            try {
                deletionsComplete=VoiceDeletionQueue.drain(c)
                if(!c.appPrefs().getBoolean("voice_server_sync",true))return Result.success()
                // The paired connection, which is what the client sends to: never the selected speech service's mirror ([ServerConfig.load]).
                val client=try {VoiceServerClient(c)} catch(cancelled:CancellationException) {throw cancelled} catch(_:Exception) {return ended()}
                if(awaitsOk(c))return ended()
                val store=VoiceRecordingStore.get(c)
                if(!syncRecords(store,stopped) {client.sync(store,it)})return Result.retry()
                return ended()
            } catch(cancelled:CancellationException) {throw cancelled}
            catch(_:NoRecordingLibrary) {return ended()}
            catch(e:VoiceServerError) {return if(e.status in NOT_OFFERED)ended() else Result.retry()}
            catch(_:Exception) {return Result.retry()}
        }
        /** Whether a step of the paired server, in any of the three flows, is held: its address changed and the person has not agreed yet. */
        private fun awaitsOk(c:Context):Boolean {
            val p=c.appPrefs()
            return SpeechFlows.read(p).steps.any {it.target==PAIRED_SERVER_ID && it.held} ||
                PolishFlows.read(p).steps.any {it.target==PAIRED_SERVER_ID && it.held} ||
                SpeakerFlows.read(p).steps.any {it.target==PAIRED_SERVER_ID && it.held}
        }
        /** Runs [write], a write of a flow. When it ends the paired server's wait for an OK, the sync that waited is scheduled. */
        internal fun <T> resumingAfterOk(c:Context,write:()->T):T {
            val waited=awaitsOk(c)
            val result=write()
            if(waited && !awaitsOk(c))runCatching {schedule(c)}
            return result
        }
        /**
         * Uploads each saved recording through [upload]. Returns false when [stopped] asks for a stop. A note deleted after the
         * snapshot takes its folder: that one is skipped and the rest carry on. Any other failure is thrown.
         */
        internal suspend fun syncRecords(store:VoiceRecordingStore,stopped:()->Boolean,upload:suspend (String)->Unit):Boolean {
            for(record in store.entries().filter {it.status !in setOf("recording","restoring",VoiceRecording.DISCARDED)}) {
                if(stopped())return false
                try {upload(record.id)}
                catch(cancelled:CancellationException) {throw cancelled}
                catch(_:DiscardedRecording) {}   // marked after the snapshot: skipped, never retried
                catch(_:OtherServerRecording) {}   // stays on this phone: the rest still sync
                catch(e:Exception) {if(store.exists(record.id))throw e}
            }
            return true
        }
        fun schedule(c:Context) {
            val request=OneTimeWorkRequestBuilder<VoiceSyncWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL,30,TimeUnit.SECONDS).build()
            WorkManager.getInstance(c).enqueueUniqueWork(WORK_NAME,ExistingWorkPolicy.REPLACE,request)
        }
    }
}

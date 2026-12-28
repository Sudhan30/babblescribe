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
         * the next recording or app start schedules another.
         */
        internal suspend fun sync(c:Context,stopped:()->Boolean):Result {
            if(PhoneOnly.isOn(c))return Result.success()
            try {
                val deletionsComplete=VoiceDeletionQueue.drain(c)
                if(!c.appPrefs().getBoolean("voice_server_sync",true))return Result.success()
                // The paired connection, which is what the client sends to: never the selected speech service's mirror ([ServerConfig.load]).
                val client=try {VoiceServerClient(c)} catch(cancelled:CancellationException) {throw cancelled} catch(_:Exception) {return Result.success()}
                val store=VoiceRecordingStore.get(c)
                if(!syncRecords(store,stopped) {client.sync(store,it)})return Result.retry()
                return if(deletionsComplete)Result.success() else Result.retry()
            } catch(cancelled:CancellationException) {throw cancelled}
            catch(_:NoRecordingLibrary) {return Result.success()}
            catch(e:VoiceServerError) {return if(e.status in NOT_OFFERED)Result.success() else Result.retry()}
            catch(_:Exception) {return Result.retry()}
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

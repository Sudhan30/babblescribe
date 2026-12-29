package dev.sudharsana.babbleflow

import android.content.Context
import androidx.work.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject
import java.io.FileNotFoundException
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Where the recording sync may send with nobody acting: an https address, or this phone itself, which nothing leaves (decided on 2026-12-28).
 * An http address anywhere else waits for Sync now.
 */
internal object UnattendedSync {
    private val LOOPBACK_V4=Regex("127\\.[0-9]{1,3}\\.[0-9]{1,3}\\.[0-9]{1,3}")
    private val LOOPBACK:(String)->Boolean={it=="localhost" || it=="::1" || LOOPBACK_V4.matches(it)}
    /** A seam for tests, whose fake server is on this machine and has to stand for one elsewhere. */
    internal var isThisPhone=LOOPBACK
    internal fun resetForTest() {isThisPhone=LOOPBACK}
    /** Decided from the address as OkHttp reads it, never from how it starts. One that cannot be read is not allowed. */
    fun allows(address:String):Boolean {
        val url=address.trim().toHttpUrlOrNull() ?: return false
        return url.isHttps || isThisPhone(url.host)
    }
    /** Whether the paired server is one that only a tap syncs to. False with no server paired. */
    fun pairedNeedsTap(c:Context):Boolean {
        val address=Connections.get(c,PAIRED_SERVER_ID)?.baseUrl ?: return false
        return address.trim().toHttpUrlOrNull()!=null && !allows(address)
    }
}

/** A recording's manifest cannot be read, so the list of recordings is not whole. */
internal class UnreadableRecording(cause:Exception):IllegalStateException(cause)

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
         * Nobody acts here, so only an address [UnattendedSync] allows is sent to; the rest, deletes included, waits for Sync now and the pass succeeds.
         * Nothing is uploaded while a step of the paired server waits for the person's OK ([awaitsOk]); waiting deletes are still sent.
         * Audio that a deleted note left behind stays on the phone ([NoteDeletion.stayingFromSync]); until that can be told, the pass is retried.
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
                // The address that would be sent to, asked before the first request.
                if(!UnattendedSync.allows(client.serverUrl))return ended()
                if(awaitsOk(c))return ended()
                val staying=NoteDeletion.stayingFromSync(c) ?: return Result.retry()
                val store=VoiceRecordingStore.get(c)
                if(!syncRecords(store,stopped,staying) {client.sync(store,it)})return Result.retry()
                return ended()
            } catch(cancelled:CancellationException) {throw cancelled}
            catch(_:NoRecordingLibrary) {return ended()}
            catch(e:VoiceServerError) {return if(e.status in NOT_OFFERED || !canPass(e))ended() else Result.retry()}
            // What cannot end differently is not tried again by itself: every retry would send all the manifests and words once more.
            catch(e:Exception) {return if(canPass(e))Result.retry() else ended()}
        }
        /** The steps of the three flows as stored. Null for one that is stored but cannot be read. */
        private fun storedSteps(c:Context):List<List<FlowStep>?> {
            val p=c.appPrefs()
            fun stored(key:String,parse:(JSONObject)->List<FlowStep>?):List<FlowStep>? {
                val text=p.getString(key,null) ?: return emptyList()
                return runCatching {parse(JsonGuard.objectValue(text))}.getOrNull()
            }
            return listOf(
                stored(SpeechFlows.KEY) {json->SpeechFlow.fromJson(json).takeIf {it.version==2}?.steps},
                stored(PolishFlows.KEY) {PolishFlow.fromJson(it).steps},
                stored(SpeakerFlows.KEY) {SpeakerFlow.fromJson(it).steps},
            )
        }
        private fun FlowStep.heldPaired()=target==PAIRED_SERVER_ID && held
        /**
         * Whether a step of the paired server, in any of the three flows, is held: its address changed and the person has not agreed yet. A flow
         * that cannot be read may hold one, so it counts.
         */
        internal fun awaitsOk(c:Context):Boolean=storedSteps(c).any {steps->steps==null || steps.any {it.heldPaired()}}
        /**
         * Runs [write], a write of a flow. When it confirms a held step of the paired server and no other is held, the sync that waited is
         * scheduled. Removing a held step schedules nothing: the next normal trigger syncs.
         */
        internal fun <T> resumingAfterOk(c:Context,write:()->T):T {
            val held=storedSteps(c).map {steps->steps.orEmpty().filter {it.heldPaired()}}
            val result=write()
            val confirmed=storedSteps(c).withIndex().any {(flow,steps)->
                held[flow].any {old->steps.orEmpty().any {it.target==old.target && it.model==old.model && it.language==old.language && !it.held}}
            }
            if(confirmed && !awaitsOk(c))runCatching {schedule(c)}
            return result
        }
        /**
         * Uploads each saved recording through [upload]. Returns false when [stopped] asks for a stop. A note deleted after the
         * snapshot takes its folder: that one is skipped and the rest carry on. A failure of one recording does not hold back the others: the
         * first that a retry can help, or else the first, is thrown when the rest have been tried. A failure every recording would meet ([meetsEveryRecording]) is thrown at once.
         * [staysHere] names those that are not uploaded at all. Switching sync off during an upload ends the pass as done.
         */
        internal suspend fun syncRecords(store:VoiceRecordingStore,stopped:()->Boolean,staysHere:(VoiceRecording)->Boolean={false},upload:suspend (String)->Unit):Boolean {
            var failure:Exception?=null
            val records=withContext(Dispatchers.IO) {
                // A manifest that cannot be read does not hold back the others either: they go, and the failure is told after them.
                try {store.entries()} catch(cancelled:CancellationException) {throw cancelled}
                catch(e:Exception) {failure=if(e is IOException && e !is FileNotFoundException)e else UnreadableRecording(e);store.readableEntries()}
            }
            for(record in records.filter {it.status !in setOf("recording","restoring",VoiceRecording.DISCARDED)}) {
                if(stopped())return false
                if(staysHere(record))continue
                try {upload(record.id)}
                catch(cancelled:CancellationException) {throw cancelled}
                catch(_:SyncTurnedOff) {return true}
                catch(_:DiscardedRecording) {}   // marked after the snapshot: skipped, never retried
                catch(_:OtherServerRecording) {}   // stays on this phone: the rest still sync
                catch(e:Exception) {
                    if(!store.exists(record.id))continue
                    if(meetsEveryRecording(e))throw e
                    val first=failure
                    if(first==null || !canPass(first) && canPass(e))failure=e
                }
            }
            failure?.let {throw it}
            return true
        }
        /** Whether a later try can end differently. A missing or damaged file, and a request the server will never take, cannot. */
        private fun canPass(e:Exception)=when(e) {
            is UnreadableRecording,is FileNotFoundException,is javax.crypto.BadPaddingException->false
            is VoiceServerError->e.status !in 400..499 || e.status in setOf(408,425,429)
            else->true
        }
        /** Refused, busy, full, unreachable or switched off: trying the next recording would only meet the same. A missing file is this one's own. */
        internal fun meetsEveryRecording(e:Exception)=when(e) {
            is NoRecordingLibrary->true
            is VoiceServerError->e.status in ENDS_PASS
            is FileNotFoundException->false
            is IOException->true
            else->false
        }
        private val ENDS_PASS=setOf(401,403,404,429,502,503,504,507)
        fun schedule(c:Context) {
            val request=OneTimeWorkRequestBuilder<VoiceSyncWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL,30,TimeUnit.SECONDS).build()
            WorkManager.getInstance(c).enqueueUniqueWork(WORK_NAME,ExistingWorkPolicy.REPLACE,request)
        }
    }
}

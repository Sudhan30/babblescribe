package dev.sudharsana.babbleflow

import android.content.Context

/**
 * A take history no longer allows. The whole rule, for every caller:
 *
 * | Step | What happens |
 * |---|---|
 * | Kept | History was on as the take began, is on as it ends, and the take is not marked. Only a kept take may be synced. |
 * | Marked | Status [VoiceRecording.DISCARDED], written before anything else: by the capture thread instead of `saved`, or here. Sync refuses a marked take before every request; Notes, the sample list and the export leave it out. |
 * | Queued | A `serverUrl` that is not blank means a copy may exist (only the paired server's address is ever written: as a take starts with it selected, or by sync before its first request. Recordings stored by older versions may carry another speech service's address, which cannot be told apart from an earlier library, so it counts too). The server delete is queued before the phone copy goes. If it cannot be queued, the phone copy stays. |
 * | Deleted | Only after the mark and the queue. A record that cannot be read is kept. |
 * | Swept | Whatever is still marked is tried again at each app start ([sweep]), unless a job has it. Until then the leftover audio row counts it, also with history off. |
 * | Removed by hand | The person may delete it there ([remove]). The phone copy always goes. If a server delete was needed and could not be queued, they are told a copy may still be on that server ([Removal.COPY_MAY_REMAIN]). |
 *
 * If neither the mark nor the delete can be written, the take stays as it was stored.
 */
internal object DiscardedTakes {
    /** Marks, queues and deletes. True when nothing of the take is left on the phone. */
    fun purge(store:VoiceRecordingStore,id:String,enqueue:(VoiceRecording)->Unit,delete:(VoiceRecordingStore,String)->Unit={s,i->s.delete(i)}):Boolean {
        if(!store.exists(id))return true
        // The record as stored now, never a caller's copy: an upload may have written the server's name since that was read.
        val record=runCatching {store.modify(id) {it.copy(status=VoiceRecording.DISCARDED)}}.getOrNull() ?: runCatching {store.get(id)}.getOrNull() ?: return false
        if(record.serverUrl.isNotBlank() && runCatching {enqueue(record)}.isFailure)return false
        return runCatching {delete(store,id)}.isSuccess
    }
    enum class Removal {NOT_DELETED, DELETED, COPY_MAY_REMAIN}
    /** The person asked for this one to go. The server delete is queued when it can be; the phone copy is deleted either way. */
    fun remove(store:VoiceRecordingStore,id:String,enqueue:(VoiceRecording)->Unit):Removal {
        val record=runCatching {store.get(id)}.getOrNull()
        val unreached=record!=null && record.serverUrl.isNotBlank() && runCatching {enqueue(record)}.isFailure
        return if(runCatching {store.delete(id)}.isFailure)Removal.NOT_DELETED else if(unreached)Removal.COPY_MAY_REMAIN else Removal.DELETED
    }
    /** Marked takes no job is using. Reads every manifest, so never on the main thread. */
    fun pending(store:VoiceRecordingStore,live:(String)->Boolean=LiveWork::isLive):List<String> =
        store.readableEntries().filter {it.status==VoiceRecording.DISCARDED && !live(it.id)}.map {it.id}
    fun sweep(store:VoiceRecordingStore,enqueue:(VoiceRecording)->Unit,live:(String)->Boolean=LiveWork::isLive) {
        pending(store,live).forEach {purge(store,it,enqueue)}
    }
    /** At app start, off the main thread. */
    fun sweep(c:Context) {sweep(VoiceRecordingStore.get(c),{VoiceDeletionQueue.enqueue(c,it)})}
}

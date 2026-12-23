package dev.sudharsana.babbleflow

import android.content.Context

/**
 * A take history no longer allows. The whole rule, for every caller:
 *
 * | Step | What happens |
 * |---|---|
 * | Kept | History was on as the take began, is on as it ends, and the take is not marked. Only a kept take may be synced. |
 * | Marked | Status [VoiceRecording.DISCARDED], written before anything else: by the capture thread instead of `saved`, or here. Sync refuses a marked take before every request; Notes, the sample list and the export leave it out. |
 * | Queued | A `serverUrl` that is not blank means a copy may exist (it is written before the first request). The server delete is queued before the phone copy goes. If it cannot be queued, the phone copy stays. |
 * | Deleted | Only after the mark and the queue. A record that cannot be read is kept. |
 * | Swept | Whatever is still marked is tried again at each app start ([sweep]), unless a job has it. Until then the leftover audio row counts it, also with history off, and the person may delete it there ([remove]). |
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
    /** The person asked for this one to go. The server delete is queued when it can be; the phone copy is deleted either way. */
    fun remove(store:VoiceRecordingStore,id:String,enqueue:(VoiceRecording)->Unit):Boolean {
        runCatching {store.get(id)}.getOrNull()?.takeIf {it.serverUrl.isNotBlank()}?.let {record->runCatching {enqueue(record)}}
        return runCatching {store.delete(id)}.isSuccess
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

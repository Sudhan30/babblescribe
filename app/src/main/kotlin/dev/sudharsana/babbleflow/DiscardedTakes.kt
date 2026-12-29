package dev.sudharsana.babbleflow

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.runBlocking

/**
 * A take history no longer allows. The whole rule, for every caller. **Once a take has ended as kept, only the person's own delete removes it.**
 *
 * | Step | What happens |
 * |---|---|
 * | Live | A take is live from its start until it ends: transcribed, or failed to be. Only a live take can be discarded for history. A retried or stored take is never newly discarded; one already marked stays marked unless a save of it succeeds. An ending with no result (no phone model, no speech service for the language, a stuck job) ends it too. |
 * | Switched off while recording | The take is marked as it ends and then processed like one started with history off: the words are shown, nothing is saved by itself, and Retry stays after a failure. |
 * | Kept | History was on as the take began and is on as it ends, and it is not marked. A take that arrives after Cancel, or whose last save failed, ends there. |
 * | Marked | Status [VoiceRecording.DISCARDED], and it stays once stored, unless a save of that same take succeeds (history is then on): it becomes `complete` and syncs. Written by the capture thread instead of `saved`; at the end of transcription instead of `complete` or `saved`; when a cancelled take cannot be deleted; or by [purge]. Sync refuses a marked take before every request; Notes, the sample list, the archive export and the Google backup leave it out. |
 * | Queued | A `serverUrl` that is not blank means a copy may exist. Only sync writes it, before its first request (older versions also wrote the selected speech service's address as a take started, which cannot be told apart, so it counts). The server delete is queued before the phone copy goes. If it cannot be queued, the phone copy stays. |
 * | Deleted | Only after the mark and the queue. A record that cannot be read is kept. A take marked at the end of transcription is deleted when its result is closed, so it can still be polished again. A successful Save, Retry or polish of it with history back on keeps it instead. |
 * | Cut off | Every take that is being recorded as saving is switched off is noted ([setHistory]). Switching it on again forgets the note. If the app is stopped before the take ends, the next start deletes a noted take that is still unfinished, no meeting and named by no note. A take cut off while history was on is not noted, so it is kept. |
 * | Swept | Whatever is still marked is tried again at each app start ([sweep]), unless a job has it or a stored note names it. Until then the leftover audio row counts it, also with history off; Keep never hides it. |
 * | Removed by hand | The person may delete it there ([remove]). The phone copy goes. If a server delete was needed and could not be queued, they are told a copy may still be on that server ([Removal.COPY_MAY_REMAIN]). |
 * | Held | Not marked, only waiting ([held]): while history is off, a recording that is not a meeting and not settled is neither synced nor backed up. Not settled: `interrupted`, `transcribing`, or not `complete` while a take with it is running (recording, transcribing or still storing). It goes on a later pass once it ended as kept or history is on again. Nothing is deleted, and a backup keeps the copy it already has. |
 *
 * If neither the mark nor the delete can be written, the take stays as it was stored.
 */
internal object DiscardedTakes {
    /** Ids of the takes that were being recorded as saving was switched off. Device only, never part of a backup. */
    private const val SWITCHED_OFF="history_off_during_take"
    private val notedLock=Any()
    private fun noted(p:SharedPreferences)=p.getStringSet(SWITCHED_OFF,null).orEmpty().toSet()
    /**
     * The one writer of Save notes in history. The setting and the note of what is being recorded go out in one edit. A take stopped normally is
     * settled by its own end; the note is only for one whose process goes first.
     */
    fun setHistory(p:SharedPreferences,on:Boolean) = synchronized(notedLock) {
        val ids=if(on)emptySet() else noted(p)+LiveWork.jobs.value.filter {it.kind==LiveKind.TAKE_WRITE}.map {it.id}
        p.edit().putBoolean("save_history",on).apply {if(ids.isEmpty())remove(SWITCHED_OFF) else putStringSet(SWITCHED_OFF,ids)}.apply()
    }
    /**
     * Deletes the noted takes that never ended. A take a note names, or an unreadable note might name, is not marked, and one that cannot be checked
     * or written stays noted for the next start. The setting and the note are read again under the lock that [setHistory] takes, around each take, so
     * saving switched back on during the sweep keeps it.
     */
    private fun deleteCutOff(c:Context,store:VoiceRecordingStore) {
        val p=c.appPrefs()
        val done=noted(p).filter {id->
            !LiveWork.isLive(id) && runCatching {
                if(!store.exists(id) || MeetingRuntime.get(c).hasMeetingRow(id))true
                else if(namedByANote(c,id))false
                else synchronized(notedLock) {
                    if(p.getBoolean("save_history",true) || id !in noted(p))false
                    else store.get(id).status.let {it!="recording" && it!="interrupted"} ||
                        purge(store,id,{record->VoiceDeletionQueue.enqueue(c,record)}) || store.get(id).status==VoiceRecording.DISCARDED
                }
            }.getOrDefault(false)
        }
        if(done.isEmpty())return
        synchronized(notedLock) {p.edit().putStringSet(SWITCHED_OFF,noted(p)-done.toSet()).apply()}
    }
    /**
     * The Held row of the table: whether [record] may not leave the phone for now. Asked by everything that sends a recording off it.
     * [isMeeting] is asked only for a recording that would otherwise be held. Reads preferences and maybe a database, so not on the main thread.
     */
    fun held(context: Context, record: VoiceRecording, isMeeting: (String) -> Boolean = { MeetingRuntime.get(context).hasMeetingRow(it) }): Boolean {
        if (context.appPrefs().getBoolean("save_history", true)) return false
        val unsettled = record.status == "interrupted" || record.status == "transcribing" ||
            (record.status != "complete" && LiveWork.isTakeRunning(record.id))
        return unsettled && !isMeeting(record.id)
    }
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
    /**
     * At app start, off the main thread. A process can die between saving a note and lifting the mark ([VoiceRecordingStore.keepAfterAll]), so with
     * history on, the mark comes off a take that a stored note names. Not for a meeting: its note is written while it is still going, so a note does
     * not show that the save succeeded. A marked take that an unreadable note might name is left as it is.
     */
    fun sweep(c:Context) {
        val store=VoiceRecordingStore.get(c)
        val marked=pending(store)
        deleteCutOff(c,store)
        if(c.appPrefs().getBoolean("save_history",true)) {
            val saved=marked.filter {id->
                runCatching {!MeetingRuntime.get(c).hasMeetingRow(id) && runBlocking {TranscriptRepository.get(c).audioUsers(id)}.ids.isNotEmpty()}.getOrDefault(false)
            }
            saved.forEach {runCatching {store.keepAfterAll(it)}}
            if(saved.isNotEmpty())runCatching {VoiceSyncWorker.schedule(c)}
        }
        // What was lifted is named by a note, so it is left alone here with the other named ones.
        marked.filterNot {LiveWork.isLive(it) || namedByANote(c,it)}.forEach {purge(store,it,{record->VoiceDeletionQueue.enqueue(c,record)})}
    }
    private fun namedByANote(c:Context,id:String):Boolean=
        runCatching {runBlocking {TranscriptRepository.get(c).audioUsers(id)}}.map {it.ids.isNotEmpty() || it.unreadable>0}.getOrDefault(true)
}

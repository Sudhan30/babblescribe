package dev.sudharsana.babbleflow

import android.content.ContentValues
import android.content.Context
import android.database.DatabaseUtils
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONObject

/** How a version came to be (ADR-006 section 1). */
object VersionKind {
    const val TRANSCRIPTION="transcription"
    const val POLISH="polish"
    const val EDIT="edit"
    const val REWRITE="rewrite"
    val ALL=setOf(TRANSCRIPTION,POLISH,EDIT,REWRITE)
    val POLISH_OUTCOMES=setOf("none","cleaned","partial","raw_fallback","empty")
}

/**
 * Style ids a `rewrite` version records (ADR-010). Frozen from the first release that writes them. This is a separate namespace from
 * polishing styles: `light` and `polished` share names with two of them, but a rewrite version's style never reaches the note's `cleanupStyle`.
 */
object VersionStyle {
    const val VERBATIM="verbatim"
    const val LIGHT="light"
    const val POLISHED="polished"
    const val CONCISE="concise"
    const val SUMMARY="summary"
    /** The label of a rewrite version made with [style]. Draft format ids (note, email, message, actions) read "Rewritten · Email". */
    fun label(style:String?):String = when(style) {
        VERBATIM->"As recognised";LIGHT->"Punctuation fixed";POLISHED->"Polished by you";CONCISE->"Made concise";SUMMARY->"Summary"
        null,""->"Rewritten"
        else->PolishedIn.versionLabel(style) ?: "Rewritten · "+style.replaceFirstChar {it.uppercase()}
    }
}

/** How speech recognition produced a version. [route] is a [RouteType] name; [provider] is the display name at the time. */
data class VersionSpeech(
    val route:String?=null,val connectionKind:String?=null,val provider:String="",val model:String="",val speechMode:String?=null,
    val requestedLanguage:String?=null,val reportedLanguage:String?=null,val steps:List<SpeechStepRow> = emptyList(),val recognitionMs:Long?=null,
    /** Stop to raw text of a measured take (onphone-speed S1b). Kept in the encrypted store, never in a backup. */
    val stopToSpeechMs:Long?=null,
)
data class VersionPolish(
    val route:String?=null,val connectionKind:String?=null,val model:String="",val outcome:String="none",val warning:String?=null,val textProcessingMs:Long?=null,
    /** Stop to polished text of a measured take (onphone-speed S1b). Kept in the encrypted store, never in a backup. */
    val stopToPolishedMs:Long?=null,
)

/** One state of a note's text. [raw] is the original recognition, [text] is what the note shows while this version is active. */
data class NoteVersion(
    val id:String,val noteId:String,val kind:String,val raw:String,val text:String,val parent:String?=null,
    val baseline:Boolean=false,val fromParts:Boolean=false,val speech:VersionSpeech?=null,val polish:VersionPolish?=null,
    val style:String?=null,val createdAt:Long=0,
) {
    /** [withTimings] is true only for the encrypted version store; a backup holds the version without the two Stop times. */
    fun json(withTimings:Boolean=false)=JSONObject().put("v",1).put("kind",kind).put("raw",raw).put("text",text).put("created_at",createdAt).apply {
        parent?.let {put("parent",it)};if(baseline)put("baseline",true);if(fromParts)put("from_parts",true);style?.let {put("style",it)}
        speech?.let {s->put("speech",JSONObject().put("provider",s.provider).put("model",s.model).apply {
            s.route?.let {put("route",it)};s.connectionKind?.let {put("connection_kind",it)};s.speechMode?.let {put("speech_mode",it)}
            s.requestedLanguage?.let {put("requested_language",it)};s.reportedLanguage?.let {put("reported_language",it)}
            if(s.steps.isNotEmpty())put("steps",SpeechStepRow.listToJson(s.steps));s.recognitionMs?.let {put("recognition_ms",it)}
            if(withTimings)s.stopToSpeechMs?.let {put(TranscriptEntry.STOP_TO_SPEECH,it)}
        })}
        polish?.let {p->put("polish",JSONObject().put("model",p.model).put("outcome",p.outcome).apply {
            p.route?.let {put("route",it)};p.connectionKind?.let {put("connection_kind",it)};p.warning?.let {put("warning",it)}
            p.textProcessingMs?.let {put("text_processing_ms",it)}
            if(withTimings)p.stopToPolishedMs?.let {put(TranscriptEntry.STOP_TO_POLISHED,it)}
        })}
    }
}

/** Shared by the store and, later, backup restore. Anything outside the contract is rejected, never repaired. */
object VersionValidator {
    const val MAX_TEXT=100_000
    const val MAX_NAME=1_000
    const val MAX_STYLE=40
    const val MAX_TIME=4_102_444_800_000L
    const val MAX_CODE=64
    private fun optional(j:JSONObject,key:String):String?=if(j.isNull(key))null else j.optString(key).takeIf {it.isNotEmpty()}
    internal fun step(s:SpeechStepRow)=s.profile.length<=MAX_NAME && s.model.length<=MAX_NAME && s.outcome.length<=MAX_CODE &&
        (s.failure?.length ?: 0)<=MAX_NAME && s.chunkFrom>=0 && s.chunkTo>=0 && s.ms>=0 && s.audioMs>=0
    private fun nonNegative(j:JSONObject,key:String):Long?=if(j.has(key) && !j.isNull(key))j.getLong(key).takeIf {it>=0} ?: throw IllegalArgumentException(key) else null
    /** A Stop time of a version: kept only inside the same one hour bound a note uses; anything else reads as absent. */
    private fun stopMs(j:JSONObject,key:String):Long?=if(j.has(key) && !j.isNull(key))j.optLong(key,-1).takeIf {it in 0..3_600_000L} else null
    private fun route(raw:String?)=raw==null || raw in UsageSets.ROUTES
    /** Rebuilds a version from its payload, or null when anything is outside the contract. Used on every write and read. */
    fun payload(noteId:String,id:String,j:JSONObject):NoteVersion? = runCatching {
        if(!NoteLabels.ID.matches(noteId) || !NoteVersions.VERSION_ID.matches(id) || j.optInt("v")!=1)return null
        val kind=j.getString("kind").takeIf {it in VersionKind.ALL} ?: return null
        val raw=j.getString("raw");val text=j.getString("text")
        if(text.isBlank() || text.length>MAX_TEXT || raw.length>MAX_TEXT)return null
        val created=j.getLong("created_at");if(created !in 0..MAX_TIME)return null
        val parent=optional(j,"parent");if(parent!=null && !NoteVersions.VERSION_ID.matches(parent))return null
        val style=optional(j,"style");if(style!=null && style.length>MAX_STYLE)return null
        val speech=j.optJSONObject("speech")?.let {s->
            val steps=s.optJSONArray("steps")?.let {a->if(a.length()>SpeechStepRow.MAX_ROWS)return null else SpeechStepRow.listFromJson(a)}.orEmpty()
            val route=optional(s,"route");val provider=s.optString("provider");val model=s.optString("model");val kindName=optional(s,"connection_kind")
            val mode=optional(s,"speech_mode");val requested=optional(s,"requested_language");val reported=optional(s,"reported_language")
            if(!route(route) || provider.length>MAX_NAME || model.length>MAX_NAME || (kindName?.length ?: 0)>MAX_NAME || !steps.all(::step))return null
            if(listOf(mode,requested,reported).any {(it?.length ?: 0)>MAX_CODE})return null
            VersionSpeech(route,kindName,provider,model,mode,requested,reported,steps,nonNegative(s,"recognition_ms"),stopMs(s,TranscriptEntry.STOP_TO_SPEECH))
        }
        val polish=j.optJSONObject("polish")?.let {p->
            val route=optional(p,"route");val model=p.optString("model");val kindName=optional(p,"connection_kind");val warning=optional(p,"warning")
            val outcome=p.optString("outcome").takeIf {it in VersionKind.POLISH_OUTCOMES} ?: return null
            if(!route(route) || model.length>MAX_NAME || (kindName?.length ?: 0)>MAX_NAME || (warning?.length ?: 0)>MAX_NAME)return null
            VersionPolish(route,kindName,model,outcome,warning,nonNegative(p,"text_processing_ms"),stopMs(p,TranscriptEntry.STOP_TO_POLISHED))
        }
        NoteVersion(id,noteId,kind,raw,text,parent,j.optBoolean("baseline"),j.optBoolean("from_parts"),speech,polish,style,created)
    }.getOrNull()
}

class NoteVersionDatabase(private val context:Context,name:String=NAME):SQLiteOpenHelper(context,name,null,1) {
    override fun onCreate(db:SQLiteDatabase) {
        db.execSQL("CREATE TABLE versions (note_id TEXT NOT NULL, id TEXT NOT NULL, epoch INTEGER NOT NULL, created_at INTEGER NOT NULL, " +
            "payload BLOB NOT NULL, PRIMARY KEY(note_id, id))")
    }
    override fun onConfigure(db:SQLiteDatabase) {db.rawQuery("PRAGMA secure_delete=ON",null).use {it.moveToFirst()}}
    override fun onUpgrade(db:SQLiteDatabase,oldVersion:Int,newVersion:Int)=error("Unsupported versions schema")
    /** Closes and deletes the file. The helper creates a fresh empty one on next use. */
    fun wipe() {close();context.deleteDatabase(databaseName)}
    companion object {const val NAME="babbleflow-note-versions.db"}
}

/**
 * Encrypted earlier versions of a note in their own database, under the history key but a different AAD prefix, so a version blob can
 * never be opened as a note or a label, or moved to another note, version id or epoch. Not wired into any flow yet.
 */
class NoteVersions(private val db:NoteVersionDatabase,private val cipher:HistoryCipher) {
    /**
     * Writes [version] and evicts down to [MAX_PER_NOTE] in one transaction. [protectedIds] are versions that must survive this write:
     * the one the note will point at and the one holding the note's previous text. They, [version] itself and the oldest transcription
     * are never evicted. Throws when the encoded payload exceeds [MAX_PAYLOAD],
     * when the version breaks the contract, or when it would change the kind of an existing row.
     */
    @Synchronized fun put(version:NoteVersion,epoch:Long,protectedIds:Set<String>) {
        require(VersionValidator.payload(version.noteId,version.id,version.json(withTimings=true))!=null) {"Version breaks the contract"}
        val bytes=version.json(withTimings=true).toString().toByteArray()
        require(bytes.size<=MAX_PAYLOAD) {"Version payload too large"}
        val values=ContentValues().apply {
            put("note_id",version.noteId);put("id",version.id);put("epoch",epoch);put("created_at",version.createdAt)
            put("payload",cipher.encrypt(bytes,aadFor(version.noteId,version.id,epoch)))
        }
        val database=db.writableDatabase
        database.beginTransaction()
        try {
            existingKind(database,version.noteId,version.id,epoch)?.let {require(it==version.kind) {"A version keeps its kind"}}
            check(database.insertWithOnConflict("versions",null,values,SQLiteDatabase.CONFLICT_REPLACE)!=-1L) {"Could not save version"}
            evict(database,version.noteId,epoch,protectedIds,version.id)
            database.setTransactionSuccessful()
        } finally {database.endTransaction()}
    }
    /** The kind of the current epoch's row with this id, or null when there is none or it cannot be read. */
    private fun existingKind(database:SQLiteDatabase,noteId:String,id:String,epoch:Long):String? =
        database.query("versions",arrayOf("length(payload)",BOUNDED),"note_id=? AND id=? AND epoch=?",
            arrayOf(noteId,id,epoch.toString()),null,null,null).use {cursor->
            if(!cursor.moveToFirst() || cursor.isNull(1))null else runCatching {kindOf(cursor.getBlob(1),noteId,id,epoch)}.getOrNull()
        }
    private fun kindOf(blob:ByteArray,noteId:String,id:String,epoch:Long)=
        JsonGuard.objectValue(String(cipher.decrypt(blob,aadFor(noteId,id,epoch)),Charsets.UTF_8)).optString("kind")
    private fun evict(database:SQLiteDatabase,noteId:String,epoch:Long,protectedIds:Set<String>,newId:String) {
        val where="note_id=? AND epoch=?";val args=arrayOf(noteId,epoch.toString())
        var excess=DatabaseUtils.queryNumEntries(database,"versions",where,args).toInt()-MAX_PER_NOTE
        if(excess<=0)return
        class Row(val id:String,val kind:String?)
        val rows=mutableListOf<Row>()
        database.query("versions",arrayOf("id",BOUNDED),where,args,null,null,"created_at, id").use {cursor->
            while(cursor.moveToNext()) {
                val id=cursor.getString(0)
                rows+=Row(id,if(cursor.isNull(1))null else runCatching {kindOf(cursor.getBlob(1),noteId,id,epoch)}.getOrNull())
            }
        }
        val firstTranscription=rows.firstOrNull {it.kind==VersionKind.TRANSCRIPTION}?.id
        for(row in rows) {
            if(excess<=0)break
            if(row.id in protectedIds || row.id==newId || row.id==firstTranscription)continue
            database.delete("versions","note_id=? AND id=?",arrayOf(noteId,row.id));excess--
        }
    }
    /** The note's versions for this epoch, oldest first. Rows that are oversize, will not decrypt or break the contract are left out. */
    @Synchronized fun list(noteId:String,epoch:Long):List<NoteVersion> {
        if(!NoteLabels.ID.matches(noteId))return emptyList()
        val result=mutableListOf<NoteVersion>()
        db.readableDatabase.query("versions",arrayOf("id",BOUNDED),"note_id=? AND epoch=?",
            arrayOf(noteId,epoch.toString()),null,null,"created_at, id").use {cursor->
            while(cursor.moveToNext()) {
                if(cursor.isNull(1))continue   // oversize: never read into memory
                val id=cursor.getString(0);val blob=cursor.getBlob(1)
                runCatching {VersionValidator.payload(noteId,id,JsonGuard.objectValue(String(cipher.decrypt(blob,aadFor(noteId,id,epoch)),Charsets.UTF_8)))}.getOrNull()?.let {result+=it}
            }
        }
        return result
    }
    /**
     * One version of the note in [epoch], or null when it is gone, oversize, will not decrypt or breaks the contract. Reads a single row.
     * Deliberately not @Synchronized: the note page calls it on the main thread before its first frame, and [put], [list], [sweep] and [wipe]
     * hold this object's monitor through encryption and eviction, so waiting on it could stall that frame. The read is safe without it:
     * SQLiteOpenHelper hands out its database under its own lock; SQLite lets a read see only committed rows, so a concurrent [put] or
     * [delete] gives the old row or the new one (or none), never a torn one, and a read that overlaps a write waits only for that write's
     * transaction, not for encryption; the cipher builds a new Cipher per call and shares only the immutable key; a concurrent [wipe] makes the
     * query return nothing or throw IllegalStateException on the closed file, and the callers catch that (see TranscriptHistory.activeVersionNow).
     */
    fun get(noteId:String,id:String,epoch:Long):NoteVersion? {
        if(!NoteLabels.ID.matches(noteId) || !VERSION_ID.matches(id))return null
        return db.readableDatabase.query("versions",arrayOf(BOUNDED),"note_id=? AND id=? AND epoch=?",
            arrayOf(noteId,id,epoch.toString()),null,null,null).use {cursor->
            if(!cursor.moveToFirst() || cursor.isNull(0))null
            else runCatching {VersionValidator.payload(noteId,id,JsonGuard.objectValue(String(cipher.decrypt(cursor.getBlob(0),aadFor(noteId,id,epoch)),Charsets.UTF_8)))}.getOrNull()
        }
    }
    /** How many rows the note has in [epoch], readable or not. Eviction counts rows this way, so room is checked with it. */
    @Synchronized fun rowCount(noteId:String,epoch:Long):Int=
        DatabaseUtils.queryNumEntries(db.readableDatabase,"versions","note_id=? AND epoch=?",arrayOf(noteId,epoch.toString())).toInt()
    @Synchronized fun delete(noteId:String)=db.writableDatabase.delete("versions","note_id=?",arrayOf(noteId))
    /** Deletes rows whose note no longer exists or whose epoch is not [epoch]. Reads only the plain columns, so nothing is decrypted. */
    @Synchronized fun sweep(existingNoteIds:Set<String>,epoch:Long):Int {
        val stale=mutableListOf<Pair<String,String>>()
        db.readableDatabase.query("versions",arrayOf("note_id","id","epoch"),null,null,null,null,null).use {cursor->
            while(cursor.moveToNext())if(cursor.getString(0) !in existingNoteIds || cursor.getLong(2)!=epoch)stale+=cursor.getString(0) to cursor.getString(1)
        }
        if(stale.isEmpty())return 0
        val database=db.writableDatabase
        database.beginTransaction()
        try {
            stale.forEach {(note,id)->database.delete("versions","note_id=? AND id=?",arrayOf(note,id))}
            database.setTransactionSuccessful()
        } finally {database.endTransaction()}
        return stale.size
    }
    @Synchronized fun wipe()=db.wipe()
    companion object {
        /** NUL separators and a domain tag that no transcript ("$id:$created") or label AAD can start with. */
        const val AAD_PREFIX="note-versions-v1"
        fun aadFor(noteId:String,id:String,epoch:Long)="$AAD_PREFIX\u0000$noteId\u0000$id\u0000$epoch".toByteArray()
        val VERSION_ID=Regex("[A-Za-z0-9_-]{1,64}")
        const val MAX_PER_NOTE=10
        /**
         * The versions that would remain if [fresh] joined [existing] under the eviction rule, oldest evicted first, never [protectedIds]
         * or the oldest transcription. Pure: restore uses it to write only the versions that will survive, so a repeat restore finds nothing to add.
         */
        /** The version's encoded size, exactly as [put] measures it, so validate and put agree on what is too large. */
        fun encodedSize(version:NoteVersion)=version.json(withTimings=true).toString().toByteArray().size
        fun merge(existing:List<NoteVersion>,fresh:List<NoteVersion>,protectedIds:Set<String>):List<NoteVersion> {
            val all=(existing+fresh).sortedWith(compareBy({it.createdAt},{it.id}))
            var excess=all.size-MAX_PER_NOTE
            val first=all.firstOrNull {it.kind==VersionKind.TRANSCRIPTION}?.id
            return all.filter {v->if(excess>0 && v.id !in protectedIds && v.id!=first) {excess--;false} else true}
        }
        /** Plaintext bound on write (two 100,000 character Tamil texts plus metadata); a stored blob above [MAX_BLOB] is ignored on read. */
        const val MAX_PAYLOAD=700_000
        const val MAX_BLOB=1_000_000
        /** The payload, or NULL when it is oversize, so an oversize blob is never read into memory. Inlined: a bound parameter would compare as text. */
        private const val BOUNDED="CASE WHEN length(payload)<=$MAX_BLOB THEN payload END"
    }
}

/** What a draft was made from, read when the draft started: the saved note's text and recognised words, and the history epoch. */
data class DraftBase(val text:String,val raw:String,val epoch:Long)

/** The message to show when a draft cannot be kept over what is in the editor now, or null when the editor matches the saved note. */
internal fun unsavedDraftMessage(editorText:String,savedText:String):String? =
    if(editorText!=savedText)UserText.UNSAVED_DRAFT else null

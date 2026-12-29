package dev.sudharsana.babbleflow

import android.content.ContentValues
import android.content.Context
import androidx.annotation.VisibleForTesting
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.security.KeyStore
import java.text.BreakIterator
import java.time.DayOfWeek
import java.time.Instant
import java.time.ZoneId
import java.time.temporal.TemporalAdjusters
import java.util.Locale
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Counts recognized words, not an accuracy/fluency score. Original words stay stable after edits. */
object TranscriptWords {
    fun count(text:String):Int {
        val iterator=BreakIterator.getWordInstance(Locale.ROOT).apply {setText(text)}
        var start=iterator.first();var end=iterator.next();var count=0
        while(end!=BreakIterator.DONE) {
            if(text.substring(start,end).codePoints().anyMatch {Character.isLetterOrDigit(it)})count++
            start=end;end=iterator.next()
        }
        return count
    }
    fun languages(text:String,reported:String?=null):Set<String> {
        val result=linkedSetOf<String>()
        val code=reported?.lowercase(Locale.ROOT)?.takeIf {it in TranscriptionLanguages.CODES}
        if(code!=null)result+=code
        if(text.any {it in '\u0B80'..'\u0BFF'})result+="ta"
        if(text.any {Character.UnicodeScript.of(it.code)==Character.UnicodeScript.LATIN} && code==null)result+="latin"
        if(result.isEmpty() && text.any {it.isLetter()})result+="und"
        return result
    }
    /** A context free key for ordering a list of languages; the words shown come from [languageName]. */
    fun sortName(code:String)=if(code=="latin"||code=="und")code else TranscriptionLanguages.displayName(code)
    fun languageName(c:android.content.Context,code:String)=when(code) {"latin"->c.getString(R.string.lang_latin_script);"und"->c.getString(R.string.lang_not_identified);else->TranscriptionLanguages.displayName(code)}
}

data class TranscriptEntry(
    val id:String=UUID.randomUUID().toString(),val createdAt:Long=System.currentTimeMillis(),
    val text:String,val original:String=text,val title:String="",val pinned:Boolean=false,
    val durationMs:Long=0,val model:String="",val provider:String="",val source:String="studio",
    val languages:Set<String> = TranscriptWords.languages(original),
    val recognitionMs:Long?=null,val textProcessingMs:Long?=null,val speechMode:String?=null,
    val requestedLanguage:String?=null,val reportedLanguage:String?=null,
    val recordingId:String?=null,val segmentCount:Int=0,val originalWordCount:Int?=null,
    val cleanupOutcome:String="none",val cleanupModel:String?=null,val cleanupWarning:String?=null,
    /** How each part was transcribed. Optional in the encrypted payload, so no SQL migration. */
    val speechSteps:List<SpeechStepRow> = emptyList(),
    /** The version the note's text, speech and cleanup fields describe. Null until the note has versions (ADR-006). */
    val activeVersionId:String?=null,
    /** [TITLE_SUGGESTED] when the title came from a suggestion; null when typed or blank. */
    val titleSource:String?=null,
    /** The polishing style that made [text], written only when it is not Light cleanup and polishing ran. Absent means Light (ADR-009 section 7). */
    val cleanupStyle:String?=null,
    /** How many snippets were expanded into [text] when it was dictated (ADR-010 BW-006). Only the count: never the snippet. */
    val snippetsUsed:Int=0,
    /** The polishing step that polished the most sections (ADR-004 section 3). Never written for a private take. */
    val cleanupProvider:String?=null,
    /** How each polishing step went. Optional in the encrypted payload, so no SQL migration. Never written for a private take. */
    val polishSteps:List<PolishStepRow> = emptyList(),
    /**
     * The random run id of the take, the same one its usage rows carry, so the note can show what its calls cost. Never the note id.
     * Kept only in this encrypted payload; never written for a private take.
     */
    val usageRunId:String?=null,
    /**
     * Milliseconds from the user's Stop to the raw text, and to the polished text, of a measured take (onphone-speed S1b). Durations only. Kept in the
     * encrypted store ([json] with `withTimings`) and never in a backup or an export. Null for an older note, a private take or an unmeasured take.
     */
    val stopToSpeechMs:Long?=null,val stopToPolishedMs:Long?=null,
) {
    /** More than one step produced text, so [provider] and [model] name only the one that produced the most audio. */
    val mixed:Boolean get()=speechSteps.filter {it.outcome==SpeechStepRow.OK}.map {it.profile to it.model}.toSet().size>1
    val words:Int by lazy(LazyThreadSafetyMode.PUBLICATION) {originalWordCount ?: TranscriptWords.count(original)}
    val displayTitle:String get()=title.ifBlank {text.lineSequence().firstOrNull {it.isNotBlank()}?.trim()?.take(72) ?: ""}
    /**
     * A processing time is clamped to one hour when written, because [BackupArchive.validate] rejects more and one slow 40 minute phone run
     * would otherwise fail every later backup. Applies to every row written and to old rows when they are exported.
     */
    private fun clampProcessingMs(ms:Long)=ms.coerceIn(0,MAX_PROCESSING_MS)
    /** The note as an export or a backup holds it. [withTimings] is true only for the encrypted store: the two Stop times never leave the phone's own history. */
    fun json(withTimings:Boolean=false)=JSONObject().put("id",id).put("created_at",createdAt).put("text",text).put("original",original)
        .put("title",title).put("pinned",pinned).put("duration_ms",durationMs).put("model",model).put("provider",provider)
        .put("source",source).put("languages",JSONArray(languages.toList())).put("words",words).apply {
            recordingId?.let {put("recording_id",it)};put("segment_count",segmentCount);originalWordCount?.let {put("original_word_count",it)}
            recognitionMs?.let {put("recognition_ms",clampProcessingMs(it))};textProcessingMs?.let {put("text_processing_ms",clampProcessingMs(it))}
            speechMode?.let {put("speech_mode",it)};requestedLanguage?.let {put("requested_language",it)}
            reportedLanguage?.let {put("reported_language",it)}
            put("cleanup_outcome",cleanupOutcome);cleanupModel?.let {put("cleanup_model",it)};cleanupWarning?.let {put("cleanup_warning",it)}
            if(speechSteps.isNotEmpty())put("speech_steps",SpeechStepRow.listToJson(speechSteps))
            activeVersionId?.let {put("active_version_id",it)};if(titleSource==TITLE_SUGGESTED)put("title_source",TITLE_SUGGESTED)
            cleanupStyle?.takeIf {it!=PolishStyles.LIGHT && cleanupOutcome in POLISHED_OUTCOMES}?.let {put("cleanup_style",it)}
            if(snippetsUsed>0)put("snippets_used",snippetsUsed)
            cleanupProvider?.let {PolishStepRow.clean(it)}?.takeIf {it.isNotBlank()}?.let {put("cleanup_provider",it)}
            if(polishSteps.isNotEmpty())put("polish_steps",PolishStepRow.listToJson(polishSteps))
            usageRunId?.takeIf {UsageSets.ID.matches(it)}?.let {put("usage_run_id",it)}
            if(withTimings) {stopToSpeechMs?.let {put(STOP_TO_SPEECH,it)};stopToPolishedMs?.let {put(STOP_TO_POLISHED,it)}}
        }
    fun withoutInsights()=copy(speechSteps=emptyList(),recognitionMs=null,textProcessingMs=null,speechMode=null,requestedLanguage=null,reportedLanguage=null,
        activeVersionId=null,titleSource=null,snippetsUsed=0,cleanupProvider=null,polishSteps=emptyList(),usageRunId=null,
        stopToSpeechMs=null,stopToPolishedMs=null)
    fun withMissingInsights(other:TranscriptEntry)=copy(speechSteps=speechSteps.ifEmpty {other.speechSteps},recognitionMs=recognitionMs ?: other.recognitionMs,
        textProcessingMs=textProcessingMs ?: other.textProcessingMs,speechMode=speechMode ?: other.speechMode,
        requestedLanguage=requestedLanguage ?: other.requestedLanguage,reportedLanguage=reportedLanguage ?: other.reportedLanguage,
        // A typed title always wins, so titleSource is never filled from the other copy.
        activeVersionId=activeVersionId ?: other.activeVersionId,cleanupProvider=cleanupProvider ?: other.cleanupProvider,polishSteps=polishSteps.ifEmpty {other.polishSteps},usageRunId=usageRunId ?: other.usageRunId,
        stopToSpeechMs=stopToSpeechMs ?: other.stopToSpeechMs,stopToPolishedMs=stopToPolishedMs ?: other.stopToPolishedMs)
    companion object {
        const val TITLE_SUGGESTED="suggested"
        internal const val STOP_TO_SPEECH="stop_to_speech_ms";internal const val STOP_TO_POLISHED="stop_to_polished_ms"
        private const val MAX_STOP_MS=3_600_000L
        private const val MAX_PROCESSING_MS=3_600_000L
        private fun stopMs(j:JSONObject,key:String)=if(j.has(key) && !j.isNull(key))j.optLong(key,-1).takeIf {it in 0..MAX_STOP_MS} else null
        private val POLISHED_OUTCOMES=setOf("cleaned","partial","empty")
                fun fromJson(j:JSONObject)=TranscriptEntry(j.getString("id"),j.getLong("created_at"),j.getString("text"),j.getString("original"),
            j.optString("title"),j.optBoolean("pinned"),j.optLong("duration_ms"),j.optString("model"),j.optString("provider"),j.optString("source","studio"),
            j.getJSONArray("languages").let {a->(0 until a.length()).map {a.getString(it)}.toSet()},
            if(j.has("recognition_ms") && !j.isNull("recognition_ms"))j.getLong("recognition_ms") else null,
            if(j.has("text_processing_ms") && !j.isNull("text_processing_ms"))j.getLong("text_processing_ms") else null,
            j.optString("speech_mode").takeIf {!j.isNull("speech_mode") && it.isNotEmpty()},j.optString("requested_language").takeIf {!j.isNull("requested_language") && it.isNotEmpty()},
            j.optString("reported_language").takeIf {!j.isNull("reported_language") && it.isNotEmpty()},
            j.optString("recording_id").takeIf {!j.isNull("recording_id") && it.isNotEmpty()},j.optInt("segment_count"),
            if(j.has("original_word_count"))j.getInt("original_word_count") else null,
            j.optString("cleanup_outcome","none"),j.optString("cleanup_model").takeIf {it.isNotBlank()},j.optString("cleanup_warning").takeIf {it.isNotBlank()},
            j.optJSONArray("speech_steps")?.let {SpeechStepRow.listFromJson(it)}.orEmpty(),
            j.optString("active_version_id").takeIf {!j.isNull("active_version_id") && NoteVersions.VERSION_ID.matches(it)},
            j.optString("title_source").takeIf {it==TITLE_SUGGESTED},
            j.optString("cleanup_style").takeIf {PolishStyles.isValidId(it) && it!=PolishStyles.LIGHT},
            j.optInt("snippets_used").coerceIn(0,SnippetRules.MAX_PER_TAKE),
            j.optString("cleanup_provider").takeIf {!j.isNull("cleanup_provider")}?.let {PolishStepRow.clean(it)}?.takeIf {it.isNotBlank()},
            j.optJSONArray("polish_steps")?.let {runCatching {PolishStepRow.listFromJson(it)}.getOrDefault(emptyList())}.orEmpty(),
            j.optString("usage_run_id").takeIf {!j.isNull("usage_run_id") && UsageSets.ID.matches(it)},
            stopMs(j,STOP_TO_SPEECH),stopMs(j,STOP_TO_POLISHED))
    }
}

data class WeeklyScorecard(val words:Int=0,val sessions:Int=0,val durationMs:Long=0,val languages:Map<String,Int> = emptyMap(),
                           val dailyWords:List<Int> = List(7){0},val streak:Int=0,val totalNotes:Int=0) {
    companion object {
        fun calculate(all:List<TranscriptEntry>,now:Instant=Instant.now(),zone:ZoneId=ZoneId.systemDefault()):WeeklyScorecard {
            // A meeting is other people's words: it counts as a saved note, never in the words, sessions, streak or languages of the user's own dictation.
            val entries=all.ownDictation()
            val today=now.atZone(zone).toLocalDate()
            val monday=today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
            val week=entries.filter {e->val day=Instant.ofEpochMilli(e.createdAt).atZone(zone).toLocalDate();day>=monday && day<=today && e.createdAt<=now.toEpochMilli()}
            val daily=(0L..6L).map {offset->week.filter {Instant.ofEpochMilli(it.createdAt).atZone(zone).toLocalDate()==monday.plusDays(offset)}.sumOf {it.words}}
            val activeDays=entries.filter {it.createdAt<=now.toEpochMilli()}.map {Instant.ofEpochMilli(it.createdAt).atZone(zone).toLocalDate()}.toSet()
            var date=if(today in activeDays)today else today.minusDays(1);var streak=0
            while(date in activeDays) {streak++;date=date.minusDays(1)}
            return WeeklyScorecard(week.sumOf {it.words},week.size,week.sumOf {it.durationMs},
                week.flatMap {it.languages}.groupingBy {it}.eachCount(),daily,streak,all.size)
        }
    }
}

interface HistoryCipher {
    fun encrypt(bytes:ByteArray,aad:ByteArray):ByteArray
    fun decrypt(bytes:ByteArray,aad:ByteArray):ByteArray
}
/** Key provider is injectable for JVM tests; production uses a non-exportable Android Keystore key. */
class AesHistoryCipher(key:()->SecretKey):HistoryCipher {
    private val secret:SecretKey by lazy(key)
    override fun encrypt(bytes:ByteArray,aad:ByteArray):ByteArray {
        val cipher=Cipher.getInstance("AES/GCM/NoPadding");cipher.init(Cipher.ENCRYPT_MODE,secret);cipher.updateAAD(aad)
        return cipher.iv+cipher.doFinal(bytes)
    }
    override fun decrypt(bytes:ByteArray,aad:ByteArray):ByteArray {
        require(bytes.size>=28) {"Invalid encrypted history"}
        val cipher=Cipher.getInstance("AES/GCM/NoPadding");cipher.init(Cipher.DECRYPT_MODE,secret,GCMParameterSpec(128,bytes.copyOfRange(0,12)));cipher.updateAAD(aad)
        return cipher.doFinal(bytes.copyOfRange(12,bytes.size))
    }
    companion object {
        /** The Keystore backed cipher. Each [name] is its own non exportable key. */
        fun android(name:String="babbleflow_transcript_history_v1")=AesHistoryCipher {
            synchronized(AesHistoryCipher::class.java) {
                val store=KeyStore.getInstance("AndroidKeyStore").apply {load(null)}
                (store.getKey(name,null) as? SecretKey) ?: KeyGenerator.getInstance("AES","AndroidKeyStore").apply {
                    init(KeyGenParameterSpec.Builder(name,KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                        .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
                }.generateKey()
            }
        }
    }
}

class TranscriptDatabase(context:Context,name:String="babbleflow-history.db"):SQLiteOpenHelper(context,name,null,1) {
    override fun onCreate(db:SQLiteDatabase) {
        db.execSQL("CREATE TABLE transcripts (id TEXT PRIMARY KEY, created_at INTEGER NOT NULL, payload BLOB NOT NULL)")
        db.execSQL("CREATE INDEX transcript_dates ON transcripts(created_at DESC)")
    }
    /** Deleted notes and edited text must not linger in free pages of the file. */
    override fun onConfigure(db:SQLiteDatabase) {db.rawQuery("PRAGMA secure_delete=ON",null).use {it.moveToFirst()}}
    override fun onUpgrade(db:SQLiteDatabase,oldVersion:Int,newVersion:Int)=error("Unsupported history schema")
}
/** The notes known to name one recording, and how many notes could not be read to find out. */
class AudioUsers(val ids:List<String>,val unreadable:Int)
/** The recording ids that readable notes name, and the plain ids of notes that could not be read. */
class AudioIndex(val named:Set<String>,val unreadableIds:List<String>)
/** The notes that open, newest first, and the plain ids of the notes that do not. */
class ReadableNotes(val notes:List<TranscriptEntry>,val unreadableIds:Set<String>)
/** Id prefix of a note copied by a restore conflict. Such a note keeps the recording id of the note it copied. */
internal const val RESTORE_PREFIX="restore-"
private const val PASSES=3

class TranscriptStore(private val db:TranscriptDatabase,private val cipher:HistoryCipher) {
    @Synchronized fun put(entry:TranscriptEntry) {
        require(entry.text.isNotBlank() && entry.text.length<=100_000 && entry.original.length<=100_000 && entry.title.length<=200)
        require(entry.activeVersionId==null || NoteVersions.VERSION_ID.matches(entry.activeVersionId)) {"Invalid active version id"}
        val bytes=cipher.encrypt(entry.json(withTimings=true).toString().toByteArray(),aad(entry.id,entry.createdAt))
        val values=ContentValues().apply {put("id",entry.id);put("created_at",entry.createdAt);put("payload",bytes)}
        check(db.writableDatabase.insertWithOnConflict("transcripts",null,values,SQLiteDatabase.CONFLICT_REPLACE)!=-1L) {"Could not save transcript"}
    }
    @Synchronized fun all():List<TranscriptEntry> {
        val entries=mutableListOf<TranscriptEntry>()
        db.readableDatabase.query("transcripts",arrayOf("id","created_at","payload"),null,null,null,null,"created_at DESC, id DESC").use {cursor->
            while(cursor.moveToNext()) {
                val raw=cipher.decrypt(cursor.getBlob(2),aad(cursor.getString(0),cursor.getLong(1)))
                entries+=TranscriptEntry.fromJson(JsonGuard.objectValue(String(raw,Charsets.UTF_8)))
            }
        }
        return entries
    }
    /** [read] with a second try, so a Keystore that fails once does not make a restore copy a note that is fine. */
    private fun readTwice(row:Row):TranscriptEntry? = read(row) ?: read(row)
    /** Like [all] for the screens that list notes: a row that will not open is counted, not thrown. Backup, export and the shared voice checks use [all]. */
    fun readable():ReadableNotes {
        val notes=mutableListOf<TranscriptEntry>();val unreadable=mutableSetOf<String>()
        rows().forEach {row->read(row)?.let {notes+=it} ?: unreadable.add(row.id)}
        return ReadableNotes(notes,unreadable)
    }
    /** The newest note of the user's own voice, decrypting rows newest first only until one is found. Same order as [all]. A shared note and a row that will not open are skipped. */
    @Synchronized fun latestOwnVoice():TranscriptEntry? {
        db.readableDatabase.query("transcripts",arrayOf("id","created_at","payload"),null,null,null,null,"created_at DESC, id DESC").use {cursor->
            while(cursor.moveToNext()) {
                val entry=read(Row(cursor.getString(0),cursor.getLong(1),cursor.getBlob(2))) ?: continue
                if(TranscriptSource.isOwnVoice(entry.source))return entry
            }
            return null
        }
    }
    @Synchronized fun get(id:String):TranscriptEntry? {
        db.readableDatabase.query("transcripts",arrayOf("id","created_at","payload"),"id=?",arrayOf(id),null,null,null).use {cursor->
            if(!cursor.moveToFirst())return null
            return TranscriptEntry.fromJson(JsonGuard.objectValue(String(cipher.decrypt(cursor.getBlob(2),aad(cursor.getString(0),cursor.getLong(1))),Charsets.UTF_8)))
        }
    }
    @Synchronized fun pin(id:String,pinned:Boolean):TranscriptEntry? = get(id)?.copy(pinned=pinned)?.also(::put)
    @Synchronized fun update(id:String,text:String,title:String,pinned:Boolean):TranscriptEntry? {
        val old=get(id) ?: return null
        return old.copy(text=text,title=title.trim(),pinned=pinned,snippetsUsed=if(text==old.text)old.snippetsUsed else 0).also(::put)
    }
    @Synchronized fun delete(id:String)=db.writableDatabase.delete("transcripts","id=?",arrayOf(id))>0
    /** One stored note row as it sits in the database: the plain id and date, and the encrypted payload. */
    class Row(val id:String,val createdAt:Long,val payload:ByteArray)
    /** Every note row, nothing decrypted. Quick, so a caller can hold a lock for this and decrypt afterwards with [usersIn] or [audioIndexIn]. */
    @Synchronized fun rows():List<Row> {
        val rows=mutableListOf<Row>()
        db.readableDatabase.query("transcripts",arrayOf("id","created_at","payload"),null,null,null,null,"created_at DESC, id DESC").use {cursor->
            while(cursor.moveToNext())rows+=Row(cursor.getString(0),cursor.getLong(1),cursor.getBlob(2))
        }
        return rows
    }
    /** The stored row of [id], nothing decrypted: it says a note is there even when it will not open. */
    private fun row(id:String):Row? =
        db.readableDatabase.query("transcripts",arrayOf("id","created_at","payload"),"id=?",arrayOf(id),null,null,null).use {
            if(it.moveToFirst())Row(it.getString(0),it.getLong(1),it.getBlob(2)) else null
        }
    private fun read(row:Row):TranscriptEntry? =
        runCatching {TranscriptEntry.fromJson(JsonGuard.objectValue(String(cipher.decrypt(row.payload,aad(row.id,row.createdAt)),Charsets.UTF_8)))}.getOrNull()
    /**
     * Whether a row that will not open might name [recordingId]. The link lives only in the encrypted payload, so the plain id decides: a
     * normal note has the same id as its recording, and a restore copy (`restore-` and a digest) keeps the recording id of the note it copied.
     * Any other id cannot name this audio, so a lost row of an unrelated note never keeps it.
     */
    private fun mightName(row:Row,recordingId:String)=row.id==recordingId || row.id.startsWith(RESTORE_PREFIX)
    /**
     * Which notes name [recordingId]. A row that will not open (a lost key, a bad row) is counted in [AudioUsers.unreadable] only when its
     * plain id says it might name this audio (see [mightName]). Never throws. Decrypts, so call it without holding the repository lock.
     */
    fun usersIn(rows:List<Row>,recordingId:String):AudioUsers = usersInAll(rows,listOf(recordingId)).getValue(recordingId)
    /** [usersIn] for several recordings with one decrypt per row. Same rules per recording: an unreadable row counts only for an id it [mightName]. */
    fun usersInAll(rows:List<Row>,recordingIds:Collection<String>):Map<String,AudioUsers> {
        val ids=recordingIds.associateWith {mutableListOf<String>()};val unreadable=recordingIds.associateWith {0}.toMutableMap()
        rows.forEach {row->
            val entry=read(row)
            if(entry==null) {recordingIds.forEach {if(mightName(row,it))unreadable[it]=unreadable.getValue(it)+1}}
            else entry.recordingId?.let {ids[it]?.add(entry.id)}
        }
        return recordingIds.associateWith {AudioUsers(ids.getValue(it),unreadable.getValue(it))}
    }
    /** Which recordings the readable notes name, and the plain ids of the notes that could not be read. Decrypts, so call it without holding the repository lock. */
    fun audioIndexIn(rows:List<Row>):AudioIndex {
        val named=mutableSetOf<String>();val unreadable=mutableListOf<String>()
        rows.forEach {row->
            val entry=read(row)
            if(entry==null)unreadable+=row.id else entry.recordingId?.takeIf {it.isNotBlank()}?.let {named+=it}
        }
        return AudioIndex(named,unreadable)
    }
    /** Note ids from the plain column, nothing decrypted. */
    @Synchronized fun ids():Set<String> {
        val result=mutableSetOf<String>()
        db.readableDatabase.query("transcripts",arrayOf("id"),null,null,null,null,null).use {while(it.moveToNext())result+=it.getString(0)}
        return result
    }
    @Synchronized fun clear() {db.writableDatabase.delete("transcripts",null,null)}
    @Synchronized fun importBackup(entries:List<TranscriptEntry>):BackupImportResult=importBackupMapped(entries).first
    /**
     * The result, and for each backup note id the id it now lives under (a conflict copy is re keyed to `restore-<digest>`). A note on this phone is never
     * rewritten with other words: an edited restore copy stays as it is, and a row that will not open stays too while the backup's note goes beside it.
     * A backup note whose restore copy will not open has no target.
     */
    @Synchronized fun importBackupMapped(entries:List<TranscriptEntry>,meetingMerges:MutableList<TranscriptEntry>?=null):Pair<BackupImportResult,Map<String,String>> {
        BackupArchive.validate(BackupSnapshot(System.currentTimeMillis(),entries))
        val database=db.writableDatabase
        var added=0;var skipped=0;var conflicts=0
        val targets=mutableMapOf<String,String>()
        database.beginTransaction()
        try {
            entries.forEach {entry->
                val stored=row(entry.id);val existing=stored?.let(::readTwice)
                targets[entry.id]=entry.id
                if(stored==null) {put(entry);added++}
                else if(existing!=null && existing.withoutInsights()==entry.withoutInsights()) {
                    val enriched=existing.withMissingInsights(entry)
                    if(enriched!=existing)put(enriched)
                    skipped++
                }
                // A meeting note that differs from the one on this phone is not copied: the caller adds the backup's text as one version of the local note
                // (see [TranscriptRepository.importBackup]). The recording id match authenticates nothing, since the file can say anything; what keeps this
                // safe is that the LOCAL note is marked as a meeting (it is not guaranteed to come from this phone's speaker pass). The local note is never rewritten here.
                else if(meetingMerges!=null && existing!=null && isMeetingOf(existing,entry)) {meetingMerges+=entry;skipped++}
                else {
                    val digest=java.security.MessageDigest.getInstance("SHA-256").digest(entry.withoutInsights().json().toString().toByteArray())
                        .take(16).joinToString("") {"%02x".format(it)}
                    val conflict=entry.copy(id="$RESTORE_PREFIX$digest");targets[entry.id]=conflict.id
                    val copy=row(conflict.id);val previous=copy?.let(::readTwice)
                    if(copy==null) {put(conflict);added++;conflicts++}
                    // A copy that will not open is left alone, and nothing (no version either) is written under its id.
                    else if(previous==null) {targets.remove(entry.id);skipped++}
                    else {
                        // A copy the person has since changed is theirs: only an unchanged one takes the missing details.
                        if(previous.withoutInsights()==conflict.withoutInsights()) {
                            val enriched=previous.withMissingInsights(conflict);if(enriched!=previous)put(enriched)
                        }
                        skipped++
                    }
                }
            }
            database.setTransactionSuccessful()
        } finally {database.endTransaction()}
        return BackupImportResult(added,skipped,conflicts) to targets
    }
    private fun aad(id:String,created:Long)="$id:$created".toByteArray()
    private fun isMeetingOf(local:TranscriptEntry,incoming:TranscriptEntry)=
        local.source=="meeting" && incoming.source=="meeting" && !local.recordingId.isNullOrBlank() && local.recordingId==incoming.recordingId
}

data class HistoryPolicy(val enabled:Boolean,val epoch:Long)
/**
 * [versions] is null only in tests that do not exercise versions; production always wires it, so there a saved note's text never
 * changes without the previous text kept (ADR-006 section 1).
 */
class TranscriptRepository(private val context:Context,private val store:TranscriptStore,private val labels:NoteLabels?=null,
                           private val versions:NoteVersions?=null) {
    private val prefs=context.appPrefs()
    private val lock=Any()
    private val worker=CoroutineScope(SupervisorJob()+Dispatchers.IO)
    private val background=java.util.concurrent.CopyOnWriteArrayList<kotlinx.coroutines.Job>()
    /** Runs [block] on the repository's worker scope, so it never delays the screen that asked for it. */
    internal fun background(block:suspend ()->Unit) {
        val job=worker.launch {block()};background+=job;job.invokeOnCompletion {background-=job}
    }
    /** Test only: the worker jobs still running, so a test can wait for them instead of sleeping. */
    @VisibleForTesting internal fun pendingWork():List<kotlinx.coroutines.Job> = java.util.ArrayList(background)
    private val version=MutableStateFlow(0L)
    private val clearListeners=java.util.concurrent.CopyOnWriteArraySet<()->Unit>()
    val changes:StateFlow<Long> get()=version
    /** Held by [clear] from the epoch commit to the end of its listeners, and by [policy] alone. Always taken after [lock], never before it. */
    private val clearing=Any()
    /**
     * What a take or a job must check before it saves. Reads two preferences and never takes the repository lock, so the start of a take does not wait behind a slow
     * write, reload or sweep. It does wait for [clear] (only the clear itself, never a clear that is still queued for the lock): a stamp read during Clear history is the
     * new epoch only after every clear listener has wiped its store, as before. The repository's own write paths ([save], [saveProgress], [keepBeforeRerun]) also check
     * the setting and the epoch again under the lock, so a policy read before a clear or before history was turned off is refused there.
     */
    fun policy(privateSession:Boolean=false)=synchronized(clearing) {HistoryPolicy(!privateSession && prefs.getBoolean("save_history",true),prefs.getLong("history_epoch",0))}
    /**
     * Saves [entry]. A note that is already saved keeps its title, title source and pin, and when its text changes the previous text
     * is kept as a version first ([kind] says how the new text came to be). Throws [VersionKeepException] when that could not be done;
     * the note is then unchanged. [visit] groups edits that coalesce into one version.
     */
    suspend fun save(entry:TranscriptEntry,policy:HistoryPolicy,kind:String=VersionKind.TRANSCRIPTION,visit:String?=null,
                     allowed:()->Boolean = {true}):Boolean=withContext(Dispatchers.IO) {synchronized(lock) {
        // A throw anywhere after a row is written must still move the counter: deleteAudioIfUnshared relies on it to notice a note that now names some audio.
        // The one bump is in the finally below, and only when a row may have been written, so a refused save (history off, stale epoch) moves nothing.
        var wrote=false
        try {
        fun valid()=allowed() && policy.enabled && prefs.getBoolean("save_history",true) && policy.epoch==prefs.getLong("history_epoch",0)
        if(!valid())return@synchronized false
        val old=store.get(entry.id)
        if(old==null) {
            wrote=true
            store.put(entry)
            return@synchronized if(!valid()) {store.delete(entry.id);false} else true
        }
        // Note level fields belong to the saved note, not to the session that is saving over it.
        val plan=planChange(old,entry.copy(title=old.title,titleSource=old.titleSource,pinned=old.pinned,createdAt=old.createdAt,source=old.source,
            recordingId=old.recordingId,durationMs=old.durationMs),kind,policy.epoch,visit)
        val next=plan.entry
        wrote=true
        store.put(next)
        if(next.text!=old.text)labels?.delete(entry.id)
        if(!valid()) {
            // A clear made the extra rows unreadable already; otherwise the note goes back to what it was, with the row a coalesced
            // write replaced, so the note never points at a version whose text differs. A new version row, if any, stays unused.
            if(policy.epoch!=prefs.getLong("history_epoch",0)) {store.delete(entry.id);versions?.delete(entry.id)}
            else {store.put(old);plan.replaced?.let {r->runCatching {versions?.put(r,policy.epoch,setOf(r.id))}}}
            false
        } else true
        } finally {if(wrote)version.value++}
    }}
    /** How [saveProgress] ended. */
    enum class ProgressSave {
        /** The note now holds the text. */
        SAVED,
        /** History is off, or Clear history overtook the job: nothing was written. */
        REFUSED,
        /** The note is gone or its text is no longer the one this job wrote (the user edited it): nothing was written and the job stops touching it. */
        CHANGED,
    }
    /**
     * Writes the growing text of a shared file's note (share audio in). It is the one place a job's note is written piece by piece, and it keeps no versions:
     * half a transcript is not a text the user wrote, and a version per piece would bury the real ones. The first call ([expectedText] null) creates the
     * note. Later calls write only while the note still holds exactly [expectedText], the text this job wrote last, so an edit made while the job runs is
     * never overwritten. Title, title source, pin and date of a saved note stay as the user left them.
     */
    suspend fun saveProgress(entry:TranscriptEntry,policy:HistoryPolicy,expectedText:String?,allowed:()->Boolean={true}):ProgressSave=withContext(Dispatchers.IO) {synchronized(lock) {
        fun valid()=allowed() && policy.enabled && prefs.getBoolean("save_history",true) && policy.epoch==prefs.getLong("history_epoch",0)
        if(!valid())return@synchronized ProgressSave.REFUSED
        val old=store.get(entry.id)
        val next=when {
            old==null && expectedText==null->entry
            old==null || old.text!=expectedText->return@synchronized ProgressSave.CHANGED
            else->entry.copy(title=old.title,titleSource=old.titleSource,pinned=old.pinned,createdAt=old.createdAt,activeVersionId=old.activeVersionId)
        }
        if(old!=null && next.text!=old.text)labels?.delete(entry.id)
        store.put(next)
        version.value++
        // A policy that went stale during the write removes only a note this call created, never one that was already there.
        if(!valid()) {if(old==null)store.delete(entry.id) else store.put(old);return@synchronized ProgressSave.REFUSED}
        ProgressSave.SAVED
    }}
    fun enqueue(entry:TranscriptEntry,policy:HistoryPolicy,allowed:()->Boolean={true}) {
        background {
            runCatching {save(entry,policy,allowed=allowed)}.onFailure {
                withContext(Dispatchers.Main) {context.notice(context.getString(R.string.l10n_fin_c_history_save_failed))}
            }
        }
    }
    fun discardPending(id:String) {background {runCatching {delete(id)}}}
    /** Called inside [clear], after the epoch bump. Keep it short: it runs under the lock. */
    fun addClearListener(listener:()->Unit) {clearListeners+=listener}
    suspend fun entry(id:String):TranscriptEntry? = withContext(Dispatchers.IO) {synchronized(lock) {store.get(id)}}
    /** The source of note [id], or null when there is none. A short read on the caller's thread, for a screen that must know before it starts. */
    fun sourceOf(id:String):String? = synchronized(lock) {store.get(id)?.source}
    suspend fun entries():List<TranscriptEntry> = withContext(Dispatchers.IO) {store.all()}
    /** The notes a list screen can show, and the ids of those it cannot (see [TranscriptStore.readable]). */
    suspend fun readable():ReadableNotes = withContext(Dispatchers.IO) {store.readable()}
    /** The note ids, read from the plain id column: nothing is decrypted, so an unreadable note is still listed. */
    suspend fun ids():Set<String> = withContext(Dispatchers.IO) {synchronized(lock) {store.ids()}}
    /** The newest saved note only (the home screen widget reads its title). */
    suspend fun latestOwnVoice():TranscriptEntry? = withContext(Dispatchers.IO) {store.latestOwnVoice()}
    /** Edits a saved note. A text change keeps the previous text as a version first; throws [VersionKeepException] and changes nothing if that fails.
     * [baseHash] is [NoteLabels.hash] of the text the editor loaded or last saved. When the note holds other words by now, they stay a version of their own.
     * [fromNotePage] is set by the note page alone, the one editor with language tabs: with a matching [baseHash], the edit stays on the tab in use. */
    suspend fun update(id:String,text:String,title:String,pinned:Boolean,visit:String?=null,baseHash:String?=null,fromNotePage:Boolean=false)=withContext(Dispatchers.IO) {synchronized(lock) {
        val old=store.get(id) ?: return@synchronized null
        require(text.isNotBlank() && text.length<=100_000 && title.trim().length<=200)
        // A title the user changes is typed: it stops being a suggestion (ADR-006 section 3).
        // An edit that changes the text no longer shows what the snippets made, so "Snippet used" goes.
        val next=old.copy(text=text,title=title.trim(),pinned=pinned,titleSource=if(title.trim()==old.title)old.titleSource else null,snippetsUsed=if(text==old.text)old.snippetsUsed else 0)
        val changed=old.text!=text
        // The Recorder passes a [baseHash] too, and its words can equal a language version's, so the hash alone does not say which tab was typed on.
        val showed=baseHash!=null && NoteLabels.hash(old.text)==baseHash
        val saved=planChange(old,next,VersionKind.EDIT,epoch(),visit,coalesce=baseHash==null || showed,onShownText=fromNotePage && showed).entry
        store.put(saved)
        if(changed)labels?.delete(id)
        version.value++
        saved
    }}
    /**
     * Writes a suggested title only while the note still exists with the text that was sent ([textHash] is [NoteLabels.hash] of it) and the
     * history epoch is unchanged. The title must be blank, or, when [overwriteSuggested] is set (the button), blank or itself a suggestion.
     * A typed title is never touched. Sets `title_source` to "suggested". Returns whether it wrote.
     */
    suspend fun applySuggestedTitle(noteId:String,title:String,textHash:String,epoch:Long,overwriteSuggested:Boolean=false):Boolean=withContext(Dispatchers.IO) {synchronized(lock) {
        val old=store.get(noteId) ?: return@synchronized false
        if(epoch!=epoch() || NoteLabels.hash(old.text)!=textHash)return@synchronized false
        val replaceable=old.title.isBlank() || (overwriteSuggested && old.titleSource==TranscriptEntry.TITLE_SUGGESTED)
        if(!replaceable || title.isBlank() || title.length>200)return@synchronized false
        store.put(old.copy(title=title,titleSource=TranscriptEntry.TITLE_SUGGESTED))
        version.value++
        true
    }}
    /** Writes [title] as the user's own (it clears `title_source`) and touches nothing else, so the note's text, pin and versions stay as saved. */
    suspend fun setTypedTitle(noteId:String,title:String):Boolean=withContext(Dispatchers.IO) {synchronized(lock) {
        val old=store.get(noteId) ?: return@synchronized false
        val clean=title.trim()
        if(clean.isEmpty() || clean.length>200)return@synchronized false
        store.put(old.copy(title=clean,titleSource=null));version.value++
        true
    }}
    /**
     * The version [versionId] of [noteId], or null. A short read of one row on the caller's thread that never takes the history lock or the version store's lock (it can wait only for a write's database transaction), for a screen that must know
     * what the note shows before its first frame (the note page decides from it whether the language tab row is drawn, so opening a note
     * never moves the text).
     */
    fun activeVersionNow(noteId:String,versionId:String):NoteVersion? =
        runCatching {versions?.get(noteId,versionId,epoch())}.getOrNull()
    /** The note's earlier versions, oldest first. Empty for a note that never changed. */
    suspend fun versionsOf(noteId:String):List<NoteVersion> = withContext(Dispatchers.IO) {synchronized(lock) {
        versions?.let {runCatching {it.list(noteId,epoch())}.getOrDefault(emptyList())}.orEmpty()
    }}
    /**
     * Makes [versionId] the note's text. Title, title source, pin, createdAt, source and recordingId stay. The label row goes in the
     * same call. Returns the note, or null when the note or version is gone. Throws [VersionKeepException] and changes nothing if the
     * current text could not be kept first.
     */
    suspend fun useVersion(noteId:String,versionId:String):TranscriptEntry? = withContext(Dispatchers.IO) {synchronized(lock) {
        val store2=versions ?: return@synchronized null
        val old=store.get(noteId) ?: return@synchronized null
        val epoch=epoch()
        val list=listOrFail(store2,noteId,epoch)
        val target=list.firstOrNull {it.id==versionId} ?: return@synchronized null
        switchTo(store2,old,list,epoch,target)
    }}
    /** Keeps the note's current text if no version holds it, then points the note at [target]. Title, pin and createdAt stay; the label row goes. */
    private fun switchTo(store2:NoteVersions,old:TranscriptEntry,list:List<NoteVersion>,epoch:Long,target:NoteVersion,keepNoteFields:Boolean=false):TranscriptEntry {
        if(old.activeVersionId==target.id && old.text==target.text)return old
        val active=old.activeVersionId?.let {id->list.firstOrNull {it.id==id}}
        keepOldText(store2,old,list,epoch,setOfNotNull(active?.id,target.id))
        val next=if(keepNoteFields)old.copy(text=target.text,original=target.raw,originalWordCount=null,activeVersionId=target.id,snippetsUsed=0) else old.withVersion(target).copy(snippetsUsed=0)
        store.put(next);labels?.delete(old.id);version.value++
        return next
    }
    /**
     * Keeps [text] as a `rewrite` version of the note with [style], and makes it the note's text (ADR-010 section 1). [baseHash] and [baseRawHash] are
     * [NoteLabels.hash] of the note text and of its recognised words the rewrite was made from, and [epoch] the history epoch then. Under the lock, nothing is written unless the note still exists, the
     * history [epoch] is unchanged and the note's text still hashes to [baseHash]; then returns null. The write order is: the baseline of the
     * current text if no version holds it, the rewrite version, the note, and the label row is deleted. Throws [VersionKeepException] and
     * leaves the note as it was when a version could not be written. Title, pin, createdAt, source and recordingId never change, and
     * the style never reaches the note's polishing style.
     */
    suspend fun keepRewrite(noteId:String,text:String,style:String,model:String,baseHash:String,baseRawHash:String,epoch:Long):TranscriptEntry? = withContext(Dispatchers.IO) {synchronized(lock) {
        require(text.isNotBlank() && text.length<=VersionValidator.MAX_TEXT) {"A rewrite needs text within 100,000 characters"}
        require(REWRITE_STYLE.matches(style)) {"Bad rewrite style"}
        val old=store.get(noteId) ?: return@synchronized null
        if(epoch!=epoch() || NoteLabels.hash(old.text)!=baseHash || NoteLabels.hash(old.original)!=baseRawHash)return@synchronized null
        commitRewrite(old,text,style,"none",model.take(VersionValidator.MAX_NAME))
    }}
    /**
     * As recognised: makes the active version's `raw` the note's text. Switches to a version that already holds exactly that text, else
     * writes a `rewrite` version with style `verbatim`. Returns the note, or null when the note is gone or has no recognised text to return to.
     * Throws [VersionKeepException] and changes nothing if the current text could not be kept first.
     */
    suspend fun useRaw(noteId:String):TranscriptEntry? = withContext(Dispatchers.IO) {synchronized(lock) {
        val old=store.get(noteId) ?: return@synchronized null
        val raw=old.original
        if(raw.isBlank() || raw.length>VersionValidator.MAX_TEXT)return@synchronized null
        if(old.text==raw)return@synchronized old
        val store2=versions
        if(store2!=null) {
            val epoch=epoch()
            val list=listOrFail(store2,noteId,epoch)
            val active=old.activeVersionId?.let {id->list.firstOrNull {it.id==id}}
            val parent=active?.parent?.let {id->list.firstOrNull {it.id==id}}
            // The recognition this text came from is the parent of the active version; only without a parent is an equal text from
            // another recognition used, and then the note keeps its own speech and polish fields.
            if(parent!=null) {
                if(parent.text==raw && parent.raw==raw)return@synchronized switchTo(store2,old,list,epoch,parent)
            } else list.firstOrNull {it.text==raw && it.raw==raw}?.let {return@synchronized switchTo(store2,old,list,epoch,it,keepNoteFields=true)}
        }
        commitRewrite(old,raw,VersionStyle.VERBATIM,"none","")
    }}
    private fun commitRewrite(old:TranscriptEntry,text:String,style:String,outcome:String,model:String):TranscriptEntry {
        val store2=versions
        val shown=old.copy(text=text,cleanupOutcome=outcome,cleanupModel=model.ifBlank {null},cleanupWarning=null,textProcessingMs=null,cleanupProvider=null,polishSteps=emptyList())
        if(store2==null) {
            val next=shown.copy(originalWordCount=null,snippetsUsed=0);store.put(next);labels?.delete(old.id);version.value++
            return next
        }
        val epoch=epoch()
        val list=listOrFail(store2,old.id,epoch)
        val active=old.activeVersionId?.let {id->list.firstOrNull {it.id==id}}
        val baseline=keepOldText(store2,old,list,epoch,setOfNotNull(active?.id))
        val holder=active?.takeIf {it.text==old.text} ?: list.firstOrNull {it.text==old.text} ?: baseline
        val created=shown.asVersion(newVersionId(),VersionKind.REWRITE,stampAfter(list,baseline),active?.id ?: holder?.id)
            .copy(style=style)
        try {store2.put(created,epoch,setOfNotNull(created.id,holder?.id,active?.id))} catch(e:Exception) {throw VersionKeepException(e)}
        // Versions do not record snippets, so the note's text no longer shows what they made.
        val next=old.withVersion(created).copy(snippetsUsed=0)
        store.put(next);labels?.delete(old.id);version.value++
        return next
    }
    /**
     * Step 1 of Transcribe again (ADR-006 section 2), under the lock: keeps the note's current text as a baseline if no version holds it,
     * then keeps edited recording pages ([pages]: the joined originals and the joined shown text) as an `edit` version with `from_parts`
     * unless that text equals the originals or any version's text. Returns false when the note is gone (nothing to keep). Throws
     * [VersionKeepException] and leaves the note as it was if either write fails or history was turned off or cleared meanwhile.
     */
    suspend fun keepBeforeRerun(noteId:String,pages:Pair<String,String>?,policy:HistoryPolicy,
        /** The shown pages joined one part to a line, as notes were written before the parts became one running text. */
        oldShown:String?=null,allowed:()->Boolean={true}):Boolean=withContext(Dispatchers.IO) {synchronized(lock) {
        val old=store.get(noteId) ?: return@synchronized false
        fun valid()=allowed() && policy.enabled && prefs.getBoolean("save_history",true) && policy.epoch==epoch()
        if(!valid())throw VersionKeepException()
        val store2=versions ?: return@synchronized true
        val list=listOrFail(store2,noteId,policy.epoch)
        val active=old.activeVersionId?.let {id->list.firstOrNull {it.id==id}}
        val baseline=keepOldText(store2,old,list,policy.epoch,setOfNotNull(active?.id))
        val holder=baseline ?: active?.takeIf {it.text==old.text} ?: list.firstOrNull {it.text==old.text}
        val (raw,shown)=pages ?: (null to null)
        // Pages nobody changed can read differently from a note written with the old join: that is not an edit. Any other difference is one.
        val same=listOfNotNull(shown,oldShown)
        if(raw!=null && shown!=null && shown.isNotBlank() && shown!=raw && old.text !in same && list.none {it.text in same} && baseline?.text !in same) {
            val edit=old.copy(original=raw,text=shown).asVersion(newVersionId(),VersionKind.EDIT,stampAfter(list,baseline),
                active?.id ?: holder?.id).copy(fromParts=true)
            try {store2.put(edit,policy.epoch,setOfNotNull(edit.id,holder?.id,active?.id))} catch(e:Exception) {throw VersionKeepException(e)}
        }
        if(!valid())throw VersionKeepException()
        version.value++
        true
    }}
    private val REWRITE_STYLE=Regex("[a-z][a-z0-9_]{0,39}")
    private fun epoch()=prefs.getLong("history_epoch",0)
    private fun listOrFail(store2:NoteVersions,noteId:String,epoch:Long)=try {store2.list(noteId,epoch)} catch(e:Exception) {throw VersionKeepException(e)}
    /**
     * Writes the note's current state as a baseline unless some version already holds that text. Returns the baseline it wrote, if any.
     * [keep] are versions this change still needs; the baseline's write must not evict them. A baseline of a note with no rows yet
     * carries the note's own time (first); a later one carries now, so it is never the oldest row and the first to go at the cap.
     */
    /** The clock for version stamps. Tests pin it. */
    @androidx.annotation.VisibleForTesting internal var nowMs:()->Long={System.currentTimeMillis()}
    /** The baseline version that would keep [old]'s text, or null when a version already holds it. Writes nothing. */
    private fun baselineOf(old:TranscriptEntry,list:List<NoteVersion>):NoteVersion? {
        if(list.any {it.text==old.text})return null
        return old.asVersion(newVersionId(),VersionKind.TRANSCRIPTION,if(list.isEmpty())old.createdAt else stampAfter(list),baseline=true)
    }
    /**
     * The time for a new version: now, or else just after the latest row in [list] and the [baseline] written just before it. Versions are
     * listed by time and then by their random id, so two with one time would be listed in either order. At [VersionValidator.MAX_TIME], the
     * latest time a version can have, the result stays there and can tie.
     */
    private fun stampAfter(list:List<NoteVersion>,baseline:NoteVersion?=null):Long =
        minOf(maxOf(nowMs(),(baseline?.createdAt ?: -1L)+1,(list.maxOfOrNull {it.createdAt} ?: -1L)+1),VersionValidator.MAX_TIME)
    private fun keepOldText(store2:NoteVersions,old:TranscriptEntry,list:List<NoteVersion>,epoch:Long,keep:Set<String>):NoteVersion? {
        val baseline=baselineOf(old,list) ?: return null
        try {store2.put(baseline,epoch,keep+baseline.id)} catch(e:Exception) {throw VersionKeepException(e)}
        return baseline
    }
    private var lastEdit:Triple<String,String,String?>?=null
    /** What [planChange] decided: the note to store, and the version row a coalesced write replaced (to put back if the save is undone). */
    private class Plan(val entry:TranscriptEntry,val replaced:NoteVersion?=null)
    /**
     * Plans a text change of a saved note and writes the versions it needs, before the note itself. The note is not touched here,
     * so any throw leaves it as it was. Every write protects the version that holds the note's previous text and the one in use.
     */
    private fun planChange(old:TranscriptEntry,next:TranscriptEntry,kind:String,epoch:Long,visit:String?,coalesce:Boolean=true,onShownText:Boolean=false):Plan {
        val store2=versions
        // Retry polishing that returns the same text: only the cleanup fields change, and no version is written. The active version's
        // polish snapshot follows when it holds this text; that part is best effort and never fails the save.
        if(kind==VersionKind.POLISH && next.text==old.text) {
            val updated=old.copy(title=next.title,titleSource=next.titleSource,pinned=next.pinned,cleanupOutcome=next.cleanupOutcome,
                cleanupModel=next.cleanupModel,cleanupWarning=next.cleanupWarning,textProcessingMs=next.textProcessingMs,cleanupStyle=next.cleanupStyle,
                cleanupProvider=next.cleanupProvider,polishSteps=next.polishSteps)
            val replaced=runCatching {
                val holder=store2?.list(old.id,epoch)?.firstOrNull {it.id==old.activeVersionId && it.text==old.text}
                holder?.copy(polish=updated.polishSnapshot())?.withStyleOf(updated)?.takeIf {it!=holder}?.also {store2.put(it,epoch,setOf(it.id))}?.let {holder}
            }.getOrNull()
            return Plan(updated,replaced)
        }
        // Same text: only note level fields change. Speech and polish fields stay, since no version would match a new set.
        if(next.text==old.text)return Plan(old.copy(title=next.title,titleSource=next.titleSource,pinned=next.pinned))
        if(store2==null)return Plan(next.copy(activeVersionId=old.activeVersionId))
        val list=listOrFail(store2,old.id,epoch)
        val active=old.activeVersionId?.let {id->list.firstOrNull {it.id==id}}
        val now=System.currentTimeMillis()
        // An edit made on a language tab stays that tab's version (design: the tab row), so the version it was made from stays the original.
        // Text typed over anything else (the Recorder, a page that is behind the note) is a plain edit, whatever version is in use by now.
        val language=active?.takeIf {onShownText && kind==VersionKind.EDIT && it.kind==VersionKind.REWRITE && PolishedIn.codeOf(it.style)!=null}
        val equal=list.firstOrNull {it.text==next.text}
        if(equal!=null) {
            keepOldText(store2,old,list,epoch,setOfNotNull(active?.id,equal.id))
            return Plan(next.withVersion(equal))
        }
        // Only the newest edit is updated in place: a version the user just switched back to must never be overwritten.
        if(coalesce && kind==VersionKind.EDIT && active!=null && active.kind==VersionKind.EDIT && !active.baseline && active.id==list.lastOrNull()?.id &&
            ((visit!=null && lastEdit==Triple(old.id,active.id,visit)) || now-active.createdAt in 0L until COALESCE_MS)) {
            val updated=active.copy(raw=next.original,text=next.text,speech=next.speechSnapshot(),polish=next.polishSnapshot()).withStyleOf(next)
            try {store2.put(updated,epoch,setOf(updated.id))} catch(e:Exception) {throw VersionKeepException(e)}
            lastEdit=Triple(old.id,updated.id,visit)
            return Plan(next.copy(activeVersionId=updated.id),active)
        }
        // A second save on a language tab in the same visit updates the edit it made. The version the model wrote is never overwritten.
        if(language!=null && visit!=null && language.id==list.lastOrNull()?.id && lastEdit==Triple(old.id,language.id,visit)) {
            val updated=language.copy(text=next.text)
            try {store2.put(updated,epoch,setOfNotNull(updated.id,updated.parent))} catch(e:Exception) {throw VersionKeepException(e)}
            return Plan(next.copy(activeVersionId=updated.id),language)
        }
        val baseline=keepOldText(store2,old,list,epoch,setOfNotNull(active?.id))
        val holder=active?.takeIf {it.text==old.text} ?: list.firstOrNull {it.text==old.text} ?: baseline
        val first=list.firstOrNull {it.kind==VersionKind.TRANSCRIPTION}?.id ?: baseline?.id
        val parent=if(kind==VersionKind.POLISH)first ?: active?.id else active?.id ?: baseline?.id
        val plain=next.asVersion(newVersionId(),kind,stampAfter(list,baseline),parent)
        val created=if(language==null)plain else plain.copy(kind=VersionKind.REWRITE,style=language.style,parent=language.parent)
        try {store2.put(created,epoch,setOfNotNull(created.id,holder?.id,active?.id,language?.parent))} catch(e:Exception) {throw VersionKeepException(e)}
        if(kind==VersionKind.EDIT)lastEdit=Triple(old.id,created.id,visit)
        return Plan(next.copy(activeVersionId=created.id))
    }
    /** The ids of the notes whose audio is [recordingId]. More than one after a restore copied a note; the audio is deleted only with the last. A note that cannot be read is left out: see [audioUsers]. */
    suspend fun notesNaming(recordingId:String):List<String> = audioUsers(recordingId).ids
    /** Like [notesNaming], and says how many notes could not be read. One unreadable note never blocks a delete of another. */
    suspend fun audioUsers(recordingId:String):AudioUsers = withContext(Dispatchers.IO) {store.usersIn(synchronized(lock) {store.rows()},recordingId)}
    /**
     * Runs [deleteAudio] only if, at that moment, no readable note other than [noteId] names [recordingId] and no unreadable note might. Returns whether it ran.
     * Rows are read under the lock with the write counter, decrypted after the lock is released (decrypting is slow, and a held lock stalls every note action),
     * then [deleteAudio] runs under the lock only if the counter has not moved since the rows were read. Every writer of a note bumps the counter under the same
     * lock, so a note saved, restored or imported in between makes the pass start again instead of being missed. After [PASSES] moved passes, or on any read fault,
     * nothing is deleted: the audio is kept, because keeping it can be undone and deleting it cannot.
     */
    suspend fun deleteAudioIfUnshared(recordingId:String,noteId:String,deleteAudio:()->Unit):Boolean =
        deleteAudioIfUnshared(listOf(recordingId),noteId) {deleteAudio()}.isNotEmpty()
    /**
     * [deleteAudioIfUnshared] for many recordings with one read and one decrypt. Rows and the counter are read once under the lock, decrypted once outside it,
     * and under one counter check [deleteAudio] runs for every id that no other note names and no unreadable note might. Returns the ids it ran for.
     * A recording that a note names is skipped and the rest still go (that answer cannot change by waiting). If the counter moved the whole pass starts again,
     * and after [PASSES] moved passes or on any read fault nothing is deleted at all, so every recording stays.
     */
    suspend fun deleteAudioIfUnshared(recordingIds:Collection<String>,noteId:String,deleteAudio:(String)->Unit):Set<String> = withContext(Dispatchers.IO) {
        val wanted=recordingIds.toSet()
        if(wanted.isEmpty())return@withContext emptySet()
        for(pass in 1..PASSES) {
            val (rows,stamp)=synchronized(lock) {store.rows() to version.value}
            val users=runCatching {store.usersInAll(rows,wanted)}.getOrNull() ?: return@withContext emptySet()
            val free=wanted.filter {id->val u=users.getValue(id);u.ids.none {it!=noteId} && u.unreadable==0}
            if(free.isEmpty())return@withContext emptySet()
            val ran=synchronized(lock) {if(version.value==stamp) {free.forEach(deleteAudio);true} else false}
            if(ran)return@withContext free.toSet()
        }
        emptySet()
    }
    /** What the notes name, for the leftover check. The rows are read under the lock and decrypted after it is released. */
    suspend fun audioIndex():AudioIndex = withContext(Dispatchers.IO) {store.audioIndexIn(synchronized(lock) {store.rows()})}
    suspend fun pin(id:String,pinned:Boolean)=withContext(Dispatchers.IO) {synchronized(lock) {store.pin(id,pinned).also {version.value++}}}
    suspend fun delete(id:String)=withContext(Dispatchers.IO) {synchronized(lock) {
        store.delete(id).also {labels?.delete(id);versions?.let {v->runCatching {v.delete(id)}};version.value++}   // a failed version delete is swept later
    }.also {runCatching {ShareImportService.cancelReady(context,id)}}}   // a ready notification of a shared note shows its words: it goes with the note
    suspend fun clear()=withContext(Dispatchers.IO) {synchronized(lock) {synchronized(clearing) {
        check(prefs.edit().putLong("history_epoch",prefs.getLong("history_epoch",0)+1).commit())
        store.clear();labels?.wipe();versions?.wipe();clearListeners.forEach {runCatching(it)};version.value++
    }}.also {runCatching {ShareImportService.cancelReady(context,null)}}}
    /**
     * Saves one note's labels only while the note still exists with the text that was read and the history epoch is unchanged.
     * Checked under the lock before and after the write, like [save], so a delete or clear during a run leaves nothing behind.
     */
    suspend fun saveLabel(label:NoteLabel,epoch:Long,allowed:()->Boolean={true}):Boolean=withContext(Dispatchers.IO) {synchronized(lock) {
        val store2=labels ?: return@synchronized false
        fun valid()=allowed() && epoch==prefs.getLong("history_epoch",0) && store.get(label.noteId)?.let {NoteLabels.hash(it.text)==label.textSha256}==true
        if(!valid())return@synchronized false
        store2.put(label,epoch)
        if(!valid()) {store2.delete(label.noteId);false} else {version.value++;true}
    }}
    /** Labels that are safe to show: current epoch, the note exists, its text hash matches. Everything else is deleted here (the orphan sweep). */
    suspend fun sweepLabels():List<NoteLabel> = withContext(Dispatchers.IO) {synchronized(lock) {
        val store2=labels ?: return@synchronized emptyList()
        val epoch=prefs.getLong("history_epoch",0)
        try {
            store2.all().mapNotNull {row->
                val label=row.label
                val note=runCatching {store.get(row.noteId)}
                // A note that will not open hides only its own label. The label is kept, also when it does not open either: a Keystore that fails for a moment deletes nothing.
                if(row.epoch==epoch && note.isFailure)return@mapNotNull null
                val keep=label!=null && row.epoch==epoch && note.getOrNull()?.let {NoteLabels.hash(it.text)==label.textSha256}==true
                if(keep)label else {store2.delete(row.noteId);null}
            }
        } catch(e:Exception) {emptyList()}
    }}
    /** Deletes version rows whose note is gone or whose epoch is old. Reads plain columns only. Runs when History loads. */
    suspend fun sweepVersions():Int = withContext(Dispatchers.IO) {synchronized(lock) {
        val store2=versions ?: return@synchronized 0
        runCatching {store2.sweep(store.ids(),epoch())}.getOrDefault(0)
    }}
    /** "Retry failed notes": drops the failed rows so the next run reads those notes again. */
    suspend fun clearFailedLabels()=withContext(Dispatchers.IO) {synchronized(lock) {
        labels?.all()?.filter {it.label?.ok==false}?.forEach {labels.delete(it.noteId)};version.value++
    }}
    /** "Forget theme analysis": the whole labels file goes, notes stay. */
    suspend fun forgetLabels()=withContext(Dispatchers.IO) {synchronized(lock) {labels?.wipe();version.value++}}
    /**
     * The notes and, when [includeVersions], each note's versions, read together under the lock. A pointer to a version that is not
     * exported is cleared, and step rows are cut to the backup contract so an old note with long step strings cannot block a backup.
     */
    suspend fun backupData(includeVersions:Boolean):Pair<List<TranscriptEntry>,Map<String,List<NoteVersion>>> = withContext(Dispatchers.IO) {synchronized(lock) {
        val notes=store.all().map {it.copy(speechSteps=it.speechSteps.take(SpeechStepRow.MAX_ROWS).map {r->r.clamped()},
            polishSteps=it.polishSteps.take(PolishStepRow.MAX_ROWS).map {r->r.clamped()},cleanupProvider=it.cleanupProvider?.let {p->PolishStepRow.clean(p)})}
        val store2=versions
        if(!includeVersions || store2==null)return@synchronized notes.map {it.copy(activeVersionId=null)} to emptyMap()
        val epoch=epoch();val found=mutableMapOf<String,List<NoteVersion>>()
        notes.map {note->
            // A listing that fails fails the export: a backup that silently lacks versions looks complete and is not.
            val list=try {TranscriptRepository.trimForBackup(store2.list(note.id,epoch),note.activeVersionId)}
                catch(e:Exception) {throw BackupFailure("Could not read earlier versions. Try again, or turn off Include earlier versions.")}
            if(list.isNotEmpty())found[note.id]=list
            note.copy(activeVersionId=note.activeVersionId?.takeIf {id->list.any {it.id==id}})
        } to found
    }}
    /**
     * Restores notes, then each note's [versionMap] entry (keyed by the backup's note id). Everything is validated before any write,
     * stale version rows are swept first, and versions are merged as a union by id that never evicts a local version (incoming
     * ones fill the room left under the cap, newest first), so a repeat restore adds nothing. A failure between the two steps leaves notes without some versions; restoring again fills them.
     */
    suspend fun importBackup(entries:List<TranscriptEntry>,versionMap:Map<String,List<NoteVersion>> = emptyMap()):BackupImportResult=withContext(Dispatchers.IO) {synchronized(lock) {
        // Notes commit in their own transaction before the version phase, which can throw: the counter moves either way (see [deleteAudioIfUnshared]).
        try {
        BackupArchive.validate(BackupSnapshot(System.currentTimeMillis(),entries,versions=versionMap))
        val store2=versions
        if(store2!=null)runCatching {store2.sweep(store.ids(),epoch())}
        // A pointer is kept only when the backup brings the version it names.
        val normalized=entries.map {e->e.copy(activeVersionId=e.activeVersionId?.takeIf {id->versionMap[e.id]?.any {it.id==id}==true})}
        val meetingMerges=mutableListOf<TranscriptEntry>();var notAdded=0
        val (result,targets)=store.importBackupMapped(normalized,if(store2!=null)meetingMerges else null)
        if(store2!=null) {
            val epoch=epoch()
            val merged=meetingMerges.map {it.id}.toSet()
            versionMap.forEach {(source,incoming)->
                // A meeting that was merged takes exactly one version (its text, below), never the versions the file carries for it.
                if(source in merged)return@forEach
                val target=targets[source] ?: return@forEach
                val existing=store2.list(target,epoch);val have=existing.map {it.id}.toSet()
                val fresh=incoming.filter {it.id !in have}.map {it.copy(noteId=target)}
                if(fresh.isEmpty())return@forEach
                // A restore never deletes local data: this phone's own versions all stay, and incoming ones (newest first) fill what room is left under the cap.
                val room=NoteVersions.MAX_PER_NOTE-existing.size
                if(room<=0)return@forEach
                val active=store.get(target)?.activeVersionId
                val first=(existing+fresh).filter {it.kind==VersionKind.TRANSCRIPTION}.minWithOrNull(compareBy({it.createdAt},{it.id}))?.id
                // The note's active version and its first recognition come first (as in a file backup), then the newest.
                val add=fresh.sortedWith(compareBy<NoteVersion> {if(it.id==active || it.id==first)0 else 1}.thenByDescending {it.createdAt}.thenBy {it.id}).take(room)
                val keep=have+add.map {it.id}+setOfNotNull(active)
                add.forEach {store2.put(it,epoch,keep)}
            }
            // A meeting note that differs from the local one keeps its current text; the backup's text joins as one more version. Added only when no version
            // already has that text and the note's raw row count leaves room for it (and for a baseline of this phone's own text when no version holds it),
            // so nothing is ever evicted. The backup text is stamped now, never backdated, and carries no provider or model from the file.
            meetingMerges.forEach {incoming->
                val local=store.get(incoming.id) ?: return@forEach
                if(local.text==incoming.text)return@forEach
                val added=runCatching {
                    val list=store2.list(local.id,epoch)
                    if(list.any {it.text==incoming.text})return@runCatching true
                    val needBaseline=list.none {it.text==local.text}
                    if(store2.rowCount(local.id,epoch)+(if(needBaseline)2 else 1)>NoteVersions.MAX_PER_NOTE)return@runCatching false
                    val keep=list.map {it.id}.toSet()+setOfNotNull(local.activeVersionId)
                    // Everything is built and checked before anything is written, so a text that fails the contract leaves no baseline behind.
                    val baseline=baselineOf(local,list)
                    val kind=if(baseline!=null || list.any {it.kind==VersionKind.TRANSCRIPTION})VersionKind.TRANSCRIPTION else VersionKind.EDIT
                    // Strictly after every existing row (and the baseline): a tie would let eviction, which breaks ties by id, pick this text as the protected first transcription.
                    val at=stampAfter(list,baseline)
                    val created=NoteVersion(newVersionId(),local.id,kind,raw=incoming.original,text=incoming.text,createdAt=at)
                    if(VersionValidator.payload(created.noteId,created.id,created.json())==null || NoteVersions.encodedSize(created)>NoteVersions.MAX_PAYLOAD)return@runCatching false
                    if(baseline!=null)try {store2.put(baseline,epoch,keep+baseline.id)} catch(e:Exception) {throw VersionKeepException(e)}
                    store2.put(created,epoch,keep+setOfNotNull(baseline?.id)+created.id)
                    true
                }.getOrDefault(false)
                if(!added)notAdded++
            }
            // A pointer to an incoming version that found no room would dangle: the note keeps its text and loses only that pointer.
            targets.values.toSet().forEach {target->
                val note=store.get(target) ?: return@forEach
                val pointer=note.activeVersionId ?: return@forEach
                if(store2.list(target,epoch).none {it.id==pointer})store.put(note.copy(activeVersionId=null))
            }
        }
        result.copy(meetingTextsNotAdded=notAdded)
        } finally {version.value++}
    }}
    companion object {
        /** At most [NoteVersions.MAX_PER_NOTE] versions: the active one, the first recognition, then the newest. Dropped from the export only. */
            internal fun trimForBackup(list:List<NoteVersion>,active:String?):List<NoteVersion> {
            if(list.size<=NoteVersions.MAX_PER_NOTE)return list
            val sorted=list.sortedWith(compareBy({it.createdAt},{it.id}))
            val must=setOfNotNull(active,sorted.firstOrNull {it.kind==VersionKind.TRANSCRIPTION}?.id)
            var room=NoteVersions.MAX_PER_NOTE-sorted.count {it.id in must}
            val keep=sorted.asReversed().filter {v->v.id in must || (room>0).also {if(it)room--}}.map {it.id}.toSet()
            return sorted.filter {it.id in keep}
        }
        /** An edit made less than this long after the active edit version updates it instead of adding another. */
        const val COALESCE_MS=10*60_000L
        @Volatile private var instance:TranscriptRepository?=null
        fun get(c:Context):TranscriptRepository=instance ?: synchronized(this) {
            instance ?: build(c,AesHistoryCipher.android())
        }
        private fun build(c:Context,cipher:AesHistoryCipher):TranscriptRepository {
            val app=c.applicationContext
            return TranscriptRepository(app,TranscriptStore(TranscriptDatabase(app),cipher),NoteLabels(NoteLabelDatabase(app),cipher),
                NoteVersions(NoteVersionDatabase(app),cipher))
                .also {instance=it;it.addClearListener {UsageSinks.sink(app).clearCalls()};it.addClearListener {clearRecapPictures(app)}}
        }
        /** Test only: the shared repository with a cipher that works without the Android Keystore. `get` stays wired to the Keystore. */
        @VisibleForTesting internal fun createForTest(c:Context,cipher:AesHistoryCipher):TranscriptRepository=synchronized(this) {build(c,cipher)}
        @VisibleForTesting internal fun resetForTest() {synchronized(this) {instance=null}}
    }
}

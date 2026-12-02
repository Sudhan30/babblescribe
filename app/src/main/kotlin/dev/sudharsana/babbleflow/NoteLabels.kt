package dev.sudharsana.babbleflow

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.text.Normalizer
import java.util.Locale

/** Fixed vocabularies for themes and tone (ADR-003 section 3). Nothing outside these sets is ever stored or shown. */
object LabelSets {
    const val PROMPT_VERSION="themes-tone-v1"
    val AREAS=listOf("work","projects","money","family","friends","health","home","food","travel","learning","technology","shopping","errands","hobbies","ideas","other")
    val TONES=listOf("neutral","calm","upbeat","urgent","frustrated")
    val REGISTERS=listOf("casual","neutral","formal")
    val ROUTES=listOf("server","cloud","phone")
    fun areaName(area:String)=area.replaceFirstChar {it.titlecase(Locale.ROOT)}
}

data class LabelTheme(val area:String,val topic:String)
/** One note's labels. The hash of the labelled text lives here, inside the ciphertext, because a bare hash of a short note can be guessed. */
data class NoteLabel(
    val noteId:String,val textSha256:String,val promptVersion:String=LabelSets.PROMPT_VERSION,val model:String="",val route:String="server",
    val host:String="",val ok:Boolean=true,val truncated:Boolean=false,val themes:List<LabelTheme> = emptyList(),
    val tone:String?=null,val register:String?=null,val labelledAt:Long=0,val attempts:Int=1,
) {
    fun json()=JSONObject().put("v",1).put("text_sha256",textSha256).put("prompt_version",promptVersion).put("model",model).put("route",route)
        .put("host",host).put("status",if(ok)"ok" else "failed").put("truncated",truncated)
        .put("themes",JSONArray().apply {themes.forEach {put(JSONObject().put("area",it.area).put("topic",it.topic))}})
        .put("tone",tone ?: JSONObject.NULL).put("register",register ?: JSONObject.NULL).put("labelled_at",labelledAt).put("attempts",attempts)
}

/** Shared by the store, the server route and the cloud route. Invalid parts are dropped or neutralised, never repaired. */
object LabelValidator {
    private val STOPWORDS=setOf("a","an","the","my","our","and","or","of","to","in","on","it","this","that","thing","things","stuff","note","notes","something","other")
    private val URL_LIKE=Regex("(?i)(https?|ftp|www)\\b|://")
    const val MAX_THEMES=3
    const val MAX_TOPIC_WORDS=4
    private val IGNORABLE=setOf(0x34F,0x115F,0x1160,0x17B4,0x17B5,0x3164,0xFFA0)
    private fun ignorable(c:Char)=c.code in IGNORABLE || c.code in 0x180B..0x180F || c.code in 0xFE00..0xFE0F
    private fun baseLetter(ch:Char):Boolean {
        val script=Character.UnicodeScript.of(ch.code)
        return Character.isLetter(ch) && (script==Character.UnicodeScript.LATIN || script==Character.UnicodeScript.TAMIL)
    }
    private fun mark(ch:Char):Boolean {
        val type=Character.getType(ch).toByte()
        if(type!=Character.NON_SPACING_MARK && type!=Character.COMBINING_SPACING_MARK)return false
        val script=Character.UnicodeScript.of(ch.code)
        return script==Character.UnicodeScript.TAMIL || script==Character.UnicodeScript.INHERITED || script==Character.UnicodeScript.LATIN
    }
    /** Letters of Latin or Tamil, digits, and at most two marks straight after a letter. Default ignorables are never allowed. */
    private fun charsOk(text:String):Boolean {
        var marks=0;var afterLetter=false
        for(ch in text) {
            if(ignorable(ch))return false
            when {
                baseLetter(ch)->{marks=0;afterLetter=true}
                mark(ch)->{if(!afterLetter || ++marks>2)return false}
                Character.getType(ch)==Character.DECIMAL_DIGIT_NUMBER.toInt() || ch==' ' || ch=='\'' || ch=='&'->{marks=0;afterLetter=false}
                else->return false
            }
        }
        return true
    }
    /** The cleaned topic, or null when it breaks a rule: 1 to 4 words, 2 to 40 characters, Latin and Tamil letters, digits, space, apostrophe and ampersand. */
    fun topic(raw:String?):String? {
        if(raw==null || raw.length>200 || raw.any {Character.isISOControl(it) || isHiddenControl(it) || Character.getType(it)==Character.FORMAT.toInt()})return null
        val text=Normalizer.normalize(raw,Normalizer.Form.NFKC).trim().replace(Regex("\\s+")," ")
        if(text.length !in 2..40)return null
        if(text.any {isHiddenControl(it)} || !charsOk(text))return null
        if(URL_LIKE.containsMatchIn(text))return null
        val words=text.split(' ')
        if(words.size !in 1..MAX_TOPIC_WORDS)return null
        if(words.all {it.lowercase(Locale.ROOT) in STOPWORDS})return null
        return text
    }
    fun area(raw:String?)=raw?.takeIf {it in LabelSets.AREAS} ?: "other"
    fun tone(raw:String?)=raw?.takeIf {it in LabelSets.TONES}
    fun register(raw:String?)=raw?.takeIf {it in LabelSets.REGISTERS}
    /** Free text from a model reduced to the contract: at most 3 valid themes, enums or null. */
    fun themes(raw:List<Pair<String?,String?>>):List<LabelTheme> =
        raw.mapNotNull {(area,topic)->topic(topic)?.let {LabelTheme(area(area),it)}}.distinct().take(MAX_THEMES)
    /** Rebuilds a stored payload, or null when anything is outside the contract. Used on every read. */
    fun payload(noteId:String,j:JSONObject):NoteLabel? {
        if(j.optInt("v")!=1)return null
        val sha=j.optString("text_sha256");if(!Regex("[0-9a-f]{64}").matches(sha))return null
        val route=j.optString("route").takeIf {it in LabelSets.ROUTES} ?: return null
        val status=j.optString("status");if(status!="ok" && status!="failed")return null
        val array=j.optJSONArray("themes") ?: return null
        if(array.length()>MAX_THEMES)return null
        val themes=(0 until array.length()).map {i->
            val t=array.optJSONObject(i) ?: return null
            val area=t.optString("area");val topic=topic(t.optString("topic")) ?: return null
            if(area !in LabelSets.AREAS || topic!=t.optString("topic"))return null
            LabelTheme(area,topic)
        }
        val tone=if(j.isNull("tone"))null else tone(j.optString("tone")) ?: return null
        val register=if(j.isNull("register"))null else register(j.optString("register")) ?: return null
        val model=j.optString("model");val host=j.optString("host");val version=j.optString("prompt_version")
        if(model.length>100 || host.length>253 || version.length>40 || version.isEmpty())return null
        return NoteLabel(noteId,sha,version,model,route,host,status=="ok",j.optBoolean("truncated"),themes,tone,register,j.optLong("labelled_at"),j.optInt("attempts",1).coerceIn(1,9))
    }
}

class NoteLabelDatabase(private val context:Context,name:String=NAME):SQLiteOpenHelper(context,name,null,1) {
    override fun onCreate(db:SQLiteDatabase) {
        db.execSQL("CREATE TABLE labels (note_id TEXT PRIMARY KEY, epoch INTEGER NOT NULL, payload BLOB NOT NULL)")
    }
    override fun onConfigure(db:SQLiteDatabase) {db.rawQuery("PRAGMA secure_delete=ON",null).use {it.moveToFirst()}}
    override fun onUpgrade(db:SQLiteDatabase,oldVersion:Int,newVersion:Int)=error("Unsupported labels schema")
    /** Closes and deletes the file. The helper creates a fresh empty one on next use. */
    fun wipe() {close();context.deleteDatabase(databaseName)}
    companion object {const val NAME="babbleflow-note-labels.db"}
}

/** A row as stored. [label] is null when the payload was oversize, would not decrypt or broke the contract. */
data class StoredLabel(val noteId:String,val epoch:Long,val label:NoteLabel?)

/**
 * Encrypted per-note labels in their own database, under the history key but a different AAD prefix, so a label blob can never be
 * opened as a transcript or moved to another note or epoch. Backups, exports and shares never see this class.
 */
class NoteLabels(private val db:NoteLabelDatabase,private val cipher:HistoryCipher) {
    @Synchronized fun put(label:NoteLabel,epoch:Long) {
        require(ID.matches(label.noteId)) {"Invalid note id for labels"}
        require(LabelValidator.payload(label.noteId,label.json())!=null) {"Label breaks the contract"}
        val bytes=label.json().toString().toByteArray()
        require(bytes.size<=MAX_PAYLOAD) {"Label payload too large"}
        val values=ContentValues().apply {put("note_id",label.noteId);put("epoch",epoch);put("payload",cipher.encrypt(bytes,aad(label.noteId,epoch)))}
        check(db.writableDatabase.insertWithOnConflict("labels",null,values,SQLiteDatabase.CONFLICT_REPLACE)!=-1L) {"Could not save labels"}
    }
    @Synchronized fun all():List<StoredLabel> {
        val rows=mutableListOf<StoredLabel>()
        db.readableDatabase.query("labels",arrayOf("note_id","epoch","payload"),null,null,null,null,"note_id").use {cursor->
            while(cursor.moveToNext()) {
                val id=cursor.getString(0);val epoch=cursor.getLong(1);val blob=cursor.getBlob(2)
                val label=if(blob.size>MAX_BLOB)null else runCatching {
                    LabelValidator.payload(id,JsonGuard.objectValue(String(cipher.decrypt(blob,aad(id,epoch)),Charsets.UTF_8)))
                }.getOrNull()
                rows+=StoredLabel(id,epoch,label)
            }
        }
        return rows
    }
    @Synchronized fun delete(id:String)=db.writableDatabase.delete("labels","note_id=?",arrayOf(id))>0
    @Synchronized fun wipe()=db.wipe()
    private fun aad(id:String,epoch:Long)=aadFor(id,epoch)
    companion object {
        /** NUL separators: a transcript AAD is "$id:$created", and no label AAD can equal one because the domain tag is followed by a NUL. */
        const val AAD_PREFIX="note-labels-v1"
        fun aadFor(id:String,epoch:Long)="$AAD_PREFIX\u0000$id\u0000$epoch".toByteArray()
        /** Note ids that may carry labels: ordinary ids only, never ':' '/' or control characters. */
        val ID=Regex("[A-Za-z0-9._-]{1,100}")
        /** Plaintext bound on write; a stored blob above [MAX_BLOB] is ignored on read. */
        const val MAX_PAYLOAD=2048
        const val MAX_BLOB=4096
        fun hash(text:String)=MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") {"%02x".format(it)}
    }
}

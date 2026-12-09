package dev.sudharsana.babbleflow

import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.io.InputStream
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

object BackupRecoveryKey {
    fun generate():String = encode(ByteArray(32).also {SecureRandom().nextBytes(it)})
    private fun hex(bytes:ByteArray)=bytes.joinToString("") {"%02X".format(it)}
    private fun encode(bytes:ByteArray):String="${BackupNames.RECOVERY_KEY_PREFIX}-"+hex(bytes).chunked(8).joinToString("-")+"-"+hex(MessageDigest.getInstance("SHA-256").digest(bytes)).take(8)
    fun decode(value:String):ByteArray {
        val normalized=value.trim().uppercase(java.util.Locale.ROOT).replace(Regex("\\s+"),"")
        // Both prefixes carry identical key bytes; only the label differs.
        val match=KEY_FORMAT.matchEntire(normalized) ?: throw IllegalArgumentException("Paste the complete recovery key")
        val parts=match.groupValues[1].split('-')
        val bytes=parts.take(8).joinToString("").chunked(2).map {it.toInt(16).toByte()}.toByteArray()
        require(encode(bytes).substringAfter('-')==match.groupValues[1]) {"Recovery key has a typing error"}
        return bytes
    }
    fun normalize(value:String):String=encode(decode(value))
    private val KEY_FORMAT=Regex("(?:${BackupNames.RECOVERY_KEY_PREFIX}|${LegacyFormat.LEGACY_RECOVERY_KEY_PREFIX})-((?:[0-9A-F]{8}-){8}[0-9A-F]{8})")
}

/** The language pair as a backup carries it: whether the toggle is on and which language is Language 1. The two languages travel in the `transcription_languages` setting. */
data class LanguagePairBackup(val on:Boolean,val first:String)

/** [versions] holds each note's earlier versions by note id; it is empty for a backup made without them. */
data class BackupSnapshot(val createdAt:Long,val entries:List<TranscriptEntry>,val preferences:JSONObject=JSONObject(),
                          val versions:Map<String,List<NoteVersion>> = emptyMap(),
                          /** The polishing style the backup carries, or null. [PolishStyle] prints its id only, so a snapshot never logs the prompt. */
                          val polishing:PolishStyle?=null,
                          /** The file had a `polishing` object that failed validation and was dropped. The notes are unaffected. */
                          val polishingDropped:Boolean=false,
                          /** The snippets and cue the backup carries, or null. Validated like a save. [SnippetSet] and [Snippet] print no text. */
                          val snippets:SnippetSet?=null,
                          /** The file had a `snippets` object that failed validation and was dropped. The notes are unaffected. */
                          val snippetsDropped:Boolean=false,
                          /** The language pair the backup carries, or null. It is a root object of its own, never a key in `preferences`: apps 0.18 to 0.20 reject unknown keys there. */
                          val languagePair:LanguagePairBackup?=null,
                          /** The file had a `language_pair` object that failed validation and was dropped. The notes are unaffected. */
                          val languagePairDropped:Boolean=false)
/** The encoded backup passes the size limit. The message is safe to show. */
class BackupTooLarge(message:String):IllegalArgumentException(message)
/** [meetingTextsNotAdded]: meeting notes whose backup text could not be added as a version (no room, or the versions could not be read or written). */
data class BackupImportResult(val added:Int,val skipped:Int,val conflicts:Int,val meetingTextsNotAdded:Int=0)

/** Portable encrypted logical export. The device's local history key never leaves Keystore. */
object BackupArchive {
    const val MAX_BYTES=32*1024*1024
    const val MAX_ENTRIES=20_000
    /** The `polishing` root object may not pass this many bytes once encoded. */
    const val MAX_POLISHING_BYTES=20_000
    /** The `snippets` root object may not pass this many encoded bytes (the same as the snippets file). */
    const val MAX_SNIPPETS_BYTES=SnippetRules.FILE_MAX_BYTES
    /** `cue`, `items` and room for a later key. */
    private const val MAX_SNIPPETS_KEYS=4
    /** `style`, `custom_prompt` and room for a later key. */
    private const val MAX_POLISHING_KEYS=4
    private val magic=LegacyFormat.BACKUP_MAGIC.toByteArray(Charsets.US_ASCII)
    private val settingNames=setOf(Dictionary.PREF_KEY,"weekly_word_goal",TranscriptionLanguages.PREF_KEY,"appearance",PhoneOnly.KEY)
    fun settings(prefs:SharedPreferences)=JSONObject().apply {
        put(Dictionary.PREF_KEY,prefs.getString(Dictionary.PREF_KEY,"").orEmpty())
        // Each of these is written only when the person set it. A default put into the file would be applied on restore and
        // overwrite a choice already on the other phone (or make the app believe a goal was set).
        if(prefs.contains("weekly_word_goal"))put("weekly_word_goal",prefs.getInt("weekly_word_goal",1000))
        if(prefs.contains(TranscriptionLanguages.PREF_KEY))put(TranscriptionLanguages.PREF_KEY,JSONArray(TranscriptionLanguages.saved(prefs).sorted()))
        if(prefs.contains("appearance"))put("appearance",prefs.getString("appearance","System"))
        // Only when on, so the file of everyone else is unchanged. A restore can turn it on, never off.
        if(prefs.getBoolean(PhoneOnly.KEY,false))put(PhoneOnly.KEY,true)
    }
    /** The pair setting to back up, or null for a phone that never set one so its file stays as it was. Written when `language_pair_first` exists and is a known code. */
    fun languagePair(prefs:SharedPreferences):LanguagePairBackup? {
        val first=prefs.getString(LanguagePair.FIRST_KEY,null)?.takeIf {it in TranscriptionLanguages.CODES} ?: return null
        return LanguagePairBackup(prefs.getBoolean(LanguagePair.ON_KEY,false),first)
    }
    internal fun languagePairJson(pair:LanguagePairBackup)=JSONObject().put("on",pair.on).put("first",pair.first)
    /** Reads the untrusted `language_pair` value: exactly the keys `on` (a boolean) and `first` (a known code). Null means it failed a rule and only this object is dropped. */
    private fun readLanguagePair(value:Any):LanguagePairBackup? {
        val j=value as? JSONObject ?: return null
        if(j.length()!=2)return null
        val on=j.opt("on") as? Boolean ?: return null
        val first=j.opt("first") as? String ?: return null
        return if(first in TranscriptionLanguages.CODES)LanguagePairBackup(on,first) else null
    }
    /** The style to back up, or null for a default user (Light, no own prompt) so their file stays as it was. A stored Custom without a valid prompt reads as Light. */
    fun polishing(prefs:SharedPreferences):PolishStyle? {
        val prompt=prefs.getString(PolishStyles.PREF_CUSTOM_PROMPT,null)?.let(CustomPrompt::normalize)?.takeIf {CustomPrompt.problem(it)==null}
        val stored=prefs.getString(PolishStyles.PREF_STYLE,null)
        val id=if(PolishStyles.isKnown(stored) && (stored!=PolishStyles.CUSTOM || prompt!=null))stored!! else PolishStyles.LIGHT
        return if(id==PolishStyles.LIGHT && prompt==null)null else PolishStyle(id,prompt)
    }
    /** The snippets to back up, or null for a user with none and the default cue so their file stays as it was. */
    fun snippets(set:SnippetSet):SnippetSet?=set.takeUnless {it.items.isEmpty() && it.cue==SnippetPrefs.DEFAULT_CUE}
    /** The `snippets` root object: the cue and each trigger with its text. Ids and times are not kept; a restore makes new ones. */
    internal fun snippetsJson(set:SnippetSet)=JSONObject().put("cue",set.cue).put("items",JSONArray().apply {
        set.items.forEach {put(JSONObject().put("trigger",it.trigger).put("expansion",it.expansion))}
    })
    /** Whether [set] would pass the export check, so a caller can leave it out instead of failing the whole backup. */
    internal fun snippetsFit(set:SnippetSet)=snippetsProblem(set)==null
    /** Why a set cannot go into a backup or onto this phone, or null. The text never repeats a snippet. */
    private fun snippetsProblem(set:SnippetSet):String? {
        if(set.items.size>SnippetRules.MAX_SNIPPETS)return "too many snippets"
        if(SnippetRules.encodedSize(set)>MAX_SNIPPETS_BYTES)return "too large"
        if(!SnippetRules.checkCue(set.cue,set.items,null).ok)return "invalid cue"
        val (accepted,refused)=SnippetRules.revalidate(set.items,set.cue,null)
        if(refused.isNotEmpty() || accepted.size!=set.items.size)return "a snippet breaks a rule"
        return null
    }
    /** Reads the untrusted `snippets` value. Null means it failed a rule and only this object is dropped. Shape and size are checked before anything is built. */
    private fun readSnippets(value:Any):SnippetSet? {
        val j=value as? JSONObject ?: return null
        if(j.length()>MAX_SNIPPETS_KEYS)return null
        val cue=j.opt("cue") as? String ?: return null
        val array=j.opt("items") as? JSONArray ?: return null
        if(array.length()>SnippetRules.MAX_SNIPPETS || cue.length>SnippetRules.CUE_MAX*4)return null
        var bytes=cue.length.toLong()*3
        val items=ArrayList<Snippet>(array.length())
        for(i in 0 until array.length()) {
            val o=array.opt(i) as? JSONObject ?: return null
            val trigger=o.opt("trigger") as? String ?: return null
            val expansion=o.opt("expansion") as? String ?: return null
            // A string longer than the field allows can never fit, whatever its characters.
            if(trigger.length>SnippetRules.TRIGGER_MAX*4 || expansion.length>SnippetRules.EXPANSION_MAX*4)return null
            bytes+=(trigger.length+expansion.length).toLong()*3
            if(bytes>MAX_SNIPPETS_BYTES.toLong()*3)return null
            items+=Snippet("b$i",SnippetRules.stored(trigger),SnippetRules.stored(expansion),0,0)
        }
        val set=SnippetSet(SnippetRules.stored(cue),items)
        return set.takeIf {snippetsProblem(it)==null}
    }
    /** The `preferences` keys this version knows. A newer app may add others; they are ignored, never applied. */
    internal fun knownSettings(settings:JSONObject)=JSONObject().also {known->settings.keys().forEach {if(it in settingNames)known.put(it,settings.get(it))}}
    /** Writes the known settings and, when given, the polishing style in one commit. Everything is validated before the first write. */
    fun applySettings(prefs:SharedPreferences,all:JSONObject,polishing:PolishStyle?=null,languagePair:LanguagePairBackup?=null):Boolean {
        val settings=knownSettings(all)
        validateSettings(settings)
        polishing?.let {require(polishingProblem(it)==null) {"Invalid polishing style"}}
        languagePair?.let {require(it.first in TranscriptionLanguages.CODES) {"Invalid language pair"}}
        val edit=prefs.edit()
        languagePair?.let {edit.putBoolean(LanguagePair.ON_KEY,it.on).putString(LanguagePair.FIRST_KEY,it.first)}
        polishing?.let {
            edit.putString(PolishStyles.PREF_STYLE,it.id)
            it.customPrompt?.let {p->edit.putString(PolishStyles.PREF_CUSTOM_PROMPT,p)}
        }
        if(settings.has(Dictionary.PREF_KEY))edit.putString(Dictionary.PREF_KEY,Dictionary.parse(
            (Dictionary.load(prefs)+Dictionary.parse(settings.getString(Dictionary.PREF_KEY))).joinToString("\n")).joinToString("\n"))
        if(settings.has("weekly_word_goal"))edit.putInt("weekly_word_goal",settings.getInt("weekly_word_goal"))
        if(settings.has("appearance"))edit.putString("appearance",settings.getString("appearance"))
        if(settings.optBoolean(PhoneOnly.KEY,false))edit.putBoolean(PhoneOnly.KEY,true)
        if(settings.has(TranscriptionLanguages.PREF_KEY)) {
            val values=settings.getJSONArray(TranscriptionLanguages.PREF_KEY)
            edit.putStringSet(TranscriptionLanguages.PREF_KEY,(0 until values.length()).map {values.getString(it)}.toSet())
        }
        return edit.commit()
    }
    /**
     * The plaintext JSON document of a file backup, with no crypto. Shared by the file backup and the Google backup (ADR-008).
     * The caller owns the returned bytes and wipes them. Validates first and stops at the size limit as notes are encoded.
     */
    internal fun encodeDocument(snapshot:BackupSnapshot):ByteArray {
        validate(snapshot)
        // Count as each note is encoded and stop at the limit, so a huge export never builds the whole file first.
        var size=0L
        val transcripts=JSONArray()
        snapshot.entries.forEach {
            val json=noteJson(it,snapshot.versions[it.id].orEmpty())
            size+=json.toString().toByteArray(Charsets.UTF_8).size+1
            if(size>MAX_BYTES-64)throw BackupTooLarge(tooLargeMessage(snapshot.versions.isNotEmpty()))
            transcripts.put(json)
        }
        val plain=JSONObject().put("format",LegacyFormat.BACKUP_FORMAT).put("version",1).put("created_at",snapshot.createdAt)
            .put("transcripts",transcripts).put("preferences",snapshot.preferences)
            .apply {snapshot.polishing?.let {put("polishing",polishingJson(it))}}
            .apply {snapshot.snippets?.let {put("snippets",snippetsJson(it))}}
            .apply {snapshot.languagePair?.let {put("language_pair",languagePairJson(it))}}.toString().toByteArray(Charsets.UTF_8)
        if(plain.size>MAX_BYTES-64) {
            plain.fill(0)
            throw BackupTooLarge(tooLargeMessage(snapshot.versions.isNotEmpty()))
        }
        return plain
    }
    fun encrypt(snapshot:BackupSnapshot,recoveryKey:String):ByteArray {
        val plain=encodeDocument(snapshot)
        var key:ByteArray?=null
        try {
            key=BackupRecoveryKey.decode(recoveryKey)
            val cipher=Cipher.getInstance("AES/GCM/NoPadding")
            val nonce=ByteArray(12).also {SecureRandom().nextBytes(it)}
            cipher.init(Cipher.ENCRYPT_MODE,SecretKeySpec(key,"AES"),GCMParameterSpec(128,nonce));cipher.updateAAD(magic)
            return magic+nonce+cipher.doFinal(plain)
        } finally {key?.fill(0);plain.fill(0)}
    }
    internal fun polishingJson(style:PolishStyle)=JSONObject().put("style",style.id).apply {style.customPrompt?.let {put("custom_prompt",it)}}
    /** Why a style cannot go into a backup or onto this phone, or null. The text never repeats the prompt. */
    private fun polishingProblem(style:PolishStyle):String? {
        if(!PolishStyles.isKnown(style.id))return "unknown style"
        val prompt=style.customPrompt
        if(prompt!=null && (CustomPrompt.normalize(prompt)!=prompt || CustomPrompt.problem(prompt)!=null))return "invalid prompt"
        if(style.id==PolishStyles.CUSTOM && prompt==null)return "custom style without a prompt"
        // No size check here: 4,000 code points at 4 bytes each plus the keys stay under MAX_POLISHING_BYTES, so only a file can be too large (readPolishing).
        return null
    }
    /** Reads the untrusted `polishing` value. Null means it failed a rule and only this object is dropped. */
    private fun readPolishing(value:Any):PolishStyle? {
        val j=value as? JSONObject ?: return null
        // Bound the parsed object by shape first: serialising a huge one could exhaust memory. Characters are at most 3 bytes in UTF-16 terms, so
        // a string longer than the byte limit can never fit.
        if(j.length()>MAX_POLISHING_KEYS)return null
        val oversize=j.keys().asSequence().any {k->k.length>MAX_POLISHING_BYTES || (j.opt(k) as? String)?.let {it.length>MAX_POLISHING_BYTES}==true}
        if(oversize)return null
        // NaN and infinity make JSONObject.toString() return null on Android. That is an invalid object, not a failed restore.
        val encoded=try {j.toString()} catch(_:Exception) {null}
        if(encoded==null || encoded.toByteArray(Charsets.UTF_8).size>MAX_POLISHING_BYTES)return null
        val id=j.opt("style") as? String ?: return null
        val prompt=if(j.has("custom_prompt")){(j.get("custom_prompt") as? String ?: return null).let(CustomPrompt::normalize)} else null
        return PolishStyle(id,prompt).takeIf {polishingProblem(it)==null}
    }
    fun tooLargeMessage(withVersions:Boolean)="Backup is too large (over 32 MB)."+if(withVersions)" Turn off Include earlier versions and try again." else " Export fewer notes at a time."
    /** The note, with its versions in a `versions` array next to its own keys. A version's note id is the parent's, so it is not written. */
    internal fun noteJson(entry:TranscriptEntry,versions:List<NoteVersion>)=entry.json().apply {
        if(versions.isNotEmpty())put("versions",JSONArray().apply {versions.forEach {put(it.json().put("id",it.id))}})
    }
    /** Reads one transcript object and its versions. Anything outside the contract rejects the whole backup. */
    private fun readNote(j:JSONObject,versions:MutableMap<String,List<NoteVersion>>):TranscriptEntry {
        if(j.has("active_version_id") && !j.isNull("active_version_id"))
            require(j.get("active_version_id").let {it is String && NoteVersions.VERSION_ID.matches(it)}) {"Invalid active version"}
        if(j.has("title_source") && !j.isNull("title_source"))
            require(j.get("title_source")==TranscriptEntry.TITLE_SUGGESTED) {"Invalid title source"}
        // A note's own step rows are cut to the contract on read, as export does, so an old backup with one long row still restores.
        val entry=TranscriptEntry.fromJson(j).let {it.copy(speechSteps=it.speechSteps.take(SpeechStepRow.MAX_ROWS).map {r->r.clamped()},polishSteps=it.polishSteps.take(PolishStepRow.MAX_ROWS).map {r->r.clamped()})}
            // The two Stop times are never part of a backup. A document that carries them anyway is not trusted for them.
            .copy(stopToSpeechMs=null,stopToPolishedMs=null)
        if(!j.has("versions") || j.isNull("versions"))return entry
        val array=j.get("versions") as? JSONArray ?: throw IllegalArgumentException("Invalid versions")
        require(array.length()<=NoteVersions.MAX_PER_NOTE) {"Too many versions on a note"}
        val list=(0 until array.length()).map {i->
            val v=array.getJSONObject(i)
            VersionValidator.payload(entry.id,v.getString("id"),v)?.let {p->p.copy(speech=p.speech?.copy(stopToSpeechMs=null),polish=p.polish?.copy(stopToPolishedMs=null))}
                ?: throw IllegalArgumentException("Invalid version in backup")
        }
        if(list.isNotEmpty())versions[entry.id]=list
        return entry
    }
    fun decrypt(bytes:ByteArray,recoveryKey:String):BackupSnapshot {
        require(bytes.size in 36..MAX_BYTES && bytes.copyOfRange(0,8).contentEquals(magic)) {"Choose an encrypted ${BackupNames.BACKUP_EXTENSION} file"}
        val key=BackupRecoveryKey.decode(recoveryKey)
        val plain=try {
            val cipher=Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE,SecretKeySpec(key,"AES"),GCMParameterSpec(128,bytes.copyOfRange(8,20)));cipher.updateAAD(magic)
            try {cipher.doFinal(bytes.copyOfRange(20,bytes.size))}
            catch(_:javax.crypto.AEADBadTagException) {throw IllegalArgumentException("Wrong recovery key or damaged backup")}
        } finally {key.fill(0)}
        try {return parseDocument(plain)} finally {plain.fill(0)}
    }
    /**
     * Reads a plaintext backup document and validates the whole snapshot. No crypto and no writes: the caller applies the
     * snapshot only after this returns. Anything outside the contract rejects the document; only an invalid `polishing`
     * object is dropped. The caller owns [plain] and wipes it.
     */
    internal fun parseDocument(plain:ByteArray):BackupSnapshot {
        require(plain.size<=MAX_BYTES) {"Backup exceeds 32 MB"}
        val text=String(plain,Charsets.UTF_8)
        // Reject excessively nested or lenient JSON before the recursive parser sees it.
        when(JsonGuard.problem(text,16)) {
            JsonGuard.Problem.TOO_DEEP->throw IllegalArgumentException("Backup JSON is too deeply nested")
            JsonGuard.Problem.UNBALANCED->throw IllegalArgumentException("Incomplete backup JSON")
            JsonGuard.Problem.UNSUPPORTED->throw IllegalArgumentException("Unsupported backup JSON")
            null->Unit
        }
        val root=try {JsonGuard.objectValue(text)} catch(_:StackOverflowError) {throw IllegalArgumentException("Backup JSON is too deeply nested")}
        require(root.getString("format")==LegacyFormat.BACKUP_FORMAT && root.getInt("version")==1) {"Unsupported backup version"}
        val notes=root.getJSONArray("transcripts")
        require(notes.length()<=MAX_ENTRIES) {"Too many transcripts in backup"}
        val versions=mutableMapOf<String,List<NoteVersion>>()
        val entries=(0 until notes.length()).map {readNote(notes.getJSONObject(it),versions)}
        // A missing key and an explicit null both mean no style. Anything else that fails a rule drops this object only.
        val raw=if(root.has("polishing") && !root.isNull("polishing"))root.get("polishing") else null
        val polishing=raw?.let(::readPolishing)
        val rawSnippets=if(root.has("snippets") && !root.isNull("snippets"))root.get("snippets") else null
        val snippets=rawSnippets?.let(::readSnippets)
        val rawPair=if(root.has("language_pair") && !root.isNull("language_pair"))root.get("language_pair") else null
        val pair=rawPair?.let(::readLanguagePair)
        return BackupSnapshot(root.getLong("created_at"),entries,knownSettings(root.getJSONObject("preferences")),versions,polishing,raw!=null && polishing==null,
            snippets,rawSnippets!=null && snippets==null,pair,rawPair!=null && pair==null).also(::validate)
    }
    fun readBounded(input:InputStream):ByteArray {
        val out=java.io.ByteArrayOutputStream();val buffer=ByteArray(8192)
        while(true) {val n=input.read(buffer);if(n<0)break;require(out.size()+n<=MAX_BYTES) {"Backup exceeds 32 MB"};out.write(buffer,0,n)}
        return out.toByteArray()
    }
    fun validate(snapshot:BackupSnapshot) {
        require(snapshot.createdAt in 0..4_102_444_800_000L && snapshot.entries.size<=MAX_ENTRIES) {"Invalid backup manifest"}
        require(snapshot.entries.map {it.id}.toSet().size==snapshot.entries.size) {"Duplicate transcript IDs in backup"}
        snapshot.entries.forEach {e->
            require(e.id.matches(Regex("[A-Za-z0-9._:-]{1,128}")) && e.createdAt in 0..4_102_444_800_000L) {"Invalid transcript identity"}
            require(e.text.isNotBlank() && e.text.length<=100_000 && e.original.length<=100_000 && e.title.length<=200) {"Invalid transcript text"}
            require(e.recordingId==null || e.recordingId.matches(Regex("[A-Za-z0-9._:-]{1,128}"))) {"Invalid recording id"}
            require(e.durationMs in 0..86_400_000 && e.model.length<=1000 && e.provider.length<=1000 && e.source.length<=80) {"Invalid transcript metadata"}
            require(e.languages.size<=TranscriptionLanguages.CODES.size && e.languages.all {it in TranscriptionLanguages.CODES || it in setOf("latin","und")}) {"Invalid transcript languages"}
            require(listOfNotNull(e.recognitionMs,e.textProcessingMs).all {it in 0..3_600_000}) {"Invalid processing duration"}
            require(e.speechMode==null || e.speechMode in setOf("phone","remote","meeting_speakers")) {"Invalid speech mode"}
            require(e.requestedLanguage==null || e.requestedLanguage.matches(Regex("[A-Za-z-]{2,16}"))) {"Invalid requested language"}
            require(e.reportedLanguage==null || e.reportedLanguage in TranscriptionLanguages.CODES) {"Invalid reported language"}
            require(e.speechSteps.size<=SpeechStepRow.MAX_ROWS && e.speechSteps.all(VersionValidator::step)) {"Invalid speech steps"}
            require(e.polishSteps.size<=PolishStepRow.MAX_ROWS && e.polishSteps.all {it.valid()} && (e.cleanupProvider==null || e.cleanupProvider==PolishStepRow.clean(e.cleanupProvider))) {"Invalid polishing steps"}
        }
        val ids=snapshot.entries.map {it.id}.toSet()
        require(ids.containsAll(snapshot.versions.keys)) {"Versions for a note that is not in the backup"}
        val byId=snapshot.entries.associateBy {it.id}
        snapshot.versions.forEach {(noteId,list)->
            require(list.size<=NoteVersions.MAX_PER_NOTE && list.map {it.id}.toSet().size==list.size) {"Invalid versions"}
            require(list.all {it.noteId==noteId && VersionValidator.payload(noteId,it.id,it.json())!=null}) {"Invalid version"}
            require(list.all {NoteVersions.encodedSize(it)<=NoteVersions.MAX_PAYLOAD}) {"Version too large"}
            val active=byId.getValue(noteId).activeVersionId
            require(active==null || list.any {it.id==active}) {"Backup names a version it does not hold"}
        }
        validateSettings(snapshot.preferences)
        snapshot.polishing?.let {require(polishingProblem(it)==null) {"Invalid polishing style"}}
        snapshot.snippets?.let {require(snippetsProblem(it)==null) {"Invalid snippets"}}
        snapshot.languagePair?.let {require(it.first in TranscriptionLanguages.CODES) {"Invalid language pair"}}
    }
    private fun validateSettings(settings:JSONObject) {
        require(settings.keys().asSequence().all {it in settingNames}) {"Backup contains unsupported settings"}
        if(settings.has(Dictionary.PREF_KEY))require(settings.get(Dictionary.PREF_KEY) is String && settings.getString(Dictionary.PREF_KEY).length<=100_000)
        if(settings.has("weekly_word_goal"))require(settings.get("weekly_word_goal") is Number && settings.getInt("weekly_word_goal") in 1..100_000)
        if(settings.has("appearance"))require(settings.getString("appearance") in setOf("System","Light","Dark"))
        if(settings.has(PhoneOnly.KEY))require(settings.get(PhoneOnly.KEY) is Boolean)
        if(settings.has(TranscriptionLanguages.PREF_KEY)) {
            val values=settings.getJSONArray(TranscriptionLanguages.PREF_KEY)
            require(values.length()<=TranscriptionLanguages.CODES.size)
            require((0 until values.length()).all {values.getString(it) in TranscriptionLanguages.CODES})
        }
    }
}

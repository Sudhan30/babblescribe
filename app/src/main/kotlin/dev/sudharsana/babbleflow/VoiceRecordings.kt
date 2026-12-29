package dev.sudharsana.babbleflow

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject
import java.io.File
import java.io.OutputStream
import java.security.MessageDigest

data class VoiceRecording(val id:String,val createdAt:Long,val sampleRate:Int,val chunks:Int=0,
    val frames:Long=0,val peak:Int=0,val status:String="recording",val syncedChunks:Int=0,
    val transcriptChunks:Int=0,val originalWords:Int=0,val serverUrl:String="",val message:String="",
    val cleanupRevision:String="",val cleanupParts:Int=0,val cleanupOutcome:String="none",val cleanupModel:String="",
    /** The language the recording was made in, when the language toggle chose one (language-toggle D1). Blank for every other recording, and then the manifest has no such key. */
    val language:String="") {
    val durationMs get()=frames*1000/sampleRate
    fun json()=JSONObject().put("id",id).put("created_at",createdAt).put("sample_rate",sampleRate)
        .put("chunks",chunks).put("frames",frames).put("peak",peak).put("status",status)
        .put("synced_chunks",syncedChunks).put("transcript_chunks",transcriptChunks).put("original_words",originalWords)
        .put("server_url",serverUrl).put("message",message)
        .put("cleanup_revision",cleanupRevision).put("cleanup_parts",cleanupParts).put("cleanup_outcome",cleanupOutcome).put("cleanup_model",cleanupModel)
        .apply {if(language.isNotBlank())put("language",language)}
    /** The manifest as the paired server gets it: the language stays on the phone in this version. */
    fun syncJson()=json().apply {remove("language")}
    companion object {
        /** A take that history no longer allows and that is about to be deleted, or could not be. Sync skips it and nothing repairs it. */
        const val DISCARDED="discarded"
        fun parse(j:JSONObject)=VoiceRecording(j.getString("id"),j.getLong("created_at"),j.getInt("sample_rate"),
            j.getInt("chunks"),j.getLong("frames"),j.getInt("peak"),j.getString("status"),j.optInt("synced_chunks"),
            j.optInt("transcript_chunks"),j.optInt("original_words"),j.optString("server_url"),j.optString("message"),j.optString("cleanup_revision"),j.optInt("cleanup_parts"),j.optString("cleanup_outcome","none"),j.optString("cleanup_model"),j.optString("language"))
    }
}

/** Bounded independently authenticated segments. Neither audio nor transcripts are stored in plaintext. */
class VoiceRecordingStore(val root:File,private val cipher:HistoryCipher,private val requireManifest:Boolean=true) {
    val changes=MutableStateFlow(0L)
    private fun dir(id:String):File {require(ID_SHAPE.matches(id));return File(root,id)}
    private fun aad(id:String,name:String)="${LegacyFormat.VOICE_RECORDING_AAD_PREFIX}:$id:$name".toByteArray()
    @Synchronized private fun write(id:String,name:String,plain:ByteArray) {
        // A folder that was deleted stays deleted: only the manifest may create one, so a late writer cannot bring back an orphan.
        check(name=="manifest" || !requireManifest || File(dir(id),"manifest").isFile) {"Recording does not exist"}
        val directory=dir(id).apply {mkdirs()};val file=File(directory,name);val tmp=File(directory,"$name.tmp")
        val encrypted=cipher.encrypt(plain,aad(id,name))
        tmp.outputStream().use {it.write(encrypted);it.fd.sync()}
        check(tmp.renameTo(file)) {"Could not commit recording segment"}
    }
    @Synchronized fun read(id:String,name:String):ByteArray {
        require(name.matches(Regex("(?:manifest|audio-[0-9]+|text-[0-9]+|clean-[a-f0-9]{64}-[0-9]+|rewrite-[0-9]+)")))
        return cipher.decrypt(File(dir(id),name).readBytes(),aad(id,name))
    }
    /** How many takes are starting and waiting for, or holding, the lock. */
    private val starting=java.util.concurrent.atomic.AtomicInteger()
    /**
     * Runs a new take's first writes in one lock hold, ahead of the audio that a finished take still has queued. A start runs on the main thread,
     * so it waits for one write in progress at most. The lock is not fair: without this an [append] loop could take it again and again.
     */
    fun <T> ahead(block:()->T):T {
        starting.incrementAndGet()
        try {return synchronized(this) {block()}} finally {starting.decrementAndGet()}
    }
    /** Holds an audio write back while a take is starting. Bounded, so audio is stored even if a start never ends; skipped under the lock. */
    private fun letStartsGoFirst() {
        if(Thread.holdsLock(this))return
        val until=System.nanoTime()+START_WAIT_NANOS
        while(starting.get()>0 && System.nanoTime()<until)Thread.sleep(1)
    }
    @Synchronized fun create(id:String,rate:Int):VoiceRecording {
        require(rate in setOf(16000,24000,32000,44100,48000))
        check(!dir(id).exists()) {"Recording already exists"}
        return VoiceRecording(id,System.currentTimeMillis(),rate).also(::update)
    }
    /**
     * Continues an interrupted recording: it must exist, be `interrupted` and have exactly [rate] as its sample rate, so new audio lines up
     * with the old. Returns it marked `recording` again, or null for anything else (a finished or running recording, another rate).
     */
    @Synchronized fun reopen(id:String,rate:Int):VoiceRecording? {
        val old=runCatching {get(id)}.getOrNull() ?: return null
        if(old.status!="interrupted" || old.sampleRate!=rate)return null
        return old.copy(status="recording",message=NO_MESSAGE).also(::update)
    }
    /** When the newest audio part was written (milliseconds since 1970), or 0 when there is none. Reads no audio. */
    fun lastAudioWriteAt(id:String):Long=runCatching {dir(id).listFiles().orEmpty().filter {it.name.startsWith("audio-") && !it.name.endsWith(".tmp")}.maxOfOrNull {it.lastModified()}}.getOrNull() ?: 0L
    /** Whether a recording is on disk. Reads no bytes and decrypts nothing, so it is cheap on the main thread. */
    fun exists(id:String):Boolean=runCatching {File(dir(id),"manifest").isFile}.getOrDefault(false)
    /** Whether Notes lists the recording: it can be read and is not marked for deletion. Ask this, not [exists], before saying the audio is kept there. */
    fun listed(id:String):Boolean=runCatching {get(id).status!=VoiceRecording.DISCARDED}.getOrDefault(false)
    @Synchronized fun get(id:String):VoiceRecording=VoiceRecording.parse(JsonGuard.objectValue(String(read(id,"manifest"),Charsets.UTF_8)))
    @Synchronized fun update(record:VoiceRecording) {
        write(record.id,"manifest",record.json().toString().toByteArray());changes.value++
    }
    /** Reads, changes and writes one manifest under one lock hold, so a concurrent writer of another field (the language, the audio count) is never overwritten by a stale copy. */
    @Synchronized fun modify(id:String,change:(VoiceRecording)->VoiceRecording):VoiceRecording {
        val old=get(id);return marked(old,change(old)).also(::update)
    }
    /** Like [modify], but [change] may return null to leave the recording alone: nothing is written (no fsync, no change signal) and null is returned. */
    @Synchronized fun modifyIf(id:String,change:(VoiceRecording)->VoiceRecording?):VoiceRecording? {
        val old=get(id);return change(old)?.let {marked(old,it)}?.also(::update)
    }
    /** A marked take whose note was then saved, so history is on again: it is kept after all. The one way the mark comes off. */
    @Synchronized fun keepAfterAll(id:String) {val old=get(id);if(old.status==VoiceRecording.DISCARDED)update(old.copy(status="complete"))}
    /** [VoiceRecording.DISCARDED] stays once stored: no later change of status takes it off. */
    private fun marked(old:VoiceRecording,new:VoiceRecording)=if(old.status==VoiceRecording.DISCARDED)new.copy(status=VoiceRecording.DISCARDED) else new
    /** Sets the recording's language. Reads, changes and writes under the lock the capture thread's audio writes use, so neither overwrites the other. */
    @Synchronized fun setLanguage(id:String,code:String) {
        val old=get(id)
        if(old.language!=code)update(old.copy(language=code))
    }
    fun append(id:String,pcm:ByteArray):VoiceRecording {
        letStartsGoFirst()
        return synchronized(this) {
            val old=get(id);require(pcm.isNotEmpty() && pcm.size%2==0 && pcm.size<=old.sampleRate*2*30)
            write(id,"audio-${old.chunks}",pcm)
            old.copy(chunks=old.chunks+1,frames=old.frames+pcm.size/2,peak=maxOf(old.peak,StudioPcm.peak(pcm))).also(::update)
        }
    }
    @Synchronized fun text(id:String,index:Int,text:StudioText) {
        val old=get(id)
        require(index in 0..old.transcriptChunks) {"Transcript parts must be saved in order"}
        val prior=if(index<old.transcriptChunks)TranscriptWords.count(text(id,index).original) else 0
        val part=JSONObject().put("original",text.original).put("text",text.text).put("language",text.language)
        // Says recognition itself made `text` differ from `original`, so it is not mistaken for a page the person edited. Absent otherwise.
        if(text.heard!=null && text.heard==text.text)part.put("corrected",true)
        PartTimes.put(part,text.words,text.segments)   // only when the part has times: a part without them is the file it always was
        write(id,"text-$index",part.toString().toByteArray())
        update(old.copy(cleanupOutcome="none",transcriptChunks=maxOf(old.transcriptChunks,index+1),originalWords=old.originalWords-prior+TranscriptWords.count(text.original)))
    }
    fun text(id:String,index:Int):StudioText {
        val j=JsonGuard.objectValue(String(read(id,"text-$index"),Charsets.UTF_8))
        return StudioText(j.getString("original"),j.getString("text"),j.optString("language").takeIf {it.isNotEmpty() && it!="null"},
            words=PartTimes.readWords(j),segments=PartTimes.readSegments(j),heard=if(j.optBoolean("corrected"))j.getString("text") else null)
    }
    /**
     * Starts a new transcription pass (Transcribe again): the count goes back to 0, so every reader, which is bounded by
     * [VoiceRecording.transcriptChunks], sees only this pass's parts. Older parts stay on disk until they are overwritten in order.
     * Call it only after the note's current text has been kept.
     */
    @Synchronized fun restartPass(id:String):VoiceRecording =
        modify(id) {it.copy(transcriptChunks=0,originalWords=0,status="transcribing",cleanupOutcome="none")}
    /** The parts joined the way the note text is: first every part's `original`, then every part's `text` (page edits included; a dictionary replacement is not an edit). */
    fun joinedPages(id:String,lines:Boolean=false):Pair<String,String> {
        val count=get(id).transcriptChunks
        val parts=(0 until count).map {text(id,it)}
        fun join(texts:List<String>)=if(lines)texts.joinToString("\n").take(100_000) else joinSpoken(texts)
        return join(parts.map {it.original}) to join(parts.map {if(it.heard!=null)it.original else it.text})
    }
    fun clean(id:String,revision:String,index:Int):String {
        require(revision.matches(Regex("[a-f0-9]{64}")) && index>=0)
        return String(read(id,"clean-$revision-$index"),Charsets.UTF_8)
    }
    /** Parts 0 until [parts] of [revision], or null when any is missing. A partial note filed in large parts has them all, kept words included. */
    fun allClean(id:String,revision:String,parts:Int):List<String>? = if(parts<=0)null else runCatching {(0 until parts).map {clean(id,revision,it)}}.getOrNull()
    @Synchronized fun clean(id:String,revision:String,index:Int,text:String) {
        require(revision.matches(Regex("[a-f0-9]{64}")) && index>=0 && text.length<=10_000)
        write(id,"clean-$revision-$index",text.toByteArray())
    }
    /** Private-session audio is discarded once ASR finishes; text survives only until this take closes. */
    @Synchronized fun discardAudio(id:String) {dir(id).listFiles().orEmpty().filter {it.name.startsWith("audio-")}.forEach {check(it.delete())}}
    /**
     * Every recording, newest first (by `createdAt`; recordings with the same time keep the order the folders were listed in). Throws when a manifest
     * cannot be read. The scan does not hold the store lock: it lists the folders, then takes the lock only to read each manifest's bytes and
     * decrypts them outside it, so the capture thread's [append] never waits behind the whole library. Each recording is one consistent
     * manifest, but the list is not one snapshot: a take created or committed after the folders were listed is not in it, and a folder deleted
     * since is left out. A caller that needs the list and what it does with it to be one step takes `synchronized(store)` around both.
     */
    fun entries():List<VoiceRecording> = scanFolders().mapNotNull {scanOne(it)}.sortedByDescending {it.createdAt}
    /** Like [entries], but a folder whose manifest cannot be read is left out instead of failing the whole list. */
    fun readableEntries():List<VoiceRecording> = scanFolders().mapNotNull {runCatching {scanOne(it)}.getOrNull()}.sortedByDescending {it.createdAt}
    /** Folder names with a manifest, in listing order. Reads no file and takes no lock. */
    private fun scanFolders():List<String> = root.listFiles().orEmpty().filter {it.isDirectory && File(it,"manifest").exists()}.map {it.name}
    /** One manifest of a scan: its bytes are read under the lock (a writer commits by rename under the same lock) and decrypted outside it. Null when the folder is gone by now. */
    private fun scanOne(id:String):VoiceRecording? {
        val sealed=synchronized(this) {
            val file=File(dir(id),"manifest")
            if(!file.exists())return null
            file.readBytes()
        }
        return VoiceRecording.parse(JsonGuard.objectValue(String(cipher.decrypt(sealed,aad(id,"manifest")),Charsets.UTF_8)))
    }
    @Synchronized fun delete(id:String) {check(dir(id).deleteRecursively());noteDeleted(id);changes.value++}
    private var deletions=0L
    private val deletedAt=HashMap<String,Long>()
    /** The person deleted what [id] names, whether or not its audio is on this phone. Kept in memory only. */
    @Synchronized fun noteDeleted(id:String) {deletedAt[id]=++deletions}
    /** To read when a restore begins, for [deletedSince]. */
    @Synchronized fun deletionMark():Long=deletions
    @Synchronized fun deletedSince(id:String,mark:Long):Boolean=(deletedAt[id] ?: 0L)>mark
    /**
     * Recording ids from the folder names. Decrypts nothing and takes no lock, so it never waits on a capture write. Folders without a manifest
     * and names that are not a valid id are left out.
     */
    fun ids():List<String> = root.listFiles().orEmpty().filter {it.isDirectory && ID_SHAPE.matches(it.name) && File(it,"manifest").isFile}.map {it.name}
    /** Changes whenever the recording's manifest is rewritten. Reads the file's size and time only: no decrypt and no lock. 0 when there is no manifest. */
    fun manifestStamp(id:String):Long {
        val file=File(dir(id),"manifest")
        return if(file.isFile)file.lastModified()*31+file.length() else 0L
    }
    /** How many times [clearAll] has run. A restore that began before one stops, so deleted recordings do not come back. */
    @Volatile var wipes=0
        private set
    /** Deletes every recording folder under [root] and nothing outside it. Bumps [changes] once. */
    @Synchronized fun clearAll() {
        wipes++
        root.listFiles().orEmpty().forEach {check(it.deleteRecursively())}
        changes.value++
    }
    internal fun staging(directory:File)=VoiceRecordingStore(directory,cipher,requireManifest=false)
    fun pcm(record:VoiceRecording):Sequence<ByteArray> = sequence {
        for(index in 0 until record.chunks)yield(read(record.id,"audio-$index"))
    }
    /** ASR gets 16 kHz derivatives, the original reference remains untouched. */
    fun speechChunks(record:VoiceRecording):Sequence<ByteArray> = sequence {
        var previous=ByteArray(0);val group=java.io.ByteArrayOutputStream(record.sampleRate*2*30)
        val partBytes=record.sampleRate*2*30
        for(original in pcm(record)) {
            // A part is exactly 30 seconds, so a shorter segment in the middle (a take that was continued) never moves a later part.
            var offset=0
            while(offset<original.size) {
                val take=minOf(partBytes-group.size(),original.size-offset)
                group.write(original,offset,take);offset+=take
                if(group.size()==partBytes) {
                    val current=resamplePcm(group.toByteArray(),record.sampleRate,16000);group.reset()
                    yield(previous+current);previous=current.takeLast(minOf(32000,current.size)).toByteArray();current.fill(0)
                }
            }
            original.fill(0)
        }
        if(group.size()>0)yield(previous+resamplePcm(group.toByteArray(),record.sampleRate,16000))
    }
    /** [lines] keeps one line for each part, as a meeting's transcript reads. */
    fun exportText(id:String,out:OutputStream,original:Boolean=false,lines:Boolean=false) {
        val entry=get(id)
        if(!original && entry.cleanupOutcome in setOf("cleaned","empty")) {
            for(i in 0 until entry.cleanupParts) {if(i>0)out.write('\n'.code);out.write(clean(id,entry.cleanupRevision,i).toByteArray())}
            return
        }
        if(!original && entry.cleanupOutcome=="partial") {
            val filed=allClean(id,entry.cleanupRevision,entry.cleanupParts)
            if(filed!=null) {filed.forEachIndexed {i,part->if(i>0)out.write('\n'.code);out.write(part.toByteArray())};return}
            // Cleaned sections where they succeeded, the spoken words for the rest.
            val raw=(0 until entry.transcriptChunks).asSequence().map {text(id,it).text}
            for((i,section) in FaithfulCleanup.sections(raw).withIndex()) {if(i>0)out.write('\n'.code);out.write(runCatching {clean(id,entry.cleanupRevision,i)}.getOrDefault(section.target).toByteArray())}
            return
        }
        var before=""
        for(i in 0 until entry.transcriptChunks) {
            val text=text(id,i);val part=if(original)text.original else text.text
            if(lines) {if(i>0)out.write('\n'.code);out.write(part.toByteArray());continue}
            if(!hasWords(part))continue
            out.write((partSeparator(before,part)+part).toByteArray());before=part
        }
    }
    fun exportWav(id:String,out:OutputStream,startMs:Long=0,endMs:Long?=null) {
        val record=get(id)
        val start=(startMs*record.sampleRate/1000).coerceIn(0,record.frames)
        val end=if(endMs==null)record.frames else (endMs*record.sampleRate/1000).coerceIn(start,record.frames)
        val size=(end-start)*2
        val synthetic=record.status=="synthetic"
        val header=wavHeader(size,record.sampleRate,synthetic=synthetic)
        // The RIFF size covers everything after its first 8 bytes, including the INFO chunk.
        require(size+header.size-8<=0xffff_ffffL) {"Export recordings longer than 4 GB as an encrypted voice archive"}
        out.write(header)
        var offset=0L
        for(chunk in pcm(record)) {
            val chunkEnd=offset+chunk.size/2
            if(chunkEnd>start && offset<end) {
                val from=((start-offset).coerceAtLeast(0)*2).toInt()
                val until=((end-offset).coerceAtMost(chunk.size/2L)*2).toInt()
                out.write(chunk,from,until-from)
            }
            offset=chunkEnd
            if(offset>=end)break
        }
    }
    /** Used by portable archives; each member is bounded, never an entire recording in RAM. */
    fun members(record:VoiceRecording):Sequence<Pair<String,ByteArray>> = sequence {
        // The manifest and the member counts come from this one snapshot: a part filed meanwhile must not be named by the manifest and left out.
        yield("manifest" to record.json().toString().toByteArray())
        for(i in 0 until record.chunks)yield("audio-$i" to read(record.id,"audio-$i"))
        for(i in 0 until record.transcriptChunks)yield("text-$i" to read(record.id,"text-$i"))
        if(record.cleanupOutcome in setOf("cleaned","empty"))for(i in 0 until record.cleanupParts) {
            val member="clean-${record.cleanupRevision}-$i";yield(member to read(record.id,member))
        }
        // A partly polished recording carries the parts it has. The revision is checked because no rule checks it for this outcome.
        if(record.cleanupOutcome=="partial" && record.cleanupRevision.matches(Regex("[a-f0-9]{64}")))for(i in 0 until record.cleanupParts) {
            val member="clean-${record.cleanupRevision}-$i"
            if(File(dir(record.id),member).isFile)yield(member to read(record.id,member))
        }
    }
    @Synchronized fun importMember(id:String,name:String,bytes:ByteArray) {
        require(name.matches(Regex("(?:manifest|audio-[0-9]+|text-[0-9]+|clean-[a-f0-9]{64}-[0-9]+)")))
        require(bytes.size<=VoiceManifest.memberLimit(name))
        write(id,name,bytes)
    }
    companion object {
        private val ID_SHAPE=Regex("[A-Za-z0-9_-]{1,128}")
        @Volatile private var instance:VoiceRecordingStore?=null
        private const val START_WAIT_NANOS=2_000_000_000L
        fun get(c:Context):VoiceRecordingStore=instance ?: synchronized(this) {
            instance ?: VoiceRecordingStore(File(c.noBackupFilesDir,"voice-library"),AesHistoryCipher.android()).also {
                deleteLeftoverStaging(c.noBackupFilesDir);instance=it
            }
        }
        @androidx.annotation.VisibleForTesting internal fun createForTest(root:File,cipher:HistoryCipher):VoiceRecordingStore=synchronized(this) {VoiceRecordingStore(root,cipher).also {instance=it}}
        @androidx.annotation.VisibleForTesting internal fun resetForTest() {synchronized(this) {instance=null}}
        /** A restore interrupted by a crash or a kill leaves encrypted staging data behind; nothing else uses these directories. */
        internal fun deleteLeftoverStaging(directory:File) {
            directory.listFiles().orEmpty().filter {it.isDirectory && (it.name.startsWith("voice-restore-") || it.name.startsWith(ImportRecordingStaging.PREFIX))}.forEach {it.deleteRecursively()}
        }
        fun sha(bytes:ByteArray)=MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") {"%02x".format(it)}
    }
}

/**
 * A shared file being decoded (share audio in). The decoded 16 kHz audio is written here, into a `voice-import-*` folder beside the library and
 * never into it, as sealed segments exactly like a recording. [commit] checks the whole recording and then moves the folder into the library in one
 * rename, so sync, archives, playback and the Library list never see half a file. The status is set before the move, so a recording that appears
 * is never one that looks as if a take is still running. Closing deletes the folder, whatever happened, so a failed or cancelled decode leaves nothing.
 */
internal class ImportRecordingStaging(private val store:VoiceRecordingStore,private val id:String):AutoCloseable {
    private val directory=File(store.root.parentFile,"$PREFIX${java.util.UUID.randomUUID()}")
    private val staging=store.staging(directory)
    private var committed=false
    init {staging.create(id,RATE)}
    /** Frames written so far. */
    val frames:Long get()=staging.get(id).frames
    /** Adds the next piece of 16 kHz mono 16 bit audio, at most 30 seconds. */
    fun append(pcm:ByteArray) {
        check(!committed) {"Staging was already committed"}
        staging.append(id,pcm)
    }
    /** Moves the finished recording into the library as [status]. Single use. Throws, and leaves the library alone, when there is no audio or the recording already exists. */
    fun commit(status:String="saved",message:String=""):VoiceRecording {
        check(!committed) {"Staging was already committed"}
        committed=true
        val record=staging.get(id)
        require(record.frames>0) {"Nothing was decoded"}
        VoiceManifest.validate(record,VoiceManifest.MAX_ARCHIVE_CLEANUP_PARTS)
        VoiceManifest.verifyStaged(staging,record)
        staging.update(record.copy(status=status,message=message))
        check(!store.exists(id)) {"Recording already exists"}
        store.root.mkdirs()
        check(File(directory,id).renameTo(File(store.root,id))) {"Could not commit the imported recording"}
        return store.modify(id) {it}
    }
    override fun close() {directory.deleteRecursively()}
    companion object {
        const val PREFIX="voice-import-"
        const val RATE=16000
    }
}

internal fun wavHeader(size:Long,rate:Int,synthetic:Boolean=false,created:java.time.LocalDate=java.time.LocalDate.now(java.time.ZoneOffset.UTC)):ByteArray {
    val info=if(synthetic)syntheticInfoChunk(created) else ByteArray(0)
    val b=java.nio.ByteBuffer.allocate(44+info.size).order(java.nio.ByteOrder.LITTLE_ENDIAN)
    b.put("RIFF".toByteArray()).putInt((size+36+info.size).toInt()).put("WAVEfmt ".toByteArray()).putInt(16)
        .putShort(1).putShort(1).putInt(rate).putInt(rate*2).putShort(2).putShort(16).put(info).put("data".toByteArray()).putInt(size.toInt())
    return b.array()
}

/** RIFF LIST/INFO marker that the server also writes: this audio is synthetic speech. */
internal fun syntheticInfoChunk(created:java.time.LocalDate):ByteArray {
    fun field(tag:String,text:String):ByteArray {
        val body=text.toByteArray()+0.toByte();val padded=if(body.size%2==1)body+0.toByte() else body
        return java.nio.ByteBuffer.allocate(8+padded.size).order(java.nio.ByteOrder.LITTLE_ENDIAN).put(tag.toByteArray()).putInt(padded.size).put(padded).array()
    }
    val body="INFO".toByteArray()+field("ICMT","Synthetic speech generated by BabbleScribe")+field("ISFT","BabbleScribe")+field("ICRD",created.toString())
    return java.nio.ByteBuffer.allocate(8+body.size).order(java.nio.ByteOrder.LITTLE_ENDIAN).put("LIST".toByteArray()).putInt(body.size).put(body).array()
}

/** Walks the RIFF chunks up to the data chunk. Returns the sample rate and the byte length of the audio. */
internal fun readWavHeader(input:java.io.InputStream):Pair<Int,Long> {
    val head=input.readVoiceBytes(12)
    check(head.size==12 && String(head,0,4)=="RIFF" && String(head,8,4)=="WAVE") {"Invalid generated audio"}
    var rate=0;var metadata=0
    while(true) {
        val chunk=input.readVoiceBytes(8);check(chunk.size==8) {"Invalid generated audio"}
        val name=String(chunk,0,4);val size=java.nio.ByteBuffer.wrap(chunk,4,4).order(java.nio.ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xffffffffL
        if(name=="data") {check(rate>0) {"Invalid generated audio"};return rate to size}
        val padded=size+size%2;metadata+=8+padded.toInt().coerceAtMost(1 shl 20)
        check(padded<=65_536 && metadata<=131_072) {"Invalid generated audio"}
        val body=input.readVoiceBytes(padded.toInt());check(body.size==padded.toInt()) {"Invalid generated audio"}
        if(name=="fmt ") {
            check(size>=16) {"Invalid generated audio"}
            val fmt=java.nio.ByteBuffer.wrap(body).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            rate=fmt.getInt(4)
            // PCM, mono, 16 bit and a rate the app plays. Anything else is refused rather than stored as garbage.
            check(fmt.getShort(0).toInt()==1 && fmt.getShort(2).toInt()==1 && fmt.getShort(14).toInt()==16 &&
                rate in setOf(16000,24000,44100,48000)) {"Invalid generated audio"}
        }
    }
}

/** Windowed-sinc low-pass resampler prevents high-frequency aliasing in 48 -> 16 kHz ASR derivatives. */
internal fun resamplePcm(pcm:ByteArray,sourceRate:Int,targetRate:Int):ByteArray {
    if(sourceRate==targetRate)return pcm.copyOf()
    val input=StudioPcm.samples(pcm);val count=(input.size.toLong()*targetRate/sourceRate).toInt()
    val result=ByteArray(count*2);val cutoff=minOf(1.0,targetRate.toDouble()/sourceRate)*.92
    fun gcd(a:Int,b:Int):Int=if(b==0)a else gcd(b,a%b)
    val phases=targetRate/gcd(sourceRate,targetRate)
    val filters=Array(phases) {phase->
        val fraction=phase.toDouble()/phases
        DoubleArray(33) {tap->
            val x=fraction-(tap-16);val z=Math.PI*x*cutoff
            (if(kotlin.math.abs(z)<1e-9)1.0 else kotlin.math.sin(z)/z)*(.5+.5*kotlin.math.cos(Math.PI*x/17))
        }
    }
    for(i in 0 until count) {
        val numerator=i.toLong()*sourceRate;val center=(numerator/targetRate).toInt()
        val phase=((numerator%targetRate)*phases/targetRate).toInt();val filter=filters[phase]
        var sum=0.0;var weights=0.0
        for(tap in 0..32) {
            val n=center+tap-16;if(n !in input.indices)continue
            val weight=filter[tap];sum+=input[n]*weight;weights+=weight
        }
        val sample=((if(weights==0.0)0.0 else sum/weights)*32767).toInt().coerceIn(-32768,32767)
        result[2*i]=sample.toByte();result[2*i+1]=(sample shr 8).toByte()
    }
    return result
}

/** Scripts written without spaces between words. The long vowel mark of Japanese counts as one of them. */
private val UNSPACED_SCRIPTS=setOf(Character.UnicodeScript.HAN,Character.UnicodeScript.HIRAGANA,Character.UnicodeScript.KATAKANA,
    Character.UnicodeScript.THAI,Character.UnicodeScript.LAO,Character.UnicodeScript.KHMER,Character.UnicodeScript.MYANMAR,Character.UnicodeScript.TIBETAN)
private fun unspaced(codePoint:Int)=codePoint==0x30FC || Character.UnicodeScript.of(codePoint) in UNSPACED_SCRIPTS
/** Characters that take no space beside each other: the scripts above, and Chinese and Japanese punctuation. */
private fun joinsBare(codePoint:Int)=unspaced(codePoint) || codePoint in 0x3000..0x303F || codePoint in 0xFF00..0xFF65

private fun hasWords(part:String)=part.isNotBlank() || '\n' in part

/** Signs, decimal and time marks, percent and the Chinese and Japanese words for a minus or a decimal point: each can belong to a number. */
private const val NUMBER_MARKS="+-−－＋±~～/／*×=#%％‰°.．:：負负點点"
private fun numberMark(codePoint:Int)=Character.getType(codePoint).toByte()==Character.CURRENCY_SYMBOL || (codePoint<=0xFFFF && codePoint.toChar() in NUMBER_MARKS)
/** Dashes passed over only where two parts meet: in a repeated run they are ordinary punctuation. */
private const val JOIN_ONLY_MARKS="〜–—"
/** Whether a number stands at the end of [text], or with [atStart] at its start. Punctuation, spaces and number marks around it are passed over. */
private fun numberAtEdge(text:CharSequence,atStart:Boolean):Boolean {
    var i=if(atStart)0 else text.length
    while(if(atStart)i<text.length else i>0) {
        val codePoint=if(atStart)Character.codePointAt(text,i) else Character.codePointBefore(text,i)
        if(numeral(codePoint))return true
        if(!Character.isWhitespace(codePoint) && !numberMark(codePoint) && !(codePoint<=0xFFFF && (codePoint.toChar() in EDGE_MARKS || codePoint.toChar() in JOIN_ONLY_MARKS)))return false
        i+=if(atStart)Character.charCount(codePoint) else -Character.charCount(codePoint)
    }
    return false
}

/**
 * What goes between two neighbouring spoken parts. The parts are one running text, so a new line comes only from the words themselves, and
 * between two numbers: side by side or with only a space between them they would read as one.
 */
internal fun partSeparator(before:CharSequence,after:CharSequence):String = when {
    before.isEmpty() || after.isEmpty() || before.last()=='\n' || after.first()=='\n'->""
    numberAtEdge(before,atStart=false) && numberAtEdge(after,atStart=true)->"\n"
    before.last().isWhitespace() || after.first().isWhitespace()->""
    joinsBare(Character.codePointBefore(before,before.length)) && joinsBare(Character.codePointAt(after,0))->""
    else->" "
}

/** Adds one spoken [part] to the running text, never past [limit] characters in all. */
internal fun StringBuilder.appendPart(part:String,limit:Int=100_000) {
    if(!hasWords(part) || length>=limit)return
    append(partSeparator(this,part))
    append(part.take(limit-length))
}

internal fun joinSpoken(parts:Iterable<String>,limit:Int=100_000):String = buildString {for(part in parts)appendPart(part,limit)}

/** Punctuation that ends or divides a sentence. An engine adds or leaves it as it likes, so it says nothing about whether two words are the same. */
private const val SENTENCE_MARKS=".,!?;:…。、，．！？；：｡､"
/** Also quotes and brackets around a word of a spaced script. Signs, currency and percent are part of the word. */
private const val EDGE_MARKS="$SENTENCE_MARKS\"'“”‘’«»„()[]¿¡"
private const val CJK_NUMERALS="〇零一二三四五六七八九十百千万亿兩两幾几億萬"
private const val CJK_NEGATIONS="不没沒無无非未别別勿莫毋"
private fun numeral(codePoint:Int)=Character.isDigit(codePoint) || (codePoint<=0xFFFF && codePoint.toChar() in CJK_NUMERALS)

/** A word as compared: without case and the punctuation around it. A mark that belongs to a number (".5", 6") stays. */
private fun comparable(word:String):String {
    var from=0;var to=word.length
    while(from<to && word[from] in EDGE_MARKS && !(word[from]=='.' && from+1<to && word[from+1].isDigit()))from++
    while(to>from && word[to-1] in EDGE_MARKS && !(word[to-1] in "\"'" && to-1>from && word[to-2].isDigit()))to--
    return word.substring(from,to).lowercase(java.util.Locale.ROOT)
}
/** Whether a cut between [left] and [right] falls inside a number written as two words ("20 000"). */
private fun splitsNumber(left:String,right:String)=left.lastOrNull()?.isDigit()==true && right.firstOrNull()?.isDigit()==true

/**
 * Removes the words that the one second of overlap wrote twice. Words may be doubled, but never lost or changed: when it is not certain that
 * the start of [current] repeats the end of [previous], [current] is returned whole.
 */
internal fun removeSpeechOverlap(previous:String,current:String):String {
    val a=previous.trim().split(Regex("\\s+"));val b=current.trim().split(Regex("\\s+"))
    val x=a.map(::comparable);val y=b.map(::comparable)
    for(n in minOf(12,a.size,b.size) downTo 2) {
        val start=a.size-n
        if(x.subList(start,a.size)!=y.subList(0,n))continue
        if(start>0 && splitsNumber(x[start-1],x[start]))continue
        if(n<b.size && splitsNumber(y[n-1],y[n]))continue
        return b.drop(n).joinToString(" ")
    }
    return removeUnspacedOverlap(previous,current)
}

/** One compared character of text written without spaces: its code point, where it ends in the text, and whether a number holds it. */
private class Sign(val codePoint:Int,val end:Int,val inNumber:Boolean)

/** Every character of [text] except spaces and sentence punctuation. Those stay when they divide a number ("3.5", "3:30", "1 000"). */
private fun signs(text:String):List<Sign> {
    val out=ArrayList<Sign>();var i=0
    fun divides(codePoint:Int)=Character.isWhitespace(codePoint) || (codePoint<=0xFFFF && codePoint.toChar() in SENTENCE_MARKS)
    while(i<text.length) {
        val codePoint=text.codePointAt(i)
        var end=i+Character.charCount(codePoint)
        if(!divides(codePoint)) {out.add(Sign(Character.toLowerCase(codePoint),end,numeral(codePoint)));i=end;continue}
        while(end<text.length && divides(text.codePointAt(end)))end+=Character.charCount(text.codePointAt(end))
        val before=out.lastOrNull()?.inNumber==true
        val digitNext=end<text.length && numeral(text.codePointAt(end))
        if(digitNext && (before || text[end-1]=='.' || text[end-1]=='．'))out.add(Sign(text.codePointBefore(end),end,true))
        i=end
    }
    return out
}

/** The same for text written without spaces: the longest run of 3 to 12 characters that ends [previous] and starts [current]. */
private fun removeUnspacedOverlap(previous:String,current:String):String {
    val a=signs(previous.takeLast(200));val b=signs(current)
    for(n in minOf(12,a.size,b.size) downTo 3) {
        val start=a.size-n
        if((0 until n).any {a[start+it].codePoint!=b[it].codePoint})continue
        // Only for a run in such a script: a word of a spaced script is never cut here.
        val run=b.take(n).map {it.codePoint}
        if(run.none(::unspaced) || run.any {Character.isLetter(it) && !unspaced(it)})continue
        // Never inside a number, never between a number and its sign or unit mark, and never right after a "not".
        if(start>0 && a[start-1].inNumber && a[start].inNumber)continue
        // A sign, a currency or the first part of a number before the repeat ("-5", "1/3") would be read with it.
        if(start>0 && a[start].inNumber && numberMark(a[start-1].codePoint))continue
        if(start>0 && a[start-1].inNumber && numberMark(a[start].codePoint))continue
        if(n<b.size && b[n-1].inNumber && (b[n].inNumber || !Character.isLetter(b[n].codePoint)))continue
        if(start>0 && a[start-1].codePoint<=0xFFFF && a[start-1].codePoint.toChar() in CJK_NEGATIONS)continue
        var from=b[n-1].end
        // Only spaces and sentence punctuation go with the repeated words: a sign, a currency or an opening quote stays.
        while(from<current.length && current[from]!='\n' && (current[from].isWhitespace() || current[from] in SENTENCE_MARKS) &&
            !((current[from]=='.' || current[from]=='．') && from+1<current.length && numeral(current.codePointAt(from+1))))from++
        return current.substring(from)
    }
    return current
}

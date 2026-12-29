package dev.sudharsana.babbleflow

import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import javax.crypto.spec.SecretKeySpec

/** Portable streaming archive. Each authenticated member is <= 3 MB; the final commit authenticates completeness. */
object VoiceArchive {
    private fun cipher(recoveryKey:String)=AesHistoryCipher {SecretKeySpec(BackupRecoveryKey.decode(recoveryKey),"AES")}
    private fun aad(name:String,index:Int)="${LegacyFormat.VOICE_ARCHIVE_AAD_PREFIX}:$index:$name".toByteArray()
    fun export(store:VoiceRecordingStore,out:OutputStream,recoveryKey:String) {
        val crypto=cipher(recoveryKey);val digest=MessageDigest.getInstance("SHA-256");var index=0
        ZipOutputStream(out).use {zip->
            for(record in store.entries().filter {it.status !in setOf("recording","restoring",VoiceRecording.DISCARDED)}) {
                for((member,plain) in store.members(record)) {
                    // Never written when a restore could not read it back.
                    if(plain.size>VoiceManifest.memberLimit(member))throw ArchivePartTooLarge(record.createdAt)
                    val name="${record.id}/$member";val encrypted=crypto.encrypt(plain,aad(name,index))
                    zip.putNextEntry(ZipEntry(name));zip.write(encrypted);zip.closeEntry()
                    digest.update(name.toByteArray());digest.update(encrypted);plain.fill(0);index++
                }
            }
            val footer=JSONObject().put("format",LegacyFormat.VOICE_ARCHIVE_FORMAT).put("version",1).put("members",index)
                .put("sha256",digest.digest().joinToString("") {"%02x".format(it)}).toString().toByteArray()
            zip.putNextEntry(ZipEntry("commit"));zip.write(crypto.encrypt(footer,aad("commit",index)));zip.closeEntry()
        }
    }
    fun restore(store:VoiceRecordingStore,input:InputStream,recoveryKey:String):Int {
        val crypto=cipher(recoveryKey);val digest=MessageDigest.getInstance("SHA-256");var index=0;var committed=false
        val names=hashSetOf<String>()
        RecordingStaging(store).use {staging->
            ZipInputStream(input).use {zip->
                while(true) {
                    val member=zip.nextEntry ?: break
                    require(!committed && !member.isDirectory && names.add(member.name)) {"Invalid or duplicated archive member"}
                    // The sealed member is the member and 28 bytes of nonce and tag.
                    val limit=VoiceManifest.memberLimit(member.name.substringAfter('/'))+28
                    val encrypted=zip.readVoiceBytesAsNeeded(limit+1);require(encrypted.size<=limit) {"Voice archive member is too large"}
                    val plain=crypto.decrypt(encrypted,aad(member.name,index))
                    if(member.name=="commit") {
                        val footer=JsonGuard.objectValue(String(plain))
                        require(footer.getString("format")==LegacyFormat.VOICE_ARCHIVE_FORMAT && footer.getInt("version")==1 && footer.getInt("members")==index)
                        require(footer.getString("sha256")==digest.digest().joinToString("") {"%02x".format(it)}) {"Incomplete voice archive"}
                        committed=true
                    } else {
                        staging.importMember(member.name,plain)
                        digest.update(member.name.toByteArray());digest.update(encrypted);index++
                    }
                    plain.fill(0);zip.closeEntry()
                }
            }
            require(committed) {"Incomplete archive; no recordings were restored"}
            return staging.commit("Restored from encrypted voice archive")
        }
    }
}

/**
 * Recordings arriving from outside the phone (the encrypted voice archive today, a Google backup later, ADR-008) land
 * here first. Members are written to a `voice-restore-*` directory beside the library, never into it. [commit]
 * validates every staged recording and checks it against what the phone already holds, and only then moves new
 * recordings into the library. A recording the phone already holds is kept: a matching one is skipped, a conflicting one
 * rejects the whole restore. Closing deletes the directory, whatever happened.
 *
 * Single use: after [commit] (even a failed one) no member can be imported and no second commit runs.
 * Completeness is the caller's job and must be proven before [commit]: this class cannot tell whether every member
 * of the source arrived. [VoiceArchive.restore] checks the footer count and SHA-256 first; a Google restore brings its own gate.
 */
internal class RecordingStaging(private val store:VoiceRecordingStore,
    /** Remembers that a restored recording may have a server copy. False when it could not be written. A seam for tests. */
    private val mark:(String)->Boolean = {id->ServerCopyMarks.mark(store,id)}):AutoCloseable {
    private val directory=File(store.root.parentFile,"voice-restore-${UUID.randomUUID()}")
    private val staging=store.staging(directory)
    private var committed=false
    /** Read when the restore begins: after a Delete all, nothing more is moved into the library, and what was deleted since stays deleted. */
    private val wipes=store.wipes
    private val deletions=store.deletionMark()
    /** [name] is `<recording id>/<member>`. The store checks the member name and size. */
    fun importMember(name:String,plain:ByteArray) {
        check(!committed) {"Staging was already committed"}
        val parts=name.split('/');require(parts.size==2)
        staging.importMember(parts[0],parts[1],plain)
    }
    /**
     * Validates all staged recordings ([accept] sees each one's manifest and may throw to refuse it), then moves the new ones into the library and labels each with [message]. Returns how many were added.
     * If a move fails part way, the recordings already moved are complete and valid, so the library is consistent; the
     * error is thrown and a repeat restore skips them and adds the rest.
     */
    fun commit(message:String,accept:(VoiceRecording)->Unit={}):Int {
        check(!committed) {"Staging was already committed"}
        committed=true
        val records=directory.listFiles().orEmpty().filter {it.isDirectory && File(it,"manifest").exists()}.map {dir->
            staging.get(dir.name).also {require(it.id==dir.name) {"Recording manifest does not match its folder"}}
        }.sortedByDescending {it.createdAt}
        records.forEach {record->
            VoiceManifest.validate(record,VoiceManifest.MAX_ARCHIVE_CLEANUP_PARTS)
            VoiceManifest.verifyStaged(staging,record)
            accept(record)
            val existing=runCatching {store.get(record.id)}.getOrNull()
            if(existing!=null) {
                require(existing.createdAt==record.createdAt && existing.sampleRate==record.sampleRate && existing.chunks==record.chunks) {"Recording identity conflict; existing data was kept"}
                for(i in 0 until record.chunks)require(store.read(record.id,"audio-$i").contentEquals(staging.read(record.id,"audio-$i"))) {"Recording conflict; existing data was kept"}
            }
        }
        var restored=0;var failed=0
        for(record in records) {
            val target=File(store.root,record.id)
            if(!target.exists()) {
                // The recording may well have a copy on a server: remembered first, so a later delete keeps its
                // shared origin. A recording whose mark cannot be written is not restored (it counts as failed and a repeat restore adds it).
                if(!mark(record.id)) {failed++;continue}
                // Under the store lock, so Delete all cannot run between the question and the move.
                synchronized(store) {
                    if(store.wipes!=wipes)throw RestoreEndedByDeleteAll()
                    if(store.deletedSince(record.id,deletions))return@synchronized
                    store.root.mkdirs();check(File(directory,record.id).renameTo(target));restored++
                    store.modify(record.id) {it.copy(status="saved",syncedChunks=0,message=message)}
                }
            }
        }
        if(store.wipes!=wipes)throw RestoreEndedByDeleteAll()
        if(failed>0)throw RestoreIncompleteException(failed)
        return restored
    }
    override fun close() {directory.deleteRecursively()}
}

/**
 * The one set of rules a recording manifest must satisfy before its segments are trusted, whether the manifest came
 * from an encrypted archive or from a paired server. A manifest is data from outside the phone: it must never drive
 * a division by zero, an unbounded loop or a file name.
 */
internal object VoiceManifest {
    val SAMPLE_RATES=setOf(16000,24000,32000,44100,48000)
    const val MAX_CHUNKS=20_000
    /**
     * The most one transcript part can hold, in stored bytes. A speech answer is at most 2,000,000 bytes, writing a character again as JSON can at
     * most double it, a part keeps the words twice (as recognised and as shown) and up to [PartTimes.MAX_BYTES] of times: about 9,000,000.
     */
    const val MAX_TEXT_PART=10_000_000
    /** Every other member of a recording: the manifest, an audio segment (at most 2,880,000 bytes) and a polished part. */
    private const val MAX_OTHER_MEMBER=3_000_000
    fun memberLimit(member:String)=if(member.startsWith("text-"))MAX_TEXT_PART else MAX_OTHER_MEMBER
    const val MAX_ARCHIVE_CLEANUP_PARTS=10_000_000
    const val MAX_REMOTE_CLEANUP_PARTS=10_000
    private val ID=Regex("[A-Za-z0-9_-]{1,128}")
    private val REVISION=Regex("[a-f0-9]{64}")
    /** The largest audio segment, in bytes: 30 seconds of 16 bit mono. */
    fun maxSegmentBytes(rate:Int)=rate*2*30
    fun validate(record:VoiceRecording,maxCleanupParts:Int) {
        require(record.id.matches(ID)) {"Invalid recording id"}
        require(record.sampleRate in SAMPLE_RATES) {"Unsupported sample rate"}
        require(record.chunks in 0..MAX_CHUNKS) {"Invalid segment count"}
        // Not bounded by the audio: a meeting keeps one transcript part for each turn, which can be more than its audio segments.
        require(record.transcriptChunks in 0..MAX_CHUNKS) {"Invalid transcript count"}
        require(record.frames in 0..record.chunks.toLong()*record.sampleRate*30) {"Invalid frame count"}
        require(record.cleanupParts in 0..maxCleanupParts) {"Invalid cleanup part count"}
        require(record.language.isEmpty() || record.language in TranscriptionLanguages.CODES) {"Invalid recording language"}
        if(record.cleanupOutcome in setOf("cleaned","empty"))require(record.cleanupRevision.matches(REVISION)) {"Invalid cleanup revision"}
    }
    /** Checks segment sizes, the frame total and that every referenced transcript and cleanup member exists. */
    fun verifyStaged(staging:VoiceRecordingStore,record:VoiceRecording) {
        var frames=0L
        for(i in 0 until record.chunks) {
            val pcm=staging.read(record.id,"audio-$i");require(pcm.size%2==0 && pcm.size<=maxSegmentBytes(record.sampleRate)) {"Invalid audio segment"};frames+=pcm.size/2
        }
        require(frames==record.frames) {"Recording is missing audio segments"}
        for(i in 0 until record.transcriptChunks)staging.text(record.id,i)
        if(record.cleanupOutcome in setOf("cleaned","empty"))for(i in 0 until record.cleanupParts)staging.clean(record.id,record.cleanupRevision,i)
    }
}

/** Android 11/12-compatible bounded reads; InputStream.readNBytes is API 33. */
internal fun java.io.InputStream.readVoiceBlock(buffer:ByteArray):Int {
    var at=0
    while(at<buffer.size) {
        val count=read(buffer,at,buffer.size-at)
        if(count<0)break
        if(count==0) {val next=read();if(next<0)break;buffer[at++]=next.toByte()} else at+=count
    }
    return at
}
/** At most [maximum] bytes, taking memory as they arrive: a large limit does not cost a small member anything. */
internal fun java.io.InputStream.readVoiceBytesAsNeeded(maximum:Int):ByteArray {
    val out=java.io.ByteArrayOutputStream();val block=ByteArray(65_536)
    while(out.size()<maximum) {
        val count=read(block,0,minOf(block.size,maximum-out.size()))
        if(count<0)break
        out.write(block,0,count)
    }
    return out.toByteArray()
}
internal fun java.io.InputStream.readVoiceBytes(maximum:Int):ByteArray {
    val buffer=ByteArray(maximum);return buffer.copyOf(readVoiceBlock(buffer))
}

/** An archive restore that left [failed] recordings out (their server mark could not be written). The others were restored; a repeat restore adds these. */
internal class RestoreIncompleteException(val failed:Int):IllegalStateException("$failed recordings were not restored")

/** Delete all ran during an archive restore: nothing it did remains, so no count is told. */
internal class RestoreEndedByDeleteAll:IllegalStateException()

/** The export stopped: the recording made at [createdAt] has a part larger than a restore reads. */
internal class ArchivePartTooLarge(val createdAt:Long):IllegalStateException("A recording has a part that is too large to archive")

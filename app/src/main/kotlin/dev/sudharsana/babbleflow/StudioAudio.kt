package dev.sudharsana.babbleflow

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import androidx.core.content.ContextCompat
import java.io.ByteArrayOutputStream
import java.io.File
import javax.crypto.KeyGenerator
import java.util.UUID

/** Where a private take's throwaway store lives. Never under the saved library (`voice-library`), so the Notes index can never list it. */
internal fun privateTakeRoot(context:Context):File=File(context.cacheDir,"private-voice-${UUID.randomUUID()}").also {PrivateTakeRoots.claim(it.name)}

/** The private take folders this process made. The startup sweep runs off the main thread, so it must never delete one of these. */
internal object PrivateTakeRoots {
    private val live=java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    /** Called before the folder is created, so a sweep that lists it a moment later already sees it as live. */
    fun claim(name:String) {live.add(name)}
    fun isLive(name:String)=name in live
    /** Deletes the private take folders an earlier process left behind: their keys died with it, so the ciphertext is unrecoverable. */
    fun sweepStale(cache:File) {cache.listFiles().orEmpty().filter {it.isDirectory && it.name.startsWith("private-voice-") && !isLive(it.name)}.forEach {it.deleteRecursively()}}
}

/** One microphone owner across the studio and accessibility overlay. */
object RecordingLease {
    private var owner:String?=null
    @Synchronized fun acquire(id:String):Boolean {if(owner!=null)return false;owner=id;return true}
    @Synchronized fun release(id:String) {if(owner==id)owner=null}
    @Synchronized fun held():Boolean=owner!=null
}
data class CapturedAudio(val pcm:ByteArray=ByteArray(0),val recording:VoiceRecording?=null,val store:VoiceRecordingStore?=null,val temporary:Boolean=false,
    /** Zero based position of this chunk in the take; only the speech trace reads it. */
    val chunkIndex:Int=0,
    /** The take's preloaded speech recognizer (onphone-speed S2a), handed to the speech step. Null when none was started. */
    val recognizer:TakeRecognizer?=null) {
    val durationMs:Long get()=recording?.durationMs ?: (pcm.size/32L)
    val peak:Int get()=recording?.peak ?: StudioPcm.peak(pcm)
    val empty:Boolean get()=recording?.let {it.frames==0L} ?: pcm.isEmpty()
    fun chunks():Sequence<ByteArray> = if(recording!=null && store!=null)store.speechChunks(recording) else sequenceOf(pcm.copyOf())
    fun dispose() {pcm.fill(0);if(temporary)recording?.let {record->runCatching {store?.delete(record.id)}}}
}
interface StudioAudioSource {
    fun start(onLevel:(Float,Long)->Unit,onComplete:(CapturedAudio)->Unit,onError:(String)->Unit)
    fun stop()
    fun cancel()
    fun pause() {}
    fun resume() {}
}
object StudioPcm {
    const val SAMPLE_RATE=16000
    fun peak(bytes:ByteArray):Int {
        var peak=0;var i=0
        while(i+1<bytes.size) {val n=((bytes[i+1].toInt() shl 8) or (bytes[i].toInt() and 255)).toShort().toInt();peak=maxOf(peak,kotlin.math.abs(n));i+=2}
        return peak
    }
    fun samples(bytes:ByteArray)=FloatArray(bytes.size/2) {i->((bytes[2*i+1].toInt() shl 8) or (bytes[2*i].toInt() and 255)).toShort()/32768f}
}
class AndroidStudioAudio(private val context:Context):StudioAudioSource {
    private val owner="studio-${UUID.randomUUID()}"
    @Volatile private var running=false
    @Volatile private var discarded=false
    @Volatile private var paused=false
    @Volatile private var recorder:AudioRecord?=null
    private var sessionId=UUID.randomUUID().toString()
    private var retain=true
    private var meeting:MeetingCapture?=null
    /** [meeting] is null for dictation. For a meeting it asks for 16 kHz first, the 4 hour stop, and (when continuing) the one rate of the recording. */
    fun configure(id:String,save:Boolean,meeting:MeetingCapture?=null) {sessionId=id;retain=save;this.meeting=meeting}
    override fun start(onLevel:(Float,Long)->Unit,onComplete:(CapturedAudio)->Unit,onError:(String)->Unit) {
        check(ContextCompat.checkSelfPermission(context,Manifest.permission.RECORD_AUDIO)==PackageManager.PERMISSION_GRANTED) {"Allow microphone access first"}
        if(!Problems.hasRoom(Problems.freeBytes(if(retain)context.noBackupFilesDir else context.cacheDir)))throw LowStorage(Problems.LOW_STORAGE_START)
        check(RecordingLease.acquire(owner)) {"Another dictation is using the microphone"}
        var audio:AudioRecord?=null
        var rate=48000
        val meet=meeting
        var reopened:VoiceRecordingStore?=null
        try {
            for(candidate in meet?.rates() ?: listOf(48000,44100,32000,16000)) {
                val minimum=AudioRecord.getMinBufferSize(candidate,AudioFormat.CHANNEL_IN_MONO,AudioFormat.ENCODING_PCM_16BIT)
                if(minimum<=0)continue
                val attempt=runCatching {AudioRecord(meet?.audioSource ?: MediaRecorder.AudioSource.VOICE_RECOGNITION,candidate,AudioFormat.CHANNEL_IN_MONO,AudioFormat.ENCODING_PCM_16BIT,maxOf(minimum,8192))}.getOrNull() ?: continue
                if(attempt.state==AudioRecord.STATE_INITIALIZED) {audio=attempt;rate=candidate;break} else attempt.release()
            }
            val capture=audio ?: error("Microphone is unavailable")
            recorder=capture
            val store=if(retain)VoiceRecordingStore.get(context) else VoiceRecordingStore(privateTakeRoot(context),AesHistoryCipher {KeyGenerator.getInstance("AES").apply {init(256)}.generateKey()})
            val metadata=if(meet?.continueRate!=null)(store.reopen(sessionId,rate) ?: error(MeetingCapture.CANNOT_CONTINUE)).also {reopened=store} else store.create(sessionId,rate)
            if(retain)store.update(metadata.copy(serverUrl=runCatching {ServerConfig.load(context).endpoint().removeSuffix("/audio/transcriptions")}.getOrDefault("")))
            capture.startRecording();check(capture.recordingState==AudioRecord.RECORDSTATE_RECORDING) {"Microphone did not start"}
            discarded=false;paused=false;running=true
            Thread({
                val segment=ByteArrayOutputStream(rate*2*5);var failure:String?=null
                var frames=metadata.frames
                var limitHit=false
                fun flush() {if(segment.size()>0) {val bytes=segment.toByteArray();store.append(sessionId,bytes);bytes.fill(0);segment.reset()}}
                try {
                    val buffer=ByteArray(8192)
                    while(running) {
                        if(paused) {Thread.sleep(40);continue}
                        val n=capture.read(buffer,0,buffer.size)
                        if(n<0) {if(paused)continue;if(running)failure="Microphone interrupted; the captured audio has been kept.";break}
                        if(n==0 || paused)continue
                        if(!Problems.hasRoom(Problems.freeBytes(store.root)))throw LowStorage(Problems.lowStorageDuring(frames,retain))
                        val size=n-n%2;var offset=0
                        while(offset<size) {
                            val take=minOf(size-offset,rate*2*5-segment.size())
                            segment.write(buffer,offset,take);offset+=take
                            if(segment.size()==rate*2*5)flush()
                        }
                        frames+=size/2
                        onLevel((StudioPcm.peak(buffer.copyOf(size))/16000f).coerceIn(0f,1f),frames*1000/rate)
                        if(meet!=null && MeetingLimits.reached(frames,rate)) {limitHit=true;break}
                    }
                } catch(e:Exception) {if(!discarded)failure=if(e is LowStorage)e.message else if(Problems.isOutOfSpace(e))Problems.lowStorageDuring(frames,retain) else e.message ?: "Microphone interrupted; the captured audio has been kept."}
                finally {
                    running=false
                    runCatching {capture.stop()};capture.release();recorder=null;RecordingLease.release(owner)
                }
                if(discarded) {runCatching {store.delete(sessionId)};return@Thread}
                try {
                    flush()
                    val completed=store.modify(sessionId) {it.copy(status=if(failure==null)"saved" else "interrupted",message=if(limitHit)MeetingLimits.LIMIT_MESSAGE else failure.orEmpty())}
                    if(completed.frames==0L) {store.delete(sessionId);Problems.discardPrivateCache(store.root,retain);onError(failure ?: "No audio was captured")}
                    else onComplete(CapturedAudio(recording=completed,store=store,temporary=!retain))
                } catch(e:Exception) {Problems.discardPrivateCache(store.root,retain);onError(if(Problems.isOutOfSpace(e))Problems.lowStorageSave(retain) else context.getString(R.string.studio_save_failed))}
            },"babblescribe-microphone").start()
        } catch(e:Exception) {
            running=false;audio?.release();recorder=null;RecordingLease.release(owner)
            // A continue that did not start: the reopened recording goes back to interrupted, so it can be continued or finished.
            reopened?.let {lib->runCatching {lib.modify(sessionId) {it.copy(status="interrupted")}}}
            throw e
        }
    }
    override fun stop() {running=false;runCatching {recorder?.stop()}}
    override fun cancel() {discarded=true;stop()}
    override fun pause() {paused=true;runCatching {recorder?.stop()}}
    override fun resume() {
        val audio=recorder ?: error("Microphone is unavailable")
        audio.startRecording();check(audio.recordingState==AudioRecord.RECORDSTATE_RECORDING) {"Could not resume the microphone"}
        paused=false
    }
}

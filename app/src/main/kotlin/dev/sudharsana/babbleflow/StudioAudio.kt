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

/** What a take records when storing it fails: the app's own words, never the text of a system error. It is stored with the recording, so it stays English. */
internal fun takeFailure(e:Exception,frames:Long,retain:Boolean):String? =
    if(e is LowStorage)e.message else if(Problems.isOutOfSpace(e))Problems.lowStorageDuring(frames,retain)
    else e.appSentence() ?: "Microphone interrupted; the captured audio has been kept."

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
/**
 * The one thread that writes finished 5 second segments of a take to the store, so the thread that reads the microphone never waits on
 * encryption, an fsync or the store lock. Segments reach the store in the order they were [submit]ted. The queue is bounded: when it is full
 * [submit] blocks the reader, which is what writing inline did, so audio is never dropped and memory never grows without bound.
 *
 * The recording lease covers the microphone and the capture, not these writes: the capture thread gives it back once the reader has stopped
 * and the microphone is released, so a take's writer may still be finishing while the next take records. Each take has its own writer and its
 * own id, and the store is synchronized, so the two do not touch each other's audio or status.
 *
 * The take stays live work ([LiveKind.TAKE_WRITE]) until its status is written, so the notes index does not mark it interrupted and nothing
 * can delete it under this writer, even after the controller has cleared its session (Stop, then Cancel).
 *
 * A failed write keeps its segment, and every segment after it, in [unsaved] in order. The owner of the take stores them again after [finish]
 * (the microphone is already released by then), exactly as the final flush always retried a failed write.
 */
internal class SegmentWriter(private val store:VoiceRecordingStore,private val id:String,capacity:Int=QUEUE_SEGMENTS,
    /** Builds the exception a failed write is reported as. It allocates, so it can fail too: a test makes it, and the writer must still lose nothing. */
    private val failureOf:(Throwable)->Exception=Companion::asFailure,
    /** How a segment is added to the kept list. It can fail like any allocation (a test makes it): the writer must then still keep the segment. */
    private val keepWith:(MutableList<ByteArray>,ByteArray)->Unit={list,bytes->list.add(bytes)}) {
    private val queue=java.util.concurrent.ArrayBlockingQueue<ByteArray>(capacity)
    @Volatile private var abandoned=false
    @Volatile private var failed:Exception?=null
    /** Written by the writer thread, and by the capture thread only once that thread has ended; the lock covers the hand over. */
    private val held=java.util.Collections.synchronizedList(ArrayList<ByteArray>())
    private val finished=java.util.concurrent.atomic.AtomicBoolean(false)
    /** The segment the writer thread has taken from the queue and not yet stored or kept, so that however the thread ends, [run] can still keep it. */
    @Volatile private var inHand:ByteArray?=null
    private val thread=Thread({run()},"babblescribe-microphone-writer").apply {isDaemon=true}
    /** The first write that failed, or null. Safe to read from the capture thread at any time. */
    val error:Exception? get()=failed
    /** The segments that were handed over but not stored, oldest first. Read only after [finish]. */
    val unsaved:List<ByteArray> get()=held
    fun start() {thread.start()}
    /**
     * Hands [segment] to the writer. Blocks while the queue is full, but never past the writer's death: if the thread has ended (even by an
     * [Error]) nothing would ever make room, so the segment is kept in [unsaved] instead, behind whatever is still queued: the dead writer's queue
     * is moved to [unsaved] first, so the order of the take holds. The writer owns the array from here.
     */
    fun submit(segment:ByteArray) {
        try {
            while(!queue.offer(segment,POLL_MS,java.util.concurrent.TimeUnit.MILLISECONDS)) {if(!thread.isAlive) {drainQueue();keep(segment);return}}
        } catch(e:InterruptedException) {keep(segment);throw e}
    }
    /** Drops what is still queued instead of writing it (a cancelled take). The write in progress, if any, still completes. */
    fun abandon() {abandoned=true}
    /** Waits until every submitted segment was stored, or kept in [unsaved] after a failure, and the thread has ended. Safe to call twice. */
    fun finish() {
        if(finished.compareAndSet(false,true)) {while(thread.isAlive && !queue.offer(END,POLL_MS,java.util.concurrent.TimeUnit.MILLISECONDS)) {}}
        thread.join()
        drainQueue()   // anything handed over after the thread ended
    }
    private fun keep(segment:ByteArray) {if(abandoned)segment.fill(0) else keepWith(held,segment)}
    /**
     * The one place the segment in hand is kept. [inHand] is cleared only after the segment is in [held], so if keeping it fails (no memory)
     * the segment is still in hand and the backstop in [run]'s finally keeps it again; it can be neither lost nor kept twice.
     */
    private fun keepInHand() {val segment=inHand ?: return;keepWith(held,segment);inHand=null}
    /** Moves what is queued to [held], oldest first. A segment leaves the queue only once it is kept, so an error part way loses none. */
    private fun drainQueue() {
        while(true) {
            val next=queue.peek() ?: return
            if(next!==END)keep(next)
            queue.poll()
        }
    }
    /** Records the first failure. If building it fails too (no memory), a failure made ahead of time stands in, so the reader still learns of it. */
    private fun fail(e:Throwable) {
        if(failed!=null)return
        failed=try {failureOf(e)} catch(t:Throwable) {FALLBACK_FAILURE}
    }
    private fun run() {
        try {
            while(true) {
                val segment=queue.take()
                if(segment===END)return
                inHand=segment
                if(abandoned) {segment.fill(0);inHand=null;continue}
                var cause:Throwable?=null
                // Throwable, not Exception: an OutOfMemoryError while encrypting must be reported like any failed write, not end this thread.
                if(failed==null) {try {store.append(id,segment);segment.fill(0);inHand=null} catch(e:Throwable) {cause=e}}
                // Every segment the store did not take (a failed write, or one behind it) is kept here, before the failure is built:
                // building it allocates, and must not be able to lose the segment.
                if(inHand!=null) {keepInHand();cause?.let {fail(it)}}
            }
        } catch(e:Throwable) {
            fail(e)
        } finally {
            // However the thread ends, the segment in hand and then what is still queued are kept in order, so nothing waits for a writer that is gone.
            keepInHand()
            drainQueue()
        }
    }
    companion object {
        /** An [Error] has no message fit to show, so it becomes an exception with none: the capture thread then shows the kept audio message. */
        internal fun asFailure(e:Throwable):Exception=e as? Exception ?: RuntimeException(null as String?,e)
        /** Made when the class loads, because it stands in when no memory is left to make one. */
        private val FALLBACK_FAILURE:Exception=RuntimeException(null as String?)
        /** About 20 seconds of audio: enough to ride out a slow write, small enough that the memory stays bounded. */
        const val QUEUE_SEGMENTS=4
        private const val POLL_MS=50L
        private val END=ByteArray(0)
    }
}
class AndroidStudioAudio(private val context:Context,
    /** How the capture thread is started. It can fail like any allocation (a test makes it): the microphone must then still be given back. */
    private val startThread:(Thread)->Unit={it.start()},
    private val deleteRecording:(VoiceRecordingStore,String)->Unit={store,recordingId->store.delete(recordingId)}):StudioAudioSource {
    private val owner="studio-${UUID.randomUUID()}"
    @Volatile private var running=false
    /** What the take in progress can be told after its reader has stopped. Each take has its own, so a new take on this instance never undoes a cancel of the old one. */
    private class Take {@Volatile var discarded=false;@Volatile var writer:SegmentWriter?=null}
    @Volatile private var current=Take()
    @Volatile private var paused=false
    @Volatile private var recorder:AudioRecord?=null
    private var sessionId=UUID.randomUUID().toString()
    private var retain=true
    private var meeting:MeetingCapture?=null
    /** Asked once, as a take ends and before it is marked saved: false when history no longer allows the take, which is then marked [VoiceRecording.DISCARDED]. */
    private var keep:()->Boolean={true}
    /** [meeting] is null for dictation. For a meeting it asks for 16 kHz first, the 4 hour stop, and (when continuing) the one rate of the recording. */
    fun configure(id:String,save:Boolean,meeting:MeetingCapture?=null,keep:()->Boolean={true}) {sessionId=id;retain=save;this.meeting=meeting;this.keep=keep}
    override fun start(onLevel:(Float,Long)->Unit,onComplete:(CapturedAudio)->Unit,onError:(String)->Unit) {
        check(ContextCompat.checkSelfPermission(context,Manifest.permission.RECORD_AUDIO)==PackageManager.PERMISSION_GRANTED) {"Allow microphone access first"}
        // The capture thread outlives the lease (see the thread below), so a take reads its own id and setting now, never the fields a
        // new take's configure() may already have changed.
        val sessionId=this.sessionId
        val retain=this.retain
        val keep=this.keep
        if(!Problems.hasRoom(Problems.freeBytes(if(retain)context.noBackupFilesDir else context.cacheDir)))throw LowStorage(Problems.LOW_STORAGE_START)
        check(RecordingLease.acquire(owner)) {"Another dictation is using the microphone"}
        var audio:AudioRecord?=null
        var rate=48000
        val meet=meeting
        var reopened:VoiceRecordingStore?=null
        var marked=false
        try {
            for(candidate in meet?.rates() ?: listOf(48000,44100,32000,16000)) {
                val minimum=AudioRecord.getMinBufferSize(candidate,AudioFormat.CHANNEL_IN_MONO,AudioFormat.ENCODING_PCM_16BIT)
                if(minimum<=0)continue
                val attempt=runCatching {AudioRecord(meet?.audioSource ?: MediaRecorder.AudioSource.VOICE_RECOGNITION,candidate,AudioFormat.CHANNEL_IN_MONO,AudioFormat.ENCODING_PCM_16BIT,bufferBytes(minimum,candidate))}.getOrNull() ?: continue
                if(attempt.state==AudioRecord.STATE_INITIALIZED) {audio=attempt;rate=candidate;break} else attempt.release()
            }
            val capture=audio ?: error("Microphone is unavailable")
            recorder=capture
            val store=if(retain)VoiceRecordingStore.get(context) else VoiceRecordingStore(privateTakeRoot(context),AesHistoryCipher {KeyGenerator.getInstance("AES").apply {init(256)}.generateKey()})
            // This is the main thread, and a finished take may still be writing: these writes go first.
            val metadata=store.ahead {
                // No server's name is written here: sync writes it before its first request, so a blank one means nothing was sent.
                if(meet?.continueRate!=null)(store.reopen(sessionId,rate) ?: error(MeetingCapture.CANNOT_CONTINUE)).also {reopened=store} else store.create(sessionId,rate)
            }
            capture.startRecording();check(capture.recordingState==AudioRecord.RECORDSTATE_RECORDING) {"Microphone did not start"}
            val mine=Take();current=mine
            paused=false;running=true
            LiveWork.register(sessionId,LiveKind.TAKE_WRITE);marked=true
            startThread(Thread({
                val segment=ByteArrayOutputStream(rate*2*5);var failure:String?=null
                var writer:SegmentWriter?=null
                var frames=metadata.frames
                var limitHit=false
                /**
                 * Gives the recording lease back, once. The lease guards the MICROPHONE and the capture, not the store writes: it is given back as
                 * soon as the reader has stopped and the microphone is released, as it always was, so the next take can start while this take's
                 * writer is still finishing (each take has its own id and the store is synchronized). Once, so a take that started after that is
                 * never released by this thread. This does not mean the take is finished: its status is written only after the writes, and it
                 * stays live work until then (see [stored]).
                 */
                var leased=true
                fun giveBack() {if(leased) {leased=false;RecordingLease.release(owner)}}
                var storing=true
                /** The take's status is written, or the take is gone: it is no longer live work. Once, and before it is reported. */
                fun stored() {if(storing) {storing=false;LiveWork.unregister(sessionId,LiveKind.TAKE_WRITE)}}
                fun describe(e:Exception)=takeFailure(e,frames,retain)
                fun hand() {if(segment.size()>0) {writer?.submit(segment.toByteArray());segment.reset()}}
                /** The take's last piece, stored on this thread once the microphone is released. */
                /** Zeros what the segment buffer still holds. */
                fun wipeSegment() {val held=segment.size();segment.reset();segment.write(ByteArray(held));segment.reset()}
                fun flush() {if(segment.size()>0) {val bytes=segment.toByteArray();try {store.append(sessionId,bytes)} finally {bytes.fill(0);wipeSegment()}}}
                try {
                try {
                    // Finished segments go to the writer thread: this loop only reads the microphone and never waits on the store.
                    // Created inside the try, so the microphone and the lease are released even if the thread cannot start.
                    writer=SegmentWriter(store,sessionId).also {it.start();mine.writer=it}
                    val buffer=ByteArray(8192)
                    while(running) {
                        val writeError=writer.error
                        if(writeError!=null) {if(!mine.discarded)failure=describe(writeError);break}
                        if(paused) {Thread.sleep(40);continue}
                        val n=capture.read(buffer,0,buffer.size)
                        if(n<0) {if(paused)continue;if(running)failure="Microphone interrupted; the captured audio has been kept.";break}
                        if(n==0 || paused)continue
                        if(!Problems.hasRoom(Problems.freeBytes(store.root)))throw LowStorage(Problems.lowStorageDuring(frames,retain))
                        val size=n-n%2;var offset=0
                        while(offset<size) {
                            val take=minOf(size-offset,rate*2*5-segment.size())
                            segment.write(buffer,offset,take);offset+=take
                            if(segment.size()==rate*2*5)hand()
                        }
                        frames+=size/2
                        onLevel((StudioPcm.peak(buffer.copyOf(size))/16000f).coerceIn(0f,1f),frames*1000/rate)
                        if(meet!=null && MeetingLimits.reached(frames,rate)) {limitHit=true;break}
                    }
                // Throwable, not Exception: an Error on this thread (no memory for a segment, no thread for the writer) must still reach the code
                // below, which stores what the writer holds and marks the take interrupted. Letting it end the thread would lose that audio.
                } catch(e:Throwable) {if(!mine.discarded)failure=try {describe(SegmentWriter.asFailure(e))} catch(t:Throwable) {"Microphone interrupted; the captured audio has been kept."}}
                finally {
                    running=false
                    if(mine.discarded)writer?.abandon()   // a cancelled take writes nothing more, so the wait for the writer below is short
                    // The microphone and the lease are released as soon as the reader has stopped, before the writer finishes, exactly when they
                    // were when this thread wrote inline: the hardware is no longer used, and other apps (a call, an assistant) or the next take
                    // should not wait for the disk. After this line nothing below touches a field the next take shares.
                    runCatching {capture.stop()};runCatching {capture.release()};recorder=null;giveBack()
                }
                val tail=writer
                /** A cancelled take: nothing more is written, what was handed over is wiped, and the take is deleted. */
                fun dropTake() {tail?.abandon();runCatching {tail?.finish()};tail?.unsaved?.forEach {it.fill(0)};wipeSegment()
                    // A take that cannot be deleted is marked, so nothing sends it and the start sweep finishes the delete.
                    runCatching {deleteRecording(store,sessionId)}.onFailure {runCatching {store.modify(sessionId) {it.copy(status=VoiceRecording.DISCARDED)}}}}
                if(mine.discarded) {dropTake();return@Thread}
                try {
                    // Wait for every queued segment before the status is written. A write that failed left its segment and the later ones in
                    // order in unsaved: store them now (the microphone is free), so nothing that was read is lost without a message.
                    tail?.finish()
                    // Stop and then Cancel while the writes were still going: the cancel wins, as it would have a moment earlier.
                    if(mine.discarded) {dropTake();return@Thread}
                    tail?.error?.let {if(failure==null)failure=describe(it)}
                    // The plain text of a segment that could not be stored is wiped whether or not the retry works.
                    try {for(held in tail?.unsaved.orEmpty())store.append(sessionId,held)} finally {tail?.unsaved?.forEach {it.fill(0)}}
                    flush()
                    // History switched off while the take ran: it is never written as saved, so no sync and no restart can upload it before it is deleted.
                    val dropped=!keep()
                    val completed=store.modify(sessionId) {it.copy(status=if(dropped)VoiceRecording.DISCARDED else if(failure==null)"saved" else "interrupted",message=if(limitHit)MeetingLimits.LIMIT_MESSAGE else failure.orEmpty())}
                    if(completed.frames==0L) {store.delete(sessionId);stored();Problems.discardPrivateCache(store.root,retain);onError(failure ?: "No audio was captured")}
                    else {stored();onComplete(CapturedAudio(recording=completed,store=store,temporary=!retain))}
                } catch(e:Exception) {
                    // Marked while the take is still live work, so a repair cannot turn it into an uploadable one in between.
                    if(!keep())runCatching {store.modify(sessionId) {it.copy(status=VoiceRecording.DISCARDED)}}
                    stored();Problems.discardPrivateCache(store.root,retain);onError(if(Problems.isOutOfSpace(e))Problems.lowStorageSave(retain) else context.getString(R.string.studio_save_failed))}
                } finally {stored();giveBack()}   // backstop only: each is a no-op once done above
            },"babblescribe-microphone"))
        // Throwable: an Error too (no memory for the capture thread) must give back the microphone, the lease and the live mark.
        } catch(e:Throwable) {
            running=false;audio?.release();recorder=null;RecordingLease.release(owner)
            if(marked)LiveWork.unregister(sessionId,LiveKind.TAKE_WRITE)
            // A continue that did not start: the reopened recording goes back to interrupted, so it can be continued or finished.
            reopened?.let {lib->runCatching {lib.modify(sessionId) {it.copy(status="interrupted")}}}
            throw e
        }
    }
    companion object {
        /** About one second of 16 bit mono audio, so a slow moment on the capture thread cannot overflow the phone's buffer; never less than the phone's own minimum. */
        internal fun bufferBytes(minimum:Int,rate:Int)=maxOf(minimum,rate*2)
    }
    override fun stop() {running=false;runCatching {recorder?.stop()}}
    override fun cancel() {val t=current;t.discarded=true;t.writer?.abandon();stop()}
    override fun pause() {paused=true;runCatching {recorder?.stop()}}
    override fun resume() {
        val audio=recorder ?: error("Microphone is unavailable")
        audio.startRecording();check(audio.recordingState==AudioRecord.RECORDSTATE_RECORDING) {"Could not resume the microphone"}
        paused=false
    }
}

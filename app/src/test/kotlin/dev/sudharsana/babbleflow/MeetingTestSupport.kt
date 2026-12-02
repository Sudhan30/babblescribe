package dev.sudharsana.babbleflow

import android.content.Context
import java.io.File
import java.util.UUID
import javax.crypto.KeyGenerator

/** Shared pieces for the meeting recording tests: stores on temporary files, and a microphone that saves what a real capture saves. */
internal object MeetingTestSupport {
    const val RATE = 16000
    fun key() = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    fun cipher(): AesHistoryCipher { val key = key(); return AesHistoryCipher { key } }
    fun library(): VoiceRecordingStore = VoiceRecordingStore(File.createTempFile("meeting-lib", "").apply { delete(); mkdirs(); deleteOnExit() }, cipher())
    fun meetings(c: Context): MeetingStore = MeetingStore(MeetingDatabase(c, "meet-${UUID.randomUUID()}.db"), cipher())
    /** Half a second of audible samples. */
    fun pcm(seconds: Int = 1): ByteArray = ByteArray(RATE * 2 * seconds) { if (it % 2 == 0) 0 else 8 }
    fun record(library: VoiceRecordingStore, id: String, status: String, seconds: Int = 10, rate: Int = RATE): VoiceRecording {
        library.create(id, rate)
        repeat(seconds) { library.append(id, ByteArray(rate * 2) { if (it % 2 == 0) 0 else 8 }) }
        return library.get(id).copy(status = status).also(library::update)
    }
}

/** A microphone for a meeting. [finish] saves a recording the way the real capture thread does, then reports it. */
internal class MeetingMic(private val library: VoiceRecordingStore, private val sessionId: () -> String) : StudioAudioSource {
    var stops = 0; var pauses = 0; var resumes = 0; var cancels = 0; var starts = 0
    var startFailure: Exception? = null
    /** Runs first in [start], before a [startFailure] is thrown: a real capture has already reopened the recording by then. */
    var onStart: (() -> Unit)? = null
    private var complete: ((CapturedAudio) -> Unit)? = null
    private var failed: ((String) -> Unit)? = null
    override fun start(onLevel: (Float, Long) -> Unit, onComplete: (CapturedAudio) -> Unit, onError: (String) -> Unit) {
        starts++
        onStart?.invoke()
        startFailure?.let { throw it }
        complete = onComplete; failed = onError
        // A real capture counts frames from what the recording already holds, so a continued meeting's timer carries on.
        onLevel(.4f, runCatching { library.get(sessionId()).durationMs }.getOrDefault(0L) + 1000)
    }
    override fun stop() { stops++ }
    override fun cancel() { cancels++ }
    override fun pause() { pauses++ }
    override fun resume() { resumes++ }
    fun finish(status: String = "saved", message: String = "", seconds: Int = 10) {
        val id = sessionId()
        val existing = runCatching { library.get(id) }.getOrNull()
        val record = if (existing == null) MeetingTestSupport.record(library, id, status, seconds).copy(message = message).also(library::update)
        else {
            repeat(seconds) { library.append(id, ByteArray(MeetingTestSupport.RATE * 2) { if (it % 2 == 0) 0 else 8 }) }
            library.get(id).copy(status = status, message = message).also(library::update)
        }
        complete!!(CapturedAudio(recording = record, store = library))
    }
    fun fail(message: String) { failed!!(message) }
}

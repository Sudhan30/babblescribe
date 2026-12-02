package dev.sudharsana.babbleflow

import android.app.Service
import android.content.Intent
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.ParcelFileDescriptor
import android.os.Process
import java.io.File
import java.io.InputStream
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Runs one speaker pass over a stream, with a backend made for the pack folder. Free of Android, so the pass can be tested end to end. The pack is
 * hashed against its pins first ([SpeakerPack.verify]), so a file that is not what was pinned never reaches native code.
 */
internal class SpeakerJob(
    private val backend: (File, Int?) -> DiarizerBackend,
    private val verify: (File, () -> Boolean) -> Boolean = { dir, cancelled -> SpeakerPack.verify(dir, SpeakerPack.FILES, cancelled) },
) {
    fun execute(request: SpeakerProtocol.Request, pcm: InputStream, cancelled: () -> Boolean, progress: (Int) -> Unit): SpeakerRun.Result {
        check(verify(request.modelDir, cancelled)) { "The speaker files do not match their pins" }
        if (cancelled()) throw java.util.concurrent.CancellationException("Speaker pass cancelled")
        val made = backend(request.modelDir, request.speakers)
        try { return SpeakerRun.run(pcm, request.totalMs, request.speakers, made, cancelled = cancelled, progress = progress) }
        finally { (made as? AutoCloseable)?.close() }
    }
}

/**
 * The speaker pass, in its own process (`android:process=":speaker"`, not exported). It reads a request from the app, checks it
 * ([SpeakerProtocol.readRun]: the model folder must be the speaker pack inside the app's own models folder), reads the audio from the pipe it was
 * given, hashes the pack, runs [SherpaDiarizer] and answers, echoing the run's token in every reply. One pass at a time, and one pass per
 * process: the process ends shortly after it has answered.
 *
 * What this process is, and is not. It is a separate process, so if the native code ends it, only it ends: the app sees [SpeakerFailure.CRASHED] and
 * the clock in the app ends a hung pass. It is **not** a sandbox: it runs as the app's own user, so it could open the app's files and preferences
 * and has the app's network access ([BabbleFlowApplication] even installs the phone only gate in it). What protects the app from the models is the
 * pinned hashes, checked here before loading, and the path check in [SpeakerProtocol.readRun]; a separate `isolatedProcess` was not adopted (see the
 * pull request: sherpa-onnx takes model file paths, and an isolated process cannot open the app's files).
 */
class SpeakerService : Service() {
    private companion object { const val EXIT_DELAY_MS = 500L }

    /** One pass: its own cancel flag, so a late message or a new pass can never reset another's. */
    private class Job(val token: Int, val reply: Messenger) { val cancelled = AtomicBoolean(false) }

    private val handler = object : Handler(Looper.getMainLooper()) {
        override fun handleMessage(msg: Message) { if (msg.what == SpeakerProtocol.MSG_RUN) run(msg) else super.handleMessage(msg) }
    }
    private val messenger = Messenger(handler)
    /** Set once the app has unbound or the service is going: this instance starts no more passes, whatever message is still queued. */
    @Volatile private var closed = false
    @Volatile private var current: Job? = null
    private var worker: Thread? = null

    override fun onBind(intent: Intent?): IBinder? = messenger.binder
    override fun onUnbind(intent: Intent?): Boolean { shutDown(); return false }   // the app finished with it or went away: stop between windows
    override fun onDestroy() { shutDown(); super.onDestroy() }
    private fun shutDown() { closed = true; current?.cancelled?.set(true) }

    private fun run(msg: Message) {
        val reply = msg.replyTo ?: return
        val data = msg.data.apply { classLoader = ParcelFileDescriptor::class.java.classLoader }
        val token = SpeakerProtocol.tokenOf(data)
        val pcm = runCatching { androidx.core.os.BundleCompat.getParcelable(data, SpeakerProtocol.PCM, ParcelFileDescriptor::class.java) }.getOrNull()
        fun fail() { runCatching { reply.send(Message.obtain(null, SpeakerProtocol.MSG_FAILED).apply { this.data = SpeakerProtocol.failedBundle("failed", token) }) }; runCatching { pcm?.close() } }
        val request = SpeakerProtocol.readRun(data, File(filesDir, "models"))
        if (closed || pcm == null || request == null || token == 0 || worker?.isAlive == true) { fail(); return }
        val job = Job(token, reply).also { current = it }
        runCatching { reply.send(Message.obtain(null, SpeakerProtocol.MSG_STARTED, Process.myPid(), 0).apply { this.data = SpeakerProtocol.replyData(token) }) }
        worker = Thread({
            try {
                val speakerJob = SpeakerJob({ dir, speakers -> SherpaDiarizer(dir, speakers) })
                val result = ParcelFileDescriptor.AutoCloseInputStream(pcm).use { input ->
                    speakerJob.execute(request, input, { job.cancelled.get() }) { p ->
                        runCatching { reply.send(Message.obtain(null, SpeakerProtocol.MSG_PROGRESS, p, 0).apply { this.data = SpeakerProtocol.replyData(token) }) }
                    }
                }
                reply.send(Message.obtain(null, SpeakerProtocol.MSG_RESULT).apply { this.data = SpeakerProtocol.resultBundle(result.turns, result.speakers, token) })
            } catch (_: Throwable) {
                fail()
            } finally {
                // One pass per process. On the phone lab a second pass in the same process hung once in the native model constructor (it never
                // returned, and only the app's clock ended it), so the process ends once its answer is on its way, and the next pass gets a fresh one.
                // The delay lets the reply reach the app before the app learns the process is gone.
                handler.postDelayed({ Process.killProcess(Process.myPid()) }, EXIT_DELAY_MS)
            }
        }, "babblescribe-speaker").apply { start() }
    }
}

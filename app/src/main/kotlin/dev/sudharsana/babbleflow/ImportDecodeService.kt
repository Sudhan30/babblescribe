package dev.sudharsana.babbleflow

import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.ParcelFileDescriptor
import android.os.Process
import androidx.annotation.VisibleForTesting
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * What the app and its `:import` process say to each other over a [Messenger] (design share-audio-in, section 3). The app sends the id of a staged
 * file and the write end of a pipe. The decoded audio comes back through the pipe, so it is never written to disk in plain and Binder never carries
 * megabytes. The reply carries only a result code, the length and whether the file was cut; no text and no name. Every reply echoes the run's token.
 */
internal object ImportDecodeProtocol {
    const val MSG_DECODE = 1       // app to service
    const val MSG_STARTED = 10     // arg1 = the process id, so the app can end it
    const val MSG_RESULT = 11

    const val STAGED_ID = "staged_id"
    const val PCM = "pcm"
    const val TOKEN = "token"
    private const val CODE = "code"
    private const val DURATION_MS = "duration_ms"
    private const val CUT = "cut"

    const val CODE_OK = 0
    const val CODE_NO_AUDIO = 1
    const val CODE_HAS_VIDEO = 2
    const val CODE_FAILED = 3
    const val CODE_STALLED = 4

    fun requestBundle(stagedId: String, token: Int, pcm: ParcelFileDescriptor) = Bundle().apply {
        putString(STAGED_ID, stagedId); putInt(TOKEN, token); putParcelable(PCM, pcm)
    }

    fun tokenOf(data: Bundle?): Int = try { data?.getInt(TOKEN) ?: 0 } catch (_: Exception) { 0 }

    fun replyData(token: Int) = Bundle().apply { putInt(TOKEN, token) }

    fun resultBundle(result: DecodeResult, token: Int) = Bundle().apply {
        putInt(TOKEN, token)
        when (result) {
            is DecodeResult.Ok -> { putInt(CODE, CODE_OK); putLong(DURATION_MS, result.durationMs); putBoolean(CUT, result.cutAt40) }
            DecodeResult.NoAudio -> putInt(CODE, CODE_NO_AUDIO)
            DecodeResult.HasVideo -> putInt(CODE, CODE_HAS_VIDEO)
            DecodeResult.Stalled -> putInt(CODE, CODE_STALLED)
            DecodeResult.Failed -> putInt(CODE, CODE_FAILED)
        }
    }

    /** The result as the app reads it. A malformed answer (unknown code, a length outside 0 to 40 minutes) is [DecodeResult.Failed]. */
    fun readResult(data: Bundle): DecodeResult = try {
        when (data.getInt(CODE, -1)) {
            CODE_OK -> data.getLong(DURATION_MS).let { if (it in 0..DecodeLimits.MAX_DECODED_MS) DecodeResult.Ok(it, data.getBoolean(CUT)) else DecodeResult.Failed }
            CODE_NO_AUDIO -> DecodeResult.NoAudio
            CODE_HAS_VIDEO -> DecodeResult.HasVideo
            CODE_STALLED -> DecodeResult.Stalled
            else -> DecodeResult.Failed
        }
    } catch (_: Exception) { DecodeResult.Failed }
}

/** Replaceable pieces of the service, so a test needs neither the platform codecs nor the Keystore. */
internal object ImportDecodeHooks {
    @VisibleForTesting @Volatile internal var decoder: () -> AudioImportDecoder = { platformAudioImportDecoder() }
    @VisibleForTesting @Volatile internal var staging: (Context) -> ImportStaging = { ImportStaging.android(it) }
    @VisibleForTesting internal fun reset() { decoder = { platformAudioImportDecoder() }; staging = { ImportStaging.android(it) } }
}

/**
 * Decodes one staged shared file, in its own process (`android:process=":import"`, not exported). It reads a request ([ImportDecodeProtocol.MSG_DECODE]),
 * opens the staged file by id, runs the decoder and writes 16 kHz mono PCM into the pipe it was given, then answers with the run's token.
 * One decode per process: the app ends it as soon as it has the answer and waits for that before it starts another, so the platform's codecs and
 * anything a bad file left in them go with it. The process also ends itself shortly after it answered, in case the app could not.
 *
 * What this process is, and is not. It is a separate process, so a malformed file that crashes or hangs the platform's parser costs one failed job
 * and never the app or the keyboard. It is **not** a sandbox: it runs as the app's own user (the same statement holds for the `:speaker` process),
 * so it can open the app's files and the Keystore key that opens the staged file. What protects the app is the app side: it checks every reply and
 * bounds what it reads from the pipe, and it ends this process when it is silent.
 */
class ImportDecodeService : Service() {
    private companion object { const val EXIT_DELAY_MS = 500L }

    private val handler = object : Handler(Looper.getMainLooper()) {
        override fun handleMessage(msg: Message) { if (msg.what == ImportDecodeProtocol.MSG_DECODE) run(msg) else super.handleMessage(msg) }
    }
    private val messenger = Messenger(handler)
    @Volatile private var closed = false
    private val cancelled = AtomicBoolean(false)
    private var worker: Thread? = null

    override fun onBind(intent: Intent?): IBinder? = messenger.binder
    override fun onUnbind(intent: Intent?): Boolean { shutDown(); return false }
    override fun onDestroy() { shutDown(); super.onDestroy() }
    private fun shutDown() { closed = true; cancelled.set(true) }

    private fun run(msg: Message) {
        val reply = msg.replyTo ?: return
        val data = msg.data.apply { classLoader = ParcelFileDescriptor::class.java.classLoader }
        val token = ImportDecodeProtocol.tokenOf(data)
        val pcm = runCatching { androidx.core.os.BundleCompat.getParcelable(data, ImportDecodeProtocol.PCM, ParcelFileDescriptor::class.java) }.getOrNull()
        val id = runCatching { data.getString(ImportDecodeProtocol.STAGED_ID) }.getOrNull()
        fun fail() {
            runCatching { pcm?.close() }
            runCatching { reply.send(Message.obtain(null, ImportDecodeProtocol.MSG_RESULT).apply { this.data = ImportDecodeProtocol.resultBundle(DecodeResult.Failed, token) }) }
        }
        if (closed || pcm == null || id == null || token == 0 || worker?.isAlive == true) { fail(); return }
        runCatching { reply.send(Message.obtain(null, ImportDecodeProtocol.MSG_STARTED, Process.myPid(), 0).apply { this.data = ImportDecodeProtocol.replyData(token) }) }
        worker = Thread({
            var result: DecodeResult = DecodeResult.Failed
            try {
                val staged = ImportDecodeHooks.staging(applicationContext).open(id)
                try {
                    ParcelFileDescriptor.AutoCloseOutputStream(pcm).use { out ->
                        result = ImportDecodeHooks.decoder().decode(staged, { bytes, length -> out.write(bytes, 0, length) }, DecodeLimits(cancelled = { cancelled.get() }))
                    }
                } finally { staged.close() }
            } catch (_: Throwable) {
                result = DecodeResult.Failed
                runCatching { pcm.close() }
            } finally {
                // The pipe is closed (the reader sees the end) before the answer is sent.
                runCatching { reply.send(Message.obtain(null, ImportDecodeProtocol.MSG_RESULT).apply { this.data = ImportDecodeProtocol.resultBundle(result, token) }) }
                handler.postDelayed({ Process.killProcess(Process.myPid()) }, EXIT_DELAY_MS)
            }
        }, "babblescribe-import-decode").apply { start() }
    }
}

// ---- The app side --------------------------------------------------------------------------------------------------------------------------------

internal interface ImportDecodeListener {
    fun started(pid: Int)
    fun result(data: Bundle)
    /** The service went away: a dead binder, a crash, or a bind that did not connect. */
    fun died()
}

internal interface ImportDecodeSession {
    fun kill()
    fun close()
    /** True when the request has already gone to the process. When it has not, this makes sure it never goes. */
    fun handedOver(): Boolean
}

internal interface ImportDecodeConnector {
    fun open(stagedId: String, token: Int, pcm: ParcelFileDescriptor, listener: ImportDecodeListener): ImportDecodeSession
}

/** Binds [ImportDecodeService] and speaks [ImportDecodeProtocol]. The pipe's write end goes to the service exactly once and is closed here after, so the reader sees the end when the service closes its copy. */
internal class ServiceImportDecodeConnector(context: Context) : ImportDecodeConnector {
    private val app = context.applicationContext

    override fun open(stagedId: String, token: Int, pcm: ParcelFileDescriptor, listener: ImportDecodeListener): ImportDecodeSession {
        // Where the request stands: not yet sent, sent to the process, or held back for good.
        val request = java.util.concurrent.atomic.AtomicInteger(REQUEST_OPEN)
        val pid = java.util.concurrent.atomic.AtomicInteger()
        val messenger = Messenger(Handler(Looper.getMainLooper()) { m ->
            if (ImportDecodeProtocol.tokenOf(m.data) == token) when (m.what) {
                ImportDecodeProtocol.MSG_STARTED -> { pid.set(m.arg1); listener.started(m.arg1) }
                ImportDecodeProtocol.MSG_RESULT -> listener.result(m.data)
            }
            true
        })
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                if (!request.compareAndSet(REQUEST_OPEN, REQUEST_SENT)) return   // a restarted service connects again; its pipe is long closed
                try {
                    Messenger(binder).send(Message.obtain(null, ImportDecodeProtocol.MSG_DECODE).apply { data = ImportDecodeProtocol.requestBundle(stagedId, token, pcm); replyTo = messenger })
                } catch (_: Exception) { listener.died() } finally { runCatching { pcm.close() } }
            }
            override fun onServiceDisconnected(name: ComponentName) { listener.died() }
            override fun onBindingDied(name: ComponentName) { listener.died() }
            override fun onNullBinding(name: ComponentName) { listener.died() }
        }
        if (!app.bindService(Intent(app, ImportDecodeService::class.java), connection, Context.BIND_AUTO_CREATE)) {
            runCatching { pcm.close() }
            throw IllegalStateException("The import process could not be started")
        }
        fun handOver(): Boolean {
            if (request.compareAndSet(REQUEST_OPEN, REQUEST_WITHHELD)) runCatching { pcm.close() }
            return request.get() == REQUEST_SENT
        }
        return object : ImportDecodeSession {
            override fun kill() { pid.get().takeIf { it > 0 }?.let { Process.killProcess(it) } }
            override fun handedOver(): Boolean = handOver()
            override fun close() { runCatching { app.unbindService(connection) }; handOver() }
        }
    }

    private companion object { const val REQUEST_OPEN = 0; const val REQUEST_SENT = 1; const val REQUEST_WITHHELD = 2 }
}

/** The two ends of the audio pipe: [input] stays here, [handOver] goes to the service. */
internal class PcmPipe(val input: java.io.InputStream, val handOver: ParcelFileDescriptor)

/**
 * Decodes one staged file into a recording being staged, from the app process. Blocking: call it off the main thread. What it guarantees:
 * a dead binder or any trouble starting is [DecodeResult.Failed]; no output for [DecodeLimits.STALL_MS] plus [graceMs] ends the `:import` process and is
 * [DecodeResult.Stalled]; it never reads more than 40 minutes of audio from the pipe, whatever the process says; the reply must carry this run's token.
 * It returns only after the process it used is gone (waiting at most [exitWaitMs]), so the next decode cannot reach a process that is about to die.
 */
internal class ImportDecodeClient(
    private val connector: ImportDecodeConnector,
    private val graceMs: Long = 5_000,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
    private val token: () -> Int = { java.util.Random().nextInt(Int.MAX_VALUE - 1) + 1 },
    private val maxPcmBytes: Long = MAX_PCM_BYTES,
    private val answerWaitMs: Long = ANSWER_WAIT_MS,
    private val deadlineMs: Long = DEADLINE_MS,
    private val exitWaitMs: Long = EXIT_WAIT_MS,
    private val newPipe: () -> PcmPipe = { ParcelFileDescriptor.createPipe().let { PcmPipe(ParcelFileDescriptor.AutoCloseInputStream(it[0]), it[1]) } },
) {
    fun decode(stagedId: String, target: ImportRecordingStaging, cancelled: () -> Boolean = { false }): DecodeResult {
        val pipe = try { newPipe() } catch (_: IOException) { return DecodeResult.Failed }
        val run = token()
        val answer = AtomicReference<DecodeResult?>(null)
        val answered = CountDownLatch(1)
        val progressAt = AtomicLong(clock())
        val startedAt = clock()
        val timedOut = AtomicBoolean(false)
        val started = AtomicBoolean(false)
        val gone = CountDownLatch(1)
        val heard = CountDownLatch(1)   // anything at all from the process or about it
        val listener = object : ImportDecodeListener {
            override fun started(pid: Int) { started.set(true); heard.countDown() }
            override fun result(data: Bundle) { answer.compareAndSet(null, ImportDecodeProtocol.readResult(data)); answered.countDown(); heard.countDown() }
            override fun died() { answer.compareAndSet(null, DecodeResult.Failed); answered.countDown(); heard.countDown(); gone.countDown() }
        }
        val session = try { connector.open(stagedId, run, pipe.handOver, listener) } catch (_: Exception) { runCatching { pipe.input.close() }; return DecodeResult.Failed }
        val done = AtomicBoolean(false)
        // A request that reached the process will start a decode there, so wait to hear of it: only then can the process be ended.
        fun awaitStart() { if (!started.get() && session.handedOver()) heard.await(exitWaitMs, TimeUnit.MILLISECONDS) }
        fun killIfAlive() { if (started.get() && gone.count > 0) session.kill() }
        // A started process is only killed here: the binding stays until the end of the run, which is how its death is heard. With none started there
        // is nothing to hear, and closing is what closes the pipe's write end.
        fun stop() {
            try { awaitStart() } catch (_: InterruptedException) { return }   // the pipe ended meanwhile: the run finishes it
            killIfAlive()
            if (!started.get()) session.close()
            runCatching { pipe.input.close() }
        }
        val watchdog = Thread({
            while (!done.get()) {
                if (clock() - progressAt.get() > DecodeLimits.STALL_MS + graceMs || clock() - startedAt > deadlineMs) { timedOut.set(true); stop(); return@Thread }
                if (cancelled()) { stop(); return@Thread }
                try { Thread.sleep(250) } catch (_: InterruptedException) { return@Thread }
            }
        }, "babblescribe-import-watchdog").apply { isDaemon = true; start() }
        var oversize = false
        var broken = false
        try {
            pipe.input.use { input ->
                val segment = ByteArray(SEGMENT_BYTES)
                var total = 0L
                while (true) {
                    val n = input.readVoiceBlock(segment)
                    if (n <= 0) break
                    progressAt.set(clock())
                    total += n
                    if (total > maxPcmBytes) { oversize = true; break }
                    val even = n - n % 2
                    if (even > 0) target.append(if (even == SEGMENT_BYTES) segment else segment.copyOf(even))
                    if (n < SEGMENT_BYTES) break
                }
            }
        } catch (_: Exception) { broken = true }
        finally { done.set(true); watchdog.interrupt() }
        val reply = if (timedOut.get()) DecodeResult.Stalled else if (oversize || broken) DecodeResult.Failed else {
            // The pipe has ended; the answer follows within moments. A dead binder answers through [ImportDecodeListener.died].
            answered.await(answerWaitMs, TimeUnit.MILLISECONDS)
            answer.get() ?: DecodeResult.Failed
        }
        // The answer is in hand, so the process has nothing left to do. It is ended now, and seen to end, before the next run may bind.
        awaitStart()
        killIfAlive()
        if (started.get()) gone.await(exitWaitMs, TimeUnit.MILLISECONDS)
        session.close()
        if (cancelled()) return DecodeResult.Failed
        return when {
            reply !is DecodeResult.Ok -> reply
            target.frames <= 0L -> DecodeResult.NoAudio
            else -> {
                val real = target.frames * 1000 / ImportRecordingStaging.RATE
                // What the process says it decoded must match what arrived, give or take a second.
                if (kotlin.math.abs(reply.durationMs - real) > DURATION_SLACK_MS) DecodeResult.Failed else DecodeResult.Ok(real, reply.cutAt40)
            }
        }
    }

    companion object {
        /** Five seconds of 16 kHz mono 16 bit: one recording segment. */
        internal const val SEGMENT_BYTES = ImportRecordingStaging.RATE * 2 * 5
        /** The most audio the app will take from the pipe: 40 minutes. */
        internal const val MAX_PCM_BYTES = DecodeLimits.MAX_DECODED_MS * ImportRecordingStaging.RATE * 2 / 1000
        private const val ANSWER_WAIT_MS = 3_000L
        /** The longest wait for a killed decode process to be reported gone. */
        private const val EXIT_WAIT_MS = 2_000L
        /** A whole decode longer than this is stopped, however steadily it makes output. */
        internal const val DEADLINE_MS = 10L * 60 * 1000
        private const val DURATION_SLACK_MS = 1_000L
    }
}

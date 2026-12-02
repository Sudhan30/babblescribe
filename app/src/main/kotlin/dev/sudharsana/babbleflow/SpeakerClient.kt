package dev.sudharsana.babbleflow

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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** What one run of the `:speaker` process came to ([SpeakerOutcome] is what an engine answers a flow with). A failure carries a fixed sentence ([SpeakerFailure.text]) and nothing from the speaker process. */
internal sealed interface SpeakerRunOutcome {
    class Done(val turns: List<SpeakerTurn>, val speakers: Int) : SpeakerRunOutcome
    class Failed(val reason: SpeakerFailure) : SpeakerRunOutcome
}

/** Runs one speaker pass. [SpeakerClient] is the real one; a test stands in with one that never leaves the JVM. */
internal fun interface SpeakerRunner {
    suspend fun run(request: SpeakerProtocol.Request, feed: (OutputStream) -> Unit): SpeakerRunOutcome
}

internal interface SpeakerListener {
    fun started(pid: Int)
    fun progress(percent: Int)
    fun result(data: Bundle)
    fun failed()
    /** The speaker process is gone (it crashed, or was ended). */
    fun died()
}

internal interface SpeakerSession {
    /** Ends the speaker process now: native model code may not stop any other way. */
    fun kill()
    fun close()
}

/** Opens the speaker process and sends it the run. [pcm] is the read end of the audio pipe; the connector hands it over and closes its own copy. */
internal interface SpeakerConnector {
    fun open(request: SpeakerProtocol.Request, pcm: ParcelFileDescriptor, listener: SpeakerListener): SpeakerSession
}

/**
 * Runs a speaker pass in the `:speaker` process and waits for it. The app owns the clocks: a pass that does not finish within [deadlineMs] (3 times the
 * audio plus 10 s, never more than [MAX_DEADLINE_MS]), or that sends no sign of life (started or progress) for [noProgressMs], has its process ended and
 * fails with [SpeakerFailure.TIMEOUT]; so does a cancelled one. The audio is written by [feed] to a pipe the process reads, so it is decrypted straight
 * into memory and never into a file. Every run has its own token, which the process echoes, so this run answers only to its own replies.
 */
internal class SpeakerClient(
    private val connector: SpeakerConnector,
    private val pipe: () -> Pair<ParcelFileDescriptor, OutputStream> = ::createPipe,
    private val deadlineMs: (Long) -> Long = ::defaultDeadlineMs,
    private val noProgressMs: Long = NO_PROGRESS_MS,
    private val watchPollMs: Long = 5_000L,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000 },
) : SpeakerRunner {
    override suspend fun run(request: SpeakerProtocol.Request, feed: (OutputStream) -> Unit): SpeakerRunOutcome = run(request, feed, {})

    suspend fun run(request: SpeakerProtocol.Request, feed: (OutputStream) -> Unit, onProgress: (Int) -> Unit): SpeakerRunOutcome {
        if (!SpeakerPack.complete(request.modelDir)) return SpeakerRunOutcome.Failed(SpeakerFailure.MISSING_PACK)
        val outcome = CompletableDeferred<SpeakerRunOutcome>()
        val lastSign = AtomicLong(nowMs())
        val listener = object : SpeakerListener {
            override fun started(pid: Int) { lastSign.set(nowMs()) }
            override fun progress(percent: Int) { lastSign.set(nowMs()); onProgress(percent.coerceIn(0, 100)) }
            override fun result(data: Bundle) {
                val answer = SpeakerProtocol.readResult(data, request.totalMs)
                outcome.complete(if (answer == null) SpeakerRunOutcome.Failed(SpeakerFailure.BAD_ANSWER) else SpeakerRunOutcome.Done(answer.turns, answer.speakers))
            }
            override fun failed() { outcome.complete(SpeakerRunOutcome.Failed(SpeakerFailure.PROCESS_ERROR)) }
            override fun died() { outcome.complete(SpeakerRunOutcome.Failed(SpeakerFailure.CRASHED)) }
        }
        val (read, write) = pipe()
        val session = try {
            connector.open(SpeakerProtocol.Request(request.modelDir, request.totalMs, request.speakers, nextToken()), read, listener)
        } catch (e: RuntimeException) {
            runCatching { read.close() }; runCatching { write.close() }
            return SpeakerRunOutcome.Failed(SpeakerFailure.REFUSED)
        }
        val feeder = Thread({
            // A process that ends takes the pipe with it, which ends this write: that is not an error, the outcome says what happened.
            try { write.use { feed(it) } } catch (_: IOException) { } catch (_: RuntimeException) { }
        }, "babblescribe-speaker-feed").apply { isDaemon = true; start() }
        try {
            return withTimeout(deadlineMs(request.totalMs)) {
                coroutineScope {
                    val watchdog = launch {
                        while (true) {
                            delay(watchPollMs)
                            if (nowMs() - lastSign.get() > noProgressMs) { session.kill(); outcome.complete(SpeakerRunOutcome.Failed(SpeakerFailure.TIMEOUT)); return@launch }
                        }
                    }
                    try { outcome.await() } finally { watchdog.cancel() }
                }
            }
        } catch (_: TimeoutCancellationException) {
            session.kill()
            return SpeakerRunOutcome.Failed(SpeakerFailure.TIMEOUT)
        } catch (e: kotlinx.coroutines.CancellationException) {
            session.kill()
            throw e
        } finally {
            runCatching { write.close() }; runCatching { session.close() }
            feeder.interrupt()
        }
    }

    companion object {
        /** The longest a pass may run, whatever the audio: recordings stop at 4 hours, and a pass that needs longer than this has hung. */
        const val MAX_DEADLINE_MS = 4L * 3_600_000
        /** No started or progress message for this long ends the pass. A window is 15 minutes of audio and a slow phone takes a fraction of that. */
        const val NO_PROGRESS_MS = 20L * 60_000
        /** 3 times the audio plus 10 s, at most [MAX_DEADLINE_MS]. On a phone the diarizer runs at about 0.15 to 0.3 times real time (not measured: DM7). */
        fun defaultDeadlineMs(totalMs: Long): Long = (3 * totalMs + 10_000).coerceIn(10_000L, MAX_DEADLINE_MS)
        private val counter = AtomicInteger((System.nanoTime() and 0xFFFF).toInt())
        /** A fresh, nonzero token for one run. */
        fun nextToken(): Int { var t = counter.incrementAndGet(); if (t == 0) t = counter.incrementAndGet(); return t }
        fun createPipe(): Pair<ParcelFileDescriptor, OutputStream> {
            val ends = ParcelFileDescriptor.createPipe()
            return ends[0] to ParcelFileDescriptor.AutoCloseOutputStream(ends[1])
        }
    }
}

/**
 * Hands the read end of the audio pipe over exactly once. The first of [handOver] and [giveUp] wins: a service that restarts and connects again
 * cannot send a pipe that is already closed (that would throw into the app), and a session closed before it connected closes the pipe itself.
 */
internal class PcmHandoff(private val pcm: ParcelFileDescriptor) {
    private val claimed = AtomicBoolean(false)
    /** Calls [send] with the pipe, once, and closes it after. False when the pipe was already handed over or given up. Whatever [send] throws goes on. */
    fun handOver(send: (ParcelFileDescriptor) -> Unit): Boolean {
        if (!claimed.compareAndSet(false, true)) return false
        try { send(pcm) } finally { runCatching { pcm.close() } }
        return true
    }
    fun giveUp() { if (claimed.compareAndSet(false, true)) runCatching { pcm.close() } }
}

/**
 * The replies of one run. A reply that does not carry this run's [token] is ignored, and the process id is taken only from this run's own
 * `MSG_STARTED`, so [killOwn] can never end a pass that belongs to another session (there is no fallback to finding the process by name).
 */
internal class SpeakerReplies(private val token: Int, private val listener: SpeakerListener) {
    @Volatile var pid = 0
        private set

    fun onMessage(what: Int, arg1: Int, data: Bundle?) {
        if (token == 0 || SpeakerProtocol.tokenOf(data) != token) return
        when (what) {
            SpeakerProtocol.MSG_STARTED -> { pid = arg1; listener.started(arg1) }
            SpeakerProtocol.MSG_PROGRESS -> listener.progress(arg1)
            SpeakerProtocol.MSG_RESULT -> listener.result(data!!)
            SpeakerProtocol.MSG_FAILED -> listener.failed()
        }
    }

    /** Ends this run's process, if it said it started; otherwise nothing is ended (nothing of this run is running). */
    fun killOwn(killer: (Int) -> Unit) { pid.takeIf { it > 0 }?.let(killer) }
}

/** The real connector: binds [SpeakerService] (declared with `android:process=":speaker"`) and speaks [SpeakerProtocol] over a Messenger. */
internal class ServiceSpeakerConnector(context: Context) : SpeakerConnector {
    private val app = context.applicationContext

    override fun open(request: SpeakerProtocol.Request, pcm: ParcelFileDescriptor, listener: SpeakerListener): SpeakerSession {
        val handoff = PcmHandoff(pcm)
        val replies = SpeakerReplies(request.token, listener)
        val messenger = Messenger(Handler(Looper.getMainLooper()) { m -> replies.onMessage(m.what, m.arg1, m.data); true })
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                // Only the first connection sends. A restarted service connects again, and its pipe is long closed.
                try {
                    handoff.handOver { fd ->
                        val message = Message.obtain(null, SpeakerProtocol.MSG_RUN).apply { data = SpeakerProtocol.runBundle(request, fd); replyTo = messenger }
                        Messenger(binder).send(message)
                    }
                } catch (_: Exception) { listener.died() }   // RemoteException, or a RuntimeException from packing the message
            }
            override fun onServiceDisconnected(name: ComponentName) { listener.died() }
            override fun onBindingDied(name: ComponentName) { listener.died() }
            override fun onNullBinding(name: ComponentName) { listener.died() }
        }
        if (!app.bindService(Intent(app, SpeakerService::class.java), connection, Context.BIND_AUTO_CREATE)) {
            handoff.giveUp()
            throw IllegalStateException("The speaker process could not be started")
        }
        return object : SpeakerSession {
            override fun kill() = replies.killOwn { Process.killProcess(it) }
            override fun close() { runCatching { app.unbindService(connection) }; handoff.giveUp() }
        }
    }
}

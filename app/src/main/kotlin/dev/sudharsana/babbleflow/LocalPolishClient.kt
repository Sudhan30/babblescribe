package dev.sudharsana.babbleflow

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume

/**
 * The app side of the `:polish` process (design onphone-polishing section 6): binds [LocalPolishService], sends one section at a time and waits for the
 * answer. A cancelled coroutine sends the service a cancel. If the process dies under a request (its deadline, a native crash, the system) the request
 * ends as [LocalPolishHost.Kind.PROCESS_DIED] and the next call binds a fresh one. No text is kept or logged here.
 *
 * [verified] makes the installed file loadable before the first section: the marker, size, modification time and app version are checked, and the file
 * is hashed again (15 to 30 seconds) if any changed ([LocalModelDownloader.verifyForLoad]). The service itself never hashes.
 */
internal class LocalPolishClient(private val app: Context, private val bindMs: Long = BIND_MS, private val clock: () -> Long = android.os.SystemClock::elapsedRealtime) {
    private val ids = nextIds
    private val pending = ConcurrentHashMap<Int, CompletableDeferred<LocalPolishHost.Result>>()
    private val callMutex = Mutex()
    /** When the last request was answered by the engine ([LocalPolishHost.Kind.OK]), on [clock]; 0 before any. */
    @Volatile private var lastAnsweredAt = 0L

    /** True when the engine answered less than the idle time (minus a margin) ago, so it is probably still loaded in `:polish`. */
    fun probablyWarm(): Boolean = lastAnsweredAt.let { it != 0L && clock() - it < LocalPolishPlan.IDLE_MS - WARM_MARGIN_MS }
    private val replies = Messenger(Handler(Looper.getMainLooper()) { msg ->
        if (msg.what == LocalPolishProtocol.MSG_RESULT) LocalPolishProtocol.result(msg.data)?.let { pending.remove(it.id)?.complete(it) }
        true
    })
    @Volatile private var service: Messenger? = null
    @Volatile private var connection: ServiceConnection? = null
    /** Every connection ever started and not yet unbound: a bind that timed out or failed is still bound until it is unbound. */
    private val open = java.util.Collections.newSetFromMap(ConcurrentHashMap<ServiceConnection, Boolean>())

    /** The installed model, verified for load, or false when it is missing, damaged or being downloaded. Runs off the main thread. */
    suspend fun verified(model: LocalPolishModel, downloader: LocalModelDownloader = LocalModelDownloader(app.filesDir, java.io.File(app.cacheDir, "litertlm"))): Boolean =
        withContext(Dispatchers.IO) { downloader.verifyForLoad(model) }

    /** One section. Never throws for a runtime failure: the kind says what happened, and the caller maps it to a step failure. */
    suspend fun polish(
        modelId: String, system: String, user: String, maxTokens: Int, deadlineMs: Long,
        /**
         * Asked inside the call lock, once before binding and again just before the send. False ends the call with [LocalPolishHost.Kind.CANCELLED] and
         * nothing is sent (the warm-up uses it: a take that ended while it waited must not start the engine). A request already sent is never cancelled by it.
         */
        beforeSend: () -> Boolean = { true },
    ): LocalPolishHost.Result = callMutex.withLock {
        var result = exchange(modelId, system, user, maxTokens, deadlineMs, beforeSend)
        if (result.kind == LocalPolishHost.Kind.SHUTTING_DOWN) {
            // The process was leaving (idle exit or memory trim) when the request arrived. That is not a reason to refuse it: wait until the process is
            // gone, bind a fresh one and ask once more. If that is refused too, it is an ordinary failure of the step, like a process that died.
            awaitProcessGone()
            result = exchange(modelId, system, user, maxTokens, deadlineMs, beforeSend)
            if (result.kind == LocalPolishHost.Kind.SHUTTING_DOWN) result = LocalPolishHost.Result(result.id, LocalPolishHost.Kind.PROCESS_DIED)
        }
        result
    }

    /** Waits until the connection to the leaving process is dropped (its death notice) or [SHUTDOWN_WAIT_MS] passed, then drops it so the next call binds anew. */
    private suspend fun awaitProcessGone() {
        withTimeoutOrNull(SHUTDOWN_WAIT_MS) { while (service != null) delay(25) }
        dropConnection()
    }

    /** One request and its answer, with the call lock held by the caller. */
    private suspend fun exchange(
        modelId: String, system: String, user: String, maxTokens: Int, deadlineMs: Long, beforeSend: () -> Boolean,
    ): LocalPolishHost.Result {
        val id = ids.getAndIncrement()
        // The user switch and the flag, read when the request is made: turning the switch off takes effect on the next request.
        val request = LocalPolishHost.Request(id, modelId, system, user, maxTokens, deadlineMs, SpeedFlags.reusePrompt && SpeedFlags.enabled(app.appPrefs()))
        // A request the service would refuse is answered here at once, without a bind, so it never holds the call lock for a deadline.
        if (deadlineMs !in LocalPolishPlan.MIN_DEADLINE_MS..LocalPolishPlan.MAX_DEADLINE_MS || maxTokens !in 1..LocalPolishPlan.MAX_OUTPUT_TOKENS) return LocalPolishHost.Result(id, LocalPolishHost.Kind.REFUSED)
        // A service that ended its own process (a deadline, an idle exit) may still look bound for a moment: a failed send drops it and binds anew, once.
        var bound: Messenger? = null; var sent = false
        val answer = CompletableDeferred<LocalPolishHost.Result>().also { pending[id] = it }
        return try {
            if (!beforeSend()) return LocalPolishHost.Result(id, LocalPolishHost.Kind.CANCELLED)
            for (attempt in 0..1) {
                bound = withTimeoutOrNull(bindMs) { bind() } ?: break
                if (!beforeSend()) return LocalPolishHost.Result(id, LocalPolishHost.Kind.CANCELLED)
                sent = runCatching { bound.send(Message.obtain(null, LocalPolishProtocol.MSG_POLISH).apply { data = LocalPolishProtocol.request(request); replyTo = replies }) }.isSuccess
                if (sent) break
                dropConnection()
            }
            if (!sent) return LocalPolishHost.Result(id, LocalPolishHost.Kind.PROCESS_DIED)
            // The service ends its own process at the deadline; this is only a backstop for a service that never answers.
            val result = withTimeoutOrNull(deadlineMs + BACKSTOP_MS) { answer.await() } ?: LocalPolishHost.Result(id, LocalPolishHost.Kind.TIMEOUT).also { dropConnection() }
            // A timeout ends the service's process: forget the connection now instead of when the death notice arrives.
            if (result.kind == LocalPolishHost.Kind.TIMEOUT) dropConnection()
            if (result.kind == LocalPolishHost.Kind.OK) lastAnsweredAt = clock().coerceAtLeast(1L)
            result
        } catch (e: CancellationException) {
            runCatching { bound?.send(Message.obtain(null, LocalPolishProtocol.MSG_CANCEL).apply { data = android.os.Bundle().apply { putInt("id", id) } }) }
            // The call lock is held until the service has let go of the cancelled request, so the run that waits next never meets a busy engine. The
            // service ends its own process after a grace time if the engine does not stop, which also ends this wait.
            // Only when something was sent: a run cancelled while it was still binding has nothing in the service to wait for.
            if (sent) withContext(NonCancellable) { withTimeoutOrNull(CANCEL_WAIT_MS) { answer.await() } }
            throw e
        } catch (e: Exception) {
            LocalPolishHost.Result(id, LocalPolishHost.Kind.PROCESS_DIED)
        } finally { pending.remove(id) }
    }

    private suspend fun bind(): Messenger? {
        service?.let { return it }
        return suspendCancellableCoroutine { cont: CancellableContinuation<Messenger?> ->
            val c = object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName, binder: IBinder) { service = Messenger(binder); if (cont.isActive) cont.resume(service) }
                // A death notice of a connection that was already dropped must not end the requests of the process that replaced it.
                override fun onServiceDisconnected(name: ComponentName) { if (connection === this) died() }
                override fun onBindingDied(name: ComponentName) { if (connection === this) died() }
                override fun onNullBinding(name: ComponentName) { if (cont.isActive) cont.resume(null) }
            }
            connection = c
            open += c
            val ok = runCatching { app.bindService(Intent(app, LocalPolishService::class.java), c, Context.BIND_AUTO_CREATE) }.getOrDefault(false)
            // Android wants unbindService even when bindService returned false; a timeout or cancel of the wait unbinds too.
            if (!ok) { unbindOne(c); if (connection === c) connection = null; if (cont.isActive) cont.resume(null) }
            cont.invokeOnCancellation { if (service == null) { unbindOne(c); if (connection === c) connection = null } }
        }
    }

    /** The process ended: every request in flight ends as died, and the next call binds a new process. */
    private fun died() {
        pending.entries.toList().forEach { (id, d) -> if (pending.remove(id, d)) d.complete(LocalPolishHost.Result(id, LocalPolishHost.Kind.PROCESS_DIED)) }
        dropConnection()
    }

    /** Forgets the service and its connection so the next call binds a fresh process. */
    private fun dropConnection() {
        lastAnsweredAt = 0L      // a dropped connection (a timeout, a death, an unbind) means the engine is gone or not trusted to be warm
        service = null
        connection = null
        open.toList().forEach { unbindOne(it) }
    }

    private fun unbindOne(c: ServiceConnection) { if (open.remove(c)) runCatching { app.unbindService(c) } }

    fun unbind() = dropConnection()

    companion object {
        private const val BIND_MS = 10_000L
        private const val BACKSTOP_MS = 5_000L
        /** A leaving process exits within its close grace; this is that plus a margin for the death notice to arrive. */
        private const val SHUTDOWN_WAIT_MS = LocalPolishPlan.CLOSE_GRACE_MS + 2_000L
        /** An answer this close to the idle exit may already have lost the engine, so the warm-up is not skipped for it. */
        private const val WARM_MARGIN_MS = 15_000L
        private const val CANCEL_WAIT_MS = LocalPolishPlan.CANCEL_GRACE_MS + 2_000L
        /**
         * Request ids count up from a random start, shared by every client of the process. A cancel carries only an id, so two runs (Studio, the
         * keyboard, a style sample) must never hold the same one, and a new main process must not meet an id of the old one still running in `:polish`.
         */
        private val nextIds = AtomicInteger(java.util.concurrent.ThreadLocalRandom.current().nextInt(1, 1 shl 24))
        @Volatile private var shared: LocalPolishClient? = null

        /**
         * The one connection of the app. Every cleaner uses it, so runs take turns (the client sends one section at a time and the others wait on its
         * lock) instead of meeting a busy engine, and a cancel can only reach the request of the coroutine that sent it.
         */
        fun shared(context: Context): LocalPolishClient =
            shared ?: synchronized(this) { shared ?: LocalPolishClient(context.applicationContext).also { shared = it } }
    }
}

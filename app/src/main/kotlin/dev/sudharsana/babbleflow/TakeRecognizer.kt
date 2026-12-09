package dev.sudharsana.babbleflow

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import java.security.MessageDigest

/**
 * What makes a loaded recognizer reusable: the model, the language hint and the personal dictionary it was built with (a hash, never the words).
 * Only multilingual Whisper reads the language hint, so for every other model the language part is empty and a change of language keeps the loaded recognizer.
 */
data class RecognizerKey(val model: String, val language: String, val dictionaryHash: String) {
    override fun toString() = "RecognizerKey(model=$model)"
    companion object {
        /** The key [LocalTranscriber.create] would build for these inputs, read from the same preferences it reads. */
        fun of(c: Context, model: String, language: String): RecognizerKey {
            val words = Dictionary.load(c.getSharedPreferences(Prefs.FILE, Context.MODE_PRIVATE))
            val digest = MessageDigest.getInstance("SHA-256").digest(words.joinToString("\n").toByteArray())
            // The archive name is what the key holds, so the catalog entry is looked up from it. An unknown model keeps no language.
            val readsLanguage = ModelDownloader.find(model)?.let { LocalTranscriber.multilingualWhisper(it.architecture, it) } == true
            return RecognizerKey(model, if (readsLanguage) language else "", digest.joinToString("") { "%02x".format(it) })
        }
    }
}

/**
 * Holds at most one loaded recognizer for one take (onphone-speed S2a). [preload] starts the load on a background thread while the user talks;
 * [get] hands back the loaded recognizer, waits for a load of the same key that is still running, or returns null (the caller then loads its own,
 * as before). A [get] for another key releases the held recognizer first, so a second model is never loaded next to it. [close] never runs a native
 * close on the caller's thread (a close waits for a decode, and the caller may be the main thread); [closeNow] does, for a caller that is not.
 * From the first close on, every call is a no-op or null: a recognizer can never outlive its take. The held value is opaque here.
 *
 * All holders share one load thread, so quick start and cancel cycles never run two native loads at once, and a load queued for a take that has
 * already ended is skipped without calling the loader.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TakeRecognizer(private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + LOAD_THREAD)) {
    private val lock = Any()
    private var key: RecognizerKey? = null
    private var load: Deferred<AutoCloseable?>? = null
    private var loaded: AutoCloseable? = null
    private var closed = false
    /** The core count the preloaded recognizer was loaded with, for the facts of a piece that uses it. */
    @Volatile var threads = LocalTranscriber.DEFAULT_THREADS
        private set
    /** This holder has added one to [alive] and not yet given it back. Under [lock]. */
    private var counted = false

    /** Completes once this holder has ended and every model it ever started has been closed (or never loaded): nothing of this take is in memory or loading. */
    private val gone = kotlinx.coroutines.CompletableDeferred<Unit>()

    private fun releaseCount() = synchronized(lock) { if (counted) { counted = false; alive.decrementAndGet() }; settle() }

    /** Under [lock]. */
    private fun settle() { if (closed && !counted) gone.complete(Unit) }

    /** True when this take has ended and nothing of it is loading or loaded any more. */
    val isReleased: Boolean get() = gone.isCompleted

    /**
     * Runs [block] once this take has ended and its model is gone, at once when that is already so. A take closed while its load was still running is
     * released only when that load finishes and its result is closed, so this is what keeps a lock honest for as long as a model can be in memory.
     * [block] runs on the thread that finishes the release, and must not block.
     */
    fun onReleased(block: () -> Unit) { gone.invokeOnCompletion { block() } }

    /** Waits until [isReleased]. Cancellable: the caller can stop waiting without stopping the load, which closes its own result when it ends. */
    suspend fun awaitReleased() { gone.await() }

    /**
     * Starts the one load of this take. A second call, or a call after [close], does nothing: one load per take. The load counts in [alive] from
     * here until the recognizer has been closed (or the load failed or was skipped), so [alive] above zero means a model is, or is about to be, in memory.
     */
    fun preload(key: RecognizerKey, threads: Int = LocalTranscriber.DEFAULT_THREADS, loader: () -> AutoCloseable?) {
        synchronized(lock) {
            if (closed || this.key != null) return
            this.key = key
            this.threads = threads
            counted = true; alive.incrementAndGet()
            load = try {
                scope.async {
                    // The take may have ended while this waited its turn: then there is nothing to load.
                    if (synchronized(lock) { closed }) { releaseCount(); return@async null }
                    // A failed load is not an error here: the piece will load its own and report the failure the way it always did.
                    val result = try { loader() } catch (_: Throwable) { null }
                    if (result == null) { releaseCount(); return@async null }
                    val keep = synchronized(lock) { if (closed) false else { loaded = result; true } }
                    if (keep) result else { try { result.close() } catch (_: Throwable) {}; releaseCount(); null }
                }
            } catch (t: Throwable) { counted = false; alive.decrementAndGet(); throw t }
        }
    }

    /**
     * The recognizer for [key], waiting for a running load of the same key. Null for no load, a failed load or a closed take. For another key it
     * waits for a running load, closes the held recognizer (so the caller's own load is the only model in memory) and returns null. Call it from a
     * background thread: it may wait.
     */
    suspend fun get(key: RecognizerKey): AutoCloseable? {
        val (pending, mismatch) = synchronized(lock) { if (closed || this.key == null) return null else load to (this.key != key) }
        pending?.await()
        if (mismatch) { closeNow(); return null }
        return synchronized(lock) { if (closed) null else loaded }
    }

    /**
     * Returns when the load of this take has finished (loaded, failed or skipped), at once when there is none, and says whether this take now holds a
     * loaded model. Never throws.
     */
    suspend fun awaitLoaded(): Boolean {
        val pending = synchronized(lock) { load } ?: return false
        try { pending.await() } catch (c: kotlinx.coroutines.CancellationException) { throw c } catch (_: Throwable) {}
        return synchronized(lock) { loaded != null && !closed }
    }

    /** True once a load was started and the take has not ended. */
    val started: Boolean get() = synchronized(lock) { key != null && !closed }

    /** The model of the load this take started, or null. */
    val model: String? get() = synchronized(lock) { key?.model }

    /** The key of the load this take started, or null when none was started or the take has ended. */
    val heldKey: RecognizerKey? get() = synchronized(lock) { if (closed) null else key }

    private fun markClosed(): AutoCloseable? = synchronized(lock) {
        if (closed) return null
        closed = true
        loaded.also { loaded = null; settle() }
    }

    /**
     * Ends the take's hold from any thread: a loaded recognizer closes on a background thread, a running load closes its own result when it finishes.
     * The count in [alive] goes down only after the native close has returned.
     */
    fun close() {
        val toClose = markClosed() ?: return
        CLOSER.launch { try { toClose.close() } catch (_: Throwable) {} finally { releaseCount() } }
    }

    /** Like [close] but the native close happens before this returns. Only for a thread that may wait for a decode (not the main thread). */
    fun closeNow() {
        val toClose = markClosed() ?: return
        try { toClose.close() } catch (_: Throwable) {} finally { releaseCount() }
    }

    companion object {
        /** One thread for every preload load in the process. */
        internal val LOAD_THREAD = Dispatchers.IO.limitedParallelism(1)
        private val CLOSER = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        /**
         * Speech recognizers in this process that are loading, loaded or closing: the take holders' (from [preload] until their native close returns) and
         * the own ones [PhoneEngine] loads. A new take preloads only while this is 0, so a preload never queues behind another take's load and never
         * puts a second model in memory next to one that is still closing.
         */
        internal val alive = java.util.concurrent.atomic.AtomicInteger()
        /** Counts an own load of [PhoneEngine]: up while it loads (and on success), back down at once if it fails or returns nothing. */
        internal fun <T : AutoCloseable> countedLoad(load: () -> T?): T? {
            alive.incrementAndGet()
            val result = try { load() } catch (t: Throwable) { alive.decrementAndGet(); throw t }
            if (result == null) alive.decrementAndGet()
            return result
        }
        /** Gives back the count of an own recognizer, after its native close returned. */
        internal fun releaseOwn() { alive.decrementAndGet() }
    }
}

/** Decides whether a take may start loading the speech model before Stop (onphone-speed, Privacy and safety rules). */
internal object SpeechPreload {
    /**
     * True when any step that can run this take is This phone, not only the first: a later phone step loads its model at Stop when the steps before it
     * fail (a server offline) or are switched off during the take, so a polishing warm-up must not be loading then.
     */
    fun anyEligiblePhone(route: StudioRoute, phoneOnly: Boolean): Boolean {
        if (route.steps.isEmpty()) return route.local
        return (route.run?.sticky ?: 0).let { from ->
            route.steps.drop(from).any { StepFilters.skip(it, route, route.languages, phoneOnly) == null && it.engine is PhoneEngine }
        }
    }

    /**
     * The model of the first step that can run this take, when that step is This phone, else null. The filters are [StepFilters], the ones
     * [FlowExecutor] applies before it sends any audio, so a cloud or server step that would be tried first never lets a model load early. A hand
     * built route with no steps runs as one step from the route's own fields.
     */
    fun phoneModel(route: StudioRoute, phoneOnly: Boolean): String? {
        if (route.steps.isEmpty()) return if (route.local) route.model else null
        for (index in (route.run?.sticky ?: 0) until route.steps.size) {
            val step = route.steps[index]
            if (StepFilters.skip(step, route, route.languages, phoneOnly) != null) continue
            return (step.engine as? PhoneEngine)?.model
        }
        return null
    }
}

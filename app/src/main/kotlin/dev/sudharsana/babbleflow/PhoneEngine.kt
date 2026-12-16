package dev.sudharsana.babbleflow

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

/** Runs the downloaded on-phone model. Audio never leaves the device. */
class PhoneEngine(
    private val c: Context, internal val model: String,
    /** The core count for one own load, read once per load. A test passes a fixed one. */
    private val threadsFor: () -> Int = { SpeechThreads.forLoad(c) },
    /** Loads this engine's own recognizer with the given core count. A test passes a fake. Last, so a trailing lambda is this. */
    private val create: (String, String, Int) -> SpeechTranscriber? = { m, l, t -> LocalTranscriber.create(c, m, l, t) },
) : SpeechEngine {
    override val caps = EngineCaps(
        maxSeconds = null, maxBytes = null, vocabulary = false, forcedLanguage = true,
        languages = null, network = EngineNetwork.NONE,
        // Transducer and CTC models (Parakeet) report token times; Whisper and Moonshine report none, and then the answer is text only.
        wordTimes = true,
    )

    override suspend fun transcribe(req: SpeechRequest, deadline: StepDeadline): SpeechOutcome = withContext(Dispatchers.IO) {
        // A flipped recording asks multilingual Whisper to detect the language ("" is auto), decided here from this step's own model, so a phone step that
        // runs after a failed server or cloud step is treated the same. The recognizer key and the load use the same value; other models keep the language.
        val language = if (req.flipped && multilingualWhisperModel(model)) "" else req.languages.singleOrNull().orEmpty()
        // Dispatchers.IO does not interrupt a blocking decode when the take is cancelled, so the decode polls the job between its steps.
        val job = kotlin.coroutines.coroutineContext[kotlinx.coroutines.Job]
        val started = System.nanoTime()
        // The take's recognizer, when it was preloaded for this model, language and dictionary: it may still be loading, and then this waits for it.
        // It belongs to the take, so it is never closed here. Anything else loads and closes its own, as before.
        // When the take holds another model, language or dictionary, the holder releases it first, so only this piece's own model is in memory.
        val shared = req.recognizer?.get(RecognizerKey.of(c, model, language)) as? SpeechTranscriber
        val threads = if (shared != null) (req.recognizer?.threads ?: LocalTranscriber.DEFAULT_THREADS) else threadsFor()
        // A load that ran out of memory or could not start the native library says so; null is the one case of missing or unreadable files.
        var loadFailure = ModelLoadFailure.FILES
        val own = if (shared != null) null else try {
            TakeRecognizer.countedLoad { create(model, language, threads) }
        } catch (e: ModelLoadException) { loadFailure = e.reason; null }
        catch (_: OutOfMemoryError) { loadFailure = ModelLoadFailure.MEMORY; null }
        val engine = shared ?: own
            ?: return@withContext SpeechOutcome.Failed(
                FailureKind.SERVER_ERROR, Delivery.NOT_SENT,
                note = when (loadFailure) {
                    ModelLoadFailure.MEMORY -> NOT_ENOUGH_MEMORY
                    ModelLoadFailure.FILES -> COULD_NOT_LOAD
                    // A stored key a meeting pass keeps (UserText maps it), so no sentence of its own: the dictation screen shows the generic speech failure.
                    ModelLoadFailure.RUNTIME -> RecordingMessages.TRANSCRIPTION_FAILED_KEPT
                },
                loadFailure = loadFailure,
            )
        // Nothing may sit between a counted load and this try: a line that threw there would leak the alive count and quietly turn preloading off.
        try {
            // [loadMs] is what this piece waited for the model (the wait for a preload still running, or its own load). Warm means the take's recognizer was used.
            val facts = EngineFacts(((System.nanoTime() - started) / 1_000_000).coerceAtLeast(0), warm = shared != null, threads = threads)
            val result = engine.transcribeDetailed(StudioPcm.samples(req.pcm), wantTimes = req.wantTimes, language = language, cancelled = { job?.isActive == false })
            outcome(result, req.wantTimes, req.pcm.size / 32L, facts)
        } finally {
            own?.let { try { it.close() } finally { TakeRecognizer.releaseOwn() } }
        }
    }

    /**
     * One loaded model held across many pieces until [close] (a shared file's job, design share-audio-in section 5). The model loads once, in the
     * background, when the session opens, and every piece of the job passes [recognizer] in its [SpeechRequest], so [transcribe] finds it already loaded
     * and never loads its own. A partial wake lock is held from the open to the close, so the screen can be off while the phone model runs, and released
     * with the model whichever way the session ends. [close] is safe to call more than once and from any exit path; it waits for a decode in progress,
     * so call it off the main thread.
     */
    class Session internal constructor(
        val model: String, val language: String, key: RecognizerKey, threads: Int,
        private val wake: WakeLockPort, loader: () -> AutoCloseable?, holder: TakeRecognizer = TakeRecognizer(),
    ) : AutoCloseable {
        /** Pass this in every piece's request so the loaded model is used. */
        val recognizer: TakeRecognizer = holder
        private val closed = AtomicBoolean(false)

        init {
            wake.acquire()
            try { holder.preload(key, threads, loader) } catch (t: Throwable) { wake.release(); throw t }
        }

        val isClosed: Boolean get() = closed.get()

        /**
         * Ends the session. The model closes before this returns when it is loaded. When its load is still running (a cancel that landed during the load)
         * this does not wait for it: the load closes its own result when it ends. The wake lock is then kept until that has happened, so the CPU stays
         * awake for as long as a model can be in memory, and [awaitClosedModels] lets the next speaker step wait for it.
         */
        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            try { recognizer.closeNow() } finally {
                if (!recognizer.isReleased) { late.add(recognizer); recognizer.onReleased { late.remove(recognizer) } }
                recognizer.onReleased { wake.release() }
            }
        }

        companion object {
            /** Holders of closed sessions whose model is still loading or closing. */
            private val late: MutableSet<TakeRecognizer> = java.util.concurrent.ConcurrentHashMap.newKeySet()

            /** The longest the next speaker step waits for a model of an ended pass. A native load takes seconds; this is a guard against a load that never ends. */
            internal const val LATE_WAIT_MS = 120_000L

            /** True while a closed session's model is still loading or being closed. */
            internal fun anyLate(): Boolean = late.isNotEmpty()

            /**
             * Returns when every model of a closed session is out of memory, or after [timeoutMs]. Cancellable, so a Cancel is answered at once. Call it
             * before a model of another kind loads, so the speaker model and a speech model of an ended pass are never in memory together.
             */
            internal suspend fun awaitClosedModels(timeoutMs: Long = LATE_WAIT_MS) {
                kotlinx.coroutines.withTimeoutOrNull(timeoutMs) { late.toList().forEach { it.awaitReleased() } }
            }
        }
    }

    companion object {
        /**
         * The notes of a failed load. They are stored keys of a meeting pass (its failure line holds the note), so the wording is frozen here and the
         * dictation screen never shows them: it renders [SpeechOutcome.Failed.loadFailure] through string resources.
         */
        internal const val NOT_ENOUGH_MEMORY = "Not enough free memory for this model. Close other apps or pick a smaller model."
        internal const val COULD_NOT_LOAD = "Could not load this model. Try downloading it again."

        /**
         * Opens a [Session] for [model] and the one [language] of the job. The key is the one [transcribe] builds from a request with that single language,
         * so the loaded model is the one the pieces ask for. Returns null when no key can be built (an unknown model).
         */
        internal fun openSession(
            c: Context, model: String, language: String, wake: WakeLockPort = PartialWakeLock(c),
            /** Loads the recognizer for the key with the core count. A test passes a fake. */
            load: (RecognizerKey, Int) -> AutoCloseable? = { key, threads -> LocalTranscriber.create(c, key.model, key.language, threads) },
        ): Session? {
            val key = runCatching { RecognizerKey.of(c, model, language) }.getOrNull() ?: return null
            val threads = runCatching { SpeechThreads.forLoad(c) }.getOrDefault(LocalTranscriber.DEFAULT_THREADS)
            return Session(model, language, key, threads, wake, { load(key, threads) })
        }

        /** Whether the catalog model [archive] is multilingual Whisper, the only kind whose recognizer reads the language. */
        internal fun multilingualWhisperModel(archive: String): Boolean = ModelDownloader.find(archive)?.let { LocalTranscriber.multilingualWhisper(it.architecture, it) } == true


        /**
         * What a recognition becomes. Words come only when [wantTimes] is set (a meeting's pass), and only when the tokens spell the text;
         * a dictation outcome is the text and language, exactly as it always was.
         */
        internal fun outcome(result: LocalTranscriber.Recognition, wantTimes: Boolean, chunkMs: Long, engine: EngineFacts? = null): SpeechOutcome =
            if (result.text.isBlank()) SpeechOutcome.Failed(FailureKind.EMPTY, Delivery.NOT_SENT, note = "")
            else SpeechOutcome.Text(
                result.text, result.language,
                words = if (wantTimes) TokenWords.group(result.tokens, result.startsSec, result.durationsSec, result.text, chunkMs) else null,
                engine = engine,
            )
    }
}

/** A partial wake lock, held only while a [PhoneEngine.Session] is open. */
internal interface WakeLockPort {
    fun acquire()
    fun release()
}

/** The real [WakeLockPort]: `PARTIAL_WAKE_LOCK`, not reference counted, with a time limit as a safety net. [release] may be called any number of times. */
internal class PartialWakeLock(private val context: Context, private val tag: String = SHARE_IMPORT_TAG, private val timeoutMs: Long = TIMEOUT_MS) : WakeLockPort {
    private var lock: android.os.PowerManager.WakeLock? = null
    @Synchronized override fun acquire() {
        if (lock != null) return
        val manager = context.getSystemService(android.os.PowerManager::class.java) ?: return
        lock = manager.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, tag).apply {
            setReferenceCounted(false)
            acquire(timeoutMs)
        }
    }
    @Synchronized override fun release() {
        lock?.let { if (it.isHeld) it.release() }
        lock = null
    }
    companion object {
        /** The tag a shared file's job has always used; the default, so that caller is unchanged. */
        const val SHARE_IMPORT_TAG = "babblescribe:share-import"
        /** The tag of the lock the meeting pass service holds for a whole pass. */
        const val MEETING_PASS_TAG = "babblescribe:meeting-pass"
        /** The tag of the lock that lives with the phone model a meeting pass holds loaded. */
        const val MEETING_MODEL_TAG = "babblescribe:meeting-pass-model"
        /** A 40 minute file on a slow phone model, with room to spare. */
        const val TIMEOUT_MS = 3L * 60 * 60 * 1000
        /**
         * The cap of the meeting pass locks: Android's own limit for a data sync service (6 hours), which ends the service through onTimeout. A meeting is up to
         * 4 hours long, and the speaker step plus the speech parts on a slow phone can run past [TIMEOUT_MS]; a lock that expired earlier would let the CPU sleep mid pass.
         */
        const val MEETING_TIMEOUT_MS = 6L * 60 * 60 * 1000
    }
}

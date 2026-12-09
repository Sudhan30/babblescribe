package dev.sudharsana.babbleflow

import android.util.Log
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import java.io.File

/** What [BlockFeeder] needs from one streaming decode. [NemotronTranscriber] binds it to a sherpa stream; a test passes a fake, so no native library is needed. */
internal interface StreamSession {
    /** Gives the recognizer [samples] recorded at [rate] Hz. */
    fun accept(samples: FloatArray, rate: Int)
    /** Says no more audio is coming. */
    fun finish()
    /** Decodes every chunk the recognizer has enough audio for. */
    fun decodeReady()
    /** The text so far (the whole text once [finish] and a last [decodeReady] have run). */
    fun text(): String
}

/**
 * Feeds a finished recording to a streaming recognizer the way a live stream would deliver it: blocks of 0.2 s, each followed by a decode of what is
 * ready, then [TAIL_SECONDS] of silence and the end of input. A streaming model decodes whole chunks (1.12 s for Nemotron), so without the silence the
 * words of the last partial chunk would never be written.
 */
internal object BlockFeeder {
    const val BLOCK_SECONDS = 0.2
    const val TAIL_SECONDS = 2

    /** The text of [samples] (at [rate] Hz) after the last chunk, trimmed. An empty recording still gets the silence and the end of input. */
    fun feed(samples: FloatArray, rate: Int, session: StreamSession, cancelled: () -> Boolean = { false }): String {
        require(rate > 0) { "rate must be positive" }
        // Checked before every block (about 0.2 s of audio, a few milliseconds of work), so a model change or a cancelled take stops a long recording soon.
        fun check() { if (cancelled()) throw IllegalStateException("Model changed. Please dictate again.") }
        val block = (rate * BLOCK_SECONDS).toInt().coerceAtLeast(1)
        var at = 0
        while (at < samples.size) {
            check()
            val end = minOf(at + block, samples.size)
            session.accept(samples.copyOfRange(at, end), rate)
            session.decodeReady()
            at = end
        }
        var silence = rate * TAIL_SECONDS
        while (silence > 0) {
            check()
            val n = minOf(block, silence)
            session.accept(FloatArray(n), rate)
            session.decodeReady()
            silence -= n
        }
        check()
        session.finish()
        session.decodeReady()
        return session.text().trim()
    }
}

/**
 * On phone transcription with NVIDIA Nemotron 3.5 ASR streaming through sherpa-onnx's online recognizer (the offline recognizer cannot run it). It is
 * built only for a model folder whose catalog entry is [ModelArchitecture.NEMOTRON_STREAMING] ([LocalTranscriber.create] decides). It transcribes a
 * finished recording, not live audio: the audio is replayed in blocks ([BlockFeeder]). One stream per recording, with the take's language set as a stream option.
 */
class NemotronTranscriber private constructor(
    private val recognizer: OnlineRecognizer,
    private val model: Model?,
) : SpeechTranscriber {
    private var closed = false
    /** Set at once by [close], without waiting for a running take, so that take stops between blocks instead of decoding on a released recognizer. */
    @Volatile private var closing = false

    override fun close() {
        closing = true
        synchronized(this) { if (!closed) { closed = true; recognizer.release() } }
    }

    /** The language is set on each stream, from the take, so one loaded recognizer serves every language and a preloaded one is not fixed to the first. */
    @Synchronized override fun transcribeDetailed(samples: FloatArray, sampleRate: Int, wantTimes: Boolean, language: String, cancelled: () -> Boolean): LocalTranscriber.Recognition {
        check(!closed) { "Model changed. Please dictate again." }
        val stream = recognizer.createStream("")
        return try {
            stream.setOption("language", languageOption(language, model))
            val stop = { closing || cancelled() }
            LocalTranscriber.Recognition(BlockFeeder.feed(samples, sampleRate, Session(recognizer, stream), stop), null)
        } finally {
            stream.release()
        }
    }

    private class Session(private val recognizer: OnlineRecognizer, private val stream: OnlineStream) : StreamSession {
        override fun accept(samples: FloatArray, rate: Int) = stream.acceptWaveform(samples, rate)
        override fun finish() = stream.inputFinished()
        override fun decodeReady() { while (recognizer.isReady(stream)) recognizer.decode(stream) }
        override fun text(): String = recognizer.getResult(stream).text
    }

    companion object {
        private const val TAG = "NemotronTranscriber"
        /** The stream option that lets the model choose the language itself. */
        const val AUTO = "auto"

        /**
         * The language option for a take. [language] is the app's code ("" when the take has no single language). A code the model was not tuned for
         * would make it write nothing (a wrong forced language gives an empty text), so it falls back to [AUTO], like a blank one.
         */
        internal fun languageOption(language: String, model: Model?): String {
            val code = language.trim().lowercase()
            if (code.isEmpty() || model == null || code !in model.languages) return AUTO
            return STREAM_CODE[code] ?: code
        }

        /**
         * App codes the stream does not take as they are. The model lists Norwegian under "no" too, but that prompt is broken: 20 FLEURS Norwegian
         * Bokmal clips gave 118.7% word errors with "no", 25.1% with "nb" and 25.6% with auto (read off the model's own prompt_dictionary).
         */
        private val STREAM_CODE = mapOf("no" to "nb")

        /** Whether [dir] holds the four files of the model. */
        internal fun filesComplete(dir: File): Boolean = config(dir, DEFAULT_THREADS_FOR_CHECK) != null

        private const val DEFAULT_THREADS_FOR_CHECK = 1

        /** The recognizer config for the model in [dir], or null when a file is missing or empty. No endpoint rule runs: the whole recording is one utterance. */
        internal fun config(dir: File, threads: Int): OnlineRecognizerConfig? {
            require(threads > 0) { "threads must be positive" }
            val path = dir.absolutePath
            val tokens = dir.listFiles()?.firstOrNull { it.isFile && it.length() > 0L && it.name == "tokens.txt" }?.absolutePath ?: return null
            val encoder = LocalTranscriber.findFile(path, "encoder") ?: return null
            val decoder = LocalTranscriber.findFile(path, "decoder") ?: return null
            val joiner = LocalTranscriber.findFile(path, "joiner") ?: return null
            return OnlineRecognizerConfig(
                modelConfig = OnlineModelConfig(transducer = OnlineTransducerModelConfig(encoder, decoder, joiner), tokens = tokens, numThreads = threads),
                enableEndpoint = false,
                decodingMethod = "greedy_search",
            )
        }

        /**
         * Loads the model in [dir] (no language: that is set per take). Returns null when a model file is missing or empty. Throws [ModelLoadException]
         * for any engine refusal with complete files (memory) or a native library that did not start (runtime), as [LocalTranscriber.create] does.
         * [newRecognizer] builds the engine; only a test passes another, so the file check after a failed load can run without the native library.
         */
        fun create(
            dir: File,
            threads: Int,
            newRecognizer: (OnlineRecognizerConfig) -> OnlineRecognizer = { OnlineRecognizer(assetManager = null, config = it) },
        ): NemotronTranscriber? {
            val config = config(dir, threads) ?: run {
                Log.e(TAG, "Nemotron files are incomplete: ${dir.name}")
                return null
            }
            return try {
                val model = MODEL_CATALOG.firstOrNull { it.archive == dir.name }
                val recognizer = newRecognizer(config)
                Log.i(TAG, "Loaded model: ${dir.name}")
                NemotronTranscriber(recognizer, model)
            } catch (t: Throwable) {
                // [security] Throwable: a missing native library throws Errors, which must not escape and crash the service.
                val why = loadFailureOf(t, filesComplete(dir))
                Log.e(TAG, "Failed to load model: ${dir.name}, reason=${why ?: ModelLoadFailure.FILES}, cause=${t.javaClass.simpleName}")
                if (why != null) throw ModelLoadException(why)
                null
            }
        }
    }
}

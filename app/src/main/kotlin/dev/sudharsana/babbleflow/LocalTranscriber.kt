package dev.sudharsana.babbleflow

import android.content.Context
import android.util.Log
import com.k2fsa.sherpa.onnx.*
import java.io.File

class HotwordConfigurationException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * Why the phone's speech model did not load. A reason value, never words: one place ([PhoneEngine] and the screen that shows it) turns it into text,
 * so no exception text, file path or engine note reaches a person or a stored field.
 */
enum class ModelLoadFailure {
    /** The model files are missing, incomplete or unreadable: downloading the model again is the cure. */
    FILES,
    /** The phone ran out of memory while loading. Closing other apps or a smaller model is the cure. */
    MEMORY,
    /** The native speech library could not start. Downloading the model again would not help. */
    RUNTIME,
}

/** [LocalTranscriber.create] threw this for a load that failed for a reason other than missing files. It carries the [reason] only, never a message from the engine. */
class ModelLoadException(val reason: ModelLoadFailure) : RuntimeException(reason.name)

/**
 * Which [ModelLoadFailure] a failed load is, from what was thrown. Null stands for [ModelLoadFailure.FILES] (the caller returns null for it). One place for
 * both transcribers, so the two cannot drift apart. [filesComplete] is the app's own check of the model's files ([LocalTranscriber.modelFilesComplete]).
 *
 * * A Java heap [OutOfMemoryError] is memory.
 * * Any other [Error] (a missing or broken native library: UnsatisfiedLinkError, NoClassDefFoundError) is the runtime.
 * * An [Exception] with files that are missing, empty or unreadable is [ModelLoadFailure.FILES]: the one case where "download it again" can help.
 * * An [Exception] with complete files is memory. The engine reports a failed native allocation as an exception, and a model needs far more memory than
 *   its file size, so nothing about free memory is measured: that read would run after the failed load gave its memory back and send people to download
 *   a complete model again. "Close other apps or pick a smaller model" costs nothing. The one other cause the engine reports through the same exception,
 *   a rejected hotword setup, therefore also reads as memory (it is decided before the hotword branch of [LocalTranscriber.create], on purpose).
 *
 * Not checked on a device: no phone has shown that sherpa-onnx 1.13.8 turns a failed native allocation into a Java exception. If the engine ends the
 * process instead, the memory sentence appears only for a Java heap OutOfMemoryError. A file that is non-empty but corrupt passes [filesComplete] (the
 * download is checked against SHA-256 when it is made), so it also reads as memory.
 */
internal fun loadFailureOf(t: Throwable, filesComplete: Boolean): ModelLoadFailure? = when {
    t is OutOfMemoryError -> ModelLoadFailure.MEMORY
    t is Error -> ModelLoadFailure.RUNTIME
    filesComplete -> ModelLoadFailure.MEMORY
    else -> null
}

/** Local on-device transcription via sherpa-onnx. */
/** What a speech step needs from a loaded recognizer. [LocalTranscriber] is the real one; a test passes a fake, so no native library is needed. */
interface SpeechTranscriber : AutoCloseable {
    /**
     * [language] is the take's single language code, or "" when it has none. Most models ignore it (Whisper takes its language when it is built);
     * Nemotron sets it on each stream, so one loaded recognizer serves every language. [cancelled] says the caller gave up (the take's coroutine was
     * cancelled); a model that decodes in steps (Nemotron) checks it between steps and stops with an IllegalStateException. Others decode in one native call.
     */
    fun transcribeDetailed(samples: FloatArray, sampleRate: Int = 16000, wantTimes: Boolean = false, language: String = "", cancelled: () -> Boolean = { false }): LocalTranscriber.Recognition
}

class LocalTranscriber private constructor(
    private val recognizer: OfflineRecognizer,
    /**
     * Every Whisper model: its decoder keeps only the first 29.5 s of a piece, so [WhisperCap] splits longer pieces before decoding them. Multilingual
     * Whisper also stops at a token cap that cuts long-script takes short, so [WhisperCap] retries and splits those. Any other model is decoded whole.
     */
    private val whisperUse: WhisperCap.Use = WhisperCap.Use.NONE,
) : SpeechTranscriber {

    private var closed = false

    @Synchronized override fun close() {
        if (!closed) { closed = true; recognizer.release() }
    }

    /** [tokens], [startsSec] and [durationsSec] are what the recognizer reported (all empty when the model gives none); [PhoneEngine] turns them into words only when a meeting asks. */
    class Recognition(val text:String,val language:String?,val tokens:List<String> = emptyList(),val startsSec:FloatArray = FloatArray(0),val durationsSec:FloatArray = FloatArray(0)) {
        operator fun component1()=text
        operator fun component2()=language
    }
    fun transcribe(samples:FloatArray,sampleRate:Int=16000):String = transcribeDetailed(samples,sampleRate).text

    /** [wantTimes] is set only by a meeting's pass: dictation reads the text and language and nothing else of the result. */
    @Synchronized override fun transcribeDetailed(samples: FloatArray, sampleRate: Int, wantTimes: Boolean, language: String, cancelled: () -> Boolean): Recognition {
        check(!closed) { "Model changed. Please dictate again." }
        if (whisperUse == WhisperCap.Use.CHUNK) return WhisperCap.decode(samples, whisperUse, rate = sampleRate) { nativePass(it, sampleRate, wantTimes) }
        if (whisperUse != WhisperCap.Use.NONE && sampleRate == WhisperCap.RATE) return WhisperCap.decode(samples, whisperUse) { nativePass(it, sampleRate, wantTimes) }
        return nativePass(samples, sampleRate, wantTimes).recognition
    }

    /** One native decode of [samples], with how many text tokens it produced (what the Whisper cap is judged by). */
    private fun nativePass(samples: FloatArray, sampleRate: Int, wantTimes: Boolean): WhisperCap.Pass {
        val stream = recognizer.createStream()
        return try {
            stream.acceptWaveform(samples, sampleRate)
            recognizer.decode(stream)
            val result = recognizer.getResult(stream)
            val recognition = recognition(result, wantTimes)
            val tokens = runCatching { result.tokens?.size ?: 0 }.getOrDefault(0)
            WhisperCap.Pass(recognition.text, tokens, recognition.language, recognition)
        } finally {
            stream.release()
        }
    }

    companion object {
        /**
         * A recognition from the recognizer's [result]. The token arrays are read only when [wantTimes] is set, and then defensively: the result
         * comes from native code, so an array may be null and anything that goes wrong means no times, never an error. Dictation never touches them.
         */
        internal fun recognition(result:OfflineRecognizerResult,wantTimes:Boolean):Recognition {
            val text=result.text.trim()
            val language=result.lang.removeSurrounding("<|","|>").takeIf {it in TranscriptionLanguages.CODES}
            if(!wantTimes)return Recognition(text,language)
            return runCatching {
                val tokens:Array<out String?>? = result.tokens
                val starts:FloatArray? = result.timestamps
                val durations:FloatArray? = result.durations
                if(tokens==null || starts==null || tokens.any {it==null})Recognition(text,language)
                else Recognition(text,language,tokens.map {it!!},starts.copyOf(),durations?.copyOf() ?: FloatArray(0))
            }.getOrElse {Recognition(text,language)}
        }
        private const val TAG = "LocalTranscriber"
        private const val HOTWORDS_SCORE = 2.0f
        private const val MAX_ACTIVE_PATHS = 4
        private const val HOTWORD_MODEL_ARCHIVE = "sherpa-onnx-nemo-parakeet-tdt-0.6b-v3-int8"

        /** [privacy] Whether the on-device engine (libsherpa-onnx-jni.so)
         * is present in this build. The verified Sherpa AAR bundles the engine.
         * Same loadLibrary call the sherpa bindings make
         * (a no-op if already loaded). */
        val nativeEngineAvailable: Boolean get() = NativeEngine.available

        /** Find available model dirs under the app's files/models/ dir */
        fun availableModels(ctx: Context): List<String> {
            val modelsDir = File(ctx.filesDir, "models")
            if (!modelsDir.exists()) return emptyList()
            return modelsDir.listFiles()?.filter { it.isDirectory && !it.name.startsWith(".") && modelFilesComplete(it) }?.map { it.name } ?: emptyList()
        }

        /** [language] is a Whisper code for multilingual models; "" auto-detects. */
        /** The core count every caller used before onphone-speed S2b, and what a caller gets when it does not pick one. */
        const val DEFAULT_THREADS = 2

        /**
         * Loads [modelName]. Returns null when its files are missing or cannot be read ([ModelLoadFailure.FILES]); throws [ModelLoadException] when the
         * phone ran out of memory or the native library did not start. A caller that wants the reason reads it from there. [newRecognizer] builds the
         * engine; only a test passes another, so the file check after a failed load can run without the native library.
         */
        fun create(
            ctx: Context,
            modelName: String,
            language: String = "",
            threads: Int = DEFAULT_THREADS,
            newRecognizer: (OfflineRecognizerConfig) -> OfflineRecognizer = { OfflineRecognizer(assetManager = null, config = it) },
        ): SpeechTranscriber? {
            val modelDir = File(ctx.filesDir, "models/$modelName")
            if (!modelDir.exists()) {
                Log.e(TAG, "Model directory is missing: $modelName")
                return null
            }

            // Nemotron runs on the online recognizer, which no offline config can describe, so its catalog entry sends it elsewhere.
            if (MODEL_CATALOG.firstOrNull { it.archive == modelName }?.architecture == ModelArchitecture.NEMOTRON_STREAMING) {
                // A hotword file left by an earlier model must not outlive the switch (this model takes no hotwords).
                File(ctx.filesDir, "dictionary/hotwords.txt").delete()
                return NemotronTranscriber.create(modelDir, threads)
            }

            val vocabulary = Dictionary.load(ctx.getSharedPreferences(Prefs.FILE, Context.MODE_PRIVATE))
            val hotwordsFile = File(ctx.filesDir, "dictionary/hotwords.txt")
            val config = try {
                buildRecognizerConfig(modelDir, vocabulary, hotwordsFile, language, threads)
            } catch (e: HotwordConfigurationException) {
                hotwordsFile.delete()
                Log.e(TAG, "Hotword configuration failed: model=$modelName, cause=${e.javaClass.simpleName}")
                throw e
            } ?: run {
                hotwordsFile.delete()
                Log.e(TAG, "Could not identify a supported model architecture: model=$modelName")
                return null
            }

            try {
                writeHotwordsIfConfigured(config, hotwordsFile, vocabulary)
            } catch (e: Exception) {
                hotwordsFile.delete()
                val failure = HotwordConfigurationException("Could not write the hotword file", e)
                Log.e(TAG, "Hotword configuration failed: model=$modelName, cause=${e.javaClass.simpleName}")
                throw failure
            }

            return try {
                val recognizer = newRecognizer(config)
                Log.i(TAG, "Loaded model: $modelName")
                LocalTranscriber(recognizer, whisperUse(modelDir, threads))
            } catch (t: Throwable) {
                // [security] Throwable, not Exception: a missing/broken native library throws UnsatisfiedLinkError / NoClassDefFoundError (Errors),
                // which previously escaped and crashed the service.
                hotwordsFile.delete()
                when (loadFailureOf(t, modelFilesComplete(modelDir))) {
                    ModelLoadFailure.MEMORY -> {
                        Log.e(TAG, "Out of memory loading model=$modelName, cause=${t.javaClass.simpleName}")
                        throw ModelLoadException(ModelLoadFailure.MEMORY)
                    }
                    ModelLoadFailure.RUNTIME -> {
                        Log.e(TAG, "Native runtime unavailable for model=$modelName, cause=${t.javaClass.simpleName}")
                        throw ModelLoadException(ModelLoadFailure.RUNTIME)
                    }
                    ModelLoadFailure.FILES, null -> {
                        if (config.hotwordsFile.isNotEmpty()) {
                            val failure = HotwordConfigurationException(
                                "Recognizer rejected hotword configuration (${t.javaClass.simpleName})",
                            )
                            Log.e(TAG, "Hotword recognizer initialization failed: model=$modelName, cause=${t.javaClass.simpleName}")
                            throw failure
                        }
                        Log.e(TAG, "Failed to load model: $modelName, cause=${t.javaClass.simpleName}")
                        null
                    }
                }
            }
        }

        internal fun buildRecognizerConfig(
            dir: File,
            vocabulary: List<String>,
            hotwordsFile: File,
            language: String = "",
            threads: Int = DEFAULT_THREADS,
        ): OfflineRecognizerConfig? {
            val detected = detectModelConfig(dir, threads) ?: return null
            val model = MODEL_CATALOG.firstOrNull { it.archive == dir.name }
            // English-only Whisper (.en) keeps its built-in language.
            if (multilingualWhisper(detected.architecture, model)) {
                detected.config.modelConfig.whisper.language = language
            }
            return configureHotwords(detected.config, detected.architecture, model, vocabulary, hotwordsFile)
        }

        /** Whether a model of [architecture] and catalog entry [model] is multilingual Whisper: not Parakeet, Moonshine, IndicConformer or an English only Whisper. */
        internal fun multilingualWhisper(architecture: ModelArchitecture, model: Model?): Boolean =
            architecture == ModelArchitecture.WHISPER && model != null && model.languages.size > 1

        private fun whisperUse(dir: File, threads: Int): WhisperCap.Use =
            WhisperCap.use(detectModelConfig(dir, threads)?.architecture ?: return WhisperCap.Use.NONE, MODEL_CATALOG.firstOrNull { it.archive == dir.name })

        internal fun configureHotwords(
            config: OfflineRecognizerConfig,
            detectedArchitecture: ModelArchitecture,
            model: Model?,
            vocabulary: List<String>,
            hotwordsFile: File,
        ): OfflineRecognizerConfig {
            val terms = Dictionary.recognitionTerms(vocabulary)
            if (terms.isEmpty()) return withoutHotwords(config)
            val eligibleModel = model?.takeIf { it.archive == HOTWORD_MODEL_ARCHIVE } ?: return withoutHotwords(config)
            if (eligibleModel.hotwordModelingUnit == null) {
                throw HotwordConfigurationException("Catalog hotword modeling unit is missing")
            }
            if (eligibleModel.architecture != ModelArchitecture.NEMO_TRANSDUCER ||
                detectedArchitecture != ModelArchitecture.NEMO_TRANSDUCER ||
                config.modelConfig.modelType != "nemo_transducer"
            ) {
                throw HotwordConfigurationException("Catalog architecture does not match the detected transducer")
            }
            if (eligibleModel.hotwordModelingUnit != "cjkchar") {
                throw HotwordConfigurationException("Unsupported hotword modeling unit")
            }
            val transducer = config.modelConfig.transducer
            if (transducer.encoder.isBlank() || transducer.decoder.isBlank() || transducer.joiner.isBlank() ||
                config.modelConfig.tokens.isBlank()
            ) {
                throw HotwordConfigurationException("Transducer model files are incomplete")
            }
            if (config.modelConfig.bpeVocab.isNotEmpty()) {
                throw HotwordConfigurationException("This model must not configure a BPE vocabulary")
            }

            config.decodingMethod = "modified_beam_search"
            config.maxActivePaths = MAX_ACTIVE_PATHS
            config.hotwordsScore = HOTWORDS_SCORE
            config.hotwordsFile = hotwordsFile.absolutePath
            config.modelConfig.modelingUnit = "cjkchar"
            config.modelConfig.bpeVocab = ""
            return config
        }

        internal fun writeHotwordsIfConfigured(
            config: OfflineRecognizerConfig,
            hotwordsFile: File,
            vocabulary: List<String>,
        ) {
            if (config.hotwordsFile.isEmpty()) {
                hotwordsFile.delete()
                return
            }
            if (config.hotwordsFile != hotwordsFile.absolutePath ||
                Dictionary.recognitionTerms(vocabulary).isEmpty()
            ) {
                throw HotwordConfigurationException("Hotword path or dictionary is invalid")
            }
            Dictionary.writeHotwords(hotwordsFile, vocabulary)
        }

        private fun withoutHotwords(config: OfflineRecognizerConfig): OfflineRecognizerConfig {
            config.decodingMethod = "greedy_search"
            config.hotwordsFile = ""
            config.hotwordsScore = 1.5f
            config.maxActivePaths = 4
            config.modelConfig.modelingUnit = ""
            config.modelConfig.bpeVocab = ""
            return config
        }

        private data class DetectedConfig(
            val config: OfflineRecognizerConfig,
            val architecture: ModelArchitecture,
        )

        internal fun modelFilesComplete(dir: File): Boolean =
            if (MODEL_CATALOG.firstOrNull { it.archive == dir.name }?.architecture == ModelArchitecture.NEMOTRON_STREAMING) NemotronTranscriber.filesComplete(dir)
            else detectModelConfig(dir, DEFAULT_THREADS) != null

        private fun detectModelConfig(dir: File, threads: Int): DetectedConfig? {
            require(threads > 0) { "threads must be positive" }
            val path = dir.absolutePath
            val tokens = dir.listFiles()?.firstOrNull {
                it.isFile && it.length() > 0L && (it.name == "tokens.txt" || it.name.endsWith("-tokens.txt"))
            }?.absolutePath ?: return null

            // Omnilingual's files are named like a NeMo CTC model's but it needs its own config, so the catalog entry of the folder decides.
            if (MODEL_CATALOG.firstOrNull { it.archive == dir.name }?.architecture == ModelArchitecture.OMNILINGUAL_CTC) {
                return DetectedConfig(
                    OfflineRecognizerConfig(
                        modelConfig = OfflineModelConfig(
                            omnilingual = OfflineOmnilingualAsrCtcModelConfig(model = findFile(path, "model") ?: return null),
                            tokens = tokens,
                            numThreads = threads,
                        ),
                    ),
                    ModelArchitecture.OMNILINGUAL_CTC,
                )
            }

            if (File("$path/preprocess.onnx").isFile && File("$path/preprocess.onnx").length() > 0L) {
                return DetectedConfig(
                    OfflineRecognizerConfig(
                        modelConfig = OfflineModelConfig(
                            moonshine = OfflineMoonshineModelConfig(
                                preprocessor = "$path/preprocess.onnx",
                                encoder = findFile(path, "encode") ?: return null,
                                uncachedDecoder = findFile(path, "uncached_decode") ?: return null,
                                cachedDecoder = findFile(path, "cached_decode") ?: return null,
                            ),
                            tokens = tokens,
                            numThreads = threads,
                        ),
                    ),
                    ModelArchitecture.MOONSHINE,
                )
            }

            val encoder = findFile(path, "encoder")
            val decoder = findFile(path, "decoder")
            val joiner = findFile(path, "joiner")
            if (encoder != null && decoder != null && joiner != null) {
                return DetectedConfig(
                    OfflineRecognizerConfig(
                        modelConfig = OfflineModelConfig(
                            transducer = OfflineTransducerModelConfig(encoder, decoder, joiner),
                            tokens = tokens,
                            numThreads = threads,
                            modelType = "nemo_transducer",
                        ),
                    ),
                    ModelArchitecture.NEMO_TRANSDUCER,
                )
            }

            // A catalog transducer folder without its joiner is incomplete, never a Whisper model: encoder and decoder alone would pass as Whisper.
            if (joiner == null && MODEL_CATALOG.firstOrNull { it.archive == dir.name }?.architecture == ModelArchitecture.NEMO_TRANSDUCER) return null

            if (encoder != null && decoder != null) {
                return DetectedConfig(
                    OfflineRecognizerConfig(
                        modelConfig = OfflineModelConfig(
                            whisper = OfflineWhisperModelConfig(encoder = encoder, decoder = decoder),
                            tokens = tokens,
                            numThreads = threads,
                            modelType = "whisper",
                        ),
                    ),
                    ModelArchitecture.WHISPER,
                )
            }

            val ctcModel = findFile(path, "model") ?: return null
            return DetectedConfig(
                OfflineRecognizerConfig(
                    modelConfig = OfflineModelConfig(
                        nemo = OfflineNemoEncDecCtcModelConfig(model = ctcModel),
                        tokens = tokens,
                        numThreads = threads,
                    ),
                ),
                ModelArchitecture.NEMO_CTC,
            )
        }

        internal fun findFile(dir: String, prefix: String): String? {
            val directory = File(dir)
            directory.listFiles()?.firstOrNull { it.isFile && it.length() > 0L && (it.name.startsWith(prefix) || it.name.contains("-$prefix")) && it.name.endsWith(".onnx") && it.name.contains("int8") }
                ?.let { return it.absolutePath }
            return directory.listFiles()?.firstOrNull {
                it.isFile && it.length() > 0L && (it.name.startsWith(prefix) || it.name.contains("-$prefix")) && (it.name.endsWith(".onnx") || it.name.endsWith(".ort"))
            }?.absolutePath
        }
    }
}

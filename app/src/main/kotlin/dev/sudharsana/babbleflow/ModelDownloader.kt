package dev.sudharsana.babbleflow

import android.content.Context
import okhttp3.OkHttpClient
import okhttp3.Request
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import kotlinx.coroutines.flow.update
import java.io.*
import java.util.concurrent.TimeUnit

enum class ModelArchitecture { NEMO_CTC, WHISPER, NEMO_TRANSDUCER, MOONSHINE,
    /**
     * Meta's Omnilingual ASR CTC export. Its files look exactly like a NeMo CTC model (`model.int8.onnx`, `tokens.txt`) but it reads the raw waveform, so
     * [LocalTranscriber] tells it apart by the catalog entry of the folder, never by file names.
     */
    OMNILINGUAL_CTC,
    /**
     * NVIDIA Nemotron 3.5 ASR streaming transducer. Its three files look exactly like a Parakeet transducer's, but the offline recognizer cannot run it
     * ("Missing cache_last_time"): it needs the online recognizer ([NemotronTranscriber]), so the catalog entry of the folder decides, never file names.
     */
    NEMOTRON_STREAMING,
    /** Not a speech model: the files that tell speakers apart ([SpeakerPack]). It never appears in [MODEL_CATALOG]. */
    SPEAKER_PACK }

/** One file of a model that is downloaded as separate files. [url] must pin a commit, never a branch name. */
data class ModelFile(val name: String, val url: String, val sha256: String, val bytes: Long)

data class Model(
    val name: String,
    val archive: String,
    val sizeMb: Int,
    val qualityResId: Int,
    val architecture: ModelArchitecture,
    /** Pinned SHA-256 (lower case hex) of the `.tar.bz2` archive. Nothing is extracted until it matches. */
    val sha256: String,
    /** Models that are not published as one archive list each file with its own pinned SHA-256; [sha256] is then empty. */
    val files: List<ModelFile> = emptyList(),
    val hotwordModelingUnit: String? = null,
    val recommended: Boolean = false,
    /** Language codes the model transcribes. English-only models list just "en". */
    val languages: Set<String> = setOf("en"),
    /** Smallest total memory (MB, as Android reports it) a phone needs to run the model. 0 means no gate. The Models screen refuses to download below it. */
    val minTotalMemMb: Int = 0,
    /**
     * A broad model that lists most of the app's languages (multilingual Whisper, Omnilingual). It is never preferred over a narrower model for a
     * language, and being active does not keep it for a language another installed model lists ([ModelForLanguage.pick]).
     */
    val wide: Boolean = false,
)

private val PARAKEET_V3_LANGUAGES = setOf(
    "bg", "hr", "cs", "da", "nl", "en", "et", "fi", "fr", "de", "el", "hu", "it", "lv", "lt",
    "mt", "pl", "pt", "ro", "sk", "sl", "es", "sv", "ru", "uk",
)

private val WHISPER_LANGUAGES = TranscriptionLanguages.CODES.toSet()

/** Pinned Hugging Face commit of the community IndicConformer Tamil export. Never point these URLs at `main`. */
private const val INDIC_TA_REVISION = "a41ba03ed8e489eda5e108cb49099b7c9cf83e8b"
private const val INDIC_TA_BASE = "https://huggingface.co/csndhanasekar/sherpa-onnx-indicconformer-ta-int8/resolve/$INDIC_TA_REVISION"

/**
 * Pinned Hugging Face commit (2025-08-16) of the NVIDIA Parakeet TDT 0.6B v3 int8 export. The same files were once a GitHub release archive, but release
 * assets can be replaced (this one was, on 2026-11-07, with rebuilt weights), and a commit cannot. Never point these URLs at `main`.
 */
private const val PARAKEET_V3_REVISION = "2bda32ec70b097a55adaa07d9a7173915b43cc78"
private const val PARAKEET_V3_BASE = "https://huggingface.co/csukuangfj/sherpa-onnx-nemo-parakeet-tdt-0.6b-v3-int8/resolve/$PARAKEET_V3_REVISION"

/**
 * Pinned Hugging Face commits of the sherpa-onnx exports that used to be GitHub release archives. Release assets can be replaced (the Parakeet 0.6B one
 * was, on 2026-11-07), a commit cannot. Each file below was proved byte identical to its member in the old archive (same SHA-256). Only the int8 files
 * the app loads are downloaded ([LocalTranscriber] prefers them), so the fp32 copies and the sample audio of the archives are no longer fetched.
 * Never point these URLs at `main`.
 */
private const val WHISPER_BASE_EN_BASE = "https://huggingface.co/csukuangfj/sherpa-onnx-whisper-base.en/resolve/59eea950fc76df2453efb57e6c0fd334548e8ffe"
private const val WHISPER_BASE_BASE = "https://huggingface.co/csukuangfj/sherpa-onnx-whisper-base/resolve/bb53ee204431c90d314c1cc08d28d23e5b7927cc"
private const val WHISPER_SMALL_BASE = "https://huggingface.co/csukuangfj/sherpa-onnx-whisper-small/resolve/8f3c18b358db4d1f2fc1eae49d75cd20989e4309"
private const val WHISPER_TURBO_BASE = "https://huggingface.co/csukuangfj/sherpa-onnx-whisper-turbo/resolve/2ca6ff69fc878651b770880507669577ac41c2ff"
private const val MOONSHINE_TINY_BASE = "https://huggingface.co/csukuangfj/sherpa-onnx-moonshine-tiny-en-int8/resolve/bf2b762c076d8ea61e2af0b3851c9564fb77552e"

/**
 * Pinned Hugging Face commit (2025-11-14, the oldest one that holds these exact weights) of the sherpa-onnx export of Meta's Omnilingual ASR 300M CTC, int8, under the sherpa-onnx maintainer's own
 * account. Apache 2.0, the licence file ships in the same commit. Never point these URLs at `main`.
 */
private const val OMNILINGUAL_300M_REVISION = "ff094bffac7d92c3f3a9f318e760317e21cb69b8"
private const val OMNILINGUAL_300M_BASE = "https://huggingface.co/csukuangfj/sherpa-onnx-omnilingual-asr-1600-languages-300M-ctc-int8-2025-11-12/resolve/$OMNILINGUAL_300M_REVISION"

/**
 * The app's language codes that Omnilingual ASR lists among its supported languages (`supported_langs` in the publisher's `lang_ids.py`, matched by
 * ISO 639 code). The CTC model takes no language hint: it decodes any of them from the audio alone. Norwegian Nynorsk and Sanskrit are not listed.
 */
private val OMNILINGUAL_LANGUAGES = TranscriptionLanguages.CODES.toSet() - setOf("nn", "sa")

/**
 * Pinned Hugging Face commit (2026-07-08, the oldest one that holds these exact files) of the sherpa-onnx export of NVIDIA Nemotron 3.5 ASR streaming
 * 0.6B, 1120 ms chunks, int8. There is no copy under the maintainer's first account; this one is under the same maintainer's second account
 * (`csukuangfj2`, the one the sherpa-onnx repository itself points to for its wheels). Every file is byte identical to its member of the GitHub release
 * archive `sherpa-onnx-nemotron-3.5-asr-streaming-0.6b-1120ms-int8-2026-06-11.tar.bz2`. The repository has no licence file: the model is OpenMDW 1.1
 * (https://openmdw.ai/license/1-1/). Never point these URLs at `main`.
 */
private const val NEMOTRON_35_REVISION = "d2f58fb3c1ae44829133de74c1b5aa6e3e6dda04"
private const val NEMOTRON_35_BASE = "https://huggingface.co/csukuangfj2/sherpa-onnx-nemotron-3.5-asr-streaming-0.6b-1120ms-int8-2026-06-11/resolve/$NEMOTRON_35_REVISION"

/**
 * The app language codes Nemotron 3.5 is tuned for: its 19 transcription ready and 13 broad coverage locales (the model card's two production tiers).
 * Greek, Hebrew, Lithuanian, Slovenian, Latvian, Maltese, Thai and Norwegian Nynorsk are recognised by its tokenizer but not tuned, so they are not
 * listed. Hindi and Arabic are in; Tamil is not in the model at all. The stream takes the bare code as its language option.
 */
private val NEMOTRON_LANGUAGES = setOf(
    "en", "es", "fr", "pt", "de", "it", "ar", "ja", "ko", "ru", "hi", "zh", "vi", "nl", "tr", "uk",
    "pl", "no", "fi", "cs", "bg", "sk", "sv", "hr", "ro", "et", "da", "hu",
)

/** The only speech models still downloaded as a GitHub release archive, with the reason. A test fails when another entry joins them. */
internal val ARCHIVE_MODELS_ON_GITHUB = setOf("sherpa-onnx-nemo-parakeet_tdt_ctc_110m-en-36000-int8")

val MODEL_CATALOG = listOf(
    // Still a GitHub release archive, pinned by the archive SHA-256: csukuangfj's `...-36000-int8` repository on Hugging Face is empty and its fp32
    // sibling holds a different file, so there is no first party copy to pin. It is the only member of [ARCHIVE_MODELS_ON_GITHUB].
    Model("Parakeet 110M", "sherpa-onnx-nemo-parakeet_tdt_ctc_110m-en-36000-int8",
        100, R.string.model_quality_best_value, ModelArchitecture.NEMO_CTC,
        sha256 = "17f945007b52ccd8b7200ffc7c5652e9e8e961dfdf479cefcabd06cf5703630b", recommended = true),
    // Archive names stay as they were, so a copy installed earlier (models/<archive>) stays installed and recognised.
    Model("Whisper Base", "sherpa-onnx-whisper-base.en",
        161, R.string.model_quality_stars, ModelArchitecture.WHISPER,
        sha256 = "",
        files = listOf(
            ModelFile("base.en-encoder.int8.onnx", "$WHISPER_BASE_EN_BASE/base.en-encoder.int8.onnx",
                "ef6b936f4c9b1d90a3b68634b60c4ed8576b26172b33c2535ec0e933c9edb823", 29_120_534L),
            ModelFile("base.en-decoder.int8.onnx", "$WHISPER_BASE_EN_BASE/base.en-decoder.int8.onnx",
                "f7162ad6db2dbef16cfaeaa7f945b9d7dd9c1b8d472f6aca82f2273d185e4d41", 130_669_978L),
            ModelFile("base.en-tokens.txt", "$WHISPER_BASE_EN_BASE/base.en-tokens.txt",
                "306cd27f03c1a714eca7108e03d66b7dc042abe8c258b44c199a7ed9838dd930", 835_554L),
        )),
    // The archive name is kept, so a copy installed earlier (models/<archive>) stays installed and recognised.
    Model("Parakeet 0.6B", "sherpa-onnx-nemo-parakeet-tdt-0.6b-v3-int8",
        671, R.string.model_quality_best, ModelArchitecture.NEMO_TRANSDUCER,
        sha256 = "",
        files = listOf(
            ModelFile("encoder.int8.onnx", "$PARAKEET_V3_BASE/encoder.int8.onnx",
                "acfc2b4456377e15d04f0243af540b7fe7c992f8d898d751cf134c3a55fd2247", 652_184_281L),
            ModelFile("decoder.int8.onnx", "$PARAKEET_V3_BASE/decoder.int8.onnx",
                "179e50c43d1a9de79c8a24149a2f9bac6eb5981823f2a2ed88d655b24248db4e", 11_845_275L),
            ModelFile("joiner.int8.onnx", "$PARAKEET_V3_BASE/joiner.int8.onnx",
                "3164c13fc2821009440d20fcb5fdc78bff28b4db2f8d0f0b329101719c0948b3", 6_355_277L),
            ModelFile("tokens.txt", "$PARAKEET_V3_BASE/tokens.txt",
                "d58544679ea4bc6ac563d1f545eb7d474bd6cfa467f0a6e2c1dc1c7d37e3c35d", 93_939L),
        ),
        hotwordModelingUnit = "cjkchar", languages = PARAKEET_V3_LANGUAGES),
    Model("Moonshine Tiny", "sherpa-onnx-moonshine-tiny-en-int8",
        124, R.string.model_quality_fast, ModelArchitecture.MOONSHINE,
        sha256 = "",
        files = listOf(
            ModelFile("preprocess.onnx", "$MOONSHINE_TINY_BASE/preprocess.onnx",
                "f33addce61a143460fe753b5ee5b7db255e5140b5b779c065b94f6c83ff0bf4e", 6_800_738L),
            ModelFile("encode.int8.onnx", "$MOONSHINE_TINY_BASE/encode.int8.onnx",
                "8774dfba578de027ec6595c2c654a0836434489bc963a0db124a7f181f571acb", 18_249_187L),
            ModelFile("uncached_decode.int8.onnx", "$MOONSHINE_TINY_BASE/uncached_decode.int8.onnx",
                "216737000dd5881a17aa043f6bbd286add33e4c3b0ae257153e2ec15438bdc41", 53_216_096L),
            ModelFile("cached_decode.int8.onnx", "$MOONSHINE_TINY_BASE/cached_decode.int8.onnx",
                "2aff28bba6a03d8dcf5c9feac45462629bae37317442299f28115ad09da773f6", 45_264_830L),
            ModelFile("tokens.txt", "$MOONSHINE_TINY_BASE/tokens.txt",
                "1165c2aeb9f72f457a83be2d459a09054f27490acd9b41bd43794dfd25e296ea", 436_688L),
            ModelFile("LICENSE", "$MOONSHINE_TINY_BASE/LICENSE",
                "29f60769d1779eb7e196d96b8d2dd471d0263cf8200c79e55c0c00183971ee1b", 1_071L),
        )),
    Model("Whisper Base (multilingual)", "sherpa-onnx-whisper-base",
        161, R.string.model_quality_stars, ModelArchitecture.WHISPER,
        sha256 = "",
        files = listOf(
            ModelFile("base-encoder.int8.onnx", "$WHISPER_BASE_BASE/base-encoder.int8.onnx",
                "0b8fb1304b6109976038efff5ace81720e00386f3ff6b54ee8c75291ca0a1e11", 29_120_534L),
            ModelFile("base-decoder.int8.onnx", "$WHISPER_BASE_BASE/base-decoder.int8.onnx",
                "9759d217388a01b3a4c7c15533201067b48ae819c4daafc8624e64b9409dc02d", 130_672_026L),
            ModelFile("base-tokens.txt", "$WHISPER_BASE_BASE/base-tokens.txt",
                "b34b360dbb493e781e479794586d661700670d65564001f23024971d1f2fa126", 816_730L),
        ),
        languages = WHISPER_LANGUAGES),
    Model("Whisper Small (multilingual)", "sherpa-onnx-whisper-small",
        376, R.string.model_quality_best, ModelArchitecture.WHISPER,
        sha256 = "",
        files = listOf(
            ModelFile("small-encoder.int8.onnx", "$WHISPER_SMALL_BASE/small-encoder.int8.onnx",
                "4cbe7b22fa9026b843b60a68640c747de05bafb1a11b57edc0e66c232d9f33a9", 112_442_483L),
            ModelFile("small-decoder.int8.onnx", "$WHISPER_SMALL_BASE/small-decoder.int8.onnx",
                "acad50b5c782696e91b55914cc5ab4f756f1532f76e22aa6fc615f39fb69a8ee", 262_226_114L),
            ModelFile("small-tokens.txt", "$WHISPER_SMALL_BASE/small-tokens.txt",
                "b34b360dbb493e781e479794586d661700670d65564001f23024971d1f2fa126", 816_730L),
        ),
        languages = WHISPER_LANGUAGES),
    Model("Whisper Turbo (multilingual)", "sherpa-onnx-whisper-turbo",
        1037, R.string.model_quality_best, ModelArchitecture.WHISPER,
        sha256 = "",
        files = listOf(
            ModelFile("turbo-encoder.int8.onnx", "$WHISPER_TURBO_BASE/turbo-encoder.int8.onnx",
                "b02dcdf54f348741e93fe732b67d933c8dcb6735655f710640143081db38878b", 674_716_297L),
            ModelFile("turbo-decoder.int8.onnx", "$WHISPER_TURBO_BASE/turbo-decoder.int8.onnx",
                "20accd02388482eb3a46bd615631adfdc85e1eb2c7db9ea3f02a40ffe6b81547", 361_080_764L),
            ModelFile("turbo-tokens.txt", "$WHISPER_TURBO_BASE/turbo-tokens.txt",
                "b34b360dbb493e781e479794586d661700670d65564001f23024971d1f2fa126", 816_730L),
        ),
        languages = WHISPER_LANGUAGES),
    // language-neutral-ok: the publisher's model name; the card's language line is built from the language list.
    Model("IndicConformer Tamil", "sherpa-onnx-indicconformer-ta-int8",
        138, R.string.model_quality_best, ModelArchitecture.NEMO_CTC,
        sha256 = "",
        files = listOf(
            ModelFile("model.int8.onnx", "$INDIC_TA_BASE/model.int8.onnx",
                "dfedd42ca1a143fa0f08808b6b5d8f03d1a86e904d68375b335e39417128c0de", 137_563_718L),
            ModelFile("tokens.txt", "$INDIC_TA_BASE/tokens.txt",
                "61c6ad5e1d4b28ebbd38853209cf169bdc4dcd62cc32d9ec5185f3530371636d", 3_299L),
            ModelFile("LICENSE", "$INDIC_TA_BASE/LICENSE",
                "1c6a777dde0576732ae572cdf23f327c86dff916f6ab0197fa04b5e2add59731", 207L),
        ),
        languages = setOf("ta")),
    // language-neutral-ok: the publisher's model name; the card's language line is built from the language list.
    Model("Omnilingual 300M", "sherpa-onnx-omnilingual-asr-1600-languages-300M-ctc-int8-2025-11-12",
        366, R.string.model_quality_wide, ModelArchitecture.OMNILINGUAL_CTC,
        sha256 = "",
        files = listOf(
            ModelFile("model.int8.onnx", "$OMNILINGUAL_300M_BASE/model.int8.onnx",
                "e7c4e54ee4c4c47829cc6667d5d00ed8ea7bef1dcfeef0fce766f77752a2726c", 365_352_120L),
            ModelFile("tokens.txt", "$OMNILINGUAL_300M_BASE/tokens.txt",
                "a7a044c52cb29cbe8b0dc1953e92cefd4ca16b0ed968177b6beab21f9a7d0b31", 86_423L),
            ModelFile("LICENSE", "$OMNILINGUAL_300M_BASE/LICENSE",
                "a70a523bafbb595c2844104feb313d204904dac91c3d186c05f22a10a71c7a94", 581L),
        ),
        languages = OMNILINGUAL_LANGUAGES, minTotalMemMb = 3_000, wide = true),
    // language-neutral-ok: the publisher's model name; the card's language line is built from the language list.
    Model("Nemotron 3.5 (0.6B)", "sherpa-onnx-nemotron-3.5-asr-streaming-0.6b-1120ms-int8-2026-06-11",
        683, R.string.model_quality_wide, ModelArchitecture.NEMOTRON_STREAMING,
        sha256 = "",
        files = listOf(
            ModelFile("encoder.int8.onnx", "$NEMOTRON_35_BASE/encoder.int8.onnx",
                "2fff2166acaa535bd969fb223c1f0783d71029f143cb298bc54c2afe85abf772", 657_601_521L),
            ModelFile("decoder.int8.onnx", "$NEMOTRON_35_BASE/decoder.int8.onnx",
                "19f9c98fc6d0a2c33a65a43b36fdb2e914c26c0aa9764be3aebc502a1e982fb0", 14_978_075L),
            ModelFile("joiner.int8.onnx", "$NEMOTRON_35_BASE/joiner.int8.onnx",
                "4101c7c679a0bc30483794b27a059e34e79232aa2068d78d51231a22c8b0d7ce", 9_504_438L),
            ModelFile("tokens.txt", "$NEMOTRON_35_BASE/tokens.txt",
                "729cc103155bafa785f9cd45746cd41cabe97eab7182fc04d594129587958f8a", 131_440L),
        ),
        languages = NEMOTRON_LANGUAGES, minTotalMemMb = 3_000, wide = true),
)

sealed class DownloadState {
    data class Downloading(val progress: Float) : DownloadState()
    object Extracting : DownloadState()
    /** The system stopped the job or service (no network, time budget). Partial files and the pending entry stay; a restart continues. */
    object Paused : DownloadState()
    object Done : DownloadState()
    data class Error(val message: String, val kind: DownloadFailure = DownloadFailure.OTHER) : DownloadState()
}

/**
 * The messages the downloaders write themselves. They stay English in [DownloadState.Error.message] (an in memory, compared value that has no
 * Context), and [text] turns them into the user's language where a screen or notification shows them. A message this table does not know
 * (an exception's own words, a system message) is never shown: the failure [DownloadState.Error.kind] says what to tell the person instead.
 * A new message a downloader writes goes in [known] with a resource, or a test fails.
 */
object DownloadMessages {
    const val CANCELLED = "Download cancelled"
    const val FAILED = "Download failed"
    const val NO_SPACE = "Free more space before downloading this model"
    const val FILES_INCOMPLETE = "Model files are incomplete. Please retry."
    const val COULD_NOT_REPLACE = "Could not replace incomplete model"
    const val COULD_NOT_INSTALL = "Could not install model"
    const val CHECKSUM = "The downloaded model failed its integrity check and was deleted. Please retry on a trusted network."
    const val INCOMPLETE = "Incomplete download. Please retry."
    const val CANNOT_RESUME = "The server could not resume the download. Please retry."
    const val ALREADY_RUNNING = "Already downloading"
    const val POLISH_STORAGE = "Not enough free storage to download the polishing model."
    const val POLISH_CHECKSUM = "The downloaded model failed its integrity check and was deleted."
    const val POLISH_NETWORK = "Could not download the polishing model. Check your connection and try again."
    const val POLISH_OTHER = "Could not download the polishing model."

    private val exact: Map<String, Int> = mapOf(
        CANCELLED to R.string.download_cancelled,
        FAILED to R.string.download_failed,
        NO_SPACE to R.string.phone_model_notice_storage,
        FILES_INCOMPLETE to R.string.meeting_find_pack_failed,
        COULD_NOT_REPLACE to R.string.dl_could_not_install,
        COULD_NOT_INSTALL to R.string.dl_could_not_install,
        CHECKSUM to R.string.l10n_su_g_fail_checksum,
        INCOMPLETE to R.string.meeting_find_pack_failed,
        CANNOT_RESUME to R.string.dl_cannot_resume,
        ALREADY_RUNNING to R.string.dl_already_running,
        POLISH_STORAGE to R.string.phone_model_notice_storage,
        POLISH_CHECKSUM to R.string.l10n_su_g_fail_checksum,
        POLISH_NETWORK to R.string.phone_model_failed_network,
        POLISH_OTHER to R.string.download_failed,
    )

    /** The words in front of the status in a [HttpFailure] message. The line is developer text: it is shown from its failure kind, never as written. */
    internal const val HTTP_PREFIX = "Download returned HTTP "

    /**
     * The messages the app shows by name, as the frozen English text. Any other exception message (a `require`, a `check`, an I/O error, an
     * HTTP status line from [HttpFailure]) is developer text and is shown through its failure kind.
     */
    internal val known: Set<String> get() = exact.keys

    fun text(c: android.content.Context, e: DownloadState.Error): String {
        exact[e.message]?.let { return c.getString(it) }
        return c.getString(when (e.kind) {
            DownloadFailure.CANCELLED -> R.string.download_cancelled
            DownloadFailure.STORAGE -> R.string.phone_model_notice_storage
            DownloadFailure.CHECKSUM -> R.string.l10n_su_g_fail_checksum
            DownloadFailure.NETWORK -> R.string.phone_model_failed_network
            DownloadFailure.OTHER -> R.string.download_failed
        })
    }
}

/** Why a download stopped, so a screen can say what to do next without parsing [DownloadState.Error.message]. */
enum class DownloadFailure { CANCELLED, STORAGE, CHECKSUM, NETWORK, OTHER }

internal class NotEnoughSpace(message: String) : IOException(message)
internal class ChecksumMismatch(message: String) : IOException(message)

internal class HttpFailure(val code: Int) : IOException(DownloadMessages.HTTP_PREFIX + code) {
    /** Server side hiccups and throttling are worth another try; a missing or forbidden file is not. */
    val retryable get() = code >= 500 || code == 429 || code == 408
}

/** Thrown by [ModelDownloader.pauseAll]: the job or service is being stopped, the partial file stays for a resume. */
internal class DownloadPaused : IOException("Download paused")

internal class DownloadJob {
    @Volatile var cancelled = false
    @Volatile var paused = false
    @Volatile var call: okhttp3.Call? = null
    @Volatile var thread: Thread? = null
    fun check() {
        if (cancelled) throw IOException(DownloadMessages.CANCELLED)
        if (paused) throw DownloadPaused()
    }
}

/** Receives every state change of every download, and a call when no download is running any more. */
internal interface DownloadObserver {
    fun onState(model: Model, state: DownloadState)
    fun onIdle() {}
}

/**
 * Downloads run on process owned threads, so leaving a screen never stops them. [ModelDownloadHost] keeps the process
 * alive (a user initiated job on Android 14+, a foreground service before) and restarts whatever is still pending after the
 * process dies. Partial files live under `models/.dl-<archive>` and are continued with an HTTP Range request.
 */
object ModelDownloader {
    private const val BASE_URL = "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models"
    private const val PENDING_PREFS = "model_downloads"
    private const val PENDING_KEY = "pending"
    /** Attempts a user started download makes before it reports a network error and keeps its partial file. */
    internal const val USER_NETWORK_ATTEMPTS = 6
    /** The cap for speech archives and files; the on phone polishing model (2.41 GiB) passes its own. */
    internal const val DEFAULT_MAX_BYTES = 2L * 1024 * 1024 * 1024
    private val client = OkHttpClient.Builder().neutralDownloadUserAgent().followRedirects(true).followSslRedirects(false).readTimeout(60, TimeUnit.SECONDS).build()
    private val jobs = java.util.concurrent.ConcurrentHashMap<String, DownloadJob>()
    private val stateFlow = kotlinx.coroutines.flow.MutableStateFlow<Map<String, DownloadState>>(emptyMap())
    /** Live state of every download by archive name. Screens collect this so progress updates without leaving and returning. */
    val states: kotlinx.coroutines.flow.StateFlow<Map<String, DownloadState>> = stateFlow
    private val observers = java.util.concurrent.CopyOnWriteArrayList<DownloadObserver>()
    /** Waits before network attempt number n (1 based). A test replaces it. */
    @Volatile internal var backoffMs: (Int) -> Long = { 2000L shl (it - 1).coerceIn(0, 4) }
    fun state(model: Model): DownloadState? = stateFlow.value[model.archive]
    fun isBusy(model: Model) = jobs.containsKey(model.archive)
    /** Everything the engine can download: the speech models and the speaker pack. */
    internal fun find(archive: String?): Model? = MODEL_CATALOG.firstOrNull { it.archive == archive } ?: SpeakerPack.MODEL.takeIf { it.archive == archive }
    /** Whether the folder holds a complete model of this kind. */
    private fun modelComplete(model: Model, dir: File): Boolean =
        if (model.architecture == ModelArchitecture.SPEAKER_PACK) SpeakerPack.complete(dir, model.files) else LocalTranscriber.modelFilesComplete(dir)

    /** The one client model downloads use (exempt in NetworkSurfaceScanTest: it fetches public files and sends none of the user's words or audio). */
    internal fun sharedHttpClient(): OkHttpClient = client
    internal fun activeModels(): List<Model> = (MODEL_CATALOG + SpeakerPack.MODEL).filter { jobs.containsKey(it.archive) }
    internal fun addObserver(o: DownloadObserver) { observers.addIfAbsent(o) }
    internal fun removeObserver(o: DownloadObserver) { observers.remove(o) }
    fun downloadUrl(model: Model) = model.files.firstOrNull()?.url ?: "$BASE_URL/${model.archive}.tar.bz2"
    /** One plain sentence for the setup screen: where the files come from and how they are checked. */
    fun sourceSummary(model: Model): String =
        if (model.files.isNotEmpty()) "huggingface.co, one fixed version of the open model files. Each file is checked against a pinned checksum."
        else "github.com, the open sherpa-onnx releases. The file is checked against a pinned checksum."
    fun modelDir(ctx: Context, model: Model) = File(ctx.filesDir, "models/${model.archive}")
    /** Where a download keeps its partial files until it is installed, cancelled or fails its checksum. */
    internal fun partialDir(ctx: Context, model: Model) = File(ctx.filesDir, "models/.dl-${model.archive}")
    fun isInstalled(ctx: Context, model: Model) = modelComplete(model, modelDir(ctx, model))
    /**
     * Space to have free before a download starts. An archive and its extracted files coexist while installing, so an archive model needs about three
     * times its size (an estimate). A model of separate files only writes those files and then moves the folder into place: its own size plus 10%.
     */
    fun requiredBytes(model: Model): Long =
        if (model.files.isNotEmpty()) model.files.sumOf { it.bytes }.let { it + it / 10 }
        else model.sizeMb * 3L * 1024 * 1024
    fun hasSpace(freeBytes: Long, model: Model) = freeBytes > requiredBytes(model)
    /** Names a run of this model keeps in its partial folder, with the most each may count for: pinned files and their partials, or the archive and its partial. */
    private fun keptPartials(dl: File, model: Model, files: List<ModelFile>): Map<File, Long> = buildMap {
        if (files.isNotEmpty()) {
            val dir = File(dl, model.archive)
            for (f in files) { put(File(dir, f.name), f.bytes); put(File(dir, f.name + ".part"), f.bytes); put(File(dir, f.name + ".part.etag"), 0L) }
        } else {
            val cap = model.sizeMb * 1024L * 1024L * 11 / 10 // an archive is only about its listed size: 10% is the most one may count for
            val archive = File(dl, model.archive + ".tar.bz2")
            put(archive, cap); put(File(archive.path + ".part"), cap); put(File(archive.path + ".part.etag"), 0L)
        }
    }
    /** Bytes this run will reuse from [dl]: only the files the current pin names, each capped at its pinned size. A leftover it never reads counts for nothing. */
    internal fun reusableBytes(dl: File, model: Model, files: List<ModelFile> = model.files): Long =
        keptPartials(dl, model, files).entries.sumOf { (f, cap) -> if (f.isFile) minOf(f.length(), cap) else 0L }
    /** Deletes what a run never reuses (a file an older pin named, a stray folder), so it can neither fill the phone nor be installed next to verified files. */
    internal fun pruneLeftovers(dl: File, model: Model, files: List<ModelFile> = model.files) {
        val keep = keptPartials(dl, model, files).keys
        val fileDir = File(dl, model.archive)
        dl.listFiles()?.forEach { top ->
            when {
                top in keep -> {}
                files.isNotEmpty() && top == fileDir && top.isDirectory -> top.listFiles()?.forEach { if (it !in keep) it.deleteRecursively() }
                else -> top.deleteRecursively()
            }
        }
    }
    /** The progress a restart starts from: the partial bytes over the whole size, so a resumed download does not show 0%. */
    internal fun initialProgress(model: Model, partial: Long): Float {
        val total = if (model.files.isNotEmpty()) model.files.sumOf { it.bytes } else model.sizeMb * 1024L * 1024L
        return if (partial <= 0L || total <= 0L) 0f else (partial.toFloat() / total).coerceIn(0f, 0.99f)
    }
    /** Models after the first one that the notification calls "more waiting": other running jobs plus a queued second language model that has not started. */
    internal fun waitingCount(ctx: Context): Int {
        val active = activeModels()
        val queuedSecond = queued(ctx)?.second?.takeIf { second -> active.none { it.archive == second } }
        return (active.size - 1).coerceAtLeast(0) + if (queuedSecond != null) 1 else 0
    }
    /** What an installed [model] keeps on the phone: the sum of its files, or its archive size for a model that is unpacked from one. */
    internal fun installedBytes(model: Model): Long = if (model.files.isNotEmpty()) model.files.sumOf { it.bytes } else model.sizeMb * 1024L * 1024L
    /**
     * Cancels a download. With a live transfer that stops it. With none (paused, waiting for the system to restart the job, or
     * stopped by a network error) pass [ctx] so the pending entry, the partial files and the scheduled job are cleared too:
     * otherwise the download would start again by itself when the network returns.
     */
    fun cancel(model: Model, ctx: Context? = null) {
        var clearedWaiting = false
        // Same per model lock as starting a run: a cancel either lands on the live run or clears the pending entry before any
        // resume can start one. It never deletes files under a run that has just begun.
        synchronized(lockFor(model.archive)) {
            // Cancelling Language 1 also drops the queued Language 2: nothing starts on its own after a cancel.
            ctx?.let { if (queued(it)?.first == model.archive) clearQueued(it) }
            val live = jobs[model.archive]
            if (live != null) { live.cancelled = true; live.call?.cancel(); return }
            val app = ctx?.applicationContext ?: return
            val waiting = stateFlow.value[model.archive] is DownloadState.Paused || model.archive in pending(app)
            if (!waiting) return
            setPending(app, model.archive, false)
            partialDir(app, model).deleteRecursively()
            stateFlow.update { it + (model.archive to DownloadState.Error(DownloadMessages.CANCELLED, DownloadFailure.CANCELLED)) }
            clearedWaiting = true
        }
        val app = ctx?.applicationContext ?: return
        if (clearedWaiting && jobs.isEmpty() && pending(app).isEmpty()) ModelDownloadHost.cancelScheduled(app)
    }

    private val locks = java.util.concurrent.ConcurrentHashMap<String, Any>()
    internal fun lockFor(archive: String): Any = locks.computeIfAbsent(archive) { Any() }

    /** Waits until [thread] has fully left: it shares the temporary archive and the staging folder with a restarted run. */
    internal fun awaitExit(thread: Thread?) {
        while (thread != null && thread.isAlive) {
            try { thread.join() } catch (_: InterruptedException) { Thread.currentThread().interrupt(); return }
        }
    }

    /** The system is stopping the job or service: stop the transfers but keep partial files and the pending list for a resume. */
    internal fun pauseAll() { jobs.values.forEach { it.paused = true; it.call?.cancel() } }

    private fun pendingPrefs(ctx: Context) = ctx.applicationContext.getSharedPreferences(PENDING_PREFS, Context.MODE_PRIVATE)
    internal fun pending(ctx: Context): Set<String> = pendingPrefs(ctx).getStringSet(PENDING_KEY, emptySet()).orEmpty().toSet()
    private fun setPending(ctx: Context, archive: String, on: Boolean) = synchronized(this) {
        val next = pending(ctx).let { if (on) it + archive else it - archive }
        pendingPrefs(ctx).edit().putStringSet(PENDING_KEY, next).commit()
    }

    /** Process-owned job: navigation/rotation do not restart or duplicate downloads. Also asks the host to keep the process alive. */
    fun download(ctx: Context, model: Model, onState: (DownloadState) -> Unit = {}): Boolean {
        val app = ctx.applicationContext
        cleanStalePartials(app)
        setPending(app, model.archive, true)
        val started = startDownload(app, model, downloadUrl(model), networkAttempts = USER_NETWORK_ATTEMPTS, onState = onState)
        if (!started) return false
        ModelDownloadHost.ensureRunning(app)
        return true
    }

    /** The pref that holds "queued after Language 1": the two archive names, Language 1 first, joined by a bar (language toggle section 8). */
    const val QUEUED_KEY = "speech_download_queued"

    /** The queued pair as (first, second) archive names, or null when nothing is queued or the value is not exactly two names. */
    internal fun queued(ctx: Context): Pair<String, String>? =
        ctx.applicationContext.appPrefs().getString(QUEUED_KEY, null)?.split('|')?.takeIf { it.size == 2 && it.all(String::isNotBlank) }?.let { it[0] to it[1] }

    /** What starts a download from the queue. A test replaces it, so no network is touched. */
    @Volatile internal var queueStarter: (Context, Model) -> Boolean = { c, m -> download(c, m) }

    internal fun clearQueued(ctx: Context) { ctx.applicationContext.appPrefs().edit().remove(QUEUED_KEY).commit() }

    /**
     * Downloads [first] now and keeps [second] queued after it: the two archive names are stored, and [startQueuedAfter] starts the second when the
     * first finishes, including after a restart (a restart resumes only the first, through [resumePending]). A model already installed is skipped;
     * with the first already installed the second starts at once. Called only from an explicit tap. Returns false when nothing could be started.
     */
    fun downloadInOrder(ctx: Context, first: Model, second: Model?): Boolean {
        val app = ctx.applicationContext
        val secondNeeded = second != null && second.archive != first.archive && !isInstalled(app, second)
        if (!secondNeeded) clearQueued(app) else app.appPrefs().edit().putString(QUEUED_KEY, "${first.archive}|${second!!.archive}").commit()
        if (!isInstalled(app, first)) return queueStarter(app, first)
        if (secondNeeded) { clearQueued(app); return queueStarter(app, second!!) }
        return true
    }

    /** Called when [done] finished installing: starts the queued second model when [done] is the queued first. Never fails the download that called it. */
    internal fun startQueuedAfter(ctx: Context, done: Model) {
        val app = ctx.applicationContext
        val (first, second) = queued(app) ?: return
        if (first != done.archive) return
        clearQueued(app)
        runCatching { find(second)?.takeIf { !isInstalled(app, it) }?.let { queueStarter(app, it) } }
    }

    /** Called by the job or service when it starts, including after the process died: continues every download still pending. */
    internal fun resumePending(ctx: Context) {
        val app = ctx.applicationContext
        cleanStalePartials(app)
        for (archive in pending(app)) {
            val model = find(archive)
            if (model == null) { setPending(app, archive, false); continue }
            // Only while still pending: a cancel that ran after the list was read above must win.
            startDownload(app, model, downloadUrl(model), networkAttempts = USER_NETWORK_ATTEMPTS, onlyIfPending = true)
        }
    }

    /** Partials that no pending download owns (a network error ended the run) are deleted after a week without activity. */
    internal fun cleanStalePartials(ctx: Context, maxAgeMs: Long = 7L * 24 * 3600 * 1000, now: Long = System.currentTimeMillis()) {
        val keep = pending(ctx)
        File(ctx.filesDir, "models").listFiles { f -> f.isDirectory && f.name.startsWith(".dl-") }?.forEach { dir ->
            val archive = dir.name.removePrefix(".dl-")
            if (archive in keep || jobs.containsKey(archive)) return@forEach
            val newest = dir.walkTopDown().maxOfOrNull { it.lastModified() } ?: 0L
            if (now - newest > maxAgeMs) dir.deleteRecursively()
        }
    }

    internal fun startDownload(ctx: Context, model: Model, url: String,
                               expectedSha256: String = model.sha256,
                               files: List<ModelFile> = model.files,
                               networkAttempts: Int = 1,
                               onlyIfPending: Boolean = false,
                               onState: (DownloadState) -> Unit = {}): Boolean {
        val app = ctx.applicationContext
        val job = DownloadJob()
        // A download the system paused may still be leaving: take its place and let the new thread wait for the old one to exit.
        var previous: DownloadJob? = null
        synchronized(lockFor(model.archive)) {
            if (onlyIfPending && model.archive !in pending(app)) return false
            val existing = jobs.putIfAbsent(model.archive, job)
            if (existing != null) {
                if (!(existing.paused && !existing.cancelled && jobs.replace(model.archive, existing, job))) return false
                previous = existing
            }
        }
        fun emit(state: DownloadState) {
            if (jobs[model.archive] !== job) return // replaced by a restart: a stale thread must not publish
            stateFlow.update { it + (model.archive to state) }
            onState(state)
            observers.forEach { runCatching { it.onState(model, state) } }
        }
        // A restart that finds partial files starts from where they are, never from a flash of 0%.
        emit(DownloadState.Downloading(initialProgress(model, runCatching { reusableBytes(partialDir(app, model), model, files) }.getOrDefault(0L))))
        val worker = Thread {
            awaitExit(previous?.thread)
            val models = File(app.filesDir, "models").apply { mkdirs() }
            val dl = partialDir(app, model).apply { mkdirs() }
            val tmpFile = File(dl, "${model.archive}.tar.bz2")
            val stage = File(models, ".install-${model.archive}")
            var downloading = false
            var keepPartial = false
            try {
                if (isInstalled(app, model)) {
                    emit(DownloadState.Done)
                    // Installed already (a restart found the files): the queued second model still starts.
                    startQueuedAfter(app, model)
                    return@Thread
                }
                // Only bytes this run will reuse count as free (leftovers it never reads are deleted first): the rest has to fit.
                pruneLeftovers(dl, model, files)
                if (!hasSpace(app.filesDir.usableSpace + reusableBytes(dl, model, files), model)) throw NotEnoughSpace(DownloadMessages.NO_SPACE)
                stage.deleteRecursively()
                val extracted = File(dl, model.archive)
                var attempt = 0
                while (true) {
                    try {
                        downloading = true
                        if (files.isNotEmpty()) downloadFiles(files, extracted, job, ::emit)
                        else downloadFile(url, tmpFile, job, ::emit)
                        downloading = false
                        break
                    } catch (e: IOException) {
                        if (!shouldRetry(e, job) || ++attempt >= networkAttempts) throw e
                        sleepChecked(backoffMs(attempt), job)
                    }
                }
                if (files.isEmpty()) {
                    job.check()
                    verifySha256(tmpFile, expectedSha256, job::check)
                    emit(DownloadState.Extracting)
                    extractTarBz2(tmpFile, stage, job::check)
                    tmpFile.delete()
                }
                job.check()
                val ready = if (files.isEmpty()) File(stage, model.archive) else extracted
                // A partial folder from an older run may hold a file this list no longer names (an update renamed it). It was checked only against an
                // old pin, and the loader picks files by name pattern, so it must never be installed next to the verified ones.
                if (files.isNotEmpty()) { val keep = files.mapTo(HashSet()) { it.name }; ready.listFiles()?.forEach { if (it.name !in keep) it.deleteRecursively() } }
                require(modelComplete(model, ready)) { DownloadMessages.FILES_INCOMPLETE }
                val target = modelDir(app, model)
                check(!target.exists() || target.deleteRecursively()) { DownloadMessages.COULD_NOT_REPLACE }
                check(ready.renameTo(target)) { DownloadMessages.COULD_NOT_INSTALL }
                emit(DownloadState.Done)
                startQueuedAfter(app, model)
            } catch (e: Exception) {
                if (job.paused && !job.cancelled) {
                    keepPartial = true // the host asked us to stop: no error, the pending entry stays so a restart resumes
                    emit(DownloadState.Paused)
                } else {
                    val kind = classify(e, downloading, job.cancelled)
                    keepPartial = kind == DownloadFailure.NETWORK
                    emit(DownloadState.Error(if (job.cancelled) DownloadMessages.CANCELLED else e.message ?: DownloadMessages.FAILED, kind))
                    // Language 1 ended in an error: the queued Language 2 is dropped, nothing starts on its own after a failure.
                    if (queued(app)?.first == model.archive) clearQueued(app)
                }
            } finally {
                stage.deleteRecursively()
                if (!keepPartial || job.cancelled) dl.deleteRecursively()
                if (!job.paused || job.cancelled) setPending(app, model.archive, false)
                // Cancelled while paused and already leaving: say so instead of staying on "Paused".
                if (job.cancelled && stateFlow.value[model.archive] is DownloadState.Paused) {
                    emit(DownloadState.Error(DownloadMessages.CANCELLED, DownloadFailure.CANCELLED))
                }
                jobs.remove(model.archive, job)
                if (jobs.isEmpty()) observers.forEach { runCatching { it.onIdle() } }
            }
        }
        job.thread = worker
        worker.start()
        return true
    }

    private fun shouldRetry(e: IOException, job: DownloadJob): Boolean = when {
        job.cancelled || job.paused -> false
        e is ChecksumMismatch || e is NotEnoughSpace || isOutOfSpace(e) -> false
        e is HttpFailure -> e.retryable
        else -> true // dropped, timed out or unreachable: the next attempt continues the partial file
    }

    private fun sleepChecked(ms: Long, job: DownloadJob) {
        var left = ms
        while (left > 0) {
            job.check()
            val step = minOf(left, 100L)
            Thread.sleep(step)
            left -= step
        }
        job.check()
    }

    internal fun classify(e: Throwable, downloading: Boolean, cancelled: Boolean): DownloadFailure = when {
        cancelled -> DownloadFailure.CANCELLED
        e is NotEnoughSpace || isOutOfSpace(e) -> DownloadFailure.STORAGE // a full disk mid write is not a network fault
        e is ChecksumMismatch -> DownloadFailure.CHECKSUM
        downloading && e is IOException -> DownloadFailure.NETWORK // dropped, timed out, unreachable or an HTTP error
        else -> DownloadFailure.OTHER
    }

    /** ENOSPC surfaces as an ErrnoException cause or as text such as "write failed: ENOSPC (No space left on device)". */
    internal fun isOutOfSpace(e: Throwable): Boolean = generateSequence(e) { it.cause }.take(6).any {
        (it is android.system.ErrnoException && it.errno == android.system.OsConstants.ENOSPC) ||
            it.message.orEmpty().let { m -> "ENOSPC" in m || "No space left" in m }
    }

    fun delete(ctx: Context, model: Model): Boolean {
        if (isBusy(model)) return false
        val result = modelDir(ctx, model).deleteRecursively()
        if (result) {
            stateFlow.update { it - model.archive }
            partialDir(ctx, model).deleteRecursively()
            setPending(ctx, model.archive, false)
        }
        return result
    }

    /** Deletes the archive and fails when its digest differs from the pinned one, before anything is unpacked. */
    internal fun verifySha256(file: File, expected: String, checkCancelled: () -> Unit = {}) {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { src ->
            val buf = ByteArray(65536)
            var n: Int
            while (src.read(buf).also { n = it } != -1) {
                checkCancelled() // hashing a large archive takes seconds; a cancel or pause must not wait for it
                digest.update(buf, 0, n)
            }
        }
        val actual = digest.digest().joinToString("") { "%02x".format(it) }
        if (!actual.equals(expected.trim(), ignoreCase = true)) {
            file.delete()
            throw ChecksumMismatch(DownloadMessages.CHECKSUM)
        }
    }

    /** Downloads each pinned file into [dir], checking its SHA-256 before the next one starts. Progress is weighted by size. */
    private fun downloadFiles(files: List<ModelFile>, dir: File, job: DownloadJob, onState: (DownloadState) -> Unit) {
        dir.mkdirs()
        val total = files.sumOf { it.bytes }.coerceAtLeast(1L)
        var done = 0L
        for (f in files) {
            require(f.name.isNotEmpty() && '/' !in f.name && '\\' !in f.name && f.name != "." && f.name != "..") { "Unsafe model file name: ${f.name}" }
            val dest = File(dir, f.name)
            val base = done
            // A file that an earlier attempt finished and verified is kept; anything else is rechecked below.
            if (dest.isFile && dest.length() == f.bytes) {
                // Hashing a big file takes a while with no bytes moving: say so (the Models screen words Extracting as verifying).
                onState(DownloadState.Extracting)
                verifySha256(dest, f.sha256, job::check)
            } else {
                dest.delete()
                downloadFile(f.url, dest, job, { st ->
                    if (st is DownloadState.Downloading) onState(DownloadState.Downloading(((base + st.progress * f.bytes) / total).toFloat().coerceIn(0f, 1f)))
                }, expectedBytes = f.bytes)
                job.check()
                onState(DownloadState.Extracting)
                verifySha256(dest, f.sha256, job::check)
            }
            done += f.bytes
            onState(DownloadState.Downloading((done.toFloat() / total).coerceIn(0f, 1f)))
        }
    }

    /**
     * Downloads [url] to [dest], continuing `dest.part` with a Range request when an earlier attempt left bytes behind.
     * A server that ignores Range (HTTP 200), a partial of the wrong size (HTTP 416 or a mismatched Content-Range) and a
     * partial larger than [expectedBytes] all restart from zero. The caller still checks the SHA-256 of the final file.
     */
    internal fun downloadFile(
        url: String, dest: File, job: DownloadJob = DownloadJob(), onState: (DownloadState) -> Unit, expectedBytes: Long = -1L,
        maxBytes: Long = DEFAULT_MAX_BYTES, http: OkHttpClient = client,
    ) {
        val j = job
        dest.parentFile?.mkdirs()
        val part = File(dest.parentFile, dest.name + ".part")
        // A strong ETag of the first response, kept beside the partial file: a resume sends it as If-Range, so a file that changed on the
        // server comes back whole (HTTP 200) instead of being glued onto the old bytes. A weak or missing ETag means no If-Range.
        val tag = File(dest.parentFile, dest.name + ".part.etag")
        fun dropPart() { part.delete(); tag.delete() }
        var restarts = 0
        while (true) {
            var have = if (part.isFile) part.length() else 0L
            if (expectedBytes > 0 && have > expectedBytes) { dropPart(); have = 0L }
            if (expectedBytes > 0 && have == expectedBytes) { finishPart(part, dest); tag.delete(); return }
            val knownTag = if (have > 0 && tag.isFile) tag.readText().trim().takeIf { it.isNotEmpty() && !it.startsWith("W/") } else null
            val request = Request.Builder().url(url).header("Accept-Encoding", "identity")
                .apply { if (have > 0) header("Range", "bytes=$have-"); if (knownTag != null) header("If-Range", knownTag) }.build()
            val call = http.newCall(request)
            j.call = call
            j.check()
            val again = call.execute().use { response ->
                if (response.code == 416 && have > 0) { dropPart(); return@use true }
                if (!response.isSuccessful) throw HttpFailure(response.code)
                val body = response.body ?: throw IOException("Empty download response")
                val append = response.code == 206
                if (append && contentRangeStart(response.header("Content-Range")) != have) { dropPart(); return@use true }
                val newTag = response.header("ETag")?.trim()?.takeIf { it.isNotEmpty() && !it.startsWith("W/") }
                // A resumed answer from a different version than the one the partial bytes came from is never appended.
                if (append && knownTag != null && newTag != null && newTag != knownTag) { dropPart(); return@use true }
                if (!append) { if (newTag != null) tag.writeText(newTag) else tag.delete() }
                val base = if (append) have else 0L
                val remaining = body.contentLength()
                val total = if (remaining >= 0) base + remaining else -1L
                var downloaded = base
                body.byteStream().use { src ->
                    FileOutputStream(part, append).use { dst ->
                        val buf = ByteArray(65536)
                        var n: Int
                        while (src.read(buf).also { n = it } != -1) {
                            j.check()
                            downloaded += n
                            require(downloaded <= maxBytes) { "Archive is too large" }
                            require(expectedBytes <= 0 || downloaded <= expectedBytes) { "The server sent more than the pinned file size" }
                            dst.write(buf, 0, n)
                            // With no Content-Length the pinned size stands in, so progress (and a caller's disk and stall checks) still runs.
                            val denominator = if (total > 0) total else expectedBytes
                            if (denominator > 0) onState(DownloadState.Downloading((downloaded.toFloat() / denominator).coerceIn(0f, 1f)))
                        }
                    }
                }
                if (total >= 0 && total != downloaded) throw IOException(DownloadMessages.INCOMPLETE)
                // A body that ends early with no length to compare against: keep the partial file and let the caller resume it.
                if (total < 0 && expectedBytes > 0 && downloaded < expectedBytes) throw IOException(DownloadMessages.INCOMPLETE)
                false
            }
            if (again) {
                if (++restarts > 2) throw IOException(DownloadMessages.CANNOT_RESUME)
                continue
            }
            finishPart(part, dest)
            tag.delete()
            return
        }
    }

    private fun finishPart(part: File, dest: File) {
        dest.delete()
        if (!part.renameTo(dest)) throw IOException("Could not store the downloaded file")
    }

    /** First byte of `Content-Range: bytes 100-199/200`, or -1 when absent or unreadable. */
    private fun contentRangeStart(header: String?): Long =
        header?.let { Regex("""bytes\s+(\d+)-""").find(it)?.groupValues?.get(1)?.toLongOrNull() } ?: -1L

    /** Staged extraction rejects traversal (including sibling prefixes) and links. */
    fun extractTarBz2(archive: File, outDir: File, checkCancelled: () -> Unit = {}) {
        outDir.mkdirs()
        val root = outDir.canonicalFile.toPath()
        var expanded = 0L
        TarArchiveInputStream(BZip2CompressorInputStream(BufferedInputStream(FileInputStream(archive)))).use { tar ->
            generateSequence { tar.nextEntry }.forEach { entry ->
                checkCancelled()
                val dest = File(outDir, entry.name)
                require(dest.canonicalFile.toPath().startsWith(root)) { "Path traversal: ${entry.name}" }
                require(entry.isDirectory || entry.isFile) { "Links and special archive entries are unsupported" }
                require(!entry.isSymbolicLink && !entry.isLink) { "Archive links are unsupported" }
                if (entry.isDirectory) dest.mkdirs()
                else {
                    dest.parentFile?.mkdirs()
                    FileOutputStream(dest).use { dst ->
                        val buf = ByteArray(65536)
                        var n: Int
                        while (tar.read(buf).also { n = it } != -1) {
                            checkCancelled()
                            expanded += n
                            require(expanded <= 4L * 1024 * 1024 * 1024) { "Extracted model is too large" }
                            dst.write(buf, 0, n)
                        }
                    }
                }
            }
        }
    }
}

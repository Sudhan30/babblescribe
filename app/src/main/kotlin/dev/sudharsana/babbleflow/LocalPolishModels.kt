package dev.sudharsana.babbleflow

/**
 * One downloadable on phone polishing model (design onphone-polishing section 2). [id] is frozen once released: saved flows will name it.
 * [urls] are tried in order, and every host must serve the same bytes: the size and [sha256] are the trust anchor, not the host.
 */
data class LocalPolishModel(
    val id: String,
    val displayName: String,
    val urls: List<String>,
    val bytes: Long,
    val sha256: String,
    val minTotalMemBytes: Long,
    /** Part of the cache revision (design section 8): a new prompt or script rule re-polishes with the same model file. */
    val promptVersion: String,
    /** File extension without the dot: the runtime reads the file by its format, and a later tier may use another one. */
    val extension: String = "litertlm",
    /** 1 is the fastest model in the catalog. The speed label and the list order come from it ([LocalPolishChoice.speedLabel]); it is never shown as a number. */
    val speedRank: Int = 1,
    val licence: LocalPolishLicence = LocalPolishLicence.APACHE_2,
    /** Base language codes the model passed. Empty means every language. */
    val languages: Set<String> = emptySet(),
    /** Style ids the model passed. Always contains [PolishStyles.LIGHT]. */
    val styles: Set<String> = setOf(PolishStyles.LIGHT),
    /** Send `enable_thinking = false` with every message and strip any thinking text from the reply. */
    val thinkingOff: Boolean = false,
    /** Close and load the engine again for every request: these models carry state from one conversation to the next in this runtime. */
    val freshEnginePerTake: Boolean = false,
    /** The backend the pinned file was measured on. The other one is only the fallback when this one fails to load. */
    val preferredBackend: LocalPolishBackend = LocalPolishBackend.GPU,
) {
    init {
        require(id.isNotEmpty() && id.all { it.isLetterOrDigit() || it == '-' || it == '_' }) { "Unsafe model id" }
        require(urls.isNotEmpty() && urls.all { it.startsWith("https://") }) { "A polishing model downloads over HTTPS only" }
        require(extension.isNotEmpty() && extension.all { it.isLetterOrDigit() }) { "Unsafe file extension" }
        require(speedRank >= 1) { "Speed rank starts at 1" }
        require(PolishStyles.LIGHT in styles) { "Every polishing model handles the Light style" }
        require(languages.all { it.isNotEmpty() && it == it.lowercase() && it.none { c -> c == '-' || c == '_' } }) { "Languages are lower case base codes" }
        require(bytes > 0 && Regex("[0-9a-f]{64}").matches(sha256)) { "A polishing model is pinned by size and a lower case SHA-256" }
    }
    /** The file name on the phone: `<id>.<extension>`, never the host's name. */
    val fileName get() = "$id.$extension"
}

enum class LocalPolishLicence { APACHE_2, LFM_OPEN }

object LocalPolishModels {
    private const val GIB = 1024L * 1024 * 1024
    /** Gemma 4 E2B, the generic LiteRT LM file, pinned to a Hugging Face repo commit so a later upload cannot change what the app accepts. */
    val GEMMA_4_E2B = LocalPolishModel(
        id = "gemma-4-e2b-it-litertlm-1",
        displayName = "Gemma 4 E2B",
        // The owner controlled mirror (design section 3, a second host) is added here once the owner creates it; the hash is the same.
        urls = listOf("https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm/resolve/3d48132a00cf76de57d926de30f5c5c5ed9b8c0d/gemma-4-E2B-it.litertlm"),
        bytes = 2_588_147_712L,
        sha256 = "181938105e0eefd105961417e8da75903eacda102c4fce9ce90f50b97139a63c",
        minTotalMemBytes = (5.5 * GIB).toLong(),
        promptVersion = PolishPrompts.PHONE_VERSION,
        speedRank = 1,
    )
    /**
     * Every model the app can download, each pinned by URL revision, size and SHA-256 and gated by its own memory floor. More than one entry is
     * expected (tiers by phone class): nothing in the downloader, the marker or the gate assumes a single model. Ids are unique and frozen.
     */
    /** Gemma 4 E4B, the larger file for phones with 8 GB or more (the server's model family: better with self corrections than E2B). */
    val GEMMA_4_E4B = LocalPolishModel(
        id = "gemma-4-e4b-it-litertlm-1",
        displayName = "Gemma 4 E4B",
        urls = listOf("https://huggingface.co/litert-community/gemma-4-E4B-it-litert-lm/resolve/71064b01bd5e2bfd9a5f9dd52df86ae4800138c1/gemma-4-E4B-it.litertlm"),
        bytes = 3_659_530_240L,
        sha256 = "0b2a8980ce155fd97673d8e820b4d29d9c7d99b8fa6806f425d969b145bd52e0",
        // 8 GB phones report about 7.3 to 7.7 GiB of total memory.
        minTotalMemBytes = 7L * GIB,
        promptVersion = PolishPrompts.PHONE_VERSION,
        speedRank = 2,
        // Measured 2026-11-20 (design polish-model-choice section 5.1): Polished 97 of 100 clears the 95 percent bar. Custom stays off the phone.
        styles = setOf(PolishStyles.LIGHT, PolishStyles.POLISHED),
    )
    val ALL = listOf(GEMMA_4_E2B, GEMMA_4_E4B)
    fun find(id: String?): LocalPolishModel? = ALL.firstOrNull { it.id == id }
}

/** What the gate needs to know about a phone. Built from the system in one place; tests give any phone they like. */
data class LocalPolishDevice(val abis: List<String>, val totalMemBytes: Long, val freeStorageBytes: Long)

enum class LocalPolishGateResult { OK, UNSUPPORTED_ABI, NOT_ENOUGH_MEMORY, NOT_ENOUGH_STORAGE }

/** Design section 4: ABI, memory and storage gates, evaluated by one pure function. The speed test is the real check and comes later. */
object LocalPolishGate {
    const val SPARE_STORAGE_BYTES = 1024L * 1024 * 1024
    const val ABI = "arm64-v8a"

    /**
     * The tier for a phone: the largest catalog model whose memory floor the phone meets (E4B from 7 GiB, E2B from 5.5 GiB), or null below
     * the smallest floor or off arm64, where polishing stays rule based. Storage is not part of the pick: [check] reports it for that model.
     */
    fun pick(device: LocalPolishDevice, models: List<LocalPolishModel> = LocalPolishModels.ALL): LocalPolishModel? =
        if (ABI !in device.abis) null else models.sortedByDescending { it.minTotalMemBytes }.firstOrNull { device.totalMemBytes >= it.minTotalMemBytes }

    fun check(model: LocalPolishModel, device: LocalPolishDevice, modelAlreadyOnPhone: Boolean = false): LocalPolishGateResult = when {
        ABI !in device.abis -> LocalPolishGateResult.UNSUPPORTED_ABI
        device.totalMemBytes < model.minTotalMemBytes -> LocalPolishGateResult.NOT_ENOUGH_MEMORY
        !modelAlreadyOnPhone && device.freeStorageBytes < model.bytes + SPARE_STORAGE_BYTES -> LocalPolishGateResult.NOT_ENOUGH_STORAGE
        else -> LocalPolishGateResult.OK
    }
}

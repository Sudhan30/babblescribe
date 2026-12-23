package dev.sudharsana.babbleflow

import android.app.ActivityManager
import android.content.Context
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** What the phone step needs from the engine side, so the step is tested with a fake and runs on [LocalPolishClient] in the app. */
internal interface LocalPhoneRunner {
    /** The installed file of [modelId] made loadable (the marker check, a re-hash when it is stale), or false. */
    suspend fun verified(modelId: String): Boolean
    /**
     * Whether the installed file's marker is already current. It never hashes the file and never takes the model's file lock, so it can run beside a real
     * request. The polishing warm-up sends only when this is true: a stale marker is left for the real request to re-hash.
     */
    suspend fun ready(modelId: String): Boolean
    /** The engine in `:polish` answered a request recently enough that it is probably still loaded. */
    fun engineProbablyWarm(): Boolean
    /**
     * [polish] for the warm-up: [beforeSend] is asked inside the connection's lock, just before the send, and false sends nothing. A runner with no lock
     * to wait for may ignore it.
     */
    suspend fun polishGuarded(modelId: String, system: String, user: String, maxTokens: Int, deadlineMs: Long, beforeSend: () -> Boolean): LocalPolishHost.Result =
        polish(modelId, system, user, maxTokens, deadlineMs)
    suspend fun polish(modelId: String, system: String, user: String, maxTokens: Int, deadlineMs: Long): LocalPolishHost.Result
    /** The phone as it is now: heat, battery, battery saver, free memory. */
    fun conditions(): LocalPolishPlan.Conditions
}

/**
 * How one on phone request went, from the host's own answer (onphone-speed S1a). Durations and the processor only: no text.
 * [warm] is the host's word that its engine was already running when the request arrived.
 */
data class LocalReplyTimings(val engineStartMs: Long, val firstTokenMs: Long, val totalMs: Long, val tokensPerSecond: Double?, val warm: Boolean, val backend: LocalPolishBackend?, val reused: Boolean = false)

/** The polished section and one [LocalReplyTimings] per request that answered, in order. A section cut into pieces has several. */
class LocalPhoneAnswer(val text: String, val timings: List<LocalReplyTimings>)

/** A failure of the phone step. [reason] is a short code the note's notice reads; it never holds text. */
class PhoneStepFailure(kind: String, val reason: String) : CleanupFailure(kind)

/** Picks the model of the This phone step from what the phone can run and what is installed. */
internal object LocalPhoneModel {
    /** Reads the phone. A test replaces it, because the emulated phone has no real memory figure. */
    @Volatile internal var deviceProvider: (Context) -> LocalPolishDevice = ::device

    fun device(c: Context): LocalPolishDevice {
        val memory = ActivityManager.MemoryInfo().also { (c.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).getMemoryInfo(it) }
        val free = runCatching { android.os.StatFs(c.filesDir.path).availableBytes }.getOrDefault(0L)
        // Only the primary ABI counts: an x86_64 device lists arm64-v8a second, reached through a translation layer that cannot run these models (see NativeEngine).
        return LocalPolishDevice(NativeEngine.deviceAbis().take(1), memory.totalMem, free)
    }

    /**
     * The model the user chose on the This phone step ([savedId], its `FlowStep.model`) when it is in the catalog, fits this phone and is installed.
     * Otherwise the tier for this phone (the largest model its memory allows), but an installed model that the phone can also run wins over a tier that
     * is not installed yet: a user who downloaded the smaller one keeps polishing. A blank or unknown [savedId] reads as automatic. Null when no catalog
     * model fits (off arm64 or too little memory).
     */
    fun choose(device: LocalPolishDevice, models: List<LocalPolishModel> = LocalPolishModels.ALL, savedId: String? = null, installed: (LocalPolishModel) -> Boolean): LocalPolishModel? {
        val tier = LocalPolishGate.pick(device, models) ?: return null
        savedId?.takeIf { it.isNotBlank() }?.let { id ->
            models.firstOrNull { it.id == id }?.takeIf { fits(it, device) && installed(it) }?.let { return it }
        }
        val fitting = models.filter { device.totalMemBytes >= it.minTotalMemBytes }.sortedByDescending { it.minTotalMemBytes }
        return fitting.firstOrNull(installed) ?: tier
    }

    /** The ABI and memory rules of [LocalPolishGate]; storage does not matter for a model that is already on the phone. */
    fun fits(model: LocalPolishModel, device: LocalPolishDevice): Boolean = LocalPolishGate.check(model, device, modelAlreadyOnPhone = true) == LocalPolishGateResult.OK

    /** The model id the This phone step of the polishing flow holds, or null when the flow has no phone step or it is automatic (blank). */
    fun savedId(c: Context): String? = PolishFlows.load(c).steps.firstOrNull { it.isPhone }?.model?.takeIf { it.isNotBlank() }

    fun chooseId(c: Context): String? {
        val downloader = LocalModelDownloader(c.filesDir, File(c.cacheDir, "litertlm"))
        return choose(deviceProvider(c), savedId = savedId(c)) { downloader.isReady(it) }?.id
    }
}

/** The runner of the app: the bound `:polish` service. */
internal class ServiceRunner(private val context: Context, private val client: LocalPolishClient = LocalPolishClient.shared(context)) : LocalPhoneRunner {
    private val downloader get() = LocalModelDownloader(context.filesDir, File(context.cacheDir, "litertlm"))
    override suspend fun verified(modelId: String) = LocalPolishModels.find(modelId)?.let { client.verified(it, downloader) } ?: false
    override suspend fun ready(modelId: String) = LocalPolishModels.find(modelId)?.let { m -> kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { downloader.isReady(m) } } ?: false
    override fun engineProbablyWarm() = client.probablyWarm()
    override suspend fun polishGuarded(modelId: String, system: String, user: String, maxTokens: Int, deadlineMs: Long, beforeSend: () -> Boolean) =
        client.polish(modelId, system, user, maxTokens, deadlineMs, beforeSend)
    override suspend fun polish(modelId: String, system: String, user: String, maxTokens: Int, deadlineMs: Long) = client.polish(modelId, system, user, maxTokens, deadlineMs)
    override fun conditions() = LocalPolishConditions.read(context)
}

/**
 * One section of the This phone step (design onphone-polishing sections 7 to 9): the Light prompt with the phone's script and correction rules, or the Polished prompt
 * with the same rules when the chosen style is Polished and the model passed it ([PolishPrompts.phoneFor]). The section is cut into pieces of at most [LocalPolishPlan.SECTION_CHARS] characters, and further until each piece, with
 * its answer budget, fits the engine's window ([LocalPolishPlan.fit]); each piece is polished and checked like a cloud answer (script, negation,
 * numbers) and the pieces join back with the whitespace they were cut at. If any piece fails, the whole section keeps its original words.
 * No text is logged or stored here.
 */
internal class LocalPhoneStep(private val runner: LocalPhoneRunner, private val catalog: (String) -> LocalPolishModel? = LocalPolishModels::find) {
    /** The decode speed of the last answered piece, for the next deadline. Per process. */
    @Volatile private var tokensPerSecond: Double? = null
    /** True once an engine has answered in this process lifetime: the first piece after a start gets the engine start time on top. */
    @Volatile private var warm = false

    suspend fun polish(modelId: String?, section: CleanupSection, language: String, dictionary: List<String>, styleId: String = PolishStyles.LIGHT): LocalPhoneAnswer {
        if (section.target.isBlank()) return LocalPhoneAnswer(section.target, emptyList()) // nothing to polish, nothing to ask
        val model = modelId?.let(catalog) ?: throw PhoneStepFailure(TextFailure.UNCONFIGURED, "needs_model")
        LocalPolishPlan.skip(runner.conditions())?.let { skip ->
            // The step cools for five minutes (the executor reads a 429 with a wait that way), and the note says why.
            throw CleanupHttpException(429, "busy", "phone:" + skip.name, retryAfterMs = COOL_MS)
        }
        if (!runner.verified(model.id)) throw PhoneStepFailure(TextFailure.UNCONFIGURED, "needs_model")
        val system = PolishPrompts.phoneFor(styleId, model)
        val render = { s: CleanupSection -> userMessage(s, language, dictionary) }
        val capped = FaithfulCleanup.sections(sequenceOf(section.target), LocalPolishPlan.SECTION_CHARS).toList()
            .let { p -> p.mapIndexed { i, s -> s.copy(before = if (i == 0) section.before else s.before, after = if (i == p.lastIndex) section.after else s.after) } }
        val pieces = LocalPolishPlan.fit(capped.asSequence(), system, render).toList()
        val out = StringBuilder()
        val timings = mutableListOf<LocalReplyTimings>()
        for (piece in pieces) {
            // A piece of only whitespace has nothing to polish and keeps its text.
            if (piece.target.isBlank()) { out.append(piece.target); continue }
            val chars = piece.target.codePointCount(0, piece.target.length)
            val result = runner.polish(model.id, system, render(piece), LocalPolishPlan.maxOutputTokens(chars), LocalPolishPlan.deadlineMs(chars, tokensPerSecond, !warm || model.freshEnginePerTake, LocalPolishPlan.estimateTokens(system) + LocalPolishPlan.estimateTokens(render(piece))))
            val reply = when (result.kind) {
                LocalPolishHost.Kind.OK -> result.reply!!
                LocalPolishHost.Kind.NOT_INSTALLED -> throw PhoneStepFailure(TextFailure.UNCONFIGURED, "needs_model")
                LocalPolishHost.Kind.TIMEOUT -> { warm = false; tokensPerSecond = null; throw PhoneStepFailure("timeout", "timeout") }
                // Another run holds the engine: wait a moment and ask again (the executor does that for a short rate limit), never "step dead for the run".
                LocalPolishHost.Kind.BUSY -> throw CleanupHttpException(429, "busy", "phone:busy", retryAfterMs = BUSY_WAIT_MS)
                // A cancel that was not this run's (the engine was cancelled for another run) is an ordinary failure of this step. Only a cancelled run is cancelled.
                LocalPolishHost.Kind.CANCELLED -> { currentCoroutineContext().ensureActive(); throw PhoneStepFailure("unavailable", "unavailable") }
                // The client already waited for the leaving process and asked a fresh one; reaching here means that failed too: an ordinary step failure.
                LocalPolishHost.Kind.PROCESS_DIED, LocalPolishHost.Kind.SHUTTING_DOWN -> { warm = false; tokensPerSecond = null; throw PhoneStepFailure("unavailable", "unavailable") }
                LocalPolishHost.Kind.ENGINE_FAILED, LocalPolishHost.Kind.REFUSED, LocalPolishHost.Kind.TOO_LARGE -> throw PhoneStepFailure("unavailable", "unavailable")
            }
            // The host's answer is what is reported. The forecast for the next deadline is that the engine now runs (it is until the host idles out).
            timings += LocalReplyTimings(result.engineStartMs, reply.firstTokenMs, reply.totalMs, reply.tokensPerSecond, result.warm, result.backend, reply.reused)
            warm = true
            // A speed from a short reply says nothing (a few steps at a startup burst), and a wild one would make the next deadlines absurdly tight or loose.
            reply.tokensPerSecond?.takeIf { (reply.decodeTokens ?: 0) >= MIN_TOKENS_FOR_SPEED }?.let { tokensPerSecond = it.coerceIn(MIN_TOKENS_PER_SECOND, MAX_TOKENS_PER_SECOND) }
            // Checked like any answer: script guard, negation, numbers, lost words. A refusal keeps the whole section's original words (an IllegalArgumentException is "rejected").
            val polished = FaithfulCleanup.validate(piece.target, reply.text)
            requireWords(piece.target, polished)
            // The cut kept the whitespace it fell on at the edges of the pieces; the model trims its answer, so the edges are put back as they were.
            out.append(piece.target.takeWhile { it.isWhitespace() }).append(polished.trim()).append(piece.target.takeLastWhile { it.isWhitespace() })
        }
        // Whatever the cutting dropped at the edges (a blank piece at the end is never made a piece) is put back as it was.
        val lead = section.target.takeWhile { it.isWhitespace() }; val trail = section.target.takeLastWhile { it.isWhitespace() }
        // Only what is missing is added: the pieces already kept part of it (the space after a last word, say).
        for (k in lead.length downTo 0) if (out.startsWith(lead.substring(lead.length - k))) { out.insert(0, lead.substring(0, lead.length - k)); break }
        for (k in trail.length downTo 0) if (out.endsWith(trail.substring(0, k))) { out.append(trail.substring(k)); break }
        return LocalPhoneAnswer(out.toString(), timings)
    }

    /** The lost words check of a section sent on its own, as for a connection: the small model can end a reply early and say nothing about it. */
    private suspend fun requireWords(said: String, polished: String) {
        // A take recognised in kana and written with kanji keeps too few characters to be matched. It is excused only when the reply still has at
        // least half as many characters and the end of the take, so one that left out much of the middle is not.
        if (PostProcessor.rewrittenFromKana(said, polished) && polished.any { Character.UnicodeScript.of(it.code) == Character.UnicodeScript.HAN } &&
            2 * AlignedSectionCheck.words(polished).size >= AlignedSectionCheck.words(said).size && AlignedSectionCheck.endKept(said, polished)) return
        val run = currentCoroutineContext()
        AlignedSectionCheck.requireAlone(said, polished, checkNegation = true) { run.ensureActive() }
    }

    private fun userMessage(s: CleanupSection, language: String, dictionary: List<String>): String =
        JSONObject().put("target", s.target).put("before_context", s.before).put("after_context", s.after)
            .put("language", language).put("dictionary", JSONArray(dictionary.take(100).map { it.take(100) })).toString()

    companion object {
        const val COOL_MS = 300_000L
        /** Another run is using the engine: ask again shortly. Within the executor's short wait, so it asks once more before giving up on the step. */
        const val BUSY_WAIT_MS = 1_000L
        const val MIN_TOKENS_FOR_SPEED = 16
        const val MIN_TOKENS_PER_SECOND = 1.0
        const val MAX_TOKENS_PER_SECOND = 200.0
    }
}

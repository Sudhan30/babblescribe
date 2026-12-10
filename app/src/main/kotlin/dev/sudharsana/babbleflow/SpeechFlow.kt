package dev.sudharsana.babbleflow

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

/** What the flow does when a provider answers with no text. */
enum class OnEmpty(val wire: String) {
    STOP("stop"), TRY_NEXT("try_next");

    companion object {
        fun parse(wire: String?) = entries.firstOrNull { it.wire == wire } ?: STOP
    }
}

internal const val PHONE_TARGET = "phone"

/**
 * One place audio may go. [target] is [PHONE_TARGET] or a connection id; [model] and [language] belong to the step.
 * [addedAt] is the consent record: the moment the user put this provider in their flow.
 */
data class FlowStep(
    val target: String,
    val enabled: Boolean = true,
    val skipInPrivate: Boolean = false,
    val languages: Set<String>? = null,
    val addedAt: Long,
    /** The provider's address changed: the step keeps its place but gets no audio until the user agrees again. */
    val held: Boolean = false,
    /** Version 2: a stable step id, the model chosen on the step and the language hint. A version 1 step has the defaults. */
    val id: String = "s-$target",
    val model: String = "",
    val language: String = "auto",
) {
    val isPhone get() = target == PHONE_TARGET

    /** Enabled and not held: the only steps routing may use. */
    val active get() = enabled && !held

    /** Version 1 writes are byte for byte what older builds wrote; [v2] adds the step id, model and language. */
    fun json(v2: Boolean = false) = JSONObject().put("target", target).put("enabled", enabled).put("skip_in_private", skipInPrivate)
        .put("added_at", addedAt).put("held", held).apply {
            languages?.let { put("languages", JSONArray(it.toList())) }
            if (v2) put("id", id).put("model", model).put("language", language)
        }

    companion object {
        fun fromJson(j: JSONObject) = FlowStep(
            j.getString("target"), j.optBoolean("enabled", true), j.optBoolean("skip_in_private"),
            j.optJSONArray("languages")?.let { a -> (0 until a.length()).map { a.getString(it) }.toSet() },
            j.optLong("added_at"), j.optBoolean("held"),
            j.optString("id").ifBlank { "s-" + j.getString("target") }, j.optString("model"), j.optString("language", "auto").ifBlank { "auto" },
        )
    }
}

/** The user's ordered list of speech steps. Stored as one JSON string under `speech_flow_v2`. */
data class SpeechFlow(
    val version: Int = 1,
    val steps: List<FlowStep>,
    val onEmpty: OnEmpty = OnEmpty.STOP,
    val cloudAllowed: Boolean = true,
) {
    /** The first enabled step: the one the legacy single-selection prefs mirror. */
    val primary get() = steps.firstOrNull { it.active }

    /** Writes version 1 unless the flow itself is version 2 or [version] asks for it, so the stored `speech_flow` pref never changes. */
    fun json(version: Int = this.version) = JSONObject().put("version", version).put("steps", JSONArray().apply { steps.forEach { put(it.json(version == 2)) } })
        .put("on_empty", onEmpty.wire).put("cloud_allowed", cloudAllowed)

    companion object {
        fun fromJson(j: JSONObject): SpeechFlow {
            val version = j.optInt("version", 1)
            require(version == 1 || version == 2) { "Unknown speech flow version" }
            val steps = j.getJSONArray("steps").let { a -> (0 until a.length()).map { FlowStep.fromJson(a.getJSONObject(it)) } }
            return SpeechFlow(version, steps, OnEmpty.parse(j.optString("on_empty")), j.optBoolean("cloud_allowed", true))
        }
    }
}

/** Owner decision: a flow of two or more steps ends on the phone when a model is downloaded. Audio never leaves the device there. */
fun withLastResort(flow: SpeechFlow, phoneModelAvailable: Boolean): SpeechFlow =
    if (flow.steps.count { it.active } < 2 || !phoneModelAvailable || flow.steps.any { it.isPhone }) flow
    else flow.copy(steps = flow.steps + FlowStep(PHONE_TARGET, addedAt = 0))

/** The step at [from] moved to [to] (clamped to the list). Out of range or no move returns the same flow. */
fun SpeechFlow.moved(from: Int, to: Int): SpeechFlow {
    val target = to.coerceIn(0, (steps.size - 1).coerceAtLeast(0))
    if (from !in steps.indices || from == target) return this
    return copy(steps = steps.toMutableList().apply { add(target, removeAt(from)) })
}

/** Sets whether the step at [index] sits out private takes. */
fun SpeechFlow.withSkipInPrivate(index: Int, on: Boolean): SpeechFlow =
    copy(steps = steps.mapIndexed { i, step -> if (i == index) step.copy(skipInPrivate = on) else step })

fun SpeechFlow.withEnabled(index: Int, on: Boolean): SpeechFlow =
    copy(steps = steps.mapIndexed { i, step -> if (i == index) step.copy(enabled = on) else step })

fun SpeechFlow.without(index: Int): SpeechFlow = copy(steps = steps.filterIndexed { i, _ -> i != index })

/** "Flow · ElevenLabs, then Groq, then this phone": the enabled steps, including the automatic last resort. */
internal fun flowSummary(c: Context, flow: SpeechFlow, connections: List<Connection>, phoneAvailable: Boolean): String {
    val steps = withLastResort(flow, phoneAvailable).steps.filter { it.active }
    if (steps.isEmpty()) return c.getString(R.string.settings_speech_flow_none)
    val names = steps.mapIndexed { i, step ->
        if (step.isPhone) c.getString(if (i == 0) R.string.settings_speech_step_phone_first else R.string.settings_speech_step_phone)
        else connections.firstOrNull { it.id == step.target }?.name ?: c.getString(R.string.settings_speech_step_removed)
    }
    return c.getString(R.string.settings_speech_flow_prefix, names.reduce { a, b -> c.getString(R.string.settings_speech_flow_then, a, b) })
}

/** A fresh step id. A connection can hold several steps, so the id cannot follow the target. */
internal fun newStepId(prefix: String) = prefix + "-" + java.util.UUID.randomUUID().toString().take(8)

/** The profile a speech step runs: its connection plus the step's own model and language. The paired server falls back to its default model. */
internal fun speechProfile(connection: Connection, step: FlowStep): ProviderProfile =
    connection.asProfile(Task.SPEECH, step.model.ifBlank { if (connection.kind == ConnectionKind.PAIRED) PAIRED_DEFAULT_MODEL else "" }, step.language)

object SpeechFlows {
    const val KEY = "speech_flow_v2"
    /** The version 1 flow older builds wrote. Read once by the migration planner, never written again. */
    const val LEGACY_KEY = "speech_flow"
    const val HELD_FLOW = "Your speech flow needs your OK. Open Speech flow."

    fun load(c: Context): SpeechFlow {
        RoutingMigration.ensure(c)
        return read(c.appPrefs())
    }

    /** The stored flow. An absent or unreadable one keeps audio on the phone. */
    internal fun read(p: SharedPreferences): SpeechFlow =
        p.getString(KEY, null)?.let { runCatching { SpeechFlow.fromJson(JsonGuard.objectValue(it)) }.getOrNull() }?.takeIf { it.version == 2 }
            ?: SpeechFlow(2, listOf(FlowStep(PHONE_TARGET, addedAt = 0)))

    /** The pure core of the planner: the effective version 1 flow from the legacy keys, with no write. */
    internal fun legacyV1From(storedJson: String?, useLocal: Boolean, selectedSpeech: String?, now: Long): SpeechFlow =
        resolveV1(parseStored(storedJson), legacyTargetOf(useLocal, selectedSpeech), now)

    private fun parseStored(json: String?): SpeechFlow? =
        json?.let { runCatching { SpeechFlow.fromJson(JsonGuard.objectValue(it)) }.getOrNull() }?.takeIf { it.version == 1 }

    /** Returns [stored] itself when it agrees with the legacy selection; otherwise a flow derived from the selection. */
    private fun resolveV1(stored: SpeechFlow?, legacy: String?, now: Long): SpeechFlow {
        if (stored != null && (stored.primary?.target == legacy || (stored.primary == null && legacy == PHONE_TARGET && stored.steps.any { it.held }))) return stored
        val step = stored?.steps?.firstOrNull { it.target == legacy }?.copy(enabled = true)
            ?: legacy?.let { FlowStep(it, addedAt = now) } // the old selection was the user's explicit choice
        return SpeechFlow(
            steps = listOfNotNull(step), onEmpty = stored?.onEmpty ?: OnEmpty.STOP, cloudAllowed = stored?.cloudAllowed ?: true,
        )
    }

    private fun legacyTargetOf(useLocal: Boolean, selected: String?): String? =
        if (useLocal) PHONE_TARGET else selected?.takeIf { it.isNotBlank() }

    /** Whether the on-phone speech engine can load in this build. A seam so a JVM test can say yes; the app never changes it. */
    @Volatile internal var nativeAvailable: () -> Boolean = { NativeEngine.available }

    /**
     * Whether a phone model is ready for the last resort. With a [language] (a route captured for the language pair) the question is whether
     * an installed model serves that language; without one it is today's check of the active model.
     */
    fun phoneModelAvailable(c: Context, language: String? = null): Boolean = phoneModelInstalled(c, language) && nativeAvailable()

    /** [phoneModelAvailable] without the engine question: whether the model a take would use is on the phone. */
    private fun phoneModelInstalled(c: Context, language: String?): Boolean {
        if (language != null) return ModelForLanguage.pickInstalled(c, language) != null
        val model = MODEL_CATALOG.firstOrNull { it.archive == c.appPrefs().getString("model_name", "") } ?: return false
        return ModelDownloader.isInstalled(c, model)
    }

    /** What a take runs: the stored flow plus the on-phone last resort when it applies. Never stored. */
    fun effective(c: Context, language: String? = null): SpeechFlow =
        if (PhoneOnly.isOn(c)) phoneOnlyFlow(c, load(c), language) else withLastResort(load(c), phoneModelAvailable(c, language))

    /**
     * What a take runs while On this phone only is on: the phone steps only. A phone step whose model is not installed follows any
     * installed model (the recommended one first), in memory only: the saved flow and the chosen model are never rewritten.
     */
    internal fun phoneOnlyFlow(c: Context, flow: SpeechFlow, language: String? = null): SpeechFlow {
        val restricted = PhoneOnly.restrict(flow, on = true)
        // For a recording with a language the model is chosen by [ModelForLanguage.pick] when the step has none of its own, so no fallback model is written into the step.
        if (language != null) return restricted
        val fallback = (listOf(MODEL_CATALOG.firstOrNull { it.archive == RECOMMENDED_ARCHIVE }) + MODEL_CATALOG).filterNotNull().firstOrNull { ModelDownloader.isInstalled(c, it) }
        return restricted.copy(steps = restricted.steps.map { step ->
            if (runCatching { phoneModelFor(c, step) }.isSuccess || fallback == null) step else step.copy(model = fallback.archive)
        })
    }

    fun save(c: Context, requested: SpeechFlow) {
        val connections = Connections.all(c)
        // A step on a speech kind whose address no longer qualifies (a Gemini address moved off Google) can never run: drop it rather than fail every later write.
        // A connection that never speaks, or a missing one, still fails loudly below.
        val runnable = requested.steps.filter { step -> step.isPhone || connections.firstOrNull { it.id == step.target }?.let { !it.kind.speech || it.supports(Task.SPEECH) } != false }
        val flow = requested.copy(steps = if (runnable.size < requested.steps.size) ensureEnabledStep(runnable) else runnable)
        require(flow.steps.any { it.enabled }) { "Keep at least one speech step on" }
        require(flow.steps.map { it.id }.toSet().size == flow.steps.size) { "Each step needs its own id" }
        require(flow.steps.map { Triple(it.target, it.model, it.language) }.toSet().size == flow.steps.size) { "Each model can appear in the flow only once per connection" }
        for (step in flow.steps.filterNot { it.isPhone }) {
            val connection = connections.firstOrNull { it.id == step.target } ?: throw IllegalArgumentException("A connection in your flow no longer exists")
            require(connection.supports(Task.SPEECH)) { "${connection.name} is not a speech connection" }
            require(step.addedAt > 0) { "Add ${connection.name} to your flow before using it" }
            require(step.model.isNotBlank() || connection.kind == ConnectionKind.PAIRED) { "Choose a model for ${connection.name}" }
        }
        val primary = flow.primary // null when every enabled step is held: legacy readers then use the phone, never the held host
        val mirrored = if (primary == null || primary.isPhone) null else speechProfile(connections.first { it.id == primary.target }, primary)
        if (mirrored != null) mirrored.validate(SecureKeyStorage.profileApiKey(c, mirrored.id)) // fail before anything is written
        c.appPrefs().edit().putString(KEY, flow.json(2).toString()).apply()
        mirrorSpeech(c, mirrored)
    }

    /** Writes the legacy single selection prefs from the flow's first step so every older reader, and a downgraded build, keeps working. */
    internal fun mirrorSpeech(c: Context, profile: ProviderProfile?) {
        val prefs = c.appPrefs()
        if (profile == null) {
            prefs.edit().remove("selected_speech_profile").putBoolean("use_local", true).apply()
            return
        }
        val key = SecureKeyStorage.profileApiKey(c, profile.id); profile.validate(key)
        SecureKeyStorage.saveServerApiKey(c, key)
        prefs.edit().putString("selected_speech_profile", profile.id).putBoolean("use_local", false).putBoolean("server_enabled", true)
            .putString("server_url", profile.baseUrl).putString("server_model", profile.model).putString("server_language", profile.language)
            .putBoolean("server_allow_http", profile.allowHttp).putBoolean("server_allow_no_key", profile.allowNoKey).apply()
    }

    /**
     * Makes [connection] with [model] the whole flow. The step is the user's explicit choice, so it is stamped now. A step that is
     * already in the flow keeps its place data. Replaces every other step, so only a caller that really means "only this" may use it;
     * choosing a phone model goes through [usePhone] instead.
     */
    fun activate(c: Context, connection: Connection?, model: String, language: String = "auto") {
        val current = load(c)
        val target = connection?.id ?: PHONE_TARGET
        val existing = current.steps.firstOrNull { it.target == target && (connection == null || (it.model == model && it.language == language)) }
        val step = existing?.copy(enabled = true, held = false) ?: FlowStep(target, addedAt = System.currentTimeMillis(), id = newStepId("s"), model = model, language = language)
        save(c, current.copy(steps = listOf(step)))
    }

    /**
     * The user picked a phone model (the `model_name` pref already names it). Only the phone step changes: it is switched on, released
     * and follows that model. A flow with no phone step gains one at the end, or first when no other step is switched on. No other step is
     * ever removed, moved or released: phone steps need no consent, and cloud steps keep theirs.
     */
    fun usePhone(c: Context) {
        val current = load(c)
        val archive = c.appPrefs().getString("model_name", "").orEmpty()
        val i = current.steps.indexOfFirst { it.isPhone }
        val steps = if (i >= 0) {
            val old = current.steps[i]
            val clash = current.steps.withIndex().any { (n, s) -> n != i && s.isPhone && s.model.isBlank() && s.language == old.language }
            current.steps.mapIndexed { n, s -> if (n == i) s.copy(enabled = true, held = false, model = if (clash) archive else "") else s }
        } else {
            val phone = FlowStep(PHONE_TARGET, addedAt = 0)
            if (current.steps.none { it.active }) listOf(phone) + current.steps else current.steps + phone
        }
        if (steps != current.steps) save(c, current.copy(steps = steps))
    }

    /** True when [step] could run right now: a phone step with its model installed, or a connection step whose profile validates with its stored key. */
    internal fun stepCanRun(c: Context, step: FlowStep, connections: List<Connection>, language: String? = null, savedLanguages: Set<String>? = null): Boolean {
        if (language != null && step.languages != null && language !in step.languages) return false
        // No captured language: a take filters the step's own language list by the saved transcription languages ([StepFilters.skip]), and
        // sits the step out when none are saved or none is listed. Only a caller that passes them (the reader) asks for this.
        if (language == null && savedLanguages != null && step.languages != null && savedLanguages.none { it in step.languages }) return false
        if (step.isPhone) {
            if (language == null) return runCatching { phoneModelFor(c, step) }.isSuccess
            // A step with its own model runs only when that model is installed and lists the language; a step with none follows the pick rule.
            if (step.model.isBlank()) return ModelForLanguage.pickInstalled(c, language) != null
            return runCatching { phoneModelFor(c, step) }.getOrNull()?.let { language in it.languages } == true
        }
        if (PhoneOnly.isOn()) return false
        val connection = connections.firstOrNull { it.id == step.target && it.supports(Task.SPEECH) } ?: return false
        return runCatching { speechProfile(connection, step).validate(SecureKeyStorage.profileApiKey(c, connection.id)) }.isSuccess
    }

    /** The first step that is on, not held and able to run: what Home counts as "ready". */
    internal fun firstRunnable(c: Context, flow: SpeechFlow = if (PhoneOnly.isOn(c)) phoneOnlyFlow(c, load(c)) else load(c)): FlowStep? {
        val connections = Connections.all(c)
        return flow.steps.firstOrNull { it.active && stepCanRun(c, it, connections) }
    }

    /** [firstRunnable] for one language of the pair: the step language filters and the model language rule apply. */
    internal fun firstRunnable(
        c: Context, language: String?,
        flow: SpeechFlow = if (PhoneOnly.isOn(c)) phoneOnlyFlow(c, load(c), language) else load(c),
    ): FlowStep? {
        val connections = Connections.all(c)
        return flow.steps.firstOrNull { it.active && stepCanRun(c, it, connections, language) }
    }

    /**
     * Where speech runs, and which card says so: the one reader every screen that tells the user uses (see [speechChoice]). It gathers the
     * inputs and writes nothing. It never waits for the phone engine: it asks [NativeEngine.abiSupported] where a take asks [nativeAvailable],
     * because Home reads during composition and the voice keyboard reads when its panel opens, both on the main thread.
     * [language] is the language of a captured take (the language pair), [privateSession] reads `runs` for a private session.
     */
    internal fun choice(c: Context, language: String? = null, privateSession: Boolean = false): SpeechChoiceOutput {
        val flow = load(c)
        val phoneOnly = PhoneOnly.isOn(c)
        val connections = Connections.all(c)
        val supported = NativeEngine.abiSupported()
        // A take without a captured language filters by the saved transcription languages; the function itself knows nothing about languages.
        val saved = if (language == null) TranscriptionLanguages.saved(c.appPrefs()) else null
        return speechChoice(SpeechChoiceInput(flow, phoneOnly, supported && phoneModelInstalled(c, language), supported, privateSession) { step ->
            stepFacts(c, step, connections, language, saved, phoneOnly, supported)
        })
    }

    private fun stepFacts(c: Context, step: FlowStep, connections: List<Connection>, language: String?, saved: Set<String>?, phoneOnly: Boolean, supported: Boolean): StepFacts {
        if (step.isPhone) {
            // While On this phone only is on, a phone step follows any installed model, in memory only, as a take does ([phoneOnlyFlow]).
            val followed = if (phoneOnly) phoneOnlyFlow(c, SpeechFlow(2, listOf(step)), language).steps.first() else step
            return StepFacts(StepClass.PHONE, supported && stepCanRun(c, followed, connections, language, saved), speechStepName(c, followed, language).orEmpty())
        }
        // A connection that is gone, or no longer does speech, is dropped by [resolve] too.
        val connection = connections.firstOrNull { it.id == step.target && it.supports(Task.SPEECH) } ?: return StepFacts(StepClass.MISSING, false)
        val cls = when (PreviewRoute.of(false, connection)) {
            PreviewRoute.GPU_SERVER -> StepClass.PAIRED_SERVER
            PreviewRoute.OWN_NETWORK -> StepClass.OWN_NETWORK
            else -> StepClass.CLOUD
        }
        return StepFacts(cls, stepCanRun(c, step, connections, language, saved), speechStepName(c, step).orEmpty())
    }

    /**
     * The consent tap: puts the step (connection [connectionId], [model], [language]) at the end of the flow and stamps `addedAt`.
     * Nothing else may add a cloud step. The held step it names comes back in place with a fresh stamp, which is what
     * re-consenting after a host change means (each held step is confirmed on its own). A step already in the flow moves to the end with a fresh stamp.
     */
    fun addToFlow(c: Context, connectionId: String, model: String, language: String = "auto", now: Long = System.currentTimeMillis()) {
        val flow = load(c)
        // One consent releases the one step it names (its connection, model and language), never every held step of the connection: steps a
        // backup brought stay held until each is confirmed on its own.
        val same = { s: FlowStep -> s.target == connectionId && s.model == model && s.language == language }
        val skip = addedSkipInPrivate(flow, Connections.get(c, connectionId), connectionId, model, language)
        val unheld = flow.steps.map { if (same(it) && it.held) it.copy(held = false, addedAt = now, skipInPrivate = skip) else it }
        val fresh = freshStep(Connections.get(c, connectionId), connectionId, model, language, now).copy(skipInPrivate = skip)
        val steps = if (flow.steps.any { same(it) && it.held }) unheld
        else {
            val rest = unheld.filterNot { same(it) }
            // Phone steps with no installed model cannot answer, so a step added behind only those goes first and Home can be ready.
            if (rest.all { it.isPhone && !stepCanRun(c, it, emptyList()) }) listOf(fresh) + rest else rest + fresh
        }
        save(c, flow.copy(steps = steps))
    }

    /**
     * The step [addToFlow] adds. Google's free tier lets people review what it receives, so a new Gemini step keeps private takes
     * away from Google until the user turns that off; every other kind keeps the default (private takes allowed).
     */
    internal fun freshStep(connection: Connection?, connectionId: String, model: String, language: String, now: Long) =
        FlowStep(connectionId, addedAt = now, id = newStepId("s"), model = model, language = language, skipInPrivate = connection?.kind == ConnectionKind.GEMINI)

    /**
     * Whether the step [addToFlow] would leave for this connection, model and language sits out private takes. A new Gemini step does, and so does a
     * held Gemini step released through the consent sheet (a backup may have brought it without the flag). A step already in the flow otherwise keeps its own choice.
     */
    internal fun addedSkipInPrivate(flow: SpeechFlow, connection: Connection?, connectionId: String, model: String, language: String): Boolean {
        val gemini = connection?.kind == ConnectionKind.GEMINI
        val same = flow.steps.firstOrNull { it.target == connectionId && it.model == model && it.language == language }
        return when {
            same == null -> gemini
            same.held -> gemini || same.skipInPrivate
            else -> same.skipInPrivate
        }
    }

    /** Changes the model and language of the one step [stepId]. Nothing else in the flow changes, and it needs no new consent. */
    fun updateStep(c: Context, stepId: String, model: String, language: String) {
        val flow = load(c)
        require(flow.steps.any { it.id == stepId }) { "This step no longer exists" }
        save(c, flow.copy(steps = flow.steps.map { if (it.id == stepId) it.copy(model = model.trim(), language = language.trim().ifBlank { "auto" }) else it }))
    }

    /** Marks every stored step of [id] held inside [edit], editing the stored JSON directly: no validation of the rest of the flow. */
    internal fun holdInto(edit: SharedPreferences.Editor, p: SharedPreferences, id: String) {
        val json = runCatching { JsonGuard.objectValue(p.getString(KEY, null) ?: return) }.getOrNull() ?: return
        val steps = json.optJSONArray("steps") ?: return
        for (i in 0 until steps.length()) steps.optJSONObject(i)?.takeIf { it.optString("target") == id }?.put("held", true)
        edit.putString(KEY, json.toString())
    }

    /**
     * A flow that lost steps must still have something to run: when no step is switched on, the phone step is switched on (and released),
     * or added when the flow has none. The same rule [dropTarget] uses, so a flow never ends up with a duplicate phone step.
     */
    internal fun ensureEnabledStep(steps: List<FlowStep>): List<FlowStep> = when {
        steps.any { it.enabled } -> steps
        steps.any { it.isPhone } -> steps.map { if (it.isPhone) it.copy(enabled = true, held = false) else it }
        else -> steps + FlowStep(PHONE_TARGET, addedAt = 0)
    }

    /**
     * Drops every stored step of [id] inside [edit], editing the stored JSON directly: used when an edit leaves the connection unable to do speech.
     * Returns true when a step was removed. A flow left with no switched on step gets the phone ([ensureEnabledStep]).
     */
    internal fun removeInto(edit: SharedPreferences.Editor, p: SharedPreferences, id: String): Boolean {
        val json = runCatching { JsonGuard.objectValue(p.getString(KEY, null) ?: return false) }.getOrNull() ?: return false
        val flow = runCatching { SpeechFlow.fromJson(json) }.getOrNull()?.takeIf { it.version == 2 } ?: return false
        val kept = flow.steps.filter { it.target != id }
        if (kept.size == flow.steps.size) return false
        edit.putString(KEY, flow.copy(steps = ensureEnabledStep(kept)).json(2).toString())
        return true
    }

    /** The address of [connectionId] changed: keep its steps' places but stop routing to them until [addToFlow] runs again. */
    fun hold(c: Context, connectionId: String) {
        val flow = load(c)
        if (flow.steps.none { it.target == connectionId }) return
        save(c, flow.copy(steps = flow.steps.map { if (it.target == connectionId) it.copy(held = true) else it }))
    }

    /** Removes [id] from the flow. A flow left with no enabled step gains the phone; steps whose connection is gone are pruned. */
    fun dropTarget(c: Context, id: String) {
        val flow = load(c)
        val existing = Connections.all(c).filter { it.id != id }.map { it.id }.toSet()
        val kept = flow.steps.filter { it.isPhone || it.target in existing }
        val next = ensureEnabledStep(kept)
        if (next != flow.steps) save(c, flow.copy(steps = next))
    }

    /**
     * Builds engines for the enabled steps, capturing each key now. A step that cannot run is dropped; when none
     * can, the first problem is thrown with the wording a single selection has always shown.
     */
    internal fun resolve(c: Context, flow: SpeechFlow, run: FlowRun? = null, language: String? = null): List<RouteStep> {
        val connections = Connections.all(c)
        var firstProblem: Throwable? = null
        val steps = flow.steps.filter { it.active }.mapNotNull { step ->
            runCatching { routeStep(c, step, connections, language) }.onFailure {
                if (firstProblem == null) firstProblem = it
                // A step that cannot run still shows in History, so a missing key is never silent.
                val connection = connections.firstOrNull { x -> x.id == step.target }
                run?.observeTrouble(if (step.isPhone) FlowNotice.PHONE_NAME else connection?.name?.trim()?.take(40) ?: step.target, FlowNotice.Reason.SETUP)
                run?.record(SpeechStepRow(1, 1, connection?.name ?: if (step.isPhone) "This phone" else step.target, step.model,
                    SpeechStepRow.SKIPPED, if (step.isPhone) SpeechStepRow.SETUP_PHONE else "setup", null, 0, 0, false))
            }.getOrNull()
        }
        if (steps.isEmpty()) {
            // On this phone only: the one honest answer is to get a model, never a hint about connections.
            if (PhoneOnly.isOn()) throw ModelUnavailable(PhoneOnly.NO_MODEL)
            if (firstProblem == null && flow.steps.any { it.enabled && it.held }) throw IllegalStateException(HELD_FLOW)
            throw firstProblem ?: IllegalStateException("Choose a speech connection in Connections")
        }
        return steps
    }

    /** The profile of the flow's first usable cloud step, or null when it starts on the phone: what the legacy single selection used to name. */
    fun primaryProfile(c: Context): ProviderProfile? {
        val step = load(c).primary?.takeIf { !it.isPhone } ?: return null
        val connection = Connections.get(c, step.target)?.takeIf { it.supports(Task.SPEECH) } ?: return null
        return speechProfile(connection, step)
    }

    /** Collapses the flow to the phone for the first run chooser, which only holds the prefs. */
    internal fun selectPhone(p: SharedPreferences) {
        val current = read(p)
        p.edit().putString(KEY, current.copy(steps = listOf(FlowStep(PHONE_TARGET, addedAt = 0))).json(2).toString()).apply()
    }

    /** Always a cloud step: the audio goes to ElevenLabs whatever the address says. */
    internal fun elevenLabsStep(step: FlowStep, profile: ProviderProfile, key: String): RouteStep {
        val server = profile.speechConfig()
        return RouteStep(step, profile.name, profile.model, ElevenLabsSpeechEngine(server, key), server, key, profile.json().toString(),
            UsageIdentity(profile.id, ConnectionKind.ELEVENLABS.wire, RouteType.CLOUD, "ElevenLabs"))
    }

    /** Always a cloud step: the audio goes to Sarvam whatever the address says. */
    internal fun sarvamStep(step: FlowStep, profile: ProviderProfile, key: String): RouteStep {
        val server = profile.speechConfig()
        return RouteStep(step, profile.name, profile.model, SarvamSpeechEngine(server, key), server, key, profile.json().toString(),
            UsageIdentity(profile.id, ConnectionKind.SARVAM.wire, RouteType.CLOUD, "Sarvam"))
    }

    /** Always a cloud step: the audio goes to Deepgram whatever the address says. */
    internal fun deepgramStep(step: FlowStep, profile: ProviderProfile, key: String): RouteStep {
        val server = profile.speechConfig()
        return RouteStep(step, profile.name, profile.model, DeepgramSpeechEngine(server, key), server, key, profile.json().toString(),
            UsageIdentity(profile.id, ConnectionKind.DEEPGRAM.wire, RouteType.CLOUD, DeepgramSpeechEngine.pricePreset(profile.model, profile.language)))
    }

    /** Always a cloud step: the audio goes to Google whatever the address says. */
    internal fun geminiStep(step: FlowStep, profile: ProviderProfile, key: String): RouteStep {
        val server = profile.speechConfig()
        return RouteStep(step, profile.name, profile.model, GeminiSpeechEngine(server, key), server, key, profile.json().toString(),
            UsageIdentity(profile.id, ConnectionKind.GEMINI.wire, RouteType.CLOUD, "Google Gemini"))
    }

    /** Resolve the chosen local model without changing the globally selected model. */
    internal fun phoneModelFor(c: Context, step: FlowStep): Model {
        val archive = step.model.ifBlank { c.appPrefs().getString("model_name", "").orEmpty() }
        val model = MODEL_CATALOG.firstOrNull { it.archive == archive } ?: throw ModelUnavailable(Problems.MODEL_NOT_CHOSEN)
        if (!ModelDownloader.isInstalled(c, model)) throw ModelUnavailable(Problems.MODEL_MISSING)
        return model
    }

    internal fun routeStep(c: Context, step: FlowStep, connections: List<Connection>, language: String? = null): RouteStep {
        // Engine creation is the last place audio can be given a route: nothing but this phone gets one while On this phone only is on.
        if (!step.isPhone) PhoneOnly.require()
        if (step.isPhone) {
            // With a language, a step with no model of its own uses the pick rule; when no installed model lists the language the step refuses, never a wrong model.
            val model = if (language != null && step.model.isBlank()) {
                ModelForLanguage.pickInstalled(c, language)?.archive ?: return refusingStep(step)
            } else phoneModelFor(c, step).archive
            check(nativeAvailable()) { "On-phone speech engine is unavailable in this build" }
            return RouteStep(step, "This phone", model, PhoneEngine(c, model), profileJson = model, usage = UsageIdentity(PHONE_TARGET, "phone", RouteType.ON_DEVICE, null))
        }
        val connection = connections.firstOrNull { it.id == step.target && it.supports(Task.SPEECH) } ?: error("Choose a speech connection in Connections")
        return routeStepWith(step, connection, SecureKeyStorage.profileApiKey(c, connection.id))
    }

    /** The This phone step that does nothing and answers [FailureKind.NO_LANGUAGE_MODEL]: no installed model lists the recording's language. */
    internal fun refusingStep(step: FlowStep) = RouteStep(
        step, "This phone", "", NoLanguageModelEngine(), profileJson = "", usage = UsageIdentity(PHONE_TARGET, "phone", RouteType.ON_DEVICE, null),
    )

    /** The cloud or network step for [connection] with an explicit [key], so a sample test can use a key that is not saved yet. */
    internal fun routeStepWith(step: FlowStep, connection: Connection, key: String): RouteStep {
        val profile = speechProfile(connection, step)
        profile.validate(key)
        if (profile.protocol == "elevenlabs") return elevenLabsStep(step, profile, key)
        if (profile.protocol == "sarvam") return sarvamStep(step, profile, key)
        if (profile.protocol == "deepgram") return deepgramStep(step, profile, key)
        if (profile.protocol == GeminiSpeechEngine.PROTOCOL) return geminiStep(step, profile, key)
        val paired = profile.id == PAIRED_SERVER_ID
        val network = if (profile.isPrivateStep()) EngineNetwork.PRIVATE else EngineNetwork.CLOUD
        val server = profile.speechConfig()
        // The paired server is public by design (Cloudflare) and stays "my server"; every other private step is judged by where its name resolves.
        val identity = connection.usageIdentity()
        val engine = OpenAiTranscriptionEngine(server, key, network = network, verifyPrivate = network == EngineNetwork.PRIVATE && !paired,
            minBilledSeconds = speechMinBilledSeconds(identity.preset),
            keyRejectedNote = if (paired) OpenAiTranscriptionEngine.PAIRED_REJECTED else OpenAiTranscriptionEngine.keyRejectedBy(profile.name))
        return RouteStep(step, profile.name, profile.model, engine, server, key, profile.json().toString(), identity)
    }
}

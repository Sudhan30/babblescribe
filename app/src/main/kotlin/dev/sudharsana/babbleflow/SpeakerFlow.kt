package dev.sudharsana.babbleflow

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

/** The speaker pack id a This phone step names (ADR-011 section 2). One pack in v1. */
internal const val SPEAKER_PACK_MODEL_ID = "pyannote3-campplus-v1"

/**
 * The ordered speaker label steps of a meeting (ADR-011 section 2), stored as one JSON string under `speaker_flow`. Steps are [FlowStep]s without a
 * language. "Phone and my server only" is not a field here: it stays the one switch of the speech flow ([SpeechFlow.cloudAllowed]) and the executor
 * reads it, so there is no second copy that could disagree.
 */
data class SpeakerFlow(val version: Int = 1, val steps: List<FlowStep> = emptyList()) {
    fun json() = JSONObject().put("version", version)
        .put("steps", JSONArray().apply { steps.forEach { put(it.json(true).apply { remove("language") }) } })

    /** The first reason this flow cannot be saved, or null. [kindOf] maps a connection id to its kind. */
    fun problem(kindOf: (String) -> ConnectionKind?): String? {
        steps.forEach { step ->
            // This phone has no connection and nothing to consent to. Its model, when named, is the speaker pack.
            if (step.isPhone) {
                if (step.model.isNotBlank() && step.model != SPEAKER_PACK_MODEL_ID) return "The phone step runs the speaker pack only"
                return@forEach
            }
            val kind = kindOf(step.target) ?: return "A connection in your speaker labels no longer exists"
            if (!kind.speakers) return "This connection cannot find speakers"
            if (!step.held && step.addedAt <= 0) return "Add the connection to your speaker labels before using it"
            if (step.model.isBlank()) return "Choose a model"
        }
        if (steps.map { it.id }.toSet().size != steps.size) return "Each step needs its own id"
        if (steps.map { it.target to it.model }.toSet().size != steps.size) return "Each model can appear in the flow only once per connection"
        return null
    }

    companion object {
        /** Unknown fields are ignored; an unknown version is refused so a newer build's flow is never half read. */
        fun fromJson(j: JSONObject): SpeakerFlow {
            require(j.optInt("version", 1) == 1) { "Unknown speaker flow version" }
            val steps = j.getJSONArray("steps").let { a -> (0 until a.length()).map { FlowStep.fromJson(a.getJSONObject(it)) } }
            return SpeakerFlow(1, steps)
        }
    }
}

/** The step at [from] moved to [to] (clamped to the list). Out of range or no move returns the same flow. */
fun SpeakerFlow.moved(from: Int, to: Int): SpeakerFlow {
    val target = to.coerceIn(0, (steps.size - 1).coerceAtLeast(0))
    if (from !in steps.indices || from == target) return this
    return copy(steps = steps.toMutableList().apply { add(target, removeAt(from)) })
}

fun SpeakerFlow.withEnabled(index: Int, on: Boolean): SpeakerFlow =
    copy(steps = steps.mapIndexed { i, step -> if (i == index) step.copy(enabled = on) else step })

fun SpeakerFlow.without(index: Int): SpeakerFlow = copy(steps = steps.filterIndexed { i, _ -> i != index })

/** The phone step as the flow stores it: no consent record, the speaker pack as its model. */
internal fun phoneSpeakerStep() = FlowStep(PHONE_TARGET, addedAt = 0, id = "phone-speakers", model = SPEAKER_PACK_MODEL_ID)

/**
 * Owner decision (ADR-011 section 2): the phone is the last resort, and it is added on its own once the speaker pack is downloaded, because audio
 * never leaves the device there. It is never added without the pack, so a step that could not run is not promised. A phone step the user already
 * has, switched on or off, is left as they set it.
 */
fun withSpeakerLastResort(flow: SpeakerFlow, packReady: Boolean): SpeakerFlow =
    if (!packReady || flow.steps.any { it.isPhone }) flow else flow.copy(steps = flow.steps + phoneSpeakerStep())

/**
 * The flow a user who never opened the screen gets (ADR-011 section 2, "Defaults", phone first): `[This phone]` once the speaker pack is downloaded,
 * else nothing. A cloud step is never a default: it joins only through the consent tap ([SpeakerFlows.addToFlow]), because a consent stamp copied
 * from the speech flow would let whole meetings reach a connection the user was never asked about for speaker labels.
 */
internal fun defaultSpeakerFlow(packReady: Boolean): SpeakerFlow = SpeakerFlow(1, listOfNotNull(if (packReady) phoneSpeakerStep() else null))

/** "Speakers · This phone, then ElevenLabs": the steps that are on, including the automatic last resort. */
internal fun speakerFlowSummary(c: Context, flow: SpeakerFlow, connections: List<Connection>, packReady: Boolean): String {
    val steps = withSpeakerLastResort(flow, packReady).steps.filter { it.active }
    if (steps.isEmpty()) return c.getString(if (flow.steps.any { it.enabled && it.held }) R.string.settings_speech_speakers_needs_ok else R.string.settings_speech_speakers_not_set)
    val names = steps.mapIndexed { i, step ->
        if (step.isPhone) c.getString(if (i == 0) R.string.settings_speech_step_phone_first else R.string.settings_speech_step_phone)
        else connections.firstOrNull { it.id == step.target }?.name ?: c.getString(R.string.settings_speech_step_removed)
    }
    return c.getString(R.string.settings_speech_speakers_prefix, names.reduce { a, b -> c.getString(R.string.settings_speech_flow_then, a, b) })
}

/** True once a cloud speaker step has an engine behind it. ElevenLabs Scribe arrived with ADR-011 M7. */
internal const val CLOUD_SPEAKER_ENGINES = true

/** Shown for a cloud step whose engine this build does not have (a connection kind that can label speakers but has no engine yet). */
internal const val CLOUD_SPEAKER_PENDING = "Not available yet"

/**
 * True when this build has a speaker engine for [kind]. The Speaker labels screen offers only these kinds. It must agree with
 * [cloudSpeakerEngine], which asks it first, so the offer and the engine read one rule. [ConnectionKind.speakers] is wider on purpose:
 * a step somebody already saved for a kind without an engine stays valid and reads "Not available yet".
 */
internal fun hasSpeakerEngine(kind: ConnectionKind): Boolean = kind == ConnectionKind.ELEVENLABS

/**
 * The engine for a cloud speaker step. ElevenLabs gets Scribe (all in one); any other connection kind gets null, and the step is left out.
 * The language is not set: a meeting is sent for auto detection, and a speaker step has no language of its own.
 */
internal fun cloudSpeakerEngine(connection: Connection, step: FlowStep, key: String): SpeakerEngine? {
    if (!hasSpeakerEngine(connection.kind)) return null
    return ScribeSpeakerEngine(connection.asProfile(Task.SPEECH, step.model).speechConfig(), key)
}

/** The stored speaker flow: ordered steps with fallback, edited on the Speaker labels screen. */
object SpeakerFlows {
    const val KEY = "speaker_flow"

    fun load(c: Context): SpeakerFlow {
        RoutingMigration.ensure(c)
        val p = c.appPrefs()
        return read(p) { defaultSpeakerFlow(SpeakerPack.isInstalled(c)) }
    }

    /**
     * The stored flow. Nothing stored gives [default]; text that cannot be read gives an empty flow, so a damaged value never sends audio anywhere
     * the user did not choose.
     */
    internal fun read(p: SharedPreferences, default: () -> SpeakerFlow = { SpeakerFlow() }): SpeakerFlow {
        val stored = p.getString(KEY, null) ?: return default()
        return runCatching { SpeakerFlow.fromJson(JsonGuard.objectValue(stored)) }.getOrDefault(SpeakerFlow())
    }

    /** What a meeting runs: the stored flow plus the on-phone last resort when the pack is there. Never stored. */
    fun effective(c: Context): SpeakerFlow = withSpeakerLastResort(load(c), SpeakerPack.isInstalled(c))

    fun save(c: Context, flow: SpeakerFlow) {
        val connections = Connections.all(c)
        flow.problem { id -> connections.firstOrNull { it.id == id }?.kind }?.let { throw IllegalArgumentException(it) }
        VoiceSyncWorker.resumingAfterOk(c) { c.appPrefs().edit().putString(KEY, flow.json().toString()).apply() }
    }

    /**
     * The consent tap: puts the step ([connectionId], [model]) at the end of the flow and stamps `addedAt`. Nothing else may add a cloud step.
     * The held step it names comes back in place with a fresh stamp; each held step is confirmed on its own. A step already in the flow moves to
     * the end with a fresh stamp.
     */
    fun addToFlow(c: Context, connectionId: String, model: String, now: Long = System.currentTimeMillis()) {
        val flow = load(c)
        val same = { s: FlowStep -> s.target == connectionId && s.model == model }
        val steps = if (flow.steps.any { same(it) && it.held }) flow.steps.map { if (same(it) && it.held) it.copy(held = false, enabled = true, addedAt = now) else it }
        else flow.steps.filterNot(same) + FlowStep(connectionId, addedAt = now, id = newStepId("k"), model = model)
        save(c, flow.copy(steps = steps))
    }

    /** Adds This phone at the end when the flow has none. It needs no consent: nothing leaves the phone. */
    fun addPhone(c: Context) {
        val flow = load(c)
        if (flow.steps.none { it.isPhone }) save(c, flow.copy(steps = flow.steps + phoneSpeakerStep()))
    }

    /** Changes the model of one step and nothing else: its place, switch, hold and consent stay. */
    fun updateStep(c: Context, stepId: String, model: String) {
        val flow = load(c)
        require(flow.steps.any { it.id == stepId }) { "This step no longer exists" }
        save(c, flow.copy(steps = flow.steps.map { if (it.id == stepId) it.copy(model = model.trim()) else it }))
    }

    /** The address of [id] changed: keep its steps but stop routing to them until the user agrees again. */
    fun hold(c: Context, id: String) {
        val flow = load(c)
        if (flow.steps.none { it.target == id }) return
        save(c, flow.copy(steps = flow.steps.map { if (it.target == id) it.copy(held = true) else it }))
    }

    /** Marks every stored step of [id] held inside [edit], editing the stored JSON directly: no validation of the rest of the flow. */
    internal fun holdInto(edit: SharedPreferences.Editor, p: SharedPreferences, id: String) {
        val json = runCatching { JsonGuard.objectValue(p.getString(KEY, null) ?: return) }.getOrNull() ?: return
        val steps = json.optJSONArray("steps") ?: return
        for (i in 0 until steps.length()) steps.optJSONObject(i)?.takeIf { it.optString("target") == id }?.put("held", true)
        edit.putString(KEY, json.toString())
    }

    /** Removes every step of [id]. Written without checking the other steps: a removal must never fail because a sibling step is already stale. */
    fun dropTarget(c: Context, id: String) {
        val flow = load(c)
        val kept = flow.steps.filter { it.target != id }
        if (kept.size != flow.steps.size) c.appPrefs().edit().putString(KEY, flow.copy(steps = kept).json().toString()).apply()
    }

    /**
     * Builds the engines for the steps that are on and not held. A step that cannot be built is left out: the phone engine always builds (the pack
     * is checked by the executor, which records why it was skipped), a cloud step builds only when [cloud] has an engine for it and its key checks out.
     */
    internal fun resolve(
        c: Context, flow: SpeakerFlow, keyOf: (String) -> String = { SecureKeyStorage.profileApiKey(c, it) },
        cloud: (Connection, FlowStep, String) -> SpeakerEngine? = ::cloudSpeakerEngine,
    ): List<SpeakerRouteStep> {
        val connections = Connections.all(c)
        val kindOf = { id: String -> connections.firstOrNull { it.id == id }?.kind }
        val accepted = mutableListOf<FlowStep>()
        return flow.steps.filter { it.active }.mapNotNull { step ->
            // The save checks again here: consent stamp, known connection and no duplicates. A step that fails is left out, never run.
            if (SpeakerFlow(1, accepted + step).problem(kindOf) != null) return@mapNotNull null
            accepted += step
            if (step.isPhone) return@mapNotNull SpeakerRouteStep(step, "This phone", step.model.ifBlank { SPEAKER_PACK_MODEL_ID }, PhoneSpeakerEngine.create(c))
            runCatching {
                // Engine creation is the last place audio can be given a route: nothing but this phone gets one while On this phone only is on.
                PhoneOnly.require()
                val connection = connections.firstOrNull { it.id == step.target && it.kind.speakers } ?: error("Choose a speaker connection")
                val key = keyOf(connection.id)
                connection.asProfile(Task.SPEECH, step.model).validate(key)
                val engine = cloud(connection, step, key) ?: error(CLOUD_SPEAKER_PENDING)
                // These providers are third party clouds: an engine that reports anything else would slip past Phone and my server only.
                check(engine.caps.network == EngineNetwork.CLOUD) { "A speaker connection must run in the cloud" }
                SpeakerRouteStep(step, connection.name.trim().take(40), step.model, engine, connection.baseUrl)
            }.getOrNull()
        }
    }

    /**
     * The rules of one meeting, read live at every step: "Phone and my server only" and "On this phone only" are read from the stores at the
     * moment of the call, and [SpeakerRoute.stillActive] re-reads the stored step and its connection.
     */
    internal fun liveRoute(c: Context): SpeakerRoute = SpeakerRoute(
        cloudAllowed = { cloudAllowed(c) },
        packReady = { SpeakerPack.isInstalled(c) },
        phoneOnly = { PhoneOnly.isOn(c) },
        stillActive = { rs -> stillActive(c, rs) },
    )

    /**
     * "Phone and my server only", inverted, read straight from the stored speech flow. [SpeechFlows.read] answers "cloud allowed" for a value it cannot
     * read, which is right for choosing an engine but wrong for a gate: here nothing stored is the default (allowed), a flow that parses gives its own
     * switch, and a value that is stored but unreadable or from a newer build keeps the cloud off.
     */
    internal fun cloudAllowed(c: Context): Boolean {
        RoutingMigration.ensure(c)
        val stored = c.appPrefs().getString(SpeechFlows.KEY, null) ?: return true
        val flow = runCatching { SpeechFlow.fromJson(JsonGuard.objectValue(stored)) }.getOrNull() ?: return false
        return flow.version == 2 && flow.cloudAllowed
    }

    /** True while the stored step is on and not held, and (for a connection step) the connection exists at the address it was resolved with. */
    internal fun stillActive(c: Context, rs: SpeakerRouteStep): Boolean {
        val stored = effective(c).steps.firstOrNull { it.id == rs.step.id } ?: return false
        if (!stored.active) return false
        if (stored.target != rs.step.target) return false
        if (stored.isPhone) return true
        val connection = Connections.all(c).firstOrNull { it.id == stored.target } ?: return false
        return connection.kind.speakers && connection.baseUrl == rs.address
    }
}

/** A speaker step resolved for one meeting: the engine is built with the key captured when the pass started. */
internal class SpeakerRouteStep(val step: FlowStep, val name: String, val model: String, val engine: SpeakerEngine, val address: String = "") {
    val local get() = step.isPhone
}

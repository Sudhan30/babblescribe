package dev.sudharsana.babbleflow

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

/** The ordered polishing steps, stored as one JSON string under `polish_flow`. Steps are [FlowStep]s without a language. */
data class PolishFlow(val version: Int = 1, val enabled: Boolean = true, val steps: List<FlowStep> = emptyList()) {
    fun json() = JSONObject().put("version", version).put("enabled", enabled)
        .put("steps", JSONArray().apply { steps.forEach { put(it.json(true).apply { remove("language") }) } })

    /** The first reason this flow cannot be saved, or null. [kindOf] maps a connection id to its kind. */
    fun problem(kindOf: (String) -> ConnectionKind?): String? {
        steps.forEach { step ->
            // The This phone step runs a model on the phone: no connection, nothing to consent to. Its model is blank (automatic) or a catalog id.
            if (step.isPhone) {
                if (step.model.isNotBlank() && LocalPolishModels.find(step.model) == null) return "The phone step has no model to choose"
                return@forEach
            }
            val kind = kindOf(step.target) ?: return "A connection in your polishing flow no longer exists"
            if (!kind.text) return "This connection cannot polish text"
            if (!step.held && step.addedAt <= 0) return "Add the connection to your polishing flow before using it"
            if (step.model.isBlank() && step.target != PAIRED_SERVER_ID) return "Choose a model"
        }
        if (steps.map { it.target to it.model }.toSet().size != steps.size) return "Each model can appear in the flow only once per connection"
        return null
    }

    companion object {
        fun fromJson(j: JSONObject): PolishFlow {
            require(j.optInt("version", 1) == 1) { "Unknown polishing flow version" }
            val steps = j.getJSONArray("steps").let { a -> (0 until a.length()).map { FlowStep.fromJson(a.getJSONObject(it)) } }
            return PolishFlow(1, j.optBoolean("enabled", true), steps)
        }
    }
}

/** The step at [from] moved to [to] (clamped to the list). Out of range or no move returns the same flow. */
fun PolishFlow.moved(from: Int, to: Int): PolishFlow {
    val target = to.coerceIn(0, (steps.size - 1).coerceAtLeast(0))
    if (from !in steps.indices || from == target) return this
    return copy(steps = steps.toMutableList().apply { add(target, removeAt(from)) })
}

fun PolishFlow.withEnabled(index: Int, on: Boolean): PolishFlow =
    copy(steps = steps.mapIndexed { i, step -> if (i == index) step.copy(enabled = on) else step })

/** The flow without the step at [index]. A flow left with no step is switched off, as [PolishFlows.dropTarget] does. */
fun PolishFlow.without(index: Int): PolishFlow {
    val kept = steps.filterIndexed { i, _ -> i != index }
    return copy(enabled = enabled && kept.isNotEmpty(), steps = kept)
}

/**
 * The flow with the This phone step using [modelId]. A phone step already there keeps its place and gets the model (and is switched on); none is added at the end.
 * Never a second phone step. [enable] also switches the whole flow on.
 */
fun PolishFlow.withPhone(modelId: String, now: Long, enable: Boolean = true): PolishFlow {
    val steps = if (steps.any { it.isPhone }) steps.map { if (it.isPhone) it.copy(model = modelId, enabled = true) else it }
    else steps + FlowStep(PHONE_TARGET, addedAt = now, id = "phone-polish", model = modelId)
    return copy(enabled = enabled || enable, steps = steps)
}

/** "OpenRouter · gemma, then Groq · llama": the steps that can run, with the model's short name. Held and switched off steps are left out. */
internal fun polishFlowSummary(c: Context, flow: PolishFlow, connections: List<Connection>): String {
    val active = flow.steps.filter { it.active }
    if (active.isEmpty()) return c.getString(if (flow.steps.any { it.enabled && it.held }) R.string.settings_polishing_flow_needs_ok else R.string.settings_polishing_flow_choose)
    return active.map { step ->
        val name = if (step.isPhone) c.getString(R.string.settings_speech_step_phone_first)
        else connections.firstOrNull { it.id == step.target }?.name ?: c.getString(R.string.settings_speech_step_removed)
        if (step.model.isBlank()) name else c.getString(R.string.settings_polishing_flow_with_model, name, step.model.substringAfterLast('/'))
    }.reduce { a, b -> c.getString(R.string.settings_speech_flow_then, a, b) }
}

/** Rewrite and voice commands use one connection and model: stored under `writing_choice`. */
data class WritingChoice(val version: Int = 1, val target: String, val model: String) {
    fun json() = JSONObject().put("version", version).put("target", target).put("model", model)

    /** The first reason this choice cannot be saved, or null. A blank model is allowed only for the paired server. */
    fun problem(kindOf: (String) -> ConnectionKind?): String? {
        val kind = kindOf(target) ?: return "This connection no longer exists"
        if (!kind.text) return "This connection cannot write text"
        if (model.isBlank() && target != PAIRED_SERVER_ID) return CHOOSE_MODEL
        return null
    }

    companion object {
        /** The one reason of [problem] that [userText] knows; the screens show it in the phone's language. */
        internal const val CHOOSE_MODEL = "Choose a model"

        fun fromJson(j: JSONObject): WritingChoice {
            require(j.optInt("version", 1) == 1) { "Unknown writing choice version" }
            return WritingChoice(1, j.getString("target"), j.getString("model"))
        }
    }
}

/** The stored polishing flow: ordered steps with fallback, edited on the Polishing flow screen. */
object PolishFlows {
    const val KEY = "polish_flow"
    const val HELD = "Your polishing connection needs your OK. Choose it again in Connections."

    fun load(c: Context): PolishFlow {
        RoutingMigration.ensure(c)
        return read(c.appPrefs())
    }

    /** An absent or unreadable flow is a flow with cleanup off, so words are never sent anywhere by accident. */
    internal fun read(p: SharedPreferences): PolishFlow =
        p.getString(KEY, null)?.let { runCatching { PolishFlow.fromJson(JsonGuard.objectValue(it)) }.getOrNull() } ?: PolishFlow(1, false, emptyList())

    /** Writes the flow and the legacy `use_post_processing` mirror, so older readers and a downgraded build agree on "on" or "off". */
    fun save(c: Context, flow: PolishFlow, validate: Boolean = true) {
        val connections = Connections.all(c)
        if (validate) flow.problem { id -> connections.firstOrNull { it.id == id }?.kind }?.let { throw IllegalArgumentException(it) }
        VoiceSyncWorker.resumingAfterOk(c) { c.appPrefs().edit().putString(KEY, flow.json().toString()).putBoolean("use_post_processing", flow.enabled).apply() }
    }

    /** Replaces the flow with one step (setup helpers and tests; the Polishing flow screen edits the flow step by step). An unchanged, unheld step keeps its id and consent time. */
    fun choose(c: Context, enabled: Boolean, target: String?, model: String, now: Long = System.currentTimeMillis(), confirm: Boolean = true) {
        val current = load(c)
        // [confirm] false means the user did not pick this step again, so a held step stays held.
        val step = target?.let { id ->
            current.steps.firstOrNull { it.target == id && it.model == model && (!it.held || !confirm) }
                ?: FlowStep(id, addedAt = now, id = "c-" + java.util.UUID.randomUUID().toString().take(8), model = model)
        }
        save(c, PolishFlow(1, enabled, listOfNotNull(step)))
    }

    /** Switches polishing on or off and changes nothing else: the steps, their order and any held step stay as they are. */
    fun setEnabled(c: Context, on: Boolean) {
        val flow = load(c)
        // Switching off always works, whatever state a step is in (a connection gone, a step never agreed to): nothing is sent once it is off. Switching on keeps the full check.
        if (flow.enabled != on) save(c, flow.copy(enabled = on), validate = on)
    }

    /**
     * The consent tap: puts the step ([connectionId], [model]) at the end of the flow and stamps `addedAt`. The held step it names comes back in
     * place with a fresh stamp; each held step is confirmed on its own. A step already in the flow moves to the end with a fresh stamp.
     */
    fun addToFlow(c: Context, connectionId: String, model: String, now: Long = System.currentTimeMillis()) {
        val flow = load(c)
        val same = { s: FlowStep -> s.target == connectionId && s.model == model }
        val steps = if (flow.steps.any { same(it) && it.held }) flow.steps.map { if (same(it) && it.held) it.copy(held = false, enabled = true, addedAt = now) else it }
        else flow.steps.filterNot(same) + FlowStep(connectionId, addedAt = now, id = newStepId("c"), model = model)
        save(c, flow.copy(steps = steps))
    }

    /** Setup's explicit choice of a phone model: adds the This phone step with [modelId], or sets the model of the one there. Idempotent. */
    fun addPhone(c: Context, modelId: String, enable: Boolean = true, now: Long = System.currentTimeMillis()) {
        val flow = load(c)
        val next = flow.withPhone(modelId, now, enable)
        if (next != flow) save(c, next)
    }

    /** Changes the model of one step and nothing else: its place, switch, hold and consent stay. */
    fun updateStep(c: Context, stepId: String, model: String) {
        val flow = load(c)
        require(flow.steps.any { it.id == stepId }) { "This step no longer exists" }
        save(c, flow.copy(steps = flow.steps.map { if (it.id == stepId) it.copy(model = model.trim()) else it }))
    }

    /** The address of [id] changed: keep its steps but stop routing to them until the user chooses it again. */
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

    /** Removes every step of [id]. A flow left with no step is switched off. */
    fun dropTarget(c: Context, id: String) {
        val flow = load(c)
        val kept = flow.steps.filter { it.target != id }
        if (kept.size == flow.steps.size) return
        save(c, flow.copy(enabled = flow.enabled && kept.isNotEmpty(), steps = kept))
    }
}

/** The stored writing choice (`writing_choice`), used by drafts, TextTools and overlay voice commands. */
object WritingChoices {
    const val KEY = "writing_choice"

    fun load(c: Context): WritingChoice? {
        RoutingMigration.ensure(c)
        return read(c.appPrefs())
    }

    internal fun read(p: SharedPreferences): WritingChoice? =
        p.getString(KEY, null)?.let { runCatching { WritingChoice.fromJson(JsonGuard.objectValue(it)) }.getOrNull() }

    /** Null clears the choice. */
    fun save(c: Context, choice: WritingChoice?) {
        if (choice == null) { c.appPrefs().edit().remove(KEY).apply(); return }
        val connections = Connections.all(c)
        choice.problem { id -> connections.firstOrNull { it.id == id }?.kind }?.let { throw IllegalArgumentException(it) }
        c.appPrefs().edit().putString(KEY, choice.json().toString()).apply()
    }

    /** Today's text profile for the writing choice: the paired server writes through its own route, never this one. */
    fun profile(c: Context): ProviderProfile? {
        val choice = load(c) ?: return null
        val connection = Connections.get(c, choice.target)?.takeIf { it.supports(Task.WRITING) && it.kind != ConnectionKind.PAIRED } ?: return null
        return connection.asProfile(Task.WRITING, choice.model)
    }

    /** The profile and its key from one read of the choice, so an address and a key can never come from two different choices. */
    fun route(c: Context): Pair<ProviderProfile, String>? {
        val profile = profile(c) ?: return null
        return profile to SecureKeyStorage.profileApiKey(c, profile.id)
    }

    /** Where a writing request goes now. The one resolver for voice commands, Rewrite and the draft tools. */
    sealed interface Target {
        class Connection(val profile: ProviderProfile, val key: String) : Target
        class Paired(val config: ServerConfig, val key: String) : Target
    }

    /** The paired server and its token, or null when none is paired or its token is unusable. */
    fun paired(c: Context): Pair<ServerConfig, String>? = runCatching { PairedServer.capture(c) }.getOrNull()

    /**
     * The target for a writing request: the paired server when [preferServer] (by default, when no writing connection is chosen), else the chosen
     * connection with its key. Null when the preferred target is not usable, so a request never falls through to the other one.
     */
    fun resolve(c: Context, preferServer: Boolean = profile(c) == null): Target? =
        if (preferServer) paired(c)?.let { Target.Paired(it.first, it.second) } else route(c)?.let { Target.Connection(it.first, it.second) }

    /** The target for a voice command: the paired server only when NO writing connection is chosen. A choice that no longer resolves refuses, it never falls through to the server. */
    fun resolveForCommand(c: Context): Target? = resolve(c, preferServer = load(c)?.target.isNullOrEmpty())

    const val CLOUD_COMMAND_REFUSED = "Voice commands are off for cloud models while Phone and my server only is on"

    const val CLOUD_COMMAND_REFUSED_PRIVATE = "Voice commands are off for cloud models in a Private session"

    /** The reason a voice command must not be sent to [profile] right now, or null. */
    fun commandRefusal(profile: ProviderProfile, cloudAllowed: Boolean, privateTake: Boolean = false, phoneOnly: Boolean = PhoneOnly.isOn()): String? = when {
        // No text model runs on this phone yet, so a command has nowhere to go while On this phone only is on.
        phoneOnly -> PhoneOnly.COMMAND_PAUSED
        profile.isPrivateStep() -> null
        !cloudAllowed -> CLOUD_COMMAND_REFUSED
        privateTake -> CLOUD_COMMAND_REFUSED_PRIVATE
        else -> null
    }
}

/**
 * The cloud gate for writing and voice commands, the same rule polishing has (CleanupRouting): a private take or "Phone and my server only"
 * keeps text off cloud connections, and any text model that is let through must stay on the user's own network.
 */
object TextGate {
    const val REWRITE_CLOUD_OFF = "Not rewritten · cloud writing is off here · your original is kept"

    /** True when [profile] is a cloud connection and the take is private or the gate is on. */
    fun cloudBlocked(profile: ProviderProfile, privateTake: Boolean, cloudAllowed: Boolean, phoneOnly: Boolean = PhoneOnly.isOn()) =
        phoneOnly || (!profile.isPrivateStep() && (privateTake || !cloudAllowed))

    /** The line a refused writing request shows: names On this phone only when that is the reason. */
    fun refusal() = if (PhoneOnly.isOn()) PhoneOnly.REWRITE_PAUSED else REWRITE_CLOUD_OFF

    /** True when the request must resolve to the user's own network only (the same condition as the polishing route). */
    fun ownNetworkOnly(privateTake: Boolean, cloudAllowed: Boolean) = PhoneOnly.isOn() || privateTake || !cloudAllowed

    /**
     * The same question for the user's own paired GPU server. "Phone and my server only" trusts that server at any address (a tunnel name is fine), so the
     * switch ([SpeechFlows] cloudAllowed) plays no part here; only On this phone only and a private take still limit it to the own network.
     */
    fun pairedOwnNetworkOnly(privateTake: Boolean) = PhoneOnly.isOn() || privateTake
}

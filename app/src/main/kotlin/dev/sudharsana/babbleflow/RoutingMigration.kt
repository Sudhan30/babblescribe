package dev.sudharsana.babbleflow

import android.content.Context
import android.content.SharedPreferences
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject

/** The routing prefs as an older build wrote them. */
internal data class LegacyState(
    val profilesJson: String?, val speechFlowJson: String?, val useLocal: Boolean, val selectedSpeech: String?,
    val usePostProcessing: Boolean, val cleanupRoute: String?, val cleanupId: String?, val textId: String?,
)

/**
 * What the new stores should hold. [aliases] maps an old profile id to the connection that now serves it.
 * [renamed] maps a connection id to the name it wanted before a collision gave it a counter.
 * [dropped] lists what the planner could not carry over: `profile:<id or text>` and `step:<target>`.
 */
internal data class MigrationPlan(
    val connections: List<Connection>, val aliases: Map<String, String>, val speech: SpeechFlow, val polish: PolishFlow,
    val writing: WritingChoice?, val renamed: Map<String, String>, val dropped: List<String>,
)

internal object RoutingMigration {
    const val VERSION_KEY = "routing_version"
    const val ALIASES_KEY = "connection_aliases"
    private const val CURRENT = 2
    private val lock = Any()

    /**
     * Makes sure the routing prefs are in the connection shape. Safe to call from anywhere, any number of times:
     * once `routing_version` is 2 this is one pref read. Every loader calls it, because the keyboard, overlay and recording
     * service can run before the app is opened after an update.
     *
     * Legacy keys are never deleted or rewritten here, so a downgrade keeps working. All new keys, and the version,
     * go out in one `commit()`: a failed write leaves the version unset and the next call plans again. Returns false then.
     */
    fun ensure(c: Context, keyOf: (String) -> String = { SecureKeyStorage.profileApiKey(c, it) }): Boolean = try {
        val p = c.appPrefs()
        if (p.getInt(VERSION_KEY, 0) >= CURRENT) true
        else ensureOn(p, keyOf, System.currentTimeMillis()) {
            ProviderProfiles.migrate(c)
            CleanupRouting.migrate(c)
        }
    } catch (e: Exception) {
        false // never throws: the loaders then see empty stores and the next call plans again
    }

    /** The body of [ensure] over bare prefs. [legacy] brings the old stores up to date first and may write legacy keys. */
    internal fun ensureOn(
        p: SharedPreferences, keyOf: (String) -> String, now: Long,
        planner: (LegacyState, (String) -> String, Long) -> MigrationPlan? = ::planOrNull, legacy: () -> Unit,
    ): Boolean = synchronized(lock) {
        if (p.getInt(VERSION_KEY, 0) >= CURRENT) return true
        runCatching(legacy) // an old install that cannot be brought up to date is still planned from what is there
        // A planner failure writes nothing and leaves the version unset, so the next call tries again.
        val state = try { legacyState(p) } catch (e: Exception) { return false } // a pref of the wrong type
        val plan = planner(state, keyOf, now) ?: return false
        val edit = p.edit()
            .putString(Connections.KEY, Connection.encode(plan.connections))
            .putString(SpeechFlows.KEY, plan.speech.json(2).toString())
            .putString(PolishFlows.KEY, plan.polish.json().toString())
            .putString(ALIASES_KEY, JSONObject(plan.aliases).toString())
            .putInt(VERSION_KEY, CURRENT)
        plan.writing?.let { edit.putString(WritingChoices.KEY, it.json().toString()) }
        edit.commit()
    }

    private val GENERIC_NAMES = LEGACY_PRESET_TITLES + listOf("Existing text provider", "Groq speech")
    /** The addresses of the public providers, with the name each goes by. */
    internal val HOST_NAMES = mapOf(
        "openrouter.ai" to "OpenRouter", "api.groq.com" to "Groq", "api.openai.com" to "OpenAI", "api.elevenlabs.io" to "ElevenLabs", "api.sarvam.ai" to "Sarvam", "api.deepgram.com" to "Deepgram",
        "generativelanguage.googleapis.com" to "Gemini", "api.anthropic.com" to "Anthropic",
    )

    private data class GroupKey(val kind: ConnectionKind, val base: String, val allowHttp: Boolean, val allowNoKey: Boolean, val key: String)

    private class Cluster(val anchor: ProviderProfile, val kind: ConnectionKind, val groupKey: GroupKey?) {
        /** Only an anchor that rebuilds its own address may take members. */
        var joinable = false
        val members = mutableListOf(anchor)
        val connection = Connection(anchor.id, anchor.name, kind, anchor.baseUrl, anchor.allowHttp, anchor.allowNoKey)
    }

    fun legacyState(p: SharedPreferences) = LegacyState(
        p.getString("provider_profiles", null), p.getString(SpeechFlows.LEGACY_KEY, null), p.getBoolean("use_local", true), p.getString("selected_speech_profile", null),
        p.getBoolean("use_post_processing", false), p.getString("cleanup_route", "paired"), p.getString("selected_cleanup_profile", null), p.getString("selected_text_profile", null),
    )

    /** The plan, or null when the planner itself failed. A failure is never turned into an empty plan that would be committed. */
    internal fun planOrNull(input: LegacyState, keyOf: (String) -> String, now: Long): MigrationPlan? = try {
        planOrThrow(input, { id -> runCatching { keyOf(id) }.getOrDefault("") }, now)
    } catch (e: Exception) {
        null
    }

    /** Total version of [planOrNull] for callers that only look at a plan: a failure reads as an empty one. */
    fun plan(input: LegacyState, keyOf: (String) -> String, now: Long): MigrationPlan = planOrNull(input, keyOf, now)
        ?: MigrationPlan(emptyList(), emptyMap(), SpeechFlow(2, emptyList()), PolishFlow(1, input.usePostProcessing), null, emptyMap(), listOf("profiles:unreadable"))

    private fun parseProfiles(json: String?, dropped: MutableList<String>): List<ProviderProfile> {
        val array = try { JsonGuard.arrayValue(json ?: return emptyList()) } catch (e: Exception) { dropped += "profile:" + json.orEmpty().take(120); return emptyList() }
        val seen = mutableSetOf<String>()
        return (0 until array.length()).mapNotNull { i ->
            val raw = array.opt(i)
            val profile = runCatching { ProviderProfile.fromJson(array.getJSONObject(i)) }.getOrNull()
            val id = (raw as? JSONObject)?.optString("id").orEmpty()
            when {
                profile == null || profile.role !in setOf("speech", "text") || family(profile.protocol) == null -> { dropped += "profile:" + id.ifBlank { raw.toString().take(120) }; null }
                !seen.add(profile.id) -> { dropped += "profile:" + profile.id; null }
                else -> profile
            }
        }
    }

    /** The kind a profile's protocol belongs to. Speech and chat completions share one family. */
    private fun family(protocol: String) = when (protocol) {
        "transcription", "chat" -> ConnectionKind.OPENAI_COMPATIBLE
        "elevenlabs" -> ConnectionKind.ELEVENLABS
        "sarvam" -> ConnectionKind.SARVAM
        "deepgram" -> ConnectionKind.DEEPGRAM
        "anthropic" -> ConnectionKind.ANTHROPIC
        "responses" -> ConnectionKind.OPENAI_RESPONSES
        "gemini", GeminiSpeechEngine.PROTOCOL -> ConnectionKind.GEMINI
        else -> null
    }

    private fun normalizedBase(baseUrl: String) = (baseUrl.trim().toHttpUrlOrNull()?.toString() ?: baseUrl.trim()).trimEnd('/')

    private fun task(profile: ProviderProfile) = if (profile.role == "speech") Task.SPEECH else Task.POLISH

    /** The connection must rebuild the profile's exact address and protocol, which fixes the auth header style too. */
    private fun sameAddress(connection: Connection, p: ProviderProfile) = runCatching {
        val rebuilt = connection.asProfile(task(p), p.model, p.language)
        rebuilt.protocol == p.protocol && rebuilt.endpoint() == p.endpoint()
    }.getOrDefault(false)

    private fun planOrThrow(input: LegacyState, keyOf: (String) -> String, now: Long): MigrationPlan {
        val dropped = mutableListOf<String>()
        val profiles = parseProfiles(input.profilesJson, dropped)

        val clusters = mutableListOf<Cluster>()
        val clusterOf = mutableMapOf<String, Cluster>()
        for (p in profiles) {
            val key = keyOf(p.id)
            val paired = p.id == PAIRED_SERVER_ID
            val family = family(p.protocol)!!
            val mergeable = !paired && key.isNotEmpty()
            val groupKey = if (mergeable) GroupKey(family, normalizedBase(p.baseUrl), p.allowHttp, p.allowNoKey, key) else null
            val joined = groupKey?.let { gk -> clusters.firstOrNull { it.joinable && it.groupKey == gk && sameAddress(it.connection, p) } }
            if (joined != null) { joined.members += p; clusterOf[p.id] = joined; continue }
            val cluster = Cluster(p, if (paired) ConnectionKind.PAIRED else family, groupKey)
            cluster.joinable = mergeable && sameAddress(cluster.connection, p)
            clusters += cluster; clusterOf[p.id] = cluster
        }

        // Names: the paired server first, then first seen, each unique ignoring case.
        val ordered = clusters.sortedBy { if (it.kind == ConnectionKind.PAIRED) 0 else 1 }
        val taken = mutableListOf<String>()
        val renamed = linkedMapOf<String, String>()
        val named = ordered.associateWith { cluster ->
            val wanted = wantedName(cluster)
            uniqueName(wanted, taken).also { taken += it; if (it != wanted) renamed[cluster.connection.id] = wanted }
        }
        val connections = clusters.map { it.connection.copy(name = named.getValue(it)) }
        val aliases = profiles.associate { it.id to clusterOf.getValue(it.id).connection.id }
        val byId = profiles.associateBy { it.id }

        // Speech: the effective version 1 flow, so a stale stored flow never beats the legacy selection.
        val v1 = SpeechFlows.legacyV1From(input.speechFlowJson, input.useLocal, input.selectedSpeech, now)
        val seenSteps = mutableSetOf<Triple<String, String, String>>()
        val speechSteps = v1.steps.mapNotNull { step ->
            val profile = byId[step.target]
            val target = aliases[step.target] ?: step.target
            val model = profile?.model.orEmpty()
            val language = profile?.language ?: "auto"
            if (!seenSteps.add(Triple(target, model, language))) { dropped += "step:" + step.target; null }
            else step.copy(target = target, model = model, language = language, id = "s-" + step.target)
        }
        val speech = SpeechFlow(2, speechSteps, v1.onEmpty, v1.cloudAllowed)

        // Polishing: the one old cleanup route becomes the only step.
        val cleanup = input.cleanupId?.let { byId[it] }?.takeIf { it.role == "text" }
        val polishSteps = when {
            input.cleanupRoute == "profile" && cleanup != null ->
                listOf(FlowStep(aliases.getValue(cleanup.id), addedAt = now, id = "c-" + cleanup.id, model = cleanup.model))
            input.cleanupRoute != "profile" && byId.containsKey(PAIRED_SERVER_ID) ->
                listOf(FlowStep(PAIRED_SERVER_ID, addedAt = now, id = "c-$PAIRED_SERVER_ID"))
            else -> emptyList()
        }
        val polish = PolishFlow(1, input.usePostProcessing, polishSteps)

        val writing = input.textId?.let { byId[it] }?.takeIf { it.role == "text" }?.let { WritingChoice(1, aliases.getValue(it.id), it.model) }
        return MigrationPlan(connections, aliases, speech, polish, writing, renamed, dropped)
    }

    /** One member keeps its name. A group takes the one name nobody gave by default, else the host's well known name. */
    private fun wantedName(cluster: Cluster): String {
        val names = cluster.members.map { it.name.trim() }.filter { it.isNotEmpty() }
        if (cluster.members.size == 1 && names.isNotEmpty()) return names[0]
        names.firstOrNull { n -> GENERIC_NAMES.none { sameName(it, n) } }?.let { return it }
        HOST_NAMES[cluster.anchor.baseUrl.trim().toHttpUrlOrNull()?.host]?.let { return it }
        return names.firstOrNull() ?: "Connection"
    }
}

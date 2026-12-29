package dev.sudharsana.babbleflow

import android.content.Context
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** What a connection can serve. The protocol each task speaks follows from the kind. */
enum class ConnectionKind(val wire: String, val speech: Boolean, val text: Boolean) {
    OPENAI_COMPATIBLE("openai_compatible", true, true), PAIRED("paired", true, true), ELEVENLABS("elevenlabs", true, false),
    SARVAM("sarvam", true, false),
    DEEPGRAM("deepgram", true, false),
    ANTHROPIC("anthropic", false, true), OPENAI_RESPONSES("openai_responses", false, true), GEMINI("gemini", true, true);

    /** The [ProviderProfile.protocol] value this kind uses for [task]. */
    fun protocol(task: Task): String = when (this) {
        OPENAI_COMPATIBLE, PAIRED -> if (task == Task.SPEECH) "transcription" else "chat"
        ELEVENLABS -> "elevenlabs"
        SARVAM -> "sarvam"
        DEEPGRAM -> "deepgram"
        ANTHROPIC -> "anthropic"
        OPENAI_RESPONSES -> "responses"
        GEMINI -> if (task == Task.SPEECH) GeminiSpeechEngine.PROTOCOL else "gemini"
    }

    /** A provider with its own address and key slot that is always a third party: audio goes there whatever the address says. */
    val fixedProvider get() = this == ELEVENLABS || this == SARVAM || this == DEEPGRAM || this == GEMINI

    /** True when the kind can serve a speaker label step (ADR-011): ElevenLabs Scribe and Deepgram diarization. Amended 2026-11-12 to add Deepgram. */
    val speakers get() = this == ELEVENLABS || this == DEEPGRAM

    /** True when the provider answers a model list request, so Test connection and Choose from latest models can use it. ElevenLabs and Sarvam have no usable list. */
    val hasModelList get() = this != ELEVENLABS && this != SARVAM

    /** True when the address is fixed by the provider and the editor shows it read only. The engine refuses any other host. Deepgram keeps its regional hosts editable. */
    val addressLocked get() = this == SARVAM

    /** What the connection list says it serves. */
    fun servesLabel(c: Context): String = c.getString(when {
        speech && text -> R.string.lo_serves_speech_text
        speech -> R.string.lo_serves_speech
        else -> R.string.lo_serves_text
    })

    companion object {
        fun parse(wire: String?) = entries.firstOrNull { it.wire == wire }
    }
}

enum class Task { SPEECH, POLISH, WRITING }

/** An address and a key slot (`profile_<id>`), with no model: a step or a writing choice picks the model. */
data class Connection(
    val id: String = UUID.randomUUID().toString(), val name: String, val kind: ConnectionKind, val baseUrl: String,
    val allowHttp: Boolean = false, val allowNoKey: Boolean = false, val preset: String? = null,
) {
    /** Gemini speech needs Google's own address: a Gemini connection to another address still polishes but takes no audio. */
    fun supports(task: Task) = if (task == Task.SPEECH) kind.speech && (kind != ConnectionKind.GEMINI || GeminiSpeechEngine.hostAllowed(baseUrl, allowHttp)) else kind.text

    /** True when audio and text stay on the user's own network. ElevenLabs, Sarvam and Deepgram are always cloud, whatever the address says. */
    fun isPrivate() = id == PAIRED_SERVER_ID || (!kind.fixedProvider && baseUrl.trim().toHttpUrlOrNull()?.host?.let { PrivateNetwork.isPrivateHost(it) } == true)

    /** Today's profile for one task and model, with this connection's id, so every engine and endpoint path keeps working. */
    fun asProfile(task: Task, model: String, language: String = "auto"): ProviderProfile {
        require(supports(task)) { "$name does not support ${task.name.lowercase()}" }
        return ProviderProfile(id, name, if (task == Task.SPEECH) "speech" else "text", kind.protocol(task), baseUrl, model, language, allowHttp, allowNoKey)
    }

    fun validate(key: String) {
        if (name.isBlank() || name.length > 80) throw ConnectionProblem(ConnectionNote.NAME_NEEDED, "Enter a connection name")
        // A placeholder model: the address must be valid whatever model a step picks later.
        try {
            if (supports(Task.SPEECH)) asProfile(Task.SPEECH, PLACEHOLDER_MODEL).endpoint()
            if (kind.text) asProfile(Task.POLISH, PLACEHOLDER_MODEL).endpoint()
        } catch (e: ConnectionProblem) {
            throw e
        } catch (e: IllegalArgumentException) {
            // Any other address rule an engine states in its own English. The screen gets the note, picked from the shape of the address, never from that text.
            throw ConnectionProblem(addressNote(baseUrl), e.message.orEmpty(), cause = e)
        }
        val fixedKeyMessage = when (kind) {
            ConnectionKind.ELEVENLABS -> "Enter an ElevenLabs API key"
            ConnectionKind.SARVAM -> "Enter a Sarvam API key"
            ConnectionKind.DEEPGRAM -> "Enter a Deepgram API key"
            else -> null
        }
        if (fixedKeyMessage != null && key.isBlank()) throw ConnectionProblem(ConnectionNote.KEY_NEEDED_FOR, fixedKeyMessage, name = name.trim())
        if (key.isBlank() && !allowNoKey) throw ConnectionProblem(ConnectionNote.KEY_NEEDED, NO_KEY_MESSAGE)
        if (!key.all { it in '!'..'~' }) throw ConnectionProblem(ConnectionNote.KEY_CHARACTERS, "Invalid API key characters")
    }

    fun json() = JSONObject().put("id", id).put("name", name).put("kind", kind.wire).put("base_url", baseUrl)
        .put("allow_http", allowHttp).put("allow_no_key", allowNoKey).apply { preset?.let { put("preset", it) } }

    companion object {
        private const val PLACEHOLDER_MODEL = "model"

        /** Which address note fits [baseUrl]: a user name, password, query or fragment is the one fixable detail; anything else is an address that cannot be used. */
        internal fun addressNote(baseUrl: String): ConnectionNote = baseUrl.trim().toHttpUrlOrNull()
            ?.takeIf { it.username.isNotEmpty() || it.password.isNotEmpty() || it.query != null || it.fragment != null }
            ?.let { ConnectionNote.ADDRESS_EXTRAS } ?: ConnectionNote.ADDRESS_INVALID

        fun fromJson(j: JSONObject) = Connection(
            j.getString("id"), j.getString("name"), ConnectionKind.parse(j.getString("kind")) ?: throw IllegalArgumentException("Unknown connection kind"),
            j.getString("base_url"), j.optBoolean("allow_http"), j.optBoolean("allow_no_key"), j.optString("preset").ifBlank { null },
        )

        /** Reads the store `{"version":1,"connections":[...]}`. Unreadable text or an unknown version is an empty list. */
        fun parse(json: String?): List<Connection> = runCatching {
            val root = JsonGuard.objectValue(json ?: return emptyList())
            if (root.optInt("version", 1) != 1) return emptyList()
            val array = root.getJSONArray("connections")
            (0 until array.length()).mapNotNull { runCatching { fromJson(array.getJSONObject(it)) }.getOrNull() }
        }.getOrDefault(emptyList())

        fun encode(list: List<Connection>): String =
            JSONObject().put("version", 1).put("connections", JSONArray().apply { list.forEach { put(it.json()) } }).toString()
    }
}

/** The model a paired server step runs when the step stores none: the server's own default. */
internal val PAIRED_DEFAULT_MODEL get() = ServerConfig().model

/** A starting point for a new connection. The models are only defaults for the steps that use it. */
data class ConnectionPreset(
    val title: String, val kind: ConnectionKind, val baseUrl: String, val speechModel: String = "", val textModel: String = "", val note: String = "",
    /** The provider's API key page, https on the provider's own domain. Blank until it is verified (guided connect, Q-D). Never built from what the user typed. */
    val keyPage: String = "",
    /** A loose pattern for this provider's keys. It only warns; it never blocks a save. */
    val keyShape: Regex? = null,
    /** How to ask the provider whether a key works. Null when no check is known. */
    val keyCheck: KeyCheckSpec? = null,
    /** A server on this phone or your own network: the editor starts with Allow private HTTP and Keyless server on, so its own Test passes at once. */
    val local: Boolean = false,
) {
    fun supports(task: Task) = if (task == Task.SPEECH) kind.speech else kind.text

    /** True for a provider that cannot transcribe: a text only kind, or a preset that offers a text model and no speech model (Ollama). */
    val textOnly: Boolean get() = !kind.speech || (speechModel.isBlank() && textModel.isNotBlank())

    /** The default model for a step of [task], or blank when the user has to choose. */
    fun modelFor(task: Task) = if (task == Task.SPEECH) speechModel else textModel
}

/** One preset per provider (ADR-004 section 4). OpenAI speech and OpenAI Responses stay apart: different protocol and address rules. */
val CONNECTION_PRESETS = listOf(
    ConnectionPreset("OpenRouter", ConnectionKind.OPENAI_COMPATIBLE, "https://openrouter.ai/api/v1", "openai/whisper-large-v3", "meta-llama/llama-3.3-70b-instruct",
        "Use an OpenRouter key. OpenRouter runs many models, and their prices differ a lot.",
        keyShape = Regex("^sk-or-v1-.+"), keyCheck = KeyCheckSpec.OPENROUTER,
        keyPage = "https://openrouter.ai/settings/keys", // Verified 2026-11-25
    ),
    ConnectionPreset("Groq", ConnectionKind.OPENAI_COMPATIBLE, "https://api.groq.com/openai/v1", "whisper-large-v3", "openai/gpt-oss-120b",
        "Very fast speech and text. Use a Groq API key.", keyShape = Regex("^gsk_.+"), keyCheck = KeyCheckSpec.BEARER_MODELS,
        keyPage = "https://console.groq.com/keys", // Verified 2026-11-25
    ),
    ConnectionPreset("OpenAI", ConnectionKind.OPENAI_COMPATIBLE, "https://api.openai.com/v1", "gpt-transcribe", "gpt-4o-mini",
        "Use an OpenAI API key. whisper-1 and the gpt-4o transcribe models still work until OpenAI shuts them down on 2027-02-26. To keep using one of them, choose it in Advanced, Speech flow.", keyCheck = KeyCheckSpec.OPENAI,
        keyPage = "https://platform.openai.com/api-keys", // Verified 2026-11-25
    ),
    ConnectionPreset("ElevenLabs", ConnectionKind.ELEVENLABS, "https://api.elevenlabs.io/v1", speechModel = "scribe_v2",
        note = "Use an ElevenLabs API key with speech to text access. The free plan includes about 30 minutes a month. Dictionary words are not sent, since ElevenLabs charges 20% more for them.",
        keyCheck = KeyCheckSpec.ELEVENLABS,
        keyPage = "https://elevenlabs.io/app/developers/api-keys", // Verified 2026-11-25
    ),
    ConnectionPreset("Sarvam", ConnectionKind.SARVAM, SarvamSpeechEngine.DEFAULT_URL, speechModel = SarvamSpeechEngine.DEFAULT_MODEL,
        note = "Use a Sarvam API key. Built for Indian languages, including code mixed speech. Long dictations are sent in pieces of at most 30 seconds. " +
            "Sarvam may use your audio to improve its models unless you opt out in your Sarvam account settings.",
        keyPage = "https://dashboard.sarvam.ai/key-management", // Verified 2026-11-25
    ),
    ConnectionPreset("Together", ConnectionKind.OPENAI_COMPATIBLE, "https://api.together.ai/v1", "openai/whisper-large-v3", note = "Use a Together API key.", keyCheck = KeyCheckSpec.BEARER_MODELS,
        keyPage = "https://api.together.ai/settings/api-keys", // Verified 2026-11-25
    ),
    ConnectionPreset("Deepgram", ConnectionKind.DEEPGRAM, DeepgramSpeechEngine.DEFAULT_URL, speechModel = DeepgramSpeechEngine.DEFAULT_MODEL,
        note = "Use a Deepgram API key. Fast, and covers about 55 languages. Each request opts out of Deepgram's model training, " +
            "so Deepgram keeps no audio or text after it answers. Deepgram may price requests that opt out differently, so check your Deepgram invoice.",
        keyCheck = KeyCheckSpec.DEEPGRAM,
        keyPage = "https://console.deepgram.com/", // Verified 2026-11-25
    ),
    ConnectionPreset("Google Gemini", ConnectionKind.GEMINI, GeminiSpeechEngine.DEFAULT_URL, speechModel = GeminiSpeechEngine.DEFAULT_MODEL, textModel = GeminiSpeechEngine.DEFAULT_MODEL,
        note = "Use a Google AI Studio API key for speech and for polishing. A free key works, within Google's free limits. " +
            "On Google's free tier, Google may use what you send (audio and words) to improve its products, and people may review it. Do not use a free key for private recordings.",
        keyShape = Regex("^AIza.+"), keyCheck = KeyCheckSpec.GEMINI,
        keyPage = "https://aistudio.google.com/apikey", // Verified 2026-11-25
    ),
    ConnectionPreset("Anthropic / Claude", ConnectionKind.ANTHROPIC, "https://api.anthropic.com/v1", note = "Use an Anthropic API key. Choose a model available to your account.", keyShape = Regex("^sk-ant-.+"), keyCheck = KeyCheckSpec.ANTHROPIC,
        keyPage = "https://platform.claude.com/keys/api-keys", // Verified 2026-12-22
    ),
    ConnectionPreset("OpenAI Responses", ConnectionKind.OPENAI_RESPONSES, "https://api.openai.com/v1",
        note = "Use an OpenAI API key and a Responses capable model. ChatGPT or Codex sign-in is separate from API key billing.",
        keyCheck = KeyCheckSpec.OPENAI,
        keyPage = "https://platform.openai.com/api-keys", // Verified 2026-11-25
    ),
    ConnectionPreset("Ollama / Local Llama", ConnectionKind.OPENAI_COMPATIBLE, "http://localhost:11434/v1", textModel = "llama3.2",
        note = "Local Llama via Ollama. Allow private HTTP and Keyless server start on in the advanced settings; turn Keyless server off if yours needs a key.", local = true),
    ConnectionPreset("Local Whisper server", ConnectionKind.OPENAI_COMPATIBLE, "http://localhost:8000/v1", speechModel = "whisper-large-v3",
        note = "A Whisper server on this phone or your own network that speaks the OpenAI audio protocol. Allow private HTTP and Keyless server start on in the advanced settings; turn Keyless server off if yours needs a key. Available in the GitHub build only.", local = true),
    ConnectionPreset("My GPU / compatible speech server", ConnectionKind.OPENAI_COMPATIBLE, "", speechModel = "whisper-large-v3"),
    ConnectionPreset("Custom OpenAI compatible", ConnectionKind.OPENAI_COMPATIBLE, "", note = "Needs the audio transcriptions protocol for speech, or chat completions for text."),
    ConnectionPreset("Custom Responses API", ConnectionKind.OPENAI_RESPONSES, ""),
    ConnectionPreset("Custom Anthropic Messages API", ConnectionKind.ANTHROPIC, ""),
)

/** The presets this build can use: an HTTPS only build leaves out the ones whose address is plain HTTP. */
internal val offeredPresets: List<ConnectionPreset> get() = CONNECTION_PRESETS.filterNot { Distribution.needsHttps(it.baseUrl) }

/** Scheme, host and port: the part of an address that decides who receives the traffic. */
internal fun connectionOrigin(baseUrl: String): String =
    baseUrl.trim().toHttpUrlOrNull()?.let { "${it.scheme}://${it.host.lowercase()}:${it.port}" } ?: baseUrl.trim().lowercase()

internal fun connectionPresetFor(connection: Connection) = CONNECTION_PRESETS.firstOrNull { it.title == connection.preset }
    ?: CONNECTION_PRESETS.firstOrNull { it.baseUrl.isNotBlank() && it.kind == connection.kind && it.baseUrl.trimEnd('/') == connection.baseUrl.trim().trimEnd('/') }

/** The kinds whose model list request goes to the address as typed, so one pointed at openrouter.ai gets the public OpenRouter list. */
private val OPENROUTER_LISTING_KINDS = setOf(ConnectionKind.OPENAI_COMPATIBLE, ConnectionKind.OPENAI_RESPONSES, ConnectionKind.ANTHROPIC, ConnectionKind.GEMINI)

/**
 * The preset whose key check applies to [connection]: its own preset when that has a key check. Otherwise the preset of the provider whose
 * public model list the address would reach: Deepgram for a Deepgram connection on one of Deepgram's own hosts (a migrated or restored
 * connection may carry no preset), and OpenRouter for a connection of any kind that lists models through a generic address (OpenAI compatible,
 * OpenAI Responses, Anthropic, Gemini) when that address is the exact host openrouter.ai (a "Custom ..." connection may point there). Those two
 * lists are public and carry no key ([hasPublicModelList]), so without this Test connection would report any key as working. [KeyCheck.url] still
 * pins the host, the port and the path, and the key still goes only to openrouter.ai. Only the key check path uses this: usage identity, prices,
 * the guided buttons and the delete note keep [connectionPresetFor].
 */
internal fun keyCheckPresetFor(connection: Connection): ConnectionPreset? {
    val own = connectionPresetFor(connection)
    if (own?.keyCheck != null) return own
    val host = normalizedHost(connection.baseUrl.trim().toHttpUrlOrNull()?.host)
    val publicListPreset = when {
        connection.kind == ConnectionKind.DEEPGRAM && host in DeepgramSpeechEngine.HOSTS -> CONNECTION_PRESETS.firstOrNull { it.kind == ConnectionKind.DEEPGRAM }
        connection.kind in OPENROUTER_LISTING_KINDS && host == "openrouter.ai" -> CONNECTION_PRESETS.firstOrNull { it.title == "OpenRouter" }
        else -> null
    }
    return publicListPreset ?: own
}

/** The model a new step starts with: the preset default for [task], else blank. */
internal fun defaultModel(connection: Connection, task: Task) = connectionPresetFor(connection)?.modelFor(task).orEmpty()

/** Every place a connection is in use, read straight from the stores. The ids are speech, polishing and writing targets. */
internal data class ConnectionRouting(
    val speechTargets: Set<String> = emptySet(), val polishTargets: Set<String> = emptySet(), val writingTarget: String? = null,
    val speakerTargets: Set<String> = emptySet(),
) {
    companion object {
        fun load(c: Context) = ConnectionRouting(
            SpeechFlows.load(c).steps.map { it.target }.toSet(), // every step counts, even a switched off or held one
            PolishFlows.load(c).steps.map { it.target }.toSet(), WritingChoices.load(c)?.target,
            SpeakerFlows.load(c).steps.map { it.target }.toSet(),
        )
    }
}

/** What a connection is used for right now. Empty means it is safe to delete. The words are ids; [usageSuffix] shows them in the phone's language. */
internal fun connectionUsage(connection: Connection, routing: ConnectionRouting): List<String> = listOfNotNull(
    if (connection.id in routing.speechTargets) "audio" else null,
    if (connection.id in routing.polishTargets) "polishing" else null,
    if (routing.writingTarget == connection.id) "writing" else null,
    if (connection.id in routing.speakerTargets) "speaker labels" else null,
    if (connection.id == PAIRED_SERVER_ID) "paired server" else null,
)

private fun usageLabel(c: Context, use: String): String = when (use) {
    "audio" -> c.getString(R.string.lo_use_audio)
    "polishing" -> c.getString(R.string.lo_use_polishing)
    "writing" -> c.getString(R.string.lo_use_writing)
    "speaker labels" -> c.getString(R.string.lo_use_speaker_labels)
    "paired server" -> c.getString(R.string.lo_use_paired_server)
    else -> use
}

internal fun usageSuffix(c: Context, usage: List<String>) =
    if (usage.isEmpty()) "" else " · " + c.getString(R.string.lo_in_use_for, usage.joinToString(", ") { usageLabel(c, it) })

internal fun connectionSummary(c: Context, connection: Connection, usage: List<String>) =
    "${connection.kind.servesLabel(c)} · ${connectionHost(connection.baseUrl)}${usageSuffix(c, usage)}" + needsHttpsSuffix(c).takeIf { Distribution.needsHttps(connection.baseUrl) }.orEmpty()

/** Shown on a saved or restored connection whose plain HTTP address this build refuses. The connection is kept, never rewritten. */
internal fun needsHttpsSuffix(c: Context): String = " · " + c.getString(R.string.lo_needs_https)

/** The saved connections and the only code that edits them. Every read first makes sure the routing migration ran. */
object Connections {
    const val KEY = "connections"

    fun all(c: Context): List<Connection> {
        RoutingMigration.ensure(c)
        return Connection.parse(c.appPrefs().getString(KEY, null))
    }

    fun get(c: Context, id: String) = all(c).firstOrNull { it.id == id }

    private fun write(c: Context, list: List<Connection>) {
        c.appPrefs().edit().putString(KEY, Connection.encode(list)).apply()
    }

    /** Adds connections that a backup brought: no key (the user types it), nothing else about the phone's routing changes. Fails whole. */
    internal fun addWithoutKeys(c: Context, added: List<Connection>) {
        val list = all(c)
        val fresh = added.filter { a -> list.none { it.id == a.id } }
        if (fresh.isEmpty()) return
        check(c.appPrefs().edit().putString(KEY, Connection.encode(list + fresh)).commit()) { "Could not save the connections. Nothing was changed." }
    }

    /** A name already stored on this same connection stays valid, so older duplicates never lock a connection. */
    fun requireName(c: Context, connection: Connection) {
        val all = all(c)
        if (all.any { it.id == connection.id && it.name == connection.name }) return
        if (all.any { it.id != connection.id && sameName(it.name, connection.name) }) {
            throw ConnectionProblem(ConnectionNote.NAME_TAKEN, "You already have a connection named ${connection.name.trim()}. Choose a different name.", name = connection.name.trim())
        }
    }

    /**
     * Saves the connection and its key. A new address is a new recipient of the user's audio and text, so every step of
     * this connection in both flows keeps its place but waits for the user to agree again. Returns true when that happened.
     * Editing never touches a step's model.
     */
    fun save(c: Context, connection: Connection, key: String): Boolean {
        connection.validate(key)
        requireName(c, connection)
        val list = all(c) // also makes sure the migration ran before the raw reads below
        val p = c.appPrefs()
        val old = list.firstOrNull { it.id == connection.id }
        // A new origin, or steps that already point at an id with no stored connection, are a new recipient: hold them.
        val orphans = old == null && (SpeechFlows.read(p).steps.any { it.target == connection.id } || PolishFlows.read(p).steps.any { it.target == connection.id } ||
            SpeakerFlows.read(p).steps.any { it.target == connection.id })
        val moved = orphans || (old != null && connectionOrigin(old.baseUrl) != connectionOrigin(connection.baseUrl))
        val oldKey = SecureKeyStorage.profileApiKey(c, connection.id)
        val mirroredHere = p.getString("selected_speech_profile", null) == connection.id
        var removed = false
        val write = {
            // One commit: the holds (raw, with no whole flow validation that a dangling sibling step could trip), the cleared
            // writing choice and the connection itself. Nothing can route to the new address between them.
            // Fails closed: the old provider's key is cleared first, so a later key write that fails leaves no key, never old key plus new address.
            if (moved) SecureKeyStorage.saveProfileApiKey(c, connection.id, "")
            val edit = p.edit()
            if (moved) {
                SpeechFlows.holdInto(edit, p, connection.id)
                PolishFlows.holdInto(edit, p, connection.id)
                SpeakerFlows.holdInto(edit, p, connection.id)
                if (WritingChoices.read(p)?.target == connection.id) edit.remove(WritingChoices.KEY) // the user picks it again in Providers
            }
            // An edit that leaves the connection unable to do speech (Gemini moved off Google) can never run its speech steps: drop them in the same commit.
            removed = !connection.supports(Task.SPEECH) && SpeechFlows.removeInto(edit, p, connection.id)
            // The legacy single selection copied this connection's address and key: forget them with the steps, so nothing keeps pointing at the old address.
            if (removed && mirroredHere) edit.remove("selected_speech_profile").putBoolean("use_local", true).putBoolean("server_enabled", false).remove("server_url")
            edit.putString(KEY, Connection.encode(list.filterNot { it.id == connection.id } + connection))
            if (!edit.commit()) throw ConnectionProblem(ConnectionNote.NOT_SAVED, "Could not save the connection. Nothing was changed.")
            SecureKeyStorage.saveProfileApiKey(c, connection.id, key)
        }
        // The paired server is elsewhere now: what was started for the old address stops before anything is written, also when a write fails, and
        // a client built during the writes sends nothing.
        if (connection.id == PAIRED_SERVER_ID && old != null && old.baseUrl != connection.baseUrl) PairedForgets.removing(null) { ServerJobs.stop(); write() }
        else write()
        // The mirror copied the key of the old address. It is written again below when this connection still comes first.
        if (moved && mirroredHere) runCatching { SecureKeyStorage.saveServerApiKey(c, "") }
        // The copies an upgrade left of the key or the address that was replaced.
        if (moved || oldKey != key) runCatching { clearMergedSlots(c, connection.id); clearReplacedCopies(c, oldKey) }
        // Paired again, or another connection with a forgotten server's address and key: those are wanted now.
        PairedForgets.allow(connection.baseUrl, key)
        // Best effort: the legacy mirror follows the flow's first usable step. A failure here cannot undo or skip a hold.
        if (removed && mirroredHere) runCatching { SecureKeyStorage.saveServerApiKey(c, "") }
        runCatching { if (removed || SpeechFlows.load(c).steps.any { it.target == connection.id }) SpeechFlows.save(c, SpeechFlows.load(c)) }
        return moved
    }

    /** Throws when [newName] is blank, too long or taken, without changing anything. */
    fun rename(c: Context, id: String, newName: String): Connection {
        val existing = get(c, id) ?: throw ConnectionProblem(ConnectionNote.GONE, "This connection no longer exists")
        val renamed = existing.copy(name = newName.trim())
        if (renamed.name.isBlank() || renamed.name.length > 80) throw ConnectionProblem(ConnectionNote.NAME_NEEDED, "Enter a name of up to 80 characters")
        requireName(c, renamed)
        write(c, all(c).map { if (it.id == id) renamed else it })
        return renamed
    }

    /**
     * Saves the paired server without touching the user's speech flow, so a new address can never rebuild it.
     * [model] and [language] belong to the paired speech step: the first one in the flow takes them. A changed address
     * holds the steps until the user agrees again. Returns true when the caller should offer the "Add to your flow" sheet:
     * the server is not in the flow yet, or it is held.
     */
    fun pairServer(c: Context, name: String, address: String, token: String, allowHttp: Boolean, model: String, language: String, allowNoKey: Boolean = false): Boolean {
        val connection = Connection(PAIRED_SERVER_ID, name.trim(), ConnectionKind.PAIRED, address.trim(), allowHttp, allowNoKey)
        connection.asProfile(Task.SPEECH, model.trim(), language.trim()).validate(token.trim()) // fail before anything is written
        save(c, connection, token.trim())
        // The connection and any hold are already stored. These follow-ups are best effort: a dangling step elsewhere must not undo them.
        val flow = SpeechFlows.load(c)
        val first = flow.steps.indexOfFirst { it.target == PAIRED_SERVER_ID }
        if (first >= 0 && (flow.steps[first].model != model.trim() || flow.steps[first].language != language.trim())) {
            runCatching { SpeechFlows.save(c, flow.copy(steps = flow.steps.mapIndexed { i, s -> if (i == first) s.copy(model = model.trim(), language = language.trim()) else s })) }
        }
        val now = SpeechFlows.load(c)
        runCatching { SpeechFlows.save(c, now) } // the mirrored address keys follow whatever the flow's first step says
        // Deletes that waited for this server can go now.
        if (runCatching { VoiceDeletionQueue.queuedIds(c).isNotEmpty() }.getOrDefault(false)) runCatching { VoiceSyncWorker.schedule(c) }
        return now.steps.firstOrNull { it.target == PAIRED_SERVER_ID }?.held ?: true
    }

    /** Removes the connection, its key, and every step and choice that used it. Steps of a merged away profile are not touched. */
    fun remove(c: Context, connection: Connection) {
        if (connection.kind != ConnectionKind.PAIRED) return removeNow(c, connection)
        // Nothing goes on talking to the server, and no waiting server delete keeps its token. A failure in the queue stops with nothing removed.
        val stored = get(c, connection.id) ?: connection
        // A token that cannot be read right now stops here, with nothing removed: it could not be refused afterwards.
        val token = SecureKeyStorage.readableProfileApiKey(c, stored.id)
        val origin = connectionOrigin(stored.baseUrl)
        // Another connection the person keeps may use the same address and key: that one goes on working.
        val kept = all(c).any { it.id != stored.id && connectionOrigin(it.baseUrl) == origin && runCatching { SecureKeyStorage.profileApiKey(c, it.id) }.getOrNull() == token }
        PairedForgets.removing(if (kept) null else stored.baseUrl to token) {
            // Before the flow changes, so no waiting file is started on another step in between.
            pauseSharedFiles(c)
            synchronized(VoiceDeletionQueue.lock) { VoiceDeletionQueue.forget(c); removeNow(c, connection) }
            // An older copy of the token may be left where another step was noted as the selected one.
            if (!kept && token.isNotBlank() && SecureKeyStorage.serverApiKey(c) == token) SecureKeyStorage.saveServerApiKey(c, "")
        }
    }

    /**
     * A shared file that already has some of its words does not go on with another step by itself: it waits for Continue. The one that is
     * running stops on its own, and one that has not begun takes the flow as it is then.
     */
    private fun pauseSharedFiles(c: Context) {
        val jobs = ShareJobs.get(c)
        var paused = false
        jobs.all().forEach { job ->
            jobs.update(job.id) {
                if (!it.state.runnable || it.piecesDone == 0 || LiveJob(it.id, LiveKind.SHARE_IMPORT) in LiveWork.jobs.value) it
                else it.copy(state = ShareState.PAUSED_ASK, failure = ShareFailure.ROUTE_FORGOTTEN).also { paused = true }
            }
        }
        if (paused) runCatching { ShareImportService.postContinueNotice(c, ShareFailure.ROUTE_FORGOTTEN) }
    }

    private fun removeNow(c: Context, connection: Connection) {
        val prefs = c.appPrefs()
        val wasSelected = prefs.getString("selected_speech_profile", null) == connection.id
        SpeechFlows.dropTarget(c, connection.id)
        // Another step may now own the mirrored server prefs, so blank them only when the flow fell back to the phone.
        if (wasSelected && prefs.getBoolean("use_local", true)) {
            SecureKeyStorage.saveServerApiKey(c, "")
            prefs.edit().remove("selected_speech_profile").putBoolean("server_enabled", false).remove("server_url").apply()
        }
        PolishFlows.dropTarget(c, connection.id)
        SpeakerFlows.dropTarget(c, connection.id)
        if (WritingChoices.load(c)?.target == connection.id) WritingChoices.save(c, null)
        val removedKey = SecureKeyStorage.profileApiKey(c, connection.id)
        // The keys go while the connection is still listed, so a clear that fails can be tried again. The slot goes last: it says which copies to clear.
        if (removedKey.isNotBlank()) {
            if (SecureKeyStorage.groqApiKey(c) == removedKey) SecureKeyStorage.saveGroqApiKey(c, "")
            if (SecureKeyStorage.cleanupApiKey(c) == removedKey) SecureKeyStorage.saveCleanupApiKey(c, "")
        }
        clearMergedSlots(c, connection.id)
        SecureKeyStorage.saveProfileApiKey(c, connection.id, "")
        write(c, all(c).filterNot { it.id == connection.id })
    }

    /**
     * Undoes only what a guided confirm just wrote: acts only when the stored record equals [written] and its key slot holds
     * [writtenKey] or nothing. Without [before], removes a connection this tap created unless any flow, writing choice, or legacy
     * mirror names it. With [before], clears the new slot, commits the remembered record, and only when that commit succeeded puts the old key
     * slot back exactly as it was stored ([beforeSlot], needing no Keystore). A slot that still holds that text is left alone.
     * The order keeps an old key from ever sitting beside a new address. Throws when a step of the undo is refused: the caller must then not
     * claim the old state is back.
     * Answers true when the old state is back: the undo ran, or [repairOldKey] put the old key back beside the old record. Answers false when it
     * changed nothing (the stored record is neither [written] nor [before], or the slot holds a key somebody else wrote, or a flow still names it).
     */
    internal fun discard(c: Context, written: Connection, writtenKey: String, before: Connection? = null, beforeSlot: SecureKeyStorage.KeySlot? = null): Boolean {
        val list = all(c)
        val stored = list.firstOrNull { it.id == written.id } ?: return false
        if (stored != written) return repairOldKey(c, stored, written, writtenKey, before, beforeSlot)
        val slotNow = SecureKeyStorage.profileSlot(c, written.id)
        val unchangedOld = before != null && beforeSlot != null && slotNow.raw == beforeSlot.raw &&
            connectionOrigin(before.baseUrl) == connectionOrigin(written.baseUrl)
        if (!unchangedOld) {
            val currentKey = SecureKeyStorage.profileApiKey(c, written.id)
            if (currentKey != writtenKey && currentKey.isNotEmpty()) return false
        }
        if (before == null) {
            val p = c.appPrefs()
            val id = written.id
            if (SpeechFlows.read(p).steps.any { it.target == id } ||
                PolishFlows.read(p).steps.any { it.target == id } ||
                SpeakerFlows.read(p).steps.any { it.target == id } ||
                WritingChoices.read(p)?.target == id ||
                p.getString("selected_speech_profile", null) == id
            ) return false
            SecureKeyStorage.saveProfileApiKey(c, id, "")
            write(c, list.filterNot { it.id == id })
            return true
        }
        if (!unchangedOld) SecureKeyStorage.saveProfileApiKey(c, written.id, "")
        check(c.appPrefs().edit().putString(KEY, Connection.encode(list.filterNot { it.id == written.id } + before)).commit())
        if (!unchangedOld && beforeSlot != null) check(SecureKeyStorage.restoreProfileSlot(c, before.id, beforeSlot))
        return true
    }

    /**
     * The first key clear of an address change can be refused (a full disk) after the running app already lost the old key, while the old record stays
     * stored. The record is then [before] and the slot differs from [beforeSlot]. Puts [beforeSlot] back, only beside that old record (same id and
     * address). A slot that is empty or holds [writtenKey] is replaced; a slot with any other key is left alone, somebody else wrote it. Throws when
     * the restore is refused. True when the old key is back, false when nothing was changed.
     */
    private fun repairOldKey(c: Context, stored: Connection, written: Connection, writtenKey: String, before: Connection?, beforeSlot: SecureKeyStorage.KeySlot?): Boolean {
        if (before == null || beforeSlot == null || stored != before) return false
        val slotNow = SecureKeyStorage.profileSlot(c, before.id)
        if (slotNow.raw == beforeSlot.raw) return false
        val currentKey = SecureKeyStorage.profileApiKey(c, before.id)
        val ours = slotNow.raw == null || (writtenKey.isNotEmpty() && currentKey == writtenKey)
        if (!ours) return false
        check(SecureKeyStorage.restoreProfileSlot(c, before.id, beforeSlot))
        return true
    }

    /** The connection that each merged older profile became ([RoutingMigration.ALIASES_KEY]). */
    private fun aliases(c: Context): Map<String, String> = runCatching {
        val json = JsonGuard.objectValue(c.appPrefs().getString(RoutingMigration.ALIASES_KEY, null)!!)
        json.keys().asSequence().associateWith { json.getString(it) }
    }.getOrDefault(emptyMap())

    /** The key slots of the older profiles merged into [id]. Each holds a copy of its key, and no connection reads one. */
    private fun mergedSlots(c: Context, id: String): List<String> {
        val kept = all(c).map { it.id }.toSet()
        return aliases(c).filter { (profile, target) -> target == id && profile != id && profile !in kept }.keys.toList()
    }

    private fun clearMergedSlots(c: Context, id: String) = mergedSlots(c, id).forEach { SecureKeyStorage.saveProfileApiKey(c, it, "") }

    /** The older Groq and cleanup slots that copied [replaced], once no connection uses that key. */
    private fun clearReplacedCopies(c: Context, replaced: String) {
        if (replaced.isBlank() || all(c).any { SecureKeyStorage.profileApiKey(c, it.id) == replaced }) return
        if (SecureKeyStorage.groqApiKey(c) == replaced) SecureKeyStorage.saveGroqApiKey(c, "")
        if (SecureKeyStorage.cleanupApiKey(c) == replaced) SecureKeyStorage.saveCleanupApiKey(c, "")
    }

    /**
     * At app start: removes key copies that an earlier version could leave behind. Waits for the routing migration, which may still need them.
     * A merged profile's slot goes when its connection is gone or now has another key. The mirrored key goes unless it may still be needed.
     */
    fun dropUnownedKeyCopies(c: Context) {
        val p = c.appPrefs()
        if (p.getInt(RoutingMigration.VERSION_KEY, 0) < 2) return
        val list = all(c)
        val ids = list.map { it.id }.toSet()
        val merged = aliases(c)
        merged.forEach { (profile, target) ->
            if (profile == target || profile in ids) return@forEach
            // A key that cannot be read right now is not taken for a different one.
            val stale = target !in ids || runCatching {
                SecureKeyStorage.profileApiKey(c, profile) != SecureKeyStorage.readableProfileApiKey(c, target)
            }.getOrDefault(false)
            if (stale) SecureKeyStorage.saveProfileApiKey(c, profile, "")
        }
        val selected = p.getString("selected_speech_profile", null)
        if (selected != null && (merged[selected] ?: selected) in ids) return
        // With no selection noted, an older build that would not use the phone would use the mirror.
        if (selected == null && !p.getBoolean("use_local", true)) return
        if (!mayBeOnlyServerKey(c, list)) SecureKeyStorage.saveServerApiKey(c, "")
    }

    /**
     * Whether the mirrored key may be the one copy of an own server's token: a server is switched on, the old migration made no paired connection,
     * no connection holds the key, and the address is not a public provider's.
     */
    private fun mayBeOnlyServerKey(c: Context, list: List<Connection>): Boolean {
        val p = c.appPrefs()
        if (!p.getBoolean("server_enabled", false) || list.any { it.kind == ConnectionKind.PAIRED }) return false
        if (p.getString("server_url", "").orEmpty().toHttpUrlOrNull()?.host in RoutingMigration.HOST_NAMES) return false
        val mirrored = SecureKeyStorage.serverApiKey(c)
        return mirrored.isBlank() || list.none { SecureKeyStorage.profileApiKey(c, it.id) == mirrored }
    }

    /** Connections no route uses. The paired server is never listed. */
    fun unused(c: Context): List<Connection> {
        val routing = ConnectionRouting.load(c)
        return all(c).filter { connectionUsage(it, routing).isEmpty() }
    }

    fun removeUnused(c: Context): List<Connection> = unused(c).also { list -> list.forEach { remove(c, it) } }

    /** Removes the pairing token and, when the mirrored server prefs are the paired server's, switches dictation to the phone. */
    fun forgetPairedServer(c: Context) {
        val mirrored = c.appPrefs().getString("selected_speech_profile", null)
        get(c, PAIRED_SERVER_ID)?.let { remove(c, it) }
        // Another speech step owns the mirrored server prefs, so leave them alone.
        if (mirrored == null || mirrored == PAIRED_SERVER_ID) {
            // remove() already pruned the flow (and added the phone if nothing else is on). Re-save to refresh the mirrored legacy prefs.
            runCatching { SpeechFlows.save(c, SpeechFlows.load(c)) }
            SecureKeyStorage.saveServerApiKey(c, "")
            c.appPrefs().edit().putBoolean("server_enabled", false).remove("server_url").apply()
        }
    }
}

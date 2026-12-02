package dev.sudharsana.babbleflow

import android.content.Context
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject

/**
 * Connections and flows in a backup, without keys (ADR-008 G10, owner question 3). What is saved is an allowlist, built field by field from the
 * stored connections and flows, never copied from their JSON, so nothing else can ride along:
 *
 * * a connection: `id`, `name`, `kind`, `base_url`, `preset`;
 * * a speech step: `target`, `model`, `language`, `skip_in_private`, `languages`;
 * * a polishing step: `target`, `model`.
 *
 * **Never in it:** API keys, the pairing token, the paired server (it is paired again on the new phone), `allow_http` and `allow_no_key`, the writing
 * choice, step ids, `enabled`, `held`, `added_at`, `on_empty`, `cloud_allowed` and the polishing switch. A connection whose address is not https is
 * left out too.
 *
 * **Restoring treats all of it as untrusted** and can only add: a connection with an id the phone has is kept as it is; a new one needs an https
 * address with no credentials, gets no key (the user types it before the connection works), and is saved with `allow_http` and `allow_no_key` off.
 * Its steps join the flows **held**: they get no audio or text until the user agrees to them again, the way a changed address does. "Phone and my server
 * only", the order and switches of the flows, and the writing choice are never touched.
 */
internal object RoutingBackup {
    const val VERSION = 1
    const val MAX_CONNECTIONS = 50
    const val MAX_STEPS = 100
    const val MAX_BYTES = 256 * 1024

    /** The only JSON object keys that can appear in the encoded document (a test scans the output against this). */
    val DOCUMENT_KEYS = setOf("v", "connections", "speech_steps", "polish_steps", "polish_phone", "polish_phone_at")
    val CONNECTION_KEYS = setOf("id", "name", "kind", "base_url", "preset")
    val SPEECH_STEP_KEYS = setOf("target", "model", "language", "skip_in_private", "languages")
    val POLISH_STEP_KEYS = setOf("target", "model")

    private val ID = Regex("[A-Za-z0-9_-]{1,64}")
    private val LANGUAGE = Regex("[A-Za-z0-9_-]{1,16}")
    private val MODEL = Regex("[\\x21-\\x7e]{0,200}")
    private val PRESETS get() = CONNECTION_PRESETS.map { it.title }.toSet()

    class Step(val target: String, val model: String, val language: String, val skipInPrivate: Boolean, val languages: Set<String>?)

    /** What a backup carried and passed the checks. [dropped] counts entries that did not. */
    class Snapshot(val connections: List<Connection>, val speech: List<Step>, val polish: List<Step>, val dropped: Int,
        /** The polishing flow had an active This phone step. It has no connection and no key, so it needs no hold. */
        val polishPhone: Boolean = false,
        /** How many of the backed up polishing steps came before the phone step, so a restore puts it back in its place. */
        val polishPhoneAt: Int = 0)

    class Result(val added: Int, val kept: Int, val skipped: Int, val speechHeld: Int, val polishHeld: Int)

    /** Whether a connection goes into a backup: not the paired server, not an unknown kind, and an https address. */
    private fun backedUp(c: Connection) = c.id != PAIRED_SERVER_ID && c.kind != ConnectionKind.PAIRED && ID.matches(c.id) && restorableAddress(c.baseUrl) != null

    /** [address] trimmed when it is a plain https address (a host, no credentials, query or fragment, at most 300 characters), else null. */
    fun restorableAddress(address: String): String? {
        val trimmed = address.trim()
        if (trimmed.length > 300 || trimmed.any { it.isISOControl() || it.isWhitespace() }) return null
        // OkHttp reads "https:///v1" as the host "v1": a host must follow the two slashes.
        if (!trimmed.startsWith("https://") || trimmed.removePrefix("https://").startsWith("/")) return null
        val url = trimmed.toHttpUrlOrNull() ?: return null
        if (url.scheme != "https" || url.host.isEmpty() || url.username.isNotEmpty() || url.password.isNotEmpty() || url.fragment != null || url.query != null) return null
        if (url.pathSegments.any(::looksLikeSecret)) return null
        return trimmed
    }

    /**
     * Whether a path segment looks like it carries a credential: a Telegram style `bot<digits>:<token>`, a JWT, a Google `AIza` key, a `sk-`, `sk-proj-`, `sk-ant-api03-`, `xi-` or `key-` style prefix whose
     * tail mixes digits with upper and lower case, a hex run of 40 or more characters (the account ids in provider paths are 32; no provider path carries a 40 character hex id, which is a SHA-1 sized secret), base64 with `+` or `=`, or one long run of letters and digits with no separator that mixes digits and letters and is not plain hex (account ids such
     * as Cloudflare's are hex and stay). Words joined by hyphens, underscores, dots or dates (a dated name such as `key-vault-2024-01-01-preview` is a name) (`gpt-4o-transcribe-2025-03-20`, `key-management-service`,
     * `token_exchange`, `us-central1`, `models/gemini-1.5-flash:generateContent`) are names, not keys. This is a guard against a key typed into the address
     * field, not a promise: only the key field is otherwise left out of a backup.
     */
    internal fun looksLikeSecret(segment: String): Boolean {
        if (BOT.matches(segment) || JWT.matches(segment) || GOOGLE_KEY.matches(segment)) return true
        if (PREFIXED.matches(segment) && !DATE.containsMatchIn(segment)) {
            val tail = segment.substring(segment.indexOfFirst { it == '-' || it == '_' } + 1)
            val digits = tail.count { it.isDigit() }
            if (tail.any { it.isLetter() } && (digits >= 3 || (digits >= 1 && tail.any { it.isUpperCase() } && tail.any { it.isLowerCase() }))) return true
        }
        if (HEX.matches(segment) && segment.length >= 40) return true
        if (BASE64.matches(segment) && (segment.contains('+') || segment.endsWith("="))) return true
        if (segment.length >= 24 && ALNUM.matches(segment) && !HEX.matches(segment) && segment.any { it.isDigit() } && segment.any { it.isLetter() }) return true
        return false
    }

    private val BOT = Regex("(?i)bot\\d{6,}:[A-Za-z0-9_-]{20,}")
    private val JWT = Regex("eyJ[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]*")
    private val GOOGLE_KEY = Regex("AIza[A-Za-z0-9_-]{30,}")
    private val PREFIXED = Regex("(?i)(sk|xi|key|tok|ghp|gsk|pk|rk)[-_][A-Za-z0-9_-]{20,}")
    private val BASE64 = Regex("[A-Za-z0-9+_-]{20,}={0,2}")
    private val DATE = Regex("(^|[-_])(19|20)\\d{2}-\\d{2}(-\\d{2})?([-_]|$)")
    private val ALNUM = Regex("[A-Za-z0-9]+")
    private val HEX = Regex("[0-9a-fA-F]+")

    /** Why a connection is not in a backup (the paired server is left out silently: it is paired again by hand). */
    enum class LeftOut { NOT_HTTPS, LOOKS_LIKE_KEY }

    /** The connections of [connections] that a backup leaves out for a reason the user can fix, with that reason. Reads no key. */
    fun leftOut(connections: List<Connection>): List<Pair<Connection, LeftOut>> = connections
        .filter { it.id != PAIRED_SERVER_ID && it.kind != ConnectionKind.PAIRED && ID.matches(it.id) }
        .mapNotNull { c ->
            if (restorableAddress(c.baseUrl) != null) return@mapNotNull null
            val url = c.baseUrl.trim().toHttpUrlOrNull()
            c to if (url != null && url.scheme == "https" && url.pathSegments.any(::looksLikeSecret)) LeftOut.LOOKS_LIKE_KEY else LeftOut.NOT_HTTPS
        }

    /** One line for the screen, or null when nothing is left out. Names the connections (they are the user's own labels) and the way to fix it. */
    fun leftOutLine(list: List<Pair<Connection, LeftOut>>): String? {
        if (list.isEmpty()) return null
        val key = list.filter { it.second == LeftOut.LOOKS_LIKE_KEY }.map { it.first.name }
        val http = list.filter { it.second == LeftOut.NOT_HTTPS }.map { it.first.name }
        return buildList {
            if (key.isNotEmpty()) add("Left out of the backup because its address looks like it contains a key: ${key.joinToString(", ")}. Put the key in the key field instead.")
            if (http.isNotEmpty()) add("Left out of the backup because its address is not a plain https address: ${http.joinToString(", ")}.")
        }.joinToString(" ")
    }

    /** The document for the phone's current connections and flows. */
    fun encode(c: Context): ByteArray = encode(Connections.all(c), SpeechFlows.load(c), PolishFlows.load(c))

    fun encode(connections: List<Connection>, speech: SpeechFlow, polish: PolishFlow): ByteArray {
        val included = connections.filter(::backedUp).sortedBy { it.id }
        val ids = included.map { it.id }.toSet()
        val root = JSONObject().put("v", VERSION)
        root.put("connections", JSONArray().apply {
            included.forEach { put(JSONObject().put("id", it.id).put("name", it.name).put("kind", it.kind.wire).put("base_url", it.baseUrl.trim()).apply { it.preset?.let { p -> put("preset", p) } }) }
        })
        root.put("speech_steps", JSONArray().apply {
            speech.steps.filter { !it.isPhone && it.target in ids }.take(MAX_STEPS).forEach {
                put(JSONObject().put("target", it.target).put("model", it.model).put("language", it.language).put("skip_in_private", it.skipInPrivate)
                    .apply { it.languages?.let { l -> put("languages", JSONArray(l.sorted())) } })
            }
        })
        root.put("polish_steps", JSONArray().apply {
            polish.steps.filter { !it.isPhone && it.target in ids }.take(MAX_STEPS).forEach { put(JSONObject().put("target", it.target).put("model", it.model)) }
        })
        polish.steps.indexOfFirst { it.isPhone && it.active }.takeIf { it >= 0 }?.let { at ->
            root.put("polish_phone", true)
            // The place among the steps this backup carries (the phone step itself and steps of connections that are left out do not count).
            root.put("polish_phone_at", polish.steps.take(at).count { !it.isPhone && it.target in ids }.coerceAtMost(MAX_STEPS))
        }
        return root.toString().toByteArray(Charsets.UTF_8)
    }

    /** Reads an untrusted document. Throws [IllegalArgumentException] for one that is not a document of this kind; bad entries inside it are dropped and counted. */
    fun parse(bytes: ByteArray): Snapshot {
        require(bytes.size <= MAX_BYTES) { "Too large" }
        val text = String(bytes, Charsets.UTF_8)
        require(JsonGuard.problem(text, 6) == null) { "Not a connections document" }
        val root = try { JsonGuard.objectValue(text) } catch (_: org.json.JSONException) { throw IllegalArgumentException("Not a connections document") }
        require(root.optInt("v", -1) == VERSION) { "Unknown connections version" }
        var dropped = 0
        val connections = ArrayList<Connection>()
        val seen = HashSet<String>()
        val list = root.optJSONArray("connections") ?: JSONArray()
        require(list.length() <= MAX_CONNECTIONS) { "Too many connections" }
        for (i in 0 until list.length()) {
            val connection = list.optJSONObject(i)?.let(::connection)
            if (connection == null || !seen.add(connection.id)) dropped++ else connections += connection
        }
        fun steps(key: String, speech: Boolean): List<Step> {
            val array = root.optJSONArray(key) ?: return emptyList()
            require(array.length() <= MAX_STEPS) { "Too many steps" }
            return (0 until array.length()).mapNotNull { i -> array.optJSONObject(i)?.let { step(it, speech) }.also { if (it == null) dropped++ } }
        }
        return Snapshot(connections, steps("speech_steps", true), steps("polish_steps", false), dropped, root.optBoolean("polish_phone", false), root.optInt("polish_phone_at", 0).coerceIn(0, MAX_STEPS))
    }

    private fun connection(j: JSONObject): Connection? {
        val id = j.optString("id")
        val kind = ConnectionKind.parse(j.optString("kind"))
        val name = j.optString("name").trim()
        val address = restorableAddress(j.optString("base_url")) ?: return null
        val preset = if (j.has("preset") && !j.isNull("preset")) j.optString("preset") else null
        if (!ID.matches(id) || id == PAIRED_SERVER_ID || id == PHONE_TARGET || kind == null || kind == ConnectionKind.PAIRED) return null
        if (name.isEmpty() || name.length > 80 || name.any { it.isISOControl() }) return null
        if (preset != null && preset !in PRESETS) return null
        val connection = Connection(id, name, kind, address, allowHttp = false, allowNoKey = false, preset = preset)
        // The same address checks a saved connection passes, for each thing it serves.
        val ok = runCatching {
            if (connection.supports(Task.SPEECH)) connection.asProfile(Task.SPEECH, "model").endpoint()
            if (kind.text) connection.asProfile(Task.POLISH, "model").endpoint()
        }.isSuccess
        return connection.takeIf { ok }
    }

    private fun step(j: JSONObject, speech: Boolean): Step? {
        val target = j.optString("target")
        val model = j.optString("model")
        if (!ID.matches(target) || target == PHONE_TARGET || target == PAIRED_SERVER_ID || !MODEL.matches(model) || model.isBlank()) return null
        val language = if (speech) j.optString("language", "auto").ifBlank { "auto" } else "auto"
        if (!LANGUAGE.matches(language)) return null
        val languages = j.optJSONArray("languages")?.let { a ->
            if (a.length() > 20) return null
            (0 until a.length()).map { a.optString(it) }.also { l -> if (l.any { !LANGUAGE.matches(it) }) return null }.toSet()
        }
        return Step(target, model, language, speech && j.optBoolean("skip_in_private"), languages)
    }

    /**
     * Adds what [snapshot] carries. Connections come without keys; steps come held. Nothing already on the phone changes. Not meant for the main
     * thread (it writes preferences).
     */
    fun apply(c: Context, snapshot: Snapshot, now: Long = System.currentTimeMillis()): Result {
        val local = Connections.all(c)
        var kept = 0
        var skipped = snapshot.dropped
        val added = ArrayList<Connection>()
        for (incoming in snapshot.connections) {
            if (local.any { it.id == incoming.id }) { kept++; continue }
            var name = incoming.name
            var n = 2
            while ((local + added).any { sameName(it.name, name) }) name = "${incoming.name.take(70)} ($n)".also { n++ }
            added += incoming.copy(name = name, allowHttp = false, allowNoKey = false)
        }
        if (added.isNotEmpty()) {
            // A key slot with one of these ids (left by a connection that was removed) must not meet a new address.
            added.forEach { SecureKeyStorage.saveProfileApiKey(c, it.id, "") }
            Connections.addWithoutKeys(c, added)
        }
        val all = Connections.all(c)
        val byId = all.associateBy { it.id }
        // Only steps of connections this restore itself brought (a connection the phone already had is the user's: a backup cannot hang new,
        // even held, steps on it), that serve the task.
        val brought = added.map { it.id }.toSet()
        val speech = snapshot.speech.filter { s -> s.target in brought && byId[s.target]?.supports(Task.SPEECH) == true }
        val polish = snapshot.polish.filter { s -> s.target in brought && byId[s.target]?.supports(Task.POLISH) == true }
        var speechHeld = 0
        var polishHeld = 0
        runCatching {
            val flow = SpeechFlows.load(c)
            val fresh = speech.filter { s -> flow.steps.none { it.target == s.target && it.model == s.model && it.language == s.language } }
                .distinctBy { Triple(it.target, it.model, it.language) }
            if (fresh.isNotEmpty()) {
                val steps = fresh.map { FlowStep(it.target, enabled = true, skipInPrivate = it.skipInPrivate, languages = it.languages, addedAt = 1, held = true, id = newStepId("r"), model = it.model, language = it.language) }
                SpeechFlows.save(c, flow.copy(steps = flow.steps + steps))
                speechHeld = steps.size
            }
        }.onFailure { skipped += speech.size }
        runCatching {
            val flow = PolishFlows.load(c)
            val fresh = polish.filter { s -> flow.steps.none { it.target == s.target && it.model == s.model } }.distinctBy { it.target to it.model }
            if (fresh.isNotEmpty()) {
                val steps = fresh.map { FlowStep(it.target, enabled = true, addedAt = 1, held = true, id = "c-" + java.util.UUID.randomUUID().toString().take(8), model = it.model) }
                PolishFlows.save(c, flow.copy(steps = flow.steps + steps))
                polishHeld = steps.size
            }
        }.onFailure { skipped += polish.size }
        // The This phone step comes back as it was: it sends nothing anywhere and has no key, so there is nothing to hold. A phone that has one keeps its own.
        if (snapshot.polishPhone) runCatching {
            val flow = PolishFlows.load(c)
            if (flow.steps.none { it.isPhone }) {
                // Back in its place: after the steps the phone already had, and before the restored steps that came after it in the backup.
                val own = (flow.steps.size - polishHeld).coerceAtLeast(0)
                val at = (own + snapshot.polishPhoneAt).coerceIn(0, flow.steps.size)
                PolishFlows.save(c, flow.copy(steps = flow.steps.toMutableList().apply { add(at, FlowStep(PHONE_TARGET, addedAt = now, id = "phone-polish")) }))
            }
        }
        return Result(added.size, kept, skipped, speechHeld, polishHeld)
    }

    /** The sentence for the user, without a connection name or an address. */
    fun describe(r: Result): String = buildString {
        append(if (r.added == 1) "1 connection restored" else "${r.added} connections restored")
        if (r.kept > 0) append(" · ${r.kept} kept as on this phone")
        if (r.skipped > 0) append(" · ${r.skipped} not restored")
        if (r.added > 0 || r.speechHeld > 0 || r.polishHeld > 0) append(". Each one needs its API key before it works, and its steps wait for your OK in Connections.")
    }
}

package dev.sudharsana.babbleflow

import androidx.annotation.VisibleForTesting
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import kotlin.coroutines.resume

/** How a provider wants the key. The key travels in exactly one header and nowhere else. */
enum class KeyAuth { BEARER, ANTHROPIC, GOOGLE, ELEVENLABS, DEEPGRAM }

/**
 * How to ask one provider whether a key works, as data (guided connect design, section 1). A free request that needs a valid key.
 * [rejected] answers mean the key is wrong. [mustNameKey] narrows that: the answer only counts as rejected when its body names the key
 * (Gemini answers 400 for other faults too). [limitedKeyMarker] is a 401 body fragment that means the key is real but limited, which counts as Works.
 * Every other answer is Could not check, including a 403 from a restricted OpenAI key.
 */
data class KeyCheckSpec(
    val path: String, val auth: KeyAuth, val works: Set<Int> = setOf(200), val rejected: Set<Int> = setOf(401),
    val mustNameKey: Boolean = false, val limitedKeyMarker: String? = null,
) {
    companion object {
        val OPENROUTER = KeyCheckSpec("/key", KeyAuth.BEARER)
        val BEARER_MODELS = KeyCheckSpec("/models", KeyAuth.BEARER)
        val OPENAI = KeyCheckSpec("/models", KeyAuth.BEARER)
        val ANTHROPIC = KeyCheckSpec("/models", KeyAuth.ANTHROPIC)
        val GEMINI = KeyCheckSpec("/models", KeyAuth.GOOGLE, rejected = setOf(400, 403), mustNameKey = true)
        val ELEVENLABS = KeyCheckSpec("/user", KeyAuth.ELEVENLABS, limitedKeyMarker = "missing_permissions")
        val DEEPGRAM = KeyCheckSpec("/projects", KeyAuth.DEEPGRAM, rejected = setOf(401, 403))
    }
}

/** What a key check found. [message] is the provider's own words when it gave any, with the key removed and the length capped. */
sealed interface KeyCheckResult {
    object Works : KeyCheckResult
    data class Rejected(val message: String) : KeyCheckResult
    data class CouldNotCheck(val message: String, val kind: FailureKind) : KeyCheckResult
    /** On this phone only is on: no request was made. */
    object NotCheckedPhoneOnly : KeyCheckResult
}

/**
 * Asks a provider whether a key works. The key goes only to the preset's own host, in its usual header, with no redirects (a redirect would carry
 * the key to another host). Nothing is sent while On this phone only is on. The key is never logged or put in a result.
 */
object KeyCheck {
    /** The most of an answer that is read: a model list is large, and an answer past this is never "Works". */
    const val MAX_BODY = 2L * 1024 * 1024
    private const val SNIPPET = 8 * 1024
    const val MAX_MESSAGE = 160
    const val NO_CHECK = "No key check is known for this connection."
    const val BAD_KEY = "The key has characters a key never has."

    /** The check for a connection's preset, or null when none is known. */
    fun specFor(connection: Connection): KeyCheckSpec? = keyCheckPresetFor(connection)?.keyCheck

    /** Hosts the key of [preset] may be sent to: the preset's own host, plus Deepgram's regional hosts. */
    private fun allowedHosts(preset: ConnectionPreset): Set<String> {
        val own = preset.baseUrl.toHttpUrlOrNull()?.host ?: return emptySet()
        return if (preset.kind == ConnectionKind.DEEPGRAM) DeepgramSpeechEngine.HOSTS + own else setOf(own)
    }

    /**
     * The check address. Pinned (production): the path comes from the preset, never from the connection, and only the host is taken from the
     * connection (already on the allowlist), on port 443. So an edited address cannot move the check to a path that answers 200 for any key.
     * Unpinned (test seam only): the connection's own address and path.
     */
    @VisibleForTesting internal fun url(connection: Connection, spec: KeyCheckSpec, preset: ConnectionPreset?, pinned: Boolean): HttpUrl? {
        val base = connection.baseUrl.trim().toHttpUrlOrNull() ?: return null
        if (!pinned) return base.newBuilder().encodedPath(base.encodedPath.trimEnd('/') + spec.path).query(null).fragment(null).build()
        val host = normalizedHost(base.host) ?: return null
        if (preset == null || !base.isHttps || base.port != 443 || host !in allowedHosts(preset)) return null
        if (base.username.isNotEmpty() || base.password.isNotEmpty()) return null
        val own = preset.baseUrl.toHttpUrlOrNull() ?: return null
        return own.newBuilder().host(host).encodedPath(own.encodedPath.trimEnd('/') + spec.path).query(null).fragment(null).build()
    }

    suspend fun checkKey(connection: Connection, key: String, client: OkHttpClient = BalanceClient.client()): KeyCheckResult =
        run(connection, key, client, specFor(connection), pinned = true)

    /** Test seam behind [checkKey]: [pinned] false lets a local server play the provider. Production calls [checkKey]. */
    @VisibleForTesting internal suspend fun checkKeyAgainst(connection: Connection, key: String, client: OkHttpClient, spec: KeyCheckSpec): KeyCheckResult =
        run(connection, key, client, spec, pinned = false)

    private suspend fun run(connection: Connection, key: String, client: OkHttpClient, spec: KeyCheckSpec?, pinned: Boolean): KeyCheckResult {
        // First, before anything else: On this phone only means no request of the app's own.
        if (PhoneOnly.isOn()) return KeyCheckResult.NotCheckedPhoneOnly
        if (spec == null) return KeyCheckResult.CouldNotCheck(NO_CHECK, FailureKind.BAD_REQUEST)
        val trimmed = key.trim()
        if (trimmed.isEmpty() || trimmed.any { it !in '!'..'~' }) return KeyCheckResult.Rejected(BAD_KEY)
        val target = url(connection, spec, keyCheckPresetFor(connection), pinned)
            ?: return KeyCheckResult.CouldNotCheck("This address is not the provider's own, so the key was not sent.", FailureKind.BAD_REQUEST)
        val request = Request.Builder().url(target).get().header("User-Agent", USER_AGENT).apply {
            when (spec.auth) {
                KeyAuth.BEARER -> header("Authorization", "Bearer $trimmed")
                KeyAuth.ANTHROPIC -> { header("x-api-key", trimmed); header("anthropic-version", "2023-06-01") }
                KeyAuth.GOOGLE -> header("x-goog-api-key", trimmed)
                KeyAuth.ELEVENLABS -> header("xi-api-key", trimmed)
                KeyAuth.DEEPGRAM -> header("Authorization", "Token $trimmed")
            }
        }.build()
        // A client that follows redirects would carry the key to another host. Copying a client is barred by NetworkSurfaceScanTest, so refuse it.
        if (client.followRedirects || client.followSslRedirects) return KeyCheckResult.CouldNotCheck("The key was not sent.", FailureKind.BAD_REQUEST)
        return try {
            execute(client, request) { interpret(spec, it, trimmed) }
        } catch (e: IOException) {
            if (e.isPhoneOnlyRefusal()) KeyCheckResult.NotCheckedPhoneOnly
            else KeyCheckResult.CouldNotCheck("Could not reach the provider.", if (e is java.io.InterruptedIOException) FailureKind.DEADLINE_OR_BAD_RESPONSE else FailureKind.OFFLINE)
        }
    }

    private suspend fun execute(client: OkHttpClient, request: Request, read: (Response) -> KeyCheckResult): KeyCheckResult =
        suspendCancellableCoroutine { continuation ->
            val call = client.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (!continuation.isActive) return
                    continuation.resumeWith(Result.failure(e))
                }
                override fun onResponse(call: Call, response: Response) {
                    val result = try { response.use(read) } catch (e: IOException) {
                        if (continuation.isActive) continuation.resumeWith(Result.failure(e)); return
                    } catch (_: Throwable) {
                        KeyCheckResult.CouldNotCheck("Could not read the provider's answer.", FailureKind.DEADLINE_OR_BAD_RESPONSE)
                    }
                    if (continuation.isActive) continuation.resume(result)
                }
            })
        }

    private fun interpret(spec: KeyCheckSpec, response: Response, key: String): KeyCheckResult {
        val code = response.code
        val raw = readBody(response)
        val body = raw?.take(SNIPPET).orEmpty()
        val message = providerMessage(body, key)
        return when {
            // Works needs a JSON answer: a site that answers 200 with a web page for any path says nothing about the key.
            code in spec.works ->
                if (raw != null && isJson(response) && isJsonDocument(raw)) KeyCheckResult.Works
                else KeyCheckResult.CouldNotCheck("The provider answered, but not in the usual format.", FailureKind.DEADLINE_OR_BAD_RESPONSE)
            code == 401 && spec.limitedKeyMarker != null && limited(body, spec.limitedKeyMarker) -> KeyCheckResult.Works
            code in spec.rejected && (!spec.mustNameKey || namesKey(body)) -> KeyCheckResult.Rejected(message)
            else -> KeyCheckResult.CouldNotCheck(message, ProviderFailures.kindOf(code, ProviderFailures.hasQuotaCode(body)))
        }
    }

    private fun isJson(response: Response) = response.body?.contentType()?.subtype?.lowercase()?.let { it == "json" || it.endsWith("+json") } == true

    private fun isJsonDocument(text: String): Boolean =
        runCatching { JsonGuard.objectValue(text); true }.getOrNull() ?: runCatching { JsonGuard.arrayValue(text); true }.getOrDefault(false)

    /** The limited key marker must be the `detail.status` or `detail.code` value itself, not a word inside the message. */
    private fun limited(body: String, marker: String): Boolean = runCatching {
        val detail = JsonGuard.objectValue(body).optJSONObject("detail") ?: return false
        detail.optString("status") == marker || detail.optString("code") == marker
    }.getOrDefault(false)

    /** The answer text, or null when it is longer than [MAX_BODY] or cannot be read. */
    private fun readBody(response: Response): String? = try {
        val source = response.body?.source()
        if (source == null) "" else {
            source.request(MAX_BODY + 1)
            if (source.buffer.size > MAX_BODY) null else source.buffer.readUtf8()
        }
    } catch (_: IOException) { null }

    private fun namesKey(body: String): Boolean = body.lowercase().let { "api key" in it || "api_key" in it || "apikey" in it }

    /** The provider's `error.message`, `message` or `detail.message`, with the key removed and capped. Blank when there is none. */
    @VisibleForTesting internal fun providerMessage(body: String, key: String): String {
        val text = runCatching {
            val root = JsonGuard.objectValue(body)
            val error = root.opt("error")
            val detail = root.opt("detail")
            (error as? JSONObject)?.optString("message")?.takeIf { it.isNotBlank() }
                ?: (error as? String)
                ?: (detail as? JSONObject)?.optString("message")?.takeIf { it.isNotBlank() }
                ?: (detail as? String)
                ?: root.optString("message").takeIf { it.isNotBlank() }
        }.getOrNull().orEmpty()
        return text.replace(key, "…").replace(Regex("[\\r\\n\\t]+"), " ").trim().take(MAX_MESSAGE)
    }
}

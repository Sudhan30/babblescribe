package dev.sudharsana.babbleflow

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.activity.result.ActivityResultLauncher
import androidx.annotation.VisibleForTesting
import androidx.browser.auth.AuthTabIntent
import androidx.browser.customtabs.CustomTabsClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicReference
import java.util.Base64

/** What a sign in return came to. Only [Key] carries a secret, and it is handed over once and never logged. */
internal sealed interface SignInOutcome {
    /** OpenRouter made a key. It has already been left in [GuidedKeyInbox]. */
    object Key : SignInOutcome
    /** No sign in was waiting (Android closed the app, the 15 minutes ran out, or the link was already used). */
    object Again : SignInOutcome
    /** The user closed the page, or the link carried no code. */
    object Cancelled : SignInOutcome
    /** On this phone only is on. Nothing was sent. */
    object PhoneOnly : SignInOutcome
    /** OpenRouter did not give a key. [code] is the short diagnostics code. */
    data class Failed(val code: String) : SignInOutcome
    /** Not a sign in return at all (another address, or no address). */
    object Ignored : SignInOutcome
}

/** Where a return came from. Only the App Link path can be fired by another app; an Auth Tab result reaches only the activity that launched it. */
internal enum class ReturnSource { AuthTab, AppLink }

/**
 * Sign in with OpenRouter (guided connect design, section 8, ADR 0014). OpenRouter is the one provider that lets an app create a key for the user
 * (OAuth PKCE). The key comes back through https://babblescribe.com/connect/openrouter, either straight to the editor (Auth Tab) or through an App Link
 * ([ConnectReturnActivity]), and only fills the editor: the user still taps Save.
 *
 * The verifier lives in memory only (design Q5): nothing is written to disk, so if Android closes the app the sign in is
 * simply gone and the editor says "Sign in again". The callback carries no session value, because OpenRouter strips query parameters
 * from callback_url. PKCE binds the code to this app instead: a code minted for another challenge fails the exchange at OpenRouter. The one time code and the key are never logged, and the exchange is one request to
 * openrouter.ai that follows no redirects. Nothing is sent while On this phone only is on.
 */
internal object OpenRouterSignIn {
    const val AUTH_URL = "https://openrouter.ai/auth"
    const val EXCHANGE_URL = "https://openrouter.ai/api/v1/auth/keys"
    const val CALLBACK_HOST = "babblescribe.com"
    const val CALLBACK_PATH = "/connect/openrouter"
    const val PRESET_TITLE = "OpenRouter"
    private const val VERIFIER_BYTES = 32
    private const val MAX_CODE = 512
    private val BAD_CODE_STATUSES = setOf("EXCHANGE_HTTP_400", "EXCHANGE_HTTP_401", "EXCHANGE_HTTP_403")
    private const val MAX_BODY = 64L * 1024
    private val JSON = "application/json".toMediaType()

    /** One sign in waiting for its return. Memory only; consumed by the first return that arrives. */
    internal class Waiting(val verifier: String, val editorId: String, val startedAt: Long, val viaAuthTab: Boolean = false, val gen: Long = 0)

    /** The one sign in waiting. Taken with compareAndSet, so two returns at once cannot both use it. */
    private val slot = AtomicReference<Waiting?>(null)

    /** Counts the sign ins started. A refused code puts its sign in back only while no newer one has started. */
    private val generation = java.util.concurrent.atomic.AtomicLong(0)
    private var waiting: Waiting?
        get() = slot.get()
        set(value) { slot.set(value) }

    /** Outlives the return activity: the exchange must finish even if the activity is destroyed while it runs. */
    private val appScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.IO)
    private val again = MutableStateFlow(false)

    /** True after a return found no sign in waiting. The editor shows "Sign in again" while this is true. */
    val signInAgain: StateFlow<Boolean> get() = again

    /** Source of randomness. Replaced in tests; production keeps [SecureRandom]. */
    @VisibleForTesting internal var random: SecureRandom = SecureRandom()

    /** Runs between the waiting check and taking the sign in. Tests use it to let a second return finish first. Always null in production. */
    @VisibleForTesting internal var beforeTake: (() -> Unit)? = null

    /** Whether babblescribe.com is verified for this app. Replaced in tests. */
    @VisibleForTesting internal var domainVerified: (Context) -> Boolean = ::queryDomainVerified

    /** Whether the browser can run Auth Tab. Replaced in tests: the answer depends on the installed browser. */
    @VisibleForTesting internal var authTabSupported: (Context, String) -> Boolean = { c, pkg -> runCatching { CustomTabsClient.isAuthTabSupported(c, pkg) }.getOrDefault(false) }

    fun clear() { waiting = null }

    @VisibleForTesting internal fun resetForTest() {
        waiting = null
        again.value = false
        random = SecureRandom()
        beforeTake = null
        domainVerified = ::queryDomainVerified
        authTabSupported = { c, pkg -> runCatching { CustomTabsClient.isAuthTabSupported(c, pkg) }.getOrDefault(false) }
    }

    /** The sign in waiting for a return, for tests. The verifier is the secret part. */
    @VisibleForTesting internal fun waitingForTest(): Waiting? = waiting

    fun dismissNotice() { again.value = false }

    private fun b64(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    /** 32 random bytes as base64url, with no padding: a 43 character verifier (RFC 7636). */
    @VisibleForTesting internal fun newVerifier(): String = b64(ByteArray(VERIFIER_BYTES).also(random::nextBytes))

    /** The S256 challenge of [verifier]: base64url of its SHA-256, no padding. */
    @VisibleForTesting internal fun challengeFor(verifier: String): String = b64(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)))

    /** The page OpenRouter redirects to. It has no query: OpenRouter drops any query string of callback_url, so a session value would never come back. */
    @VisibleForTesting internal fun callbackUrl(): String =
        HttpUrl.Builder().scheme("https").host(CALLBACK_HOST).encodedPath(CALLBACK_PATH).build().toString()

    @VisibleForTesting internal fun authUrl(w: Waiting): HttpUrl = AUTH_URL.toHttpUrl().newBuilder()
        .addQueryParameter("callback_url", callbackUrl())
        .addQueryParameter("code_challenge", challengeFor(w.verifier))
        .addQueryParameter("code_challenge_method", "S256")
        .build()

    /**
     * True when the Sign in with OpenRouter button may show: babblescribe.com is verified for this app (Android 12 and later), or, on Android 11 (which cannot be asked),
     * the callback link resolves straight to this app. The fallback page covers a failed return. Debug and self built builds never verify, so they show Paste only.
     */
    fun available(context: Context): Boolean = domainVerified(context)

    @VisibleForTesting internal fun queryDomainVerified(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            // Android 11 cannot be asked. Show the button only when the callback link opens straight in this app, not in a chooser or a browser.
            return runCatching {
                val probe = Intent(Intent.ACTION_VIEW, Uri.parse("https://$CALLBACK_HOST$CALLBACK_PATH")).addCategory(Intent.CATEGORY_BROWSABLE)
                context.packageManager.resolveActivity(probe, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.packageName == context.packageName
            }.getOrDefault(false)
        }
        return runCatching {
            val manager = context.getSystemService(android.content.pm.verify.domain.DomainVerificationManager::class.java) ?: return false
            val state = manager.getDomainVerificationUserState(context.packageName) ?: return false
            state.hostToStateMap[CALLBACK_HOST] == android.content.pm.verify.domain.DomainVerificationUserState.DOMAIN_STATE_VERIFIED
        }.getOrDefault(false)
    }

    /**
     * Starts a sign in for [editorId]: remembers a new verifier, records the guided setup (so only this editor takes the key), and opens
     * OpenRouter's page. Auth Tab is used when the browser supports it and [authTab] is given, otherwise the browser panel (the App Link brings the
     * result back). Returns false, and opens nothing, under On this phone only, when no browser panel is available, or when the launch fails.
     */
    fun start(activity: Activity, editorId: String, preset: ConnectionPreset, authTab: ActivityResultLauncher<Intent>?): Boolean {
        if (PhoneOnly.isOn()) return false
        val browser = BrowserPanel.findBrowser(activity) ?: return false
        // Decided before publishing, so no App Link return can slip in between the publish and the launch.
        val useAuthTab = authTab != null && authTabSupported(activity, browser)
        val attempt = Waiting(newVerifier(), editorId, BrowserPanel.now(), viaAuthTab = useAuthTab, gen = generation.incrementAndGet())
        val url = authUrl(attempt)
        waiting = attempt
        again.value = false
        if (useAuthTab && launchAuthTab(activity, browser, url, authTab)) {
            BrowserPanel.beginSession(activity, preset, editorId, browser, textMenu = false)
            return true
        }
        // Auth Tab failed to launch: the panel and the App Link carry the result, so the sign in stops expecting an Auth Tab result.
        var published = attempt
        if (useAuthTab) {
            val copy = Waiting(attempt.verifier, editorId, attempt.startedAt, viaAuthTab = false, gen = attempt.gen)
            if (slot.compareAndSet(attempt, copy)) published = copy
        }
        if (BrowserPanel.open(activity, url.toString(), preset, editorId, textMenu = false)) return true
        slot.compareAndSet(published, null)
        return false
    }

    /**
     * Opens the sign in page again in the browser panel with the sign in already waiting, after Auth Tab said it could not verify the domain. The App
     * Link then carries the result. Returns false when nothing was waiting, a newer sign in replaced it, or the panel did not open.
     */
    fun resumeInPanel(activity: Activity, preset: ConnectionPreset): Boolean {
        val old = waiting ?: return false
        // The panel and the App Link carry the result now, so the sign in stops expecting an Auth Tab result.
        val w = Waiting(old.verifier, old.editorId, old.startedAt, viaAuthTab = false, gen = old.gen)
        if (!slot.compareAndSet(old, w)) return false
        return BrowserPanel.open(activity, authUrl(w).toString(), preset, w.editorId, textMenu = false)
    }

    private fun launchAuthTab(activity: Activity, browser: String, url: HttpUrl, launcher: ActivityResultLauncher<Intent>): Boolean = try {
        val tab = AuthTabIntent.Builder().build()
        tab.intent.setPackage(browser)
        tab.launch(launcher, Uri.parse(url.toString()), CALLBACK_HOST, CALLBACK_PATH)
        true
    } catch (_: Exception) {
        false
    }

    /** Auth Tab's result code and address, turned into the same outcome as an App Link return. [code] is [AuthTabIntent.AuthResult.resultCode]. */
    suspend fun completeFromAuthTab(context: Context, resultCode: Int, resultUri: Uri?, client: OkHttpClient = BalanceClient.client()): SignInOutcome = when (resultCode) {
        AuthTabIntent.RESULT_OK -> complete(context, resultUri?.toString(), ReturnSource.AuthTab, client)
        AuthTabIntent.RESULT_CANCELED -> {
            waiting = null
            SetupTrouble.record(context, SetupTrouble.SIGN_IN_CANCELLED)
            SignInOutcome.Cancelled
        }
        // The browser could not tie babblescribe.com to this app, so the redirect did not come. The caller may retry through the panel.
        else -> SignInOutcome.Failed(SetupTrouble.SIGN_IN_NOT_VERIFIED).also { SetupTrouble.record(context, it.code) }
    }

    /**
     * Finishes a sign in from the address OpenRouter redirected to. Both return paths call this. In order: the address must be the callback on
     * babblescribe.com; a sign in must be waiting and under 15 minutes old; an App Link return is dropped while the sign in waits for an Auth Tab
     * result; a blank or oversized code is refused and leaves the sign in waiting; the sign in is then used up, so a replayed link does nothing. If OpenRouter refuses the code with 400, 401 or 403, the sign in is put back while it is still open. Only then is the code exchanged, and never under On this phone only.
     */
    suspend fun complete(context: Context, address: String?, source: ReturnSource, client: OkHttpClient = BalanceClient.client()): SignInOutcome =
        completeAt(context, address, source, client, EXCHANGE_URL.toHttpUrl())

    /** Test seam behind [complete]: a local server plays openrouter.ai. Production calls [complete]. */
    @VisibleForTesting internal suspend fun completeAt(context: Context, address: String?, source: ReturnSource, client: OkHttpClient, endpoint: HttpUrl): SignInOutcome {
        val link = address?.toHttpUrlOrNull()
        if (link == null || !link.isHttps || link.host != CALLBACK_HOST || link.port != 443 || link.encodedPath != CALLBACK_PATH ||
            link.username.isNotEmpty() || link.password.isNotEmpty()
        ) return SignInOutcome.Ignored
        val app = context.applicationContext
        // The work runs in the app's own scope: the return activity may be destroyed while the exchange is in flight, and the sign in is already used up.
        return appScope.async { finish(app, link, source, client, endpoint) }.await()
    }

    /** The code of a return. OpenRouter redirects to the callback with `?code=` and nothing else. */
    private fun readReturn(link: HttpUrl): String = link.queryParameter("code").orEmpty()

    private suspend fun finish(context: Context, link: HttpUrl, source: ReturnSource, client: OkHttpClient, endpoint: HttpUrl): SignInOutcome {
        val now = BrowserPanel.now()
        val current = slot.get()
        val w = current?.takeIf { now - it.startedAt in 0 until BrowserPanel.SESSION_MS }
        if (w == null) {
            // Only clear the value read: a sign in started meanwhile stays.
            slot.compareAndSet(current, null)
            again.value = true
            return SignInOutcome.Again
        }
        // This sign in expects an Auth Tab result, which another app cannot forge. A link fired at the exported activity is dropped and touches nothing.
        if (w.viaAuthTab && source == ReturnSource.AppLink) return SignInOutcome.Ignored
        val code = readReturn(link)
        // A return with no usable code leaves the waiting sign in alone, so a bad link cannot use it up.
        if (code.isBlank() || code.length > MAX_CODE) {
            // Another app can fire the exported activity: the App Link path stays silent so it cannot toast or close the user's panel.
            if (source == ReturnSource.AppLink) return SignInOutcome.Ignored
            SetupTrouble.record(context, SetupTrouble.SIGN_IN_CANCELLED)
            return SignInOutcome.Cancelled
        }
        beforeTake?.invoke()
        // Only the return that wins this swap goes on: a second return at the same moment finds nothing waiting.
        if (!slot.compareAndSet(w, null)) {
            again.value = true
            return SignInOutcome.Again
        }
        // Checked here and again by the HTTP client's own interceptor: no request of the app's own while the switch is on.
        if (PhoneOnly.isOn()) return SignInOutcome.PhoneOnly
        // Before the code leaves the phone: only the editor that started the sign in, while its setup is open, may receive the key.
        if (BrowserPanel.activeSession()?.editorId != w.editorId) {
            again.value = true
            return SignInOutcome.Again
        }
        return when (val result = exchange(code, w.verifier, client, endpoint)) {
            is Exchange.Key -> {
                // The setup may have ended while the request ran: check again before leaving the key.
                if (BrowserPanel.activeSession()?.editorId == w.editorId) {
                    GuidedKeyInbox.put(result.key, fromSignIn = true)
                    SignInOutcome.Key
                } else {
                    again.value = true
                    SignInOutcome.Again
                }
            }
            Exchange.Refused -> SignInOutcome.PhoneOnly
            is Exchange.Error -> {
                // A bad code (HTTP 400, 401 or 403) may come from an injected link. Keep the sign in so the real return can still finish.
                val stillOpen = BrowserPanel.now() - w.startedAt in 0 until BrowserPanel.SESSION_MS && BrowserPanel.activeSession()?.editorId == w.editorId
                val restored = result.code in BAD_CODE_STATUSES && stillOpen && generation.get() == w.gen && slot.compareAndSet(null, w)
                // A forged App Link return must not toast or forward either.
                if (restored && source == ReturnSource.AppLink) return SignInOutcome.Ignored
                SignInOutcome.Failed(result.code).also { SetupTrouble.record(context, it.code) }
            }
        }
    }

    private sealed interface Exchange {
        class Key(val key: String) : Exchange
        object Refused : Exchange
        class Error(val code: String) : Exchange
    }

    /** The one request to openrouter.ai: the code and the verifier in a JSON body. No redirects, https only, nothing logged. */
    private suspend fun exchange(code: String, verifier: String, client: OkHttpClient, endpoint: HttpUrl): Exchange {
        // A client that follows redirects could carry the code and the verifier to another host.
        if (client.followRedirects || client.followSslRedirects) return Exchange.Error("EXCHANGE_FAILED")
        val body = JSONObject().put("code", code).put("code_verifier", verifier).put("code_challenge_method", "S256").toString()
        val request = Request.Builder().url(endpoint).header("User-Agent", USER_AGENT).post(body.toRequestBody(JSON)).build()
        return withContext(Dispatchers.IO) {
            try {
                client.newCall(request).execute().use { response ->
                    if (response.code != 200) return@use Exchange.Error("EXCHANGE_HTTP_${response.code}")
                    val text = response.peekBody(MAX_BODY).string()
                    val key = runCatching { JsonGuard.objectValue(text).optString("key") }.getOrDefault("")
                    if (key.isEmpty() || key.length > MAX_PASTED_KEY || key.any { it !in '!'..'~' }) Exchange.Error("EXCHANGE_FAILED") else Exchange.Key(key)
                }
            } catch (e: IOException) {
                if (e.isPhoneOnlyRefusal()) Exchange.Refused else Exchange.Error("EXCHANGE_FAILED")
            }
        }
    }
}

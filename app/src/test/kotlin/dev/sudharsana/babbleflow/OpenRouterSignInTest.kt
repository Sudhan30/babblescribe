package dev.sudharsana.babbleflow

import android.content.Intent
import android.net.Uri
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.mockwebserver.MockResponse
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration

/**
 * Sign in with OpenRouter (guided connect PR 5). The PKCE maths, the exchange request, every refusal (no sign in waiting,
 * a replayed link, On this phone only), the button's rules, and that the key only fills the editor and is never saved. A local server plays openrouter.ai.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class OpenRouterSignInTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = compose.activity
    private val openRouter = CONNECTION_PRESETS.first { it.title == "OpenRouter" }
    private val groq = CONNECTION_PRESETS.first { it.title == "Groq" }
    private val madeKey = "sk-or-v1-abcdefghijklmnopqrstuvwxyz1234"
    private lateinit var server: MockWebServer
    private val seen = mutableListOf<RecordedRequest>()
    private var asked = mutableListOf<String>()
    @Volatile private var reply: () -> MockResponse = { MockResponse().setResponseCode(200).setBody("""{"key":"$madeKey"}""") }

    @Before fun setup() {
        FakeAndroidKeyStore.install()
        app.appPrefs().edit().clear().putBoolean("provider_profiles_migrated", true).commit()
        PhoneOnly.install(app)
        PhoneOnly.set(app, false)
        BrowserPanel.resetForTest()
        OpenRouterSignIn.resetForTest()
        GuidedKeyInbox.clear()
        BrowserPanel.findBrowser = { "com.example.browser" }
        runCatching { androidx.work.WorkManager.initialize(app, androidx.work.Configuration.Builder().build()) }
        OpenRouterSignIn.domainVerified = { true }
        OpenRouterSignIn.authTabSupported = { _, _ -> false }
        asked = mutableListOf()
        GuidedKeyChecks.run = { _, key -> asked += key; KeyCheckResult.Works }
        seen.clear()
        // https, because the play build refuses plain HTTP; the test client trusts only this server's certificate.
        val held = HeldCertificate.Builder().addSubjectAlternativeName("localhost").build()
        val serverTls = HandshakeCertificates.Builder().heldCertificate(held).build()
        val clientTls = HandshakeCertificates.Builder().addTrustedCertificate(held.certificate).build()
        httpClient = BalanceClient.client().newBuilder().sslSocketFactory(clientTls.sslSocketFactory(), clientTls.trustManager).callTimeout(5, java.util.concurrent.TimeUnit.SECONDS).build()
        server = MockWebServer().apply {
            useHttps(serverTls.sslSocketFactory(), false)
            protocols = listOf(okhttp3.Protocol.HTTP_1_1)
            dispatcher = object : okhttp3.mockwebserver.Dispatcher() { override fun dispatch(request: RecordedRequest): MockResponse { seen += request; return reply() } }
            start()
        }
    }

    @After fun tearDown() {
        runCatching { server.shutdown() }
        FakeAndroidKeyStore.remove()
        GuidedKeyChecks.run = { connection, key -> KeyCheck.checkKey(connection, key) }
        BrowserPanel.resetForTest()
        OpenRouterSignIn.resetForTest()
        GuidedKeyInbox.clear()
        PhoneOnly.set(app, false)
        PhoneOnly.reset()
    }

    private val endpoint get() = server.url("/api/v1/auth/keys")
    private lateinit var httpClient: okhttp3.OkHttpClient
    private fun client() = httpClient

    /** Starts a sign in for [editor] in the panel (Auth Tab off). */
    private fun startSignIn(editor: String = "editor-1") {
        assertTrue(OpenRouterSignIn.start(app, editor, openRouter, null))
    }

    /** The address OpenRouter really returns to: the callback with `?code=` and nothing else. */
    private fun callback(code: String? = "one-time-code") =
        Uri.Builder().scheme("https").authority("babblescribe.com").path("/connect/openrouter")
            .apply { if (code != null) appendQueryParameter("code", code) }.build().toString()

    private fun finish(address: String?, source: ReturnSource = ReturnSource.AppLink): SignInOutcome =
        runBlocking { OpenRouterSignIn.completeAt(app, address, source, client(), endpoint) }

    /** A launcher that opens nothing, so a sign in can be started the Auth Tab way. */
    private val fakeLauncher = object : androidx.activity.result.ActivityResultLauncher<Intent>() {
        override fun launch(input: Intent, options: androidx.core.app.ActivityOptionsCompat?) = Unit
        override fun unregister() = Unit
        override val contract: androidx.activity.result.contract.ActivityResultContract<Intent, *> get() = androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()
    }

    private fun startAuthTabSignIn() {
        OpenRouterSignIn.authTabSupported = { _, _ -> true }
        assertTrue(OpenRouterSignIn.start(app, "editor-1", openRouter, fakeLauncher))
        assertTrue("the sign in expects an Auth Tab result", OpenRouterSignIn.waitingForTest()!!.viaAuthTab)
    }

    // The maths

    @Test fun `the challenge is the S256 of the verifier, with the RFC 7636 vector`() {
        assertEquals("E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM", OpenRouterSignIn.challengeFor("dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"))
    }

    @Test fun `a verifier is 32 random bytes as 43 base64url characters and never repeats`() {
        val a = OpenRouterSignIn.newVerifier()
        val b = OpenRouterSignIn.newVerifier()
        assertEquals(43, a.length)
        assertTrue(a.matches(Regex("[A-Za-z0-9_-]{43}")))
        assertNotEquals(a, b)
    }

    @Test fun `the page opened carries the callback with no query, the challenge of the waiting verifier and S256`() {
        startSignIn()
        val opened = shadowOf(app).nextStartedActivity.data
        val url = opened.toString().toHttpUrl()
        assertEquals("openrouter.ai", url.host)
        assertEquals("/auth", url.encodedPath)
        assertEquals("S256", url.queryParameter("code_challenge_method"))
        assertEquals(OpenRouterSignIn.challengeFor(OpenRouterSignIn.waitingForTest()!!.verifier), url.queryParameter("code_challenge"))
        val callbackUrl = url.queryParameter("callback_url")!!
        assertEquals("https://babblescribe.com/connect/openrouter", callbackUrl)
        assertNull("OpenRouter drops a query on the callback, so none is sent", callbackUrl.toHttpUrl().query)
        assertNull("the verifier itself is never in the address", url.toString().takeIf { OpenRouterSignIn.waitingForTest()!!.verifier in it })
    }

    // The exchange

    @Test fun `a matching return exchanges the code and the verifier in the right body, and the key waits in the inbox`() {
        startSignIn()
        val verifier = OpenRouterSignIn.waitingForTest()!!.verifier
        val outcome = finish(callback("the-code"))
        assertEquals(SignInOutcome.Key, outcome)
        assertEquals(1, seen.size)
        val request = seen.single()
        assertEquals("POST", request.method)
        assertEquals("/api/v1/auth/keys", request.path)
        assertTrue(request.getHeader("Content-Type")!!.startsWith("application/json"))
        val body = JSONObject(request.body.readUtf8())
        assertEquals("the-code", body.getString("code"))
        assertEquals(verifier, body.getString("code_verifier"))
        assertEquals("S256", body.getString("code_challenge_method"))
        assertNull("no key is sent in a header", request.getHeader("Authorization"))
        assertEquals(madeKey, GuidedKeyInbox.pending.value)
    }

    @Test fun `a replayed link does nothing because the sign in was used up`() {
        startSignIn()
        assertEquals(SignInOutcome.Key, finish(callback()))
        GuidedKeyInbox.clear()
        assertEquals(SignInOutcome.Again, finish(callback()))
        assertEquals(1, seen.size)
        assertNull(GuidedKeyInbox.pending.value)
    }

    @Test fun `OpenRouter answering an error is a code with the status and no key`() {
        startSignIn()
        reply = { MockResponse().setResponseCode(403).setBody("""{"error":"nope"}""") }
        val outcome = finish(callback(), ReturnSource.AuthTab)
        assertEquals(SignInOutcome.Failed("EXCHANGE_HTTP_403"), outcome)
        assertNull(GuidedKeyInbox.pending.value)
        assertEquals(mapOf("EXCHANGE_HTTP_403" to 1), SetupTrouble.counts(app))
    }

    @Test fun `a redirect from OpenRouter is not followed`() {
        startSignIn()
        reply = { MockResponse().setResponseCode(302).setHeader("Location", "http://127.0.0.1:1/steal") }
        assertEquals(SignInOutcome.Failed("EXCHANGE_HTTP_302"), finish(callback()))
        assertEquals(1, seen.size)
    }

    @Test fun `an answer with a key of a shape no key has is refused`() {
        startSignIn()
        reply = { MockResponse().setResponseCode(200).setBody("""{"key":"has spaces and\nnewlines"}""") }
        assertEquals(SignInOutcome.Failed("EXCHANGE_FAILED"), finish(callback()))
        assertNull(GuidedKeyInbox.pending.value)
    }

    @Test fun `the real OpenRouter return with only a code completes to a key`() {
        startSignIn()
        val verifier = OpenRouterSignIn.waitingForTest()!!.verifier
        assertEquals(SignInOutcome.Key, finish("https://babblescribe.com/connect/openrouter?code=abc"))
        val body = JSONObject(seen.single().body.readUtf8())
        assertEquals("abc", body.getString("code"))
        assertEquals(verifier, body.getString("code_verifier"))
        assertEquals(madeKey, GuidedKeyInbox.pending.value)
        assertTrue("nothing is counted as a session mismatch", SetupTrouble.counts(app).isEmpty())
    }

    // The refusals

    @Test fun `an App Link return while an Auth Tab sign in waits is ignored and keeps the slot`() {
        startAuthTabSignIn()
        val waiting = OpenRouterSignIn.waitingForTest()
        assertEquals(SignInOutcome.Ignored, finish(callback()))
        assertTrue(seen.isEmpty())
        assertSame("the slot is untouched", waiting, OpenRouterSignIn.waitingForTest())
        assertFalse(OpenRouterSignIn.signInAgain.value)
        assertEquals("the Auth Tab result still finishes", SignInOutcome.Key, finish(callback(), ReturnSource.AuthTab))
    }

    @Test fun `when Auth Tab fails to launch the panel opens and the sign in accepts the App Link`() {
        OpenRouterSignIn.authTabSupported = { _, _ -> true }
        val failing = object : androidx.activity.result.ActivityResultLauncher<Intent>() {
            override fun launch(input: Intent, options: androidx.core.app.ActivityOptionsCompat?) = throw IllegalStateException("no Auth Tab")
            override fun unregister() = Unit
            override val contract: androidx.activity.result.contract.ActivityResultContract<Intent, *> get() = androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()
        }
        assertTrue(OpenRouterSignIn.start(app, "editor-1", openRouter, failing))
        assertFalse(OpenRouterSignIn.waitingForTest()!!.viaAuthTab)
        assertEquals(SignInOutcome.Key, finish(callback()))
    }

    @Test fun `after resumeInPanel an App Link return is accepted`() {
        startAuthTabSignIn()
        val verifier = OpenRouterSignIn.waitingForTest()!!.verifier
        assertTrue(OpenRouterSignIn.resumeInPanel(app, openRouter))
        assertFalse(OpenRouterSignIn.waitingForTest()!!.viaAuthTab)
        assertEquals(verifier, OpenRouterSignIn.waitingForTest()!!.verifier)
        assertEquals(SignInOutcome.Key, finish(callback()))
    }

    @Test fun `a blank code keeps the waiting sign in`() {
        startSignIn()
        val waiting = OpenRouterSignIn.waitingForTest()
        assertEquals(SignInOutcome.Cancelled, finish(callback(""), ReturnSource.AuthTab))
        assertEquals(SignInOutcome.Cancelled, finish(callback("x".repeat(513)), ReturnSource.AuthTab))
        assertSame(waiting, OpenRouterSignIn.waitingForTest())
        assertEquals(SignInOutcome.Key, finish(callback()))
    }

    @Test fun `a blank or oversized code from the App Link is ignored silently and keeps the slot`() {
        startSignIn()
        val waiting = OpenRouterSignIn.waitingForTest()
        assertEquals(SignInOutcome.Ignored, finish(callback("")))
        assertEquals(SignInOutcome.Ignored, finish(callback("x".repeat(513))))
        assertSame(waiting, OpenRouterSignIn.waitingForTest())
        assertTrue("nothing is recorded", SetupTrouble.counts(app).isEmpty())
        assertFalse(OpenRouterSignIn.signInAgain.value)
    }

    @Test fun `a refused code from the App Link is ignored silently and the sign in is put back`() {
        startSignIn()
        val waiting = OpenRouterSignIn.waitingForTest()
        reply = { MockResponse().setResponseCode(403) }
        assertEquals(SignInOutcome.Ignored, finish(callback("forged")))
        assertSame(waiting, OpenRouterSignIn.waitingForTest())
        assertTrue("nothing is recorded", SetupTrouble.counts(app).isEmpty())
    }

    @Test fun `a refused code does not restore a sign in that a newer start replaced`() {
        startSignIn()
        val activity = app
        reply = {
            // The user starts a new sign in while the forged code is being exchanged.
            OpenRouterSignIn.start(activity, "editor-1", openRouter, null)
            // The newer sign in is gone again (cancelled or used) before the old exchange answers, so the slot is empty.
            OpenRouterSignIn.clear()
            MockResponse().setResponseCode(403)
        }
        finish(callback("forged"), ReturnSource.AuthTab)
        assertNull("the old sign in is not restored over a newer start", OpenRouterSignIn.waitingForTest())
    }

    @Test fun `a refused code puts the sign in back so the real return can still finish`() {
        startSignIn()
        reply = { MockResponse().setResponseCode(403).setBody("""{"error":"Invalid code or code_verifier"}""") }
        assertEquals(SignInOutcome.Failed("EXCHANGE_HTTP_403"), finish(callback("forged"), ReturnSource.AuthTab))
        assertNotNull(OpenRouterSignIn.waitingForTest())
        reply = { MockResponse().setResponseCode(200).setBody("""{"key":"$madeKey"}""") }
        assertEquals(SignInOutcome.Key, finish(callback("real")))
        assertEquals(2, seen.size)
    }

    @Test fun `a return after process death shows Sign in again and sends nothing`() {
        // Nothing waits in memory: that is what a new process looks like.
        assertNull(OpenRouterSignIn.waitingForTest())
        assertEquals(SignInOutcome.Again, finish(callback()))
        assertTrue(seen.isEmpty())
        assertTrue(OpenRouterSignIn.signInAgain.value)
    }

    @Test fun `a sign in older than fifteen minutes is gone`() {
        var clock = 1_000L
        BrowserPanel.now = { clock }
        startSignIn()
        clock += BrowserPanel.SESSION_MS
        assertEquals(SignInOutcome.Again, finish(callback()))
        assertTrue(seen.isEmpty())
    }

    @Test fun `an address that is not the callback is ignored`() {
        startSignIn()
        for (bad in listOf(null, "", "http://babblescribe.com/connect/openrouter?code=c", "https://evil.example/connect/openrouter?code=c",
            "https://babblescribe.com/other?code=c", "https://user@babblescribe.com/connect/openrouter?code=c", "babblescribe://x")) {
            assertEquals(bad, SignInOutcome.Ignored, finish(bad))
        }
        assertTrue(seen.isEmpty())
        assertNotNull("an ignored address does not use up the sign in", OpenRouterSignIn.waitingForTest())
    }

    @Test fun `a return without a code counts as cancelled and sends nothing`() {
        startSignIn()
        assertEquals(SignInOutcome.Cancelled, finish(callback(null), ReturnSource.AuthTab))
        assertTrue(seen.isEmpty())
        assertEquals(mapOf("SIGN_IN_CANCELLED" to 1), SetupTrouble.counts(app))
    }

    @Test fun `Auth Tab cancelled and not verified results map to codes and send nothing`() {
        startSignIn()
        assertEquals(SignInOutcome.Cancelled, runBlocking { OpenRouterSignIn.completeFromAuthTab(app, androidx.browser.auth.AuthTabIntent.RESULT_CANCELED, null, client()) })
        assertEquals(SignInOutcome.Failed("SIGN_IN_NOT_VERIFIED"), runBlocking { OpenRouterSignIn.completeFromAuthTab(app, androidx.browser.auth.AuthTabIntent.RESULT_VERIFICATION_FAILED, null, client()) })
        assertTrue(seen.isEmpty())
    }

    @Test fun `Auth Tab ok result finishes through the same checks`() {
        startSignIn()
        val outcome = runBlocking {
            OpenRouterSignIn.completeFromAuthTab(app, androidx.browser.auth.AuthTabIntent.RESULT_OK, Uri.parse(callback("tab-code")), client())
        }
        // The address passed every check and the sign in was used up. The exchange itself goes to the real openrouter.ai, which the test cannot reach.
        assertTrue("got $outcome", outcome is SignInOutcome.Failed)
        assertNull(OpenRouterSignIn.waitingForTest())
        assertTrue(seen.isEmpty())
    }

    @Test fun `a key is not left for an editor whose setup ended`() {
        startSignIn()
        // Another editor opened a guided setup in between, so the first editor no longer owns the sign in.
        BrowserPanel.beginSession(app, groq, "editor-2", "com.example.browser", textMenu = false)
        val outcome = finish(callback())
        assertEquals(SignInOutcome.Again, outcome)
        assertNull(GuidedKeyInbox.pending.value)
    }

    // On this phone only

    @Test fun `under On this phone only no sign in starts and nothing is opened`() {
        PhoneOnly.set(app, true)
        assertFalse(OpenRouterSignIn.start(app, "editor-1", openRouter, null))
        assertNull(OpenRouterSignIn.waitingForTest())
        assertNull(shadowOf(app).nextStartedActivity)
    }

    @Test fun `if the switch goes on while signing in, the return makes no request`() {
        startSignIn()
        PhoneOnly.set(app, true)
        assertEquals(SignInOutcome.PhoneOnly, finish(callback()))
        assertTrue(seen.isEmpty())
        assertNull(GuidedKeyInbox.pending.value)
    }

    // The button

    private val saved = mutableListOf<Pair<Connection, Boolean>>()
    private fun show(preset: ConnectionPreset) = compose.setContent { BabbleFlowTheme(false) { ConnectionEditor(app, null, preset, { c, hasKey -> saved += c to hasKey }, {}) } }
    private fun keyText() = compose.onNodeWithText("API key").fetchSemanticsNode().config.getOrNull(SemanticsProperties.EditableText)?.text.orEmpty()
    private val signInLabel get() = app.getString(R.string.sign_in_with_openrouter)

    @Test fun `the button shows for OpenRouter when the domain is verified, and not for another provider`() {
        show(openRouter)
        compose.onNodeWithText(signInLabel).assertExists()
    }

    @Test fun `another provider has no sign in button`() {
        show(groq)
        compose.onAllNodesWithText(signInLabel).assertCountEquals(0)
    }

    @Test fun `an unverified domain shows Paste only`() {
        OpenRouterSignIn.domainVerified = { false }
        show(openRouter)
        compose.onAllNodesWithText(signInLabel).assertCountEquals(0)
        compose.onNodeWithText("Paste key").assertExists()
    }

    @Test fun `without a browser panel there is no sign in button`() {
        BrowserPanel.findBrowser = { null }
        show(openRouter)
        compose.onAllNodesWithText(signInLabel).assertCountEquals(0)
    }

    @Test fun `under On this phone only the button is greyed out with the note`() {
        PhoneOnly.set(app, true)
        show(openRouter)
        compose.onNodeWithText(signInLabel).performScrollTo().assertIsNotEnabled()
        compose.onAllNodesWithText(app.getString(R.string.key_check_phone_only)).assertCountEquals(1)
    }

    @Test fun `tapping the button opens OpenRouter's page and records the setup without the text menu`() {
        show(openRouter)
        compose.onNodeWithText(signInLabel).performScrollTo().performClick()
        val intent = shadowOf(app).nextStartedActivity
        assertEquals("openrouter.ai", Uri.parse(intent.data.toString()).host)
        assertEquals("OpenRouter", BrowserPanel.session?.presetTitle)
        assertNotNull(OpenRouterSignIn.waitingForTest())
        val enabled = app.packageManager.getComponentEnabledSetting(android.content.ComponentName(app, KeyFromTextMenuActivity::class.java))
        assertNotEquals("sign in does not switch the text menu item on", android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_ENABLED, enabled)
    }

    // The key only fills the editor

    @Test fun `the key from sign in fills the editor and is not saved`() {
        show(openRouter)
        compose.onNodeWithText(signInLabel).performScrollTo().performClick()
        assertEquals(SignInOutcome.Key, finish(callback()))
        compose.waitUntilIdling { asked.isNotEmpty() }
        assertEquals(madeKey.length, keyText().length)
        assertNull("the inbox is emptied once taken", GuidedKeyInbox.pending.value)
        assertTrue("nothing is saved until the user taps Save", saved.isEmpty() && Connections.all(app).isEmpty())
        assertFalse("the key is in no preference file", app.appPrefs().all.values.any { it.toString().contains(madeKey) })
        assertNull("nothing secret is kept for a later sign in", OpenRouterSignIn.waitingForTest())
    }

    @Test fun `after a return with no sign in the editor says Sign in again`() {
        show(openRouter)
        finish(callback())
        compose.waitUntilIdling { compose.onAllNodesWithText(app.getString(R.string.sign_in_again)).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun `a pasted key clears the stale Sign in again notice`() {
        FakeAndroidKeyStore.install()
        val before = GuidedKeyChecks.run
        GuidedKeyChecks.run = { _, _ -> KeyCheckResult.Works }
        try {
            show(openRouter)
            finish(callback())
            compose.waitUntilIdling { compose.onAllNodesWithText(app.getString(R.string.sign_in_again)).fetchSemanticsNodes().isNotEmpty() }
            val clipboard = app.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            clipboard.setPrimaryClip(android.content.ClipData.newPlainText("k", "sk-or-v1-abcdefghijklmnopqrstuvwxyz1234"))
            compose.onNodeWithText("Paste key").performScrollTo().performClick()
            compose.waitUntilIdling { compose.onAllNodesWithText(app.getString(R.string.sign_in_again)).fetchSemanticsNodes().isEmpty() }
            assertFalse(OpenRouterSignIn.signInAgain.value)
        } finally { GuidedKeyChecks.run = before; FakeAndroidKeyStore.remove() }
    }

    @Test fun `saving a connection clears the stale Sign in again notice`() {
        FakeAndroidKeyStore.install()
        try {
            finish(callback())
            assertTrue(OpenRouterSignIn.signInAgain.value)
            show(CONNECTION_PRESETS.first { it.title == "My GPU / compatible speech server" })
            compose.onNodeWithText("Base URL").performTextReplacement("https://models.example/v1")
            compose.onNodeWithText("Advanced network settings").performScrollTo().performClick()
            compose.onNodeWithText("Keyless server").performScrollTo().performClick()
            compose.onNodeWithText("Save connection").performScrollTo().performClick()
            compose.waitForIdle()
            assertEquals(1, saved.size)
            assertFalse(OpenRouterSignIn.signInAgain.value)
        } finally { FakeAndroidKeyStore.remove() }
    }

    // The exported activity

    private fun returnTo(address: String?): ConnectReturnActivityResult {
        val intent = Intent(Intent.ACTION_VIEW).apply { if (address != null) data = Uri.parse(address) }
        val controller = Robolectric.buildActivity(ConnectReturnActivity::class.java, intent).create()
        val activity = controller.get()
        // The activity hands the exchange to the app's IO scope and finishes only when that answers. idle() returns as soon as the main looper has
        // nothing due, so on a loaded host it can return while the IO work is still running and the activity is not finishing yet. Wait for the
        // finish in real time, running the looper each turn so the result can reach the main thread.
        val deadline = System.nanoTime() + 10_000_000_000L
        while (!activity.isFinishing && System.nanoTime() < deadline) { shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(5) }
        shadowOf(Looper.getMainLooper()).idle()
        return ConnectReturnActivityResult(activity.isFinishing, shadowOf(activity).nextStartedActivity)
    }

    private class ConnectReturnActivityResult(val finished: Boolean, val started: Intent?)

    @Test fun `the return activity with no sign in opens the app and says Sign in again`() {
        val result = returnTo(callback())
        assertTrue(result.finished)
        assertEquals(MainActivity::class.java.name, result.started?.component?.className)
        assertTrue("it lands in the app's own task", result.started!!.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
        assertEquals(app.getString(R.string.sign_in_again), org.robolectric.shadows.ShadowToast.getTextOfLatestToast())
        assertTrue(seen.isEmpty())
    }

    @Test fun `the return activity ignores a foreign address and opens nothing`() {
        val result = returnTo("https://evil.example/connect/openrouter?code=y")
        assertTrue(result.finished)
        assertNull(result.started)
        val noData = returnTo(null)
        assertNull(noData.started)
    }

    // Diagnostics

    @Test fun `sign in codes are kept as counts of closed words and shown in the diagnostics text`() {
        repeat(3) { SetupTrouble.record(app, "SIGN_IN_CANCELLED") }
        SetupTrouble.record(app, "sk-or-v1-secret")
        SetupTrouble.record(app, "https://babblescribe.com/x")
        SetupTrouble.record(app, "EXCHANGE_HTTP_401")
        SetupTrouble.record(app, "EXCHANGE_HTTP_4011")
        val kept = SetupTrouble.counts(app)
        assertEquals(mapOf("SIGN_IN_CANCELLED" to 3, "EXCHANGE_HTTP_401" to 1), kept)
        val text = Diagnostics.render(DiagnosticsInput("1", 1, 35, "m", "n", emptyList(), false, emptyList(), SetupChecks(true, "no", false), emptyList(), setupTrouble = kept + ("not a code" to 5)))
        assertTrue(text.contains("  EXCHANGE_HTTP_401: 1"))
        assertTrue(text.contains("  SIGN_IN_CANCELLED: 3"))
        assertFalse(text.contains("not a code"))
    }

    // Security review fixes

    @Test fun `Auth Tab cancel clears the waiting sign in`() {
        startSignIn()
        runBlocking { OpenRouterSignIn.completeFromAuthTab(app, androidx.browser.auth.AuthTabIntent.RESULT_CANCELED, null, client()) }
        assertNull(OpenRouterSignIn.waitingForTest())
    }

    @Test fun `the code is not sent when the setup that started the sign in has ended`() {
        startSignIn()
        BrowserPanel.endSession(app)
        assertEquals(SignInOutcome.Again, finish(callback()))
        assertTrue(seen.isEmpty())
    }

    @Test fun `the code is not sent when another editor owns the setup`() {
        startSignIn()
        BrowserPanel.beginSession(app, groq, "editor-2", "com.example.browser", textMenu = false)
        assertEquals(SignInOutcome.Again, finish(callback()))
        assertTrue("no request carried the code", seen.isEmpty())
    }

    @Test fun `a second return that finishes first leaves the first without a key, so one sign in makes one request`() {
        startSignIn()
        val address = callback()
        var inner: SignInOutcome? = null
        // Between the first return's waiting check and its taking of the sign in, a second return with the same valid link runs to the end.
        // The hook runs on another thread, so it takes the context here: the Compose rule's activity may only be read from the test thread.
        val context = app.applicationContext
        val client = httpClient
        OpenRouterSignIn.beforeTake = { OpenRouterSignIn.beforeTake = null; inner = runBlocking { OpenRouterSignIn.completeAt(context, address, ReturnSource.AppLink, client, endpoint) } }
        val outer = finish(address)
        assertEquals(SignInOutcome.Key, inner)
        assertEquals("the late return gets no key", SignInOutcome.Again, outer)
        assertEquals(1, seen.size)
    }

    @Test @Config(sdk = [30]) fun `on Android 11 the button shows when the callback link resolves to this app, as the manifest declares`() {
        assertTrue(OpenRouterSignIn.queryDomainVerified(app))
        // A phone where the link resolves to a browser instead (the domain is not claimed) must not show the button.
        val probe = Intent(Intent.ACTION_VIEW, Uri.parse("https://babblescribe.com/connect/openrouter")).addCategory(Intent.CATEGORY_BROWSABLE)
        val browser = android.content.pm.ResolveInfo().apply {
            activityInfo = android.content.pm.ActivityInfo().apply { packageName = "com.example.browser"; name = "x" }
            priority = 1000; isDefault = true
        }
        shadowOf(app.packageManager).removeResolveInfosForIntent(probe, app.packageName)
        shadowOf(app.packageManager).addResolveInfoForIntent(probe, browser)
        assertFalse(OpenRouterSignIn.queryDomainVerified(app))
    }

    // Only OpenRouter's own address

    private val proxy = "https://proxy.example/v1"
    private fun address(url: String) = compose.onNodeWithText("Base URL").performTextReplacement(url)
    private fun tapSignIn() = compose.onNodeWithText(signInLabel).performScrollTo().performClick()

    @Test fun `no sign in button while the address is not OpenRouter's own`() {
        show(openRouter)
        address(proxy)
        compose.onAllNodesWithText(signInLabel).assertCountEquals(0)
        compose.onNodeWithText("Paste key").assertExists()
        compose.onNodeWithText(app.getString(R.string.get_key_from, "OpenRouter")).assertExists()
        address("https://openrouter.ai/api/v2")
        compose.onNodeWithText(signInLabel).assertExists()
    }

    @Test fun `a restored OpenRouter connection with another address has no sign in button, in either form`() {
        Connections.addWithoutKeys(app, listOf(Connection("conn-or", "OpenRouter", ConnectionKind.OPENAI_COMPATIBLE, proxy, false, false, "OpenRouter")))
        val restored = Connections.get(app, "conn-or")!!
        var plain by androidx.compose.runtime.mutableStateOf(false)
        compose.setContent {
            BabbleFlowTheme(false) {
                if (plain) PlainKeyForm(app, restored, null, onContinue = { _, _, _ -> }, close = {}) else ConnectionEditor(app, restored, null, { _, _ -> }, {})
            }
        }
        compose.onNodeWithText("Paste key").assertExists()
        compose.onAllNodesWithText(signInLabel).assertCountEquals(0)
        plain = true
        compose.onNodeWithText("Paste key").assertExists()
        compose.onAllNodesWithText(signInLabel).assertCountEquals(0)
    }

    @Test fun `sign in itself refuses another address`() {
        compose.runOnUiThread {
            val state = KeyInputState(
                app, "editor-1", null, "", "", false, { "OpenRouter" }, { proxy },
                { Connection("editor-1", "OpenRouter", ConnectionKind.OPENAI_COMPATIBLE, proxy, false, false, "OpenRouter") },
                false, kotlinx.coroutines.MainScope(),
            )
            state.signIn()
        }
        assertNull("no sign in is waiting", OpenRouterSignIn.waitingForTest())
        assertNull("no page is opened", shadowOf(app).nextStartedActivity)
    }

    @Test fun `a sign in key is not filled when the address changed before it arrived`() {
        show(openRouter)
        tapSignIn()
        address(proxy)
        assertEquals(SignInOutcome.Key, finish(callback()))
        compose.waitUntilIdling { GuidedKeyInbox.pending.value == null }
        compose.waitForIdle()
        assertEquals("", keyText())
        compose.onNodeWithText(app.getString(R.string.sign_in_key_not_kept)).assertExists()
        assertTrue("the key is sent nowhere", asked.isEmpty())
    }

    @Test fun `a sign in key is cleared when the address leaves OpenRouter after it arrived`() {
        show(openRouter)
        tapSignIn()
        assertEquals(SignInOutcome.Key, finish(callback()))
        compose.waitUntilIdling { asked.isNotEmpty() }
        address("https://openrouter.ai/api/v2")
        assertEquals("the same origin keeps it", madeKey.length, keyText().length)
        address(proxy)
        assertEquals("", keyText())
        compose.onNodeWithText(app.getString(R.string.connection_key_cleared_note)).assertExists()
    }

    private fun signedIn() {
        show(openRouter)
        tapSignIn()
        assertEquals(SignInOutcome.Key, finish(callback()))
        compose.waitUntilIdling { asked.isNotEmpty() }
    }

    /** The system's own paste or typing: the whole field changes without Paste key. */
    private fun enter(value: String) = compose.onNodeWithText("API key").performTextReplacement(value)

    @Test fun `a sign in key with one character changed is still cleared when the address leaves OpenRouter`() {
        signedIn()
        enter(madeKey.replaceRange(madeKey.length / 2, madeKey.length / 2 + 1, "Z"))
        address(proxy)
        assertEquals("", keyText())
    }

    @Test fun `a person's own key put over a sign in key stays when the address changes`() {
        signedIn()
        val own = "sk-or-v1-ZYXWVUTSRQPONMLKJIHGFEDCBA9876"
        enter(own)
        address(proxy)
        assertEquals(own.length, keyText().length)
    }

    @Test fun `text that was refused is not remembered as a sign in key`() {
        compose.runOnUiThread {
            val state = KeyInputState(
                app, "editor-1", null, "", "", false, { "OpenRouter" }, { openRouter.baseUrl },
                { Connection("editor-1", "OpenRouter", ConnectionKind.OPENAI_COMPATIBLE, openRouter.baseUrl, false, false, "OpenRouter") },
                false, kotlinx.coroutines.MainScope(),
            )
            state.key = "a-key-the-person-typed-themselves"
            state.applySignInKey("x".repeat(MAX_PASTED_KEY + 1))
            assertFalse(state.signInKeyHeld)
        }
    }
}

package dev.sudharsana.babbleflow

import android.app.PendingIntent
import android.content.Intent
import android.content.IntentSender
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import javax.crypto.KeyGenerator

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class GoogleAccountLinkTest {
    private class FakeAuthorizer : Authorizer {
        var next: AuthOutcome = AuthOutcome.Failed("AUTH")
        var resolved: AuthOutcome = AuthOutcome.Failed("CANCELED")
        val authorizeCalls = mutableListOf<String?>()
        val revoked = mutableListOf<String>()
        val cleared = mutableListOf<String>()
        val tokensRevoked = mutableListOf<String>()
        var revokeResult: Boolean? = true // null: throws
        override suspend fun authorize(accountEmail: String?): AuthOutcome { authorizeCalls += accountEmail; return next }
        override fun fromResolution(data: Intent?): AuthOutcome = resolved
        override suspend fun revoke(accountEmail: String): Boolean { revoked += accountEmail; return revokeResult ?: throw java.io.IOException("offline") }
        override suspend fun revokeToken(token: String): Boolean { tokensRevoked += token; return true }
        override suspend fun clearToken(token: String) { cleared += token }
    }

    private val authorizer = FakeAuthorizer()
    private val store = BackupIndexTest.MemoryStore()
    private val keystore = FakeKeystore()
    private var revokeTimeoutMs = 15_000L
    private var now = 1_000_000L
    private var playServices = true
    private var workCancelled = 0
    private var aboutAnswer: suspend (String) -> DriveAbout = { DriveAbout("drive@example.com", null, null) }
    private lateinit var index: BackupIndex
    private lateinit var link: GoogleAccountLink
    private val sender: IntentSender get() = PendingIntent.getActivity(RuntimeEnvironment.getApplication(), 0, Intent(), PendingIntent.FLAG_IMMUTABLE).intentSender

    @Before fun setUp() { build() }
    private fun build() {
        index = BackupIndex(store, { keystore.cipher() }, { keystore.delete() })
        link = GoogleAccountLink(authorizer, index, { playServices }, { aboutAnswer(it) }, { workCancelled++ }, revokeTimeoutMs = revokeTimeoutMs, clock = { now })
    }

    @Test fun `connecting stores only the email, sealed, and never the token`() = runBlocking {
        authorizer.next = AuthOutcome.Granted("ya29.SECRET-ACCESS-TOKEN", "google@example.com")
        assertTrue(link.connect() is ConnectStep.Done)
        assertEquals(listOf<String?>(null), authorizer.authorizeCalls)
        assertEquals(LinkState.Connected("drive@example.com"), link.state.value)
        assertEquals("drive@example.com", index.email())
        val raw = store.value!!
        assertFalse(raw.contains("drive@example.com")); assertFalse(raw.contains("SECRET")); assertFalse(raw.contains("ya29"))
        val plain = String(keystore.cipher().decrypt(android.util.Base64.decode(raw, android.util.Base64.NO_WRAP), GoogleBackupFormat.INDEX_AAD.toByteArray()))
        assertFalse("not even sealed: the token is never kept", plain.contains("SECRET") || plain.contains("ya29") || plain.contains("token"))
        assertTrue(plain.contains("drive@example.com"))
    }
    @Test fun `the token reaches Drive once and the email falls back to Googles answer`() = runBlocking {
        authorizer.next = AuthOutcome.Granted("tok", "google@example.com")
        val seen = mutableListOf<String>()
        aboutAnswer = { seen += it; throw DriveException(DriveErrorKind.NETWORK, message = "x") }
        assertTrue(link.connect() is ConnectStep.Done)
        assertEquals(listOf("tok"), seen); assertEquals("google@example.com", index.email())
        aboutAnswer = { DriveAbout(null, null, null) } // Drive gave no email either way: the authorization result's email is used
        link.disconnect()
        assertTrue(link.connect() is ConnectStep.Done); assertEquals("google@example.com", index.email())
    }
    @Test fun `a refused token is cleared and nothing is stored`() = runBlocking {
        authorizer.next = AuthOutcome.Granted("tok", "google@example.com")
        aboutAnswer = { throw DriveException(DriveErrorKind.AUTH, 401, message = "x") }
        val step = link.connect()
        assertEquals("AUTH", (step as ConnectStep.Failed).reason)
        assertEquals(listOf("tok"), authorizer.cleared); assertNull(index.email()); assertNull(store.value)
        assertEquals(LinkState.Disconnected, link.state.value)
    }
    @Test fun `no email anywhere is a failure that stores nothing`() = runBlocking {
        authorizer.next = AuthOutcome.Granted("tok", null)
        aboutAnswer = { DriveAbout(null, null, null) }
        assertEquals("NO_EMAIL", (link.connect() as ConnectStep.Failed).reason)
        assertNull(store.value); assertEquals(LinkState.Disconnected, link.state.value)
    }
    @Test fun `the consent screen is handed to the foreground and its result completes the connection`() = runBlocking {
        val intentSender = sender
        authorizer.next = AuthOutcome.NeedsResolution(intentSender)
        val step = link.connect()
        assertSame(intentSender, (step as ConnectStep.Resolve).intentSender)
        assertEquals(LinkState.Connecting, link.state.value); assertNull(store.value)
        authorizer.resolved = AuthOutcome.Granted("tok", "g@example.com")
        assertTrue(link.resolved(Intent(), step.flow) is ConnectStep.Done)
        assertEquals(LinkState.Connected("drive@example.com"), link.state.value)
    }
    @Test fun `backing out of the consent screen leaves the account disconnected`() = runBlocking {
        authorizer.next = AuthOutcome.NeedsResolution(sender)
        val flow = (link.connect() as ConnectStep.Resolve).flow
        authorizer.resolved = AuthOutcome.Failed("CANCELED")
        assertEquals("CANCELED", (link.resolved(null, flow) as ConnectStep.Failed).reason)
        assertEquals(LinkState.Disconnected, link.state.value); assertNull(store.value)
    }
    @Test fun `without Play services nothing is attempted or scheduled`() = runBlocking {
        playServices = false; build()
        assertEquals(LinkState.NoPlayServices, link.state.value)
        assertEquals("NO_PLAY_SERVICES", (link.connect() as ConnectStep.Failed).reason)
        assertEquals(BackgroundAccess.NoPlayServices, link.backgroundAccess())
        assertTrue(authorizer.authorizeCalls.isEmpty()); assertNull(store.value); assertEquals(0, workCancelled)
        assertEquals(LinkState.NoPlayServices, link.state.value)
    }
    @Test fun `a connected phone that loses Play services records it and stops`() = runBlocking {
        index.connect("a@b.example"); build()
        playServices = false
        assertEquals(BackgroundAccess.NoPlayServices, link.backgroundAccess())
        assertEquals(listOf("NO_PLAY_SERVICES"), index.runs().map { it.code }); assertTrue(authorizer.authorizeCalls.isEmpty())
        assertEquals("the email stays: the user can still disconnect", "a@b.example", index.email())
    }
    @Test fun `a background run gets a token for the stored account`() = runBlocking {
        index.connect("a@b.example"); build()
        authorizer.next = AuthOutcome.Granted("fresh", null)
        assertEquals("fresh", (link.backgroundAccess() as BackgroundAccess.Token).value)
        assertEquals(listOf<String?>("a@b.example"), authorizer.authorizeCalls)
        assertTrue("a good run records nothing here", index.runs().isEmpty())
    }
    @Test fun `a background run that needs the user records AUTH and shows nothing`() = runBlocking {
        index.connect("a@b.example"); build()
        authorizer.next = AuthOutcome.NeedsResolution(sender)
        assertEquals(BackgroundAccess.NeedsUser, link.backgroundAccess())
        assertEquals(listOf("AUTH"), index.runs().map { it.code })
        assertEquals("the account stays connected for the notification rule", "a@b.example", index.email())
        authorizer.next = AuthOutcome.Failed("NETWORK")
        assertEquals("a network failure is its own result, not 'not connected'", BackgroundAccess.NetworkProblem, link.backgroundAccess())
        assertEquals("a@b.example", index.email())
        authorizer.next = AuthOutcome.Failed("AUTH")
        assertEquals(BackgroundAccess.NeedsUser, link.backgroundAccess())
        assertEquals(listOf("AUTH", "NETWORK", "AUTH"), index.runs().map { it.code })
    }
    @Test fun `a background run without an account asks for nothing`() = runBlocking {
        assertEquals(BackgroundAccess.NotConnected, link.backgroundAccess())
        assertTrue(authorizer.authorizeCalls.isEmpty())
    }
    @Test fun `a refused token is handed back to Play services`() = runBlocking {
        link.tokenRefused("old"); assertEquals(listOf("old"), authorizer.cleared)
    }
    @Test fun `disconnecting revokes, cancels the work and wipes the index`() = runBlocking {
        index.connect("a@b.example"); index.recordRun("OK"); build()
        val result = link.disconnect()
        assertTrue(result.revoked)
        assertEquals(listOf("a@b.example"), authorizer.revoked); assertEquals(1, workCancelled)
        assertNull(index.email()); assertTrue(index.runs().isEmpty()); assertNull(store.value); assertEquals(1, keystore.deletes)
        assertEquals(LinkState.Disconnected, link.state.value)
    }
    @Test fun `disconnecting wipes even when Google cannot be reached`() = runBlocking {
        for (revoke in listOf(false, null)) {
            index.connect("a@b.example"); build()
            authorizer.revokeResult = revoke
            assertFalse(link.disconnect().revoked)
            assertNull(index.email()); assertNull(store.value); assertEquals(LinkState.Disconnected, link.state.value)
        }
    }
    @Test fun `disconnecting when not connected is harmless`() = runBlocking {
        assertTrue(link.disconnect().revoked); assertTrue(authorizer.revoked.isEmpty()); assertEquals(1, workCancelled)
    }
    @Test fun `the Google Identity error codes map to connect again or try later`() {
        assertEquals("NETWORK", GmsAuthorizer.codeFor(com.google.android.gms.common.api.CommonStatusCodes.NETWORK_ERROR))
        assertEquals("NETWORK", GmsAuthorizer.codeFor(com.google.android.gms.common.api.CommonStatusCodes.TIMEOUT))
        assertEquals("AUTH", GmsAuthorizer.codeFor(com.google.android.gms.common.api.CommonStatusCodes.SIGN_IN_REQUIRED))
        assertEquals("AUTH", GmsAuthorizer.codeFor(com.google.android.gms.common.api.CommonStatusCodes.DEVELOPER_ERROR))
        assertEquals("https://www.googleapis.com/auth/drive.appdata", GmsAuthorizer.SCOPE)
    }

    // --- Audit fixes ---

    @Test fun `connecting again after a disconnect in the same session works`() = runBlocking {
        authorizer.next = AuthOutcome.Granted("tok", "google@example.com")
        assertTrue(link.connect() is ConnectStep.Done)
        link.disconnect()
        assertEquals(LinkState.Disconnected, link.state.value)
        assertTrue("the Keystore key was deleted, so the second connect needs a new one", link.connect() is ConnectStep.Done)
        assertEquals("drive@example.com", index.email()); assertEquals(LinkState.Connected("drive@example.com"), link.state.value)
        assertEquals(1, keystore.deletes)
        link.disconnect(); assertTrue(link.connect() is ConnectStep.Done); assertEquals(2, keystore.deletes)
    }
    @Test fun `a connection that cannot be saved revokes the new grant and fails`() = runBlocking {
        index = BackupIndex(store, { object : HistoryCipher {
            override fun encrypt(bytes: ByteArray, aad: ByteArray): ByteArray = throw java.security.GeneralSecurityException("key lost")
            override fun decrypt(bytes: ByteArray, aad: ByteArray): ByteArray = throw java.security.GeneralSecurityException("key lost")
        } }, {})
        link = GoogleAccountLink(authorizer, index, { playServices }, { aboutAnswer(it) }, { workCancelled++ })
        authorizer.next = AuthOutcome.Granted("tok", "google@example.com")
        assertEquals("STORAGE", (link.connect() as ConnectStep.Failed).reason)
        assertEquals("Google and the app agree: the grant is gone", listOf("google@example.com"), authorizer.revoked)
        assertNull(store.value); assertEquals(LinkState.Disconnected, link.state.value)
    }
    @Test fun `no email anywhere revokes the grant by its token and reports no email`() = runBlocking {
        authorizer.next = AuthOutcome.Granted("tok-no-name", null)
        aboutAnswer = { DriveAbout(null, null, null) } // Drive answered, with no email
        assertEquals("NO_EMAIL", (link.connect() as ConnectStep.Failed).reason)
        assertEquals("the grant is removed by its token, because no account name is known", listOf("tok-no-name"), authorizer.tokensRevoked)
        assertTrue(authorizer.revoked.isEmpty()); assertNull(store.value); assertEquals(LinkState.Disconnected, link.state.value)
    }
    @Test fun `a network failure with no email is reported as a network failure and still revokes the grant`() = runBlocking {
        authorizer.next = AuthOutcome.Granted("tok-offline", null)
        aboutAnswer = { throw DriveException(DriveErrorKind.NETWORK, message = "x") }
        assertEquals("NETWORK", (link.connect() as ConnectStep.Failed).reason)
        assertEquals(listOf("tok-offline"), authorizer.tokensRevoked); assertNull(store.value)
        // A slow Drive that never answers is the same.
        aboutAnswer = { kotlinx.coroutines.awaitCancellation() }
        link = GoogleAccountLink(authorizer, index, { playServices }, { aboutAnswer(it) }, { workCancelled++ }, aboutTimeoutMs = 100)
        authorizer.next = AuthOutcome.Granted("tok-slow", null)
        assertEquals("NETWORK", (link.connect() as ConnectStep.Failed).reason)
        assertEquals(listOf("tok-offline", "tok-slow"), authorizer.tokensRevoked)
    }
    @Test fun `leaving before Play services answers drops the connect so Connect is not left off`() = runBlocking {
        val started = kotlinx.coroutines.CompletableDeferred<Unit>()
        val slow = object : Authorizer by authorizer { override suspend fun authorize(accountEmail: String?): AuthOutcome { started.complete(Unit); kotlinx.coroutines.awaitCancellation() } }
        link = GoogleAccountLink(slow, index, { playServices }, { aboutAnswer(it) }, { workCancelled++ })
        val job = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default).launch { link.connect() }
        kotlinx.coroutines.withTimeout(WAIT_MILLIS) { started.await() }
        assertEquals(LinkState.Connecting, link.state.value)
        job.cancel(); kotlinx.coroutines.withTimeout(WAIT_MILLIS) { job.join() }
        assertEquals(LinkState.Disconnected, link.state.value)
        authorizer.next = AuthOutcome.NeedsResolution(sender)
        link = GoogleAccountLink(authorizer, index, { playServices }, { aboutAnswer(it) }, { workCancelled++ })
        assertTrue("and Connect works again at once", link.connect() is ConnectStep.Resolve)
    }
    @Test fun `a late consent result from a dropped connect is ignored and its grant is revoked`() = runBlocking {
        authorizer.next = AuthOutcome.NeedsResolution(sender)
        val flow = (link.connect() as ConnectStep.Resolve).flow
        link.refresh(force = true) // the connect was dropped
        authorizer.resolved = AuthOutcome.Granted("late", "other@example.com")
        assertEquals("STALE", (link.resolved(Intent(), flow) as ConnectStep.Failed).reason)
        assertEquals(listOf("other@example.com"), authorizer.revoked)
        assertNull(index.email()); assertEquals(LinkState.Disconnected, link.state.value)
        // A result with no flow at all is stale too, and a grant with no name is revoked by its token.
        authorizer.resolved = AuthOutcome.Granted("late2", null)
        assertEquals("STALE", (link.resolved(Intent(), 0) as ConnectStep.Failed).reason)
        assertEquals(listOf("late2"), authorizer.tokensRevoked)
    }
    @Test fun `a late result for the connected account is ignored without revoking the live grant`() = runBlocking {
        authorizer.next = AuthOutcome.Granted("tok", "google@example.com")
        assertTrue(link.connect() is ConnectStep.Done)
        authorizer.resolved = AuthOutcome.Granted("late", "google@example.com")
        assertEquals("STALE", (link.resolved(Intent(), 1) as ConnectStep.Failed).reason)
        assertTrue("the same account shares its grant: revoking would cut the new connection off", authorizer.revoked.isEmpty())
        assertEquals(LinkState.Connected("drive@example.com"), link.state.value)
        authorizer.resolved = AuthOutcome.Granted("late", "intruder@example.com")
        assertEquals("STALE", (link.resolved(Intent(), 1) as ConnectStep.Failed).reason)
        assertEquals("another account's stale grant is revoked", listOf("intruder@example.com"), authorizer.revoked)
        assertEquals("the live connection is untouched", "drive@example.com", index.email())
    }
    @Test fun `a result tagged with an older flow cannot complete a newer one`() = runBlocking {
        authorizer.next = AuthOutcome.NeedsResolution(sender)
        val first = (link.connect() as ConnectStep.Resolve).flow
        now += 11 * 60_000L // the first connect expires
        val second = (link.connect() as ConnectStep.Resolve).flow
        assertNotEquals(first, second)
        authorizer.resolved = AuthOutcome.Granted("tok", "a@example.com")
        assertEquals("STALE", (link.resolved(Intent(), first) as ConnectStep.Failed).reason)
        assertNull("nothing was connected by the old result", index.email())
        assertEquals("a@example.com revoked", listOf("a@example.com"), authorizer.revoked)
        assertEquals(LinkState.Connecting, link.state.value)
        assertTrue(link.resolved(Intent(), second) is ConnectStep.Done)
        assertEquals("drive@example.com", index.email())
    }
    @Test fun `leaving the screen in the middle of a disconnect still wipes and still revokes`() = runBlocking {
        index.connect("a@b.example"); build()
        val revokeStarted = kotlinx.coroutines.CompletableDeferred<Unit>()
        val release = kotlinx.coroutines.CompletableDeferred<Unit>()
        var revokeFinished = false
        val slow = object : Authorizer by authorizer {
            override suspend fun revoke(accountEmail: String): Boolean { revokeStarted.complete(Unit); release.await(); revokeFinished = true; return true }
        }
        link = GoogleAccountLink(slow, index, { playServices }, { aboutAnswer(it) }, { workCancelled++ })
        val job = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default).launch { link.disconnect() }
        kotlinx.coroutines.withTimeout(WAIT_MILLIS) { revokeStarted.await() }
        assertNull("the local wipe came first", index.email()); assertNull(store.value); assertEquals(1, workCancelled)
        assertEquals(LinkState.Disconnecting, link.state.value)
        job.cancel()
        release.complete(Unit)
        kotlinx.coroutines.withTimeout(WAIT_MILLIS) { job.join() }
        assertTrue("the revoke ran to its end although its caller was cancelled", revokeFinished)
        assertEquals(LinkState.Disconnected, link.state.value)
    }
    @Test fun `a revoke that never answers stops after the timeout`() = runBlocking {
        index.connect("a@b.example"); revokeTimeoutMs = 150; build()
        val hang = object : Authorizer by authorizer { override suspend fun revoke(accountEmail: String): Boolean { kotlinx.coroutines.awaitCancellation() } }
        link = GoogleAccountLink(hang, index, { playServices }, { aboutAnswer(it) }, { workCancelled++ }, revokeTimeoutMs = 150)
        assertFalse(link.disconnect().revoked)
        assertNull(index.email()); assertEquals(LinkState.Disconnected, link.state.value)
    }
    @Test fun `the account name from the picker is used for background runs and for the revoke`() = runBlocking {
        authorizer.next = AuthOutcome.Granted("tok", "john@googlemail.com")
        aboutAnswer = { DriveAbout("john@gmail.com", null, null) }
        assertTrue(link.connect() is ConnectStep.Done)
        assertEquals("john@gmail.com", index.email()); assertEquals(LinkState.Connected("john@gmail.com"), link.state.value)
        authorizer.authorizeCalls.clear(); authorizer.next = AuthOutcome.Granted("fresh", null)
        link.backgroundAccess()
        assertEquals(listOf<String?>("john@googlemail.com"), authorizer.authorizeCalls)
        link.disconnect()
        assertEquals(listOf("john@googlemail.com"), authorizer.revoked)
    }
    @Test fun `a connect that is pending keeps Connect off, also after coming back to the screen, until it expires`() = runBlocking {
        authorizer.next = AuthOutcome.NeedsResolution(sender)
        link.connect()
        assertEquals(LinkState.Connecting, link.state.value)
        link.refresh()
        assertEquals("coming back does not switch the button on", LinkState.Connecting, link.state.value)
        val calls = authorizer.authorizeCalls.size
        assertEquals("BUSY", (link.connect() as ConnectStep.Failed).reason)
        assertEquals("a second connect does not ask Google again", calls, authorizer.authorizeCalls.size)
        assertEquals(LinkState.Connecting, link.state.value)
        now += 11 * 60_000L
        link.refresh()
        assertEquals("a consent that never answered is dropped", LinkState.Disconnected, link.state.value)
        link.refresh(force = true); assertEquals(LinkState.Disconnected, link.state.value)
    }

    // --- The #96 audit's Lows ---

    @Test fun `a consent result that arrives after the process died still connects`() = runBlocking {
        authorizer.next = AuthOutcome.NeedsResolution(sender)
        val flow = (link.connect() as ConnectStep.Resolve).flow
        // The process dies: a new link knows no connect. The screen kept the flow number.
        build()
        assertEquals(LinkState.Disconnected, link.state.value)
        authorizer.resolved = AuthOutcome.Granted("tok", "google@example.com")
        assertTrue(link.resolved(Intent(), flow) is ConnectStep.Done)
        assertEquals(LinkState.Connected("drive@example.com"), link.state.value); assertEquals("drive@example.com", index.email())
        assertTrue("nothing was revoked", authorizer.revoked.isEmpty() && authorizer.tokensRevoked.isEmpty())
        // The same answer delivered twice is not a second connect.
        link.disconnect()
        assertEquals("STALE", (link.resolved(Intent(), flow) as ConnectStep.Failed).reason)
    }
    @Test fun `a resumed result is taken only while its flow is fresh, unknown and nothing newer is under way`() = runBlocking {
        authorizer.next = AuthOutcome.NeedsResolution(sender)
        val flow = (link.connect() as ConnectStep.Resolve).flow
        authorizer.resolved = AuthOutcome.Granted("tok", "late@example.com")
        build(); now += 11 * 60_000L // too old
        assertEquals("STALE", (link.resolved(Intent(), flow) as ConnectStep.Failed).reason)
        assertEquals(listOf("late@example.com"), authorizer.revoked); assertNull(index.email())
        build(); now -= 11 * 60_000L + 5 * 60_000L // a flow from the future is not believed
        assertEquals("STALE", (link.resolved(Intent(), flow) as ConnectStep.Failed).reason)
        // A connect that is under way in this process owns the screen: an unknown flow does not take it over.
        now += 5 * 60_000L + 7; build()
        authorizer.next = AuthOutcome.NeedsResolution(sender)
        val newer = (link.connect() as ConnectStep.Resolve).flow
        assertEquals("STALE", (link.resolved(Intent(), flow) as ConnectStep.Failed).reason)
        assertEquals(LinkState.Connecting, link.state.value)
        assertNotEquals(flow, newer)
    }
    @Test fun `flow numbers still differ when two connects start in the same millisecond`() = runBlocking {
        authorizer.next = AuthOutcome.NeedsResolution(sender)
        val first = (link.connect() as ConnectStep.Resolve).flow
        link.refresh(force = true)
        val second = (link.connect() as ConnectStep.Resolve).flow
        assertNotEquals(first, second)
    }
    @Test fun `a late result with no name for the connected account only clears the token`() = runBlocking {
        authorizer.next = AuthOutcome.Granted("tok", "google@example.com")
        assertTrue(link.connect() is ConnectStep.Done)
        authorizer.resolved = AuthOutcome.Granted("late-token", null)
        assertEquals("STALE", (link.resolved(Intent(), 1) as ConnectStep.Failed).reason)
        assertEquals(listOf("late-token"), authorizer.cleared)
        assertTrue("revoking would cut the live connection off", authorizer.revoked.isEmpty() && authorizer.tokensRevoked.isEmpty())
        assertEquals(LinkState.Connected("drive@example.com"), link.state.value)
    }
}

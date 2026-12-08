package dev.sudharsana.babbleflow

import android.app.PendingIntent
import android.content.Intent
import android.content.IntentSender
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineScope
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** The screen facing state machine over a fake authorizer, run on an unconfined scope. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class GoogleCloudBackupTest {
    private class Auth : Authorizer {
        var next: AuthOutcome = AuthOutcome.Failed("AUTH")
        var resolved: AuthOutcome = AuthOutcome.Failed("CANCELED")
        var revoke = true
        var authorizations = 0
        override suspend fun authorize(accountEmail: String?): AuthOutcome { authorizations++; return next }
        override fun fromResolution(data: Intent?) = resolved
        override suspend fun revoke(accountEmail: String) = revoke
        override suspend fun revokeToken(token: String) = true
        override suspend fun clearToken(token: String) {}
    }
    private val auth = Auth()
    private val scope = CoroutineScope(Dispatchers.Unconfined)
    private var playServices = true
    private val keystore = FakeKeystore()
    private val index = BackupIndex(BackupIndexTest.MemoryStore(), { keystore.cipher() }, { keystore.delete() })
    private fun cloud() = GoogleCloudBackup(GoogleAccountLink(auth, index, { playServices }, { DriveAbout("me@example.com", null, null) }, {}), scope)
    private val sender: IntentSender get() = PendingIntent.getActivity(RuntimeEnvironment.getApplication(), 0, Intent(), PendingIntent.FLAG_IMMUTABLE).intentSender

    @Test fun `it starts off, or needing Play services`() {
        assertEquals(CloudBackupUi(CloudBackupMode.OFF), cloud().ui.value)
        playServices = false
        assertEquals(CloudBackupUi(CloudBackupMode.NEEDS_PLAY_SERVICES), cloud().ui.value)
    }
    @Test fun `connect launches the consent screen and its result turns the section on`() {
        val cloud = cloud()
        auth.next = AuthOutcome.NeedsResolution(sender)
        var launched = 0
        var flow = 0L
        cloud.connect(scope) { _, f -> launched++; flow = f }
        assertEquals(1, launched); assertEquals(CloudBackupMode.CONNECTING, cloud.ui.value.mode); assertNotEquals(0L, flow)
        cloud.connect(scope) { _, _ -> launched++ }
        assertEquals("a second tap while connecting does nothing", 1, launched); assertEquals(1, auth.authorizations)
        auth.resolved = AuthOutcome.Granted("tok", null)
        cloud.resolutionResult(scope, Intent(), flow)
        assertEquals(CloudBackupUi(CloudBackupMode.ON, "me@example.com"), cloud.ui.value)
    }
    @Test fun `a connect that needs no consent turns on at once and shows no screen`() {
        auth.next = AuthOutcome.Granted("tok", null)
        val cloud = cloud()
        cloud.connect(scope) { _, _ -> fail("no consent screen expected") }
        assertEquals(CloudBackupMode.ON, cloud.ui.value.mode)
    }
    @Test fun `backing out and failures return to off with a short message`() {
        val cloud = cloud()
        auth.next = AuthOutcome.NeedsResolution(sender)
        var flow = 0L
        cloud.connect(scope) { _, f -> flow = f }
        cloud.resolutionResult(scope, null, flow)
        assertEquals(CloudBackupUi(CloudBackupMode.OFF, message = "Google account not connected."), cloud.ui.value)
        auth.next = AuthOutcome.Failed("NETWORK")
        cloud.connect(scope) { _, _ -> }
        assertEquals("Could not reach Google. Check the connection and try again.", cloud.ui.value.message)
        auth.next = AuthOutcome.Failed("AUTH")
        cloud.connect(scope) { _, _ -> }
        assertEquals("Could not connect the Google account. Try again.", cloud.ui.value.message)
    }
    @Test fun `connect without Play services shows the line and asks Google for nothing`() {
        playServices = false
        val cloud = cloud()
        cloud.connect(scope) { _, _ -> fail() }
        assertEquals(CloudBackupMode.NEEDS_PLAY_SERVICES, cloud.ui.value.mode); assertEquals(0, auth.authorizations)
    }
    @Test fun `disconnect turns the section off and says so when Google could not be reached`() {
        auth.next = AuthOutcome.Granted("tok", null)
        val cloud = cloud()
        cloud.connect(scope) { _, _ -> }
        cloud.disconnect(scope)
        assertEquals(CloudBackupUi(CloudBackupMode.OFF), cloud.ui.value)
        cloud.connect(scope) { _, _ -> }
        auth.revoke = false
        cloud.disconnect(scope)
        assertEquals(CloudBackupMode.OFF, cloud.ui.value.mode)
        assertTrue(cloud.ui.value.message.orEmpty().contains("Third party connections"))
        assertNull(index.email())
    }
    @Test fun `an unexpected error becomes a message and never crashes`() {
        val boom = object : Authorizer by auth { override suspend fun authorize(accountEmail: String?): AuthOutcome = throw IllegalStateException("surprise") }
        val cloud = GoogleCloudBackup(GoogleAccountLink(boom, index, { playServices }, { DriveAbout("me@example.com", null, null) }, {}), scope)
        cloud.connect(scope) { _, _ -> }
        assertEquals(CloudBackupMode.OFF, cloud.ui.value.mode)
        assertEquals("Could not connect the Google account. Try again.", cloud.ui.value.message)
        cloud.connect(scope) { _, _ -> }
        assertEquals("it can be tried again", CloudBackupMode.OFF, cloud.ui.value.mode)
    }
    @Test fun `a connect that cannot be saved says so`() {
        val failing = BackupIndex(BackupIndexTest.MemoryStore(), { object : HistoryCipher {
            override fun encrypt(bytes: ByteArray, aad: ByteArray): ByteArray = throw java.security.GeneralSecurityException("x")
            override fun decrypt(bytes: ByteArray, aad: ByteArray): ByteArray = throw java.security.GeneralSecurityException("x")
        } }, {})
        auth.next = AuthOutcome.Granted("tok", "me@example.com")
        val cloud = GoogleCloudBackup(GoogleAccountLink(auth, failing, { playServices }, { DriveAbout("me@example.com", null, null) }, {}), scope)
        cloud.connect(scope) { _, _ -> }
        assertEquals(CloudBackupUi(CloudBackupMode.OFF, message = "Could not save the connection on this phone. Try again."), cloud.ui.value)
    }
    @Test fun `disconnect shows disconnecting, ignores taps meanwhile and finishes even if the screen scope is cancelled`() = kotlinx.coroutines.runBlocking {
        auth.next = AuthOutcome.Granted("tok", null)
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val slow = object : Authorizer by auth { override suspend fun revoke(accountEmail: String): Boolean { gate.await(); return true } }
        val link = GoogleAccountLink(slow, index, { playServices }, { DriveAbout("me@example.com", null, null) }, {})
        val appScope = CoroutineScope(Dispatchers.Default)
        val cloud = GoogleCloudBackup(link, appScope)
        val screen = kotlinx.coroutines.CoroutineScope(Dispatchers.Unconfined + kotlinx.coroutines.Job())
        cloud.connect(screen) { _, _ -> }
        assertEquals(CloudBackupMode.ON, cloud.ui.value.mode)
        cloud.disconnect(screen)
        assertEquals(CloudBackupMode.DISCONNECTING, cloud.ui.value.mode)
        screen.coroutineContext[kotlinx.coroutines.Job]!!.cancel() // the user leaves the screen
        cloud.connect(screen) { _, _ -> fail("not while disconnecting") }
        assertEquals(CloudBackupMode.DISCONNECTING, cloud.ui.value.mode)
        cloud.refresh()
        assertEquals("coming back still shows it", CloudBackupMode.DISCONNECTING, cloud.ui.value.mode)
        gate.complete(Unit)
        kotlinx.coroutines.withTimeout(WAIT_MILLIS) { while (cloud.ui.value.mode == CloudBackupMode.DISCONNECTING) kotlinx.coroutines.delay(10) }
        assertEquals(CloudBackupUi(CloudBackupMode.OFF), cloud.ui.value)
        assertNull(index.email())
    }
    @Test fun `leaving the screen before Google answers turns the section off again`() = kotlinx.coroutines.runBlocking {
        val started = kotlinx.coroutines.CompletableDeferred<Unit>()
        val slow = object : Authorizer by auth { override suspend fun authorize(accountEmail: String?): AuthOutcome { started.complete(Unit); kotlinx.coroutines.awaitCancellation() } }
        val cloud = GoogleCloudBackup(GoogleAccountLink(slow, index, { playServices }, { DriveAbout("me@example.com", null, null) }, {}), scope)
        val screen = CoroutineScope(Dispatchers.Default + kotlinx.coroutines.Job())
        cloud.connect(screen) { _, _ -> }
        kotlinx.coroutines.withTimeout(WAIT_MILLIS) { started.await() }
        assertEquals(CloudBackupMode.CONNECTING, cloud.ui.value.mode)
        screen.coroutineContext[kotlinx.coroutines.Job]!!.cancel()
        kotlinx.coroutines.withTimeout(WAIT_MILLIS) { while (cloud.ui.value.mode == CloudBackupMode.CONNECTING) kotlinx.coroutines.delay(10) }
        assertEquals(CloudBackupUi(CloudBackupMode.OFF), cloud.ui.value)
        cloud.refresh()
        assertEquals("and it stays off after coming back", CloudBackupMode.OFF, cloud.ui.value.mode)
    }
    @Test fun `an unexpected error while disconnecting has its own message`() {
        auth.next = AuthOutcome.Granted("tok", null)
        var broken = false
        val cloud = GoogleCloudBackup(GoogleAccountLink(auth, index, { playServices }, { DriveAbout("me@example.com", null, null) }, { if (broken) throw IllegalStateException("work manager") }), scope)
        cloud.connect(scope) { _, _ -> }
        broken = true
        cloud.disconnect(scope)
        assertEquals("Something went wrong while disconnecting. Try again.", cloud.ui.value.message)
        assertNotEquals("Could not connect the Google account. Try again.", cloud.ui.value.message)
        assertEquals("it did not go through, so the account is still shown", CloudBackupMode.ON, cloud.ui.value.mode)
    }
    @Test fun `a late consent result is ignored on screen and does not connect`() {
        val cloud = cloud()
        auth.resolved = AuthOutcome.Granted("tok", "late@example.com")
        cloud.resolutionResult(scope, Intent(), 0) // no consent screen was launched, so there is no flow to match
        assertEquals(CloudBackupUi(CloudBackupMode.OFF), cloud.ui.value)
        assertNull(index.email())
    }
    @Test fun `refresh keeps a connect that is pending`() {
        val cloud = cloud()
        auth.next = AuthOutcome.NeedsResolution(sender)
        cloud.connect(scope) { _, _ -> }
        assertEquals(CloudBackupMode.CONNECTING, cloud.ui.value.mode)
        cloud.refresh()
        assertEquals(CloudBackupMode.CONNECTING, cloud.ui.value.mode)
    }
    @Test fun `refresh re-reads the local state`() {
        val cloud = cloud()
        index.connect("late@example.com")
        assertEquals(CloudBackupMode.OFF, cloud.ui.value.mode)
        cloud.refresh()
        assertEquals(CloudBackupUi(CloudBackupMode.ON, "late@example.com"), cloud.ui.value)
    }

    // --- Backup status and actions ---

    private val drive = FakeDrive { System.currentTimeMillis() }
    private var enqueued = 0
    private val running = kotlinx.coroutines.flow.MutableStateFlow(false)
    private class Target : RestoreTarget {
        val notes = mutableListOf<BackupSnapshot>()
        override suspend fun importNotes(snapshot: BackupSnapshot): BackupImportResult { notes += snapshot; return BackupImportResult(snapshot.entries.size, 0, 0) }
        override fun applySettings(snapshot: BackupSnapshot) = true
    }
    private val target = Target()

    private fun backupCloud(offered: Boolean = true, appScope: CoroutineScope = scope): GoogleCloudBackup {
        val link = GoogleAccountLink(GrantingAuthorizer(), index, { true }, { DriveAbout("me@example.com", null, null) }, {}, lock = kotlinx.coroutines.sync.Mutex())
        val source = object : BackupSource {
            override suspend fun parts(includeVersions: Boolean, includeSettings: Boolean) = listOf(BackupPart(GoogleBackupFormat.COMPONENT_NOTES, "notes", BackupArchive.encodeDocument(BackupSnapshot(0, listOf(TranscriptEntry(id = "c1", createdAt = 1_700_000_000_000, text = "hello")), org.json.JSONObject(), emptyMap(), null)), 4, includeVersions))
        }
        val engine = GoogleBackup(index, link, source, { drive }, "Test phone", "1", { System.currentTimeMillis() }, java.security.SecureRandom(), kotlinx.coroutines.sync.Mutex())
        return GoogleCloudBackup(link, appScope, engine, index, backupOffered = offered, running = running, enqueueRun = { enqueued++ },
            passwordRules = object : PasswordRules {
                override fun strength(password: CharSequence, emailName: String?) = "OK"
                override fun problem(password: CharSequence, emailName: String?): String? = null
                override fun suggest() = "x".toCharArray()
            },
            restorer = GoogleRestore(index, link, { drive }, target, { offered }, kotlinx.coroutines.sync.Mutex()))
    }

    private fun waitFor(timeout: Long = 20_000, condition: () -> Boolean) = kotlinx.coroutines.runBlocking { kotlinx.coroutines.withTimeout(timeout) { while (!condition()) kotlinx.coroutines.delay(20) } }
    private fun backedUpCloud(): GoogleCloudBackup {
        index.connect("me@example.com")
        val cloud = backupCloud(); cloud.refresh()
        cloud.setUpBackup(scope, "a long enough password".toCharArray(), true, true)
        waitFor { cloud.backup.value.setUp }
        kotlinx.coroutines.runBlocking { assertEquals("OK", engineOf(cloud).run().code) }
        return cloud
    }
    private fun newPhoneCloud(): GoogleCloudBackup {
        val otherIndex = BackupIndex(BackupIndexTest.MemoryStore(), { keystore.cipher() }, {}).also { it.connect("me@example.com") }
        val otherLink = GoogleAccountLink(GrantingAuthorizer(), otherIndex, { true }, { DriveAbout("me@example.com", null, null) }, {}, lock = kotlinx.coroutines.sync.Mutex())
        val engine = GoogleBackup(otherIndex, otherLink, object : BackupSource { override suspend fun parts(a: Boolean, b: Boolean) = emptyList<BackupPart>() }, { drive }, "New", "1", lock = kotlinx.coroutines.sync.Mutex())
        return GoogleCloudBackup(otherLink, scope, engine, otherIndex, backupOffered = true,
            restorer = GoogleRestore(otherIndex, otherLink, { drive }, target, { true }, kotlinx.coroutines.sync.Mutex())).also { it.refresh() }
    }

    @Test fun `a build that does not offer backing up shows none even when connected`() {
        index.connect("me@example.com")
        val cloud = backupCloud(offered = false)
        cloud.refresh()
        assertFalse(cloud.backup.value.available)
        cloud.backUpNow()
        val typed = "a long enough password".toCharArray()
        cloud.setUpBackup(scope, typed, true, true)
        assertEquals(0, enqueued); assertTrue(drive.files.isEmpty())
        assertTrue("the typed password is wiped on this early return too", typed.all { it == '\u0000' })
    }
    @Test fun `the typed password is wiped when setting up is already under way`() {
        index.connect("me@example.com")
        val cloud = backupCloud(appScope = CoroutineScope(Dispatchers.Default)); cloud.refresh() // real threads: the first setup waits on the gate
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val first = "a long enough password".toCharArray()
        drive.before = { op, _ -> if (op == "list") kotlinx.coroutines.runBlocking { gate.await() } }
        cloud.setUpBackup(scope, first, true, true)
        val second = "another long password".toCharArray()
        cloud.setUpBackup(scope, second, true, true)
        assertTrue("the second tap's password is wiped, not kept", second.all { it == '\u0000' })
        gate.complete(Unit)
        kotlinx.coroutines.runBlocking { kotlinx.coroutines.withTimeout(20_000) { while (!cloud.backup.value.setUp) kotlinx.coroutines.delay(20) } }
    }
    @Test fun `not connected means no backup controls`() {
        val cloud = backupCloud()
        assertFalse(cloud.backup.value.available)
    }
    @Test fun `setting up makes the keys, wipes the typed password and reports done`() {
        index.connect("me@example.com")
        val cloud = backupCloud(); cloud.refresh()
        assertTrue(cloud.backup.value.available); assertFalse(cloud.backup.value.setUp)
        val typed = "a long enough password".toCharArray()
        cloud.setUpBackup(scope, typed, includeVersions = false, includeSettings = true)
        kotlinx.coroutines.runBlocking { kotlinx.coroutines.withTimeout(20_000) { while (!cloud.backup.value.setUp) kotlinx.coroutines.delay(20) } }
        assertFalse(cloud.backup.value.settingUp); assertNull(cloud.backup.value.message)
        assertFalse(cloud.backup.value.includeVersions); assertTrue(cloud.backup.value.includeSettings)
        assertTrue("the caller's array is wiped", typed.all { it == '\u0000' })
        assertEquals(1, drive.names("K-").size)
    }
    @Test fun `a wrong password for the accounts existing keys is explained`() {
        index.connect("me@example.com")
        val first = backupCloud(); first.refresh()
        first.setUpBackup(scope, "a long enough password".toCharArray(), true, true)
        kotlinx.coroutines.runBlocking { kotlinx.coroutines.withTimeout(20_000) { while (!first.backup.value.setUp) kotlinx.coroutines.delay(20) } }
        // A second phone: its own index, the same Drive.
        val otherIndex = BackupIndex(BackupIndexTest.MemoryStore(), { keystore.cipher() }, {}).also { it.connect("me@example.com") }
        val otherLink = GoogleAccountLink(GrantingAuthorizer(), otherIndex, { true }, { DriveAbout("me@example.com", null, null) }, {}, lock = kotlinx.coroutines.sync.Mutex())
        val otherEngine = GoogleBackup(otherIndex, otherLink, object : BackupSource { override suspend fun parts(a: Boolean, b: Boolean) = emptyList<BackupPart>() },
            { drive }, "Other", "1", lock = kotlinx.coroutines.sync.Mutex())
        val other = GoogleCloudBackup(otherLink, scope, otherEngine, otherIndex, backupOffered = true)
        other.refresh()
        other.setUpBackup(scope, "a different long password".toCharArray(), true, true)
        kotlinx.coroutines.runBlocking { kotlinx.coroutines.withTimeout(20_000) { while (other.backup.value.settingUp || other.backup.value.message == null) kotlinx.coroutines.delay(20) } }
        assertEquals("That password does not open the backup in this Google account.", other.backup.value.message)
        assertFalse(other.backup.value.setUp)
    }
    @Test fun `Back up now asks for one run, needs the keys, and ignores taps while running`() {
        index.connect("me@example.com")
        val cloud = backupCloud(); cloud.refresh()
        cloud.backUpNow()
        assertEquals("nothing to run before the keys exist", 0, enqueued)
        cloud.setUpBackup(scope, "a long enough password".toCharArray(), true, true)
        kotlinx.coroutines.runBlocking { kotlinx.coroutines.withTimeout(20_000) { while (!cloud.backup.value.setUp) kotlinx.coroutines.delay(20) } }
        cloud.backUpNow()
        assertEquals(1, enqueued); assertTrue(cloud.backup.value.running)
        cloud.backUpNow()
        assertEquals(1, enqueued)
        kotlinx.coroutines.runBlocking { assertEquals("OK", run(cloud).code) }
        running.value = true; running.value = false
        kotlinx.coroutines.runBlocking { kotlinx.coroutines.withTimeout(WAIT_MILLIS) { while (cloud.backup.value.running) kotlinx.coroutines.delay(20) } }
        assertNotNull(cloud.backup.value.lastBackupAt); assertEquals(4, cloud.backup.value.lastNotes); assertEquals("OK", cloud.backup.value.lastResult)
        cloud.backUpNow(); assertEquals(2, enqueued)
    }
    private suspend fun run(cloud: GoogleCloudBackup): RunResult = engineOf(cloud).run()
    private fun engineOf(cloud: GoogleCloudBackup): GoogleBackup =
        GoogleCloudBackup::class.java.getDeclaredField("engine").apply { isAccessible = true }.get(cloud) as GoogleBackup

    @Test fun `disconnecting takes the backup controls away`() {
        index.connect("me@example.com")
        val cloud = backupCloud(); cloud.refresh()
        assertTrue(cloud.backup.value.available)
        cloud.disconnect(scope)
        kotlinx.coroutines.runBlocking { kotlinx.coroutines.withTimeout(WAIT_MILLIS) { while (cloud.ui.value.mode != CloudBackupMode.OFF) kotlinx.coroutines.delay(10) } }
        cloud.refresh()
        assertFalse(cloud.backup.value.available)
    }

    // --- Restore from the account ---

    @Test fun `the phone that backed up finds its backups without a password and restores`() {
        val cloud = backedUpCloud()
        cloud.findBackups(scope, null)
        waitFor { cloud.restore.value.stage == RestoreStage.LISTED }
        val listed = cloud.restore.value
        assertEquals(1, listed.choices.size); assertEquals("Test phone", listed.choices.single().device); assertEquals(4, listed.choices.single().notes)
        assertFalse("this fixture backs up notes only", listed.choices.single().hasSettings); assertFalse(listed.warning)
        cloud.restoreBackup(scope, listed.choices.single().id, notes = true, settings = false, recordings = false)
        waitFor { cloud.restore.value.stage == RestoreStage.DONE }
        assertEquals("Restored 1 notes; skipped 0 that were already here. 0 conflicting edits were kept as separate notes.", cloud.restore.value.result)
        assertEquals(1, target.notes.size)
        cloud.dismissRestore()
        assertEquals(CloudRestoreUi(), cloud.restore.value)
    }
    @Test fun `a new phone is asked for the password, a wrong one is explained, the right one lists and is wiped`() {
        backedUpCloud()
        val fresh = newPhoneCloud()
        fresh.findBackups(scope, null)
        waitFor { fresh.restore.value.stage == RestoreStage.NEEDS_PASSWORD }
        assertNull(fresh.restore.value.message)
        val wrong = "a different long password".toCharArray()
        fresh.findBackups(scope, wrong)
        waitFor { fresh.restore.value.message != null }
        assertEquals(RestoreStage.NEEDS_PASSWORD, fresh.restore.value.stage)
        assertEquals("That password does not open this backup.", fresh.restore.value.message)
        assertTrue("the typed password is wiped", wrong.all { it == '\u0000' })
        val right = "a long enough password".toCharArray()
        fresh.findBackups(scope, right)
        waitFor { fresh.restore.value.stage == RestoreStage.LISTED }
        assertTrue(right.all { it == '\u0000' })
        assertEquals(1, fresh.restore.value.choices.size)
        fresh.dismissRestore()
    }
    @Test fun `an account with no backup says so and a build that does not offer restoring wipes the password`() {
        index.connect("me@example.com")
        val cloud = backupCloud(); cloud.refresh()
        cloud.findBackups(scope, null)
        waitFor { cloud.restore.value.message != null }
        assertEquals("No BabbleScribe backup in this Google account.", cloud.restore.value.message)
        assertEquals(RestoreStage.IDLE, cloud.restore.value.stage)
        val closed = backupCloud(offered = false)
        val typed = "a long enough password".toCharArray()
        closed.findBackups(scope, typed)
        assertTrue(typed.all { it == '\u0000' }); assertEquals(RestoreStage.IDLE, closed.restore.value.stage)
    }
    @Test fun `disconnecting ends a restore that holds keys`() {
        val cloud = backedUpCloud()
        cloud.findBackups(scope, null)
        waitFor { cloud.restore.value.stage == RestoreStage.LISTED }
        cloud.disconnect(scope)
        waitFor { cloud.ui.value.mode == CloudBackupMode.OFF }
        assertEquals(CloudRestoreUi(), cloud.restore.value)
    }
}

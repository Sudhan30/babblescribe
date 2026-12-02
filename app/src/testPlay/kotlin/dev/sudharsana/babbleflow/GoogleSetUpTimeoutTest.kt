package dev.sudharsana.babbleflow

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.security.SecureRandom

/** A token request that never answers must end the setup (so the dialog stops being busy), not hang it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class GoogleSetUpTimeoutTest {
    @Test fun `setup ends with NETWORK when the token request never finishes`() {
        val keystore = FakeKeystore()
        val index = BackupIndex(BackupIndexTest.MemoryStore(), { keystore.cipher() }, { keystore.delete() }, { 0L }).also { it.connect("me@example.com", "me@example.com") }
        val hang = object : Authorizer by GrantingAuthorizer() { override suspend fun authorize(accountEmail: String?): AuthOutcome { awaitCancellation() } }
        val link = GoogleAccountLink(hang, index, { true }, { DriveAbout("me@example.com", null, null) }, {}, lock = Mutex())
        val source = object : BackupSource { override suspend fun parts(includeVersions: Boolean, includeSettings: Boolean) = emptyList<BackupPart>() }
        val engine = GoogleBackup(index, link, source, { error("Must not open Drive") }, "Fixture phone", "1", { 0L }, SecureRandom(), Mutex(), tokenTimeoutMillis = 100)
        assertEquals(SetUpResult.NETWORK, runBlocking { kotlinx.coroutines.withTimeout(10_000) { engine.setUp("correct horse battery staple".toCharArray(), true, true) } })
    }
}

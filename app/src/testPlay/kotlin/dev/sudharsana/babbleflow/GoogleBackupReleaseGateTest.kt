package dev.sudharsana.babbleflow

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Run against the actual ordinary release configuration, including work left by an owner validation install. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class GoogleBackupReleaseGateTest {
    @Test fun releaseRefusesSetupRestoreAdministrationAndPreviouslyQueuedWorkBeforeAccessingGoogle() = runBlocking {
        assumeFalse(GoogleBackupAvailability.offered)
        val index = BackupIndex(BackupIndexTest.MemoryStore(), { error("Must not read keys") }, { error("Must not delete keys") }, { 0L })
        val link = GoogleAccountLink(GrantingAuthorizer(), index, { true }, { error("Must not contact Google") }, {})
        val source = object : BackupSource {
            override suspend fun parts(includeVersions: Boolean, includeSettings: Boolean): List<BackupPart> = error("Must not read notes")
        }
        val engine = GoogleBackup(index, link, source, { error("Must not open Drive") }, "Fixture phone", "test")
        assertEquals(SetUpResult.NOT_OFFERED, engine.setUp("fixture password".toCharArray(), true, true))
        var followUps = 0
        assertEquals("NOT_OFFERED", GoogleBackupWorker.runOnce(engine, true, { followUps++ }, { error("Must not notify") }, {}))
        assertEquals(0, followUps)
        val restorer = GoogleRestore(index, link, { error("Must not open Drive") }, object : RestoreTarget {
            override suspend fun importNotes(snapshot: BackupSnapshot) = error("Must not restore notes")
            override fun applySettings(snapshot: BackupSnapshot) = error("Must not restore settings")
        })
        assertEquals(RestoreFailure.NOT_OFFERED, (restorer.list(null) as ListResult.Failed).reason)
        val admin = GoogleBackupAdmin(index, link, { error("Must not open Drive") })
        assertEquals(AdminResult.NOT_OFFERED, admin.deleteBackups())
        val ui = GoogleCloudBackup.get(RuntimeEnvironment.getApplication())
        assertFalse(ui.backup.value.available)
    }
}

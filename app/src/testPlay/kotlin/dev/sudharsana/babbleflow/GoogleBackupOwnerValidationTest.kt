package dev.sudharsana.babbleflow

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class GoogleBackupOwnerValidationTest {
    @Test fun firstKeySetupRequiresAPassingDeviceCheckAndWipesABlockedPasswordImmediately() {
        assumeTrue(BuildConfig.OWNER_BACKUP_VALIDATION)
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher())
        try {
            val keystore = FakeKeystore()
            val index = BackupIndex(BackupIndexTest.MemoryStore(), { keystore.cipher() }, { keystore.delete() })
            assertTrue(index.connect("fixture@example.com"))
            val link = GoogleAccountLink(GrantingAuthorizer(), index, { true }, { error("No network") }, {})
            val source = object : BackupSource {
                override suspend fun parts(includeVersions: Boolean, includeSettings: Boolean): List<BackupPart> = error("No notes read")
            }
            val engine = GoogleBackup(index, link, source, { error("No Drive access") }, "Fixture", "test")
            val cloud = GoogleCloudBackup(link, scope, engine, index, backupOffered = true)
            assertTrue(cloud.backup.value.available)
            assertFalse(cloud.performanceCheck!!.value.passed)
            val password = "a fixture backup password".toCharArray()
            cloud.setUpBackup(scope, password, true, true)
            assertTrue("Blocked passwords must be wiped before scheduling any work", password.all { it == '\u0000' })
            assertFalse(cloud.backup.value.settingUp)
            assertFalse(engine.isSetUp())
        } finally { scope.cancel() }
    }

    @Test fun passwordCheckOnlyPassesACompletedRunWithinBudget() {
        assertFalse(BackupPerformanceCheck().passed)
        assertFalse(BackupPerformanceCheck(running = true, medianMs = 10).passed)
        assertFalse(BackupPerformanceCheck(failed = true, medianMs = 10).passed)
        assertFalse(BackupPerformanceCheck(medianMs = 3001).passed)
        assertTrue(BackupPerformanceCheck(medianMs = 3000).passed)
    }
}

package dev.sudharsana.babbleflow

import org.junit.Assert.*
import org.junit.Test

class GoogleBackupAvailabilityTest {
    @Test fun ordinaryReleaseCannotBeEnabledByAValidationFlag() {
        assertFalse(googleBackupOffered(false, "release", false))
        assertFalse(googleBackupOffered(false, "release", true))
        assertFalse(googleBackupOffered(false, "unexpected", true))
        assertTrue(googleBackupOffered(false, "ownerValidation", true))
        assertFalse(googleBackupOffered(false, "ownerValidation", false))
        assertTrue(googleBackupOffered(true, "debug", false))
    }

    @Test fun compiledVariantHasTheExpectedCapabilityAndReleaseIsNeverDebuggable() {
        when (BuildConfig.BUILD_TYPE) {
            "release" -> {
                assertFalse(BuildConfig.DEBUG)
                assertFalse(BuildConfig.OWNER_BACKUP_VALIDATION)
                assertFalse(GoogleBackupAvailability.offered)
            }
            "ownerValidation" -> {
                assertFalse(BuildConfig.DEBUG)
                assertTrue(BuildConfig.OWNER_BACKUP_VALIDATION)
                assertTrue(GoogleBackupAvailability.offered)
            }
            "debug" -> {
                assertFalse(BuildConfig.OWNER_BACKUP_VALIDATION)
                assertTrue(GoogleBackupAvailability.offered)
            }
            else -> fail("Unreviewed Google backup build type")
        }
    }
}

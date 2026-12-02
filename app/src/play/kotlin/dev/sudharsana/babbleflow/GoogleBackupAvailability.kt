package dev.sudharsana.babbleflow

/** Ordinary releases stay disabled until the documented phone gates pass. Validation is a separate explicit build. */
internal object GoogleBackupAvailability {
    val offered: Boolean = googleBackupOffered(BuildConfig.DEBUG, BuildConfig.BUILD_TYPE, BuildConfig.OWNER_BACKUP_VALIDATION)
}

internal fun googleBackupOffered(debug: Boolean, buildType: String, ownerValidation: Boolean): Boolean =
    debug || (buildType == "ownerValidation" && ownerValidation)

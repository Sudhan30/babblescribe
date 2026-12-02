package dev.sudharsana.babbleflow

/**
 * Frozen wire/crypto identifiers inherited from Kural. Never change: existing encrypted recordings,
 * archives and backups depend on these exact bytes.
 *
 * Every value here is either fed into AES-GCM as associated data, written into a binary or JSON
 * header that old files carry, or is a user-visible token that older files and recovery keys still
 * use. [LegacyFormatTest] fails if any literal is edited.
 */
object LegacyFormat {
    /** AES-GCM associated-data prefix for each encrypted voice recording segment. */
    const val VOICE_RECORDING_AAD_PREFIX = "kural-voice-v1"

    /** AES-GCM associated-data prefix for each member of an encrypted voice archive. */
    const val VOICE_ARCHIVE_AAD_PREFIX = "kural-voice-archive-v1"

    /** `format` value inside the authenticated voice archive footer. */
    const val VOICE_ARCHIVE_FORMAT = "kural-voice-archive"

    /** Eight ASCII bytes at the start of every backup file; also the AES-GCM associated data. */
    const val BACKUP_MAGIC = "KURALBK1"

    /** `format` value inside the decrypted backup JSON. */
    const val BACKUP_FORMAT = "kural-backup"

    /** Recovery key prefix written by the Kural app. Still accepted on restore. */
    const val LEGACY_RECOVERY_KEY_PREFIX = "KURAL1"

    /** Backup file extension written by the Kural app. Still accepted on restore. */
    const val LEGACY_BACKUP_EXTENSION = ".kuralbackup"

    /** Voice archive extension written by the Kural app. Still accepted on import. */
    const val LEGACY_VOICE_ARCHIVE_EXTENSION = ".kuralvoice"

    /** File name prefix the Kural app gave to backups, used to recognise old backup files. */
    const val LEGACY_BACKUP_NAME_PREFIX = "Kural-"
}

/** Current (BabbleScribe) names for the user-visible tokens above. These may change freely. */
object BackupNames {
    const val RECOVERY_KEY_PREFIX = "BFLOW1"
    const val BACKUP_EXTENSION = ".babbleflow"
    const val VOICE_ARCHIVE_EXTENSION = ".babbleflowvoice"
    const val NAME_PREFIX = "BabbleScribe-"

    fun isBackupFile(name: String): Boolean =
        name.endsWith(BACKUP_EXTENSION) || name.endsWith(LegacyFormat.LEGACY_BACKUP_EXTENSION)

    fun isVoiceArchive(name: String): Boolean =
        name.endsWith(VOICE_ARCHIVE_EXTENSION) || name.endsWith(LegacyFormat.LEGACY_VOICE_ARCHIVE_EXTENSION)
}

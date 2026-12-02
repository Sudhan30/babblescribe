package dev.sudharsana.babbleflow

import org.junit.Assert.*
import org.junit.Test

/**
 * Guards the frozen Google backup identifiers. Every literal is written out in full so that editing [GoogleBackupFormat]
 * makes this test fail. Nothing here may equal, contain or rename an identifier of [LegacyFormat].
 */
class GoogleBackupFormatTest {
    @Test fun `identifiers equal the exact frozen values`() {
        assertEquals("GDBKKEY1", GoogleBackupFormat.KEY_MAGIC)
        assertEquals("GDBKMAN1", GoogleBackupFormat.MANIFEST_MAGIC)
        assertEquals("GDBKBLB1", GoogleBackupFormat.BLOB_MAGIC)
        assertEquals("gdbk-v1", GoogleBackupFormat.PREFIX)
        assertEquals("gdbk-v1 subkey blob", GoogleBackupFormat.SUBKEY_BLOB)
        assertEquals("gdbk-v1 subkey name", GoogleBackupFormat.SUBKEY_NAME)
        assertEquals("gdbk-v1 subkey manifest", GoogleBackupFormat.SUBKEY_MANIFEST)
        assertEquals("gdbk-v1 key id", GoogleBackupFormat.KEY_ID_INFO)
        assertEquals("gdbk-v1 blob", GoogleBackupFormat.BLOB_INFO)
        assertEquals("gdbk-v1 index", GoogleBackupFormat.INDEX_AAD)
        assertEquals("babblescribe_google_backup_v1", GoogleBackupFormat.KEYSTORE_ALIAS)
    }
    @Test fun `numbers equal the exact frozen values`() {
        assertEquals(1, GoogleBackupFormat.VERSION)
        assertEquals(1, GoogleBackupFormat.KDF_ARGON2ID)
        assertEquals(listOf(0, 1, 2, 3, 4), listOf(GoogleBackupFormat.COMPONENT_MANIFEST, GoogleBackupFormat.COMPONENT_NOTES,
            GoogleBackupFormat.COMPONENT_SETTINGS, GoogleBackupFormat.COMPONENT_RECORDING_AUDIO, GoogleBackupFormat.COMPONENT_RECORDING_DETAILS))
        assertEquals(16, GoogleBackupFormat.KEY_ID_BYTES)
        assertEquals(32, GoogleBackupFormat.MASTER_KEY_BYTES)
        assertEquals(32, GoogleBackupFormat.BLOB_SALT_BYTES)
        assertEquals(16, GoogleBackupFormat.KDF_SALT_BYTES)
        assertEquals(1_048_576, GoogleBackupFormat.CHUNK_BYTES)
        assertEquals(16, GoogleBackupFormat.TAG_BYTES)
        assertEquals(16_384, GoogleBackupFormat.MAX_CHUNKS)
        assertEquals(16_384, GoogleBackupFormat.PAD_BYTES)
        assertEquals(1_048_576, GoogleBackupFormat.MAX_MANIFEST_BYTES)
        assertEquals(58, SealedStream.HEADER_BYTES)
        assertEquals(112, BackupVault.KEY_FILE_BYTES)
    }
    @Test fun `parameter set A1 is frozen`() {
        assertEquals(KdfParams(id = 1, memoryKiB = 65_536, passes = 3, parallelism = 1, outputBytes = 32), BackupPassword.A1)
        assertEquals(mapOf(1 to BackupPassword.A1), BackupPassword.PARAMETER_SETS)
    }
    @Test fun `the family shares nothing with the file backup formats`() {
        val legacy = listOf(LegacyFormat.BACKUP_MAGIC, LegacyFormat.BACKUP_FORMAT, LegacyFormat.VOICE_ARCHIVE_AAD_PREFIX,
            LegacyFormat.VOICE_ARCHIVE_FORMAT, LegacyFormat.VOICE_RECORDING_AAD_PREFIX, "BFLOW1", ".babbleflow")
        val ours = listOf(GoogleBackupFormat.KEY_MAGIC, GoogleBackupFormat.MANIFEST_MAGIC, GoogleBackupFormat.BLOB_MAGIC, GoogleBackupFormat.PREFIX,
            GoogleBackupFormat.SUBKEY_BLOB, GoogleBackupFormat.SUBKEY_NAME, GoogleBackupFormat.SUBKEY_MANIFEST, GoogleBackupFormat.KEY_ID_INFO, GoogleBackupFormat.BLOB_INFO, GoogleBackupFormat.INDEX_AAD)
        ours.forEach { o -> legacy.forEach { l -> assertFalse("$o vs $l", o.contains(l, ignoreCase = true) || l.contains(o, ignoreCase = true)) } }
        assertEquals(3, setOf(GoogleBackupFormat.KEY_MAGIC, GoogleBackupFormat.MANIFEST_MAGIC, GoogleBackupFormat.BLOB_MAGIC).size)
        listOf(GoogleBackupFormat.KEY_MAGIC, GoogleBackupFormat.MANIFEST_MAGIC, GoogleBackupFormat.BLOB_MAGIC).forEach { assertEquals(8, it.length) }
    }
}

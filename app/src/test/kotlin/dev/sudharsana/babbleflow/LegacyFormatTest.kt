package dev.sudharsana.babbleflow

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Guards the frozen wire format inherited from the pre-rename app. Every literal below is intentionally
 * written out in full so that editing [LegacyFormat] makes this test fail.
 */
class LegacyFormatTest {
    private val keyBytes = ByteArray(32) { it.toByte() }

    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02X".format(it) }

    /** Recovery key body (8 groups of 8 hex digits + 8 digit checksum), identical for both prefixes. */
    private fun keyBody(): String =
        hex(keyBytes).chunked(8).joinToString("-") + "-" + hex(MessageDigest.getInstance("SHA-256").digest(keyBytes)).take(8)

    private val legacyKey get() = "KURAL1-" + keyBody() // brand-legacy
    private val currentKey get() = "BFLOW1-" + keyBody()

    private val note = TranscriptEntry(id = "fixture", createdAt = 1_700_000_000_000, text = "hello world")

    @Test fun `legacy values equal the exact frozen strings`() {
        assertEquals("kural-voice-v1", LegacyFormat.VOICE_RECORDING_AAD_PREFIX) // brand-legacy
        assertEquals("kural-voice-archive-v1", LegacyFormat.VOICE_ARCHIVE_AAD_PREFIX) // brand-legacy
        assertEquals("kural-voice-archive", LegacyFormat.VOICE_ARCHIVE_FORMAT) // brand-legacy
        assertEquals("KURALBK1", LegacyFormat.BACKUP_MAGIC) // brand-legacy
        assertEquals("kural-backup", LegacyFormat.BACKUP_FORMAT) // brand-legacy
        assertEquals("KURAL1", LegacyFormat.LEGACY_RECOVERY_KEY_PREFIX) // brand-legacy
        assertEquals(".kuralbackup", LegacyFormat.LEGACY_BACKUP_EXTENSION) // brand-legacy
        assertEquals(".kuralvoice", LegacyFormat.LEGACY_VOICE_ARCHIVE_EXTENSION) // brand-legacy
        assertEquals("Kural-", LegacyFormat.LEGACY_BACKUP_NAME_PREFIX) // brand-legacy
    }

    @Test fun `new recovery keys use the BabbleFlow prefix`() {
        assertTrue(BackupRecoveryKey.generate().startsWith("BFLOW1-"))
        assertEquals(currentKey, BackupRecoveryKey.normalize(legacyKey))
    }

    @Test fun `restore accepts both recovery key prefixes with identical key bytes`() {
        assertArrayEquals(keyBytes, BackupRecoveryKey.decode(currentKey))
        assertArrayEquals(keyBytes, BackupRecoveryKey.decode(legacyKey))
        assertArrayEquals(keyBytes, BackupRecoveryKey.decode("\n" + legacyKey.lowercase() + " "))
        assertArrayEquals(keyBytes, BackupRecoveryKey.decode(currentKey.lowercase()))
    }

    @Test fun `typing errors and unknown prefixes are still rejected`() {
        val broken = currentKey.dropLast(1) + if (currentKey.last() == 'A') "B" else "A"
        assertThrows(IllegalArgumentException::class.java) { BackupRecoveryKey.decode(broken) }
        assertThrows(IllegalArgumentException::class.java) { BackupRecoveryKey.decode("OTHER1-" + keyBody()) }
        assertThrows(IllegalArgumentException::class.java) { BackupRecoveryKey.decode(keyBody()) }
    }

    @Test fun `backup extensions and names are accepted in both generations`() {
        assertTrue(BackupNames.isBackupFile("BabbleFlow-2026-10-23.babbleflow"))
        assertTrue(BackupNames.isBackupFile("Kural-2026-10-23.kuralbackup")) // brand-legacy
        assertFalse(BackupNames.isBackupFile("notes.txt"))
        assertTrue(BackupNames.isVoiceArchive("BabbleFlow-voices.babbleflowvoice"))
        assertTrue(BackupNames.isVoiceArchive("Kural-voices.kuralvoice")) // brand-legacy
        assertFalse(BackupNames.isVoiceArchive("voices.zip"))
    }

    @Test fun `new backups keep the frozen header so the pre-rename format stays readable`() {
        val archive = BackupArchive.encrypt(BackupSnapshot(123, listOf(note)), currentKey)
        assertEquals("KURALBK1", String(archive.copyOfRange(0, 8), Charsets.US_ASCII)) // brand-legacy
        assertEquals(listOf(note), BackupArchive.decrypt(archive, legacyKey).entries)
        assertEquals(listOf(note), BackupArchive.decrypt(archive, currentKey).entries)
    }

    @Test fun `a backup written by the pre-rename app still decrypts`() {
        // Independent re-implementation of the old writer, using literals instead of LegacyFormat.
        val magic = "KURALBK1".toByteArray(Charsets.US_ASCII) // brand-legacy
        val plain = JSONObject().put("format", "kural-backup").put("version", 1).put("created_at", 123L) // brand-legacy
            .put("transcripts", JSONArray().put(note.json())).put("preferences", JSONObject())
            .toString().toByteArray(Charsets.UTF_8)
        val nonce = ByteArray(12) { (it + 1).toByte() }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(128, nonce))
        cipher.updateAAD(magic)
        val legacyFile = magic + nonce + cipher.doFinal(plain)

        val snapshot = BackupArchive.decrypt(legacyFile, legacyKey)
        assertEquals(listOf(note), snapshot.entries)
        assertEquals(123L, snapshot.createdAt)
        assertEquals(listOf(note), BackupArchive.decrypt(legacyFile, currentKey).entries)
    }
}

package dev.sudharsana.babbleflow

import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer

class BackupVaultTest {
    private val vault = BackupVault.create()
    private val password = "correct horse battery staple".toCharArray()
    @After fun close() = vault.close()

    private fun refused(block: () -> Unit): IllegalArgumentException {
        try { block() } catch (e: IllegalArgumentException) { return e }
        fail("should have been refused"); throw AssertionError()
    }
    private fun keyFile(random: java.security.SecureRandom = java.security.SecureRandom()) = vault.createKeyFile(password, random)

    @Test fun `a key file opens with the password and holds nothing else`() {
        val file = keyFile()
        assertEquals(112, file.size)
        assertEquals("GDBKKEY1", String(file, 0, 8, Charsets.US_ASCII))
        assertArrayEquals(vault.keyId, file.copyOfRange(9, 25))
        BackupVault.openKeyFile(password, file, expectedKeyId = vault.keyId).use { opened ->
            assertArrayEquals(vault.keyId, opened.keyId)
            val master = opened.exportMasterKey()
            assertArrayEquals(vault.exportMasterKey(), master)
            // Neither the master key nor the password appears in the file in the clear.
            val text = String(file, Charsets.ISO_8859_1)
            assertFalse(text.contains(String(master, Charsets.ISO_8859_1)))
            assertFalse(text.contains(String(password)))
            assertEquals("the key file is only header, nonce and the sealed key: no separate check value", 52 + 12 + 32 + 16, file.size)
        }
    }
    @Test fun `each key file has a new salt and nonce`() {
        val a = keyFile(); val b = keyFile()
        assertFalse(a.contentEquals(b))
        assertFalse(a.copyOfRange(36, 52).contentEquals(b.copyOfRange(36, 52)))
    }
    @Test fun `a wrong password is refused with a message that repeats nothing secret`() {
        val file = keyFile()
        val wrong = "correct horse battery stapl3".toCharArray()
        val error = refused { BackupVault.openKeyFile(wrong, file) }
        assertEquals("Wrong backup password or damaged key file", error.message)
        assertFalse(error.message.orEmpty().contains(String(wrong)))
        assertNull(error.cause)
    }
    @Test fun `a changed trailing or truncated key file is refused`() {
        val file = keyFile()
        // One position per field: magic, version, key id, kdf id, set id, memory, passes, lanes, salt, nonce, sealed key, tag.
        for (at in listOf(0, 8, 9, 24, 25, 26, 28, 33, 34, 35, 36, 51, 52, 63, 64, 95, 96, 111)) {
            val copy = file.copyOf().also { it[at] = (it[at].toInt() xor 1).toByte() }
            refused { BackupVault.openKeyFile(password, copy) }
        }
        refused { BackupVault.openKeyFile(password, file + byteArrayOf(0)) }
        refused { BackupVault.openKeyFile(password, file.copyOf(111)) }
        refused { BackupVault.openKeyFile(password, ByteArray(0)) }
    }
    @Test fun `a planted key file asking for huge parameters is refused before any work`() {
        val file = keyFile()
        fun withHeader(edit: (ByteBuffer) -> Unit) = file.copyOf().also { edit(ByteBuffer.wrap(it)) }
        val huge = listOf(
            withHeader { it.putInt(27, Int.MAX_VALUE) },          // 2 TiB of memory
            withHeader { it.putInt(31, 1_000_000_000) },          // a billion passes
            withHeader { it.put(35, 255.toByte()) },              // 255 lanes
            withHeader { it.put(26, 9) },                         // an unknown parameter set
            withHeader { it.put(25, 2) },                         // an unknown KDF
            withHeader { it.putInt(27, 65_536 * 2) },             // a set that is not on the list
        )
        for (planted in huge) {
            // CPU time of this thread after one untimed refusal: the gate asks "did it run Argon2id (seconds of CPU)", not "was the runner busy".
            val (error, ms) = cpuMillisOf { refused { BackupVault.openKeyFile(password, planted) } }
            assertTrue(error.message, error.message == "Unsupported key derivation")
            assertTrue("refused before any Argon2id, took $ms ms of CPU", ms < 200)
        }
    }
    @Test fun `a key file from another key id is refused`() {
        val other = BackupVault.create()
        val otherFile = other.createKeyFile(password)
        refused { BackupVault.openKeyFile(password, otherFile, expectedKeyId = vault.keyId) }
        assertArrayEquals(other.keyId, BackupVault.keyFileKeyId(otherFile))
        // The key id in the header cannot be swapped for another: it is part of the AAD and is checked against the unwrapped key.
        val file = keyFile()
        val swapped = file.copyOf().also { System.arraycopy(otherFile, 9, it, 9, 16) }
        refused { BackupVault.openKeyFile(password, swapped) }
        other.close()
    }
    @Test fun `a new password keeps the same master key and every sealed blob readable`() {
        val sealed = vault.sealSmall(GoogleBackupFormat.COMPONENT_SETTINGS, "B-1", "hello".toByteArray())
        val rewrapped = vault.createKeyFile("another long password!".toCharArray())
        BackupVault.openKeyFile("another long password!".toCharArray(), rewrapped, vault.keyId).use {
            assertEquals("hello", String(it.openSmall(GoogleBackupFormat.COMPONENT_SETTINGS, "B-1", sealed)))
        }
        refused { BackupVault.openKeyFile(password, rewrapped) }
    }
    @Test fun `a phone can rebuild the vault from the unwrapped master key`() {
        val master = vault.exportMasterKey()
        BackupVault.fromMasterKey(master).use { assertArrayEquals(vault.keyId, it.keyId) }
        master.fill(0)
        refused { BackupVault.fromMasterKey(ByteArray(31)) }
    }
    @Test fun `subkeys differ and blob names are keyed per device component and content`() {
        val names = setOf(
            vault.blobName("dev1", 3, "rec1"), vault.blobName("dev2", 3, "rec1"), vault.blobName("dev1", 4, "rec1"), vault.blobName("dev1", 3, "rec2"),
            vault.blobName("dev", 3, "1rec1"), vault.blobName("dev1", 3, "rec1x"),
        )
        assertEquals(6, names.size)
        assertEquals(vault.blobName("dev1", 3, "rec1"), vault.blobName("dev1", 3, "rec1"))
        assertTrue(names.all { it.length == 32 && it.all { c -> c in "0123456789abcdef" } })
        BackupVault.create().use { assertNotEquals(vault.blobName("dev1", 3, "rec1"), it.blobName("dev1", 3, "rec1")) }
    }
    @Test fun `small blobs and manifests are padded to 16 KiB multiples and bound to their name`() {
        for (size in listOf(0, 1, 100, 16_380, 16_381, 20_000)) {
            val plain = ByteArray(size) { 'x'.code.toByte() }
            val sealed = vault.sealManifest("M-1", plain)
            val padded = (size + 4 + 16_383) / 16_384 * 16_384
            assertEquals("size $size", SealedStream.sealedSize(padded.toLong()).toInt(), sealed.size)
            assertArrayEquals(plain, vault.openManifest("M-1", sealed))
            refused { vault.openManifest("M-2", sealed) }
        }
        assertEquals(vault.sealManifest("M-1", ByteArray(5)).size, vault.sealManifest("M-1", ByteArray(500)).size)
        refused { vault.sealManifest("M-1", ByteArray(GoogleBackupFormat.MAX_MANIFEST_BYTES + 1)) }
        assertArrayEquals(ByteArray(GoogleBackupFormat.MAX_MANIFEST_BYTES), vault.openManifest("M-big", vault.sealManifest("M-big", ByteArray(GoogleBackupFormat.MAX_MANIFEST_BYTES))))
    }
    @Test fun `small blobs share one size bound between seal and open`() {
        val big = ByteArray(2 * 1024 * 1024) { 3 }
        refused { vault.sealSmall(GoogleBackupFormat.COMPONENT_NOTES, "B-n", big) }
        val sealed = vault.sealSmall(GoogleBackupFormat.COMPONENT_NOTES, "B-n", big, maxPlainBytes = BackupArchive.MAX_BYTES)
        refused { vault.openSmall(GoogleBackupFormat.COMPONENT_NOTES, "B-n", sealed) }
        assertArrayEquals(big, vault.openSmall(GoogleBackupFormat.COMPONENT_NOTES, "B-n", sealed, maxPlainBytes = BackupArchive.MAX_BYTES))
        refused { vault.openSmall(GoogleBackupFormat.COMPONENT_NOTES, "B-n", sealed, maxPlainBytes = big.size - 1) }
        refused { vault.sealSmall(GoogleBackupFormat.COMPONENT_NOTES, "B-n", ByteArray(BackupArchive.MAX_BYTES + 1), maxPlainBytes = BackupArchive.MAX_BYTES) }
    }
    @Test fun `padding must be exact`() {
        val padded = BackupVault.pad("abc".toByteArray())
        assertEquals(16_384, padded.size)
        assertEquals("abc", String(BackupVault.unpad(padded, 100)))
        refused { BackupVault.unpad(padded.copyOf().also { it[100] = 1 }, 100) }
        refused { BackupVault.unpad(padded.copyOf(16_000), 100) }
        refused { BackupVault.unpad(ByteBuffer.allocate(16_384).putInt(20_000).array(), 100_000) }
        refused { BackupVault.unpad(padded, 2) }
    }
    @Test fun `a closed vault refuses every operation and a manifest cannot be opened by a blob key`() {
        val sealed = vault.sealManifest("M-1", "{}".toByteArray())
        val closed = BackupVault.create().also { it.close() }
        for (op in listOf<() -> Unit>({ closed.exportMasterKey() }, { closed.createKeyFile(password) }, { closed.blobName("a", 1, "b") },
            { closed.sealManifest("M", ByteArray(1)) }, { closed.openManifest("M-1", sealed) })) {
            try { op(); fail() } catch (_: IllegalStateException) { }
        }
    }
}

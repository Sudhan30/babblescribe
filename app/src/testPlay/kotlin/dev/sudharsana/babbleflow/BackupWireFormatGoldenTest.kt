package dev.sudharsana.babbleflow

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * The wire format, frozen from an independent implementation (Python and OpenSSL, written from the ADR, not from this
 * code). A change here means blobs, manifests and blob names made by this version no longer match the ones already in
 * a user's Google account.
 */
class BackupWireFormatGoldenTest {
    /** A random source that returns one fixed byte, so a salt is known. */
    private class Fixed(private val value: Int) : SecureRandom() {
        override fun nextBytes(bytes: ByteArray) = bytes.fill(value.toByte())
    }
    private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).toHex()
    private val vault = BackupVault.fromMasterKey(ByteArray(32) { it.toByte() })

    @Test fun `key id and blob name`() {
        assertEquals("1435ca00d4185ba3e5bd2b47b33fd25d", vault.keyId.toHex())
        assertEquals("5c0e69ed601ff1fa40da5cc93a129ee8", vault.blobName("dev1", 3, "rec1"))
    }
    @Test fun `a blob of 2 MiB plus 777 bytes`() {
        val plain = ByteArray(2 * 1024 * 1024 + 777) { (it * 31 + 7).toByte() }
        val salt = ByteArray(32) { (0x40 + it).toByte() }
        val token = ResumeToken(salt, MessageDigest.getInstance("SHA-256").digest(plain), plain.size.toLong(), 3, "B-test")
        val out = ByteArrayOutputStream()
        vault.sealBlob(3, "B-test", plain, out, token)
        assertEquals("402f11b3587fb05748dab736e1444c5bc6390760c1438da0feb928ce0e03ee28", sha256(out.toByteArray()))
        assertEquals(SealedStream.sealedSize(plain.size.toLong()).toInt(), out.size())
    }
    @Test fun `a manifest under a fixed salt`() {
        val sealed = vault.sealManifest("M-1", "{\"v\":1}".toByteArray(), Fixed(0x55))
        assertEquals("GDBKMAN1", String(sealed, 0, 8, Charsets.US_ASCII))
        assertArrayEquals(ByteArray(32) { 0x55 }, sealed.copyOfRange(26, 58))
        assertEquals("2a273404d5ecfbecbd45b5ce47b506beb3f984e2066f5995603d52e0e9cbb687", sha256(sealed))
        assertEquals(58 + 16384 + 16, sealed.size)
    }
}

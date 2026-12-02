package dev.sudharsana.babbleflow

import org.junit.Assert.*
import org.junit.Test

private fun hex(text: String) = text.replace(" ", "").chunked(2).map { it.toInt(16).toByte() }.toByteArray()

/** Published test vectors: HKDF-SHA256 (RFC 5869 appendix A) and Argon2id (RFC 9106 section 5.3). */
class BackupCryptoVectorsTest {
    private fun bytes(from: Int, to: Int) = ByteArray(to - from + 1) { (from + it).toByte() }

    @Test fun `HKDF test case 1 basic`() {
        val okm = Hkdf.derive(ByteArray(22) { 0x0b }, bytes(0, 12), bytes(0xf0, 0xf9), 42)
        assertEquals("3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865", okm.toHex())
        assertEquals("077709362c2e32df0ddc3f0dc47bba6390b6c73bb50f9c3122ec844ad7c2b3e5",
            Hkdf.extract(bytes(0, 12), ByteArray(22) { 0x0b }).toHex())
    }
    @Test fun `HKDF test case 2 longer inputs`() {
        val okm = Hkdf.derive(bytes(0x00, 0x4f), bytes(0x60, 0xaf), bytes(0xb0, 0xff), 82)
        assertEquals("b11e398dc80327a1c8e7f78c596a49344f012eda2d4efad8a050cc4c19afa97c59045a99cac7827271cb41c65e590e09da3275600c2f09b8367793a9aca3db71cc30c58179ec3e87c14c01d5c1f3434f1d87", okm.toHex())
    }
    @Test fun `HKDF test case 3 empty salt and info`() {
        val okm = Hkdf.derive(ByteArray(22) { 0x0b }, ByteArray(0), ByteArray(0), 42)
        assertEquals("8da4e775a563c18f715f802a063c5a31b8a11f5c5ee1879ec3454e5f3c738d2d9d201395faa4b61a96c8", okm.toHex())
    }
    @Test fun `Argon2id matches the RFC 9106 vector`() {
        val tag = BackupPassword.argon2id(ByteArray(32) { 0x01 }, ByteArray(16) { 0x02 }, memoryKiB = 32, passes = 3, parallelism = 4,
            outputBytes = 32, secret = ByteArray(8) { 0x03 }, additional = ByteArray(12) { 0x04 })
        assertEquals("0d640df58d78766c08c037a34a8b53c9d01ef0452d75b65eb52520e96b01e659", tag.toHex())
    }
}

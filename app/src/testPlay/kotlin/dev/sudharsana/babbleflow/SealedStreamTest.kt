package dev.sudharsana.babbleflow

import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.Random

class SealedStreamTest {
    private val vault = BackupVault.create()
    private val salt = ByteArray(32) { it.toByte() }
    private val chunk = GoogleBackupFormat.CHUNK_BYTES
    private val tag = GoogleBackupFormat.TAG_BYTES
    private val audio = GoogleBackupFormat.COMPONENT_RECORDING_AUDIO
    @After fun close() = vault.close()

    private fun data(size: Int, seed: Long = 7) = ByteArray(size).also { Random(seed).nextBytes(it) }
    private fun tokenFor(plain: ByteArray, withSalt: ByteArray = salt, name: String = "B-name", component: Int = audio) =
        ResumeToken(withSalt, java.security.MessageDigest.getInstance("SHA-256").digest(plain), plain.size.toLong(), component, name)
    private fun seal(plain: ByteArray, name: String = "B-name", fromOffset: Long = 0, withVault: BackupVault = vault, component: Int = audio,
                     token: ResumeToken = tokenFor(plain, name = name, component = component)): ByteArray {
        val out = ByteArrayOutputStream()
        withVault.sealBlob(component, name, plain, out, token, fromOffset)
        return out.toByteArray()
    }
    private fun open(sealed: ByteArray, name: String = "B-name", withVault: BackupVault = vault, component: Int = audio): ByteArray {
        val out = ByteArrayOutputStream()
        withVault.openBlob(component, name, ByteArrayInputStream(sealed), out)
        return out.toByteArray()
    }
    private fun assertRefused(message: String, block: () -> Unit) {
        try { block(); fail("$message: should have been refused") } catch (e: IllegalArgumentException) { /* expected */ }
    }

    @Test fun `blobs of every boundary size round trip and have the computed size`() {
        for (size in listOf(0, 1, 100, chunk - 1, chunk, chunk + 1, 2 * chunk, 2 * chunk + 17, 3 * chunk - 1)) {
            val plain = data(size)
            val sealed = seal(plain)
            assertEquals("size $size", SealedStream.sealedSize(size.toLong()), sealed.size.toLong())
            assertArrayEquals("size $size", plain, open(sealed))
        }
        assertEquals((58 + tag).toLong(), SealedStream.sealedSize(0))
        assertEquals((58 + chunk + tag).toLong(), SealedStream.sealedSize(chunk.toLong()))
        assertEquals((58 + chunk + 1 + 2 * tag).toLong(), SealedStream.sealedSize(chunk + 1L))
    }
    @Test fun `ciphertext is deterministic for one key salt and plaintext and differs with the salt or the name`() {
        val plain = data(chunk + 5)
        assertArrayEquals(seal(plain), seal(plain))
        val other = seal(plain, token = tokenFor(plain, ByteArray(32) { 9 }))
        assertFalse(seal(plain).contentEquals(other))
        assertFalse(seal(plain).contentEquals(seal(plain, name = "B-other")))
        // The same name under another salt: the headers differ only in the salt, and the bodies share nothing but chance.
        val a = seal(plain)
        assertFalse(a.copyOfRange(58, a.size).contentEquals(other.copyOfRange(58, other.size)))
        val body = a.size - 58
        val same = (0 until body).count { a[58 + it] == other[58 + it] }
        assertTrue("$same of $body body bytes equal", same < body / 100)
        assertArrayEquals(a.copyOfRange(0, 26), other.copyOfRange(0, 26))
        assertFalse(a.copyOfRange(26, 58).contentEquals(other.copyOfRange(26, 58)))
        // planBlob picks a fresh random salt each time.
        assertFalse(vault.planBlob(audio, "n", ByteArrayInputStream(plain)).salt.contentEquals(vault.planBlob(audio, "n", ByteArrayInputStream(plain)).salt))
    }
    @Test fun `two identical full chunks seal to different ciphertext`() {
        val zeros = ByteArray(3 * chunk)
        val sealed = seal(zeros)
        val first = sealed.copyOfRange(58, 58 + chunk + tag)
        val second = sealed.copyOfRange(58 + chunk + tag, 58 + 2 * (chunk + tag))
        val third = sealed.copyOfRange(58 + 2 * (chunk + tag), sealed.size)
        assertFalse(first.contentEquals(second)); assertFalse(second.contentEquals(third)); assertFalse(first.copyOf(chunk).contentEquals(second.copyOf(chunk)))
    }
    @Test fun `a resume with changed plaintext is refused before a byte is written`() {
        val plain = data(chunk + 50)
        val token = tokenFor(plain)
        val changed = plain.copyOf().also { it[chunk + 10] = (it[chunk + 10].toInt() xor 1).toByte() }
        val written = ByteArrayOutputStream()
        assertRefused("same size, one byte changed") { vault.sealBlob(audio, "B-name", changed, written, token, fromOffset = 100) }
        assertRefused("longer") { vault.sealBlob(audio, "B-name", plain + byteArrayOf(0), written, token) }
        assertRefused("shorter") { vault.sealBlob(audio, "B-name", plain.copyOf(plain.size - 1), written, token) }
        assertRefused("empty") { vault.sealBlob(audio, "B-name", ByteArray(0), written, token) }
        assertEquals("nothing was emitted", 0, written.size())
        // The right plaintext resumes.
        val out = ByteArrayOutputStream()
        vault.sealBlob(audio, "B-name", plain, out, token, fromOffset = 100)
        assertArrayEquals(seal(plain).copyOfRange(100, seal(plain).size), out.toByteArray())
    }
    @Test fun `a token is bound to its blob name and component`() {
        val plain = data(1000)
        val token = tokenFor(plain)
        val out = ByteArrayOutputStream()
        assertRefused("another name") { vault.sealBlob(audio, "B-other", plain, out, token) }
        assertRefused("another component") { vault.sealBlob(GoogleBackupFormat.COMPONENT_NOTES, "B-name", plain, out, token) }
        assertEquals(0, out.size())
        vault.sealBlob(audio, "B-name", plain, out, token)
        assertTrue(out.size() > 0)
        // planBlob records the pair it was given.
        val planned = vault.planBlob(GoogleBackupFormat.COMPONENT_NOTES, "B-notes", ByteArrayInputStream(plain))
        assertEquals(GoogleBackupFormat.COMPONENT_NOTES, planned.component); assertEquals("B-notes", planned.name)
        assertRefused("planned for notes, sealed as audio") { vault.sealBlob(audio, "B-notes", plain, ByteArrayOutputStream(), planned) }
    }
    @Test fun `a chunk changed after the check is never sealed and nothing after it is written`() {
        val plain = data(3 * chunk + 10)
        val token = tokenFor(plain)
        fun attempt(changeAt: Int): Int {
            var opened = 0
            val out = ByteArrayOutputStream()
            try {
                vault.sealBlob(audio, "B-name", { opened++; ByteArrayInputStream(if (opened == 1) plain else plain.copyOf().also { it[changeAt] = (it[changeAt].toInt() xor 1).toByte() }) }, out, token)
                fail("a changed chunk must stop the seal")
            } catch (_: IllegalStateException) { }
            return out.size()
        }
        val whole = seal(plain)
        val sealedChunk = chunk + tag
        assertEquals("changed in chunk 0: only the header is out", 58, attempt(5))
        assertEquals("changed in chunk 1: the header and chunk 0 only", 58 + sealedChunk, attempt(chunk + 5))
        assertEquals("changed in chunk 2", 58 + 2 * sealedChunk, attempt(2 * chunk + 5))
        assertEquals("changed in the short last chunk", 58 + 3 * sealedChunk, attempt(3 * chunk + 5))
        // What was written is a true prefix of the real stream.
        var opened = 0
        val out = ByteArrayOutputStream()
        try { vault.sealBlob(audio, "B-name", { opened++; ByteArrayInputStream(if (opened == 1) plain else plain.copyOf().also { it[chunk + 1] = 9 }) }, out, token) } catch (_: IllegalStateException) { }
        assertArrayEquals(whole.copyOf(out.size()), out.toByteArray())
    }
    @Test fun `a source that grows or shrinks after the check never gets a chunk sealed with another final flag or length`() {
        val sealedChunk = chunk + tag
        // planned plaintext -> what the second read returns -> chunks that may already be out (the first differing chunk is index `safe`)
        class Case(val name: String, val planned: ByteArray, val actual: ByteArray, val safeChunks: Int)
        val full = data(2 * chunk)
        val short = data(2 * chunk + 10)
        val cases = listOf(
            Case("grows by one byte after a full last chunk", full, full + byteArrayOf(1), 1),
            Case("shrinks to a chunk boundary", short, short.copyOf(2 * chunk), 1),
            Case("grows with a short last chunk", short, short + byteArrayOf(1), 2),
            Case("shrinks a short last chunk", short, short.copyOf(2 * chunk + 9), 2),
            Case("grows from empty", ByteArray(0), byteArrayOf(1), 0),
            Case("shrinks to empty", full, ByteArray(0), 0),
            Case("grows past one full chunk", data(chunk), data(chunk) + byteArrayOf(1), 0),
        )
        for (case in cases) {
            val token = tokenFor(case.planned)
            val planned = seal(case.planned)
            var opened = 0
            val out = ByteArrayOutputStream()
            try {
                vault.sealBlob(audio, "B-name", { opened++; ByteArrayInputStream(if (opened == 1) case.planned else case.actual) }, out, token)
                fail("${case.name}: must be refused")
            } catch (_: IllegalStateException) { }
            assertEquals(case.name, 58 + case.safeChunks * sealedChunk, out.size())
            assertArrayEquals("${case.name}: a true prefix of the planned stream", planned.copyOf(out.size()), out.toByteArray())
        }
    }
    @Test fun `a source that changes between the check and the seal is caught`() {
        val plain = data(2 * chunk)
        val token = tokenFor(plain)
        var opened = 0
        val error = try {
            vault.sealBlob(audio, "B-name", { opened++; ByteArrayInputStream(if (opened == 1) plain else plain.copyOf().also { it[5] = 1 }) }, ByteArrayOutputStream(), token)
            null
        } catch (e: IllegalStateException) { e }
        assertNotNull("the change is reported", error)
    }
    @Test fun `a token needs a full salt and hash`() {
        assertRefused("salt") { ResumeToken(ByteArray(31), ByteArray(32), 0, audio, "n") }
        assertRefused("hash") { ResumeToken(ByteArray(32), ByteArray(31), 0, audio, "n") }
        assertRefused("size") { ResumeToken(ByteArray(32), ByteArray(32), -1, audio, "n") }
        assertRefused("component") { ResumeToken(ByteArray(32), ByteArray(32), 0, 0, "n") }
        assertRefused("name") { ResumeToken(ByteArray(32), ByteArray(32), 0, audio, "") }
    }
    @Test fun `resuming at any offset equals the tail of a single pass`() {
        val plain = data(2 * chunk + 12_345)
        val whole = seal(plain)
        val chunkSize = chunk + tag
        val offsets = listOf(0L, 1L, 57L, 58L, 59L, 58L + chunkSize - 1, 58L + chunkSize, 58L + chunkSize + 1, 8L * 1024 * 1024 / 4,
            58L + 2 * chunkSize, whole.size - 1L, whole.size.toLong())
        for (offset in offsets.filter { it <= whole.size }) {
            assertArrayEquals("offset $offset", whole.copyOfRange(offset.toInt(), whole.size), seal(plain, fromOffset = offset))
        }
        // An upload resumed in pieces assembles to the same bytes.
        val assembled = ByteArrayOutputStream()
        var at = 0L
        for (piece in listOf(100L, 70_000L, 1_000_003L)) {
            assembled.write(seal(plain, fromOffset = at), 0, piece.toInt()); at += piece
        }
        assembled.write(seal(plain, fromOffset = at))
        assertArrayEquals(whole, assembled.toByteArray())
    }
    @Test fun `a flipped byte anywhere is refused`() {
        val plain = data(chunk + 10)
        val sealed = seal(plain)
        val positions = listOf(0, 7, 8, 9, 24, 25, 26, 57, 58, 100, 58 + chunk, 58 + chunk + tag - 1, 58 + chunk + tag, sealed.size - 1)
        for (at in positions) {
            val copy = sealed.copyOf().also { it[at] = (it[at].toInt() xor 1).toByte() }
            assertRefused("flip $at") { open(copy) }
        }
    }
    @Test fun `reordered chunks are refused`() {
        val sealed = seal(data(3 * chunk))
        val size = chunk + tag
        val swapped = sealed.copyOf()
        System.arraycopy(sealed, 58 + size, swapped, 58, size)
        System.arraycopy(sealed, 58, swapped, 58 + size, size)
        assertRefused("swap") { open(swapped) }
        val duplicated = sealed.copyOfRange(0, 58 + size) + sealed.copyOfRange(58, sealed.size)
        assertRefused("repeat") { open(duplicated) }
    }
    @Test fun `truncation is refused at a chunk boundary inside a chunk and inside the header`() {
        val sealed = seal(data(2 * chunk + 3))
        val size = chunk + tag
        for (length in listOf(0, 10, 57, 58, 59, 58 + size - 1, 58 + size, 58 + size + 1, 58 + 2 * size, sealed.size - 1)) {
            assertRefused("cut at $length") { open(sealed.copyOf(length)) }
        }
        // Even a stream that ends exactly after a full chunk (the next chunk is gone) fails: the cut chunk lacks the final flag.
        assertRefused("final chunk gone") { open(seal(data(2 * chunk)).copyOf(58 + size)) }
    }
    @Test fun `a missing final chunk and extra trailing bytes are refused`() {
        val plain = data(chunk)
        val sealed = seal(plain)
        assertRefused("one byte extra") { open(sealed + byteArrayOf(0)) }
        assertRefused("sixteen bytes extra") { open(sealed + ByteArray(16)) }
        assertRefused("a whole chunk extra") { open(sealed + sealed.copyOfRange(58, sealed.size)) }
        // A non-final chunk sealed as the whole stream: its first chunk is not flagged final.
        val long = seal(data(2 * chunk))
        assertRefused("no final") { open(long.copyOf(58 + chunk + tag)) }
    }
    @Test fun `a blob does not open under another name component key or vault`() {
        val sealed = seal(data(5_000))
        assertRefused("another name") { open(sealed, name = "B-other") }
        assertRefused("another component") { open(sealed, component = GoogleBackupFormat.COMPONENT_NOTES) }
        BackupVault.create().use { stranger -> assertRefused("another key id") { open(sealed, withVault = stranger) } }
        // Swapping chunks between two blobs of equal length also fails.
        val a = seal(data(2 * chunk, seed = 1), name = "A")
        val b = seal(data(2 * chunk, seed = 2), name = "B")
        val size = chunk + tag
        val mixed = a.copyOf().also { System.arraycopy(b, 58 + size, it, 58 + size, size) }
        assertRefused("blob from another name") { open(mixed, name = "A") }
    }
    @Test fun `the header names the magic version and component and a manifest cannot pass for a blob`() {
        val sealed = seal(data(10))
        assertEquals("GDBKBLB1", String(sealed, 0, 8, Charsets.US_ASCII))
        assertEquals(1, sealed[8].toInt())
        assertArrayEquals(vault.keyId, sealed.copyOfRange(9, 25))
        assertEquals(audio, sealed[25].toInt())
        assertArrayEquals(salt, sealed.copyOfRange(26, 58))
        val manifest = vault.sealManifest("M-1", "{}".toByteArray())
        assertEquals("GDBKMAN1", String(manifest, 0, 8, Charsets.US_ASCII))
        assertRefused("manifest as blob") { open(manifest, name = "M-1", component = 0) }
        assertRefused("blob as manifest") { vault.openManifest("B-name", sealed) }
    }
    @Test fun `the plaintext limit and the chunk limit hold`() {
        val sealed = seal(data(2 * chunk))
        assertRefused("limit") { vault.openBlob(audio, "B-name", ByteArrayInputStream(sealed), ByteArrayOutputStream(), maxPlainBytes = 2L * chunk - 1) }
        assertEquals(2L * chunk, ByteArrayOutputStream().also { vault.openBlob(audio, "B-name", ByteArrayInputStream(sealed), it, maxPlainBytes = 2L * chunk) }.size().toLong())
        assertRefused("too large size") { SealedStream.sealedSize(chunk.toLong() * GoogleBackupFormat.MAX_CHUNKS + 1) }
        assertEquals(58L + chunk.toLong() * GoogleBackupFormat.MAX_CHUNKS + GoogleBackupFormat.MAX_CHUNKS.toLong() * tag,
            SealedStream.sealedSize(chunk.toLong() * GoogleBackupFormat.MAX_CHUNKS))
        val keyed = SealedStream.Keyed(GoogleBackupFormat.BLOB_MAGIC, vault.keyId, audio, "n", ByteArray(32), salt)
        keyed.sealChunk(GoogleBackupFormat.MAX_CHUNKS - 1, ByteArray(1), 1, true)
        assertRefused("chunk 16384") { keyed.sealChunk(GoogleBackupFormat.MAX_CHUNKS, ByteArray(1), 1, true) }
        assertRefused("short non-final") { keyed.sealChunk(0, ByteArray(1), 1, false) }
    }
    @Test fun `a closed vault refuses work`() {
        val closed = BackupVault.create().also { it.close() }
        try { closed.sealBlob(audio, "n", ByteArray(1), ByteArrayOutputStream(), tokenFor(ByteArray(1), name = "n")); fail() } catch (_: IllegalStateException) { }
    }
}

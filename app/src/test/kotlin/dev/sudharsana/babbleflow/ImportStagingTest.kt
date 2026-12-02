package dev.sudharsana.babbleflow

import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.Random
import java.util.UUID
import javax.crypto.KeyGenerator
import javax.crypto.Mac
import javax.crypto.SecretKey

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ImportStagingTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val dir = File(context.cacheDir, "import-staging-test-${UUID.randomUUID()}")
    private val aes: SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private val hmacKey: SecretKey = KeyGenerator.getInstance("HmacSHA256").generateKey()
    private val roomy = { Long.MAX_VALUE / 2 }

    @After fun cleanUp() { dir.deleteRecursively() }

    private fun staging(free: () -> Long = roomy, max: Long = ImportStaging.MAX_BYTES) =
        ImportStaging(dir, AesHistoryCipher { aes }, { hmacKey }, free, max)
    private fun bytes(n: Int, seed: Long = 1) = ByteArray(n).also { Random(seed).nextBytes(it) }
    private fun readAll(source: StagedSource): ByteArray {
        val out = ByteArray(source.size.toInt()); var at = 0
        while (at < out.size) { val n = source.readAt(at.toLong(), out, at, out.size - at); if (n <= 0) break; at += n }
        return out
    }
    private fun hmac(data: ByteArray) = ImportStaging.hex(Mac.getInstance("HmacSHA256").apply { init(hmacKey) }.doFinal(data))

    @Test fun `bytes survive staging across segment boundaries`() {
        val s = staging()
        for ((i, n) in listOf(0, 1, ImportStaging.SEGMENT - 1, ImportStaging.SEGMENT, ImportStaging.SEGMENT + 1, 2 * ImportStaging.SEGMENT, 2 * ImportStaging.SEGMENT + 12_345).withIndex()) {
            val data = bytes(n, i.toLong()); val id = "job-$i"
            val result = s.write(id, ByteArrayInputStream(data))
            assertTrue("size $n", result is StageResult.Staged)
            assertEquals(n.toLong(), (result as StageResult.Staged).bytes)
            s.open(id).use { src -> assertEquals(n.toLong(), src.size); assertArrayEquals("size $n", data, readAll(src)) }
        }
    }

    @Test fun `the staged file on disk is sealed, never plain`() {
        val marker = "RIFF-PLAIN-MARKER-0123456789".toByteArray()
        val data = ByteArray(300_000) { marker[it % marker.size] }
        staging().write("sealed", ByteArrayInputStream(data))
        val onDisk = File(dir, "sealed.bin").readBytes()
        assertEquals("one segment: plain size plus IV and tag", data.size + ImportStaging.SEAL_OVERHEAD, onDisk.size)
        assertFalse("no run of the plain marker is on disk", String(onDisk, Charsets.ISO_8859_1).contains(String(marker, Charsets.ISO_8859_1)))
        assertFalse("not in a cache folder", File(context.cacheDir, "sealed.bin").exists())
    }

    @Test fun `the same Keystore cipher class seals it as recordings`() {
        // A recording store and staging given one cipher can read each other's sealed bytes only if the scheme is shared: here the cipher decrypts a segment with the staging's AAD.
        val data = bytes(1000)
        staging().write("same", ByteArrayInputStream(data))
        val sealed = File(dir, "same.bin").readBytes()
        val plain = AesHistoryCipher { aes }.decrypt(sealed, ImportStaging.aad("same", 0, true))
        assertArrayEquals(data, plain)
    }

    @Test fun `the hash is a keyed HMAC of the bytes`() {
        val data = bytes(1_500_000, 7)
        val a = staging().write("h1", ByteArrayInputStream(data)) as StageResult.Staged
        val b = staging().write("h2", ByteArrayInputStream(data)) as StageResult.Staged
        assertEquals(hmac(data), a.hash)
        assertEquals("same bytes, same hash", a.hash, b.hash)
        val other = KeyGenerator.getInstance("HmacSHA256").generateKey()
        val c = ImportStaging(dir, AesHistoryCipher { aes }, { other }, roomy).write("h3", ByteArrayInputStream(data)) as StageResult.Staged
        assertNotEquals("another key, another hash: the hash is keyed", a.hash, c.hash)
        val d = staging().write("h4", ByteArrayInputStream(bytes(1_500_000, 8))) as StageResult.Staged
        assertNotEquals(a.hash, d.hash)
        assertFalse("the hash is not a plain SHA-256", a.hash == VoiceRecordingStore.sha(data))
    }

    @Test fun `random access reads across segments and past the end`() {
        val data = bytes(ImportStaging.SEGMENT * 2 + 500, 3)
        staging().write("ra", ByteArrayInputStream(data))
        staging().open("ra").use { src ->
            val buf = ByteArray(1000)
            val at = ImportStaging.SEGMENT - 400L
            assertEquals(1000, src.readAt(at, buf, 0, 1000))
            assertArrayEquals(data.copyOfRange(at.toInt(), at.toInt() + 1000), buf)
            assertEquals("short read at the end", 500, src.readAt(src.size - 500, ByteArray(2000), 0, 2000))
            assertEquals(-1, src.readAt(src.size, buf, 0, 10))
            assertEquals(-1, src.readAt(src.size + 99, buf, 0, 10))
            assertThrows(IOException::class.java) { src.readAt(-1, buf, 0, 10) }
        }
    }

    @Test fun `a flipped byte, a cut file, swapped segments and a moved file all fail to read`() {
        val data = bytes(ImportStaging.SEGMENT * 2 + 500, 4)
        val s = staging(); s.write("t", ByteArrayInputStream(data))
        val file = File(dir, "t.bin"); val good = file.readBytes()
        fun readsFully(id: String = "t"): Boolean = runCatching { s.open(id).use { readAll(it) } }.isSuccess
        fun tamper(bytes: ByteArray): Boolean { file.writeBytes(bytes); return readsFully() }
        val frame = ImportStaging.SEGMENT + ImportStaging.SEAL_OVERHEAD
        assertTrue("untouched reads", tamper(good))
        assertFalse("flipped byte", tamper(good.copyOf().also { it[100] = (it[100].toInt() xor 1).toByte() }))
        assertFalse("cut at a segment boundary: the new last segment was sealed as not last", tamper(good.copyOf(2 * frame)))
        assertFalse("cut inside a segment", tamper(good.copyOf(good.size - 3)))
        assertFalse("segments 0 and 1 swapped", tamper(good.copyOf().also { System.arraycopy(good, frame, it, 0, frame); System.arraycopy(good, 0, it, frame, frame) }))
        assertFalse("a segment dropped from the middle", tamper(good.copyOfRange(0, frame) + good.copyOfRange(2 * frame, good.size)))
        assertFalse("a segment repeated", tamper(good + good.copyOfRange(0, frame)))
        file.writeBytes(good)
        File(dir, "moved.bin").writeBytes(good)
        assertFalse("the same bytes under another id", readsFully("moved"))
        File(dir, "tiny.bin").writeBytes(ByteArray(5))
        assertThrows(IllegalArgumentException::class.java) { s.open("tiny") }
    }

    @Test fun `the 200 MB cap is the constant, and a file one byte over it is refused with nothing left`() {
        assertEquals(200L * 1024 * 1024, ImportStaging.MAX_BYTES)
        val cap = ImportStaging.SEGMENT * 2L + 10
        val s = staging(max = cap)
        val ok = s.write("at-cap", ByteArrayInputStream(bytes(cap.toInt())))
        assertTrue("exactly the cap is accepted", ok is StageResult.Staged)
        val over = s.write("over-cap", ByteArrayInputStream(bytes(cap.toInt() + 1)))
        assertSame(StageResult.TooLarge, over)
        assertFalse(File(dir, "over-cap.bin").exists()); assertFalse(File(dir, "over-cap.bin.tmp").exists())
    }

    @Test fun `a stream that never ends is refused at the cap and read no further than one segment past it`() {
        val cap = ImportStaging.SEGMENT * 3L
        var served = 0L
        val endless = object : InputStream() {
            override fun read(): Int { served++; return 7 }
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (served > cap + 8L * ImportStaging.SEGMENT) throw AssertionError("read far past the cap")
                java.util.Arrays.fill(b, off, off + len, 7); served += len; return len
            }
        }
        assertSame(StageResult.TooLarge, staging(max = cap).write("endless", endless))
        assertTrue("read $served", served <= cap + 2L * ImportStaging.SEGMENT)
        assertEquals("nothing left", 0, dir.listFiles().orEmpty().size)
    }

    @Test fun `a declared size over the cap is refused before a byte is read`() {
        val boom = object : InputStream() { override fun read(): Int = throw AssertionError("must not read") }
        assertSame(StageResult.TooLarge, staging(max = 1000).write("declared", boom, declaredBytes = 1001))
    }

    @Test fun `free space is checked first, with the staged size, the decoded estimate and the 256 MB floor`() {
        val staged = 10_000_000L
        val need = ImportStaging.requiredBytes(staged)
        assertEquals(staged + 40 * 1_920_000L + Problems.MIN_FREE_BYTES, need)
        assertEquals("unknown length counts as 40 minutes", need, ImportStaging.requiredBytes(staged, null))
        assertEquals("5 minutes", staged + 5 * 1_920_000L + Problems.MIN_FREE_BYTES, ImportStaging.requiredBytes(staged, 5))
        assertEquals("capped at 40 minutes", need, ImportStaging.requiredBytes(staged, 400))
        val boom = object : InputStream() { override fun read(): Int = throw AssertionError("must not read") }
        assertSame(StageResult.NoSpace, staging({ need - 1 }).write("no-room", boom, declaredBytes = staged))
        val enough = staging({ need }).write("room", ByteArrayInputStream(bytes(1000)), declaredBytes = staged)
        assertTrue("exactly enough is enough", enough is StageResult.Staged)
    }

    @Test fun `an unknown size is checked against free space once it is known`() {
        val data = bytes(1000)
        // Enough for the floor plus the file itself, but not for the decoded copy.
        val tight = Problems.MIN_FREE_BYTES + 1_000_000L
        assertSame(StageResult.NoSpace, staging({ tight }).write("unk", ByteArrayInputStream(data)))
        assertFalse(File(dir, "unk.bin").exists()); assertEquals(0, dir.listFiles().orEmpty().size)
        val enough = ImportStaging.requiredBytes(1000) + 1_000
        assertTrue(staging({ enough }).write("unk2", ByteArrayInputStream(data)) is StageResult.Staged)
    }

    @Test fun `a reader keeps a few segments, so scattered reads decrypt each one once`() {
        var decrypts = 0
        val counting = object : HistoryCipher {
            private val inner = AesHistoryCipher { aes }
            override fun encrypt(bytes: ByteArray, aad: ByteArray) = inner.encrypt(bytes, aad)
            override fun decrypt(bytes: ByteArray, aad: ByteArray): ByteArray { decrypts++; return inner.decrypt(bytes, aad) }
        }
        val data = bytes(ImportStaging.SEGMENT * 3, 9)
        ImportStaging(dir, counting, { hmacKey }, roomy).write("lru", ByteArrayInputStream(data))
        ImportStaging(dir, counting, { hmacKey }, roomy).open("lru").use { src ->
            val b = ByteArray(10)
            repeat(5) { for (seg in listOf(2, 0, 1)) src.readAt(seg * ImportStaging.SEGMENT.toLong() + 5, b, 0, 10) }
            assertEquals(3, decrypts)
        }
    }

    @Test fun `a read whose offset and length overflow is refused`() {
        staging().write("ov", ByteArrayInputStream(bytes(100)))
        staging().open("ov").use { assertThrows(IOException::class.java) { it.readAt(0, ByteArray(10), 5, Int.MAX_VALUE) } }
    }

    @Test fun `the duplicate reference must look like a recording id`() {
        val d = ImportDuplicates(File(dir, "dup.json"))
        for (bad in listOf("../x", "a b", "x".repeat(129))) assertThrows(bad, IllegalArgumentException::class.java) { d.add(hash(1), bad) }
        dir.mkdirs(); File(dir, "dup.json").writeText("""[{"h":"${hash(5)}","r":"../evil"}]""")
        assertEquals(0, d.size())
    }

    @Test fun `space that runs out while copying stops the copy and leaves nothing`() {
        var calls = 0
        val shrinking = { if (++calls <= 2) Problems.MIN_FREE_BYTES + 100L * 1024 * 1024 else Problems.MIN_FREE_BYTES + 10 }
        assertSame(StageResult.NoSpace, staging(shrinking).write("shrink", ByteArrayInputStream(bytes(ImportStaging.SEGMENT * 4))))
        assertEquals(0, dir.listFiles().orEmpty().size)
    }

    @Test fun `a full disk raised as an IO error is no space, and other IO errors go on`() {
        fun failing(message: String) = object : InputStream() { override fun read(): Int = throw IOException(message) }
        assertSame(StageResult.NoSpace, staging().write("enospc", failing("write failed: ENOSPC (No space left on device)")))
        assertThrows(IOException::class.java) { staging().write("other", failing("connection reset")) }
        assertEquals(0, dir.listFiles().orEmpty().size)
    }

    @Test fun `delete removes the file, twice is fine, and ids cannot name paths`() {
        val s = staging(); s.write("gone", ByteArrayInputStream(bytes(10)))
        assertTrue(s.exists("gone")); s.delete("gone"); assertFalse(s.exists("gone")); s.delete("gone")
        for (bad in listOf("../x", "a/b", "", "a.b", "x".repeat(129))) {
            assertThrows(bad, IllegalArgumentException::class.java) { s.delete(bad) }
            assertThrows(bad, IllegalArgumentException::class.java) { s.write(bad, ByteArrayInputStream(ByteArray(1))) }
        }
    }

    @Test fun `an id is never reused and half written files are swept`() {
        val s = staging(); s.write("once", ByteArrayInputStream(bytes(10)))
        assertThrows(IllegalStateException::class.java) { s.write("once", ByteArrayInputStream(bytes(10))) }
        File(dir, "crash.bin.tmp").writeBytes(ByteArray(3))
        s.deleteTemporary()
        assertFalse(File(dir, "crash.bin.tmp").exists()); assertTrue(s.exists("once"))
    }

    // ---- the duplicate list ------------------------------------------------------------------------------------------------------------------

    private fun hash(i: Int) = "%064x".format(i)

    @Test fun `the duplicate list finds a repeat and remembers where it went`() {
        val d = ImportDuplicates(File(dir, "dup.json"))
        assertNull(d.find(hash(1)))
        d.add(hash(1), "rec-1"); d.add(hash(2))
        assertEquals("rec-1", d.find(hash(1))); assertEquals("", d.find(hash(2))); assertNull(d.find(hash(3)))
        assertEquals("it survives a new instance", "rec-1", ImportDuplicates(File(dir, "dup.json")).find(hash(1)))
    }

    @Test fun `the duplicate list keeps the last 200 and drops the oldest`() {
        assertEquals(200, ImportStaging.DUPLICATE_LIMIT)
        val d = ImportDuplicates(File(dir, "dup.json"))
        for (i in 1..205) d.add(hash(i))
        assertEquals(200, d.size())
        for (i in 1..5) assertNull("oldest $i is gone", d.find(hash(i)))
        for (i in 6..205) assertNotNull("kept $i", d.find(hash(i)))
    }

    @Test fun `a repeat moves to the end and is not counted twice`() {
        val d = ImportDuplicates(File(dir, "dup.json"), limit = 3)
        d.add(hash(1)); d.add(hash(2)); d.add(hash(3)); d.add(hash(1)); d.add(hash(4))
        assertEquals(3, d.size()); assertNull(d.find(hash(2))); assertNotNull(d.find(hash(1)))
    }

    @Test fun `the list file holds only hashes and ids, and a damaged file reads as empty`() {
        val file = File(dir, "dup.json"); val d = ImportDuplicates(file)
        d.add(hash(9), "rec-9")
        assertTrue(Regex("""\[\{"h":"[0-9a-f]{64}","r":"rec-9"}]""").matches(file.readText()))
        file.writeText("not json"); assertEquals(0, d.size())
        file.writeText("""[{"h":"zz","r":"x"},{"h":"${hash(5)}","r":"ok"}]"""); assertEquals(1, d.size())
        assertThrows(IllegalArgumentException::class.java) { d.add("short") }
    }
}

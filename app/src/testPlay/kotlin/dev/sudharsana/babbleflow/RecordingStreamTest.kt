package dev.sudharsana.babbleflow

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.security.SecureRandom

/** The streaming half of recording blobs: [SealedStream.sealedInput], [BackupVault.planUpload] and [BackupVault.sealedInput]. */
class RecordingStreamTest {
    private val chunk = GoogleBackupFormat.CHUNK_BYTES
    private val random = SecureRandom()
    private fun data(size: Int, seed: Int = 1) = ByteArray(size) { ((it * 131 + seed * 17 + it / 997) and 0xff).toByte() }
    private fun sealedBytes(vault: BackupVault, component: Int, name: String, plain: ByteArray, token: ResumeToken): ByteArray =
        ByteArrayOutputStream().also { vault.sealBlob(component, name, plain, it, token) }.toByteArray()

    private val sizes = listOf(0, 1, chunk - 1, chunk, chunk + 1, 3 * chunk + 17)

    @Test fun `the streamed sealed input equals the written stream for every size and offset`() {
        val vault = BackupVault.create(random)
        for (size in sizes) {
            val plain = data(size)
            val plan = vault.planUpload(GoogleBackupFormat.COMPONENT_RECORDING_AUDIO, "B-x", ByteArrayInputStream(plain), random)
            val whole = sealedBytes(vault, GoogleBackupFormat.COMPONENT_RECORDING_AUDIO, "B-x", plain, plan.token)
            assertEquals(SealedStream.sealedSize(size.toLong()), whole.size.toLong())
            val offsets = listOf(0L, 1L, SealedStream.HEADER_BYTES - 1L, SealedStream.HEADER_BYTES.toLong(), SealedStream.HEADER_BYTES + 1L,
                whole.size / 2L, whole.size - 1L, whole.size.toLong()).filter { it in 0..whole.size.toLong() }.toSet()
            for (offset in offsets) {
                val streamed = vault.sealedInput(GoogleBackupFormat.COMPONENT_RECORDING_AUDIO, "B-x", { ByteArrayInputStream(plain) }, plan, offset).use { it.readBytes() }
                assertArrayEquals("size $size from $offset", whole.copyOfRange(offset.toInt(), whole.size), streamed)
            }
            // The same through a one byte at a time reader.
            val oneByOne = ByteArrayOutputStream()
            vault.sealedInput(GoogleBackupFormat.COMPONENT_RECORDING_AUDIO, "B-x", { ByteArrayInputStream(plain) }, plan).use { s -> while (true) { val b = s.read(); if (b < 0) break; oneByOne.write(b) } }
            assertArrayEquals(whole, oneByOne.toByteArray())
        }
        vault.close()
    }

    @Test fun `a sealed stream opens with the normal reader and a resumed tail matches`() {
        val vault = BackupVault.create(random)
        val plain = data(2 * chunk + 5)
        val plan = vault.planUpload(GoogleBackupFormat.COMPONENT_RECORDING_DETAILS, "B-y", ByteArrayInputStream(plain), random)
        val whole = vault.sealedInput(GoogleBackupFormat.COMPONENT_RECORDING_DETAILS, "B-y", { ByteArrayInputStream(plain) }, plan).use { it.readBytes() }
        val opened = ByteArrayOutputStream()
        vault.openBlob(GoogleBackupFormat.COMPONENT_RECORDING_DETAILS, "B-y", ByteArrayInputStream(whole), opened)
        assertArrayEquals(plain, opened.toByteArray())
        // A part boundary in the middle of a chunk: the first part, then the rest from there.
        val cut = SealedStream.HEADER_BYTES + chunk / 2
        val tail = vault.sealedInput(GoogleBackupFormat.COMPONENT_RECORDING_DETAILS, "B-y", { ByteArrayInputStream(plain) }, plan, cut.toLong()).use { it.readBytes() }
        assertArrayEquals(whole, whole.copyOf(cut) + tail)
        vault.close()
    }

    @Test fun `a chunk that differs from the plan is never sealed and nothing of it is written`() {
        val vault = BackupVault.create(random)
        val plain = data(4 * chunk)
        val plan = vault.planUpload(GoogleBackupFormat.COMPONENT_RECORDING_AUDIO, "B-z", ByteArrayInputStream(plain), random)
        val changed = plain.copyOf().also { it[2 * chunk + 10] = (it[2 * chunk + 10] + 1).toByte() }
        val out = ByteArrayOutputStream()
        val stream = vault.sealedInput(GoogleBackupFormat.COMPONENT_RECORDING_AUDIO, "B-z", { ByteArrayInputStream(changed) }, plan)
        val failure = try { stream.use { s -> val buffer = ByteArray(8192); while (true) { val n = s.read(buffer); if (n < 0) break; out.write(buffer, 0, n) } }; null } catch (e: IllegalStateException) { e }
        assertNotNull("the third chunk changed", failure)
        // Header and the two good chunks came out; the changed one did not.
        assertTrue(out.size() <= SealedStream.HEADER_BYTES + 2L * (chunk + GoogleBackupFormat.TAG_BYTES))
        assertTrue(out.size() >= SealedStream.HEADER_BYTES + 1L * (chunk + GoogleBackupFormat.TAG_BYTES))
        vault.close()
    }

    @Test fun `a source that grew or shrank is refused even when the common part is identical`() {
        val vault = BackupVault.create(random)
        val plain = data(2 * chunk)
        val plan = vault.planUpload(GoogleBackupFormat.COMPONENT_RECORDING_AUDIO, "B-g", ByteArrayInputStream(plain), random)
        for (other in listOf(plain + byteArrayOf(1), plain.copyOf(2 * chunk - 1), plain.copyOf(chunk), plain + ByteArray(chunk))) {
            assertThrows(IllegalStateException::class.java) {
                vault.sealedInput(GoogleBackupFormat.COMPONENT_RECORDING_AUDIO, "B-g", { ByteArrayInputStream(other) }, plan).use { it.readBytes() }
            }
        }
        vault.close()
    }

    @Test fun `a plan is for one blob and one component and its hashes must fit its size`() {
        val vault = BackupVault.create(random)
        val plain = data(chunk + 3)
        val plan = vault.planUpload(GoogleBackupFormat.COMPONENT_RECORDING_AUDIO, "B-a", ByteArrayInputStream(plain), random)
        assertThrows(IllegalArgumentException::class.java) { vault.sealedInput(GoogleBackupFormat.COMPONENT_RECORDING_AUDIO, "B-other", { ByteArrayInputStream(plain) }, plan) }
        assertThrows(IllegalArgumentException::class.java) { vault.sealedInput(GoogleBackupFormat.COMPONENT_RECORDING_DETAILS, "B-a", { ByteArrayInputStream(plain) }, plan) }
        assertThrows(IllegalArgumentException::class.java) { UploadPlan(plan.token, plan.chunkHashes.copyOf(32)) }
        assertThrows(IllegalArgumentException::class.java) { UploadPlan(plan.token, plan.chunkHashes + ByteArray(32)) }
        assertEquals(2, UploadPlan.chunkCount(chunk + 3L)); assertEquals(1, UploadPlan.chunkCount(0)); assertEquals(1, UploadPlan.chunkCount(chunk.toLong())); assertEquals(1, UploadPlan.chunkCount(1))
        vault.close()
    }

    @Test fun `closing the stream closes the source and the vault key is not needed afterwards`() {
        val vault = BackupVault.create(random)
        val plain = data(10)
        val plan = vault.planUpload(GoogleBackupFormat.COMPONENT_RECORDING_AUDIO, "B-c", ByteArrayInputStream(plain), random)
        var closed = false
        val source = object : InputStream() {
            private val inner = ByteArrayInputStream(plain)
            override fun read() = inner.read()
            override fun read(b: ByteArray, off: Int, len: Int) = inner.read(b, off, len)
            override fun close() { closed = true }
        }
        vault.sealedInput(GoogleBackupFormat.COMPONENT_RECORDING_AUDIO, "B-c", { source }, plan).use { it.read() }
        assertTrue(closed)
        vault.close()
    }

    @Test fun `a source that fails to open leaves nothing behind`() {
        val vault = BackupVault.create(random)
        val plan = vault.planUpload(GoogleBackupFormat.COMPONENT_RECORDING_AUDIO, "B-f", ByteArrayInputStream(data(5)), random)
        assertThrows(java.io.IOException::class.java) { vault.sealedInput(GoogleBackupFormat.COMPONENT_RECORDING_AUDIO, "B-f", { throw java.io.IOException("gone") }, plan) }
        vault.close()
    }

    // --- Frames ---

    private fun encode(frames: List<Pair<String, ByteArray>>) = RecordingFrames.encode(frames.iterator()).use { it.readBytes() }

    @Test fun `frames survive any read and write size, and the audio size formula is exact`() {
        val segments = FakeBackupRecording.pcm(3, 7, 1234) + listOf(ByteArray(0))
        val frames = segments.mapIndexed { i, s -> "audio-$i" to s }
        val bytes = encode(frames.map { it.first to it.second.copyOf() })
        assertEquals(RecordingFrames.audioSize(frames.size, segments.sumOf { it.size / 2L }), bytes.size.toLong())
        for (step in listOf(1, 2, 3, 7, 100, 5000, bytes.size)) {
            val got = mutableListOf<Pair<String, ByteArray>>()
            val reader = RecordingFrames.Reader(RecordingFrames.AUDIO_NAME, 100) { n, d -> got += n to d.copyOf() }
            var at = 0
            while (at < bytes.size) { val n = minOf(step, bytes.size - at); reader.write(bytes, at, n); at += n }
            reader.finish()
            assertEquals(frames.map { it.first }, got.map { it.first })
            frames.zip(got).forEach { (a, b) -> assertArrayEquals(a.second, b.second) }
        }
        // Reading the encoded stream in odd sizes gives the same bytes.
        val stream = RecordingFrames.encode(frames.map { it.first to it.second.copyOf() }.iterator())
        val out = ByteArrayOutputStream(); val buffer = ByteArray(13)
        while (true) { val n = stream.read(buffer, 1, 11); if (n < 0) break; out.write(buffer, 1, n) }
        assertArrayEquals(bytes, out.toByteArray())
    }

    private fun parse(bytes: ByteArray, allowed: Regex = RecordingFrames.DETAILS_NAME, max: Int = 10) {
        val reader = RecordingFrames.Reader(allowed, max) { _, _ -> }
        reader.write(bytes, 0, bytes.size)
        reader.finish()
    }

    @Test fun `the reader refuses names, repeats, sizes and cuts outside the rules`() {
        parse(encode(listOf("manifest" to byteArrayOf(1), "text-0" to byteArrayOf(2), "clean-${"a".repeat(64)}-3" to ByteArray(0))))
        for (bad in listOf("audio-0", "manifest/../x", "Manifest", "text-", "text--1", "clean-abc-1", "text-123456", " manifest")) {
            assertThrows("name $bad", IllegalArgumentException::class.java) { parse(encode(listOf(bad to byteArrayOf(1)))) }
        }
        assertThrows(IllegalArgumentException::class.java) { parse(encode(listOf("text-0" to byteArrayOf(1), "text-0" to byteArrayOf(2)))) }
        assertThrows(IllegalArgumentException::class.java) { parse(encode((0..10).map { "text-$it" to byteArrayOf(1) }), max = 10) }
        val whole = encode(listOf("manifest" to ByteArray(100)))
        for (cut in listOf(1, 2, 3, 10, whole.size - 1)) assertThrows("cut at $cut", IllegalArgumentException::class.java) { parse(whole.copyOf(cut)) }
        // A declared length over 3 MB is refused as soon as it is read, before any of the data.
        val huge = ByteArray(2 + 8 + 4).also { it[1] = 8; "manifest".toByteArray().copyInto(it, 2); it[10] = 0; it[11] = 0x30; it[12] = 0x00; it[13] = 0x00 }
        assertThrows(IllegalArgumentException::class.java) { parse(huge) }
        // A name length of 0 or over 128.
        assertThrows(IllegalArgumentException::class.java) { parse(byteArrayOf(0, 0, 0, 0, 0, 0)) }
        assertThrows(IllegalArgumentException::class.java) { parse(byteArrayOf(0, 140.toByte(), 0, 0, 0, 0)) }
        // Nothing at all is a valid stream of zero frames; the caller checks the count it expects.
        parse(ByteArray(0))
    }

    @Test fun `the encoder refuses a frame outside the limits and wipes what it has read`() {
        assertThrows(IllegalArgumentException::class.java) { encode(listOf("manifest" to ByteArray(RecordingFrames.MAX_FRAME_BYTES + 1))) }
        assertThrows(IllegalArgumentException::class.java) { encode(listOf("" to ByteArray(1))) }
        val data = byteArrayOf(9, 9, 9)
        val stream = RecordingFrames.encode(listOf("manifest" to data).iterator())
        stream.readBytes()
        assertArrayEquals("the plaintext segment is wiped once it was read", byteArrayOf(0, 0, 0), data)
    }
}

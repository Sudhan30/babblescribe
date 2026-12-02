package dev.sudharsana.babbleflow

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.PushbackInputStream
import java.security.MessageDigest
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Chunked AES-256-GCM for blobs and manifests (ADR-008 section 4), built on the platform cipher.
 *
 * Wire format: a plain, authenticated header, then the chunks back to back.
 * * Header (58 bytes): magic (8), version (1), key id (16), component id (1), blob salt (32).
 * * Key: `HKDF(subkey, salt = blob salt, info = "gdbk-v1 blob" || name)`, so every blob has its own key and a blob only opens under its own name.
 * * Chunk `i` holds up to 1 MiB of plaintext. Nonce: 4 zero bytes then `i` as a big endian 64 bit integer.
 *   AAD: SHA-256(header) || `i` (8 bytes) || final flag (1 byte). A 16 byte tag follows the ciphertext.
 * * Every chunk but the last is full. The last carries the final flag, so an empty blob is one empty final chunk.
 *
 * The output is deterministic for a given key, salt and plaintext, so an interrupted upload resumes by regenerating the
 * stream and skipping to the server's offset ([seal] with `fromOffset`). **A salt must never meet two different plaintexts:**
 * that reuses a GCM key and nonce. Use [BackupVault.sealBlob] with a [ResumeToken], which proves the plaintext is the same.
 *
 * [open] writes each chunk once its own tag checks out, but a cut at a chunk boundary is only found at the end. A caller
 * that writes the plaintext somewhere must treat it as untrusted until [open] returns, and discard it if it throws.
 */
object SealedStream {
    const val HEADER_BYTES = 8 + 1 + GoogleBackupFormat.KEY_ID_BYTES + 1 + GoogleBackupFormat.BLOB_SALT_BYTES
    private const val CHUNK = GoogleBackupFormat.CHUNK_BYTES
    private const val TAG = GoogleBackupFormat.TAG_BYTES
    private const val SEALED_CHUNK = CHUNK + TAG

    /** Size of the sealed stream for [plainSize] bytes of plaintext. */
    fun sealedSize(plainSize: Long): Long {
        require(plainSize in 0..CHUNK.toLong() * GoogleBackupFormat.MAX_CHUNKS) { "Blob is too large" }
        val chunks = maxOf(1L, (plainSize + CHUNK - 1) / CHUNK)
        return HEADER_BYTES + plainSize + chunks * TAG
    }

    /** One key for one blob. [close] wipes the derived key. */
    class Keyed internal constructor(
        val magic: String, keyId: ByteArray, val component: Int, name: String, subkey: ByteArray, val salt: ByteArray,
    ) : AutoCloseable {
        val header: ByteArray
        private val headerHash: ByteArray
        private val key: ByteArray

        init {
            require(magic.length == 8 && keyId.size == GoogleBackupFormat.KEY_ID_BYTES && component in 0..255 && salt.size == GoogleBackupFormat.BLOB_SALT_BYTES)
            header = magic.toByteArray(Charsets.US_ASCII) + byteArrayOf(GoogleBackupFormat.VERSION.toByte()) + keyId + byteArrayOf(component.toByte()) + salt
            check(header.size == HEADER_BYTES)
            headerHash = MessageDigest.getInstance("SHA-256").digest(header)
            key = Hkdf.derive(subkey, salt, (GoogleBackupFormat.BLOB_INFO + name).toByteArray(Charsets.UTF_8), 32)
        }

        private fun cipher(mode: Int, index: Int, final: Boolean): Cipher {
            require(index in 0 until GoogleBackupFormat.MAX_CHUNKS) { "Blob is too large" }
            val nonce = ByteArray(12)
            for (i in 0 until 4) nonce[8 + i] = (index ushr (24 - 8 * i)).toByte()
            val aad = headerHash + ByteArray(8).also { for (i in 0 until 4) it[4 + i] = (index ushr (24 - 8 * i)).toByte() } + byteArrayOf(if (final) 1 else 0)
            return Cipher.getInstance("AES/GCM/NoPadding").apply {
                init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
                updateAAD(aad)
            }
        }

        /** Seals chunk [index]: [length] bytes of [plain], flagged final or not. Returns ciphertext plus tag. */
        fun sealChunk(index: Int, plain: ByteArray, length: Int, final: Boolean): ByteArray {
            require(length in 0..CHUNK && (final || length == CHUNK)) { "Only the last chunk may be short" }
            return cipher(Cipher.ENCRYPT_MODE, index, final).doFinal(plain, 0, length)
        }

        /** Opens one sealed chunk. Throws [IllegalArgumentException] on any authentication failure. */
        fun openChunk(index: Int, sealed: ByteArray, length: Int, final: Boolean): ByteArray {
            require(length in TAG..SEALED_CHUNK && (final || length == SEALED_CHUNK)) { DAMAGED }
            try {
                return cipher(Cipher.DECRYPT_MODE, index, final).doFinal(sealed, 0, length)
            } catch (_: AEADBadTagException) {
                throw IllegalArgumentException(DAMAGED)
            }
        }

        override fun close() = key.fill(0)
    }

    internal const val DAMAGED = "Damaged backup data or wrong key"

    /**
     * Writes the sealed stream of [plain] to [out], starting at byte [fromOffset] of the stream. A resume passes the server's
     * offset; the result equals the tail of a single pass. [plain] is read from its start every time. [beforeSeal] sees each
     * chunk's plaintext, length and final flag just before it is sealed and may throw to stop before that chunk is written.
     */
    fun seal(keyed: Keyed, plain: InputStream, out: OutputStream, fromOffset: Long = 0, beforeSeal: ((index: Int, chunk: ByteArray, length: Int, final: Boolean) -> Unit)? = null) {
        require(fromOffset >= 0) { "Negative offset" }
        if (fromOffset < HEADER_BYTES) out.write(keyed.header, fromOffset.toInt(), HEADER_BYTES - fromOffset.toInt())
        val firstChunk = if (fromOffset <= HEADER_BYTES) 0L else (fromOffset - HEADER_BYTES) / SEALED_CHUNK
        require(firstChunk < GoogleBackupFormat.MAX_CHUNKS) { "Blob is too large" }
        val input = PushbackInputStream(plain, 1)
        skipFully(input, firstChunk * CHUNK)
        val buffer = ByteArray(CHUNK)
        var index = firstChunk.toInt()
        while (true) {
            val length = readFully(input, buffer)
            val next = input.read()
            val final = next < 0
            if (!final) input.unread(next)
            beforeSeal?.invoke(index, buffer, length, final)
            val sealed = keyed.sealChunk(index, buffer, length, final)
            val start = HEADER_BYTES + index.toLong() * SEALED_CHUNK
            val skip = (fromOffset - start).coerceIn(0, sealed.size.toLong()).toInt()
            out.write(sealed, skip, sealed.size - skip)
            if (final) break
            index++
        }
        buffer.fill(0)
    }

    /**
     * The stream [seal] would write, as an [InputStream] that seals one chunk at a time (at most one chunk of plaintext and one of
     * ciphertext in memory), starting at byte [fromOffset] of the sealed stream. The bytes are exactly those of [seal]. Closing it
     * closes [plain] and wipes its buffer. [beforeSeal] is called as in [seal] and may throw to stop before that chunk is sealed.
     */
    fun sealedInput(
        keyed: Keyed, plain: InputStream, fromOffset: Long = 0,
        beforeSeal: ((index: Int, chunk: ByteArray, length: Int, final: Boolean) -> Unit)? = null,
    ): InputStream {
        require(fromOffset >= 0) { "Negative offset" }
        return object : InputStream() {
            private val input = PushbackInputStream(plain, 1)
            private val buffer = ByteArray(CHUNK)
            private var pending: ByteArray = if (fromOffset < HEADER_BYTES) keyed.header.copyOfRange(fromOffset.toInt(), HEADER_BYTES) else ByteArray(0)
            private var position = 0
            private var index = if (fromOffset <= HEADER_BYTES) 0 else ((fromOffset - HEADER_BYTES) / SEALED_CHUNK).toInt()
            private var skipped = false
            private var finished = false
            private var closed = false

            init { require(index < GoogleBackupFormat.MAX_CHUNKS) { "Blob is too large" } }

            /** Makes sure [pending] has an unread byte, or [finished] is true. */
            private fun fill(): Boolean {
                while (position >= pending.size) {
                    if (finished) return false
                    if (!skipped) { skipFully(input, index.toLong() * CHUNK); skipped = true }
                    val length = readFully(input, buffer)
                    val next = input.read()
                    val final = next < 0
                    if (!final) input.unread(next)
                    beforeSeal?.invoke(index, buffer, length, final)
                    val sealed = keyed.sealChunk(index, buffer, length, final)
                    val start = HEADER_BYTES + index.toLong() * SEALED_CHUNK
                    val skip = (fromOffset - start).coerceIn(0, sealed.size.toLong()).toInt()
                    pending = if (skip == 0) sealed else sealed.copyOfRange(skip, sealed.size)
                    position = 0
                    if (final) finished = true else index++
                }
                return true
            }

            override fun read(): Int {
                check(!closed) { "Stream is closed" }
                if (!fill()) return -1
                return pending[position++].toInt() and 0xff
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                check(!closed) { "Stream is closed" }
                if (len == 0) return 0
                if (!fill()) return -1
                val count = minOf(len, pending.size - position)
                System.arraycopy(pending, position, b, off, count)
                position += count
                return count
            }

            override fun close() {
                if (closed) return
                closed = true
                buffer.fill(0)
                plain.close()
            }
        }
    }

    /** Reads and checks a header, then returns the keyed state for the rest of the stream. Does not read past the header. */
    fun readHeader(input: InputStream, magic: String, expectedKeyId: ByteArray, component: Int, name: String, subkey: ByteArray): Keyed {
        val header = ByteArray(HEADER_BYTES)
        require(readFully(input, header) == HEADER_BYTES) { DAMAGED }
        val ascii = magic.toByteArray(Charsets.US_ASCII)
        require(header.copyOfRange(0, 8).contentEquals(ascii)) { "Not a backup file of this kind" }
        require(header[8].toInt() == GoogleBackupFormat.VERSION) { "Unsupported backup version" }
        require(header.copyOfRange(9, 9 + GoogleBackupFormat.KEY_ID_BYTES).contentEquals(expectedKeyId)) { "This backup belongs to a different key" }
        require((header[25].toInt() and 0xff) == component) { "Unexpected backup component" }
        return Keyed(magic, expectedKeyId, component, name, subkey, header.copyOfRange(26, HEADER_BYTES))
    }

    /**
     * Opens a whole sealed stream into [out], at most [maxPlainBytes] of plaintext. Missing, reordered, extra, cut or
     * altered chunks all throw [IllegalArgumentException].
     */
    fun open(
        input: InputStream, out: OutputStream, magic: String, expectedKeyId: ByteArray, component: Int, name: String,
        subkey: ByteArray, maxPlainBytes: Long = CHUNK.toLong() * GoogleBackupFormat.MAX_CHUNKS,
    ) {
        readHeader(input, magic, expectedKeyId, component, name, subkey).use { keyed ->
            val pushback = PushbackInputStream(input, 1)
            val buffer = ByteArray(SEALED_CHUNK)
            var index = 0
            var total = 0L
            while (true) {
                val length = readFully(pushback, buffer)
                require(length >= TAG) { DAMAGED }
                val next = pushback.read()
                val final = next < 0
                if (!final) pushback.unread(next)
                val plain = keyed.openChunk(index, buffer, length, final)
                total += plain.size
                require(total <= maxPlainBytes) { "Backup data is larger than allowed" }
                out.write(plain)
                plain.fill(0)
                if (final) break
                index++
                require(index < GoogleBackupFormat.MAX_CHUNKS) { DAMAGED }
            }
        }
    }

    private fun readFully(input: InputStream, buffer: ByteArray): Int {
        var at = 0
        while (at < buffer.size) {
            val count = input.read(buffer, at, buffer.size - at)
            if (count < 0) break
            at += count
        }
        return at
    }

    private fun skipFully(input: InputStream, bytes: Long) {
        var left = bytes
        val scratch = ByteArray(8192)
        while (left > 0) {
            // A source that can jump (a counter, a file) is skipped in one step; the others are read through.
            val jumped = input.skip(left)
            if (jumped > 0) { left -= jumped; continue }
            val count = input.read(scratch, 0, minOf(scratch.size.toLong(), left).toInt())
            if (count < 0) throw IOException("Offset is past the end of the data")
            left -= count
        }
    }
}

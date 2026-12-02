package dev.sudharsana.babbleflow

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** HKDF-SHA256 (RFC 5869) over the platform [Mac]. */
internal object Hkdf {
    private const val HASH = 32

    fun extract(salt: ByteArray, ikm: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        val key = if (salt.isEmpty()) ByteArray(HASH) else salt
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(ikm)
    }

    fun expand(prk: ByteArray, info: ByteArray, length: Int): ByteArray {
        require(length in 1..255 * HASH)
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(prk, "HmacSHA256"))
        val out = ByteArray(length)
        var block = ByteArray(0)
        var at = 0
        var counter = 1
        while (at < length) {
            mac.update(block)
            mac.update(info)
            mac.update(counter.toByte())
            block = mac.doFinal()
            val count = minOf(HASH, length - at)
            System.arraycopy(block, 0, out, at, count)
            at += count
            counter++
        }
        block.fill(0)
        return out
    }

    fun derive(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int): ByteArray {
        val prk = extract(salt, ikm)
        try {
            return expand(prk, info, length)
        } finally {
            prk.fill(0)
        }
    }
}

/**
 * Everything a resumed upload needs to regenerate a blob exactly: the blob [salt], the [component] and [name] it is for, and
 * the SHA-256 and [size] of the plaintext the salt was first used with.
 *
 * **Why the hash is part of the token.** A blob is deterministic for one key, salt and plaintext. If the same salt ever met
 * different plaintext, two different messages would share a GCM key and nonce, which leaks their XOR and breaks
 * authentication. [BackupVault.sealBlob] therefore takes a salt only inside a token, and re-reads the plaintext before it writes:
 * the whole hash and size must match, and every chunk must still match its own hash right before it is sealed. The token is
 * also bound to one component and name, and [BackupVault.sealBlob] refuses any other call. Callers store the token (G5 and G7:
 * in `BackupIndex`) before the first upload byte leaves the phone, and keep the plaintext source (the notes snapshot, the
 * immutable recording) until the blob commits.
 */
class ResumeToken(salt: ByteArray, plaintextSha256: ByteArray, val size: Long, val component: Int, val name: String) {
    val salt: ByteArray = salt.copyOf()
    val plaintextSha256: ByteArray = plaintextSha256.copyOf()

    init {
        require(salt.size == GoogleBackupFormat.BLOB_SALT_BYTES && plaintextSha256.size == 32 && size >= 0 && component in 1..255 && name.isNotEmpty()) {
            "Invalid resume token"
        }
    }
}

/**
 * A [ResumeToken] plus the SHA-256 of every 1 MiB chunk of the plaintext, for blobs too large to read twice on every slice.
 *
 * [BackupVault.sealBlob] proves the plaintext is the planned one by reading all of it before it seals. A recording of a gigabyte
 * cannot afford that on every resume, so the plan keeps the hash of each chunk (32 bytes per MiB) and [BackupVault.sealedInput] compares each
 * chunk with its own hash right before it is sealed. Together with the chunk lengths (every chunk is full but the last) the hashes fix the
 * plaintext as firmly as the whole hash does, so a salt still never meets two plaintexts. Callers keep the plan in `BackupIndex`.
 */
class UploadPlan(val token: ResumeToken, chunkHashes: ByteArray) {
    val chunkHashes: ByteArray = chunkHashes.copyOf()

    init {
        require(chunkHashes.size == 32 * chunkCount(token.size)) { "Invalid upload plan" }
    }

    companion object {
        /** The number of chunks of [size] bytes of plaintext (an empty blob is one empty chunk). */
        fun chunkCount(size: Long): Int = if (size == 0L) 1 else ((size + GoogleBackupFormat.CHUNK_BYTES - 1) / GoogleBackupFormat.CHUNK_BYTES).toInt()
    }
}

/**
 * The backup master key (BMK), its subkeys, and the password wrapped key file (ADR-008 section 4).
 *
 * The BMK is 32 random bytes made once. A password key from [BackupPassword.derive] seals it in a 112 byte key file:
 * header (magic, version, key id, KDF id, parameter set id and values, salt) as AAD, then nonce and GCM sealed BMK. The
 * file is the only place the password matters; a wrong password fails the GCM tag and there is no cheaper check.
 * Subkeys come from the BMK through HKDF. [close] wipes everything.
 */
class BackupVault private constructor(master: ByteArray) : AutoCloseable {
    private var closed = false
    private val master = master.copyOf()
    private val blobKey = Hkdf.derive(master, ByteArray(0), GoogleBackupFormat.SUBKEY_BLOB.toByteArray(), 32)
    private val nameKey = Hkdf.derive(master, ByteArray(0), GoogleBackupFormat.SUBKEY_NAME.toByteArray(), 32)
    private val manifestKey = Hkdf.derive(master, ByteArray(0), GoogleBackupFormat.SUBKEY_MANIFEST.toByteArray(), 32)
    private val keyAuthKey = Hkdf.derive(master, ByteArray(0), GoogleBackupFormat.SUBKEY_KEY_AUTH.toByteArray(), 32)

    /** Public identifier of this BMK: a PRF output, so it reveals nothing about the key. */
    val keyId: ByteArray = Hkdf.derive(master, ByteArray(0), GoogleBackupFormat.KEY_ID_INFO.toByteArray(), GoogleBackupFormat.KEY_ID_BYTES)

    private fun open() = check(!closed) { "Backup vault is closed" }

    /** True once [close] has wiped the keys. */
    val isClosed: Boolean get() = closed

    /** A copy of the BMK for wrapping with the Keystore. The caller wipes it. */
    fun exportMasterKey(): ByteArray { open(); return master.copyOf() }

    /** Seals this vault's BMK under a new password with a new salt: the same BMK, so older backups stay readable (G9). */
    fun createKeyFile(password: CharArray, random: SecureRandom = SecureRandom()): ByteArray { open(); return writeKeyFile(master, keyId, password, random) }

    private fun keySeal(keyFile: ByteArray, generation: Long): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(keyAuthKey, "HmacSHA256"))
        mac.update(GoogleBackupFormat.KEY_AUTH_INFO.toByteArray(Charsets.US_ASCII))
        mac.update(keyId)
        mac.update(ByteBuffer.allocate(8).putLong(generation).array())
        mac.update(keyFile)
        return mac.doFinal()
    }

    /**
     * The seal of a key file: its generation (8 bytes) and an HMAC over this key's id, the generation and the key file bytes, made with a subkey of
     * the master key. A key file is public to anyone who can write to the folder, so only a phone that holds the master key can tell a key file
     * another phone wrote from one a stranger planted. The generation counts password changes: the highest authentic one is in force.
     */
    fun sealKeyFile(keyFile: ByteArray, generation: Long): ByteArray {
        open()
        require(generation >= 1)
        return ByteBuffer.allocate(KEY_SEAL_BYTES).putLong(generation).put(keySeal(keyFile, generation)).array()
    }

    /** The generation [seal] vouches for [keyFile] with, or null when it does not (wrong size, another key, another file, a forged tag). */
    fun verifyKeyFile(keyFile: ByteArray, seal: ByteArray): Long? {
        open()
        if (seal.size != KEY_SEAL_BYTES) return null
        val generation = ByteBuffer.wrap(seal, 0, 8).long
        if (generation < 1) return null
        return if (MessageDigest.isEqual(keySeal(keyFile, generation), seal.copyOfRange(8, KEY_SEAL_BYTES))) generation else null
    }

    /** The Drive file name part for a blob: the first 128 bits of HMAC-SHA256(name key, device id || component || content id), in hex. */
    fun blobName(deviceId: String, component: Int, contentId: String): String {
        open()
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(nameKey, "HmacSHA256"))
        // Length prefixed fields, so two different field splits can never give the same input.
        for (part in listOf(deviceId.toByteArray(Charsets.UTF_8), byteArrayOf(component.toByte()), contentId.toByteArray(Charsets.UTF_8))) {
            mac.update(ByteBuffer.allocate(4).putInt(part.size).array())
            mac.update(part)
        }
        return mac.doFinal().copyOf(16).toHex()
    }

    private fun blobKeyed(component: Int, name: String, salt: ByteArray) =
        SealedStream.Keyed(GoogleBackupFormat.BLOB_MAGIC, keyId, component, name, blobKey, salt)

    /**
     * Reads [plain] once to fix its SHA-256 and size, and picks a fresh random salt for blob [name] of [component]. Store the
     * returned token before the first byte is uploaded; [sealBlob] needs it, and a resume needs the same one.
     */
    fun planBlob(component: Int, name: String, plain: InputStream, random: SecureRandom = SecureRandom()): ResumeToken {
        open()
        val digest = MessageDigest.getInstance("SHA-256")
        val size = readAll(plain, digest, null)
        return ResumeToken(ByteArray(GoogleBackupFormat.BLOB_SALT_BYTES).also { random.nextBytes(it) }, digest.digest(), size, component, name)
    }

    /**
     * Seals the plaintext from [source] as blob [name] of [component], writing the stream from byte [fromOffset] on.
     *
     * Precondition, enforced: the plaintext must be exactly the one [token] describes, for this component and name. The source
     * is opened and read to the end first, recording a SHA-256 for each 1 MiB chunk; if the whole hash or the size differs, or the
     * token is for another blob, nothing is written and [IllegalArgumentException] is thrown. The source is then opened again and
     * each chunk is compared with its recorded hash right before it is sealed. A chunk that changed is never sealed:
     * [IllegalStateException] is thrown with nothing of that chunk written, and the token must be discarded, because earlier
     * chunks under its salt were already written. [source] must give the same bytes every time it is opened.
     */
    fun sealBlob(component: Int, name: String, source: () -> InputStream, out: OutputStream, token: ResumeToken, fromOffset: Long = 0) {
        open()
        require(component in 1..255)
        require(token.component == component && token.name == name) { "This upload plan is for a different blob" }
        val before = MessageDigest.getInstance("SHA-256")
        val chunkHashes = ArrayList<ByteArray>()
        val chunkLengths = ArrayList<Int>()
        val size = source().use { readAll(it, before, chunkHashes, chunkLengths) }
        require(size == token.size && MessageDigest.isEqual(before.digest(), token.plaintextSha256)) {
            "The data is not the data this upload was planned for; plan it again"
        }
        val after = MessageDigest.getInstance("SHA-256")
        var counted = 0L
        blobKeyed(component, name, token.salt).use { keyed ->
            source().use { stream ->
                val reading = object : InputStream() {
                    override fun read(): Int = stream.read().also { if (it >= 0) { after.update(it.toByte()); counted++ } }
                    override fun read(b: ByteArray, off: Int, len: Int): Int = stream.read(b, off, len).also { if (it > 0) { after.update(b, off, it); counted += it } }
                }
                SealedStream.seal(keyed, reading, out, fromOffset) { index, chunk, length, final ->
                    // The nonce of chunk `index` is fixed, so the chunk must be sealed exactly as it was in the planned stream:
                    // same bytes, same length, and the same final flag (which is part of the AAD). A source that grew or shrank
                    // changes the flag of the old last chunk without changing its hash, so the flag is checked on its own.
                    val planned = index < chunkHashes.size
                    val same = planned && final == (index == chunkHashes.size - 1) && length == chunkLengths[index] &&
                        MessageDigest.isEqual(MessageDigest.getInstance("SHA-256").apply { update(chunk, 0, length) }.digest(), chunkHashes[index])
                    check(same) { "The data changed while it was being sealed; discard this upload plan" }
                }
            }
        }
        check(counted == token.size && MessageDigest.isEqual(after.digest(), token.plaintextSha256)) {
            "The data changed while it was being sealed; discard this upload plan"
        }
    }

    /**
     * Reads [plain] once and fixes it: its SHA-256, its size, the SHA-256 of each chunk, and a fresh random salt for blob [name] of
     * [component]. Store the plan before the first byte is uploaded. Throws [IllegalArgumentException] when the data cannot be a blob.
     */
    fun planUpload(component: Int, name: String, plain: InputStream, random: SecureRandom = SecureRandom()): UploadPlan {
        open()
        require(component in 1..255)
        val digest = MessageDigest.getInstance("SHA-256")
        val hashes = ArrayList<ByteArray>()
        val size = readAll(plain, digest, hashes)
        SealedStream.sealedSize(size)
        val token = ResumeToken(ByteArray(GoogleBackupFormat.BLOB_SALT_BYTES).also { random.nextBytes(it) }, digest.digest(), size, component, name)
        val joined = ByteArray(32 * hashes.size)
        hashes.forEachIndexed { i, hash -> hash.copyInto(joined, 32 * i) }
        return UploadPlan(token, joined)
    }

    /**
     * The sealed stream of the planned plaintext as an [InputStream], from byte [fromOffset], sealing one chunk at a time. [source] gives
     * the plaintext from its start and must give the same bytes every time. Every chunk is compared with the plan right before it is
     * sealed (its hash, its length and whether it is the last); a chunk that differs is never sealed and the read throws
     * [IllegalStateException], and the plan must be discarded, because earlier chunks under its salt may already have left the phone.
     */
    fun sealedInput(component: Int, name: String, source: () -> InputStream, plan: UploadPlan, fromOffset: Long = 0): InputStream {
        open()
        require(component in 1..255)
        val token = plan.token
        require(token.component == component && token.name == name) { "This upload plan is for a different blob" }
        val count = UploadPlan.chunkCount(token.size)
        val lastLength = if (token.size == 0L) 0 else (token.size - (count - 1).toLong() * GoogleBackupFormat.CHUNK_BYTES).toInt()
        // At or past the end there is nothing to send (and no chunk to check): an empty stream.
        if (fromOffset >= SealedStream.sealedSize(token.size)) return ByteArrayInputStream(ByteArray(0))
        val keyed = blobKeyed(component, name, token.salt)
        return try {
            val sealed = SealedStream.sealedInput(keyed, source(), fromOffset) { index, chunk, length, final ->
                val planned = index < count && final == (index == count - 1) &&
                    length == (if (index == count - 1) lastLength else GoogleBackupFormat.CHUNK_BYTES) &&
                    MessageDigest.isEqual(MessageDigest.getInstance("SHA-256").apply { update(chunk, 0, length) }.digest(), plan.chunkHashes.copyOfRange(index * 32, index * 32 + 32))
                check(planned) { "The data changed while it was being sealed; discard this upload plan" }
            }
            // The chunk key lives as long as the stream does.
            object : java.io.FilterInputStream(sealed) {
                override fun close() { try { super.close() } finally { keyed.close() } }
            }
        } catch (e: Throwable) {
            keyed.close()
            throw e
        }
    }

    fun sealBlob(component: Int, name: String, plain: ByteArray, out: OutputStream, token: ResumeToken, fromOffset: Long = 0) =
        sealBlob(component, name, { ByteArrayInputStream(plain) }, out, token, fromOffset)

    /** Reads [input] to the end into [digest] and, when [chunkHashes] is given, adds the SHA-256 and length of each 1 MiB chunk (one empty chunk for empty input). Returns the size. */
    private fun readAll(input: InputStream, digest: MessageDigest, chunkHashes: MutableList<ByteArray>?, chunkLengths: MutableList<Int>? = null): Long {
        val chunk = ByteArray(GoogleBackupFormat.CHUNK_BYTES)
        var total = 0L
        while (true) {
            var length = 0
            while (length < chunk.size) {
                val count = input.read(chunk, length, chunk.size - length)
                if (count < 0) break
                length += count
            }
            if (length == 0 && total > 0) break
            digest.update(chunk, 0, length)
            chunkHashes?.add(MessageDigest.getInstance("SHA-256").apply { update(chunk, 0, length) }.digest())
            chunkLengths?.add(length)
            total += length
            if (length < chunk.size) break
        }
        chunk.fill(0)
        return total
    }

    fun openBlob(component: Int, name: String, input: InputStream, out: OutputStream, maxPlainBytes: Long = Long.MAX_VALUE) {
        open()
        SealedStream.open(input, out, GoogleBackupFormat.BLOB_MAGIC, keyId, component, name, blobKey,
            minOf(maxPlainBytes, GoogleBackupFormat.CHUNK_BYTES.toLong() * GoogleBackupFormat.MAX_CHUNKS))
    }

    /**
     * Seals a small blob in one piece: padded to a multiple of 16 KiB, so only a coarse size shows, under a fresh random salt.
     * It never resumes. [maxPlainBytes] is the same bound [openSmall] enforces; notes blobs pass [BackupArchive.MAX_BYTES].
     */
    fun sealSmall(component: Int, name: String, plain: ByteArray, maxPlainBytes: Int = GoogleBackupFormat.MAX_MANIFEST_BYTES, random: SecureRandom = SecureRandom()): ByteArray {
        open()
        require(plain.size <= maxPlainBytes) { "Backup data is larger than allowed" }
        val padded = pad(plain)
        try {
            val token = planBlob(component, name, ByteArrayInputStream(padded), random)
            val out = ByteArrayOutputStream()
            sealBlob(component, name, padded, out, token)
            return out.toByteArray()
        } finally {
            padded.fill(0)
        }
    }

    fun openSmall(component: Int, name: String, sealed: ByteArray, maxPlainBytes: Int = GoogleBackupFormat.MAX_MANIFEST_BYTES): ByteArray {
        val out = ByteArrayOutputStream()
        openBlob(component, name, ByteArrayInputStream(sealed), out, maxPlainBytes + 4L + GoogleBackupFormat.PAD_BYTES)
        val padded = out.toByteArray()
        try {
            return unpad(padded, maxPlainBytes)
        } finally {
            padded.fill(0)
        }
    }

    /** Seals a manifest JSON (at most 1 MiB) under the manifest subkey and a fresh random salt. [name] is its Drive name, so it opens only under that name. */
    fun sealManifest(name: String, json: ByteArray, random: SecureRandom = SecureRandom()): ByteArray {
        open()
        require(json.size <= GoogleBackupFormat.MAX_MANIFEST_BYTES) { "Manifest is too large" }
        val padded = pad(json)
        val salt = ByteArray(GoogleBackupFormat.BLOB_SALT_BYTES).also { random.nextBytes(it) }
        try {
            val out = ByteArrayOutputStream()
            SealedStream.Keyed(GoogleBackupFormat.MANIFEST_MAGIC, keyId, GoogleBackupFormat.COMPONENT_MANIFEST, name, manifestKey, salt)
                .use { SealedStream.seal(it, ByteArrayInputStream(padded), out) }
            return out.toByteArray()
        } finally {
            padded.fill(0)
        }
    }

    fun openManifest(name: String, sealed: ByteArray): ByteArray {
        open()
        val out = ByteArrayOutputStream()
        SealedStream.open(ByteArrayInputStream(sealed), out, GoogleBackupFormat.MANIFEST_MAGIC, keyId, GoogleBackupFormat.COMPONENT_MANIFEST, name,
            manifestKey, GoogleBackupFormat.MAX_MANIFEST_BYTES + 4L + GoogleBackupFormat.PAD_BYTES)
        val padded = out.toByteArray()
        try {
            return unpad(padded, GoogleBackupFormat.MAX_MANIFEST_BYTES)
        } finally {
            padded.fill(0)
        }
    }

    override fun close() {
        closed = true
        master.fill(0); blobKey.fill(0); nameKey.fill(0); manifestKey.fill(0); keyAuthKey.fill(0)
    }

    companion object {
        private const val NONCE = 12
        private const val KEY_FILE_HEADER = 8 + 1 + GoogleBackupFormat.KEY_ID_BYTES + 1 + 1 + 4 + 4 + 1 + GoogleBackupFormat.KDF_SALT_BYTES
        /** Exactly this long: header, nonce, the 32 byte BMK and its tag. Any other length is refused. */
        /** A key file seal: 8 bytes of generation, 32 of HMAC. */
        const val KEY_SEAL_BYTES = 40
        const val KEY_FILE_BYTES = KEY_FILE_HEADER + NONCE + GoogleBackupFormat.MASTER_KEY_BYTES + GoogleBackupFormat.TAG_BYTES
        private const val DAMAGED = "Wrong backup password or damaged key file"

        /** A new vault with a random BMK. */
        fun create(random: SecureRandom = SecureRandom()): BackupVault {
            val master = ByteArray(GoogleBackupFormat.MASTER_KEY_BYTES).also { random.nextBytes(it) }
            try {
                return BackupVault(master)
            } finally {
                master.fill(0)
            }
        }

        /** A vault from a BMK the phone unwrapped from its Keystore (automatic backups, no password). */
        fun fromMasterKey(master: ByteArray): BackupVault {
            require(master.size == GoogleBackupFormat.MASTER_KEY_BYTES)
            return BackupVault(master)
        }

        private fun writeKeyFile(master: ByteArray, keyId: ByteArray, password: CharArray, random: SecureRandom): ByteArray {
            val params = BackupPassword.A1
            val salt = ByteArray(GoogleBackupFormat.KDF_SALT_BYTES).also { random.nextBytes(it) }
            val header = ByteBuffer.allocate(KEY_FILE_HEADER)
                .put(GoogleBackupFormat.KEY_MAGIC.toByteArray(Charsets.US_ASCII)).put(GoogleBackupFormat.VERSION.toByte()).put(keyId)
                .put(GoogleBackupFormat.KDF_ARGON2ID.toByte()).put(params.id.toByte()).putInt(params.memoryKiB).putInt(params.passes)
                .put(params.parallelism.toByte()).put(salt).array()
            val passwordKey = BackupPassword.derive(password, salt, params)
            try {
                val nonce = ByteArray(NONCE).also { random.nextBytes(it) }
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(passwordKey, "AES"), GCMParameterSpec(128, nonce))
                cipher.updateAAD(header)
                return header + nonce + cipher.doFinal(master)
            } finally {
                passwordKey.fill(0)
            }
        }

        /** The key id a key file names, after the format and parameter checks but before any password work. */
        fun keyFileKeyId(file: ByteArray): ByteArray = parseKeyFile(file).keyId

        private class KeyFileHeader(val keyId: ByteArray, val params: KdfParams, val salt: ByteArray)

        /** Refuses a key file that is the wrong size, magic or version, or names a KDF or parameters outside the whitelist. No Argon2id runs here. */
        private fun parseKeyFile(file: ByteArray): KeyFileHeader {
            require(file.size == KEY_FILE_BYTES) { "Not a Google backup key file" }
            val buffer = ByteBuffer.wrap(file)
            val magic = ByteArray(8).also { buffer.get(it) }
            require(magic.contentEquals(GoogleBackupFormat.KEY_MAGIC.toByteArray(Charsets.US_ASCII)) && buffer.get().toInt() == GoogleBackupFormat.VERSION) {
                "Not a Google backup key file"
            }
            val keyId = ByteArray(GoogleBackupFormat.KEY_ID_BYTES).also { buffer.get(it) }
            require(buffer.get().toInt() == GoogleBackupFormat.KDF_ARGON2ID) { "Unsupported key derivation" }
            val setId = buffer.get().toInt() and 0xff
            val memory = buffer.getInt()
            val passes = buffer.getInt()
            val lanes = buffer.get().toInt() and 0xff
            val salt = ByteArray(GoogleBackupFormat.KDF_SALT_BYTES).also { buffer.get(it) }
            val params = BackupPassword.PARAMETER_SETS[setId]
            require(params != null && params.memoryKiB == memory && params.passes == passes && params.parallelism == lanes) { "Unsupported key derivation" }
            return KeyFileHeader(keyId, params, salt)
        }

        /** The key id in a key file's public header, or null when [file] is not shaped like a key file. Needs no password. */
        fun keyFileKeyIdOrNull(file: ByteArray): ByteArray? = try { keyFileKeyId(file) } catch (_: IllegalArgumentException) { null }

        /**
         * Opens a key file with [password]. A wrong password, a damaged file and a file whose key id differs from
         * [expectedKeyId] all fail with a message that repeats nothing secret.
         */
        fun openKeyFile(password: CharArray, file: ByteArray, expectedKeyId: ByteArray? = null): BackupVault {
            val header = parseKeyFile(file)
            require(expectedKeyId == null || MessageDigest.isEqual(expectedKeyId, header.keyId)) { "This key file belongs to a different backup" }
            val passwordKey = BackupPassword.derive(password, header.salt, header.params)
            var master: ByteArray? = null
            try {
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(passwordKey, "AES"),
                    GCMParameterSpec(128, file.copyOfRange(KEY_FILE_HEADER, KEY_FILE_HEADER + NONCE)))
                cipher.updateAAD(file, 0, KEY_FILE_HEADER)
                master = try {
                    cipher.doFinal(file, KEY_FILE_HEADER + NONCE, file.size - KEY_FILE_HEADER - NONCE)
                } catch (_: AEADBadTagException) {
                    throw IllegalArgumentException(DAMAGED)
                }
                val vault = BackupVault(master)
                if (!MessageDigest.isEqual(vault.keyId, header.keyId)) {
                    vault.close()
                    throw IllegalArgumentException(DAMAGED)
                }
                return vault
            } finally {
                passwordKey.fill(0)
                master?.fill(0)
            }
        }

        /** Length (4 bytes, big endian), data, zeros up to a multiple of 16 KiB. */
        internal fun pad(data: ByteArray): ByteArray {
            val total = ((data.size + 4 + GoogleBackupFormat.PAD_BYTES - 1) / GoogleBackupFormat.PAD_BYTES) * GoogleBackupFormat.PAD_BYTES
            return ByteBuffer.allocate(total).putInt(data.size).put(data).array()
        }

        internal fun unpad(padded: ByteArray, maxLength: Int): ByteArray {
            require(padded.size >= 4 && padded.size % GoogleBackupFormat.PAD_BYTES == 0) { SealedStream.DAMAGED }
            val length = ByteBuffer.wrap(padded).int
            require(length in 0..maxLength && length <= padded.size - 4) { SealedStream.DAMAGED }
            for (i in 4 + length until padded.size) require(padded[i].toInt() == 0) { SealedStream.DAMAGED }
            return padded.copyOfRange(4, 4 + length)
        }
    }
}

internal fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

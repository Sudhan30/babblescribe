package dev.sudharsana.babbleflow

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.security.KeyStore
import javax.crypto.KeyGenerator
import javax.crypto.Mac
import javax.crypto.SecretKey

/** How copying a shared file into staging ended. */
internal sealed interface StageResult {
    /** [bytes] is the plain size; [hash] is the keyed HMAC of the plain bytes (lowercase hex). */
    class Staged(val bytes: Long, val hash: String) : StageResult
    object TooLarge : StageResult
    object NoSpace : StageResult
}

/**
 * Random access to a staged file's plain bytes. The decoder reads through this, so the plain file never exists on disk.
 * [readAt] follows the `MediaDataSource` contract: the count read, or -1 at or past the end.
 */
internal interface StagedSource : AutoCloseable {
    val size: Long
    fun readAt(position: Long, buffer: ByteArray, offset: Int, length: Int): Int
}

/**
 * Shared audio, copied at share time while the read permission is still valid (design share-audio-in, section 3).
 *
 * The file is `filesDir/import-staging/<id>.bin` and is never plain: it is cut into 1 MiB segments and each segment is sealed on its own with the
 * recordings' scheme ([HistoryCipher], the same AES-GCM Keystore key as [VoiceRecordingStore]). Every segment's associated data names the staging
 * id, the segment's position and whether it is the last one, so a segment cannot be moved, repeated, dropped from the middle, or the file cut short
 * at a segment boundary without the open failing. All segments but the last have the same sealed size, so a position maps to a segment with no
 * index in the file. The name of the shared file is never an input: the id is a random value the caller makes.
 */
internal class ImportStaging(
    private val directory: File,
    private val cipher: HistoryCipher,
    private val macKey: () -> SecretKey,
    private val freeBytes: () -> Long = { Problems.freeBytes(directory) },
    private val maxBytes: Long = MAX_BYTES,
) {
    private fun file(id: String): File { require(ID_SHAPE.matches(id)) { "Invalid staging id" }; return File(directory, "$id.bin") }
    private fun temporary(id: String): File { require(ID_SHAPE.matches(id)) { "Invalid staging id" }; return File(directory, "$id.bin.tmp") }

    fun exists(id: String): Boolean = file(id).isFile

    /**
     * Copies at most [maxBytes] from [input] into staging, sealed. Reads at most one segment past the cap before it refuses, and a refused or failed
     * copy leaves nothing behind. [declaredBytes] is the size the sender reported, or -1: a size over the cap, or one that leaves too little room
     * for it and the decoded copy, is refused before a byte is read. Free space is checked again before every segment, so a lie about the size does
     * not fill the phone.
     */
    fun write(id: String, input: InputStream, declaredBytes: Long = -1): StageResult {
        val target = file(id); val tmp = temporary(id)
        if (declaredBytes > maxBytes) return StageResult.TooLarge
        if (declaredBytes >= 0 && freeBytes() < requiredBytes(declaredBytes)) return StageResult.NoSpace
        directory.mkdirs()
        check(!target.exists()) { "Staging id already used" }
        val mac = Mac.getInstance("HmacSHA256").apply { init(macKey()) }
        var total = 0L; var index = 0
        try {
            tmp.outputStream().use { out ->
                var current = segment(input)
                total += current.size
                while (true) {
                    if (total > maxBytes) { current.fill(0); return StageResult.TooLarge }
                    val next = segment(input)
                    total += next.size
                    if (total > maxBytes) { current.fill(0); next.fill(0); return StageResult.TooLarge }
                    val last = next.isEmpty()
                    if (freeBytes() - (current.size + SEAL_OVERHEAD) < Problems.MIN_FREE_BYTES) return StageResult.NoSpace
                    mac.update(current)
                    out.write(cipher.encrypt(current, aad(id, index, last)))
                    current.fill(0)
                    if (last) break
                    current = next; index++
                }
                out.fd.sync()
            }
            if (declaredBytes < 0 && freeBytes() < requiredBytes(total) - total) return StageResult.NoSpace
            check(tmp.renameTo(target)) { "Could not commit the staged file" }
            return StageResult.Staged(total, hex(mac.doFinal()))
        } catch (e: IOException) {
            if (Problems.isOutOfSpace(e)) return StageResult.NoSpace
            throw e
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }

    private fun segment(input: InputStream): ByteArray {
        val buffer = ByteArray(SEGMENT)
        val count = input.readVoiceBlock(buffer)
        return if (count == SEGMENT) buffer else buffer.copyOf(count)
    }

    /** Opens a staged file for random access. Throws when the file is missing or its size cannot belong to a staged file. */
    fun open(id: String): StagedSource = SealedSource(id, file(id), cipher)

    /** Deletes the staged file (and any half written one). Safe to call twice. */
    fun delete(id: String) {
        file(id).delete(); temporary(id).delete()
    }

    /** The ids of every staged file and every half written one, for the sweep of files no job refers to. */
    fun stagedIds(): List<String> = directory.listFiles().orEmpty().mapNotNull { f ->
        val id = when { f.name.endsWith(".bin.tmp") -> f.name.removeSuffix(".bin.tmp"); f.name.endsWith(".bin") -> f.name.removeSuffix(".bin"); else -> return@mapNotNull null }
        id.takeIf { ID_SHAPE.matches(it) }
    }.distinct()

    /** Half written files from a crash. Nothing but [write] makes them, and none is in use when the app starts. */
    fun deleteTemporary() {
        directory.listFiles().orEmpty().filter { it.name.endsWith(".bin.tmp") }.forEach { it.delete() }
    }

    private class SealedSource(private val id: String, file: File, private val cipher: HistoryCipher) : StagedSource {
        private val raf = RandomAccessFile(file, "r")
        private val sealedLength = raf.length()
        private val frames: Int
        override val size: Long
        /** The last few decrypted segments, newest last, so scattered reads (an MP4 index) do not decrypt a fresh 1 MiB segment each time. */
        private val cache = object : LinkedHashMap<Int, ByteArray>(8, .75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, ByteArray>): Boolean =
                (size > CACHED_SEGMENTS).also { if (it) eldest.value.fill(0) }
        }

        init {
            try {
                val full = (SEGMENT + SEAL_OVERHEAD).toLong()
                require(sealedLength >= SEAL_OVERHEAD) { "Invalid staged file" }
                val whole = sealedLength / full; val rest = sealedLength % full
                require(rest == 0L || rest >= SEAL_OVERHEAD) { "Invalid staged file" }
                frames = (whole + if (rest == 0L) 0 else 1).toInt()
                val lastSealed = if (rest == 0L) full else rest
                size = (frames - 1).toLong() * SEGMENT + (lastSealed - SEAL_OVERHEAD)
            } catch (e: Throwable) { raf.close(); throw e }
        }

        @Synchronized private fun frame(index: Int): ByteArray {
            cache[index]?.let { return it }
            val full = (SEGMENT + SEAL_OVERHEAD).toLong()
            val start = index * full
            val length = minOf(full, sealedLength - start).toInt()
            val sealed = ByteArray(length)
            raf.seek(start); raf.readFully(sealed)
            val plain = try { cipher.decrypt(sealed, aad(id, index, index == frames - 1)) } catch (e: Exception) { throw IOException("Staged file is not readable") }
            cache[index] = plain
            return plain
        }

        @Synchronized override fun readAt(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
            if (position < 0 || length < 0 || offset < 0 || length > buffer.size - offset) throw IOException("Bad read")
            if (position >= size) return -1
            var done = 0; var at = position
            while (done < length && at < size) {
                val plain = frame((at / SEGMENT).toInt())
                val inFrame = (at % SEGMENT).toInt()
                val n = minOf(length - done, plain.size - inFrame)
                if (n <= 0) break
                System.arraycopy(plain, inFrame, buffer, offset + done, n)
                done += n; at += n
            }
            return done
        }

        @Synchronized override fun close() { cache.values.forEach { it.fill(0) }; cache.clear(); runCatching { raf.close() } }
    }

    companion object {
        /** A shared file bigger than this is refused. */
        const val MAX_BYTES = 200L * 1024 * 1024
        /** Plain bytes per sealed segment. */
        const val SEGMENT = 1 shl 20
        /** The 12 byte IV in front and the 16 byte tag behind. */
        const val SEAL_OVERHEAD = 28
        /** Decrypted segments a reader keeps. */
        const val CACHED_SEGMENTS = 3
        /** 16 kHz, 16 bit, mono. */
        const val DECODED_BYTES_PER_MINUTE = 16_000L * 2 * 60
        /** Decoding stops here, so the decoded copy is never bigger than this. */
        const val MAX_DECODED_MINUTES = 40
        /** How many shares the duplicate list remembers. */
        const val DUPLICATE_LIMIT = 200
        private val ID_SHAPE = Regex("[A-Za-z0-9_-]{1,128}")
        private const val KEY_NAME = "babbleflow_import_dedupe_v1"

        /** The free space needed to stage [stagedBytes] and decode them: the file, its decoded copy (at most 40 minutes) and the 256 MB floor. [minutes] is unknown (null) before decoding, which counts as the 40 minute cap. */
        fun requiredBytes(stagedBytes: Long, minutes: Int? = null): Long =
            stagedBytes + DECODED_BYTES_PER_MINUTE * (minutes ?: MAX_DECODED_MINUTES).coerceIn(0, MAX_DECODED_MINUTES) + Problems.MIN_FREE_BYTES

        internal fun aad(id: String, index: Int, last: Boolean) = "import-staging-v1:$id:$index:${if (last) 1 else 0}".toByteArray()

        internal fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }

        /** The recordings' own cipher, so a staged file is sealed by the same Keystore key as a recording. */
        fun android(context: Context): ImportStaging =
            ImportStaging(File(context.filesDir, "import-staging"), AesHistoryCipher.android(), { keystoreMacKey() })

        /** A non exportable Keystore HMAC key, used only to fingerprint shared files. The fingerprint cannot be computed or tested without it. */
        internal fun keystoreMacKey(): SecretKey = synchronized(ImportStaging::class.java) {
            val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            (store.getKey(KEY_NAME, null) as? SecretKey) ?: KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_HMAC_SHA256, "AndroidKeyStore").apply {
                init(KeyGenParameterSpec.Builder(KEY_NAME, KeyProperties.PURPOSE_SIGN).build())
            }.generateKey()
        }
    }
}

/**
 * The last 200 shares, by keyed hash, kept in a small file in app private storage. Holds no name, no text and no bytes of audio: the hash is an
 * HMAC under a Keystore key, so the list alone says nothing about a file. [ref] is the recording the share became, so a repeat can open it.
 * Nothing writes this list until the share entry exists.
 */
internal class ImportDuplicates(private val file: File, private val limit: Int = ImportStaging.DUPLICATE_LIMIT) {
    private class Entry(val hash: String, val ref: String)

    @Synchronized private fun load(): MutableList<Entry> = runCatching {
        val array = JSONArray(file.readText())
        (0 until array.length()).mapNotNull {
            val o = array.optJSONObject(it) ?: return@mapNotNull null
            val hash = o.optString("h"); val ref = o.optString("r")
            if (HASH_SHAPE.matches(hash) && REF_SHAPE.matches(ref)) Entry(hash, ref) else null
        }.takeLast(limit).toMutableList()
    }.getOrElse { mutableListOf() }

    /** The recording the earlier share became ("" when none was saved), or null when [hash] was not seen. */
    @Synchronized fun find(hash: String): String? = load().lastOrNull { it.hash == hash }?.ref

    /** Remembers [hash], newest last, and forgets the oldest past the limit. A repeat moves to the end. */
    @Synchronized fun add(hash: String, ref: String = "") {
        require(HASH_SHAPE.matches(hash) && REF_SHAPE.matches(ref)) { "Invalid hash or reference" }
        val list = load().filter { it.hash != hash }.toMutableList().apply { add(Entry(hash, ref)) }
        val kept = list.takeLast(limit)
        val array = JSONArray().apply { kept.forEach { put(JSONObject().put("h", it.hash).put("r", it.ref)) } }
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(array.toString())
        check(tmp.renameTo(file)) { "Could not save the share list" }
    }

    @Synchronized fun size(): Int = load().size

    private companion object { val HASH_SHAPE = Regex("[0-9a-f]{64}"); val REF_SHAPE = Regex("[A-Za-z0-9_-]{0,128}") }
}

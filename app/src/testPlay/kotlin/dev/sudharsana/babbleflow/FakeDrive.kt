package dev.sudharsana.babbleflow

import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.time.Instant

/** A Drive hidden folder in memory, with the failure points the backup tests need. */
internal class FakeDrive(private val now: () -> Long) : DriveStore {
    /** A file whose body is not kept ([declaredSize] and [declaredMd5] stand for it): for blobs of gigabytes. */
    class Stored(val id: String, val name: String, var bytes: ByteArray, val modifiedAt: Long, val declaredSize: Long? = null, val declaredMd5: String? = null)

    val files = LinkedHashMap<String, Stored>()
    val log = mutableListOf<String>()
    private var nextId = 1
    private class Session(val name: String, val total: Long, var received: ByteArray = ByteArray(0)) {
        /** Uploads over [discardBodiesOver] keep only a count and a running MD5 (a gigabyte does not fit in the test). */
        var big = false
        var bigCount = 0L
        val bigMd5: MessageDigest = MessageDigest.getInstance("MD5")
    }
    private val sessions = HashMap<String, Session>()

    var limit: Long? = null
    var usage: Long? = null
    /** Called before every operation with its name and the file name involved; throw to fail it. */
    var before: (op: String, name: String?) -> Unit = { _, _ -> }
    /** Drive keeps only this many bytes of an upload, then the connection breaks (a network error). */
    var breakUploadAfter: Long? = null
    /** Names Drive claims to delete but keeps. */
    val undeletable = mutableSetOf<String>()
    var corruptMd5 = false
    /** Names whose checksum Drive reports wrongly (the rest are right). */
    val corruptNames = mutableSetOf<String>()
    /** Blobs Drive "forgets" after upload (never listed). */
    val vanish = mutableSetOf<String>()
    var startCount = 0
    /** The size limit the last download was given. */
    var lastDownloadLimit: Long? = null
    /** Every size limit a download was given, in order. */
    val downloadLimits = mutableListOf<Long>()
    /** Drive breaks a download after this many bytes reached the output (once), as a connection that drops does. */
    var breakDownloadAfter: Long? = null
    /** When set, an upload is taken in parts of this many bytes (the real client sends 8 MiB parts), calling [afterPart] after each. */
    var partBytes: Int? = null
    /** Uploads of more than this many bytes are not kept, only counted and summed (needs [partBytes]). */
    var discardBodiesOver: Long? = null
    var afterPart: (name: String) -> Unit = {}
    /** The ranges asked for, in order (null: the whole file). */
    val ranges = mutableListOf<LongRange?>()

    fun names(prefix: String) = files.values.filter { it.name.startsWith(prefix) }.map { it.name }
    fun uploads() = log.filter { it.startsWith("complete:") }.map { it.removePrefix("complete:") }
    private fun md5(bytes: ByteArray) = MessageDigest.getInstance("MD5").digest(bytes).toHex()
    private fun file(f: Stored) = DriveFile(
        f.id, f.name, f.declaredSize ?: f.bytes.size.toLong(), if (corruptMd5 || f.name in corruptNames) "0".repeat(32) else (f.declaredMd5 ?: md5(f.bytes)), Instant.ofEpochMilli(f.modifiedAt).toString(),
    )

    /** Adds a file whose body is not kept. */
    fun putDeclared(name: String, size: Long, md5: String, modifiedAt: Long = now()): DriveFile =
        file(Stored("f${nextId++}", name, ByteArray(0), modifiedAt, size, md5).also { files[it.id] = it })

    /** List files newest first, as the real Drive does by default for some queries; false keeps insertion order. */
    var newestFirst = false

    fun put(name: String, bytes: ByteArray, modifiedAt: Long = now()): Stored =
        Stored("f${nextId++}", name, bytes, modifiedAt).also { files[it.id] = it }

    override suspend fun listFiles(namePrefix: String?): List<DriveFile> {
        before("list", namePrefix)
        val listed = files.values.filter { it.name !in vanish && (namePrefix == null || it.name.startsWith(namePrefix)) }
        return (if (newestFirst) listed.sortedByDescending { it.modifiedAt } else listed).map(::file)
    }

    override suspend fun about(): DriveAbout { before("about", null); return DriveAbout("me@example.com", limit, usage) }

    override suspend fun download(id: String, out: OutputStream, maxBytes: Long, range: LongRange?): Long {
        val f = files[id]
        before("download", f?.name)
        log += "download:${f?.name}"
        lastDownloadLimit = maxBytes
        downloadLimits += maxBytes
        if (f == null) throw DriveException(DriveErrorKind.NOT_FOUND, 404, message = "gone")
        ranges += range
        val body = if (range == null) f.bytes else f.bytes.copyOfRange(range.first.toInt().coerceAtMost(f.bytes.size), (range.last + 1).coerceAtMost(f.bytes.size.toLong()).toInt())
        if (body.size > maxBytes) throw DriveException(DriveErrorKind.TOO_LARGE, message = "too large")
        val breakAfter = breakDownloadAfter
        if (breakAfter != null && breakAfter < body.size) {
            breakDownloadAfter = null
            out.write(body, 0, breakAfter.toInt())
            throw DriveException(DriveErrorKind.PARTIAL, message = "connection lost", bytesWritten = breakAfter)
        }
        out.write(body)
        return body.size.toLong()
    }

    override suspend fun delete(id: String): Boolean {
        val f = files[id]
        before("delete", f?.name)
        log += "delete:${f?.name}"
        if (f != null && f.name in undeletable) return true // says it is gone and keeps it
        return files.remove(id) != null
    }

    override suspend fun startUpload(name: String, size: Long): String {
        before("start", name)
        startCount++
        val uri = "https://fake.example/upload/drive/v3/files?upload_id=u${sessions.size + 1}"
        sessions[uri] = Session(name, size).also { it.big = discardBodiesOver?.let { limit -> size > limit } == true }
        log += "start:$name"
        return uri
    }

    override suspend fun uploadStatus(sessionUri: String, total: Long): UploadStatus {
        val s = sessions[sessionUri] ?: throw DriveException(DriveErrorKind.SESSION_EXPIRED, 404, message = "no session")
        return UploadStatus.Incomplete(if (s.big) s.bigCount else s.received.size.toLong())
    }

    override suspend fun upload(sessionUri: String, total: Long, openAt: (Long) -> InputStream): DriveFile {
        val s = sessions[sessionUri] ?: throw DriveException(DriveErrorKind.SESSION_EXPIRED, 404, message = "no session")
        before("upload", s.name)
        val part = partBytes
        if (part != null && s.big) {
            val buffer = ByteArray(part)
            while (s.bigCount < total) {
                val want = minOf(part.toLong(), total - s.bigCount).toInt()
                var filled = 0
                openAt(s.bigCount).use { stream -> while (filled < want) { val n = stream.read(buffer, filled, want - filled); if (n < 0) break; filled += n } }
                check(filled == want) { "fake: the part is shorter than announced" }
                s.bigMd5.update(buffer, 0, filled)
                s.bigCount += filled
                afterPart(s.name)
            }
            sessions.remove(sessionUri)
            log += "complete:${s.name}"
            return putDeclared(s.name, total, s.bigMd5.digest().toHex())
        }
        if (part != null) {
            while (s.received.size < total) {
                val want = minOf(part.toLong(), total - s.received.size).toInt()
                val bytes = openAt(s.received.size.toLong()).use { stream ->
                    val buffer = ByteArray(want)
                    var filled = 0
                    while (filled < want) { val n = stream.read(buffer, filled, want - filled); if (n < 0) break; filled += n }
                    buffer.copyOf(filled)
                }
                val breakAt = breakUploadAfter
                if (breakAt != null && s.received.size + bytes.size > breakAt) {
                    s.received = s.received + bytes.copyOf((breakAt - s.received.size).toInt().coerceAtLeast(0))
                    breakUploadAfter = null
                    log += "partial:${s.name}:${s.received.size}"
                    throw DriveException(DriveErrorKind.NETWORK, message = "connection lost")
                }
                s.received += bytes
                afterPart(s.name)
            }
            sessions.remove(sessionUri)
            log += "complete:${s.name}"
            return file(put(s.name, s.received))
        }
        val chunk = openAt(s.received.size.toLong()).use { it.readBytes() }
        val breakAfter = breakUploadAfter
        if (breakAfter != null && s.received.size + chunk.size > breakAfter) {
            s.received = s.received + chunk.copyOf((breakAfter - s.received.size).toInt().coerceAtLeast(0))
            breakUploadAfter = null
            log += "partial:${s.name}:${s.received.size}"
            throw DriveException(DriveErrorKind.NETWORK, message = "connection lost")
        }
        s.received += chunk
        check(s.received.size.toLong() == total) { "fake: the upload is not complete" }
        sessions.remove(sessionUri)
        log += "complete:${s.name}"
        return file(put(s.name, s.received))
    }

    override suspend fun uploadBytes(name: String, bytes: ByteArray): DriveFile {
        before("uploadBytes", name)
        log += "complete:$name"
        return file(put(name, bytes))
    }
}

/** An [Authorizer] that always grants a numbered token. */
internal class GrantingAuthorizer : Authorizer {
    var calls = 0
    val cleared = mutableListOf<String>()
    var failWith: AuthOutcome? = null
    override suspend fun authorize(accountEmail: String?): AuthOutcome = failWith ?: AuthOutcome.Granted("tok-${++calls}", null)
    override fun fromResolution(data: android.content.Intent?): AuthOutcome = AuthOutcome.Failed("CANCELED")
    override suspend fun revoke(accountEmail: String) = true
    override suspend fun revokeToken(token: String) = true
    override suspend fun clearToken(token: String) { cleared += token }
}

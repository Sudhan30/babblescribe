package dev.sudharsana.babbleflow

import androidx.annotation.VisibleForTesting
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.Buffer
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.ThreadLocalRandom
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.X509TrustManager
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** What went wrong with a Drive call, in the terms the backup worker acts on. */
enum class DriveErrorKind {
    /** 401: the access token is missing, expired or revoked. The caller gets a new one. */
    AUTH,
    /** 403 storage quota: the user's Google storage is full. Retrying does not help. */
    QUOTA,
    /** 429, or 403 rate limit: wait and try again later. [DriveException.retryAfterMs] holds the wait Google asked for, capped. */
    RATE,
    /** Any other 403: the grant does not allow this. */
    PERMISSION,
    NOT_FOUND,
    /** The resumable upload session is gone (404 or 410). Start a new one. */
    SESSION_EXPIRED,
    /** 5xx after the retries. */
    SERVER,
    /** No answer after the retries. */
    NETWORK,
    /** Google answered with a redirect. Refused. */
    REDIRECT,
    /** A session address that is not Google's. Refused before any byte is sent. */
    UNTRUSTED_URL,
    /** A body past its bound. Refused. */
    TOO_LARGE,
    /** The connection broke after some of a download had reached the output. Not retried: resume with a range from [DriveException.bytesWritten]. */
    PARTIAL,
    /** Anything else unexpected: a bad status, a malformed body, an upload that makes no progress. */
    PROTOCOL,
}

/**
 * A failed Drive call. The message is fixed text plus the status code: it never holds the access token, a file name, an id,
 * a URL or any part of a body, so it is safe to log and to show.
 */
class DriveException(val kind: DriveErrorKind, val status: Int = 0, val retryAfterMs: Long? = null, message: String, val bytesWritten: Long = 0) : IOException(message)

/** One file in the app's hidden Drive folder. [name] comes from Google: treat it as data. */
data class DriveFile(val id: String, val name: String, val size: Long?, val md5Checksum: String?, val modifiedTime: String?)

/** The account and its Google storage. [limitBytes] is null when the plan has no limit. */
data class DriveAbout(val email: String?, val limitBytes: Long?, val usageBytes: Long?)

/** Where a resumable upload stands. */
sealed interface UploadStatus {
    /** Drive holds the first [received] bytes. */
    data class Incomplete(val received: Long) : UploadStatus
    data class Complete(val file: DriveFile) : UploadStatus
}

/** The Drive calls the backup needs. [DriveAppData] is the real one; the tests use an in memory fake. */
internal interface DriveStore {
    suspend fun listFiles(namePrefix: String? = null): List<DriveFile>
    suspend fun about(): DriveAbout
    suspend fun download(id: String, out: OutputStream, maxBytes: Long, range: LongRange? = null): Long
    suspend fun delete(id: String): Boolean
    suspend fun startUpload(name: String, size: Long): String
    suspend fun uploadStatus(sessionUri: String, total: Long): UploadStatus
    suspend fun upload(sessionUri: String, total: Long, openAt: (Long) -> InputStream): DriveFile
    suspend fun uploadBytes(name: String, bytes: ByteArray): DriveFile
}

/**
 * The Drive v3 `appDataFolder` REST client (ADR-008 sections 1, 3 and 5), on OkHttp, with no Google client library.
 *
 * * **One host.** Every request must be HTTPS to `www.googleapis.com`; an interceptor refuses anything else, and a resumable session
 *   address from a `Location` header is checked against that host, scheme, port and path before a single byte is sent to it.
 * * **No redirects, no cache, no cookies, no logging.** A redirect answer is an error. The client has no interceptor that logs.
 * * **Hidden folder only.** Listing uses `spaces=appDataFolder`; new files get `parents=["appDataFolder"]`, a constant.
 * * **Bounded bodies.** Metadata JSON at most 64 KB, listings at most 1 MB, parsed with a depth limit.
 * * **Errors.** See [DriveErrorKind]. 429, 403 rate limits, 5xx and network failures are retried with a capped backoff; the rest are not.
 * * **Cancelling the coroutine cancels the in-flight call.**
 *
 * This class does no sign in: the caller passes [token], which returns a current access token and is called for every request.
 * Nothing here is wired to the app yet.
 */
class DriveAppData @VisibleForTesting internal constructor(
    private val token: () -> String,
    private val origin: HttpUrl,
    tls: Pair<SSLSocketFactory, X509TrustManager>?,
    private val pause: suspend (Long) -> Unit,
    private val onCanceled: () -> Unit,
) : DriveStore {
    constructor(token: () -> String) : this(token, ORIGIN.toHttpUrl(), null, { delay(it) }, {})

    private val hostGuard = Interceptor { chain ->
        val url = chain.request().url
        if (!url.isHttps || url.host != origin.host || url.port != origin.port || url.username.isNotEmpty() || url.password.isNotEmpty()) {
            throw DriveException(DriveErrorKind.PROTOCOL, message = "Request to a host that is not allowed")
        }
        chain.proceed(chain.request())
    }

    @get:VisibleForTesting internal val client: OkHttpClient = OkHttpClient.Builder()
        .sharedUserAgent()
        .apply { tls?.let { sslSocketFactory(it.first, it.second) } }
        .followRedirects(false)
        .followSslRedirects(false)
        .cache(null)
        .cookieJar(CookieJar.NO_COOKIES)
        .retryOnConnectionFailure(false)
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .addInterceptor(hostGuard)
        .addNetworkInterceptor(hostGuard)
        .build()

    // --- Reads ---

    /** Every file in the hidden folder whose name starts with [namePrefix] (all files when null), following the page tokens. */
    override suspend fun listFiles(namePrefix: String?): List<DriveFile> {
        val found = ArrayList<DriveFile>()
        val seenTokens = HashSet<String>()
        var pageToken: String? = null
        var pages = 0
        do {
            val url = api("/drive/v3/files").newBuilder()
                .addQueryParameter("spaces", SPACE)
                .addQueryParameter("pageSize", "1000")
                .addQueryParameter("fields", "nextPageToken,files(id,name,size,md5Checksum,modifiedTime)")
                .apply { pageToken?.let { addQueryParameter("pageToken", it) } }
                .build()
            val json = send({ get(url) }, setOf(200)) { json(it, LISTING_LIMIT) }
            val files = json.optJSONArray("files")
            for (i in 0 until (files?.length() ?: 0)) {
                val file = readFile(files!!.optJSONObject(i)) ?: throw DriveException(DriveErrorKind.PROTOCOL, message = "Unexpected file entry")
                if (namePrefix == null || file.name.startsWith(namePrefix)) found += file
            }
            if (found.size > MAX_FILES || ++pages > MAX_PAGES) throw DriveException(DriveErrorKind.PROTOCOL, message = "Too many files in the listing")
            pageToken = json.optString("nextPageToken", "").ifEmpty { null }
            if (pageToken != null && !seenTokens.add(pageToken)) throw DriveException(DriveErrorKind.PROTOCOL, message = "The listing repeats a page")
        } while (pageToken != null)
        return found
    }

    /** The account email and Google storage. */
    override suspend fun about(): DriveAbout {
        val url = api("/drive/v3/about").newBuilder().addQueryParameter("fields", "user(emailAddress),storageQuota(limit,usage)").build()
        val json = send({ get(url) }, setOf(200)) { json(it, METADATA_LIMIT) }
        val quota = json.optJSONObject("storageQuota")
        return DriveAbout(
            json.optJSONObject("user")?.optString("emailAddress", "")?.ifEmpty { null },
            quota?.optString("limit", "")?.toLongOrNull(), quota?.optString("usage", "")?.toLongOrNull(),
        )
    }

    /**
     * Writes bytes [range] (or all, when null) of file [id] to [out], at most [maxBytes], and returns how many.
     *
     * A range request must be answered with 206 and a `Content-Range` that starts where [range] starts; a 200 is accepted only
     * for a range that starts at 0. **A broken connection is never retried once a byte has reached [out]**: it throws
     * [DriveErrorKind.PARTIAL] with [DriveException.bytesWritten], and the caller resumes with a range that starts after those bytes.
     * Nothing is written to [out] after the coroutine is cancelled.
     */
    override suspend fun download(id: String, out: OutputStream, maxBytes: Long, range: LongRange?): Long {
        require(maxBytes > 0)
        require(range == null || (range.first >= 0 && range.last >= range.first)) { "Invalid range" }
        val url = api("/drive/v3/files/${fileId(id)}").newBuilder().addQueryParameter("alt", "media").build()
        val expected = if (range == null) maxBytes else minOf(maxBytes, range.last - range.first + 1)
        return send({ get(url).apply { range?.let { header("Range", "bytes=${it.first}-${it.last}") } } }, setOf(200, 206), callTimeoutMs(expected)) { response, cancelled ->
            if (range != null) {
                if (response.code == 200 && range.first > 0) throw DriveException(DriveErrorKind.PROTOCOL, 200, message = "Drive ignored the range")
                if (response.code == 206) {
                    val match = CONTENT_RANGE.matchEntire(response.header("Content-Range").orEmpty())
                    val start = match?.groupValues?.get(1)?.toLongOrNull()
                    val end = match?.groupValues?.get(2)?.toLongOrNull()
                    if (start != range.first || end == null || end > range.last) throw DriveException(DriveErrorKind.PROTOCOL, 206, message = "Unexpected range in the answer")
                }
            } else if (response.code == 206) throw DriveException(DriveErrorKind.PROTOCOL, 206, message = "Unexpected partial answer")
            val body = response.body ?: throw DriveException(DriveErrorKind.PROTOCOL, response.code, message = "Empty download")
            if (body.contentLength() > expected) throw DriveException(DriveErrorKind.TOO_LARGE, response.code, message = "The file is larger than allowed")
            val source = body.source()
            val buffer = Buffer()
            var total = 0L
            try {
                while (true) {
                    val count = source.read(buffer, 64 * 1024)
                    if (count < 0) break
                    if (total + count > expected) throw DriveException(DriveErrorKind.TOO_LARGE, response.code, message = "The file is larger than allowed")
                    if (cancelled.get()) throw IOException("Cancelled")
                    out.write(buffer.readByteArray())
                    total += count
                }
            } catch (e: DriveException) {
                throw e
            } catch (e: IOException) {
                if (total > 0) throw DriveException(DriveErrorKind.PARTIAL, response.code, message = "The download broke after $total bytes", bytesWritten = total)
                throw e
            }
            total
        }
    }

    /** Deletes a file. Returns false when Drive says it is already gone. */
    override suspend fun delete(id: String): Boolean {
        val url = api("/drive/v3/files/${fileId(id)}")
        return try {
            send({ Request.Builder().url(url).delete() }, setOf(200, 204)) { true }
        } catch (e: DriveException) {
            if (e.kind == DriveErrorKind.NOT_FOUND) false else throw e
        }
    }

    // --- Resumable uploads ---

    /**
     * Starts a resumable upload of [size] bytes into the hidden folder and returns the session address. The address is checked
     * before it is returned. Store it, with the caller's [ResumeToken], to resume after a restart.
     */
    override suspend fun startUpload(name: String, size: Long): String {
        require(NAME.matches(name) && size > 0)
        val url = origin.newBuilder().encodedPath("/upload/drive/v3/files").addQueryParameter("uploadType", "resumable")
            .addQueryParameter("fields", FILE_FIELDS).build()
        val metadata = JSONObject().put("name", name).put("parents", org.json.JSONArray().put(SPACE)).toString()
        return send({
            Request.Builder().url(url).post(metadata.toRequestBody(JSON))
                .header("X-Upload-Content-Type", "application/octet-stream").header("X-Upload-Content-Length", size.toString())
        }, setOf(200)) { response ->
            val location = response.header("Location") ?: throw DriveException(DriveErrorKind.PROTOCOL, response.code, message = "No upload session address")
            sessionUrl(location).toString()
        }
    }

    /** Asks Drive how much of the upload it holds (a `Content-Range` of "bytes", a star, a slash and the total). */
    override suspend fun uploadStatus(sessionUri: String, total: Long): UploadStatus {
        require(total > 0)
        val url = sessionUrl(sessionUri)
        return send({ Request.Builder().url(url).put(EMPTY).header("Content-Range", "bytes */$total") }, setOf(200, 201, 308)) { response ->
            uploadStatusOf(response, total)
        }
    }

    /** Sends [length] bytes of [bytes] as bytes [offset] to `offset + length - 1` of [total]. */
    suspend fun uploadPart(sessionUri: String, offset: Long, total: Long, bytes: ByteArray, length: Int): UploadStatus {
        require(length in 1..bytes.size && offset >= 0 && offset + length <= total)
        val url = sessionUrl(sessionUri)
        val body = bytes.toRequestBody(OCTETS, 0, length)
        return send({ Request.Builder().url(url).put(body).header("Content-Range", "bytes $offset-${offset + length - 1}/$total") }, setOf(200, 201, 308), callTimeoutMs(length.toLong())) { response ->
            uploadStatusOf(response, total)
        }
    }

    /**
     * Streams the rest of an upload from where Drive says it stands. [openAt] opens the plaintext (the sealed stream the caller
     * regenerates, per [BackupVault.sealBlob]) at a byte offset of the stream; this client only sends the bytes it is given.
     * Parts are 8 MiB. A part Drive saves only in part is sent again from the saved offset.
     */
    override suspend fun upload(sessionUri: String, total: Long, openAt: (Long) -> InputStream): DriveFile {
        var status = uploadStatus(sessionUri, total)
        var stalls = 0
        var best = (status as? UploadStatus.Incomplete)?.received ?: 0L
        var sends = 0
        val maxSends = (total + PART_BYTES - 1) / PART_BYTES + MAX_STALLS + 1
        val buffer = ByteArray(PART_BYTES)
        try {
            while (true) {
                val received = when (val current = status) {
                    is UploadStatus.Complete -> return current.file
                    is UploadStatus.Incomplete -> current.received
                }
                if (received >= total) throw DriveException(DriveErrorKind.PROTOCOL, message = "Drive holds all bytes but did not finish the upload")
                val length = minOf(PART_BYTES.toLong(), total - received).toInt()
                openAt(received).use { stream ->
                    var filled = 0
                    while (filled < length) {
                        val count = stream.read(buffer, filled, length - filled)
                        if (count < 0) throw DriveException(DriveErrorKind.PROTOCOL, message = "The data to upload is shorter than announced")
                        filled += count
                    }
                }
                if (++sends > maxSends) throw DriveException(DriveErrorKind.PROTOCOL, message = "The upload is not making progress")
                status = uploadPart(sessionUri, received, total, buffer, length)
                if (status is UploadStatus.Incomplete) {
                    // Progress means a new high-water mark: a server that jumps back and forth cannot keep the upload alive.
                    if (status.received > best) { best = status.received; stalls = 0 } else stalls++
                    if (stalls >= MAX_STALLS) throw DriveException(DriveErrorKind.PROTOCOL, message = "The upload is not making progress")
                }
            }
        } finally {
            buffer.fill(0)
        }
    }

    /** Uploads [bytes] as a new file: a one part resumable upload. */
    override suspend fun uploadBytes(name: String, bytes: ByteArray): DriveFile {
        val session = startUpload(name, bytes.size.toLong())
        return upload(session, bytes.size.toLong()) { bytes.inputStream(it.toInt(), bytes.size - it.toInt()) }
    }

    // --- Plumbing ---

    private fun api(path: String): HttpUrl = origin.newBuilder().encodedPath(path).build()

    private fun get(url: HttpUrl) = Request.Builder().url(url).get()

    private fun fileId(id: String): String {
        require(FILE_ID.matches(id)) { "Invalid file id" }
        return id
    }

    /** A session address Drive handed out: HTTPS, Google's host and port, no credentials, the upload path and an upload id. */
    private fun sessionUrl(address: String): HttpUrl {
        val url = address.toHttpUrlOrNull()
        val ok = url != null && url.isHttps && url.host == origin.host && url.port == origin.port && url.username.isEmpty() && url.password.isEmpty() &&
            url.encodedPath == "/upload/drive/v3/files" && url.fragment == null && !url.queryParameter("upload_id").isNullOrEmpty() &&
            url.queryParameterNames.all { it in SESSION_PARAMETERS } && url.queryParameterValues("upload_id").size == 1 &&
            url.queryParameterValues("uploadType").all { it == "resumable" }
        if (!ok) throw DriveException(DriveErrorKind.UNTRUSTED_URL, message = "Refused an upload address that is not Google's")
        return url!!
    }

    private fun String.toHttpUrlOrNull(): HttpUrl? = try { toHttpUrl() } catch (_: IllegalArgumentException) { null }

    private fun uploadStatusOf(response: Response, total: Long): UploadStatus {
        if (response.code == 308) {
            val range = response.header("Range")
            val received = if (range == null) 0L else RANGE.matchEntire(range)?.groupValues?.get(1)?.toLongOrNull()?.plus(1)
                ?: throw DriveException(DriveErrorKind.PROTOCOL, 308, message = "Unexpected upload range")
            if (received > total) throw DriveException(DriveErrorKind.PROTOCOL, 308, message = "Unexpected upload range")
            return UploadStatus.Incomplete(received)
        }
        val file = readFile(json(response, METADATA_LIMIT)) ?: throw DriveException(DriveErrorKind.PROTOCOL, response.code, message = "Unexpected upload answer")
        return UploadStatus.Complete(file)
    }

    private fun callTimeoutMs(bytes: Long): Long = callTimeoutFor(bytes)

    private suspend fun <T> send(build: () -> Request.Builder, accepted: Set<Int>, timeoutMs: Long = BASE_CALL_MS, handle: (Response) -> T): T =
        send(build, accepted, timeoutMs) { response, _ -> handle(response) }

    /**
     * Sends the request built by [build] (a fresh one per attempt, so a refreshed token is used) and hands an accepted answer to [handle],
     * which also gets a flag that turns true once the coroutine is cancelled. Retries 429, 403 rate limits, 5xx and network failures.
     */
    private suspend fun <T> send(build: () -> Request.Builder, accepted: Set<Int>, timeoutMs: Long, handle: (Response, AtomicBoolean) -> T): T {
        var attempt = 0
        while (true) {
            attempt++
            val request = build().header("Authorization", "Bearer ${token()}").build()
            var failure: DriveException
            try {
                val call = client.newCall(request).apply { timeout().timeout(timeoutMs, TimeUnit.MILLISECONDS) }
                val outcome = call.executeAndRead { response, cancelled ->
                    if (response.code in accepted) Outcome(handle(response, cancelled), null) else Outcome(null, failureOf(response))
                }
                if (outcome.failure == null) {
                    @Suppress("UNCHECKED_CAST")
                    return outcome.value as T
                }
                failure = outcome.failure
            } catch (e: DriveException) {
                if (e.kind != DriveErrorKind.SERVER && e.kind != DriveErrorKind.NETWORK && e.kind != DriveErrorKind.RATE) throw e
                failure = e
            } catch (e: CancellationException) {
                throw e
            } catch (_: IOException) {
                failure = DriveException(DriveErrorKind.NETWORK, message = "Could not reach Google Drive")
            }
            val retryable = failure.kind == DriveErrorKind.RATE || failure.kind == DriveErrorKind.SERVER || failure.kind == DriveErrorKind.NETWORK
            if (!retryable || attempt >= MAX_ATTEMPTS) throw failure
            pause(failure.retryAfterMs ?: backoff(attempt))
        }
    }

    /** 1, 2, 4 s (30 s cap), with jitter: between half and all of it, so many phones do not retry in step. */
    private fun backoff(attempt: Int): Long {
        val full = minOf(BASE_BACKOFF_MS shl (attempt - 1), MAX_BACKOFF_MS)
        return full / 2 + ThreadLocalRandom.current().nextLong(full / 2 + 1)
    }

    private fun failureOf(response: Response): DriveException {
        val code = response.code
        return when {
            response.isRedirect || code in 300..399 -> DriveException(DriveErrorKind.REDIRECT, code, message = "Refused a redirect from Google Drive ($code)")
            code == 401 -> DriveException(DriveErrorKind.AUTH, code, message = "Google Drive did not accept the sign in (401)")
            code == 403 -> when (reason(response)) {
                "storageQuotaExceeded" -> DriveException(DriveErrorKind.QUOTA, code, message = "Your Google storage is full (403)")
                "userRateLimitExceeded", "rateLimitExceeded", "sharingRateLimitExceeded", "dailyLimitExceeded", "quotaExceeded" ->
                    DriveException(DriveErrorKind.RATE, code, retryAfter(response), "Google Drive asked to slow down (403)")
                else -> DriveException(DriveErrorKind.PERMISSION, code, message = "Google Drive refused the request (403)")
            }
            code == 429 -> DriveException(DriveErrorKind.RATE, code, retryAfter(response), "Google Drive asked to slow down (429)")
            code == 404 || code == 410 -> DriveException(
                if (response.request.method == "PUT") DriveErrorKind.SESSION_EXPIRED else DriveErrorKind.NOT_FOUND, code, message = "Not found on Google Drive ($code)",
            )
            code in 500..599 || code == 408 -> DriveException(DriveErrorKind.SERVER, code, message = "Google Drive had an error ($code)")
            else -> DriveException(DriveErrorKind.PROTOCOL, code, message = "Unexpected answer from Google Drive ($code)")
        }
    }

    /** The wait Google asked for, capped at [MAX_RETRY_AFTER_MS]. Null when it asked for none, so the backoff decides. A negative or huge value waits the cap. */
    private fun retryAfter(response: Response): Long? {
        val header = response.header("Retry-After") ?: return null
        val trimmed = header.trim()
        val seconds = trimmed.toLongOrNull() ?: if (trimmed.isNotEmpty() && trimmed.all { it.isDigit() }) Long.MAX_VALUE else null // too many digits for a Long: huge
        if (seconds != null) return if (seconds < 0 || seconds > MAX_RETRY_AFTER_MS / 1000) MAX_RETRY_AFTER_MS else seconds * 1000
        val date = response.headers.getDate("Retry-After") ?: return null
        return (date.time - System.currentTimeMillis()).coerceIn(0, MAX_RETRY_AFTER_MS)
    }

    /** The first error reason of a 403 body, or null. Never read beyond the metadata bound. */
    private fun reason(response: Response): String? = try {
        json(response, METADATA_LIMIT).optJSONObject("error")?.optJSONArray("errors")?.optJSONObject(0)?.optString("reason", "")?.ifEmpty { null }
    } catch (_: DriveException) {
        null
    }

    private fun readFile(json: JSONObject?): DriveFile? {
        json ?: return null
        val id = json.optString("id", "")
        val name = json.optString("name", "")
        if (!FILE_ID.matches(id) || name.isEmpty() || name.length > 200) return null
        return DriveFile(id, name, json.optString("size", "").toLongOrNull(), json.optString("md5Checksum", "").ifEmpty { null }, json.optString("modifiedTime", "").ifEmpty { null })
    }

    /** A bounded, depth limited JSON object from the response body. */
    private fun json(response: Response, limit: Int): JSONObject {
        val body = response.body ?: throw DriveException(DriveErrorKind.PROTOCOL, response.code, message = "Empty answer from Google Drive")
        if (body.contentLength() > limit) throw DriveException(DriveErrorKind.TOO_LARGE, response.code, message = "Answer from Google Drive is too large")
        val source = body.source()
        val buffer = Buffer()
        var total = 0L
        while (true) {
            val count = source.read(buffer, 8192)
            if (count < 0) break
            total += count
            if (total > limit) throw DriveException(DriveErrorKind.TOO_LARGE, response.code, message = "Answer from Google Drive is too large")
        }
        val text = buffer.readUtf8()
        // The strict shared check first: org.json is lenient (single quotes, comments) and overflows its stack on deep nesting.
        when (JsonGuard.problem(text, MAX_JSON_DEPTH)) {
            JsonGuard.Problem.TOO_DEEP -> throw DriveException(DriveErrorKind.PROTOCOL, response.code, message = "Answer from Google Drive is nested too deeply")
            JsonGuard.Problem.UNBALANCED, JsonGuard.Problem.UNSUPPORTED -> throw DriveException(DriveErrorKind.PROTOCOL, response.code, message = "Unreadable answer from Google Drive")
            null -> Unit
        }
        return try {
            JsonGuard.objectValue(text)
        } catch (_: JSONException) {
            throw DriveException(DriveErrorKind.PROTOCOL, response.code, message = "Unreadable answer from Google Drive")
        } catch (_: StackOverflowError) {
            throw DriveException(DriveErrorKind.PROTOCOL, response.code, message = "Answer from Google Drive is nested too deeply")
        }
    }

    private class Outcome(val value: Any?, val failure: DriveException?)

    /**
     * Runs the call and reads what [read] needs from the answer, body included, on the IO pool. Cancelling the coroutine cancels the
     * OkHttp call, which also stops a body read that is blocked on the network.
     */
    private suspend fun <R> Call.executeAndRead(read: (Response, AtomicBoolean) -> R): R = suspendCancellableCoroutine { continuation ->
        val cancelled = AtomicBoolean(false)
        continuation.invokeOnCancellation {
            cancelled.set(true)
            cancel()
            if (isCanceled()) onCanceled()
        }
        IO.execute {
            try {
                val result = execute().use { read(it, cancelled) }
                if (continuation.isActive) continuation.resume(result)
            } catch (e: Throwable) {
                if (continuation.isActive) continuation.resumeWithException(e)
            }
        }
    }

    companion object {
        /**
         * The time one call may take: a floor of 60 s for the round trip plus the time [bytes] need at 32 KiB/s, capped at an hour.
         * An 8 MiB part gets about 5 minutes. A link slower than 32 KiB/s times a part out, the call fails as NETWORK and the
         * caller can start again; the uploaded part is not lost, because Drive keeps what it received.
         */
        @VisibleForTesting internal fun callTimeoutFor(bytes: Long): Long = (BASE_CALL_MS + bytes.coerceAtLeast(0) * 1000 / MIN_BYTES_PER_SECOND).coerceAtMost(MAX_CALL_MS)

        /** The only host this client talks to. */
        const val ORIGIN = "https://www.googleapis.com"
        const val SPACE = "appDataFolder"
        const val METADATA_LIMIT = 64 * 1024
        const val LISTING_LIMIT = 1024 * 1024
        const val PART_BYTES = 8 * 1024 * 1024
        const val MAX_ATTEMPTS = 4
        const val BASE_BACKOFF_MS = 1_000L
        const val MAX_BACKOFF_MS = 30_000L
        const val MAX_RETRY_AFTER_MS = 60_000L
        private val IO = Dispatchers.IO.asExecutor()
        private const val MAX_JSON_DEPTH = 8
        private const val MAX_PAGES = 200
        private const val MAX_FILES = 100_000
        private const val MAX_STALLS = 3
        private const val BASE_CALL_MS = 60_000L
        private const val MAX_CALL_MS = 3_600_000L
        private const val MIN_BYTES_PER_SECOND = 32L * 1024
        private val SESSION_PARAMETERS = setOf("upload_id", "uploadType", "fields")
        private val CONTENT_RANGE = Regex("bytes (\\d{1,18})-(\\d{1,18})/(?:\\d{1,18}|\\*)")
        private const val FILE_FIELDS = "id,name,size,md5Checksum,modifiedTime"
        private val NAME = Regex("[A-Za-z0-9._-]{1,128}")
        private val FILE_ID = Regex("[A-Za-z0-9_-]{1,128}")
        private val RANGE = Regex("bytes=0-(\\d{1,18})")
        private val JSON = "application/json; charset=utf-8".toMediaType()
        private val OCTETS = "application/octet-stream".toMediaType()
        private val EMPTY: RequestBody = ByteArray(0).toRequestBody(OCTETS)
    }
}

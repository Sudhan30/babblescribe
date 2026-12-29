package dev.sudharsana.babbleflow

import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.net.InetSocketAddress
import java.util.UUID
import javax.crypto.KeyGenerator

/** Hardening of the shared origin list (follow up to the delta review of the shared origin fixes). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SharedOriginHardeningTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val dir = File(System.getProperty("java.io.tmpdir"), "soh-${UUID.randomUUID()}")
    private val key = KeyGenerator.getInstance("AES").generateKey()
    @Before fun setUp() { dir.mkdirs() }
    @After fun tearDown() { dir.deleteRecursively() }

    // ---- 1: an upload under way counts as synced ----

    @Test fun `the phone record names the server before the first request of an upload`() {
        // The play flavor refuses plain HTTP, and this test talks to a local server over it. The oss flavor runs it.
        org.junit.Assume.assumeTrue(Distribution.allowPlainHttp)
        val store = VoiceRecordingStore(File(dir, "lib"), AesHistoryCipher { key })
        store.create("r1", 16000); store.append("r1", ByteArray(9600)); store.modify("r1") { it.copy(status = "complete") }
        var seenAtFirstPost: String? = null
        val server = com.sun.net.httpserver.HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            val body: ByteArray = when {
                ex.requestURI.path.endsWith("/capabilities") -> "{\"recording_library\":true}".toByteArray()
                else -> { seenAtFirstPost = store.get("r1").serverUrl; ex.sendResponseHeaders(500, -1); ex.close(); return@createContext }
            }
            ex.sendResponseHeaders(200, body.size.toLong()); ex.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            val client = VoiceServerClient(app, ServerConfig(base, allowHttp = true, allowNoKey = true), "k")
            runCatching { runBlocking { client.sync(store, "r1") } }
            assertEquals("the record already named this server when the first POST arrived", client.serverUrl, seenAtFirstPost)
            assertEquals(client.serverUrl, store.get("r1").serverUrl)
            // So a delete that reads it now sees a copy may exist.
            assertFalse(NoteDeletion.canForgetOrigin(store.get("r1"), alsoServer = false))
        } finally { server.stop(0) }
    }

    // ---- 2: a restore skips what is queued for server delete ----

    @Test fun `a restore skips recordings queued for server delete`() {
        val queue = VoiceRecordingStore(File(dir, "voice-deletions"), AesHistoryCipher { key })
        queue.importMember("gone-1", "manifest", "{}".toByteArray())
        val remote = listOf("gone-1", "keep-1", "keep-2").map { VoiceRecording(it, 1, 16000) }
        val queued = VoiceDeletionQueue.queuedIds(queue)
        assertEquals(setOf("gone-1"), queued)
        assertEquals(listOf("keep-1", "keep-2"), VoiceDeletionQueue.restorable(remote, queued).map { it.id })
        assertEquals("an empty queue restores everything", 3, VoiceDeletionQueue.restorable(remote, emptySet()).size)
    }

    // ---- 3: only bad JSON is corruption ----

    @Test fun `an IO error reading the origin list is not corruption and fails closed`() {
        val list = ShareJobs(File(dir, "share-jobs.json"))
        File(dir, "share-origins.json").mkdirs()   // a directory where the file should be: reading it is an IO error
        assertThrows(Exception::class.java) { list.origin("x") }
        assertFalse("nothing was set aside", list.originsUnreadable()); assertTrue(File(dir, "share-origins.json").isDirectory)
        val h = TranscriptRepository(app, TranscriptStore(TranscriptDatabase(app, "soh-${UUID.randomUUID()}.db"), AesHistoryCipher { key }), null, null)
        ShareJobs.resetForTest(); File(app.noBackupFilesDir, "share-jobs.json").delete()
        File(app.noBackupFilesDir, "share-origins.json").deleteRecursively(); File(app.noBackupFilesDir, "share-origins.json").mkdirs()
        assertEquals("a list that cannot be read is never the user's own voice", TranscriptSource.SHARED_LOCAL, SharedSources.of(h, app, "nobody", "nobody"))
        File(app.noBackupFilesDir, "share-origins.json").deleteRecursively(); ShareJobs.resetForTest()
    }

    @Test fun `Delete all history never deletes the origin list, set aside or not, and keeps the origin of a synced shared recording`() {
        val noteStore = TranscriptRepository(app, TranscriptStore(TranscriptDatabase(app, "soh-da-${UUID.randomUUID()}.db"), AesHistoryCipher { key }), null, null)
        val library = VoiceRecordingStore(File(dir, "voice-library"), AesHistoryCipher { key })
        val meetings = MeetingStore(MeetingDatabase(app, "soh-m-${UUID.randomUUID()}.db"), AesHistoryCipher { key })
        val list = ShareJobs(File(dir, "share-jobs.json"))
        for (id in listOf("synced", "local")) { library.create(id, 16000); library.append(id, ByteArray(9600)); library.modify(id) { it.copy(status = "complete", serverUrl = if (id == "synced") "http://s.test/v1" else "", syncedChunks = if (id == "synced") 1 else 0) } }
        assertTrue(list.add(ShareJob("synced", ShareDestination.NO_CLOUD, "en", 1))); list.remove("synced")
        assertTrue(list.add(ShareJob("local", ShareDestination.NO_CLOUD, "en", 2))); list.remove("local")
        // No server is paired in this test: it must not matter.
        assertNull(runBlocking { NoteDeletion.deleteAll(noteStore, library, meetings, studio = { null }, forgetOrigins = { list.forgetOrigins(it, keepJobs = true) }) })
        assertEquals("a synced recording keeps its origin through Delete all", TranscriptSource.SHARED_LOCAL, list.origin("synced"))
        assertNull("one never synced loses it", list.origin("local"))
        assertTrue(File(dir, "share-origins.json").exists())
        // An origin list that was set aside stays set aside: nothing here deletes it.
        File(dir, "share-origins.json").writeText("garbage")
        assertEquals(TranscriptSource.SHARED_LOCAL, list.origin("anything")); assertTrue(File(dir, "share-origins.corrupt").exists())
        assertNull(runBlocking { NoteDeletion.deleteAll(noteStore, library, meetings, studio = { null }, forgetOrigins = { list.forgetOrigins(it, keepJobs = true) }) })
        assertTrue(list.originsUnreadable()); assertTrue(File(dir, "share-origins.corrupt").exists())
    }

    // ---- an archive restore may bring back a recording that a server holds ----

    @Test fun `a recording restored from an archive is marked as maybe on a server, and a phone only delete keeps its origin`() {
        val library = VoiceRecordingStore(File(dir, "voice-library"), AesHistoryCipher { key })
        val origin = VoiceRecordingStore(File(dir, "origin-lib"), AesHistoryCipher { key })
        origin.create("arch", 48000); origin.append("arch", ByteArray(960)); origin.update(origin.get("arch").copy(createdAt = 1_700_000_000_000, status = "saved", serverUrl = "http://s.test/v1", syncedChunks = 1))
        assertFalse(ServerCopyMarks.has(library, "arch"))
        RecordingStaging(library).use { staging ->
            origin.members(origin.get("arch")).forEach { (name, bytes) -> staging.importMember("arch/$name", bytes) }
            assertEquals(1, staging.commit("restored"))
        }
        assertEquals("the restore keeps the server name and resets the uploaded count", "http://s.test/v1" to 0, library.get("arch").let { it.serverUrl to it.syncedChunks })
        assertTrue(ServerCopyMarks.has(library, "arch"))
        assertFalse("not forgotten on a phone only delete", NoteDeletion.canForgetOrigin(library.get("arch"), alsoServer = false, mayBeOnServer = ServerCopyMarks.has(library, "arch")))
        assertTrue("forgotten when the user also deletes the server copy", NoteDeletion.canForgetOrigin(library.get("arch"), alsoServer = true, mayBeOnServer = true))
        assertFalse(ServerCopyMarks.has(library, "other"))
    }

    @Test fun `a mark that cannot be written stops that recording from being restored, and a repeat restore adds it`() {
        val library = VoiceRecordingStore(File(dir, "voice-library"), AesHistoryCipher { key })
        assertFalse(ServerCopyMarks.mark(library, "m1") { _, _ -> throw java.io.IOException("disk full") })
        assertFalse(ServerCopyMarks.has(library, "m1"))
        assertTrue(ServerCopyMarks.mark(library, "m1")); assertTrue(ServerCopyMarks.mark(library, "m1"))
        // The archive path: the mark cannot be written, so the restore refuses that recording instead of resetting its uploaded count unmarked.
        val origin = VoiceRecordingStore(File(dir, "origin-lib2"), AesHistoryCipher { key })
        origin.create("blocked", 48000); origin.append("blocked", ByteArray(960)); origin.update(origin.get("blocked").copy(createdAt = 1_700_000_000_000, status = "saved", serverUrl = "http://s.test/v1", syncedChunks = 1))
        val error = assertThrows(RestoreIncompleteException::class.java) {
            RecordingStaging(library, mark = { false }).use { staging ->
                origin.members(origin.get("blocked")).forEach { (name, bytes) -> staging.importMember("blocked/$name", bytes) }
                staging.commit("restored")
            }
        }
        assertEquals(1, error.failed)
        // What the screen shows comes from the resources, with the right plural, not from the exception text.
        assertEquals("1 recording could not be restored. Restore again to add it.", error.userProblem(app))
        assertEquals("2 recordings could not be restored. Restore again to add them.", RestoreIncompleteException(2).userProblem(app))
        assertFalse("the recording was not restored", library.exists("blocked"))
        RecordingStaging(library).use { staging ->
            origin.members(origin.get("blocked")).forEach { (name, bytes) -> staging.importMember("blocked/$name", bytes) }
            assertEquals("a repeat restore adds it", 1, staging.commit("restored"))
        }
        assertTrue(ServerCopyMarks.has(library, "blocked"))
    }

    @Test fun `an unreadable marks list answers yes for every recording and a failed re-read keeps the origin`() {
        val library = VoiceRecordingStore(File(dir, "voice-library"), AesHistoryCipher { key })
        File(dir, "may-be-on-server.json").writeText("nonsense")
        assertTrue(ServerCopyMarks.has(library, "whatever"))
        assertFalse("a record that cannot be read again is not known to be unsynced", NoteDeletion.canForgetOrigin(null, alsoServer = false))
        assertFalse(NoteDeletion.canForgetOrigin(null, alsoServer = true))
    }

    // ---- 4: the job list is read before the origins ----

    @Test fun `forgetting origins with keepJobs does not drop an origin that reading the job list backfills`() {
        val first = ShareJobs(File(dir, "share-jobs.json"))
        first.add(ShareJob("j", ShareDestination.NO_CLOUD, "en", 1)); first.add(ShareJob("other", ShareDestination.FLOW, "en", 2))
        // An older job list: "j" has no origin on disk any more; "x" is an origin with no job.
        File(dir, "share-origins.json").writeText("{\"other\":\"shared\",\"x\":\"shared\"}")
        val fresh = ShareJobs(File(dir, "share-jobs.json"))   // nothing is read yet
        fresh.forgetOrigins(listOf("x"), keepJobs = true)
        val after = ShareJobs(File(dir, "share-jobs.json"))
        assertEquals("the backfilled origin of the job survived the write", TranscriptSource.SHARED_LOCAL, after.origin("j"))
        assertNull(after.origin("x")); assertEquals(TranscriptSource.SHARED, after.origin("other"))
    }
}

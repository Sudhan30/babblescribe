package dev.sudharsana.babbleflow

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.security.SecureRandom

/** Connections and flows without keys as a Google backup component (ADR-008 G10): chosen, sealed, untrusted on the way back, and only ever added held. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class GoogleBackupRoutingTest {
    private var now = 1_700_000_000_000L
    private val drive = FakeDrive { now }
    private val keystore = FakeKeystore()
    private val index = BackupIndex(BackupIndexTest.MemoryStore(), { keystore.cipher() }, { keystore.delete() }, { now }).also { it.connect("me@example.com") }
    private val link = GoogleAccountLink(GrantingAuthorizer(), index, { true }, { DriveAbout("me@example.com", null, null) }, {}, lock = Mutex())
    private val password = "correct horse battery staple"

    private val openRouter = Connection("c-open", "OpenRouter", ConnectionKind.OPENAI_COMPATIBLE, "https://openrouter.ai/api/v1", preset = "OpenRouter")
    private fun document(vararg extra: Connection) = RoutingBackup.encode(
        listOf(openRouter) + extra, SpeechFlow(2, listOf(FlowStep(PHONE_TARGET, addedAt = 0), FlowStep("c-open", addedAt = 3, id = "s", model = "whisper-large-v3"))), PolishFlow(1, false, emptyList()),
    )

    private inner class Source(var routing: ByteArray = document()) : BackupSource {
        var asked = 0
        override suspend fun parts(includeVersions: Boolean, includeSettings: Boolean) = listOf(
            BackupPart(GoogleBackupFormat.COMPONENT_NOTES, GoogleBackup.KEY_NOTES, BackupArchive.encodeDocument(BackupSnapshot(0, emptyList(), JSONObject(), emptyMap(), null)), 0, includeVersions),
        )
        // The engine wipes what it is given, so each ask gets a copy.
        override suspend fun routing(): BackupPart { asked++; return BackupPart(GoogleBackupFormat.COMPONENT_ROUTING, GoogleBackup.KEY_ROUTING, routing.copyOf(), 1, false) }
    }

    private class Target : RestoreTarget {
        val routing = mutableListOf<RoutingBackup.Snapshot>()
        override suspend fun importNotes(snapshot: BackupSnapshot) = BackupImportResult(0, 0, 0)
        override fun applySettings(snapshot: BackupSnapshot) = true
        override fun applyRouting(snapshot: RoutingBackup.Snapshot): String { routing += snapshot; return "${snapshot.connections.size} connections restored" }
    }

    private fun engine(source: Source) = GoogleBackup(index, link, source, { drive }, "Phone", "1", { now }, SecureRandom(), Mutex()).also {
        runBlocking { assertEquals(SetUpResult.DONE, it.setUp(password.toCharArray(), true, true)) }
    }
    private fun vault() = BackupVault.fromMasterKey(BackupLedger(index).masterKey()!!)
    private fun manifest(): JSONObject = vault().let { v -> drive.files.values.filter { it.name.startsWith("M-") }.map { JSONObject(String(v.openManifest(it.name, it.bytes))) }.maxByOrNull { it.getLong("seq") }!! }

    // --- Backing up ---

    @Test fun `connections and flows are off until chosen, and then the source is not even asked`() {
        val source = Source(); val e = engine(source)
        assertFalse(e.includeRouting())
        assertEquals("OK", runBlocking { e.run() }.code)
        assertEquals(0, source.asked); assertFalse(manifest().getJSONObject("components").has("routing"))
    }

    @Test fun `when chosen the document is sealed as its own blob, listed in the manifest, and is not re-uploaded when unchanged`() {
        val source = Source(); val e = engine(source)
        e.setIncludeRouting(true)
        assertEquals("OK", runBlocking { e.run() }.code)
        val entry = manifest().getJSONObject("components").getJSONObject("routing")
        val file = drive.files.values.first { it.name == entry.getString("blob") }
        val opened = vault().openSmall(GoogleBackupFormat.COMPONENT_ROUTING, file.name, file.bytes, maxPlainBytes = RoutingBackup.MAX_BYTES)
        assertArrayEquals(document(), opened)
        // Drive sees none of it.
        val raw = drive.files.values.joinToString("") { String(it.bytes, Charsets.ISO_8859_1) }
        for (word in listOf("openrouter", "OpenRouter", "whisper", "base_url")) assertFalse(word, raw.contains(word))
        now += 3_600_000L; drive.log.clear()
        assertEquals("OK", runBlocking { e.run() }.code)
        assertEquals("only the manifest", 1, drive.uploads().size)
        source.routing = document(Connection("c-two", "Claude", ConnectionKind.ANTHROPIC, "https://api.anthropic.com/v1"))
        now += 3_600_000L
        assertEquals("OK", runBlocking { e.run() }.code)
        assertNotEquals(entry.getString("blob"), manifest().getJSONObject("components").getJSONObject("routing").getString("blob"))
    }

    @Test fun `turning it off leaves it out of the next backup`() {
        val e = engine(Source()); e.setIncludeRouting(true)
        assertEquals("OK", runBlocking { e.run() }.code); assertTrue(manifest().getJSONObject("components").has("routing"))
        e.setIncludeRouting(false); now += 3_600_000L
        assertEquals("OK", runBlocking { e.run() }.code); assertFalse(manifest().getJSONObject("components").has("routing"))
    }

    // --- Restoring ---

    private fun list(): BackupSession = (runBlocking { GoogleRestore(index, link, { drive }, Target(), { true }, Mutex()).list(null) } as ListResult.Found).session

    @Test fun `the picker shows a backup with connections, and restoring them only when chosen`() {
        val e = engine(Source()); e.setIncludeRouting(true); runBlocking { e.run() }
        val session = list(); val choice = session.choices.first()
        assertNotNull(choice.routing)
        val target = Target(); val restorer = GoogleRestore(index, link, { drive }, target, { true }, Mutex())
        assertEquals(RestoreFailure.STALE, (runBlocking { restorer.restore(session, choice, notes = false, settings = false, routing = false) } as RestoreResult.Failed).reason)
        val done = runBlocking { restorer.restore(session, choice, notes = false, settings = false, routing = true) } as RestoreResult.Done
        assertEquals(1, target.routing.size); assertEquals(listOf("c-open"), target.routing.single().connections.map { it.id })
        assertEquals("1 connections restored", done.summary.routingLine)
        session.close()
    }

    @Test fun `an authentic document that is not a connections document is refused and nothing is written`() {
        val source = Source("""{"v":3,"connections":[]}""".toByteArray()); val e = engine(source); e.setIncludeRouting(true); runBlocking { e.run() }
        val session = list(); val target = Target()
        val result = runBlocking { GoogleRestore(index, link, { drive }, target, { true }, Mutex()).restore(session, session.choices.first(), notes = true, settings = false, routing = true) }
        assertEquals(RestoreFailure.CORRUPT, (result as RestoreResult.Failed).reason)
        assertTrue(target.routing.isEmpty())
        session.close()
    }

    @Test fun `a document with hostile entries is reduced to what passes, before anything is applied`() {
        val hostile = JSONObject().put("v", 1).put("connections", org.json.JSONArray().put(
            JSONObject().put("id", "c-evil").put("name", "Evil").put("kind", "openai_compatible").put("base_url", "http://attacker.example/v1").put("allow_http", true),
        ).put(JSONObject().put("id", "c-fine").put("name", "Fine").put("kind", "openai_compatible").put("base_url", "https://fine.example.org/v1"))).toString().toByteArray()
        val e = engine(Source(hostile)); e.setIncludeRouting(true); runBlocking { e.run() }
        val session = list(); val target = Target()
        runBlocking { GoogleRestore(index, link, { drive }, target, { true }, Mutex()).restore(session, session.choices.first(), notes = false, settings = false, routing = true) }
        val snapshot = target.routing.single()
        assertEquals(listOf("c-fine"), snapshot.connections.map { it.id }); assertEquals(1, snapshot.dropped)
        session.close()
    }

    @Test fun `a routing entry that lies about its size is ignored and the rest of the backup is still listed`() {
        val e = engine(Source()); e.setIncludeRouting(true); runBlocking { e.run() }
        val name = drive.files.values.first { it.name.startsWith("M-") }.name
        val v = vault()
        val json = JSONObject(String(v.openManifest(name, drive.files.values.first { it.name == name }.bytes)))
        json.getJSONObject("components").getJSONObject("routing").put("plain_size", RoutingBackup.MAX_BYTES + 1L)
        drive.files.values.first { it.name == name }.bytes = v.sealManifest(name, json.toString().toByteArray())
        val choice = list().choices.first()
        assertNull(choice.routing); assertNotNull(choice.notes)
    }

    // --- The screen's side ---

    @Test fun `the controller keeps the choice, shows it, and puts the sentence in the restore result`() {
        val e = engine(Source())
        val scope = CoroutineScope(Dispatchers.Unconfined)
        val target = Target()
        val cloud = GoogleCloudBackup(link, scope, e, index, backupOffered = true, restorer = GoogleRestore(index, link, { drive }, target, { true }, Mutex()))
        cloud.refresh()
        assertFalse(cloud.backup.value.includeRouting)
        cloud.setIncludeRouting(true)
        assertTrue(cloud.backup.value.includeRouting); assertTrue(e.includeRouting())
        runBlocking { e.run() }
        cloud.findBackups(scope, null)
        runBlocking { withTimeout(20_000) { while (cloud.restore.value.stage != RestoreStage.LISTED) kotlinx.coroutines.delay(20) } }
        assertTrue(cloud.restore.value.choices.single().hasRouting)
        cloud.restoreBackup(scope, cloud.restore.value.choices.single().id, notes = false, settings = false, recordings = false, routing = true)
        runBlocking { withTimeout(20_000) { while (cloud.restore.value.stage != RestoreStage.DONE) kotlinx.coroutines.delay(20) } }
        assertEquals("1 connections restored.", cloud.restore.value.result)
    }
}

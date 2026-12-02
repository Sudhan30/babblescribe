package dev.sudharsana.babbleflow

import android.content.Context
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.security.SecureRandom
import java.util.UUID
import javax.crypto.KeyGenerator

/** Snippets travel in the Google backup's Settings component under the same rules as the file backup (audit #112 L1). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class GoogleBackupSnippetsTest {
    private val app: Context get() = RuntimeEnvironment.getApplication()
    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private lateinit var repo: TranscriptRepository

    @Before fun setUp() {
        app.appPrefs().edit().clear().commit()
        repo = TranscriptRepository(app, TranscriptStore(TranscriptDatabase(app, "snip-${UUID.randomUUID()}.db"), AesHistoryCipher { key }))
    }

    private fun store() = SnippetStore(File(app.cacheDir, "snip-${UUID.randomUUID()}.bin"), AesHistoryCipher { key })
    private fun snip(trigger: String, text: String) = Snippet(UUID.randomUUID().toString(), trigger, text, 1, 1)
    private fun source(set: SnippetSet?, unreadable: Boolean = false) = RepositoryBackupSource(app, snippets = { SnippetsRead(set, unreadable) }) { repo }
    private fun settingsDoc(set: SnippetSet?) = runBlocking { source(set).parts(true, true) }.first { it.key == "settings" }.document

    // --- Backing up ---

    @Test fun `the settings document carries the snippets, without ids or times, and is the same bytes when nothing changed`() {
        val set = SnippetSet("snippet", listOf(snip("my address", "1 Example Street"), snip("sign off", "Kind regards")))
        val first = settingsDoc(set); val second = settingsDoc(set.copy(items = set.items.map { it.copy(id = UUID.randomUUID().toString(), createdAt = 99, updatedAt = 99) }))
        assertArrayEquals("ids and times are not in the document, so a run with nothing new uploads nothing", first, second)
        val read = BackupArchive.parseDocument(first).snippets!!
        assertEquals(set.cue, read.cue); assertEquals(set.items.map { it.trigger to it.expansion }, read.items.map { it.trigger to it.expansion })
    }

    @Test fun `no snippets and the default cue leave the document without a snippets key, as in a file backup`() {
        assertNull(BackupArchive.parseDocument(settingsDoc(null)).snippets)
        assertFalse(String(settingsDoc(null)).contains("snippets"))
    }

    @Test fun `the notes document never carries snippets`() {
        val notes = runBlocking { source(SnippetSet("snippet", listOf(snip("a b", "text")))).parts(true, true) }.first { it.key == "notes" }.document
        assertNull(BackupArchive.parseDocument(notes).snippets)
    }

    @Test fun `without the Settings component no snippets are backed up`() {
        val parts = runBlocking { source(SnippetSet("snippet", listOf(snip("a b", "text")))).parts(true, false) }
        assertEquals(listOf("notes"), parts.map { it.key })
    }

    // --- Restoring on the phone ---

    private fun snapshot(set: SnippetSet?, dropped: Boolean = false) = BackupSnapshot(0, emptyList(), JSONObject(), emptyMap(), null, snippets = set, snippetsDropped = dropped)

    @Test fun `restoring adds the backup's snippets, the phone wins a clash, and a repeat changes nothing`() {
        val s = store()
        s.save(SnippetSet("snippet", listOf(snip("my address", "LOCAL TEXT"))))
        val target = RepositoryRestoreTarget(app, { s }) { repo }
        val incoming = SnippetSet("snippet", listOf(snip("my address", "from the backup"), snip("sign off", "Kind regards")))
        val line = target.applySnippets(snapshot(incoming))
        assertEquals("1 snippet added · 1 kept as on this phone", line)
        val after = s.load().set
        assertEquals(setOf("my address" to "LOCAL TEXT", "sign off" to "Kind regards"), after.items.map { it.trigger to it.expansion }.toSet())
        assertEquals("0 snippets added · 2 kept as on this phone", target.applySnippets(snapshot(incoming)))
        assertEquals(after, s.load().set)
        assertFalse("the sentence holds no snippet text", line.contains("LOCAL") || line.contains("Kind") || line.contains("address"))
    }

    @Test fun `a backup with no snippets says nothing and touches nothing`() {
        val s = store(); s.save(SnippetSet("snippet", listOf(snip("a b", "x"))))
        val before = s.load().set
        assertEquals("", RepositoryRestoreTarget(app, { s }) { repo }.applySnippets(snapshot(null)))
        assertEquals(before, s.load().set)
    }

    @Test fun `snippets that failed validation are reported and an unreadable local file is not replaced`() {
        val s = store()
        val target = RepositoryRestoreTarget(app, { s }) { repo }
        assertEquals("Your snippets could not be restored", target.applySnippets(snapshot(null, dropped = true)))
        val file = File(app.cacheDir, "broken-${UUID.randomUUID()}.bin").apply { writeBytes(ByteArray(80) { 3 }) }
        val broken = SnippetStore(file, AesHistoryCipher { key })
        val line = RepositoryRestoreTarget(app, { broken }) { repo }.applySnippets(snapshot(SnippetSet("snippet", listOf(snip("a b", "x")))))
        assertEquals("Your snippets on this phone could not be read, so the ones in this backup were not restored", line)
        assertArrayEquals(ByteArray(80) { 3 }, file.readBytes())
    }

    @Test fun `a snippet that breaks this phone's rules is refused, not added, and the others still are`() {
        // A snippet whose text holds this phone's voice command phrase would run a command when spoken: another phone's backup cannot add it.
        app.appPrefs().edit().putBoolean("voice_commands_enabled", true).putString("command_trigger_phrase", "hey babble").commit()
        val s = store()
        val line = RepositoryRestoreTarget(app, { s }) { repo }.applySnippets(snapshot(SnippetSet("snippet", listOf(snip("good one", "fine"), snip("bad one", "now hey babble delete")))))
        assertEquals("1 snippet added · 1 not restored", line)
        assertEquals(listOf("good one"), s.load().set.items.map { it.trigger })
    }

    // --- Through the whole Google backup ---

    private class SnippetTarget : RestoreTarget {
        val snapshots = mutableListOf<BackupSnapshot>()
        override suspend fun importNotes(snapshot: BackupSnapshot) = BackupImportResult(snapshot.entries.size, 0, 0)
        override fun applySettings(snapshot: BackupSnapshot) = true
        override fun applySnippets(snapshot: BackupSnapshot): String { snapshots += snapshot; return "2 snippets added" }
    }

    private fun backupAndRestore(settingsText: ByteArray, wantSettings: Boolean = true): Pair<SnippetTarget, RestoreResult> {
        var now = 1_700_000_000_000L
        val drive = FakeDrive { now }
        val keystore = FakeKeystore()
        val index = BackupIndex(BackupIndexTest.MemoryStore(), { keystore.cipher() }, { keystore.delete() }, { now }).also { it.connect("me@example.com") }
        val link = GoogleAccountLink(GrantingAuthorizer(), index, { true }, { DriveAbout("me@example.com", null, null) }, {}, lock = Mutex())
        val src = object : BackupSource {
            override suspend fun parts(includeVersions: Boolean, includeSettings: Boolean) = listOf(
                BackupPart(GoogleBackupFormat.COMPONENT_NOTES, "notes", BackupArchive.encodeDocument(BackupSnapshot(0, emptyList(), JSONObject(), emptyMap(), null)), 0, includeVersions),
                BackupPart(GoogleBackupFormat.COMPONENT_SETTINGS, "settings", settingsText, 1, false),
            )
        }
        val engine = GoogleBackup(index, link, src, { drive }, "Phone", "1", { now }, SecureRandom(), Mutex())
        val password = "correct horse battery staple".toCharArray()
        runBlocking { assertEquals(SetUpResult.DONE, engine.setUp(password.copyOf(), true, true)) }
        assertEquals("OK", runBlocking { engine.run() }.code)
        val target = SnippetTarget()
        val restorer = GoogleRestore(index, link, { drive }, target, { true }, Mutex())
        val session = (runBlocking { restorer.list(null) } as ListResult.Found).session
        val result = runBlocking { restorer.restore(session, session.choices.first(), notes = false, settings = wantSettings) }
        session.close()
        return target to result
    }

    private fun doc(set: SnippetSet?) = BackupArchive.encodeDocument(BackupSnapshot(0, emptyList(), JSONObject().put("weekly_word_goal", 700), emptyMap(), null, snippets = set))

    @Test fun `snippets in the Settings component reach the phone through the same merge, and the summary says so`() {
        val set = SnippetSet("snippet", listOf(snip("my address", "1 Example Street")))
        val (target, result) = backupAndRestore(doc(set))
        assertEquals(1, target.snapshots.size)
        assertEquals(listOf("my address" to "1 Example Street"), target.snapshots.single().snippets!!.items.map { it.trigger to it.expansion })
        assertEquals("2 snippets added", (result as RestoreResult.Done).summary.snippetsLine)
    }

    @Test fun `snippets are not touched when Settings is not chosen`() {
        val (target, result) = backupAndRestore(doc(SnippetSet("snippet", listOf(snip("my address", "x")))), wantSettings = false)
        // Notes alone were chosen; the settings component, and with it the snippets, stay in Drive.
        assertTrue(target.snapshots.isEmpty()); assertEquals("", (result as? RestoreResult.Done)?.summary?.snippetsLine.orEmpty())
    }

    @Test fun `untrusted snippets in a backup are dropped by the same validator and reported`() {
        val bad = (String(doc(null)).substringBeforeLast("}") + ",\"snippets\":{\"cue\":\"snippet\",\"items\":[{\"trigger\":\"\",\"expansion\":\"x\"}]}}").toByteArray()
        val (target, result) = backupAndRestore(bad)
        assertTrue(result is RestoreResult.Done)
        assertTrue("the snapshot says the snippets were dropped", target.snapshots.single().snippetsDropped)
        assertNull(target.snapshots.single().snippets)
    }

    // --- Wording (audit #113 L1) ---

    @Test fun `the Google summary has its own wording and one period`() {
        var now = 1_700_000_000_000L
        val drive = FakeDrive { now }
        val keystore = FakeKeystore()
        val index = BackupIndex(BackupIndexTest.MemoryStore(), { keystore.cipher() }, { keystore.delete() }, { now }).also { it.connect("me@example.com") }
        val link = GoogleAccountLink(GrantingAuthorizer(), index, { true }, { DriveAbout("me@example.com", null, null) }, {}, lock = Mutex())
        val set = SnippetSet("snippet", listOf(snip("my address", "1 Example Street")))
        val src = object : BackupSource {
            override suspend fun parts(includeVersions: Boolean, includeSettings: Boolean) = listOf(
                BackupPart(GoogleBackupFormat.COMPONENT_NOTES, "notes", BackupArchive.encodeDocument(BackupSnapshot(0, emptyList(), JSONObject(), emptyMap(), null)), 0, includeVersions),
                BackupPart(GoogleBackupFormat.COMPONENT_SETTINGS, "settings", doc(set), 1, false),
            )
        }
        val engine = GoogleBackup(index, link, src, { drive }, "Phone", "1", { now }, SecureRandom(), Mutex())
        runBlocking { engine.setUp("correct horse battery staple".toCharArray(), true, true) }
        assertEquals("OK", runBlocking { engine.run() }.code)
        val store = store()
        val restorer = GoogleRestore(index, link, { drive }, RepositoryRestoreTarget(app, { store }) { repo }, { true }, Mutex())
        val cloud = GoogleCloudBackup(link, kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined), engine, index, backupOffered = true, restorer = restorer)
        cloud.refresh()
        cloud.findBackups(kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined), null)
        runBlocking { kotlinx.coroutines.withTimeout(20_000) { while (cloud.restore.value.stage != RestoreStage.LISTED) kotlinx.coroutines.delay(20) } }
        cloud.restoreBackup(kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined), cloud.restore.value.choices.single().id, notes = false, settings = true, recordings = false)
        runBlocking { kotlinx.coroutines.withTimeout(20_000) { while (cloud.restore.value.stage != RestoreStage.DONE) kotlinx.coroutines.delay(20) } }
        val text = cloud.restore.value.result.orEmpty()
        assertEquals("Settings restored. 1 snippet added.", text)
        assertFalse(text.contains(".."))
    }

    @Test fun `the Google and file sentences differ only in the word for where the snippets came from`() {
        val unreadable = SnippetBackup.Outcome.Unreadable
        assertTrue(SnippetBackup.fileLine(app, unreadable).contains("in this file"))
        assertTrue(SnippetBackup.googleLine(app, unreadable).contains("in this backup")); assertFalse(SnippetBackup.googleLine(app, unreadable).endsWith("."))
        assertFalse(SnippetBackup.googleLine(app, SnippetBackup.Outcome.Dropped).contains("Notes restored"))
        assertEquals("", SnippetBackup.googleLine(app, SnippetBackup.Outcome.None)); assertEquals("", SnippetBackup.fileLine(app, SnippetBackup.Outcome.None))
    }

    @Test fun `a snippet store that cannot be opened is a failed merge, not an exception`() {
        val target = RepositoryRestoreTarget(app, { throw IllegalStateException("keystore unavailable") }) { repo }
        assertEquals("Your snippets could not be restored", target.applySnippets(snapshot(SnippetSet("snippet", listOf(snip("a b", "x"))))))
    }

    // --- An unreadable snippets file keeps the previous settings (audit #113 L2) ---

    private class Drived {
        var now = 1_700_000_000_000L
        val drive = FakeDrive { now }
        val keystore = FakeKeystore()
        val index = BackupIndex(BackupIndexTest.MemoryStore(), { keystore.cipher() }, { keystore.delete() }, { now }).also { it.connect("me@example.com") }
        val link = GoogleAccountLink(GrantingAuthorizer(), index, { true }, { DriveAbout("me@example.com", null, null) }, {}, lock = Mutex())
    }

    private fun settingsSource(read: () -> SnippetsRead) = RepositoryBackupSource(app, snippets = read) { repo }

    private fun latestSettings(d: Drived): JSONObject {
        val vault = BackupVault.fromMasterKey(BackupLedger(d.index).masterKey()!!)
        val latest = d.drive.files.values.filter { it.name.startsWith("M-") }.mapNotNull { try { JSONObject(String(vault.openManifest(it.name, it.bytes))) } catch (_: IllegalArgumentException) { null } }.maxByOrNull { it.getLong("seq") }!!
        return latest.getJSONObject("components").getJSONObject("settings")
    }

    private fun snippetsIn(d: Drived, entry: JSONObject): SnippetSet? {
        val vault = BackupVault.fromMasterKey(BackupLedger(d.index).masterKey()!!)
        val file = d.drive.files.values.first { it.name == entry.getString("blob") }
        return BackupArchive.parseDocument(vault.openSmall(GoogleBackupFormat.COMPONENT_SETTINGS, file.name, file.bytes, maxPlainBytes = BackupArchive.MAX_BYTES)).snippets
    }

    @Test fun `when the snippets file cannot be read the backup keeps naming the settings that had the snippets, for as many runs as it takes`() {
        val d = Drived()
        var unreadable = false
        val set = SnippetSet("snippet", listOf(snip("my address", "1 Example Street")))
        val engine = GoogleBackup(d.index, d.link, settingsSource { if (unreadable) SnippetsRead(null, true) else SnippetsRead(set, false) }, { d.drive }, "Phone", "1", { d.now }, SecureRandom(), Mutex())
        runBlocking { engine.setUp("correct horse battery staple".toCharArray(), true, true) }
        assertEquals("OK", runBlocking { engine.run() }.code)
        val first = latestSettings(d)
        assertNotNull(snippetsIn(d, first))
        unreadable = true
        repeat(4) { d.now += 3_600_000L; assertEquals("OK", runBlocking { engine.run() }.code) }
        val kept = latestSettings(d)
        assertEquals("the same blob, so after more than three runs every kept backup still has the snippets", first.getString("blob"), kept.getString("blob"))
        assertEquals(first.getString("plain_sha256"), kept.getString("plain_sha256")); assertEquals(first.getLong("sealed_size"), kept.getLong("sealed_size"))
        assertEquals(listOf("my address" to "1 Example Street"), snippetsIn(d, kept)!!.items.map { it.trigger to it.expansion })
        assertEquals("the blob was never uploaded again", 1, d.drive.uploads().count { it == first.getString("blob") })
        assertEquals("only the newest three manifests are kept", 3, d.drive.names("M-").size)
    }

    @Test fun `an unopenable newest backup of this phone does not stop the run, the next own backup supplies the Settings`() {
        val d = Drived()
        var unreadable = false
        val set = SnippetSet("snippet", listOf(snip("my address", "1 Example Street")))
        val engine = GoogleBackup(d.index, d.link, settingsSource { if (unreadable) SnippetsRead(null, true) else SnippetsRead(set, false) }, { d.drive }, "Phone", "1", { d.now }, SecureRandom(), Mutex())
        runBlocking { engine.setUp("correct horse battery staple".toCharArray(), true, true) }
        assertEquals("OK", runBlocking { engine.run() }.code)
        val first = latestSettings(d)
        d.now += 3_600_000L; assertEquals("OK", runBlocking { engine.run() }.code)
        // The newest own manifest is damaged (it no longer opens).
        val newest = BackupLedger(d.index).last()!!.manifest
        d.drive.files.values.first { it.name == newest }.let { it.bytes = ByteArray(it.bytes.size) { i -> (i * 31).toByte() } }
        unreadable = true; d.now += 3_600_000L
        val result = runBlocking { engine.run() }
        assertEquals("OK", result.code); assertTrue(result.settingsNote!!.startsWith("frozen:"))
        assertEquals(first.getString("blob"), latestSettings(d).getString("blob"))
    }

    @Test fun `only this phone's own last backups are searched, so other manifests in the folder cannot push them out`() {
        val d = Drived()
        var unreadable = false
        val set = SnippetSet("snippet", listOf(snip("my address", "1 Example Street")))
        val engine = GoogleBackup(d.index, d.link, settingsSource { if (unreadable) SnippetsRead(null, true) else SnippetsRead(set, false) }, { d.drive }, "Phone", "1", { d.now }, SecureRandom(), Mutex())
        runBlocking { engine.setUp("correct horse battery staple".toCharArray(), true, true) }
        assertEquals("OK", runBlocking { engine.run() }.code)
        val first = latestSettings(d)
        // Ten newer manifests of other phones sit in the folder.
        repeat(10) { i -> d.now += 60_000L; runBlocking { d.drive.uploadBytes("M-%032x".format(i + 1), ByteArray(64) { 7 }) } }
        unreadable = true; d.now += 3_600_000L
        val result = runBlocking { engine.run() }
        assertEquals("OK", result.code); assertTrue(result.settingsNote!!.startsWith("frozen:"))
        assertEquals(first.getString("blob"), latestSettings(d).getString("blob"))
        assertEquals(listOf(BackupLedger(d.index).last()!!.manifest), BackupLedger(d.index).recentManifests().take(1))
    }

    @Test fun `the ledger remembers the names of the last three manifests this phone committed`() {
        val d = Drived()
        val engine = GoogleBackup(d.index, d.link, settingsSource { SnippetsRead(null, false) }, { d.drive }, "Phone", "1", { d.now }, SecureRandom(), Mutex())
        runBlocking { engine.setUp("correct horse battery staple".toCharArray(), true, true) }
        val names = (1..5).map { d.now += 3_600_000L; runBlocking { engine.run() }; BackupLedger(d.index).last()!!.manifest }
        assertEquals(names.takeLast(3).reversed(), BackupLedger(d.index).recentManifests())
    }

    @Test fun `with no earlier backup to keep, the notes are backed up without Settings and the run says why`() {
        val d = Drived()
        val engine = GoogleBackup(d.index, d.link, settingsSource { SnippetsRead(null, true) }, { d.drive }, "Phone", "1", { d.now }, SecureRandom(), Mutex())
        runBlocking { engine.setUp("correct horse battery staple".toCharArray(), true, true) }
        val result = runBlocking { engine.run() }
        assertEquals("OK", result.code); assertEquals("left_out", result.settingsNote); assertEquals("left_out", engine.settingsNote())
        val vault = BackupVault.fromMasterKey(BackupLedger(d.index).masterKey()!!)
        val manifest = JSONObject(String(vault.openManifest(d.drive.names("M-").single(), d.drive.files.values.first { it.name.startsWith("M-") }.bytes))).getJSONObject("components")
        assertTrue("the notes are in", manifest.has("notes")); assertFalse("no Settings were invented", manifest.has("settings"))
        assertEquals("only the notes blob", 1, d.drive.names("B-").size)
    }

    @Test fun `Settings toggled off and on again with an unreadable file is the same, not a failed run`() {
        val d = Drived()
        var unreadable = false
        val set = SnippetSet("snippet", listOf(snip("my address", "x y")))
        val engine = GoogleBackup(d.index, d.link, settingsSource { if (unreadable) SnippetsRead(null, true) else SnippetsRead(set, false) }, { d.drive }, "Phone", "1", { d.now }, SecureRandom(), Mutex())
        runBlocking { engine.setUp("correct horse battery staple".toCharArray(), true, true) }
        BackupLedger(d.index).setComponents(true, false) // Settings off
        assertEquals("OK", runBlocking { engine.run() }.code)
        BackupLedger(d.index).setComponents(true, true); unreadable = true; d.now += 3_600_000L
        val result = runBlocking { engine.run() }
        assertEquals("OK", result.code); assertEquals("left_out", result.settingsNote)
    }

    @Test fun `the Settings blob that is kept is reported as frozen at its date, and a good run clears it`() {
        val d = Drived()
        var unreadable = false
        val set = SnippetSet("snippet", listOf(snip("my address", "x y")))
        val engine = GoogleBackup(d.index, d.link, settingsSource { if (unreadable) SnippetsRead(null, true) else SnippetsRead(set, false) }, { d.drive }, "Phone", "1", { d.now }, SecureRandom(), Mutex())
        runBlocking { engine.setUp("correct horse battery staple".toCharArray(), true, true) }
        val first = runBlocking { engine.run() }
        assertNull("a good run has no note", first.settingsNote); assertNull(engine.settingsNote())
        val madeAt = d.now
        unreadable = true; d.now += 5 * 24 * 3_600_000L
        val frozen = runBlocking { engine.run() }
        assertEquals("OK", frozen.code); assertEquals("frozen:$madeAt", frozen.settingsNote); assertEquals("frozen:$madeAt", engine.settingsNote())
        // Still frozen at the same date a run later, not at the later date.
        d.now += 24 * 3_600_000L
        assertEquals("frozen:$madeAt", runBlocking { engine.run() }.settingsNote)
        unreadable = false; d.now += 24 * 3_600_000L
        assertNull(runBlocking { engine.run() }.settingsNote); assertNull(engine.settingsNote())
    }

    @Test fun `a backup made while the snippets could not be read restores, with the snippets the earlier Settings had`() {
        val d = Drived()
        var unreadable = false
        val set = SnippetSet("snippet", listOf(snip("my address", "1 Example Street")))
        val engine = GoogleBackup(d.index, d.link, settingsSource { if (unreadable) SnippetsRead(null, true) else SnippetsRead(set, false) }, { d.drive }, "Phone", "1", { d.now }, SecureRandom(), Mutex())
        runBlocking { engine.setUp("correct horse battery staple".toCharArray(), true, true) }
        assertEquals("OK", runBlocking { engine.run() }.code)
        unreadable = true; d.now += 3_600_000L
        assertEquals("OK", runBlocking { engine.run() }.code)
        // The newest manifest is the frozen one; its sizes must be the real ones or restore calls the blob corrupt.
        val target = SnippetTarget()
        val restorer = GoogleRestore(d.index, d.link, { d.drive }, target, { true }, Mutex())
        val session = (runBlocking { restorer.list(null) } as ListResult.Found).session
        val newest = session.choices.maxByOrNull { it.createdAt }!!
        val result = runBlocking { restorer.restore(session, newest, notes = false, settings = true) }
        assertTrue("restores: ${(result as? RestoreResult.Failed)?.reason}", result is RestoreResult.Done)
        assertEquals(listOf("my address" to "1 Example Street"), target.snapshots.single().snippets!!.items.map { it.trigger to it.expansion })
        session.close()
    }

    @Test fun `a re-setup that forgot the blob records never uploads an empty document under the kept name`() {
        val d = Drived()
        var unreadable = false
        val set = SnippetSet("snippet", listOf(snip("my address", "x y")))
        val engine = GoogleBackup(d.index, d.link, settingsSource { if (unreadable) SnippetsRead(null, true) else SnippetsRead(set, false) }, { d.drive }, "Phone", "1", { d.now }, SecureRandom(), Mutex())
        runBlocking { engine.setUp("correct horse battery staple".toCharArray(), true, true) }
        assertEquals("OK", runBlocking { engine.run() }.code)
        val blob = latestSettings(d).getString("blob")
        val before = d.drive.files.values.first { it.name == blob }.bytes.copyOf()
        BackupLedger(d.index).forgetBlobs() // what a setup does: nothing is recorded as uploaded
        unreadable = true; d.now += 3_600_000L
        assertEquals("OK", runBlocking { engine.run() }.code)
        assertEquals("the same blob is named", blob, latestSettings(d).getString("blob"))
        assertArrayEquals("and it is the real one, untouched", before, d.drive.files.values.single { it.name == blob }.bytes)
        assertEquals("never uploaded again", 1, d.drive.uploads().count { it == blob })
    }

    @Test fun `snippets that fail the export check are left out like an unreadable file, and the notes still back up`() {
        val tooMany = SnippetSet("snippet", (0..SnippetRules.MAX_SNIPPETS).map { snip("trigger number $it", "text $it") })
        assertFalse(BackupArchive.snippetsFit(tooMany))
        val parts = runBlocking { source(tooMany).parts(true, true) }
        assertTrue("treated as unreadable", parts.first { it.key == "settings" }.reuseLast)
        assertEquals(listOf("notes", "settings"), parts.map { it.key })
        val fits = runBlocking { source(SnippetSet("snippet", listOf(snip("good one", "fine")))).parts(true, true) }
        assertFalse(fits.first { it.key == "settings" }.reuseLast)
        // Through the engine: the run is OK and the note says why.
        val d = Drived()
        val engine = GoogleBackup(d.index, d.link, source(tooMany), { d.drive }, "Phone", "1", { d.now }, SecureRandom(), Mutex())
        runBlocking { engine.setUp("correct horse battery staple".toCharArray(), true, true) }
        val result = runBlocking { engine.run() }
        assertEquals("OK", result.code); assertEquals("the reason is the export rules, not an unreadable file", "left_out/unfit", result.settingsNote)
    }

    @Test fun `a network error looking for the Settings to keep fails the run, and three more runs still leave a kept backup with Settings`() {
        val d = Drived()
        var unreadable = false
        val set = SnippetSet("snippet", listOf(snip("my address", "x y")))
        val engine = GoogleBackup(d.index, d.link, settingsSource { if (unreadable) SnippetsRead(null, true) else SnippetsRead(set, false) }, { d.drive }, "Phone", "1", { d.now }, SecureRandom(), Mutex())
        runBlocking { engine.setUp("correct horse battery staple".toCharArray(), true, true) }
        assertEquals("OK", runBlocking { engine.run() }.code)
        val settingsBlob = latestSettings(d).getString("blob")
        unreadable = true; d.now += 3_600_000L
        var failed = false
        d.drive.before = { op, name -> if (op == "download" && name?.startsWith("M-") == true && !failed) { failed = true; throw DriveException(DriveErrorKind.NETWORK, message = "x") } }
        val manifestsBefore = d.drive.names("M-").size
        assertEquals("a network error is not an answer: the run fails and is tried again", "NETWORK", runBlocking { engine.run() }.code)
        assertEquals("no backup without Settings was made", manifestsBefore, d.drive.names("M-").size)
        d.drive.before = { _, _ -> }
        repeat(3) { d.now += 3_600_000L; assertEquals("OK", runBlocking { engine.run() }.code) }
        val vault = BackupVault.fromMasterKey(BackupLedger(d.index).masterKey()!!)
        val kept = d.drive.files.values.filter { it.name.startsWith("M-") }.map { JSONObject(String(vault.openManifest(it.name, it.bytes))) }
        assertEquals(3, kept.size)
        assertTrue("every kept backup still holds the Settings", kept.all { it.getJSONObject("components").optJSONObject("settings")?.getString("blob") == settingsBlob })
    }

    @Test fun `when the last backup has no Settings an earlier one of this phone is used, and another phone's is not`() {
        val d = Drived()
        var unreadable = false
        val set = SnippetSet("snippet", listOf(snip("my address", "x y")))
        val engine = GoogleBackup(d.index, d.link, settingsSource { if (unreadable) SnippetsRead(null, true) else SnippetsRead(set, false) }, { d.drive }, "Phone", "1", { d.now }, SecureRandom(), Mutex())
        runBlocking { engine.setUp("correct horse battery staple".toCharArray(), true, true) }
        assertEquals("OK", runBlocking { engine.run() }.code)
        val settingsBlob = latestSettings(d).getString("blob"); val firstMade = d.now
        BackupLedger(d.index).setComponents(true, false); d.now += 3_600_000L
        assertEquals("OK", runBlocking { engine.run() }.code) // the last backup has no Settings
        BackupLedger(d.index).setComponents(true, true); unreadable = true; d.now += 3_600_000L
        val result = runBlocking { engine.run() }
        assertEquals("OK", result.code); assertEquals("frozen:$firstMade", result.settingsNote)
        assertEquals(settingsBlob, latestSettings(d).getString("blob"))
        // A second phone's backup with Settings is not this phone's to keep.
        val other = Drived()
        val otherEngine = GoogleBackup(other.index, other.link, settingsSource { SnippetsRead(set, false) }, { d.drive }, "Other", "1", { d.now }, SecureRandom(), Mutex())
        runBlocking { otherEngine.setUp("correct horse battery staple".toCharArray(), true, true) }
        d.drive.files.values.removeAll { it.name.startsWith("M-") }
        d.now += 3_600_000L
        assertEquals("OK", runBlocking { otherEngine.run() }.code)
        val mine = runBlocking { engine.run() }
        assertEquals("nothing of this phone's to keep: left out", "left_out", mine.settingsNote)
    }

    @Test fun `a readable file is backed up as before, and a changed set is a new settings blob`() {
        val d = Drived()
        var set = SnippetSet("snippet", listOf(snip("my address", "one")))
        val engine = GoogleBackup(d.index, d.link, settingsSource { SnippetsRead(set, false) }, { d.drive }, "Phone", "1", { d.now }, SecureRandom(), Mutex())
        runBlocking { engine.setUp("correct horse battery staple".toCharArray(), true, true) }
        assertEquals("OK", runBlocking { engine.run() }.code)
        val first = latestSettings(d).getString("blob")
        set = SnippetSet("snippet", listOf(snip("my address", "two")))
        d.now += 3_600_000L
        assertEquals("OK", runBlocking { engine.run() }.code)
        assertNotEquals(first, latestSettings(d).getString("blob"))
    }
}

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
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID
import javax.crypto.KeyGenerator

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class GoogleRestoreTest {
    private val app: Context get() = RuntimeEnvironment.getApplication()
    private var now = 1_700_000_000_000L
    private val hour = 3_600_000L
    private val drive = FakeDrive { now }
    private val auth = GrantingAuthorizer()
    private val password = "correct horse battery staple".toCharArray()
    private val cipherKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    /** One phone: its own sealed index and Keystore, the same Google account and Drive. */
    private inner class Phone(val label: String, var notes: String = "notes of $label") {
        val keystore = FakeKeystore()
        val store = BackupIndexTest.MemoryStore()
        val index = BackupIndex(store, { keystore.cipher() }, { keystore.delete() }, { now }).also { it.connect("me@example.com", "me@example.com") }
        val link = GoogleAccountLink(auth, index, { true }, { DriveAbout("me@example.com", null, null) }, {}, lock = Mutex())
        var source: BackupSource = object : BackupSource {
            override suspend fun parts(includeVersions: Boolean, includeSettings: Boolean) = listOf(
                BackupPart(GoogleBackupFormat.COMPONENT_NOTES, "notes", noteDocument(notes), 1, includeVersions),
                BackupPart(GoogleBackupFormat.COMPONENT_SETTINGS, "settings", settingsDocument(), 1, false),
            )
        }
        val engine get() = GoogleBackup(index, link, source, { drive }, label, "1", { now }, SecureRandom(), Mutex())
        fun setUp() = runBlocking { engine.setUp(password.copyOf(), true, true) }
        fun backUp(): RunResult = runBlocking { engine.run() }
        fun restorer(target: RestoreTarget, offered: () -> Boolean = { true }) = GoogleRestore(index, link, { drive }, target, offered, Mutex())
        fun vault() = BackupVault.fromMasterKey(BackupLedger(index).masterKey()!!)
    }

    private class RecordingTarget : RestoreTarget {
        val notes = mutableListOf<BackupSnapshot>()
        val settings = mutableListOf<BackupSnapshot>()
        var failNotes = false
        override suspend fun importNotes(snapshot: BackupSnapshot): BackupImportResult {
            if (failNotes) throw IllegalStateException("disk full")
            notes += snapshot; return BackupImportResult(snapshot.entries.size, 0, 0)
        }
        override fun applySettings(snapshot: BackupSnapshot): Boolean { settings += snapshot; return true }
        val writes get() = notes.size + settings.size
    }

    private fun note(id: String, text: String) = TranscriptEntry(id = id, createdAt = 1_700_000_000_000, text = text, original = text, durationMs = 1000, languages = setOf("en"))
    private fun noteDocument(text: String) = BackupArchive.encodeDocument(BackupSnapshot(0, listOf(note("n-${text.hashCode()}", text)), JSONObject(), emptyMap(), null))
    private fun settingsDocument() = BackupArchive.encodeDocument(BackupSnapshot(0, emptyList(), JSONObject().put("weekly_word_goal", 900).put("appearance", "Dark"), emptyMap(), null))
    private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).toHex()

    @Before fun reset() { app.appPrefs().edit().clear().commit() }

    private fun found(result: ListResult): BackupSession = (result as? ListResult.Found)?.session ?: fail("expected backups, got ${(result as ListResult.Failed).reason}").let { error("unreachable") }
    private fun failure(result: ListResult) = (result as ListResult.Failed).reason

    // --- Listing ---

    @Test fun `a second phone with the password sees the backups of the first, newest first and grouped by phone`() {
        val a = Phone("Pixel A"); assertEquals(SetUpResult.DONE, a.setUp())
        now += 1000; assertEquals("OK", a.backUp().code)
        a.notes = "later notes"; now += 5 * hour; assertEquals("OK", a.backUp().code)
        val c = Phone("Tablet C"); assertEquals(SetUpResult.DONE, c.setUp())
        now += hour; assertEquals("OK", c.backUp().code)
        val b = Phone("New phone")
        val session = found(runBlocking { b.restorer(RecordingTarget()).list(password.copyOf()) })
        session.use {
            assertEquals(3, it.choices.size); assertEquals(0, it.skipped)
            assertEquals(listOf("Tablet C", "Pixel A", "Pixel A"), it.choices.map { c -> c.deviceLabel })
            assertTrue(it.choices.zipWithNext().all { (x, y) -> x.createdAt >= y.createdAt })
            assertEquals(2, it.choices.map { c -> c.deviceId }.toSet().size)
            assertTrue(it.choices.all { c -> c.notes != null && c.settings != null && c.notes!!.items == 1 })
            assertFalse("a phone with no backups of its own sees no rollback", it.rollbackWarning)
        }
    }
    @Test fun `the phone that made the backup needs no password`() {
        val a = Phone("Pixel A"); a.setUp(); a.backUp()
        found(runBlocking { a.restorer(RecordingTarget()).list(null) }).use { assertEquals(1, it.choices.size) }
    }
    @Test fun `a new phone needs the password and a wrong one opens nothing`() {
        val a = Phone("Pixel A"); a.setUp(); a.backUp()
        val b = Phone("New phone")
        assertEquals(RestoreFailure.NEEDS_PASSWORD, failure(runBlocking { b.restorer(RecordingTarget()).list(null) }))
        assertEquals(RestoreFailure.WRONG_PASSWORD, failure(runBlocking { b.restorer(RecordingTarget()).list("another long wrong password".toCharArray()) }))
        assertFalse("listing keeps no keys on the phone", BackupLedger(b.index).isSetUp())
    }
    @Test fun `no backup, not connected and a signed out account are told apart`() {
        val b = Phone("New phone")
        assertEquals(RestoreFailure.NO_BACKUP, failure(runBlocking { b.restorer(RecordingTarget()).list(password.copyOf()) }))
        b.index.wipe()
        assertEquals(RestoreFailure.NOT_CONNECTED, failure(runBlocking { b.restorer(RecordingTarget()).list(password.copyOf()) }))
        val c = Phone("Other"); auth.failWith = AuthOutcome.Failed("AUTH")
        assertEquals(RestoreFailure.AUTH, failure(runBlocking { c.restorer(RecordingTarget()).list(password.copyOf()) }))
        auth.failWith = null
        drive.before = { op, _ -> if (op == "list") throw DriveException(DriveErrorKind.NETWORK, message = "x") }
        assertEquals(RestoreFailure.NETWORK, failure(runBlocking { c.restorer(RecordingTarget()).list(password.copyOf()) }))
    }
    @Test fun `an account started over elsewhere needs the new password`() {
        val a = Phone("Pixel A"); a.setUp(); a.backUp()
        drive.files.clear()
        val other = Phone("Reset phone"); other.setUp(); other.backUp()
        // Phone A still holds the old key, but its key file is gone from the account.
        assertEquals(RestoreFailure.NEEDS_PASSWORD, failure(runBlocking { a.restorer(RecordingTarget()).list(null) }))
        found(runBlocking { a.restorer(RecordingTarget()).list(password.copyOf()) }).use { assertEquals(1, it.choices.size) }
    }
    @Test fun `manifests of another key or damaged ones are skipped and counted`() {
        val a = Phone("Pixel A"); a.setUp(); a.backUp()
        drive.put("M-" + "ab".repeat(16), ByteArray(16458))
        val stranger = BackupVault.create(); drive.put("M-" + "cd".repeat(16), stranger.sealManifest("M-" + "cd".repeat(16), "{}".toByteArray()))
        drive.put("M-" + "ef".repeat(16), ByteArray(3 * 1024 * 1024))
        found(runBlocking { a.restorer(RecordingTarget()).list(null) }).use { assertEquals(1, it.choices.size); assertEquals(3, it.skipped) }
    }
    @Test fun `a missing newest own manifest is a rollback warning`() {
        val a = Phone("Pixel A"); a.setUp(); a.backUp(); now += hour; a.backUp()
        found(runBlocking { a.restorer(RecordingTarget()).list(null) }).use { assertFalse(it.rollbackWarning) }
        val newest = drive.files.values.first { it.name == BackupLedger(a.index).last()!!.manifest }
        drive.files.remove(newest.id)
        found(runBlocking { a.restorer(RecordingTarget()).list(null) }).use { assertTrue("the newest backup this phone made is gone", it.rollbackWarning) }
        drive.files.values.removeAll { it.name.startsWith("M-") }
        found(runBlocking { a.restorer(RecordingTarget()).list(null) }).use { assertTrue("no manifest of its own at all is the same warning", it.rollbackWarning) }
    }
    @Test fun `a build that does not offer backing up lists and restores nothing and asks Drive nothing`() {
        val a = Phone("Pixel A"); a.setUp(); a.backUp()
        val open = found(runBlocking { a.restorer(RecordingTarget()).list(null) })
        val calls = drive.log.size
        var asked = 0
        val closed = GoogleRestore(a.index, a.link, { asked++; drive }, RecordingTarget(), { false }, Mutex())
        assertEquals(RestoreFailure.NOT_OFFERED, failure(runBlocking { closed.list(null) }))
        assertEquals(RestoreFailure.NOT_OFFERED, (runBlocking { closed.restore(open, open.choices.first(), true, true) } as RestoreResult.Failed).reason)
        assertEquals(0, asked); assertEquals(calls, drive.log.size)
        open.close()
    }

    // --- Malicious manifests ---

    private fun hex(n: Int) = ByteArray(n).also { SecureRandom().nextBytes(it) }.toHex()

    private fun goodComponent(vault: BackupVault, component: Int, doc: ByteArray, tweak: (JSONObject) -> Unit = {}): JSONObject {
        val name = "B-" + hex(16)
        val sealed = vault.sealSmall(component, name, doc, maxPlainBytes = BackupArchive.MAX_BYTES)
        drive.put(name, sealed)
        return JSONObject().put("blob", name).put("plain_size", doc.size).put("plain_sha256", sha(doc)).put("sealed_size", sealed.size).put("items", 1).put("versions", false).also(tweak)
    }
    private fun putManifest(vault: BackupVault, components: JSONObject, edit: (JSONObject) -> Unit = {}): String {
        val name = "M-" + hex(16)
        val json = JSONObject().put("v", 1).put("key_id", vault.keyId.toHex()).put("device_id", hex(16)).put("device_label", "Crafted").put("app_version", "1")
            .put("seq", 1).put("created_at", now).put("components", components).also(edit)
        drive.put(name, vault.sealManifest(name, json.toString().toByteArray()))
        return name
    }
    private fun crafted(edit: (JSONObject) -> Unit, components: (BackupVault) -> JSONObject = { v -> JSONObject().put("notes", goodComponent(v, 1, noteDocument("x"))) }): BackupSession? {
        val a = Phone("Pixel A"); a.setUp()
        drive.files.values.removeAll { it.name.startsWith("M-") || it.name.startsWith("B-") }
        val vault = a.vault()
        putManifest(vault, components(vault), edit)
        val result = runBlocking { a.restorer(RecordingTarget()).list(null) }
        return (result as? ListResult.Found)?.session
    }
    private fun rejected(edit: (JSONObject) -> Unit, components: (BackupVault) -> JSONObject = { v -> JSONObject().put("notes", goodComponent(v, 1, noteDocument("x"))) }) {
        val session = crafted(edit, components)
        assertNotNull(session)
        session!!.use { assertTrue("expected the crafted manifest to be skipped", it.choices.isEmpty()); assertEquals(1, it.skipped) }
    }

    @Test fun `a manifest outside the limits is skipped`() {
        rejected({ it.put("v", 2) })
        rejected({ it.put("key_id", "00".repeat(16)) })
        rejected({ it.put("device_id", "not hex") })
        rejected({ it.put("device_id", "AB".repeat(16)) })
        rejected({ it.put("seq", -1) })
        rejected({ it.put("created_at", -5) })
        rejected({ it.put("created_at", 9_999_999_999_999L) })
        rejected({ it.put("components", "notes") })
        rejected({ it.put("components", JSONObject()) })
        rejected({}, { JSONObject().put("recordings", JSONObject().put("blob", "B-" + hex(16))) }) // nothing this version can restore
        rejected({}, { v -> JSONObject().put("notes", goodComponent(v, 1, noteDocument("x")) { it.put("blob", "../etc/passwd") }) })
        rejected({}, { v -> JSONObject().put("notes", goodComponent(v, 1, noteDocument("x")) { it.put("blob", "B-" + hex(16) + "0") }) })
        rejected({}, { v -> JSONObject().put("notes", goodComponent(v, 1, noteDocument("x")) { it.put("plain_size", BackupArchive.MAX_BYTES + 1L) }) })
        rejected({}, { v -> JSONObject().put("notes", goodComponent(v, 1, noteDocument("x")) { it.put("plain_size", -1) }) })
        rejected({}, { v -> JSONObject().put("notes", goodComponent(v, 1, noteDocument("x")) { it.put("sealed_size", it.getLong("sealed_size") + 1) }) })
        rejected({}, { v -> JSONObject().put("notes", goodComponent(v, 1, noteDocument("x")) { it.put("sealed_size", 5_000_000_000L) }) })
        rejected({}, { v -> JSONObject().put("notes", goodComponent(v, 1, noteDocument("x")) { it.put("items", BackupArchive.MAX_ENTRIES + 1) }) })
        rejected({}, { v -> JSONObject().put("notes", goodComponent(v, 1, noteDocument("x")) { it.put("items", -1) }) })
        rejected({}, { v -> JSONObject().put("notes", goodComponent(v, 1, noteDocument("x")) { it.put("plain_sha256", "zz") }) })
        rejected({}, { v -> JSONObject().put("settings", goodComponent(v, 2, settingsDocument()) { it.put("items", 101) }) })
    }
    @Test fun `a deeply nested manifest is skipped without a stack overflow`() {
        val a = Phone("Pixel A"); a.setUp()
        val vault = a.vault()
        val name = "M-" + hex(16)
        val deep = "{\"v\":1,\"x\":" + "[".repeat(5000) + "]".repeat(5000) + "}"
        drive.put(name, vault.sealManifest(name, deep.toByteArray()))
        found(runBlocking { a.restorer(RecordingTarget()).list(null) }).use { assertTrue(it.choices.isEmpty()); assertEquals(1, it.skipped) }
    }
    @Test fun `an unknown component is ignored and control characters in labels are removed`() {
        val session = crafted({ it.put("device_label", "Pixel\u0007 \n8 ".repeat(30)) }, { v ->
            JSONObject().put("notes", goodComponent(v, 1, noteDocument("x"))).put("future", JSONObject().put("anything", 1)).put("recordings", JSONObject().put("n", 2))
        })!!
        session.use {
            assertEquals(1, it.choices.size)
            val label = it.choices.single().deviceLabel
            assertTrue(label.length <= 80); assertTrue(label.none { c -> c.isISOControl() })
            assertNull(it.choices.single().settings)
        }
    }

    // --- Restoring ---

    private fun pick(session: BackupSession) = session.choices.first()

    @Test fun `restoring notes and settings on a new phone brings them back, and a repeat adds nothing`() {
        // Phone A: the real repository, with a note that has earlier versions, and real settings.
        val keyA = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val versionsA = NoteVersions(NoteVersionDatabase(app, "ra-${UUID.randomUUID()}.db"), AesHistoryCipher { keyA })
        val repoA = TranscriptRepository(app, TranscriptStore(TranscriptDatabase(app, "rn-${UUID.randomUUID()}.db"), AesHistoryCipher { keyA }), null, versionsA)
        val base = note("v1", "first draft")
        runBlocking {
            repoA.save(base, repoA.policy()); repoA.save(base.copy(text = "polished"), repoA.policy(), VersionKind.POLISH)
            repoA.save(note("v2", "second note"), repoA.policy())
        }
        app.appPrefs().edit().putInt("weekly_word_goal", 777).putString("appearance", "Dark").putString(Dictionary.PREF_KEY, "வணக்கம்").commit()
        val a = Phone("Pixel A").also { it.source = RepositoryBackupSource(app) { repoA } }
        assertEquals(SetUpResult.DONE, a.setUp()); assertEquals("OK", a.backUp().code)

        // Phone B: empty history, other settings.
        app.appPrefs().edit().clear().putString(Dictionary.PREF_KEY, "local word").putInt("weekly_word_goal", 100).commit()
        val keyB = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val versionsB = NoteVersions(NoteVersionDatabase(app, "rb-${UUID.randomUUID()}.db"), AesHistoryCipher { keyB })
        val repoB = TranscriptRepository(app, TranscriptStore(TranscriptDatabase(app, "rm-${UUID.randomUUID()}.db"), AesHistoryCipher { keyB }), null, versionsB)
        val b = Phone("New phone")
        val restorer = b.restorer(RepositoryRestoreTarget(app) { repoB })
        val session = found(runBlocking { restorer.list(password.copyOf()) })
        val done = runBlocking { restorer.restore(session, pick(session), notes = true, settings = true) } as RestoreResult.Done
        assertEquals(2, done.summary.added); assertEquals(0, done.summary.skipped); assertEquals(true, done.summary.settingsApplied)
        val restored = runBlocking { repoB.entries() }
        assertEquals(setOf("polished", "second note"), restored.map { it.text }.toSet())
        assertEquals("the earlier versions came with their note", 2, runBlocking { repoB.versionsOf("v1") }.size)
        assertEquals(777, app.appPrefs().getInt("weekly_word_goal", 0)); assertEquals("Dark", app.appPrefs().getString("appearance", ""))
        assertTrue("the dictionary is merged, not replaced", Dictionary.load(app.appPrefs()).containsAll(listOf("local word", "வணக்கம்")))
        assertFalse("restoring does not start backing up", BackupLedger(b.index).isSetUp())
        // Again: nothing new.
        val again = runBlocking { restorer.restore(session, pick(session), notes = true, settings = true) } as RestoreResult.Done
        assertEquals(0, again.summary.added); assertEquals(2, again.summary.skipped); assertEquals(0, again.summary.conflicts)
        assertEquals(2, runBlocking { repoB.entries() }.size)
        session.close()
    }
    @Test fun `only the chosen components are restored`() {
        val a = Phone("Pixel A"); a.setUp(); a.backUp()
        val b = Phone("New phone")
        val target = RecordingTarget(); val restorer = b.restorer(target)
        val session = found(runBlocking { restorer.list(password.copyOf()) })
        runBlocking { restorer.restore(session, pick(session), notes = true, settings = false) }
        assertEquals(1, target.notes.size); assertEquals(0, target.settings.size)
        runBlocking { restorer.restore(session, pick(session), notes = false, settings = true) }
        assertEquals(1, target.notes.size); assertEquals(1, target.settings.size)
        assertEquals(RestoreFailure.STALE, (runBlocking { restorer.restore(session, pick(session), notes = false, settings = false) } as RestoreResult.Failed).reason)
        session.close()
    }
    @Test fun `the settings component applies only the allowlisted settings`() {
        val a = Phone("Pixel A"); a.setUp()
        val vault = a.vault()
        val doc = JSONObject().put("format", LegacyFormat.BACKUP_FORMAT).put("version", 1).put("created_at", 0).put("transcripts", org.json.JSONArray())
            .put("preferences", JSONObject().put("weekly_word_goal", 700).put("server_api_key", "stolen").put("provider_profiles", "x")).toString().toByteArray()
        putManifest(vault, JSONObject().put("settings", goodComponent(vault, 2, doc)))
        val target = RecordingTarget(); val restorer = a.restorer(target)
        val session = found(runBlocking { restorer.list(null) })
        runBlocking { restorer.restore(session, pick(session), notes = false, settings = true) }
        assertEquals(setOf("weekly_word_goal"), target.settings.single().preferences.keys().asSequence().toSet())
        session.close()
    }

    @Test fun `the language pair round trips through the Google backup and restore path`() {
        val state = BilingualTestState(app); state.setUp()
        try {
            val keyA = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
            val repoA = TranscriptRepository(app, TranscriptStore(TranscriptDatabase(app, "rp-${UUID.randomUUID()}.db"), AesHistoryCipher { keyA }))
            assertTrue(LanguagePair.setPair(app, "ta", "en"))
            val a = Phone("Pixel A").also { it.source = RepositoryBackupSource(app) { repoA } }
            assertEquals(SetUpResult.DONE, a.setUp()); assertEquals("OK", a.backUp().code)
            // The pair is in the settings document as its own object, never inside the preferences.
            app.appPrefs().edit().clear().commit(); LanguagePair.refresh()
            assertNull(LanguagePair.current(app))
            val keyB = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
            val repoB = TranscriptRepository(app, TranscriptStore(TranscriptDatabase(app, "rq-${UUID.randomUUID()}.db"), AesHistoryCipher { keyB }))
            val restorer = Phone("New phone").restorer(RepositoryRestoreTarget(app) { repoB })
            val session = found(runBlocking { restorer.list(password.copyOf()) })
            val done = runBlocking { restorer.restore(session, pick(session), notes = false, settings = true) } as RestoreResult.Done
            assertEquals(true, done.summary.settingsApplied); assertFalse(done.summary.languagePairDropped)
            assertEquals(PairState("ta", "en", "ta"), LanguagePair.current(app))
            session.close()
        } finally { state.tearDown() }
    }
    @Test fun `an invalid language pair in the settings is dropped and reported, and the other settings still apply`() {
        val a = Phone("Pixel A"); a.setUp()
        val vault = a.vault()
        val doc = JSONObject().put("format", LegacyFormat.BACKUP_FORMAT).put("version", 1).put("created_at", 0).put("transcripts", org.json.JSONArray())
            .put("preferences", JSONObject().put("weekly_word_goal", 700)).put("language_pair", JSONObject().put("on", true).put("first", "zz")).toString().toByteArray()
        putManifest(vault, JSONObject().put("settings", goodComponent(vault, 2, doc)))
        val target = RecordingTarget(); val restorer = a.restorer(target)
        val session = found(runBlocking { restorer.list(null) })
        val done = runBlocking { restorer.restore(session, pick(session), notes = false, settings = true) } as RestoreResult.Done
        assertNull(target.settings.single().languagePair); assertTrue(target.settings.single().languagePairDropped)
        assertTrue(done.summary.languagePairDropped); assertEquals(true, done.summary.settingsApplied)
        session.close()
    }

    private fun restoreWith(components: (BackupVault) -> JSONObject, notes: Boolean = true, settings: Boolean = true): Pair<RestoreResult, RecordingTarget> {
        // Every case starts from an empty account: an older case's manifest must not be the one that gets restored (audit L1).
        drive.files.clear()
        val a = Phone("Pixel A"); a.setUp()
        val vault = a.vault()
        putManifest(vault, components(vault))
        val target = RecordingTarget(); val restorer = a.restorer(target)
        val session = found(runBlocking { restorer.list(null) })
        val result = runBlocking { restorer.restore(session, pick(session), notes, settings) }
        session.close()
        return result to target
    }
    private fun assertFailedWritingNothing(outcome: Pair<RestoreResult, RecordingTarget>, reason: RestoreFailure) {
        assertEquals(reason, (outcome.first as RestoreResult.Failed).reason)
        assertEquals("nothing was written", 0, outcome.second.writes)
    }

    @Test fun `a blob that does not match its manifest entry writes nothing`() {
        // Wrong hash, wrong size, a settings blob named as notes, a damaged blob, a blob of another size in Drive.
        assertFailedWritingNothing(restoreWith({ v -> JSONObject().put("notes", goodComponent(v, 1, noteDocument("x")) { it.put("plain_sha256", "0".repeat(64)) }) }), RestoreFailure.CORRUPT)
        assertFailedWritingNothing(restoreWith({ v ->
            val doc = noteDocument("x"); val sealed = v.sealSmall(1, "B-" + "a".repeat(32), doc, maxPlainBytes = BackupArchive.MAX_BYTES)
            drive.put("B-" + "a".repeat(32), sealed)
            JSONObject().put("notes", JSONObject().put("blob", "B-" + "a".repeat(32)).put("plain_size", doc.size + 1).put("plain_sha256", sha(doc)).put("sealed_size", sealed.size).put("items", 1))
        }), RestoreFailure.CORRUPT)
        assertFailedWritingNothing(restoreWith({ v -> JSONObject().put("notes", goodComponent(v, GoogleBackupFormat.COMPONENT_SETTINGS, noteDocument("x"))) }), RestoreFailure.CORRUPT)
        assertFailedWritingNothing(restoreWith({ v ->
            goodComponent(v, 1, noteDocument("x")).also { e -> drive.files.values.first { it.name == e.getString("blob") }.let { f -> f.bytes[f.bytes.size - 3] = (f.bytes[f.bytes.size - 3].toInt() xor 1).toByte() } }.let { JSONObject().put("notes", it) }
        }), RestoreFailure.CORRUPT)
        assertFailedWritingNothing(restoreWith({ v ->
            goodComponent(v, 1, noteDocument("x")).also { e -> drive.files.values.first { it.name == e.getString("blob") }.let { f -> f.bytes = f.bytes + ByteArray(16) } }.let { JSONObject().put("notes", it) }
        }), RestoreFailure.CORRUPT)
    }
    @Test fun `a blob that is not in Drive is incomplete`() {
        assertFailedWritingNothing(restoreWith({ v ->
            goodComponent(v, 1, noteDocument("x")).also { e -> drive.files.values.removeAll { it.name == e.getString("blob") } }.let { JSONObject().put("notes", it) }
        }), RestoreFailure.INCOMPLETE)
    }
    @Test fun `if one chosen component is bad nothing at all is written, not even the good one`() {
        val outcome = restoreWith({ v ->
            JSONObject().put("notes", goodComponent(v, 1, noteDocument("good")))
                .put("settings", goodComponent(v, 2, settingsDocument()) { it.put("plain_sha256", "1".repeat(64)) })
        })
        assertFailedWritingNothing(outcome, RestoreFailure.CORRUPT)
        // The good component alone still restores.
        val good = restoreWith({ v -> JSONObject().put("notes", goodComponent(v, 1, noteDocument("good"))) }, settings = false)
        assertTrue(good.first is RestoreResult.Done); assertEquals(1, good.second.notes.size)
    }
    @Test fun `a document that breaks the backup rules or the JSON limits writes nothing`() {
        fun doc(text: String) = text.toByteArray()
        val invalidNote = doc("""{"format":"${LegacyFormat.BACKUP_FORMAT}","version":1,"created_at":0,"transcripts":[{"id":"bad id with spaces","created_at":1,"text":"x"}],"preferences":{}}""")
        assertFailedWritingNothing(restoreWith({ v -> JSONObject().put("notes", goodComponent(v, 1, invalidNote)) }), RestoreFailure.CORRUPT)
        assertFailedWritingNothing(restoreWith({ v -> JSONObject().put("notes", goodComponent(v, 1, doc("[".repeat(5000) + "]".repeat(5000)))) }), RestoreFailure.CORRUPT)
        assertFailedWritingNothing(restoreWith({ v -> JSONObject().put("notes", goodComponent(v, 1, doc("{'format':'x'}"))) }), RestoreFailure.CORRUPT)
        assertFailedWritingNothing(restoreWith({ v -> JSONObject().put("notes", goodComponent(v, 1, doc("not json at all"))) }), RestoreFailure.CORRUPT)
    }
    @Test fun `a failing write is reported and the settings are not applied after it`() {
        val a = Phone("Pixel A"); a.setUp(); a.backUp()
        val target = RecordingTarget().also { it.failNotes = true }
        val restorer = a.restorer(target)
        val session = found(runBlocking { restorer.list(null) })
        assertEquals(RestoreFailure.LOCAL, (runBlocking { restorer.restore(session, pick(session), true, true) } as RestoreResult.Failed).reason)
        assertEquals(0, target.settings.size)
        session.close()
    }
    @Test fun `a restore that is cancelled while downloading writes nothing`() {
        val a = Phone("Pixel A"); a.setUp(); a.backUp()
        val target = RecordingTarget(); val restorer = a.restorer(target)
        val session = found(runBlocking { restorer.list(null) })
        drive.before = { op, name -> if (op == "download" && name?.startsWith("B-") == true) throw kotlinx.coroutines.CancellationException("stopped") }
        assertThrows(kotlinx.coroutines.CancellationException::class.java) { runBlocking { restorer.restore(session, pick(session), true, true) } }
        assertEquals(0, target.writes)
        drive.before = { _, _ -> }
        assertTrue("and it can be tried again", runBlocking { restorer.restore(session, pick(session), true, true) } is RestoreResult.Done)
        session.close()
    }
    @Test fun `Drive errors during a restore are mapped and write nothing`() {
        val a = Phone("Pixel A"); a.setUp(); a.backUp()
        val target = RecordingTarget(); val restorer = a.restorer(target)
        val session = found(runBlocking { restorer.list(null) })
        for ((kind, expected) in listOf(DriveErrorKind.NETWORK to RestoreFailure.NETWORK, DriveErrorKind.AUTH to RestoreFailure.AUTH, DriveErrorKind.SERVER to RestoreFailure.SERVER, DriveErrorKind.TOO_LARGE to RestoreFailure.CORRUPT)) {
            drive.before = { op, name -> if (op == "download" && name?.startsWith("B-") == true) throw DriveException(kind, message = "x") }
            assertEquals(expected, (runBlocking { restorer.restore(session, pick(session), true, true) } as RestoreResult.Failed).reason)
        }
        assertEquals(0, target.writes)
        session.close()
    }
    @Test fun `closing the session wipes the keys`() {
        val a = Phone("Pixel A"); a.setUp(); a.backUp()
        val session = found(runBlocking { a.restorer(RecordingTarget()).list(null) })
        session.close()
        assertTrue(session.vault().isClosed)
    }

    @Test fun `a valid but deeply nested manifest is refused by the JSON check, not parsed`() {
        val a = Phone("Pixel A"); a.setUp()
        val vault = a.vault()
        val valid = JSONObject().put("v", 1).put("key_id", vault.keyId.toHex()).put("device_id", hex(16)).put("device_label", "Deep").put("app_version", "1")
            .put("seq", 1).put("created_at", now).put("components", JSONObject().put("notes", goodComponent(vault, 1, noteDocument("x")))).toString()
        val deep = valid.dropLast(1) + ",\"x\":" + "[".repeat(40) + "]".repeat(40) + "}"
        val name = "M-" + hex(16)
        drive.put(name, vault.sealManifest(name, deep.toByteArray()))
        found(runBlocking { a.restorer(RecordingTarget()).list(null) }).use { assertTrue(it.choices.isEmpty()); assertEquals(1, it.skipped) }
        // The same manifest without the nesting is accepted, so the depth was what refused it.
        val ok = "M-" + hex(16)
        drive.put(ok, vault.sealManifest(ok, valid.toByteArray()))
        found(runBlocking { a.restorer(RecordingTarget()).list(null) }).use { assertEquals(1, it.choices.size) }
    }
    @Test fun `a manifest with too many components is skipped`() {
        rejected({}, { v ->
            JSONObject().put("notes", goodComponent(v, 1, noteDocument("x"))).also { c -> for (i in 0 until 17) c.put("future$i", JSONObject().put("n", i)) }
        })
    }
    @Test fun `a download is limited to the declared size plus 4 KiB and a file of another size is never downloaded`() {
        val a = Phone("Pixel A"); a.setUp(); a.backUp()
        val target = RecordingTarget(); val restorer = a.restorer(target)
        val session = found(runBlocking { restorer.list(null) })
        val entry = pick(session).notes!!
        runBlocking { restorer.restore(session, pick(session), true, false) }
        assertEquals(entry.sealedSize + 4096, drive.lastDownloadLimit)
        // Drive's listing says another size: refused before any byte of it is fetched.
        drive.files.values.first { it.name == entry.blob }.let { it.bytes = it.bytes + ByteArray(16) }
        drive.log.clear()
        assertEquals(RestoreFailure.CORRUPT, (runBlocking { restorer.restore(session, pick(session), true, false) } as RestoreResult.Failed).reason)
        assertTrue("the blob was not downloaded", drive.log.none { it == "download:${entry.blob}" })
        session.close()
    }
    @Test fun `a choice from another session is stale`() {
        val a = Phone("Pixel A"); a.setUp(); a.backUp()
        val restorer = a.restorer(RecordingTarget())
        val first = found(runBlocking { restorer.list(null) })
        val second = found(runBlocking { restorer.list(null) })
        assertEquals(RestoreFailure.STALE, (runBlocking { restorer.restore(second, first.choices.first(), true, true) } as RestoreResult.Failed).reason)
        first.close(); second.close()
    }
}

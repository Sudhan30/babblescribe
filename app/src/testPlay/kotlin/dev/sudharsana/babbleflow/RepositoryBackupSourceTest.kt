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
import java.security.SecureRandom
import java.util.UUID
import javax.crypto.KeyGenerator

/** The real notes and settings source, and a whole backup of it through the engine into a fake Drive. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RepositoryBackupSourceTest {
    private val app: Context get() = RuntimeEnvironment.getApplication()
    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private lateinit var repo: TranscriptRepository
    private lateinit var source: RepositoryBackupSource

    @Before fun setUp() {
        app.appPrefs().edit().clear().commit()
        repo = TranscriptRepository(app, TranscriptStore(TranscriptDatabase(app, "backup-source-${UUID.randomUUID()}.db"), AesHistoryCipher { key }))
        source = RepositoryBackupSource(app) { repo }
    }

    private fun note(id: String, text: String) = TranscriptEntry(id = id, createdAt = 1_700_000_000_000, text = text, original = text, durationMs = 1000, languages = setOf("en"))
    private fun parts(versions: Boolean = true, settings: Boolean = true) = runBlocking { source.parts(versions, settings) }

    @Test fun `notes and settings are separate documents the file backup parser reads`() {
        runBlocking {
            repo.save(note("n1", "first note"), repo.policy()); repo.save(note("n2", "second note"), repo.policy())
        }
        app.appPrefs().edit().putInt("weekly_word_goal", 700).putString("appearance", "Dark").commit()
        val all = parts()
        assertEquals(listOf("notes", "settings"), all.map { it.key })
        assertEquals(listOf(GoogleBackupFormat.COMPONENT_NOTES, GoogleBackupFormat.COMPONENT_SETTINGS), all.map { it.component })
        val notes = BackupArchive.parseDocument(all[0].document)
        assertEquals(setOf("n1", "n2"), notes.entries.map { it.id }.toSet()); assertEquals(2, all[0].items)
        assertEquals("created_at is 0 so that unchanged notes are the same bytes", 0L, notes.createdAt)
        assertEquals(0, notes.preferences.length())
        val settings = BackupArchive.parseDocument(all[1].document)
        assertTrue(settings.entries.isEmpty()); assertEquals(700, settings.preferences.getInt("weekly_word_goal")); assertEquals("Dark", settings.preferences.getString("appearance"))
    }
    @Test fun `unchanged notes and settings are the same bytes every time`() {
        runBlocking { repo.save(note("n1", "first note"), repo.policy()) }
        val a = parts(); val b = parts()
        assertArrayEquals(a[0].document, b[0].document); assertArrayEquals(a[1].document, b[1].document)
        runBlocking { repo.save(note("n2", "another"), repo.policy()) }
        assertFalse(a[0].document.contentEquals(parts()[0].document))
    }
    @Test fun `a private session take is not in the backup`() {
        runBlocking {
            repo.save(note("public", "a saved note"), repo.policy())
            repo.save(note("secret", "a private take that must never be backed up"), repo.policy(privateSession = true))
        }
        val text = String(parts()[0].document)
        assertTrue(text.contains("a saved note")); assertFalse(text.contains("private take")); assertFalse(text.contains("secret"))
    }
    @Test fun `the picker decides what is in the backup`() {
        runBlocking { repo.save(note("n1", "first note"), repo.policy()) }
        val onlyNotes = parts(versions = false, settings = false)
        assertEquals(listOf("notes"), onlyNotes.map { it.key }); assertFalse(onlyNotes[0].versions)
        assertTrue(parts(versions = true, settings = false)[0].versions)
    }
    @Test fun `no key, token, address or backup key is in either document`() {
        app.appPrefs().edit().putString("server_api_key", "secret-fixture").putString("server_url", "https://private.invalid").putString("backup_recovery_key", "BFLOW1-RECOVERY").commit()
        val text = parts().joinToString { String(it.document) }
        for (secret in listOf("secret-fixture", "private.invalid", "RECOVERY", "api_key", "server_url")) assertFalse(secret, text.contains(secret))
    }

    @Test fun `a whole backup of the real source restores to the same notes and leaves the usage record alone`() {
        runBlocking {
            repo.save(note("n1", "first note வணக்கம்"), repo.policy()); repo.save(note("n2", "second note"), repo.policy())
        }
        val usage = UsageDatabase(app, "usage-${UUID.randomUUID()}.db")
        fun usageRows() = usage.readableDatabase.rawQuery("SELECT (SELECT count(*) FROM calls) + (SELECT count(*) FROM daily) + (SELECT count(*) FROM monthly)", null).use { it.moveToFirst(); it.getLong(0) }
        val before = usageRows()
        var now = 1_700_000_100_000L
        val drive = FakeDrive { now }
        val keystore = FakeKeystore()
        val index = BackupIndex(BackupIndexTest.MemoryStore(), { keystore.cipher() }, {}, { now }).also { it.connect("me@example.com") }
        val link = GoogleAccountLink(GrantingAuthorizer(), index, { true }, { DriveAbout("me@example.com", null, null) }, {}, lock = Mutex())
        val engine = GoogleBackup(index, link, source, { drive }, "Test phone", "1", { now }, SecureRandom(), Mutex())
        assertEquals(SetUpResult.DONE, runBlocking { engine.setUp("correct horse battery staple".toCharArray(), true, true) })
        assertEquals("OK", runBlocking { engine.run() }.code)
        val vault = BackupVault.fromMasterKey(BackupLedger(index).masterKey()!!)
        val manifest = JSONObject(String(vault.openManifest(drive.names("M-").single(), drive.files.values.first { it.name.startsWith("M-") }.bytes)))
        val blob = manifest.getJSONObject("components").getJSONObject("notes").getString("blob")
        val restored = BackupArchive.parseDocument(vault.openSmall(GoogleBackupFormat.COMPONENT_NOTES, blob, drive.files.values.first { it.name == blob }.bytes, maxPlainBytes = BackupArchive.MAX_BYTES))
        assertEquals(setOf("first note வணக்கம்", "second note"), restored.entries.map { it.text }.toSet())
        assertEquals("a backup writes no usage row", before, usageRows())
        assertEquals(manifest.getJSONObject("components").getJSONObject("notes").getInt("items"), 2)
    }

    @Test fun `earlier versions are in the notes document only when the picker says so`() {
        val versions = NoteVersions(NoteVersionDatabase(app, "bsv-${UUID.randomUUID()}.db"), AesHistoryCipher { key })
        val withVersions = TranscriptRepository(app, TranscriptStore(TranscriptDatabase(app, "bsn-${UUID.randomUUID()}.db"), AesHistoryCipher { key }), null, versions)
        val base = note("v1", "one")
        runBlocking {
            assertTrue(withVersions.save(base, withVersions.policy()))
            assertTrue(withVersions.save(base.copy(text = "two"), withVersions.policy(), VersionKind.POLISH))
        }
        val real = RepositoryBackupSource(app) { withVersions }
        val yes = runBlocking { real.parts(includeVersions = true, includeSettings = false) }.single()
        val no = runBlocking { real.parts(includeVersions = false, includeSettings = false) }.single()
        assertTrue(yes.versions); assertFalse(no.versions)
        assertEquals("with versions the earlier ones travel", 2, BackupArchive.parseDocument(yes.document).versions.getValue("v1").size)
        assertTrue("without them the document holds none", BackupArchive.parseDocument(no.document).versions.isEmpty())
        assertTrue(String(yes.document).length > String(no.document).length)
    }
}

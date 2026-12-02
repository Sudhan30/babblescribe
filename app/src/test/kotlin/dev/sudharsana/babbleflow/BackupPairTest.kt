package dev.sudharsana.babbleflow

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The language pair in a backup (design language-toggle section 7): its own root object `language_pair`, never a key in `preferences`, because
 * apps 0.18 to 0.20 reject a backup whose `preferences` holds a key they do not know. The file is untrusted input.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class BackupPairTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val support by lazy { BilingualTestState(app) }
    private val recovery = BackupRecoveryKey.generate()
    private val note = TranscriptEntry(id = "n1", createdAt = 1_700_000_000_000, text = "hello", original = "hello", title = "Mine")
    /** The `preferences` keys apps 0.18 to 0.20 accept. */
    private val settingNames0_20 = setOf(Dictionary.PREF_KEY, "weekly_word_goal", TranscriptionLanguages.PREF_KEY, "appearance", PhoneOnly.KEY)

    @Before fun setUp() = support.setUp()
    @After fun tearDown() = support.tearDown()

    private fun doc(pair: Any? = "absent", preferences: JSONObject = JSONObject()) =
        JSONObject().put("format", LegacyFormat.BACKUP_FORMAT).put("version", 1).put("created_at", 5)
            .put("transcripts", JSONArray().put(note.json())).put("preferences", preferences).also { if (pair != "absent") it.put("language_pair", pair) }

    private fun parse(root: JSONObject) = BackupArchive.parseDocument(root.toString().toByteArray())

    @Test fun `the pair round trips through an encrypted backup into another phone`() {
        LanguagePair.setPair(app, "ta", "en"); LanguagePair.setOn(app, true)
        val prefs = app.appPrefs()
        val bytes = BackupArchive.encrypt(BackupSnapshot(5, listOf(note), BackupArchive.settings(prefs), languagePair = BackupArchive.languagePair(prefs)), recovery)
        val snapshot = BackupArchive.decrypt(bytes, recovery)
        assertEquals(LanguagePairBackup(true, "ta"), snapshot.languagePair); assertFalse(snapshot.languagePairDropped)
        prefs.edit().clear().commit()
        assertTrue(BackupArchive.applySettings(prefs, snapshot.preferences, snapshot.polishing, snapshot.languagePair))
        assertEquals(PairState("ta", "en", "ta"), LanguagePair.current(app))
        assertEquals(setOf("ta", "en"), prefs.getStringSet(TranscriptionLanguages.PREF_KEY, null))
    }

    @Test fun `a switch that is off round trips as off`() {
        LanguagePair.setPair(app, "en", "ta"); LanguagePair.setOn(app, false)
        val snapshot = BackupArchive.decrypt(BackupArchive.encrypt(BackupSnapshot(5, listOf(note), languagePair = BackupArchive.languagePair(app.appPrefs())), recovery), recovery)
        assertEquals(LanguagePairBackup(false, "en"), snapshot.languagePair)
    }

    @Test fun `a phone that never set a pair writes no object, so its file is the file it always was`() {
        assertNull(BackupArchive.languagePair(app.appPrefs()))
        val plain = String(BackupArchive.encodeDocument(BackupSnapshot(5, listOf(note), BackupArchive.settings(app.appPrefs()))))
        assertFalse(plain.contains("language_pair"))
    }

    @Test fun `a backup without the object restores, and the phone's pair is left alone`() {
        LanguagePair.setPair(app, "en", "ta")
        val snapshot = parse(doc())
        assertNull(snapshot.languagePair); assertFalse(snapshot.languagePairDropped)
        assertTrue(BackupArchive.applySettings(app.appPrefs(), snapshot.preferences, snapshot.polishing, snapshot.languagePair))
        assertEquals("en", LanguagePair.current(app)!!.first)
    }

    @Test fun `an invalid object is dropped, flagged, and the notes still restore`() {
        val bad = listOf<Any?>(
            JSONObject().put("on", true),                                                       // a key missing
            JSONObject().put("on", true).put("first", "en").put("extra", 1),                   // a key too many
            JSONObject().put("on", "yes").put("first", "en"),                                   // on is not a boolean
            JSONObject().put("on", true).put("first", "zz"),                                    // not a known code
            JSONObject().put("on", true).put("first", JSONArray().put("en")),                   // first is not a string
            JSONObject().put("on", 1).put("first", "en"),
            "en", 5, JSONArray(),                                                              // not an object at all
        )
        for (value in bad) {
            val snapshot = parse(doc(value))
            assertNull(value.toString(), snapshot.languagePair); assertTrue(value.toString(), snapshot.languagePairDropped)
            assertEquals(1, snapshot.entries.size)
        }
        // A null or missing value is "none", not "dropped".
        assertFalse(parse(doc(JSONObject.NULL)).languagePairDropped)
    }

    @Test fun `the pair is never a preferences key, and a backup written now passes the 0_20 settings check`() {
        LanguagePair.setPair(app, "ta", "en")
        val settings = BackupArchive.settings(app.appPrefs())
        assertTrue(settings.keys().asSequence().all { it in settingNames0_20 })
        assertFalse(settings.has(LanguagePair.ON_KEY)); assertFalse(settings.has(LanguagePair.FIRST_KEY)); assertFalse(settings.has(LanguagePair.LAST_KEY))
        val written = JSONObject(String(BackupArchive.encodeDocument(BackupSnapshot(5, listOf(note), settings, languagePair = BackupArchive.languagePair(app.appPrefs())))))
        assertTrue(written.getJSONObject("preferences").keys().asSequence().all { it in settingNames0_20 })
        assertEquals(setOf("on", "first"), written.getJSONObject("language_pair").keys().asSequence().toSet())
        // A writer that put a pair key into preferences would be refused by an old phone, so this version refuses to write one, and ignores one it reads.
        assertThrows(IllegalArgumentException::class.java) { BackupArchive.encodeDocument(BackupSnapshot(5, listOf(note), JSONObject().put(LanguagePair.ON_KEY, true))) }
        assertFalse(parse(doc(preferences = JSONObject().put(LanguagePair.ON_KEY, true))).preferences.has(LanguagePair.ON_KEY))
    }

    @Test fun `it is not applied when preferences are not restored`() = runTest(StandardTestDispatcher()) {
        // BackupViewModel passes the pair to applySettings only inside the includePreferences branch; with no call nothing is written.
        LanguagePair.setPair(app, "en", "ta")
        val snapshot = parse(doc(JSONObject().put("on", false).put("first", "ta")))
        assertEquals(LanguagePairBackup(false, "ta"), snapshot.languagePair)
        assertEquals("en", LanguagePair.current(app)!!.first)
    }

    @Test fun `applySettings refuses a pair with an unknown code before writing anything`() {
        app.appPrefs().edit().clear().commit()
        assertThrows(IllegalArgumentException::class.java) {
            BackupArchive.applySettings(app.appPrefs(), JSONObject().put("weekly_word_goal", 500), null, LanguagePairBackup(true, "zz"))
        }
        assertEquals(1000, app.appPrefs().getInt("weekly_word_goal", 1000))
        assertFalse(app.appPrefs().contains(LanguagePair.ON_KEY))
    }
}

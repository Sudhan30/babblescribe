package dev.sudharsana.babbleflow

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.util.UUID
import javax.crypto.KeyGenerator

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class BackupArchiveTest {
    private val app get()=RuntimeEnvironment.getApplication()
    private val recovery=BackupRecoveryKey.generate()
    private val note=TranscriptEntry(id="public-fixture",createdAt=1_700_000_000_000,text="Edited வணக்கம்",original="Hello வணக்கம்",title="A note",pinned=true,durationMs=1000,languages=setOf("en","ta"))
    private fun repo():TranscriptRepository {
        val key=KeyGenerator.getInstance("AES").apply {init(256)}.generateKey()
        return TranscriptRepository(app,TranscriptStore(TranscriptDatabase(app,"backup-${UUID.randomUUID()}.db"),AesHistoryCipher {key}))
    }
    @Before fun reset() {app.appPrefs().edit().clear().commit()}
    @Test fun `backup restores Tamil original edits and metadata under a different phone key`()=runBlocking {
        val source=repo();source.save(note,source.policy())
        val archive=BackupArchive.encrypt(BackupSnapshot(1_700_000_000_100,source.entries()),recovery)
        assertFalse(String(archive,Charsets.ISO_8859_1).contains("Edited"))
        val snapshot=BackupArchive.decrypt(archive,recovery)
        val destination=repo();val imported=destination.importBackup(snapshot.entries)
        assertEquals(1,imported.added);assertEquals(note,destination.entries().single())
        assertEquals(2,destination.entries().single().words)
        assertEquals(BackupImportResult(0,1,0),destination.importBackup(snapshot.entries))
        assertEquals(1,destination.entries().size)
    }
    @Test fun `a backup holds neither Stop time, in a note or in a version, and a restored note reads null`()=runBlocking {
        val timed=note.copy(stopToSpeechMs=1_200,stopToPolishedMs=4_800)
        val version=NoteVersion("11111111-1111-4111-8111-111111111111",timed.id,VersionKind.TRANSCRIPTION,raw="Hello வணக்கம்",text="Edited வணக்கம்",baseline=true,
            speech=VersionSpeech(provider="p",model="m",stopToSpeechMs=1_200),polish=VersionPolish(outcome="cleaned",stopToPolishedMs=4_800),createdAt=1_700_000_000_000)
        // The version is valid and holds the time where the encrypted store writes it ...
        assertTrue(version.json(withTimings=true).toString().contains("stop_to_speech_ms"))
        // ... but what a backup writes holds neither key, anywhere.
        val json=BackupArchive.noteJson(timed,listOf(version)).toString()
        assertFalse(json,json.contains("stop_to"))
        val snapshot=BackupArchive.decrypt(BackupArchive.encrypt(BackupSnapshot(1_700_000_000_100,listOf(timed),versions=mapOf(timed.id to listOf(version))),recovery),recovery)
        val restored=snapshot.entries.single()
        assertNull(restored.stopToSpeechMs);assertNull(restored.stopToPolishedMs)
        assertEquals(timed.copy(stopToSpeechMs=null,stopToPolishedMs=null),restored)
        val v=snapshot.versions.getValue(timed.id).single()
        assertNull(v.speech!!.stopToSpeechMs);assertNull(v.polish!!.stopToPolishedMs)
    }
    @Test fun `a restored document that carries the Stop times for a note or a version is not trusted for them`() {
        val version=NoteVersion("11111111-1111-4111-8111-111111111111",note.id,VersionKind.TRANSCRIPTION,raw="Hello வணக்கம்",text="Edited வணக்கம்",baseline=true,
            speech=VersionSpeech(provider="p",model="m"),polish=VersionPolish(outcome="cleaned"),createdAt=1_700_000_000_000)
        val doc=JSONObject(String(BackupArchive.encodeDocument(BackupSnapshot(1_700_000_000_100,listOf(note),versions=mapOf(note.id to listOf(version))))))
        val n=doc.getJSONArray("transcripts").getJSONObject(0)
        n.put("stop_to_speech_ms",1_200).put("stop_to_polished_ms",4_800)
        val v=n.getJSONArray("versions").getJSONObject(0)
        v.getJSONObject("speech").put("stop_to_speech_ms",1_200);v.getJSONObject("polish").put("stop_to_polished_ms",99_999_999_999L)
        val restored=BackupArchive.parseDocument(doc.toString().toByteArray())
        assertNull(restored.entries.single().stopToSpeechMs);assertNull(restored.entries.single().stopToPolishedMs)
        val rv=restored.versions.getValue(note.id).single()
        assertNull(rv.speech!!.stopToSpeechMs);assertNull(rv.polish!!.stopToPolishedMs)
        // The version contract caps a time at one hour on its own too, for the encrypted store.
        v.getJSONObject("speech").put("stop_to_speech_ms",1_200);v.getJSONObject("polish").put("stop_to_polished_ms",99_999_999_999L)
        val capped=VersionValidator.payload(note.id,version.id,v.put("id",version.id))!!
        assertEquals(1_200L,capped.speech!!.stopToSpeechMs);assertNull(capped.polish!!.stopToPolishedMs)
    }
    @Test fun `recovery key detects typing errors and normalizes whitespace and case`() {
        assertEquals(recovery,BackupRecoveryKey.normalize("\n"+recovery.lowercase()+"\n"))
        val changed=recovery.dropLast(1)+if(recovery.last()=='A')"B" else "A"
        assertThrows(IllegalArgumentException::class.java) {BackupRecoveryKey.decode(changed)}
        assertThrows(IllegalArgumentException::class.java) {BackupRecoveryKey.decode("my password")}
    }
    @Test fun `wrong keys corrupted ciphertext and unencrypted exports cannot unlock`() {
        val archive=BackupArchive.encrypt(BackupSnapshot(123,listOf(note)),recovery)
        assertThrows(IllegalArgumentException::class.java) {BackupArchive.decrypt(archive,BackupRecoveryKey.generate())}
        val corrupted=archive.copyOf().apply {this[lastIndex]=(this[lastIndex].toInt() xor 1).toByte()}
        assertThrows(IllegalArgumentException::class.java) {BackupArchive.decrypt(corrupted,recovery)}
        assertThrows(IllegalArgumentException::class.java) {BackupArchive.decrypt("{\"transcripts\":[]}".toByteArray(),recovery)}
        assertFalse(BackupArchive.encrypt(BackupSnapshot(123,listOf(note)),recovery).contentEquals(archive))
    }
    @Test fun `backup settings are allowlisted and never copy tokens endpoints or backup keys`() {
        val prefs=app.appPrefs()
        prefs.edit().putString("server_api_key","secret-fixture").putString("server_url","https://private.invalid")
            .putString("provider_profiles","private profiles").putString("backup_recovery_key",recovery)
            .putString(Dictionary.PREF_KEY,"குரல்").putInt("weekly_word_goal",500).commit()
        val settings=BackupArchive.settings(prefs)
        val json=settings.toString()
        assertFalse(json.contains("secret-fixture"));assertFalse(json.contains("private.invalid"));assertFalse(json.contains(recovery))
        assertEquals("குரல்",settings.getString(Dictionary.PREF_KEY))
        prefs.edit().putString(Dictionary.PREF_KEY,"Existing").commit()
        assertTrue(BackupArchive.applySettings(prefs,settings))
        assertEquals(setOf("Existing","குரல்"),Dictionary.load(prefs).toSet())
        assertEquals(500,prefs.getInt("weekly_word_goal",0))
    }
    @Test fun `a phone that never set a goal, a language or an appearance writes none of them`() {
        val prefs=app.appPrefs()
        val settings=BackupArchive.settings(prefs)
        assertFalse(settings.has("weekly_word_goal"));assertFalse(settings.has(TranscriptionLanguages.PREF_KEY));assertFalse(settings.has("appearance"))
        // The restore of that file into another phone must not invent them either, and must not overwrite what the other phone chose.
        prefs.edit().putInt("weekly_word_goal",500).putString("appearance","Dark").putStringSet(TranscriptionLanguages.PREF_KEY,setOf("en")).commit()
        val empty=BackupArchive.decrypt(BackupArchive.encrypt(BackupSnapshot(1,listOf(note),settings),recovery),recovery)
        assertTrue(BackupArchive.applySettings(prefs,empty.preferences))
        assertEquals(500,prefs.getInt("weekly_word_goal",0));assertEquals("Dark",prefs.getString("appearance",null));assertEquals(setOf("en"),TranscriptionLanguages.saved(prefs))
        // Into a phone with nothing set, the restore leaves all three unset.
        prefs.edit().clear().commit()
        assertTrue(BackupArchive.applySettings(prefs,empty.preferences))
        assertFalse(prefs.contains("weekly_word_goal"));assertFalse(prefs.contains("appearance"));assertFalse(prefs.contains(TranscriptionLanguages.PREF_KEY))
    }
    @Test fun `a goal, a language and an appearance the person set are written and restored`() {
        val prefs=app.appPrefs()
        prefs.edit().putInt("weekly_word_goal",500).putString("appearance","Dark").putStringSet(TranscriptionLanguages.PREF_KEY,setOf("en","ta")).commit()
        val settings=BackupArchive.settings(prefs)
        assertEquals(500,settings.getInt("weekly_word_goal"));assertEquals("Dark",settings.getString("appearance"))
        assertEquals(2,settings.getJSONArray(TranscriptionLanguages.PREF_KEY).length())
        val restored=BackupArchive.decrypt(BackupArchive.encrypt(BackupSnapshot(1,listOf(note),settings),recovery),recovery)
        prefs.edit().clear().commit()
        assertTrue(BackupArchive.applySettings(prefs,restored.preferences))
        assertEquals(500,prefs.getInt("weekly_word_goal",0));assertEquals("Dark",prefs.getString("appearance",null));assertEquals(setOf("en","ta"),TranscriptionLanguages.saved(prefs))
    }
    @Test fun `a backup from an older version that carries the default goal still restores and validation is unchanged`() {
        val prefs=app.appPrefs()
        // Older versions wrote 1000 for everyone. It restores as an ordinary goal: this version cannot tell it from a chosen 1000.
        val old=JSONObject().put("weekly_word_goal",1000).put("appearance","System").put(TranscriptionLanguages.PREF_KEY,org.json.JSONArray())
        val snapshot=BackupArchive.decrypt(BackupArchive.encrypt(BackupSnapshot(1,listOf(note),old),recovery),recovery)
        assertEquals(1,BackupArchive.decrypt(BackupArchive.encrypt(BackupSnapshot(1,listOf(note),JSONObject()),recovery),recovery).entries.size)
        assertTrue(BackupArchive.applySettings(prefs,snapshot.preferences))
        assertEquals(1000,prefs.getInt("weekly_word_goal",0))
        // The same checks as before: out of range or wrong type is refused, and no key is required.
        listOf(0,100_001).forEach {assertThrows(IllegalArgumentException::class.java) {BackupArchive.applySettings(prefs,JSONObject().put("weekly_word_goal",it))}}
        assertThrows(IllegalArgumentException::class.java) {BackupArchive.applySettings(prefs,JSONObject().put("weekly_word_goal","1000"))}
        assertTrue(BackupArchive.applySettings(prefs,JSONObject()))
        assertEquals(1000,prefs.getInt("weekly_word_goal",0))
        val plain=JSONObject(String(BackupArchive.encodeDocument(BackupSnapshot(1,listOf(note),BackupArchive.settings(app.appPrefs().also {it.edit().clear().commit()})))))
        assertEquals(LegacyFormat.BACKUP_FORMAT,plain.getString("format"));assertEquals(1,plain.getInt("version"))
    }
    @Test fun `the connection and flow keys are never backed up or applied from a backup that carries one`() {
        val prefs=app.appPrefs()
        val newKeys=listOf("connections","speech_flow_v2","polish_flow","writing_choice","connection_aliases","routing_version",TitleButtonRoute.LAST_READ_READY_PREF)
        prefs.edit().apply {newKeys.forEach {putString(it,"private-$it")}}.putInt("weekly_word_goal",500).commit()
        val json=BackupArchive.settings(prefs).toString()
        newKeys.forEach {assertFalse("$it leaked into the backup",json.contains(it) || json.contains("private-$it"))}
        newKeys.forEach {key ->
            // Export stays strict so a bug cannot leak one. Restore ignores a key it does not know (ADR-009 section 8), and never applies it.
            assertTrue(BackupArchive.applySettings(prefs,JSONObject().put(key,"x")))
            assertEquals("private-$key",prefs.getString(key,null))
            assertThrows(IllegalArgumentException::class.java) {BackupArchive.encrypt(BackupSnapshot(1,listOf(note),JSONObject().put(key,"x")),recovery)}
        }
    }
    @Test fun `conflicting edits are preserved and repeated restore does not inflate history`()=runBlocking {
        val destination=repo();destination.save(note.copy(text="My newer local edit"),destination.policy())
        assertEquals(BackupImportResult(1,0,1),destination.importBackup(listOf(note)))
        assertEquals(setOf("My newer local edit",note.text),destination.entries().map {it.text}.toSet())
        assertEquals(BackupImportResult(0,1,0),destination.importBackup(listOf(note)))
        assertEquals(2,destination.entries().size)
    }
    @Test fun `malformed batch is rejected before any existing history changes`()=runBlocking {
        val destination=repo();destination.save(note,destination.policy())
        try {destination.importBackup(listOf(note.copy(id="new"),note.copy(id="bad",text="")));fail("Expected invalid import")}
        catch(_:IllegalArgumentException) {}
        assertEquals(listOf(note),destination.entries())
        assertThrows(IllegalArgumentException::class.java) {BackupArchive.encrypt(BackupSnapshot(1,listOf(note,note)),recovery)}
        assertThrows(IllegalArgumentException::class.java) {BackupArchive.encrypt(BackupSnapshot(1,listOf(note),JSONObject().put("server_url","private")),recovery)}
        Unit
    }
    @Test fun `bounded file reads reject large payloads`() {
        assertThrows(IllegalArgumentException::class.java) {BackupArchive.readBounded(ByteArrayInputStream(ByteArray(BackupArchive.MAX_BYTES+1)))}
    }
    @Test fun `write failure rolls back the whole imported batch`() {
        val secret=KeyGenerator.getInstance("AES").apply {init(256)}.generateKey()
        val cipher=AesHistoryCipher {secret}
        val store=TranscriptStore(TranscriptDatabase(app,"rollback-${UUID.randomUUID()}.db"),object:HistoryCipher {
            override fun encrypt(bytes:ByteArray,aad:ByteArray):ByteArray {
                if(String(aad).startsWith("fail:"))error("Simulated storage failure")
                return cipher.encrypt(bytes,aad)
            }
            override fun decrypt(bytes:ByteArray,aad:ByteArray)=cipher.decrypt(bytes,aad)
        })
        store.put(note)
        assertThrows(IllegalStateException::class.java) {store.importBackup(listOf(note.copy(id="first"),note.copy(id="fail")))}
        assertEquals(listOf(note),store.all())
    }
    @Test fun `analytics metadata round trips and older copies enrich without duplicating notes`()=runBlocking {
        val withTiming=note.copy(recognitionMs=1200,textProcessingMs=400,speechMode="remote",requestedLanguage="ta",reportedLanguage="ta")
        val bytes=BackupArchive.encrypt(BackupSnapshot(123,listOf(withTiming)),recovery)
        assertEquals(withTiming,BackupArchive.decrypt(bytes,recovery).entries.single())
        val destination=repo();destination.save(note,destination.policy())
        assertEquals(BackupImportResult(0,1,0),destination.importBackup(listOf(withTiming)))
        assertEquals(withTiming,destination.entries().single())
        assertEquals(BackupImportResult(0,1,0),destination.importBackup(listOf(note)))
        assertEquals(withTiming,destination.entries().single())
        val legacy=note.json();assertFalse(legacy.has("recognition_ms"));assertEquals(note,TranscriptEntry.fromJson(legacy))
    }
}

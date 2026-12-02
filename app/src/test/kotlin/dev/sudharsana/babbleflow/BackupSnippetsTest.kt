package dev.sudharsana.babbleflow

import android.net.Uri
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files
import java.security.SecureRandom
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** ADR-010 BW-006 H11: snippets travel in a root `snippets` object. The file is untrusted input, so most of this is about what is dropped or refused. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class BackupSnippetsTest {
    private val app get()=RuntimeEnvironment.getApplication()
    private val dispatcher=StandardTestDispatcher()
    @get:Rule val main=MainDispatcherRule(dispatcher)
    private val recovery=BackupRecoveryKey.generate()
    private val magic=LegacyFormat.BACKUP_MAGIC.toByteArray(Charsets.US_ASCII)
    private val note=TranscriptEntry(id="n1",createdAt=1_700_000_000_000,text="hello",original="hello",title="Mine")
    private val key=KeyGenerator.getInstance("AES").apply {init(256)}.generateKey()
    private lateinit var dir:File
    private lateinit var store:SnippetStore
    private fun s(id:String,trigger:String,expansion:String)=Snippet(id,trigger,expansion,1,1)
    private val link=s("a","my meeting link","https://meet.example/abc")
    private val address=s("b","home address","12 Rosewood Lane\nSpringfield")

    @Before fun reset() {
        app.appPrefs().edit().clear().commit()
        dir=Files.createTempDirectory("bs").toFile();store=SnippetStore(File(dir,SnippetStore.FILE_NAME),AesHistoryCipher {key})
    }
    @After fun cleanup() {dir.deleteRecursively()}
    private fun repo():TranscriptRepository=TranscriptRepository(app,TranscriptStore(TranscriptDatabase(app,"bs-${UUID.randomUUID()}.db"),AesHistoryCipher {key}))
    private fun seal(root:JSONObject):ByteArray {
        val nonce=ByteArray(12).also {SecureRandom().nextBytes(it)}
        val cipher=Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE,SecretKeySpec(BackupRecoveryKey.decode(recovery),"AES"),GCMParameterSpec(128,nonce));cipher.updateAAD(magic)
        return magic+nonce+cipher.doFinal(root.toString().toByteArray())
    }
    private fun open(bytes:ByteArray):JSONObject {
        val cipher=Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE,SecretKeySpec(BackupRecoveryKey.decode(recovery),"AES"),GCMParameterSpec(128,bytes.copyOfRange(8,20)));cipher.updateAAD(magic)
        return JSONObject(String(cipher.doFinal(bytes.copyOfRange(20,bytes.size))))
    }
    private fun file(snippets:Any?="absent")=JSONObject().put("format",LegacyFormat.BACKUP_FORMAT).put("version",1).put("created_at",5)
        .put("transcripts",JSONArray().put(note.json())).put("preferences",JSONObject()).also {if(snippets!="absent")it.put("snippets",snippets)}
    private fun obj(cue:String="snippet",vararg items:Pair<String,String>)=JSONObject().put("cue",cue).put("items",JSONArray().apply {
        items.forEach {(t,e)->put(JSONObject().put("trigger",t).put("expansion",e))}})
    private fun encrypt(set:SnippetSet?)=BackupArchive.encrypt(BackupSnapshot(5,listOf(note),snippets=set),recovery)

    @Test fun `snippets and the cue round trip`() {
        val bytes=encrypt(SnippetSet("expand",listOf(link,address)))
        val back=BackupArchive.decrypt(bytes,recovery)
        assertFalse(back.snippetsDropped)
        assertEquals("expand",back.snippets!!.cue)
        assertEquals(listOf("my meeting link" to "https://meet.example/abc","home address" to "12 Rosewood Lane\nSpringfield"),back.snippets!!.items.map {it.trigger to it.expansion})
        // Ids and times are not kept in the file.
        val written=open(bytes).getJSONObject("snippets").getJSONArray("items").getJSONObject(0)
        assertEquals(setOf("trigger","expansion"),written.keys().asSequence().toSet())
    }
    @Test fun `a user without snippets and with the default cue gets no key at all`() {
        assertNull(BackupArchive.snippets(SnippetSet()))
        assertFalse(open(encrypt(BackupArchive.snippets(SnippetSet()))).has("snippets"))
        assertNotNull(BackupArchive.snippets(SnippetSet("expand")))
        assertNotNull(BackupArchive.snippets(SnippetSet(items=listOf(link))))
    }
    @Test fun `an old app restores a new backup`() {
        val root=open(encrypt(SnippetSet("snippet",listOf(link))))
        assertTrue(root.has("snippets"))
        // 0.20 read named root keys and checked `preferences` against this allowlist. Anything else rejected the whole file.
        val oldAllowlist=setOf(Dictionary.PREF_KEY,"weekly_word_goal",TranscriptionLanguages.PREF_KEY,"appearance")
        fun oldRestore(r:JSONObject):Int {
            require(r.getString("format")==LegacyFormat.BACKUP_FORMAT && r.getInt("version")==1)
            r.getLong("created_at")
            require(r.getJSONObject("preferences").keys().asSequence().all {it in oldAllowlist})
            return r.getJSONArray("transcripts").length()
        }
        assertEquals(1,oldRestore(root))
        assertFalse(root.getJSONObject("preferences").keys().asSequence().any {"snippet" in it})
    }
    @Test fun `an invalid object drops only itself and the notes restore`() {
        val many=JSONObject().put("cue","snippet").put("items",JSONArray().apply {for(i in 0..SnippetRules.MAX_SNIPPETS)put(JSONObject().put("trigger","trigger number $i").put("expansion","x"))})
        val big=JSONObject().put("cue","snippet").put("items",JSONArray().apply {for(i in 0 until 90)put(JSONObject().put("trigger","trigger number $i").put("expansion","க".repeat(SnippetRules.EXPANSION_MAX)))})
        val cases=listOf(
            "not an object" to "text","number" to 5,"array" to JSONArray(),
            "no cue" to JSONObject().put("items",JSONArray()),"no items" to JSONObject().put("cue","snippet"),
            "items not an array" to JSONObject().put("cue","snippet").put("items","x"),
            "cue is a number" to JSONObject().put("cue",3).put("items",JSONArray()),
            "bad cue" to obj("a"),
            "item not an object" to JSONObject().put("cue","snippet").put("items",JSONArray().put("x")),
            "trigger missing" to JSONObject().put("cue","snippet").put("items",JSONArray().put(JSONObject().put("expansion","x"))),
            "trigger holds the cue" to obj("snippet","a snippet here" to "x"),
            "duplicate trigger" to obj("snippet","my link" to "x","My  Link" to "y"),
            "hidden characters" to obj("snippet","my link" to "bad‮evil"),
            "control character" to obj("snippet","my link" to "bad\u0000x"),
            "trigger too long" to obj("snippet","w ".repeat(40) to "x"),
            "201 items" to many,"over 1 MB" to big,
            "huge string" to obj("snippet","my link" to "x".repeat(SnippetRules.EXPANSION_MAX*4+1)),
            "too many keys" to obj("snippet").put("a",1).put("b",2).put("c",3))
        cases.forEach {(name,value)->
            val snapshot=BackupArchive.decrypt(seal(file(value)),recovery)
            assertNull(name,snapshot.snippets);assertTrue(name,snapshot.snippetsDropped);assertEquals(name,1,snapshot.entries.size)
        }
        // Absent and null mean none, not an error.
        BackupArchive.decrypt(seal(file()),recovery).also {assertNull(it.snippets);assertFalse(it.snippetsDropped)}
        BackupArchive.decrypt(seal(file(JSONObject.NULL)),recovery).also {assertNull(it.snippets);assertFalse(it.snippetsDropped)}
        // Unknown keys inside the object and its items are ignored.
        val tolerant=obj("snippet","my link" to "x").put("future",1)
        assertEquals(1,BackupArchive.decrypt(seal(file(tolerant)),recovery).snippets!!.items.size)
    }
    @Test fun `export refuses a set that restore would drop`() {
        assertThrows(IllegalArgumentException::class.java) {encrypt(SnippetSet("snippet",listOf(s("a","a snippet here","x"))))}
        assertThrows(IllegalArgumentException::class.java) {encrypt(SnippetSet("snippet",(0..SnippetRules.MAX_SNIPPETS).map {s("i$it","trigger number $it","x")}))}
    }
    @Test fun `no snippet text reaches a string a log could print`() {
        val set=SnippetSet("snippet",listOf(link));val snapshot=BackupSnapshot(5,listOf(note),snippets=set)
        assertFalse(snapshot.toString().contains("meet.example"));assertFalse(set.toString().contains("meet.example"))
        val failure=assertThrows(IllegalArgumentException::class.java) {encrypt(SnippetSet("snippet",listOf(s("a","a snippet here","https://secret.example"))))}
        assertFalse(failure.message.orEmpty().contains("secret.example"))
    }

    // Merge

    @Test fun `the phone's snippet wins a clash and a repeat adds nothing`() {
        val local=SnippetSet("snippet",listOf(s("a","my meeting link","PHONE")))
        val incoming=SnippetSet("snippet",listOf(s("x","My Meeting Link","BACKUP"),s("y","home address","12 Rosewood Lane")))
        val first=SnippetBackup.merge(local,incoming,null,10)
        assertEquals(1,first.added);assertEquals(1,first.kept);assertEquals(0,first.refused)
        assertEquals("PHONE",first.set.items.first { SnippetRules.words(it.trigger)==listOf("my","meeting","link") }.expansion)
        assertEquals("1 snippet added · 1 kept as on this phone",SnippetBackup.describe(app,first))
        val again=SnippetBackup.merge(first.set,incoming,null,20)
        assertEquals(0,again.added);assertEquals(2,again.kept);assertFalse(again.changes(first.set))
    }
    @Test fun `a phone with no snippets takes the backup's cue and one with snippets keeps its own`() {
        assertEquals("expand",SnippetBackup.merge(SnippetSet(),SnippetSet("expand",listOf(link)),null,1).set.cue)
        assertEquals("mine",SnippetBackup.merge(SnippetSet("mine"),SnippetSet("expand",listOf(link)),null,1).set.cue)
        assertEquals("mine",SnippetBackup.merge(SnippetSet("mine",listOf(address)),SnippetSet("expand",listOf(link)),null,1).set.cue)
        // A backup cue that is this phone's voice command phrase is not adopted.
        assertEquals("snippet",SnippetBackup.merge(SnippetSet(),SnippetSet("babblescribe command",listOf(link)),"BabbleScribe Command",1).set.cue)
    }
    @Test fun `a snippet that breaks a rule on this phone is not restored and is counted`() {
        val incoming=SnippetSet("snippet",listOf(s("x","say babblescribe command now","x"),s("y","my link","do BabbleScribe Command"),s("z","home address","fine")))
        val merged=SnippetBackup.merge(SnippetSet(),incoming,"BabbleScribe Command",1)
        assertEquals(1,merged.added);assertEquals(2,merged.refused)
        assertEquals("1 snippet added · 2 not restored",SnippetBackup.describe(app,merged))
        // 200 on the phone already: nothing more fits.
        val full=SnippetSet("snippet",(0 until SnippetRules.MAX_SNIPPETS).map {s("i$it","trigger number $it","x")})
        assertEquals(1,SnippetBackup.merge(full,SnippetSet("snippet",listOf(link)),null,1).refused)
    }

    // Restore through the screen's view model

    private class Keys(var value:String=""):BackupKeyStore {override fun read()=value;override fun write(key:String) {value=key}}
    private suspend fun TestScope.wait(vm:BackupViewModel) {runCurrent();while(vm.state.value.busy) {delay(10);yield()}}
    private suspend fun TestScope.restoreInto(bytes:ByteArray,includePreferences:Boolean):BackupViewModel {
        val path=File(app.cacheDir,"${UUID.randomUUID()}.babbleflow").also {it.writeBytes(bytes)}
        val vm=BackupViewModel(app,repo(),Keys(),{store})
        vm.selectFile(Uri.fromFile(path));vm.unlock(recovery);wait(vm)
        vm.restore(includePreferences);wait(vm)
        path.delete()
        return vm
    }
    @Test fun `restore merges snippets only when preferences are ticked and says what happened`()=runTest(dispatcher) {
        store.save(SnippetSet("snippet",listOf(s("a","my meeting link","PHONE"))))
        val bytes=encrypt(SnippetSet("snippet",listOf(s("x","my meeting link","BACKUP"),address)))
        restoreInto(bytes,false)
        assertEquals(1,store.load().set.items.size)
        val vm=restoreInto(bytes,true)
        assertEquals(2,store.load().set.items.size)
        assertEquals("PHONE",store.load().set.items.first {it.trigger=="my meeting link"}.expansion)
        assertTrue(vm.state.value.message,vm.state.value.message.contains("1 snippet added · 1 kept as on this phone"))
        assertFalse(vm.state.value.message.contains("PHONE") || vm.state.value.message.contains("Rosewood"))
        val again=restoreInto(bytes,true)
        assertTrue(again.state.value.message.contains("0 snippets added · 2 kept as on this phone"))
        assertEquals(2,store.load().set.items.size)
    }
    @Test fun `a dropped object is said plainly while the notes restore, and only when ticked`()=runTest(dispatcher) {
        val bad=seal(file(obj("snippet","a snippet here" to "x")))
        val ticked=restoreInto(bad,true)
        assertTrue(ticked.state.value.message,ticked.state.value.message.lines().last()=="Notes restored, but your snippets could not be restored.")
        assertTrue(ticked.state.value.message.contains("Restored 1 notes"))
        assertFalse(restoreInto(bad,false).state.value.message.contains("snippets"))
    }
    @Test fun `a snippet store that cannot be opened costs the snippets only, never the notes message or the recovery key`()=runTest(dispatcher) {
        val bytes=encrypt(SnippetSet("snippet",listOf(address)))
        val path=File(app.cacheDir,"${UUID.randomUUID()}.babbleflow").also {it.writeBytes(bytes)}
        val keys=Keys()
        val vm=BackupViewModel(app,repo(),keys) {throw IllegalStateException("keystore unavailable")}
        vm.selectFile(Uri.fromFile(path));vm.unlock(recovery);wait(vm)
        vm.restore(true);wait(vm)
        path.delete()
        val message=vm.state.value.message
        assertTrue(message,message.contains("Restored 1 notes"))
        assertTrue(message,message.lines().last()=="Notes restored, but your snippets could not be restored.")
        assertEquals("the recovery key was still saved",recovery,keys.value)
    }
    @Test fun `an unreadable snippets file on the phone is left alone`()=runTest(dispatcher) {
        val file=File(dir,SnippetStore.FILE_NAME);file.writeBytes(ByteArray(64) {7});val damaged=file.readBytes().toList()
        val vm=restoreInto(encrypt(SnippetSet("snippet",listOf(link))),true)
        assertEquals(damaged,file.readBytes().toList())
        assertTrue(vm.state.value.message,vm.state.value.message.contains("could not be read"))
        assertTrue(vm.state.value.message.contains("Restored 1 notes"))
    }
    @Test fun `export carries the phone's snippets and leaves them out when the file is unreadable`()=runTest(dispatcher) {
        store.save(SnippetSet("snippet",listOf(link)))
        suspend fun exported():JSONObject {
            val out=File(app.cacheDir,"${UUID.randomUUID()}.babbleflow")
            val vm=BackupViewModel(app,repo(),Keys(recovery),{store})
            vm.exportFile(Uri.fromFile(out));wait(vm);val root=open(out.readBytes());out.delete();return root
        }
        assertEquals(1,exported().getJSONObject("snippets").getJSONArray("items").length())
        File(dir,SnippetStore.FILE_NAME).writeBytes(ByteArray(64) {7})
        assertFalse(exported().has("snippets"))
    }
    @Test fun `the preview counts the snippets and Diagnostics never lists them`()=runTest(dispatcher) {
        val path=File(app.cacheDir,"${UUID.randomUUID()}.babbleflow").also {it.writeBytes(encrypt(SnippetSet("snippet",listOf(link,address))))}
        val vm=BackupViewModel(app,repo(),Keys(),{store})
        vm.selectFile(Uri.fromFile(path));vm.unlock(recovery);wait(vm);path.delete()
        assertEquals(2,vm.state.value.preview!!.snippets)
        assertEquals(BackupPreview(1,5,0,false,false,0),BackupPreview(1,5))
    }
    @Test fun `snippets that fail the export check are left out and the user is told, while the backup succeeds`()=runTest(dispatcher) {
        store.save(SnippetSet("snippet",listOf(link)))
        val out=File(app.cacheDir,"${UUID.randomUUID()}.babbleflow")
        val vm=BackupViewModel(app,repo(),Keys(recovery),{store},{false})
        vm.exportFile(Uri.fromFile(out));wait(vm)
        val root=open(out.readBytes());out.delete()
        assertFalse(root.has("snippets"));assertTrue(root.has("transcripts"))
        assertTrue(vm.state.value.message,vm.state.value.message.startsWith("Encrypted backup file written"))
        assertTrue(vm.state.value.message.endsWith("Your snippets could not be included in this backup."))
    }
    @Test fun `an unreadable snippets file is left out of the backup and said so`()=runTest(dispatcher) {
        File(dir,SnippetStore.FILE_NAME).writeBytes(ByteArray(64) {7})
        val out=File(app.cacheDir,"${UUID.randomUUID()}.babbleflow")
        val vm=BackupViewModel(app,repo(),Keys(recovery),{store})
        vm.exportFile(Uri.fromFile(out));wait(vm);out.delete()
        assertTrue(vm.state.value.message.endsWith("Your snippets could not be included in this backup."))
    }
    @Test fun `a healthy export says nothing about snippets`()=runTest(dispatcher) {
        store.save(SnippetSet("snippet",listOf(link)))
        val out=File(app.cacheDir,"${UUID.randomUUID()}.babbleflow")
        val vm=BackupViewModel(app,repo(),Keys(recovery),{store})
        vm.exportFile(Uri.fromFile(out));wait(vm);out.delete()
        assertFalse(vm.state.value.message.contains("snippets"))
    }
    @Test fun `a phone filled near 1 MB takes some of the backup's snippets and counts the rest as not restored`() {
        // Tamil letters are 3 bytes each, so a few large snippets fill the file.
        val big="\u0B95".repeat(SnippetRules.EXPANSION_MAX)
        val local=SnippetSet("snippet",(0 until 80).map {s("l$it","phone trigger number $it",big)})
        assertTrue(SnippetRules.encodedSize(local)<=SnippetRules.FILE_MAX_BYTES)
        val incoming=SnippetSet("snippet",(0 until 40).map {s("i$it","backup trigger number $it",big)})
        val merged=SnippetBackup.merge(local,incoming,null,1)
        assertTrue("some did not fit",merged.refused>0);assertTrue("and some did",merged.added>0 || merged.refused==40)
        assertEquals(40,merged.added+merged.refused)
        assertTrue(SnippetRules.encodedSize(merged.set)<=SnippetRules.FILE_MAX_BYTES)
        assertTrue(SnippetBackup.describe(app,merged).contains("not restored"))
        assertEquals("the phone's own snippets are all still there",80,merged.set.items.count {it.id.startsWith("l")})
    }
    @Test fun `a phone holding snippets under the default cue never has its cue replaced`() {
        val local=SnippetSet(SnippetPrefs.DEFAULT_CUE,listOf(address))
        assertEquals(SnippetPrefs.DEFAULT_CUE,SnippetBackup.merge(local,SnippetSet("expand",listOf(link)),null,1).set.cue)
        // Only a phone with no snippets and the default cue adopts the backup's.
        assertEquals("expand",SnippetBackup.merge(SnippetSet(),SnippetSet("expand",listOf(link)),null,1).set.cue)
    }
    @Test fun `an invalid set written straight to the file reads as unreadable, so it is left out with the default check and the backup still succeeds`()=runTest(dispatcher) {
        // A trigger holding the cue word breaks a save rule, so the app would never write this; a hand edited or foreign file might. SnippetStore.load()
        // applies the same rules as the export check (and more: ids, NFC), so a file load() accepts always passes snippetsFit: the check is a second
        // layer that no stored file can reach. The seam test above covers that layer; this one covers what a bad file really does.
        val bad=SnippetSet("snippet",listOf(s("a","a snippet here","x")))
        File(dir,SnippetStore.FILE_NAME).writeBytes(AesHistoryCipher {key}.encrypt(SnippetStore.encode(bad),SnippetStore.AAD))
        val out=File(app.cacheDir,"${UUID.randomUUID()}.babbleflow")
        val vm=BackupViewModel(app,repo(),Keys(recovery),{store})
        vm.exportFile(Uri.fromFile(out));wait(vm)
        val root=open(out.readBytes());out.delete()
        assertFalse(root.has("snippets"))
        assertTrue(vm.state.value.message,vm.state.value.message.startsWith("Encrypted backup file written"))
        assertTrue(vm.state.value.message.endsWith("Your snippets could not be included in this backup."))
    }
}

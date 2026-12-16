package dev.sudharsana.babbleflow

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.UUID
import javax.crypto.KeyGenerator

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class NoteVersionsTest {
    private val app get()=RuntimeEnvironment.getApplication()
    private val key=KeyGenerator.getInstance("AES").apply {init(256)}.generateKey()
    private val cipher=AesHistoryCipher {key}
    private lateinit var versionDb:NoteVersionDatabase
    private lateinit var versions:NoteVersions
    private lateinit var versions2:NoteVersions
    @Before fun setup() {
        versionDb=NoteVersionDatabase(app,"v-${UUID.randomUUID()}.db");versions=NoteVersions(versionDb,cipher)
    }
    private fun version(id:String,at:Long,kind:String=VersionKind.EDIT,note:String="n1",text:String="Some text $id")=
        NoteVersion(id,note,kind,raw="raw $id",text=text,createdAt=at)
    private fun blob(note:String,id:String)=versionDb.readableDatabase.query("versions",arrayOf("payload"),"note_id=? AND id=?",arrayOf(note,id),null,null,null)
        .use {it.moveToFirst();it.getBlob(0)}
    private val NONE=emptySet<String>()   // nothing protected beyond the version being written
    private fun ids(note:String="n1",epoch:Long=0)=versions.list(note,epoch).map {it.id}

    @Test fun `a version blob opens only under its own note, id and epoch`() {
        versions.put(version("v1",1),0,NONE)
        val b=blob("n1","v1")
        assertNotNull(cipher.decrypt(b,NoteVersions.aadFor("n1","v1",0)))
        assertThrows(Exception::class.java) {cipher.decrypt(b,NoteVersions.aadFor("n2","v1",0))}
        assertThrows(Exception::class.java) {cipher.decrypt(b,NoteVersions.aadFor("n1","v2",0))}
        assertThrows(Exception::class.java) {cipher.decrypt(b,NoteVersions.aadFor("n1","v1",1))}
        assertThrows(Exception::class.java) {cipher.decrypt(b,"n1:1".toByteArray())}                    // not a note
        assertThrows(Exception::class.java) {cipher.decrypt(b,NoteLabels.aadFor("n1",0))}              // not a label
        assertThrows(Exception::class.java) {cipher.decrypt(b,NoteVersions.aadFor("n1","v1:0",0))}
    }
    @Test fun `get reads one version of its own note and epoch, and nothing else`() {
        versions.put(version("v1",1),0,NONE);versions.put(version("v2",2,note="n2"),0,NONE)
        assertEquals("Some text v1",versions.get("n1","v1",0)?.text)
        assertNull("another epoch",versions.get("n1","v1",1))
        assertNull("another note's version",versions.get("n1","v2",0))
        assertNull("a missing id",versions.get("n1","nope",0))
        assertNull("a note id that breaks the contract",versions.get("a/b","v1",0))
        assertNull("a version id that breaks the contract",versions.get("n1","a/b",0))
    }
    @Test fun `get returns while another thread holds the store lock`() {
        versions.put(version("v1",1),0,NONE)
        val held=java.util.concurrent.CountDownLatch(1);val release=java.util.concurrent.CountDownLatch(1)
        // put, list, sweep and wipe hold this monitor through their slow work; the first frame must not wait for it.
        val holder=Thread {synchronized(versions) {held.countDown();release.await(30,java.util.concurrent.TimeUnit.SECONDS)}}.apply {isDaemon=true;start()}
        try {
            assertTrue(held.await(5,java.util.concurrent.TimeUnit.SECONDS))
            val result=java.util.concurrent.atomic.AtomicReference<String?>()
            val reader=Thread {result.set(versions.get("n1","v1",0)?.text)}.apply {isDaemon=true;start()}
            reader.join(5000)
            assertFalse("get waited for the store lock",reader.isAlive)
            assertEquals("Some text v1",result.get())
        } finally {release.countDown();holder.join(5000)}
    }
    @Test fun `a read that starts while the store is wiped cannot reopen the file being deleted`() {
        val name="w-${UUID.randomUUID()}.db"
        var reader:Thread?=null
        // The read starts inside deleteDatabase, between close and delete. Without one lock over both, it reopens the old file and the helper keeps a handle to a deleted file.
        val context=object:android.content.ContextWrapper(app) {
            override fun deleteDatabase(name:String):Boolean {
                reader=Thread {runCatching {versions2.get("n1","v1",0)}}.apply {isDaemon=true;start()}
                reader!!.join(500)
                return super.deleteDatabase(name)
            }
        }
        val database=NoteVersionDatabase(context,name);versions2=NoteVersions(database,cipher)
        versions2.put(version("v1",1),0,NONE)
        versions2.wipe()
        reader?.join(5000)
        versions2.put(version("v2",2),0,NONE)
        database.close()
        val reopened=NoteVersions(NoteVersionDatabase(app,name),cipher)
        assertEquals(listOf("v2"),reopened.list("n1",0).map {it.id})
    }
    @Test fun `neither a note nor a label blob opens as a version`() {
        val note=cipher.encrypt("x".toByteArray(),"n1:1".toByteArray());val label=cipher.encrypt("x".toByteArray(),NoteLabels.aadFor("n1",0))
        listOf(note,label).forEach {assertThrows(Exception::class.java) {cipher.decrypt(it,NoteVersions.aadFor("n1","v1",0))}}
    }
    @Test fun `a crafted id cannot make two AADs collide`() {
        assertFalse(NoteVersions.aadFor("a","b",0).contentEquals(NoteVersions.aadFor("a\u0000b","",0)))
        assertThrows(IllegalArgumentException::class.java) {versions.put(version("v1",1,note="a\u0000b"),0,NONE)}
        assertThrows(IllegalArgumentException::class.java) {versions.put(version("a:b",1),0,NONE)}
    }
    @Test fun `ids are validated`() {
        listOf("","has space","a/b","x".repeat(65),"dot.id").forEach {assertThrows(IllegalArgumentException::class.java) {versions.put(version(it,1),0,NONE)}}
        listOf("a/b","","x".repeat(101)).forEach {assertThrows(IllegalArgumentException::class.java) {versions.put(version("v1",1,note=it),0,NONE)}}
        versions.put(version("A_b-9".repeat(12)+"abcd",1),0,NONE)   // 64 characters
        assertTrue(versions.list("a/b",0).isEmpty())
        assertThrows(IllegalArgumentException::class.java) {versions.put(version("v1",1).copy(parent="bad id"),0,NONE)}
        assertEquals(1,ids().size)
    }
    @Test fun `put refuses a version that breaks the contract`() {
        val ok=version("v1",1)
        listOf(ok.copy(kind="magic"),ok.copy(text="  "),ok.copy(text="x".repeat(100_001)),ok.copy(raw="x".repeat(100_001)),ok.copy(createdAt=-1),
            ok.copy(style="s".repeat(41)),ok.copy(speech=VersionSpeech(route="PIGEON")),ok.copy(speech=VersionSpeech(provider="p".repeat(1001))),
            ok.copy(polish=VersionPolish(outcome="great")),
            ok.copy(speech=VersionSpeech(steps=List(65){SpeechStepRow(0,0,"p","m",SpeechStepRow.OK,null,null,1,1,false)}))).forEach {bad->
            assertThrows(IllegalArgumentException::class.java) {versions.put(bad.copy(id="v2"),0,NONE)}
        }
        assertEquals(emptyList<String>(),ids())
    }
    @Test fun `plaintext over 700000 bytes is refused and a stored blob over 1000000 bytes is ignored`() {
        // Two 100,000 character Tamil texts are 600,000 bytes; metadata keeps it under the bound.
        val tamil="க".repeat(100_000)
        versions.put(version("big",1).copy(raw=tamil,text=tamil),0,NONE)
        assertEquals(listOf("big"),ids())
        val steps=List(64){SpeechStepRow(0,0,"p".repeat(1000),"m".repeat(1000),SpeechStepRow.OK,"f".repeat(1000),null,1,1,false)}
        assertThrows(IllegalArgumentException::class.java) {versions.put(version("huge",2).copy(raw=tamil,text=tamil,speech=VersionSpeech(steps=steps,provider="p".repeat(1000))),0,NONE)}
        val values=android.content.ContentValues().apply {
            put("note_id","n1");put("id","fat");put("epoch",0);put("created_at",3);put("payload",ByteArray(NoteVersions.MAX_BLOB+1))
        }
        versionDb.writableDatabase.insert("versions",null,values)
        assertEquals(listOf("big"),ids())
    }
    @Test fun `a round trip keeps every field`() {
        val full=NoteVersion("v1","n1",VersionKind.POLISH,"raw","text","v0",baseline=true,fromParts=true,
            VersionSpeech("CLOUD","openai_compatible","Groq","whisper","auto","ta","ta",listOf(SpeechStepRow(0,1,"p","m",SpeechStepRow.OK,null,null,5,6,true)),42),
            VersionPolish("PAIRED_SERVER","openai_compatible","gemma","partial","careful",7),"email",99)
        versions.put(full,0,NONE);assertEquals(listOf(full),versions.list("n1",0))
    }
    @Test fun `a row that does not decrypt or breaks the contract is left out of the list`() {
        versions.put(version("v1",1),0,NONE);versions.put(version("v2",2),0,NONE)
        val values=android.content.ContentValues().apply {put("payload",cipher.encrypt("""{"v":2,"kind":"edit"}""".toByteArray(),NoteVersions.aadFor("n1","v2",0)))}
        versionDb.writableDatabase.update("versions",values,"id=?",arrayOf("v2"))
        versionDb.writableDatabase.update("versions",android.content.ContentValues().apply {put("payload",ByteArray(40))},"id=?",arrayOf("v1"))
        assertEquals(emptyList<String>(),ids())
    }
    @Test fun `the eleventh version evicts the oldest and keeps the cap`() {
        (1..10).forEach {versions.put(version("v$it",it.toLong()),0,NONE)}
        assertEquals(10,ids().size)
        versions.put(version("v11",11),0,NONE)
        assertEquals((2..11).map {"v$it"},ids())
    }
    @Test fun `eviction never takes the active version or the first transcription`() {
        versions.put(version("t1",1,VersionKind.TRANSCRIPTION),0,NONE)
        (2..10).forEach {versions.put(version("e$it",it.toLong()),0,protectedIds=setOf("e2"))}
        versions.put(version("t2",11,VersionKind.TRANSCRIPTION),0,protectedIds=setOf("e2"))
        assertEquals(listOf("t1","e2","e4","e5","e6","e7","e8","e9","e10","t2").sorted(),ids().sorted())
    }
    @Test fun `the oldest transcription means the oldest by time, and a later transcription can go`() {
        versions.put(version("t1",1,VersionKind.TRANSCRIPTION),0,NONE)
        versions.put(version("t2",2,VersionKind.TRANSCRIPTION),0,NONE)
        (3..10).forEach {versions.put(version("e$it",it.toLong()),0,NONE)}
        versions.put(version("e11",11),0,NONE)
        assertTrue("t1" in ids());assertFalse("t2" in ids());assertEquals(10,ids().size)
    }
    @Test fun `eviction is per note and per epoch`() {
        (1..10).forEach {versions.put(version("v$it",it.toLong()),0,NONE)}
        (1..10).forEach {versions.put(version("w$it",it.toLong(),note="n2"),0,NONE)}
        versions.put(version("v11",11),0,NONE)
        assertEquals(10,ids("n2").size);assertEquals(0,ids("n1",epoch=1).size)
    }
    @Test fun `putting the same id again replaces it instead of adding a row`() {
        versions.put(version("v1",1),0,NONE);versions.put(version("v1",5,text="changed"),0,NONE)
        assertEquals(listOf("changed"),versions.list("n1",0).map {it.text})
    }
    @Test fun `delete removes only that note's versions`() {
        versions.put(version("v1",1),0,NONE);versions.put(version("v1",1,note="n2"),0,NONE)
        assertEquals(1,versions.delete("n1"));assertEquals(emptyList<String>(),ids());assertEquals(listOf("v1"),ids("n2"))
    }
    @Test fun `list hides rows from another epoch`() {
        versions.put(version("v1",1),0,NONE);assertEquals(emptyList<String>(),ids(epoch=1))
    }
    @Test fun `sweep drops orphans and old epochs without decrypting`() {
        versions.put(version("v1",1),1,NONE);versions.put(version("v2",2,note="gone"),1,NONE);versions.put(version("v3",3,note="n3"),0,NONE)
        // Rows that could never decrypt still count as plain rows for the sweep.
        versionDb.writableDatabase.update("versions",android.content.ContentValues().apply {put("payload",ByteArray(8))},"note_id=?",arrayOf("gone"))
        assertEquals(2,versions.sweep(setOf("n1","n3"),1))
        assertEquals(listOf("v1"),ids(epoch=1));assertEquals(0,versions.sweep(setOf("n1","n3"),1))
    }
    @Test fun `wipe deletes the file and the store keeps working`() {
        versions.put(version("v1",1),0,NONE);versions.wipe();assertEquals(emptyList<String>(),ids())
        versions.put(version("v2",2),0,NONE);assertEquals(listOf("v2"),ids())
    }
    @Test fun `secure delete is on and the file holds no plaintext`() {
        assertEquals(1,versionDb.readableDatabase.rawQuery("PRAGMA secure_delete",null).use {it.moveToFirst();it.getInt(0)})
        versions.put(version("v1",1,text="secret words here"),0,NONE);versionDb.close()
        val bytes=app.getDatabasePath(versionDb.databaseName).readBytes().toString(Charsets.ISO_8859_1)
        assertFalse(bytes.contains("secret words"))
    }

    @Test fun `a non switching version that is the oldest survives while the active one survives too`() {
        (2..11).forEach {versions.put(version("v$it",it.toLong()),0,setOf("v2"))}   // 10 rows, v2 active
        versions.put(version("old",1),0,setOf("v2"))                                  // oldest by time, not active, over the cap
        assertTrue("old" in ids());assertTrue("v2" in ids());assertFalse("v3" in ids());assertEquals(10,ids().size)
    }
    @Test fun `a valid ciphertext over the blob bound is ignored`() {
        val pad=ByteArray(NoteVersions.MAX_BLOB).apply {fill('a'.code.toByte())}
        val json=version("fat",3).json().put("pad",String(pad)).toString().toByteArray()
        val blob=cipher.encrypt(json,NoteVersions.aadFor("n1","fat",0));assertTrue(blob.size>NoteVersions.MAX_BLOB)
        versionDb.writableDatabase.insert("versions",null,android.content.ContentValues().apply {
            put("note_id","n1");put("id","fat");put("epoch",0);put("created_at",3);put("payload",blob)})
        assertNotNull(cipher.decrypt(blob,NoteVersions.aadFor("n1","fat",0)))
        assertEquals(emptyList<String>(),ids())
    }
    @Test fun `rows of another epoch neither count toward nor suffer the current epoch's eviction`() {
        (1..10).forEach {versions.put(version("s$it",it.toLong()),0,NONE)}
        (1..10).forEach {versions.put(version("v$it",it.toLong()),1,NONE)}
        assertEquals(10,ids(epoch=0).size)
        versions.put(version("v11",11),1,NONE)
        assertEquals(10,ids(epoch=0).size);assertEquals((2..11).map {"v$it"},ids(epoch=1))
    }
    @Test fun `the AAD has the domain tag, NUL separators and no colon`() {
        val aad=String(NoteVersions.aadFor("n1","v1",7))
        assertEquals("note-versions-v1",NoteVersions.AAD_PREFIX)
        assertEquals("note-versions-v1\u0000n1\u0000v1\u00007",aad)
        assertFalse(aad.contains(':'))
    }
    @Test fun `a replace cannot change the kind of an existing row`() {
        versions.put(version("v1",1,VersionKind.TRANSCRIPTION),0,NONE)
        assertThrows(IllegalArgumentException::class.java) {versions.put(version("v1",2,VersionKind.EDIT),0,NONE)}
        assertEquals(listOf(VersionKind.TRANSCRIPTION),versions.list("n1",0).map {it.kind})
        versions.put(version("v1",3,VersionKind.TRANSCRIPTION,text="same kind"),0,NONE)
        assertEquals(listOf("same kind"),versions.list("n1",0).map {it.text})
    }
    @Test fun `speech fields are bounded and times are not negative`() {
        val ok=version("v1",1)
        val step=SpeechStepRow(0,0,"p","m",SpeechStepRow.OK,null,null,1,1,false)
        listOf(VersionSpeech(speechMode="m".repeat(65)),VersionSpeech(requestedLanguage="l".repeat(65)),VersionSpeech(reportedLanguage="l".repeat(65)),
            VersionSpeech(recognitionMs=-1),VersionSpeech(steps=listOf(step.copy(profile="p".repeat(1001)))),VersionSpeech(steps=listOf(step.copy(model="m".repeat(1001)))),
            VersionSpeech(steps=listOf(step.copy(failure="f".repeat(1001)))),VersionSpeech(steps=listOf(step.copy(outcome="o".repeat(65)))),
            VersionSpeech(steps=listOf(step.copy(ms=-1))),VersionSpeech(steps=listOf(step.copy(audioMs=-1))),VersionSpeech(steps=listOf(step.copy(chunkFrom=-1)))).forEach {
            assertThrows(IllegalArgumentException::class.java) {versions.put(ok.copy(speech=it),0,NONE)}
        }
        assertThrows(IllegalArgumentException::class.java) {versions.put(ok.copy(polish=VersionPolish(textProcessingMs=-5)),0,NONE)}
        assertThrows(IllegalArgumentException::class.java) {versions.put(ok.copy(polish=VersionPolish(warning="w".repeat(1001))),0,NONE)}
        versions.put(ok.copy(speech=VersionSpeech(speechMode="m".repeat(64),steps=listOf(step))),0,NONE)
    }
    @Test fun `the note store refuses a bad active version id`() {
        val store=TranscriptStore(TranscriptDatabase(app,"h-${UUID.randomUUID()}.db"),cipher)
        assertThrows(IllegalArgumentException::class.java) {store.put(TranscriptEntry(id="a",text="hi",activeVersionId="bad id"))}
        store.put(TranscriptEntry(id="a",text="hi",activeVersionId="good-id_1"));assertEquals("good-id_1",store.get("a")?.activeVersionId)
    }

    @Test fun `a note with no version keys has byte identical JSON`() {
        val e=TranscriptEntry(id="a",createdAt=5,text="hello world",title="T")
        val before=e.json().toString()
        val parsed=TranscriptEntry.fromJson(JSONObject(before))
        assertNull(parsed.activeVersionId);assertNull(parsed.titleSource)
        assertEquals(before,parsed.json().toString())
        assertFalse(before.contains("active_version_id"));assertFalse(before.contains("title_source"))
    }
    @Test fun `version keys are written only when set and read back`() {
        val e=TranscriptEntry(id="a",createdAt=5,text="hi",activeVersionId="v1",titleSource=TranscriptEntry.TITLE_SUGGESTED)
        val j=e.json();assertEquals("v1",j.getString("active_version_id"));assertEquals("suggested",j.getString("title_source"))
        assertEquals(e,TranscriptEntry.fromJson(JSONObject(j.toString())))
        assertFalse(TranscriptEntry(id="a",createdAt=5,text="hi",titleSource="typed").json().has("title_source"))
        assertNull(TranscriptEntry.fromJson(JSONObject(j.toString()).put("title_source","other")).titleSource)
        assertNull(TranscriptEntry.fromJson(JSONObject(j.toString()).put("active_version_id","bad id")).activeVersionId)
    }
    @Test fun `withoutInsights clears both keys so they never cause a conflict`() {
        val plain=TranscriptEntry(id="a",createdAt=5,text="hi")
        val marked=plain.copy(activeVersionId="v1",titleSource=TranscriptEntry.TITLE_SUGGESTED)
        assertNotEquals(plain,marked);assertEquals(plain.withoutInsights(),marked.withoutInsights())
        assertEquals(plain.withoutInsights().json().toString(),marked.withoutInsights().json().toString())
    }
}

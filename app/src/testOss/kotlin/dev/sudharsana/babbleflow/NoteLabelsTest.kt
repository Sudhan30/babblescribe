package dev.sudharsana.babbleflow

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.crypto.KeyGenerator

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class NoteLabelsTest {
    private val app get()=RuntimeEnvironment.getApplication()
    private val key=KeyGenerator.getInstance("AES").apply {init(256)}.generateKey()
    private val cipher=AesHistoryCipher {key}
    private lateinit var historyDb:TranscriptDatabase
    private lateinit var labelDb:NoteLabelDatabase
    private lateinit var labels:NoteLabels
    private lateinit var repo:TranscriptRepository
    @Before fun setup() {
        app.appPrefs().edit().clear().commit()
        historyDb=TranscriptDatabase(app,"h-${UUID.randomUUID()}.db");labelDb=NoteLabelDatabase(app,"l-${UUID.randomUUID()}.db")
        labels=NoteLabels(labelDb,cipher);repo=TranscriptRepository(app,TranscriptStore(historyDb,cipher),labels)
    }
    private var clock=1_000L      // fake clock: tests move it, nothing reads the wall clock
    private fun label(entry:TranscriptEntry,topic:String="school fees",at:Long=clock)=NoteLabel(
        entry.id,NoteLabels.hash(entry.text),model="gemma",host="my-server",themes=listOf(LabelTheme("money",topic)),tone="calm",register="casual",labelledAt=at)
    private suspend fun saved(text:String="Pay the school fees before Friday and ask about the bus"):TranscriptEntry {
        val e=TranscriptEntry(text=text);assertTrue(repo.save(e,repo.policy()));return e
    }
    private fun epoch()=app.appPrefs().getLong("history_epoch",0)
    private fun rowCount()=labels.all().size

    @Test fun `label blob never opens as a transcript and not across notes or epochs`()=runBlocking<Unit> {
        val e=saved();val other=saved("Another long note about the garden and the kitchen repair plans")
        assertTrue(repo.saveLabel(label(e),epoch()))
        val blob=labelDb.readableDatabase.query("labels",arrayOf("payload"),"note_id=?",arrayOf(e.id),null,null,null).use {it.moveToFirst();it.getBlob(0)}
        assertThrows(Exception::class.java) {cipher.decrypt(blob,"${e.id}:${e.createdAt}".toByteArray())}
        assertThrows(Exception::class.java) {cipher.decrypt(blob,NoteLabels.aadFor(other.id,epoch()))}
        assertThrows(Exception::class.java) {cipher.decrypt(blob,NoteLabels.aadFor(e.id,epoch()+1))}
        assertNotNull(cipher.decrypt(blob,NoteLabels.aadFor(e.id,epoch())))
        // And the other way: a transcript blob is not a label.
        val transcript=historyDb.readableDatabase.query("transcripts",arrayOf("payload"),"id=?",arrayOf(e.id),null,null,null).use {it.moveToFirst();it.getBlob(0)}
        assertThrows(Exception::class.java) {cipher.decrypt(transcript,NoteLabels.aadFor(e.id,epoch()))}
    }
    @Test fun `a label AAD can never equal a transcript AAD even for a crafted restored id`() {
        val l=NoteLabel("abc",NoteLabels.hash("t"),themes=listOf(LabelTheme("work","sprint planning")),tone="calm")
        labels.put(l,0)
        val blob=labelDb.readableDatabase.query("labels",arrayOf("payload"),"note_id=?",arrayOf("abc"),null,null,null).use {it.moveToFirst();it.getBlob(0)}
        // A restored note with id "note-labels-v1:abc" and created 0 has the transcript AAD of the old label format.
        val crafted=TranscriptEntry(id="note-labels-v1:abc",createdAt=0,text="x")
        assertArrayEquals("note-labels-v1:abc:0".toByteArray(),"${crafted.id}:${crafted.createdAt}".toByteArray())
        assertThrows(Exception::class.java) {cipher.decrypt(blob,"${crafted.id}:${crafted.createdAt}".toByteArray())}
        assertFalse(NoteLabels.aadFor("abc",0).contentEquals("note-labels-v1:abc:0".toByteArray()))
        assertThrows(IllegalArgumentException::class.java) {labels.put(l.copy(noteId="note-labels-v1:abc"),0)}
        assertThrows(IllegalArgumentException::class.java) {labels.put(l.copy(noteId="a/b"),0)}
    }
    @Test fun `put refuses a label that breaks the contract`() {
        val ok=NoteLabel("n1",NoteLabels.hash("t"),themes=listOf(LabelTheme("work","sprint planning")),tone="calm")
        labels.put(ok,0)
        listOf(ok.copy(themes=listOf(LabelTheme("work","see http://x"))),ok.copy(themes=listOf(LabelTheme("spy","fine topic"))),ok.copy(tone="furious"),
            ok.copy(register="rude"),ok.copy(textSha256="abc"),ok.copy(route="pigeon"),ok.copy(themes=List(4){LabelTheme("work","fine topic")}),
            ok.copy(themes=listOf(LabelTheme("work","bidi\u202Eevil")))).forEach {bad->
            assertThrows(IllegalArgumentException::class.java) {labels.put(bad.copy(noteId="n2"),0)}
        }
        assertEquals(listOf("n1"),labels.all().map {it.noteId})
    }
    @Test fun `secure delete is on for both databases`() {
        fun pragma(db:android.database.sqlite.SQLiteOpenHelper)=db.readableDatabase.rawQuery("PRAGMA secure_delete",null).use {it.moveToFirst();it.getInt(0)}
        assertEquals(1,pragma(labelDb));assertEquals(1,pragma(historyDb))
    }
    @Test fun `database file holds no plaintext topic or text hash`()=runBlocking<Unit> {
        val e=saved();val l=label(e,"secret topic words");assertTrue(repo.saveLabel(l,epoch()))
        labelDb.close();val bytes=app.getDatabasePath(labelDb.databaseName).readBytes().toString(Charsets.ISO_8859_1)
        assertFalse(bytes.contains("secret topic"));assertFalse(bytes.contains(l.textSha256));assertFalse(bytes.contains("text_sha256"))
    }
    @Test fun `a stored label round trips through the validator`()=runBlocking<Unit> {
        val e=saved();val l=label(e);assertTrue(repo.saveLabel(l,epoch()))
        assertEquals(listOf(l),repo.sweepLabels())
    }
    @Test fun `delete removes the label row`()=runBlocking<Unit> {
        val e=saved();assertTrue(repo.saveLabel(label(e),epoch()));repo.delete(e.id);assertEquals(0,rowCount())
    }
    @Test fun `editing the text removes the row but a pin or title change keeps it`()=runBlocking<Unit> {
        val e=saved();assertTrue(repo.saveLabel(label(e),epoch()))
        repo.update(e.id,e.text,"A title",true);assertEquals(1,rowCount())
        repo.update(e.id,e.text+" and one more thing","A title",true);assertEquals(0,rowCount())
    }
    @Test fun `clear deletes the labels file contents and a stale write is refused`()=runBlocking<Unit> {
        val e=saved();val before=epoch();assertTrue(repo.saveLabel(label(e),before))
        repo.clear();assertEquals(0,rowCount())
        val again=saved(e.text);assertFalse(repo.saveLabel(label(again),before))
        assertTrue(repo.saveLabel(label(again),epoch()));assertEquals(1,rowCount())
    }
    @Test fun `a row from an older epoch is hidden and swept`()=runBlocking<Unit> {
        val e=saved();assertTrue(repo.saveLabel(label(e),epoch()))
        app.appPrefs().edit().putLong("history_epoch",epoch()+1).commit()
        assertTrue(repo.sweepLabels().isEmpty());assertEquals(0,rowCount())
    }
    @Test fun `orphans are swept after a crash between the two databases`()=runBlocking<Unit> {
        val e=saved();val keep=saved("A second long enough note about plans for the weekend trip")
        assertTrue(repo.saveLabel(label(e),epoch()));assertTrue(repo.saveLabel(label(keep),epoch()))
        TranscriptStore(historyDb,cipher).delete(e.id)      // note gone, label row left behind
        labels.put(label(TranscriptEntry(id="never-existed",text="ghost")),epoch())
        TranscriptStore(historyDb,cipher).put(keep.copy(text="changed behind our back"))   // hash mismatch
        assertEquals(3,rowCount());assertTrue(repo.sweepLabels().isEmpty());assertEquals(0,rowCount())
    }
    @Test fun `a delete during a run beats the label write`()=runBlocking<Unit> {
        val e=saved();clock+=60_000;val read=label(e)           // the run read the note and sent it
        val release=CountDownLatch(1);val result=java.util.concurrent.atomic.AtomicReference<Boolean>()
        val run=Thread {release.await(5,TimeUnit.SECONDS);result.set(runBlocking {repo.saveLabel(read,epoch())})}.apply {start()}
        repo.delete(e.id);release.countDown();run.join(5000)
        assertEquals(false,result.get());assertEquals(0,rowCount())
    }
    @Test fun `an edit during a run beats the label write`()=runBlocking<Unit> {
        val e=saved();val read=label(e)
        repo.update(e.id,"Rewritten by the owner while the run was waiting for the server","",false)
        assertFalse(repo.saveLabel(read,epoch()));assertEquals(0,rowCount())
    }
    @Test fun `a clear that lands during the write rolls the row back`()=runBlocking<Unit> {
        val e=saved()
        // The cipher flips the epoch while the write is in flight, as a second process path could. The second check removes the row.
        val flipping=object:HistoryCipher {
            override fun encrypt(bytes:ByteArray,aad:ByteArray):ByteArray {app.appPrefs().edit().putLong("history_epoch",epoch()+1).commit();return cipher.encrypt(bytes,aad)}
            override fun decrypt(bytes:ByteArray,aad:ByteArray)=cipher.decrypt(bytes,aad)
        }
        val racing=TranscriptRepository(app,TranscriptStore(historyDb,cipher),NoteLabels(labelDb,flipping))
        assertFalse(racing.saveLabel(label(e),epoch()));assertEquals(0,rowCount())
    }
    @Test fun `forget removes every row and notes stay`()=runBlocking<Unit> {
        val e=saved();assertTrue(repo.saveLabel(label(e),epoch()));repo.forgetLabels()
        assertEquals(0,rowCount());assertEquals(1,repo.entries().size)
        assertTrue(repo.saveLabel(label(e),epoch()))       // the file is usable again
    }
    @Test fun `payload size bounds`()=runBlocking<Unit> {
        val e=saved()
        val big=label(e).copy(host="h".repeat(NoteLabels.MAX_PAYLOAD))
        assertThrows(IllegalArgumentException::class.java) {labels.put(big,epoch())}
        assertTrue(labels.put(label(e),epoch()).let {true})
        // Rows above 4 KB are ignored on read, whatever they hold.
        val values=android.content.ContentValues().apply {put("note_id","fat");put("epoch",epoch());put("payload",ByteArray(NoteLabels.MAX_BLOB+1))}
        labelDb.writableDatabase.insert("labels",null,values)
        assertNull(labels.all().first {it.noteId=="fat"}.label)
        assertNotNull(labels.all().first {it.noteId==e.id}.label)
    }
    @Test fun `no label write without a labels store`()=runBlocking<Unit> {
        val bare=TranscriptRepository(app,TranscriptStore(historyDb,cipher));val e=saved()
        assertFalse(bare.saveLabel(label(e),epoch()));assertTrue(bare.sweepLabels().isEmpty())
    }
}

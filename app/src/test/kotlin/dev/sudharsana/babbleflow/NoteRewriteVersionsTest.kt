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
import javax.crypto.KeyGenerator

/** ADR-010 H3: a kept rewrite and As recognised are versions, written baseline first, and guarded by the note's text hash. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class NoteRewriteVersionsTest {
    private val app get()=RuntimeEnvironment.getApplication()
    private val key=KeyGenerator.getInstance("AES").apply {init(256)}.generateKey()
    private val cipher=AesHistoryCipher {key}
    /** Fails version writes on demand, and records the order of note and version writes. */
    private class Switch(private val inner:HistoryCipher):HistoryCipher {
        var fail=false
        override fun encrypt(bytes:ByteArray,aad:ByteArray):ByteArray {check(!fail) {"disk full"};return inner.encrypt(bytes,aad)}
        override fun decrypt(bytes:ByteArray,aad:ByteArray)=inner.decrypt(bytes,aad)
    }
    private val versionCipher=Switch(cipher)
    private lateinit var versionDb:NoteVersionDatabase
    private lateinit var labels:NoteLabels
    private lateinit var repo:TranscriptRepository
    @Before fun setup() {
        app.appPrefs().edit().clear().commit()
        versionDb=NoteVersionDatabase(app,"rv-${UUID.randomUUID()}.db")
        labels=NoteLabels(NoteLabelDatabase(app,"rl-${UUID.randomUUID()}.db"),cipher)
        versionStore=NoteVersions(versionDb,versionCipher);noteStore=TranscriptStore(TranscriptDatabase(app,"rh-${UUID.randomUUID()}.db"),cipher)
        repo=TranscriptRepository(app,noteStore,labels,versionStore)
    }
    private fun rows()=android.database.DatabaseUtils.queryNumEntries(versionDb.readableDatabase,"versions").toInt()
    private fun epoch()=app.appPrefs().getLong("history_epoch",0)
    private suspend fun saved(raw:String="um first words",text:String="First words",title:String="Mine",pinned:Boolean=true):TranscriptEntry {
        val e=TranscriptEntry(createdAt=1_700_000_000_000,text=text,original=raw,title=title,pinned=pinned,provider="Groq",model="whisper-large-v3",
            cleanupOutcome="cleaned",cleanupModel="gemma",cleanupStyle=PolishStyles.POLISHED)
        assertTrue(repo.save(e,repo.policy()));return repo.entry(e.id)!!
    }
    private fun hash(t:String)=NoteLabels.hash(t)
    private lateinit var versionStore:NoteVersions
    private lateinit var noteStore:TranscriptStore

    @Test fun `keep writes the baseline, then the rewrite, then the note, and leaves title pin and date alone`()=runBlocking<Unit> {
        val note=saved()
        val kept=repo.keepRewrite(note.id,"Shorter.",VersionStyle.CONCISE,"gemma-x",hash(note.text),hash(note.original),epoch())!!
        val list=repo.versionsOf(note.id)
        assertEquals(2,list.size)
        val baseline=list[0];val rewrite=list[1]
        assertTrue(baseline.baseline);assertEquals("First words",baseline.text);assertEquals(VersionKind.TRANSCRIPTION,baseline.kind)
        assertEquals(VersionKind.REWRITE,rewrite.kind);assertEquals(VersionStyle.CONCISE,rewrite.style);assertEquals("Shorter.",rewrite.text)
        assertEquals(baseline.id,rewrite.parent);assertEquals("um first words",rewrite.raw)
        assertEquals("Groq",rewrite.speech?.provider);assertEquals("none",rewrite.polish?.outcome);assertEquals("gemma-x",rewrite.polish?.model)
        assertEquals("Shorter.",kept.text);assertEquals(rewrite.id,kept.activeVersionId)
        assertEquals(note.title,kept.title);assertEquals(note.pinned,kept.pinned);assertEquals(note.createdAt,kept.createdAt)
        assertEquals("um first words",kept.original)
        assertEquals(kept,repo.entry(note.id))
    }
    @Test fun `a rewrite version style never reaches the polishing style`()=runBlocking<Unit> {
        val note=saved();assertEquals(PolishStyles.POLISHED,note.cleanupStyle)
        val kept=repo.keepRewrite(note.id,"Summary text",VersionStyle.LIGHT,"",hash(note.text),hash(note.original),epoch())!!
        assertNull("light is a rewrite style, not a polishing style",kept.cleanupStyle)
        assertEquals(VersionStyle.LIGHT,repo.versionsOf(note.id).last().style)
        val rewrite=NoteVersion("rw1",note.id,VersionKind.REWRITE,"r","t",polish=VersionPolish(outcome="cleaned"),style=PolishStyles.CUSTOM)
        assertNull(note.withVersion(rewrite).cleanupStyle)
        assertEquals(PolishStyles.CUSTOM,note.withVersion(rewrite.copy(kind=VersionKind.POLISH)).cleanupStyle)
    }
    @Test fun `a changed note refuses the keep and writes nothing`()=runBlocking<Unit> {
        val note=saved();val sent=hash(note.text)
        repo.update(note.id,"Edited meanwhile",note.title,note.pinned,"v")
        val before=rows();val after=repo.entry(note.id)!!
        assertNull(repo.keepRewrite(note.id,"Shorter.",VersionStyle.CONCISE,"m",sent,hash(note.original),epoch()))
        assertEquals(before,rows());assertEquals(after,repo.entry(note.id))
    }
    @Test fun `a stale epoch and a deleted note refuse the keep`()=runBlocking<Unit> {
        val note=saved()
        assertNull(repo.keepRewrite(note.id,"x",VersionStyle.CONCISE,"m",hash(note.text),hash(note.original),epoch()+1))
        assertEquals(0,rows())
        repo.delete(note.id)
        assertNull(repo.keepRewrite(note.id,"x",VersionStyle.CONCISE,"m",hash(note.text),hash(note.original),epoch()))
    }
    @Test fun `a bad style or blank text is refused before anything is written`()=runBlocking<Unit> {
        val note=saved()
        assertThrows(IllegalArgumentException::class.java) {runBlocking {repo.keepRewrite(note.id,"x","Bad Style!","m",hash(note.text),hash(note.original),epoch())}}
        assertThrows(IllegalArgumentException::class.java) {runBlocking {repo.keepRewrite(note.id,"  ",VersionStyle.LIGHT,"m",hash(note.text),hash(note.original),epoch())}}
        assertEquals(0,rows())
    }
    @Test fun `a failing version write leaves the note as it was`()=runBlocking<Unit> {
        val note=saved();versionCipher.fail=true
        assertThrows(VersionKeepException::class.java) {runBlocking {repo.keepRewrite(note.id,"Shorter.",VersionStyle.CONCISE,"m",hash(note.text),hash(note.original),epoch())}}
        versionCipher.fail=false
        assertEquals(note,repo.entry(note.id));assertEquals(0,rows())
    }
    @Test fun `keeping deletes the label row`()=runBlocking<Unit> {
        val note=saved()
        assertTrue(repo.saveLabel(NoteLabel(note.id,hash(note.text)),epoch()))
        assertEquals(1,labels.all().size)
        repo.keepRewrite(note.id,"Shorter.",VersionStyle.CONCISE,"m",hash(note.text),hash(note.original),epoch())
        assertEquals(0,labels.all().size)
    }
    @Test fun `as recognised makes a verbatim rewrite version holding the raw words`()=runBlocking<Unit> {
        val note=saved(raw="um first words",text="First words.")
        val next=repo.useRaw(note.id)!!
        assertEquals("um first words",next.text);assertEquals("um first words",next.original)
        val list=repo.versionsOf(note.id)
        assertEquals(2,list.size)
        val v=list.last();assertEquals(VersionKind.REWRITE,v.kind);assertEquals(VersionStyle.VERBATIM,v.style);assertEquals("um first words",v.text)
        assertEquals("none",v.polish?.outcome);assertEquals(next.activeVersionId,v.id)
        assertEquals(note.title,next.title);assertEquals(note.pinned,next.pinned);assertEquals(note.createdAt,next.createdAt)
        assertEquals(VersionStyle.label(v.style),"As recognised")
    }
    @Test fun `as recognised switches to an existing raw version instead of making one`()=runBlocking<Unit> {
        val note=saved(raw="um first words",text="First words.")
        repo.keepRewrite(note.id,"Short.",VersionStyle.CONCISE,"m",hash(note.text),hash(note.original),epoch())
        repo.useRaw(note.id)                        // makes the verbatim version
        val rowsAfterFirst=rows()
        repo.useVersion(note.id,repo.versionsOf(note.id).first().id)   // back to the baseline text
        val again=repo.useRaw(note.id)!!
        assertEquals("um first words",again.text)
        assertEquals("no second verbatim version",rowsAfterFirst,rows())
    }
    @Test fun `as recognised on a note that already shows the raw words changes nothing`()=runBlocking<Unit> {
        val note=saved(raw="same words",text="same words")
        assertEquals(note,repo.useRaw(note.id));assertEquals(0,rows())
    }
    @Test fun `as recognised refuses to change the note when the earlier text cannot be kept`()=runBlocking<Unit> {
        val note=saved();versionCipher.fail=true
        assertThrows(VersionKeepException::class.java) {runBlocking {repo.useRaw(note.id)}}
        versionCipher.fail=false
        assertEquals(note,repo.entry(note.id))
    }
    @Test fun `the earlier text is one switch away after a rewrite`()=runBlocking<Unit> {
        val note=saved()
        repo.keepRewrite(note.id,"Short.",VersionStyle.CONCISE,"m",hash(note.text),hash(note.original),epoch())
        val baseline=repo.versionsOf(note.id).first()
        assertEquals("First words",repo.useVersion(note.id,baseline.id)!!.text)
    }
    @Test fun `rewrite labels name the action`() {
        fun label(style:String?)=versionKindLabel(org.robolectric.RuntimeEnvironment.getApplication(), NoteVersion("v1","n",VersionKind.REWRITE,"r","t",style=style),emptyList())
        assertEquals("As recognised",label("verbatim"));assertEquals("Punctuation fixed",label("light"));assertEquals("Polished by you",label("polished"))
        assertEquals("Made concise",label("concise"));assertEquals("Summary",label("summary"));assertEquals("Rewritten · Email",label("email"))
        assertEquals("Rewritten",label(null))
    }
    @Test fun `a restored backup keeps rewrite versions and their styles`()=runBlocking<Unit> {
        val note=saved()
        repo.keepRewrite(note.id,"Short.",VersionStyle.CONCISE,"m",hash(note.text),hash(note.original),epoch())
        repo.useRaw(note.id)
        val recovery=BackupRecoveryKey.generate()
        val (notes,vmap)=repo.backupData(true)
        val snap=BackupArchive.decrypt(BackupArchive.encrypt(BackupSnapshot(5,notes,versions=vmap),recovery),recovery)
        val key2=KeyGenerator.getInstance("AES").apply {init(256)}.generateKey();val c2=AesHistoryCipher {key2}
        val db2=NoteVersionDatabase(app,"rv2-${UUID.randomUUID()}.db")
        val other=TranscriptRepository(app,TranscriptStore(TranscriptDatabase(app,"rh2-${UUID.randomUUID()}.db"),c2),null,NoteVersions(db2,c2))
        other.importBackup(snap.entries,snap.versions)
        assertEquals(repo.entry(note.id),other.entry(note.id))
        val want=repo.versionsOf(note.id);val got=other.versionsOf(note.id)
        assertEquals(listOf(VersionKind.TRANSCRIPTION,VersionKind.REWRITE,VersionKind.REWRITE),got.map {it.kind})
        assertEquals(want.map {it.style},got.map {it.style});assertEquals(want.map {it.id},got.map {it.id})
        assertEquals(PolishStyles.POLISHED,got.single {it.baseline}.style)
        assertEquals(listOf(VersionStyle.CONCISE,VersionStyle.VERBATIM).sorted(),got.filter {!it.baseline}.map {it.style!!}.sorted())
        // 0.20 reads the same payload: every field of a rewrite version is one it already validated.
        got.forEach {assertNotNull(VersionValidator.payload(it.noteId,it.id,it.json()))}
    }
    @Test fun `a kept rewrite records no polish success, so no polishing line or count follows it`()=runBlocking<Unit> {
        val note=saved()
        assertNotNull(polishStyleLine(RuntimeEnvironment.getApplication(), note))
        val kept=repo.keepRewrite(note.id,"Short.",VersionStyle.CONCISE,"gemma-x",hash(note.text),hash(note.original),epoch())!!
        assertEquals("none",kept.cleanupOutcome);assertNull(polishStyleLine(RuntimeEnvironment.getApplication(), kept));assertNull(kept.cleanupStyle)
        assertEquals(InsightCleanup.NOT_CLEANED,insightCleanup(kept))
        assertFalse(transcriptMeta(org.robolectric.RuntimeEnvironment.getApplication(), kept).contains("Polished"))
    }
    @Test fun `a raw changed since the draft started refuses the keep`()=runBlocking<Unit> {
        val note=saved(raw="old raw",text="Same text")
        val staleRaw=hash(note.original)
        noteStore.put(note.copy(original="newer raw"))
        val before=rows()
        assertNull(repo.keepRewrite(note.id,"Short.",VersionStyle.CONCISE,"m",hash(note.text),staleRaw,epoch()))
        assertEquals(before,rows());assertEquals("Same text",repo.entry(note.id)!!.text)
    }
    @Test fun `at the cap the version holding the old text survives a rewrite when it is not the active one`()=runBlocking<Unit> {
        val note=saved(text="Held words")
        fun v(id:String,kind:String,text:String,at:Long)=NoteVersion(id,note.id,kind,raw=text,text=text,baseline=kind==VersionKind.TRANSCRIPTION && id=="t0",createdAt=at)
        versionStore.put(v("t0",VersionKind.TRANSCRIPTION,"First",1),epoch(),setOf("t0"))
        versionStore.put(v("holder",VersionKind.EDIT,"Held words",2),epoch(),setOf("holder"))
        versionStore.put(v("active",VersionKind.EDIT,"Active words",3),epoch(),setOf("active"))
        for(i in 4..10)versionStore.put(v("e$i",VersionKind.EDIT,"Edit $i",i.toLong()),epoch(),setOf("e$i","holder","active"))
        assertEquals(10,rows())
        noteStore.put(noteStore.get(note.id)!!.copy(activeVersionId="active"))
        val kept=repo.keepRewrite(note.id,"New rewrite",VersionStyle.LIGHT,"m",hash("Held words"),hash(note.original),epoch())!!
        val ids=repo.versionsOf(note.id).map {it.id}
        assertEquals(10,ids.size);assertTrue("holder survives",ids.contains("holder"));assertTrue(ids.contains("active"));assertTrue(ids.contains("t0"))
        assertTrue(ids.contains(kept.activeVersionId));assertFalse("oldest unprotected edit goes",ids.contains("e4"))
    }
    @Test fun `a failed rewrite write is not swallowed and the note and versions stay as they were`()=runBlocking<Unit> {
        val note=saved()
        repo.update(note.id,"Edited once",note.title,note.pinned,"v")          // baseline exists, so only the rewrite put can fail
        val current=repo.entry(note.id)!!;val before=rows();versionCipher.fail=true
        assertThrows(VersionKeepException::class.java) {runBlocking {repo.keepRewrite(note.id,"Short.",VersionStyle.CONCISE,"m",hash(current.text),hash(current.original),epoch())}}
        versionCipher.fail=false
        assertEquals(current,repo.entry(note.id));assertEquals(before,rows())
    }
    @Test fun `unsaved editor text blocks Use draft in both input modes`() {
        assertNull(unsavedDraftMessage("Saved text","Saved text"))
        assertNotNull(unsavedDraftMessage("Saved text plus typing","Saved text"))
        assertNotNull("also when the draft came from the recognised words",unsavedDraftMessage("","Saved text"))
    }
    @Test fun `as recognised prefers the parent recognition and keeps the note's own speech when it falls back to another`()=runBlocking<Unit> {
        val note=saved(raw="um first words",text="First words.")
        // a parent recognition that holds exactly the raw words
        val parent=NoteVersion("p1",note.id,VersionKind.TRANSCRIPTION,raw="um first words",text="um first words",baseline=true,createdAt=1,
            speech=VersionSpeech(provider="Parent",model="pm"))
        val other=NoteVersion("o1",note.id,VersionKind.TRANSCRIPTION,raw="um first words",text="um first words",createdAt=2,
            speech=VersionSpeech(provider="Other",model="om"))
        val active=NoteVersion("a1",note.id,VersionKind.POLISH,raw="um first words",text="First words.",parent="p1",createdAt=3,speech=VersionSpeech(provider="Groq",model="whisper-large-v3"))
        listOf(parent,other,active).forEach {versionStore.put(it,epoch(),setOf("p1","o1","a1"))}
        noteStore.put(noteStore.get(note.id)!!.copy(activeVersionId="a1"))
        val next=repo.useRaw(note.id)!!
        assertEquals("p1",next.activeVersionId);assertEquals("Parent",next.provider)
        // no parent: an equal text from another recognition is used, and the note's own speech fields stay
        noteStore.put(noteStore.get(note.id)!!.copy(text="First words.",provider="Groq",activeVersionId="orphan"))
        val orphan=NoteVersion("orphan",note.id,VersionKind.EDIT,raw="x",text="First words.",createdAt=4)
        versionStore.put(orphan,epoch(),setOf("orphan","p1","o1","a1"))
        val fell=repo.useRaw(note.id)!!
        assertEquals("um first words",fell.text);assertEquals("Groq",fell.provider)
    }
}

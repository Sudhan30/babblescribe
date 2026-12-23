package dev.sudharsana.babbleflow

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import javax.crypto.KeyGenerator

/** ADR-006 V2: a saved note's text never changes without the previous text kept as a version. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class NoteVersionsWiredTest {
    private val app get()=RuntimeEnvironment.getApplication()
    private val key=KeyGenerator.getInstance("AES").apply {init(256)}.generateKey()
    private val cipher=AesHistoryCipher {key}
    /** Encrypts for the versions store only; flipping [fail] makes every version write throw while notes still save. */
    private class Switch(private val inner:HistoryCipher):HistoryCipher {
        var fail=false
        override fun encrypt(bytes:ByteArray,aad:ByteArray):ByteArray {check(!fail) {"disk full"};return inner.encrypt(bytes,aad)}
        override fun decrypt(bytes:ByteArray,aad:ByteArray)=inner.decrypt(bytes,aad)
    }
    private val versionCipher=Switch(cipher)
    private lateinit var versionDb:NoteVersionDatabase
    private lateinit var versions:NoteVersions
    private lateinit var labels:NoteLabels
    private lateinit var repo:TranscriptRepository
    private lateinit var notes:TranscriptStore
    @Before fun setup() {
        app.appPrefs().edit().clear().commit()
        versionDb=NoteVersionDatabase(app,"v-${UUID.randomUUID()}.db");versions=NoteVersions(versionDb,versionCipher)
        labels=NoteLabels(NoteLabelDatabase(app,"l-${UUID.randomUUID()}.db"),cipher)
        notes=TranscriptStore(TranscriptDatabase(app,"h-${UUID.randomUUID()}.db"),cipher)
        repo=TranscriptRepository(app,notes,labels,versions)
    }
    private fun rows()=android.database.DatabaseUtils.queryNumEntries(versionDb.readableDatabase,"versions").toInt()
    private fun epoch()=app.appPrefs().getLong("history_epoch",0)
    private suspend fun saved(text:String="First words",title:String="",pinned:Boolean=false):TranscriptEntry {
        val e=TranscriptEntry(createdAt=anHourAgo(),text=text,title=title,pinned=pinned,provider="Groq",model="whisper-large-v3",cleanupOutcome="cleaned",cleanupModel="gemma")
        assertTrue(repo.save(e,repo.policy()));return repo.entry(e.id)!!
    }

    @Test fun `an editor that is behind keeps the words saved since as their own version`()=runBlocking<Unit> {
        val note=saved("First words")
        repo.update(note.id,"Loaded words",note.title,false,"v1")
        repo.update(note.id,"Words saved elsewhere",note.title,false,"v2")
        repo.update(note.id,"Words typed over the old ones",note.title,false,"v1",NoteLabels.hash("Loaded words"))
        val list=repo.versionsOf(note.id)
        assertEquals(listOf("First words","Words saved elsewhere","Words typed over the old ones").sorted(),list.map {it.text}.sorted())
        assertEquals("Words typed over the old ones",list.inUse(repo.entry(note.id)!!).text)
    }
    @Test fun `an editor that is up to date updates the edit in place`()=runBlocking<Unit> {
        val note=saved("First words")
        var last="First words"
        for(i in 1..10) {val next="Edit number $i";repo.update(note.id,next,note.title,false,"v",NoteLabels.hash(last));last=next}
        assertEquals(listOf("First words","Edit number 10"),repo.versionsOf(note.id).map {it.text})
    }

    @Test fun `a retry polish with the same text updates only the cleanup fields and writes no version`()=runBlocking<Unit> {
        val first=TranscriptEntry(text="um hello",provider="Groq",model="whisper-large-v3",cleanupOutcome="raw_fallback",cleanupWarning="Polishing unavailable",textProcessingMs=5)
        assertTrue(repo.save(first,repo.policy()))
        val edited=repo.update(first.id,"hello",first.title,false,"v")!!
        val before=rows();assertEquals("raw_fallback",repo.versionsOf(first.id).inUse(edited).polish?.outcome)
        val retry=edited.copy(cleanupOutcome="cleaned",cleanupModel="gemma",cleanupWarning=null,textProcessingMs=900,provider="Other",model="other-model")
        assertTrue(repo.save(retry,repo.policy(),kind=VersionKind.POLISH))
        val note=repo.entry(first.id)!!
        assertEquals("cleaned",note.cleanupOutcome);assertEquals("gemma",note.cleanupModel);assertNull(note.cleanupWarning);assertEquals(900L,note.textProcessingMs)
        assertEquals("speech fields are untouched","Groq",note.provider);assertEquals("whisper-large-v3",note.model)
        assertEquals(before,rows());assertEquals(edited.activeVersionId,note.activeVersionId);assertFalse(cleanupNeedsRetry(note.cleanupOutcome))
        val active=repo.versionsOf(first.id).first {it.id==note.activeVersionId}
        assertEquals("cleaned",active.polish?.outcome);assertEquals("gemma",active.polish?.model);assertEquals("Groq",active.speech?.provider)
    }
    @Test fun `a retry polish with the same text still saves when the version snapshot cannot be refreshed`()=runBlocking<Unit> {
        val first=TranscriptEntry(text="um hello",cleanupOutcome="raw_fallback")
        assertTrue(repo.save(first,repo.policy()))
        val edited=repo.update(first.id,"hello",first.title,false,"v")!!
        versionCipher.fail=true
        assertTrue(repo.save(edited.copy(cleanupOutcome="cleaned"),repo.policy(),kind=VersionKind.POLISH))
        assertEquals("cleaned",repo.entry(first.id)!!.cleanupOutcome)
    }
    @Test fun `a new dictation writes no versions and the first change writes a baseline then the edit`()=runBlocking<Unit> {
        val note=saved("First words")
        assertEquals(0,rows());assertNull(note.activeVersionId)
        val edited=repo.update(note.id,"Second words",note.title,note.pinned,"visit")!!
        val list=repo.versionsOf(note.id)
        assertEquals(2,list.size)
        val baseline=list.single {it.baseline};val edit=list.single {!it.baseline}
        assertTrue(baseline.baseline);assertEquals(VersionKind.TRANSCRIPTION,baseline.kind);assertEquals("First words",baseline.text)
        assertEquals("Groq",baseline.speech?.provider);assertEquals("cleaned",baseline.polish?.outcome)
        assertEquals(VersionKind.EDIT,edit.kind);assertEquals("Second words",edit.text);assertEquals(baseline.id,edit.parent)
        assertEquals(edit.id,edited.activeVersionId);assertEquals("Second words",repo.entry(note.id)!!.text)
        assertEquals("First words",edited.original)   // recognition stays what speech produced
    }
    @Test fun `saving only a title or pin writes nothing`()=runBlocking<Unit> {
        val note=saved("Same words")
        repo.update(note.id,"Same words","A title",true)
        assertEquals(0,rows());assertEquals("A title",repo.entry(note.id)!!.title)
    }
    @Test fun `edits in the same visit coalesce and a new visit within ten minutes does too`()=runBlocking<Unit> {
        val note=saved("one")
        repo.update(note.id,"two",note.title,note.pinned,"visit-a");repo.update(note.id,"three",note.title,note.pinned,"visit-a")
        assertEquals(listOf("one","three"),repo.versionsOf(note.id).map {it.text})
        repo.update(note.id,"four",note.title,note.pinned,"visit-b")   // under ten minutes since the edit began
        assertEquals(listOf("one","four"),repo.versionsOf(note.id).map {it.text})
    }
    @Test fun `an edit older than ten minutes in another visit starts a new version`()=runBlocking<Unit> {
        val e=TranscriptEntry(text="one",createdAt=System.currentTimeMillis()-5*3_600_000L)   // an older note, so its baseline sorts first
        assertTrue(repo.save(e,repo.policy()));val note=repo.entry(e.id)!!
        repo.update(note.id,"two",note.title,note.pinned,"visit-a")
        val edit=repo.versionsOf(note.id).last()
        versions.put(edit.copy(createdAt=System.currentTimeMillis()-3*3_600_000L),epoch(),setOf(edit.id))
        repo.update(note.id,"three",note.title,note.pinned,"visit-b")
        assertEquals(listOf("one","two","three"),repo.versionsOf(note.id).map {it.text})   // "two" was moved hours back above
        // The same visit keeps coalescing however old the version is.
        val newest=repo.versionsOf(note.id).last()
        versions.put(newest.copy(createdAt=System.currentTimeMillis()-3_600_000L),epoch(),setOf(newest.id))
        repo.update(note.id,"four",note.title,note.pinned,"visit-b")
        assertEquals(listOf("one","two","four"),repo.versionsOf(note.id).map {it.text})
    }
    @Test fun `saving text equal to an existing version switches to it without a new row`()=runBlocking<Unit> {
        val note=saved("one")
        repo.update(note.id,"two",note.title,note.pinned,"v")
        val before=repo.versionsOf(note.id)
        val back=repo.update(note.id,"one",note.title,note.pinned,"v")!!
        val after=repo.versionsOf(note.id)
        assertEquals(before.map {it.id},after.map {it.id})
        assertEquals(before[0].id,back.activeVersionId);assertEquals("one",repo.entry(note.id)!!.text)
    }
    @Test fun `use version copies texts and fields but never title pin or createdAt, and deletes the label row`()=runBlocking<Unit> {
        val note=saved("one",title="My title",pinned=true).let {repo.entry(it.id)!!}
        repo.update(note.id,"two",note.title,note.pinned,"v")
        val first=repo.versionsOf(note.id).first()
        val label=NoteLabel(note.id,NoteLabels.hash("two"),themes=listOf(LabelTheme("work","sprint planning")),tone="calm")
        labels.put(label,epoch());assertEquals(1,labels.all().size)
        val switched=repo.useVersion(note.id,first.id)!!
        val stored=repo.entry(note.id)!!
        assertEquals(switched,stored)
        assertEquals("one",stored.text);assertEquals(first.id,stored.activeVersionId);assertNull(stored.originalWordCount)
        assertEquals("My title",stored.title);assertTrue(stored.pinned);assertEquals(note.createdAt,stored.createdAt)
        assertEquals(note.source,stored.source);assertEquals(note.recordingId,stored.recordingId)
        assertEquals(0,labels.all().size)
        assertEquals(2,rows())   // switching writes nothing
    }
    @Test fun `use version keeps the current text first when no version holds it`()=runBlocking<Unit> {
        val note=saved("one")
        repo.update(note.id,"two",note.title,note.pinned,"v")
        val first=repo.versionsOf(note.id).first()
        // A damaged pointer and a lost version row: the note's own text is not in any version.
        versionDb.writableDatabase.delete("versions","note_id=? AND id!=?",arrayOf(note.id,first.id))
        repo.update(note.id,"unsaved elsewhere",note.title,note.pinned,"w")
        val list=repo.versionsOf(note.id)
        assertTrue(list.any {it.text=="unsaved elsewhere"})
        repo.useVersion(note.id,first.id)
        assertTrue(repo.versionsOf(note.id).any {it.text=="unsaved elsewhere"})   // the text being left is kept
    }
    @Test fun `a pointer to a missing version leaves the note's own text in charge`()=runBlocking<Unit> {
        val e=TranscriptEntry(createdAt=anHourAgo(),text="own text",activeVersionId="gone")
        assertTrue(repo.save(e,repo.policy()))
        assertEquals("own text",repo.entry(e.id)!!.text)
        assertTrue(repo.versionsOf(e.id).isEmpty())
        repo.update(e.id,"changed",e.title,e.pinned,"v")
        val list=repo.versionsOf(e.id)
        assertEquals(listOf("own text","changed"),list.map {it.text})
        assertEquals(list.last().id,repo.entry(e.id)!!.activeVersionId)
    }
    @Test fun `a throwing version write changes nothing and says so`()=runBlocking<Unit> {
        val note=saved("one",title="T",pinned=true)
        versionCipher.fail=true
        val failure=runCatching {repo.update(note.id,"two",note.title,note.pinned,"v")}.exceptionOrNull()
        assertTrue(failure is VersionKeepException);assertEquals("Could not keep the earlier version · nothing changed",failure!!.message)
        assertEquals(note,repo.entry(note.id));assertEquals(0,rows())
        // Saving a session over a saved note fails closed the same way.
        val again=runCatching {repo.save(note.copy(text="three"),repo.policy(),kind=VersionKind.EDIT)}.exceptionOrNull()
        assertTrue(again is VersionKeepException);assertEquals("one",repo.entry(note.id)!!.text)
        assertTrue(runCatching {repo.useVersion(note.id,"x")}.getOrNull()==null)
        // Once writes work again the same edit goes through.
        versionCipher.fail=false
        repo.update(note.id,"two",note.title,note.pinned,"v");assertEquals("two",repo.entry(note.id)!!.text);assertEquals(2,rows())
    }
    @Test fun `a version over the payload bound fails closed`()=runBlocking<Unit> {
        val tamil="க".repeat(100_000)
        val steps=List(64) {SpeechStepRow(0,0,"p".repeat(1000),"m".repeat(1000),SpeechStepRow.OK,"f".repeat(1000),null,1,1,false)}
        val big=TranscriptEntry(text=tamil,original=tamil,speechSteps=steps)
        assertTrue(repo.save(big,repo.policy()))
        // The baseline of this note is over 700,000 bytes: refused, never silently trimmed.
        val failure=runCatching {repo.update(big.id,"க".repeat(99_999),"",false,"v")}.exceptionOrNull()
        assertTrue(failure is VersionKeepException)
        assertEquals(tamil,repo.entry(big.id)!!.text);assertEquals(0,rows())
    }
    @Test fun `delete leaves no version rows`()=runBlocking<Unit> {
        val note=saved("one");repo.update(note.id,"two",note.title,note.pinned,"v");assertEquals(2,rows())
        val other=saved("other");repo.update(other.id,"other 2",other.title,other.pinned,"v");assertEquals(4,rows())
        assertTrue(repo.delete(note.id))
        assertEquals(2,rows());assertTrue(repo.versionsOf(note.id).isEmpty());assertEquals(2,repo.versionsOf(other.id).size)
    }
    @Test fun `clear leaves no version rows and a save racing the clear leaves nothing readable`()=runBlocking<Unit> {
        val note=saved("one");repo.update(note.id,"two",note.title,note.pinned,"v");assertEquals(2,rows())
        val stale=repo.policy()
        repo.clear()
        assertEquals(0,rows());assertTrue(repo.entries().isEmpty())
        // A save that read its policy before the clear must neither restore the note nor write a version under the old epoch.
        assertFalse(repo.save(note.copy(text="late"),stale,kind=VersionKind.EDIT))
        assertEquals(0,rows());assertTrue(repo.entries().isEmpty());assertTrue(repo.versionsOf(note.id).isEmpty())
        // A version row that did survive under the old epoch is unreadable and swept.
        versions.put(NoteVersion("old","ghost",VersionKind.EDIT,"r","t",createdAt=1),0,setOf("old"))
        assertTrue(repo.versionsOf("ghost").isEmpty())
        assertEquals(1,repo.sweepVersions());assertEquals(0,rows())
    }
    @Test fun `a save cancelled after the version write restores the note`()=runBlocking<Unit> {
        val note=saved("one")
        var checks=0
        assertFalse(repo.save(note.copy(text="two"),repo.policy(),VersionKind.EDIT) {checks++==0})   // true before the write, false after
        assertEquals("one",repo.entry(note.id)!!.text)
    }
    @Test fun `private session and history off write no note and no version`()=runBlocking<Unit> {
        val note=saved("one")
        assertFalse(repo.save(note.copy(text="two"),repo.policy(privateSession=true),kind=VersionKind.EDIT))
        val on=repo.policy();app.appPrefs().edit().putBoolean("save_history",false).commit()
        assertFalse(repo.save(note.copy(text="two"),on,kind=VersionKind.EDIT))
        assertEquals(0,rows());assertEquals("one",repo.entry(note.id)!!.text)
    }
    @Test fun `saving a session over a saved note keeps title and pin and records the kind`()=runBlocking<Unit> {
        val note=saved("raw words",title="Mine",pinned=true)
        val polished=note.copy(title="",pinned=false,text="Clean words.",cleanupOutcome="cleaned")
        assertTrue(repo.save(polished,repo.policy(),kind=VersionKind.POLISH))
        val stored=repo.entry(note.id)!!
        assertEquals("Mine",stored.title);assertTrue(stored.pinned);assertEquals("Clean words.",stored.text)
        val list=repo.versionsOf(note.id)
        assertEquals(listOf(VersionKind.TRANSCRIPTION,VersionKind.POLISH),list.map {it.kind})
        assertEquals(list[0].id,list[1].parent);assertEquals(list[1].id,stored.activeVersionId)
    }
    @Test fun `sweep removes versions of notes that no longer exist and reads no payload`()=runBlocking<Unit> {
        val note=saved("one");repo.update(note.id,"two",note.title,note.pinned,"v")
        versions.put(NoteVersion("v9","ghost",VersionKind.EDIT,"r","t",createdAt=1),epoch(),setOf("v9"))
        // A sweep that tried to decrypt or re-encrypt a row would trip over this cipher.
        val broken=object:HistoryCipher {
            override fun encrypt(bytes:ByteArray,aad:ByteArray)=error("no")
            override fun decrypt(bytes:ByteArray,aad:ByteArray)=error("no")
        }
        val sweeper=NoteVersions(versionDb,broken)
        assertEquals(1,sweeper.sweep(setOf(note.id),epoch()))
        assertEquals(2,rows())
        assertEquals(0,repo.sweepVersions())
    }

    /** A note with the cap's worth of versions: a baseline and nine polish saves, so "p9" is in use. */
    private suspend fun atTheCap():TranscriptEntry {
        val note=saved("t0")
        (1..9).forEach {assertTrue(repo.save(note.copy(text="p$it"),repo.policy(),VersionKind.POLISH))}
        assertEquals(10,rows());return repo.entry(note.id)!!
    }
    @Test fun `at the cap a new version never evicts the one holding the previous text`()=runBlocking<Unit> {
        val note=atTheCap()
        val list=repo.versionsOf(note.id)
        repo.useVersion(note.id,list.single {it.text=="p1"}.id)   // the text is now "p1"
        assertEquals("p1",repo.entry(note.id)!!.text)
        assertTrue(repo.save(note.copy(text="new"),repo.policy(),VersionKind.EDIT))
        val texts=repo.versionsOf(note.id).map {it.text}
        assertTrue(texts.toString(),"p1" in texts);assertTrue("t0" in texts);assertTrue("new" in texts);assertEquals(10,texts.size)
        assertEquals("new",repo.entry(note.id)!!.text)
    }
    @Test fun `a baseline written later is not the oldest row`()=runBlocking<Unit> {
        val e=TranscriptEntry(text="old words",createdAt=1_000)
        assertTrue(repo.save(e,repo.policy()))
        repo.update(e.id,"two",e.title,e.pinned,"a")
        // A text no version holds (a damaged pointer): its baseline joins rows that already exist, so it carries the time it was written.
        notes.put(notes.get(e.id)!!.copy(text="orphan text",activeVersionId=null))
        repo.update(e.id,"three",e.title,e.pinned,"b")
        val list=repo.versionsOf(e.id)
        val baseline=list.first {it.text=="orphan text"}
        assertTrue(baseline.baseline);assertTrue(baseline.createdAt>1_000);assertEquals(1_000L,list.first().createdAt)
    }
    @Test fun `using a version at the cap keeps the version being used when a baseline is needed`()=runBlocking<Unit> {
        val note=atTheCap()
        val target=repo.versionsOf(note.id)[1]                     // the oldest row that could be evicted
        notes.put(notes.get(note.id)!!.copy(text="orphan text",activeVersionId=null))   // no version holds the note's text
        val used=repo.useVersion(note.id,target.id)!!
        val list=repo.versionsOf(note.id)
        assertEquals(target.id,used.activeVersionId);assertTrue(list.any {it.id==target.id})
        assertTrue(list.any {it.text=="orphan text" && it.baseline});assertEquals(10,list.size)
    }
    @Test fun `using a version fails closed when the current text cannot be kept`()=runBlocking<Unit> {
        val note=saved("one");repo.update(note.id,"two",note.title,note.pinned,"v")
        val first=repo.versionsOf(note.id).first()
        notes.put(notes.get(note.id)!!.copy(text="orphan text",activeVersionId=null))
        versionCipher.fail=true
        val failure=runCatching {repo.useVersion(note.id,first.id)}.exceptionOrNull()   // first.id exists
        assertTrue(failure is VersionKeepException)
        assertEquals("orphan text",repo.entry(note.id)!!.text);assertEquals(2,rows())
    }
    @Test fun `a version the user switched back to is never overwritten by coalescing`()=runBlocking<Unit> {
        val note=saved("one")
        repo.update(note.id,"two",note.title,note.pinned,"v")                       // baseline, edit "two"
        versions.moveBack(note.id,epoch())                                          // so the polished row is the newest one
        assertTrue(repo.save(repo.entry(note.id)!!.copy(text="polished"),repo.policy(),VersionKind.POLISH))
        val edit=repo.versionsOf(note.id).first {it.text=="two"}
        repo.useVersion(note.id,edit.id)
        repo.update(note.id,"three",note.title,note.pinned,"v")                     // same visit, fresh edit, but not the newest row
        val list=repo.versionsOf(note.id)
        assertTrue(list.any {it.id==edit.id && it.text=="two"});assertTrue(list.any {it.text=="three"})
    }
    @Test fun `long step strings from a restored note never make it uneditable`()=runBlocking<Unit> {
        val steps=List(3) {SpeechStepRow(-1,-2,"p".repeat(5000),"m".repeat(5000),"o".repeat(100),"f".repeat(5000),null,-5,-6,false)}
        val e=TranscriptEntry(text="one",speechSteps=steps)
        assertTrue(repo.save(e,repo.policy()))
        repo.update(e.id,"two",e.title,e.pinned,"v")
        val step=repo.versionsOf(e.id).first().speech!!.steps.first()
        assertEquals(1000,step.profile.length);assertEquals(64,step.outcome.length);assertEquals(1000,step.failure!!.length)
        assertEquals(0,step.chunkFrom);assertEquals(0,step.ms)
    }
    @Test fun `a session saving over a saved note keeps createdAt source recording and duration`()=runBlocking<Unit> {
        val e=TranscriptEntry(text="one",createdAt=5_000,source="keyboard",recordingId="rec-1",durationMs=9_000)
        assertTrue(repo.save(e,repo.policy()))
        assertTrue(repo.save(e.copy(text="two",createdAt=99_000,source="studio",recordingId="rec-2",durationMs=1),repo.policy(),VersionKind.TRANSCRIPTION))
        val s=repo.entry(e.id)!!
        assertEquals(5_000L,s.createdAt);assertEquals("keyboard",s.source);assertEquals("rec-1",s.recordingId);assertEquals(9_000L,s.durationMs)
        assertEquals("two",s.text)
    }
    @Test fun `a save with the same text does not copy new speech fields onto the note`()=runBlocking<Unit> {
        val note=saved("same")
        assertTrue(repo.save(note.copy(provider="Other",model="other-model",cleanupOutcome="raw_fallback"),repo.policy(),VersionKind.TRANSCRIPTION))
        val s=repo.entry(note.id)!!
        assertEquals("Groq",s.provider);assertEquals("whisper-large-v3",s.model);assertEquals("cleaned",s.cleanupOutcome);assertEquals(0,rows())
    }
    @Test fun `a rolled back coalesced save puts the version row back`()=runBlocking<Unit> {
        val note=saved("one")
        repo.update(note.id,"two",note.title,note.pinned,"v")                        // baseline, edit "two"
        var checks=0
        assertFalse(repo.save(repo.entry(note.id)!!.copy(text="three"),repo.policy(),VersionKind.EDIT,"v") {checks++==0})
        val stored=repo.entry(note.id)!!
        assertEquals("two",stored.text)
        assertEquals("two",repo.versionsOf(note.id).first {it.id==stored.activeVersionId}.text)
    }

    @Test fun `version labels read like the ADR`()=runBlocking<Unit> {
        fun v(id:String,kind:String,t:Long,baseline:Boolean=false,parts:Boolean=false,style:String?=null)=
            NoteVersion(id,"n",kind,"r","t $id",baseline=baseline,fromParts=parts,style=style,createdAt=t,speech=VersionSpeech(provider="Groq",model="whisper-large-v3"))
        val zone=ZoneId.systemDefault()
        val today=LocalDate.of(2026,10,31)
        val at=today.atTime(14,2).atZone(zone).toInstant().toEpochMilli()
        val all=listOf(v("a",VersionKind.TRANSCRIPTION,1,baseline=true),v("b",VersionKind.TRANSCRIPTION,2),v("c",VersionKind.POLISH,3),
            v("d",VersionKind.EDIT,4),v("e",VersionKind.EDIT,5,parts=true),v("f",VersionKind.REWRITE,6,style="email"),v("g",VersionKind.TRANSCRIPTION,at))
        assertEquals(listOf("First saved","Transcribed","Polished","Your edit","Your edited pages","Rewritten · Email","Transcribed again"),all.map {versionKindLabel(org.robolectric.RuntimeEnvironment.getApplication(), it,all)})
        assertEquals("Transcribed",versionKindLabel(org.robolectric.RuntimeEnvironment.getApplication(), all[1],all.drop(1)))
        assertClockLine("yesterday ",14,2,"",versionTime(RuntimeEnvironment.getApplication(),today.minusDays(1).atTime(14,2).atZone(zone).toInstant().toEpochMilli(),today,zone))
    }
}

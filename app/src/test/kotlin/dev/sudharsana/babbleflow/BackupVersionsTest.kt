package dev.sudharsana.babbleflow

import kotlinx.coroutines.runBlocking
import org.json.JSONArray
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
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** ADR-006 V3: earlier versions travel in backups. The file is untrusted input, so most of this is about what must be refused. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class BackupVersionsTest {
    private val app get()=RuntimeEnvironment.getApplication()
    private val recovery=BackupRecoveryKey.generate()
    private class Phone(val repo:TranscriptRepository,val versions:NoteVersions,val notes:TranscriptStore,val db:NoteVersionDatabase) {
        fun rows()=android.database.DatabaseUtils.queryNumEntries(db.readableDatabase,"versions").toInt()
    }
    private fun phone():Phone {
        val key=KeyGenerator.getInstance("AES").apply {init(256)}.generateKey();val cipher=AesHistoryCipher {key}
        val db=NoteVersionDatabase(app,"bv-${UUID.randomUUID()}.db");val versions=NoteVersions(db,cipher)
        val notes=TranscriptStore(TranscriptDatabase(app,"bn-${UUID.randomUUID()}.db"),cipher)
        return Phone(TranscriptRepository(app,notes,null,versions),versions,notes,db)
    }
    @Before fun reset() {app.appPrefs().edit().clear().commit()}
    private fun note(id:String="n1",text:String="one")=TranscriptEntry(id=id,createdAt=1_700_000_000_000,text=text,original=text,title="Mine",provider="Groq",model="whisper-large-v3")
    private fun ver(id:String,noteId:String="n1",kind:String=VersionKind.EDIT,text:String="t-$id",at:Long=1_700_000_000_000)=
        NoteVersion(id,noteId,kind,raw=text,text=text,createdAt=at)
    /** A note with three versions: first recognition, a polish, a rewrite. */
    private suspend fun withHistory(p:Phone,id:String="n1"):TranscriptEntry {
        val base=note(id);assertTrue(p.repo.save(base,p.repo.policy()))
        assertTrue(p.repo.save(base.copy(text="two"),p.repo.policy(),VersionKind.POLISH))
        assertTrue(p.repo.save(base.copy(text="three"),p.repo.policy(),VersionKind.REWRITE))
        return p.repo.entry(id)!!
    }
    private suspend fun backup(p:Phone,include:Boolean=true):BackupSnapshot {
        val (notes,versions)=p.repo.backupData(include)
        return BackupArchive.decrypt(BackupArchive.encrypt(BackupSnapshot(5,notes,versions=versions),recovery),recovery)
    }
    private fun seal(root:JSONObject):ByteArray {
        val magic=LegacyFormat.BACKUP_MAGIC.toByteArray(Charsets.US_ASCII);val nonce=ByteArray(12).also {SecureRandom().nextBytes(it)}
        val cipher=Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE,SecretKeySpec(BackupRecoveryKey.decode(recovery),"AES"),GCMParameterSpec(128,nonce));cipher.updateAAD(magic)
        return magic+nonce+cipher.doFinal(root.toString().toByteArray())
    }
    private fun file(vararg transcripts:JSONObject)=JSONObject().put("format",LegacyFormat.BACKUP_FORMAT).put("version",1).put("created_at",5)
        .put("transcripts",JSONArray().apply {transcripts.forEach {put(it)}}).put("preferences",JSONObject())
    private fun versionJson(v:NoteVersion)=v.json().put("id",v.id)
    private fun noteWith(vararg versions:JSONObject,extra:(JSONObject)->Unit={})=note().json().put("versions",JSONArray().apply {versions.forEach {put(it)}}).also(extra)
    private fun rejects(root:JSONObject)=assertThrows(Exception::class.java) {BackupArchive.decrypt(seal(root),recovery)}
    private fun snapshot(versions:List<NoteVersion>,active:String?=null)=BackupSnapshot(5,listOf(note().copy(activeVersionId=active)),versions=mapOf("n1" to versions))

    @Test fun `versions round trip through an encrypted backup onto another phone`()=runBlocking<Unit> {
        val source=phone();val saved=withHistory(source)
        val snap=backup(source)
        assertEquals(3,snap.versions.getValue("n1").size);assertEquals(saved.activeVersionId,snap.entries.single().activeVersionId)
        val destination=phone();val result=destination.repo.importBackup(snap.entries,snap.versions)
        assertEquals(BackupImportResult(1,0,0),result)
        assertEquals(saved,destination.repo.entry("n1"))
        val want=source.repo.versionsOf("n1");val got=destination.repo.versionsOf("n1")
        assertEquals(want.map {it.id},got.map {it.id});assertEquals(want.map {it.text},got.map {it.text});assertEquals(want.map {it.kind},got.map {it.kind})
        assertEquals(want.map {it.speech},got.map {it.speech});assertEquals(want.map {it.polish},got.map {it.polish})
    }
    @Test fun `a polished in language version round trips with its style and label, and the original stays reachable`()=runBlocking<Unit> {
        val source=phone();val first=note(text="Treffen um 11 Uhr");assertTrue(source.repo.save(first,source.repo.policy()))
        val kept=source.repo.keepRewrite("n1","Meeting at 11.",PolishedIn.styleId("en"),"gemma-x",NoteLabels.hash("Treffen um 11 Uhr"),NoteLabels.hash("Treffen um 11 Uhr"),
            app.appPrefs().getLong("history_epoch",0))!!
        val snap=backup(source)
        val sent=snap.versions.getValue("n1").single {it.kind==VersionKind.REWRITE}
        assertEquals("polished_in_en",sent.style);assertEquals(VersionKind.REWRITE,sent.kind)
        val destination=phone();assertEquals(BackupImportResult(1,0,0),destination.repo.importBackup(snap.entries,snap.versions))
        val got=destination.repo.versionsOf("n1")
        assertEquals(source.repo.versionsOf("n1").map {it.id to it.style},got.map {it.id to it.style})
        val original=got.single {it.baseline};val english=got.single {it.kind==VersionKind.REWRITE}
        assertEquals("Polished in English",VersionStyle.label(english.style));assertEquals("Meeting at 11.",destination.repo.entry("n1")!!.text)
        assertEquals(kept.activeVersionId,destination.repo.entry("n1")!!.activeVersionId)
        assertEquals("Treffen um 11 Uhr",original.text)
        assertEquals(original.id,english.parent)
        // The original comes back on the other phone through the same version switch the tabs use.
        assertEquals("Treffen um 11 Uhr",destination.repo.useVersion("n1",original.id)!!.text)
    }
    @Test fun `a repeat restore adds no note, conflict or version`()=runBlocking<Unit> {
        val source=phone();withHistory(source);val snap=backup(source)
        val destination=phone();destination.repo.importBackup(snap.entries,snap.versions)
        val ids=destination.repo.versionsOf("n1").map {it.id};val rows=destination.rows()
        assertEquals(BackupImportResult(0,1,0),destination.repo.importBackup(snap.entries,snap.versions))
        assertEquals(1,destination.repo.entries().size);assertEquals(ids,destination.repo.versionsOf("n1").map {it.id});assertEquals(rows,destination.rows())
    }
    @Test fun `a conflict copy gets its own re keyed versions and a repeat restore adds nothing`()=runBlocking<Unit> {
        val source=phone();withHistory(source);val snap=backup(source)
        val destination=phone();assertTrue(destination.repo.save(note().copy(text="my local text"),destination.repo.policy()))
        val result=destination.repo.importBackup(snap.entries,snap.versions);assertEquals(BackupImportResult(1,0,1),result)
        val copy=destination.repo.entries().single {it.id.startsWith("restore-")}
        assertEquals(source.repo.versionsOf("n1").map {it.id},destination.repo.versionsOf(copy.id).map {it.id})
        assertTrue(destination.repo.versionsOf(copy.id).all {it.noteId==copy.id})
        assertEquals("the local note keeps no versions of the copy",emptyList<NoteVersion>(),destination.repo.versionsOf("n1"))
        assertEquals(snap.entries.single().activeVersionId,copy.activeVersionId)
        val rows=destination.rows()
        assertEquals(BackupImportResult(0,1,0),destination.repo.importBackup(snap.entries,snap.versions))
        assertEquals(2,destination.repo.entries().size);assertEquals(rows,destination.rows())
    }
    @Test fun `a backup made before versions existed restores unchanged`()=runBlocking<Unit> {
        val old=note()
        val bytes=BackupArchive.encrypt(BackupSnapshot(5,listOf(old)),recovery)
        val snap=BackupArchive.decrypt(bytes,recovery);assertTrue(snap.versions.isEmpty())
        val json=old.json();assertFalse(json.has("versions") || json.has("active_version_id") || json.has("title_source"))
        val destination=phone();assertEquals(BackupImportResult(1,0,0),destination.repo.importBackup(snap.entries,snap.versions))
        assertEquals(old,destination.repo.entry("n1"));assertEquals(0,destination.rows())
        // A legacy file written by 0.16 has no new keys at all.
        val legacy=BackupArchive.decrypt(seal(file(old.json())),recovery);assertEquals(listOf(old),legacy.entries)
    }
    @Test fun `an older app reads a new backup through the named keys it already knows`()=runBlocking<Unit> {
        val source=phone();withHistory(source);source.repo.pin("n1",true)
        val (notes,versions)=source.repo.backupData(true)
        val json=BackupArchive.noteJson(notes.single().copy(titleSource=TranscriptEntry.TITLE_SUGGESTED),versions.getValue("n1"))
        assertTrue(json.has("versions") && json.has("active_version_id") && json.has("title_source"))
        // 0.16 read exactly these keys and nothing else. Strip every key it does not know and the note must still parse the same.
        val known=setOf("id","created_at","text","original","title","pinned","duration_ms","model","provider","source","languages","words","recording_id",
            "segment_count","original_word_count","recognition_ms","text_processing_ms","speech_mode","requested_language","reported_language",
            "cleanup_outcome","cleanup_model","cleanup_warning","speech_steps")
        val legacy=JSONObject();json.keys().forEach {k->if(k in known)legacy.put(k,json.get(k))}
        val parsed=TranscriptEntry.fromJson(legacy)
        assertEquals(notes.single().copy(activeVersionId=null),parsed);assertNull(parsed.titleSource)
        assertTrue("new keys are only the three the ADR names",json.keys().asSequence().toSet()-known==setOf("versions","active_version_id","title_source"))
    }
    @Test fun `turning versions off writes none and clears the pointer`()=runBlocking<Unit> {
        val source=phone();withHistory(source)
        val snap=backup(source,include=false)
        assertTrue(snap.versions.isEmpty());assertNull(snap.entries.single().activeVersionId)
        val destination=phone();destination.repo.importBackup(snap.entries,snap.versions)
        assertEquals(0,destination.rows());assertEquals("three",destination.repo.entry("n1")!!.text)
    }
    @Test fun `validate rejects a note with 11 versions`() {
        val ok=(1..10).map {ver("v$it")};BackupArchive.validate(snapshot(ok))
        assertThrows(IllegalArgumentException::class.java) {BackupArchive.validate(snapshot(ok+ver("v11")))}
    }
    @Test fun `validate rejects a bad kind, oversize text and a dangling active id`() {
        assertThrows(IllegalArgumentException::class.java) {BackupArchive.validate(snapshot(listOf(ver("v1").copy(kind="bogus"))))}
        BackupArchive.validate(snapshot(listOf(ver("v1",text="x".repeat(100_000)))))
        assertThrows(IllegalArgumentException::class.java) {BackupArchive.validate(snapshot(listOf(ver("v1",text="x".repeat(100_001)))))}
        assertThrows(IllegalArgumentException::class.java) {BackupArchive.validate(snapshot(listOf(ver("v1").copy(raw="x".repeat(100_001)))))}
        assertThrows(IllegalArgumentException::class.java) {BackupArchive.validate(snapshot(listOf(ver("v1",text=" "))))}
        assertThrows(IllegalArgumentException::class.java) {BackupArchive.validate(snapshot(listOf(ver("v1")),active="gone"))}
        BackupArchive.validate(snapshot(listOf(ver("v1")),active="v1"))
        assertThrows(IllegalArgumentException::class.java) {BackupArchive.validate(snapshot(listOf(ver("v1"),ver("v1"))))}
        assertThrows(IllegalArgumentException::class.java) {BackupArchive.validate(snapshot(listOf(ver("bad id!"))))}
        assertThrows(IllegalArgumentException::class.java) {BackupArchive.validate(snapshot(listOf(ver("v1").copy(createdAt=-1))))}
        assertThrows(IllegalArgumentException::class.java) {BackupArchive.validate(snapshot(listOf(ver("v1").copy(noteId="other"))))}
        assertThrows(IllegalArgumentException::class.java) {BackupArchive.validate(BackupSnapshot(5,listOf(note()),versions=mapOf("ghost" to listOf(ver("v1","ghost")))))}
    }
    @Test fun `validate bounds provider, model, style and steps of a version`() {
        val step=SpeechStepRow(0,1,"p","m","ok",null,null,5,5,false)
        fun speech(s:VersionSpeech)=snapshot(listOf(ver("v1").copy(speech=s)))
        BackupArchive.validate(speech(VersionSpeech(provider="p".repeat(1000),model="m".repeat(1000),steps=List(64) {step})))
        assertThrows(IllegalArgumentException::class.java) {BackupArchive.validate(speech(VersionSpeech(provider="p".repeat(1001))))}
        assertThrows(IllegalArgumentException::class.java) {BackupArchive.validate(speech(VersionSpeech(model="m".repeat(1001))))}
        assertThrows(IllegalArgumentException::class.java) {BackupArchive.validate(speech(VersionSpeech(steps=List(65) {step})))}
        assertThrows(IllegalArgumentException::class.java) {BackupArchive.validate(speech(VersionSpeech(steps=listOf(step.copy(profile="x".repeat(1001))))))}
        assertThrows(IllegalArgumentException::class.java) {BackupArchive.validate(speech(VersionSpeech(steps=listOf(step.copy(ms=-1))))) }
        BackupArchive.validate(snapshot(listOf(ver("v1").copy(style="s".repeat(40)))))
        assertThrows(IllegalArgumentException::class.java) {BackupArchive.validate(snapshot(listOf(ver("v1").copy(style="s".repeat(41)))))}
    }
    @Test fun `a note whose own speech steps are out of bounds is refused`() {
        val step=SpeechStepRow(0,1,"p","m","ok",null,null,5,5,false)
        BackupArchive.validate(BackupSnapshot(5,listOf(note().copy(speechSteps=List(64) {step}))))
        for(bad in listOf(List(65) {step},listOf(step.copy(profile="x".repeat(1001))),listOf(step.copy(failure="x".repeat(1001))),listOf(step.copy(ms=-1)),listOf(step.copy(audioMs=-1))))
            assertThrows(IllegalArgumentException::class.java) {BackupArchive.validate(BackupSnapshot(5,listOf(note().copy(speechSteps=bad))))}
    }
    @Test fun `a hostile file is refused whole when it is read`() {
        BackupArchive.decrypt(seal(file(noteWith(versionJson(ver("v1"))))),recovery)    // the control: a good file opens
        rejects(file(noteWith(*Array(11) {versionJson(ver("v$it"))})))
        rejects(file(noteWith(versionJson(ver("v1")).put("kind","bogus"))))
        rejects(file(noteWith(versionJson(ver("v1")).put("text","x".repeat(100_001)))))
        rejects(file(noteWith(versionJson(ver("v1")),extra={it.put("active_version_id","gone")})))
        rejects(file(noteWith(versionJson(ver("v1")),extra={it.put("active_version_id","not a valid id")})))
        rejects(file(noteWith(versionJson(ver("v1")),extra={it.put("title_source","typed")})))
        rejects(file(noteWith(versionJson(ver("v1")).put("id","../../etc"))))
        rejects(file(noteWith(versionJson(ver("v1")).put("created_at",-5))))
        rejects(file(note().json().put("versions","not an array")))
        rejects(file(noteWith(versionJson(ver("v1")),extra={it.put("id","has space")})))
    }
    @Test fun `the 32 MB limit suggests turning versions off`() {
        val big="x".repeat(100_000)
        val notes=(1..20).map {note("big$it")};val versions=notes.associate {n->n.id to (1..10).map {i->ver("v$i",n.id,text=big).copy(raw=big)}}
        val withVersions=assertThrows(BackupTooLarge::class.java) {BackupArchive.encrypt(BackupSnapshot(5,notes,versions=versions),recovery)}
        assertTrue(withVersions.message!!,withVersions.message!!.contains("Include earlier versions"))
        BackupArchive.encrypt(BackupSnapshot(5,notes),recovery)     // the same notes without versions fit
    }
    @Test fun `import keeps the active version and the first recognition when it caps a note at ten`()=runBlocking<Unit> {
        val destination=phone();val epoch=app.appPrefs().getLong("history_epoch",0)
        val local=note();destination.notes.put(local)
        (1..6).forEach {destination.versions.put(ver("L$it",at=1_700_000_100_000+it),epoch,emptySet())}
        val incoming=listOf(ver("v1",kind=VersionKind.TRANSCRIPTION,at=1_700_000_000_001))+(2..10).map {ver("v$it",at=1_700_000_000_000L+it)}
        val entry=local.copy(activeVersionId="v2")
        BackupArchive.validate(BackupSnapshot(5,listOf(entry),versions=mapOf("n1" to incoming)))
        assertEquals(BackupImportResult(0,1,0),destination.repo.importBackup(listOf(entry),mapOf("n1" to incoming)))
        val ids=destination.repo.versionsOf("n1").map {it.id}.toSet()
        assertEquals(10,ids.size);assertTrue("active survives","v2" in ids);assertTrue("first recognition survives","v1" in ids)
        assertTrue("newest incoming survive",setOf("v9","v10") .all {it in ids});assertTrue("local versions are kept",(1..6).all {"L$it" in ids})
        assertEquals("v2",destination.repo.entry("n1")!!.activeVersionId)
        // restoring again must not churn: the versions that lost stay lost and nothing is added
        assertEquals(BackupImportResult(0,1,0),destination.repo.importBackup(listOf(entry),mapOf("n1" to incoming)))
        assertEquals(ids,destination.repo.versionsOf("n1").map {it.id}.toSet());assertEquals(10,destination.rows())
    }
    @Test fun `a restore never evicts a version this phone already has, even when the note is full`()=runBlocking<Unit> {
        val destination=phone();val epoch=app.appPrefs().getLong("history_epoch",0)
        val local=note();destination.notes.put(local)
        // Ten local versions fill the cap; the backup's versions are all newer.
        (1..10).forEach {destination.versions.put(ver("L$it",at=1_700_000_100_000+it),epoch,emptySet())}
        val incoming=(1..4).map {ver("v$it",at=1_700_000_900_000L+it)}
        assertEquals(BackupImportResult(0,1,0),destination.repo.importBackup(listOf(local),mapOf("n1" to incoming)))
        val ids=destination.repo.versionsOf("n1").map {it.id}.toSet()
        assertEquals((1..10).map {"L$it"}.toSet(),ids);assertEquals(10,destination.rows())
    }
    @Test fun `a restore fills only the room that is left and keeps every local version`()=runBlocking<Unit> {
        val destination=phone();val epoch=app.appPrefs().getLong("history_epoch",0)
        val local=note();destination.notes.put(local)
        (1..7).forEach {destination.versions.put(ver("L$it",at=1_700_000_100_000+it),epoch,emptySet())}
        val incoming=(1..5).map {ver("v$it",at=1_700_000_900_000L+it)}
        destination.repo.importBackup(listOf(local),mapOf("n1" to incoming))
        val ids=destination.repo.versionsOf("n1").map {it.id}.toSet()
        assertEquals(10,ids.size);assertTrue((1..7).all {"L$it" in ids});assertEquals("the newest incoming fill the room",setOf("v5","v4","v3"),ids-(1..7).map {"L$it"}.toSet())
    }
    @Test fun `a restore first sweeps version rows of notes that are gone and typed titles stay typed`()=runBlocking<Unit> {
        val destination=phone();val epoch=app.appPrefs().getLong("history_epoch",0)
        destination.versions.put(ver("orphan","ghost"),epoch,emptySet());assertEquals(1,destination.rows())
        destination.repo.importBackup(listOf(note("fresh")))
        assertEquals("the orphan row is swept",0,destination.rows())
        val typed=note();destination.notes.put(typed)
        destination.repo.importBackup(listOf(typed.copy(titleSource=TranscriptEntry.TITLE_SUGGESTED)))
        assertNull("a merge never turns a typed title into a suggested one",destination.repo.entry("n1")!!.titleSource)
    }
    @Test fun `an existing note without a pointer gets the backup's active version id`()=runBlocking<Unit> {
        val destination=phone();destination.notes.put(note())
        val incoming=listOf(ver("v1",kind=VersionKind.TRANSCRIPTION),ver("v2"))
        destination.repo.importBackup(listOf(note().copy(activeVersionId="v2")),mapOf("n1" to incoming))
        assertEquals("v2",destination.repo.entry("n1")!!.activeVersionId);assertEquals(2,destination.repo.versionsOf("n1").size)
        // a pointer the backup cannot back up with a version is dropped, never left dangling
        val other=phone();other.repo.importBackup(listOf(note().copy(activeVersionId="v9")))
        assertNull(other.repo.entry("n1")!!.activeVersionId)
    }
    @Test fun `a restored note with long step strings is cut to the contract, not refused`() {
        val longStep=SpeechStepRow(0,1,"p".repeat(5_000),"m".repeat(5_000),"ok",null,null,5,5,false)
        val snap=BackupArchive.decrypt(seal(file(note().json().put("speech_steps",SpeechStepRow.listToJson(List(70) {longStep})))),recovery)
        val steps=snap.entries.single().speechSteps
        assertEquals(64,steps.size);assertTrue(steps.all {it.profile.length==1000 && it.model.length==1000})
        BackupArchive.validate(snap)
    }
    @Test fun `ties in created_at never leave a note with more than ten rows`()=runBlocking<Unit> {
        val destination=phone();val epoch=app.appPrefs().getLong("history_epoch",0);val t=1_700_000_000_000
        val local=note();destination.notes.put(local)
        (1..5).forEach {destination.versions.put(ver("b$it",kind=VersionKind.TRANSCRIPTION,at=t),epoch,emptySet())}
        (1..5).forEach {destination.versions.put(ver("e$it",at=t),epoch,emptySet())}
        val incoming=listOf(ver("a1",kind=VersionKind.TRANSCRIPTION,at=t))
        destination.repo.importBackup(listOf(local.copy(activeVersionId="a1")),mapOf("n1" to incoming))
        // The note is full of this phone's own versions: a restore never deletes them, so the incoming one is left out and no pointer dangles.
        val ids=destination.repo.versionsOf("n1").map {it.id}.toSet()
        assertEquals(10,destination.rows());assertEquals((1..5).map {"b$it"}.toSet()+(1..5).map {"e$it"}.toSet(),ids)
        destination.repo.entry("n1")!!.activeVersionId?.let {assertTrue("the active pointer names a stored version",it in ids)}
        backup(destination)    // an eleventh row would fail validation here
    }
    @Test fun `a backup keeps the active version, the first recognition and the newest when a note has too many rows`() {
        val list=(1..13).map {ver("v$it",kind=if(it==2)VersionKind.TRANSCRIPTION else VersionKind.EDIT,at=1_700_000_000_000L+it)}
        val kept=TranscriptRepository.trimForBackup(list,"v3").map {it.id}
        assertEquals(10,kept.size);assertTrue("v2" in kept && "v3" in kept);assertTrue((7..13).all {"v$it" in kept})
        assertEquals(list.take(10),TranscriptRepository.trimForBackup(list.take(10),"v3"))
    }
    @Test fun `a version over the stored payload bound is refused before any note is written`()=runBlocking<Unit> {
        val heavy=ver("v1").copy(raw="\u0001".repeat(100_000),text="\u0001".repeat(100_000))
        assertTrue(NoteVersions.encodedSize(heavy)>NoteVersions.MAX_PAYLOAD)
        assertThrows(IllegalArgumentException::class.java) {BackupArchive.validate(snapshot(listOf(heavy)))}
        val destination=phone()
        assertThrows(IllegalArgumentException::class.java) {runBlocking {destination.repo.importBackup(listOf(note("fresh")),mapOf("fresh" to listOf(heavy.copy(noteId="fresh"))))}}
        assertEquals("no note was written",0,destination.repo.entries().size)
    }
    @Test fun `an old note with an oversize step row still exports and restores`()=runBlocking<Unit> {
        val source=phone()
        source.notes.put(note().copy(speechSteps=List(70) {SpeechStepRow(0,1,"p".repeat(5_000),"m","ok",null,null,5,5,false)}))
        val snap=backup(source)
        val steps=snap.entries.single().speechSteps
        assertEquals(64,steps.size);assertTrue(steps.all {it.profile.length==1000})
        assertEquals(BackupImportResult(1,0,0),phone().repo.importBackup(snap.entries,snap.versions))
    }
    @Test fun `an export fails clearly when the versions cannot be listed`()=runBlocking<Unit> {
        val source=phone();withHistory(source)
        source.db.writableDatabase.execSQL("ALTER TABLE versions RENAME TO versions_gone")
        val failure=assertThrows(BackupFailure::class.java) {runBlocking {source.repo.backupData(true)}}
        assertTrue(failure.message!!.contains("Include earlier versions"))
        assertEquals("turned off, the notes still export",1,source.repo.backupData(false).first.size)
    }
}

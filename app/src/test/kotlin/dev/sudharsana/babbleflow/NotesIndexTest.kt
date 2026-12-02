package dev.sudharsana.babbleflow

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.UUID
import javax.crypto.KeyGenerator

/** One case per join rule and per state row of notes-list.md, Part 1. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class NotesIndexTest {
    private fun note(id:String,at:Long=1_000,recordingId:String?=null,pinned:Boolean=false)=
        TranscriptEntry(id=id,createdAt=at,text="words of $id",recordingId=recordingId,pinned=pinned)
    private fun rec(id:String,status:String="saved",at:Long=500)=VoiceRecording(id,at,16000,status=status)
    private fun build(notes:List<TranscriptEntry> = emptyList(),recs:List<VoiceRecording> = emptyList(),
                      meetings:Map<String,MeetingRecord> = emptyMap(),live:String="",onDisk:List<String>?=null,
                      reads:MutableList<String> = mutableListOf()):List<NoteRow> {
        val byId=recs.associateBy {it.id}
        return NotesIndex.build(notes,onDisk ?: recs.map {it.id},{id->reads+=id;byId[id]},meetings) {it==live}
    }

    @Test fun `a note joins the recording it names and the row key follows the take`() {
        val rows=build(listOf(note("n1",recordingId="r1")),listOf(rec("r1")))
        assertEquals(1,rows.size)
        val row=rows.single()
        assertEquals("take:r1",row.key);assertEquals("n1",row.note?.id);assertEquals("r1",row.recordingId);assertTrue(row.hasAudio);assertNull(row.state)
    }
    @Test fun `a recording that no note names becomes a row without a note`() {
        val row=build(recs=listOf(rec("r1"))).single()
        assertNull(row.note);assertEquals("take:r1",row.key);assertEquals(RowState.NOT_TRANSCRIBED,row.state);assertFalse(row.pinned)
        assertEquals(500,row.sortTime)
    }
    @Test fun `a meeting joins by note id and a meeting without a note shows on the recording row`() {
        val withNote=MeetingRecord("n1",MeetingStatus.READY);val withoutNote=MeetingRecord("r2",MeetingStatus.READY)
        val rows=build(listOf(note("n1",recordingId="n1")),listOf(rec("n1"),rec("r2")),mapOf("n1" to withNote,"r2" to withoutNote))
        assertEquals(withNote,rows.first {it.key=="take:n1"}.meeting)
        assertEquals(withoutNote,rows.first {it.key=="take:r2"}.meeting)
    }
    @Test fun `a meeting with neither a note nor a recording is not a row`() {
        assertTrue(build(meetings=mapOf("ghost" to MeetingRecord("ghost",MeetingStatus.READY))).isEmpty())
    }
    @Test fun `two notes naming one recording both show with unique keys by note id`() {
        val rows=build(listOf(note("n1",at=2,recordingId="r1"),note("n2",at=1,recordingId="r1")),listOf(rec("r1")))
        assertEquals(listOf("note:n1","note:n2"),rows.map {it.key})
        assertEquals(2,rows.map {it.key}.toSet().size)
        assertTrue(rows.all {it.recordingId=="r1"})
    }
    @Test fun `a note whose recording is missing is a plain note row`() {
        val row=build(listOf(note("n1",recordingId="gone"))).single()
        assertEquals("note:n1",row.key);assertNull(row.recordingId);assertFalse(row.hasAudio)
    }
    @Test fun `a note with no recording id is a plain note row and keeps its pin`() {
        val row=build(listOf(note("n1",pinned=true))).single()
        assertEquals("note:n1",row.key);assertTrue(row.pinned);assertEquals(1_000,row.sortTime)
    }
    @Test fun `the take in progress stays out until it stops`() {
        assertTrue(build(recs=listOf(rec("live","recording")),live="live").isEmpty())
        assertEquals(1,build(recs=listOf(rec("live","interrupted")),live="").size)
    }
    @Test fun `a take with a note never reads its manifest`() {
        val reads=mutableListOf<String>()
        build(listOf(note("n1",recordingId="r1")),listOf(rec("r1"),rec("r2")),reads=reads)
        assertEquals(listOf("r2"),reads)
    }
    @Test fun `a recording whose manifest will not open is not listed`() {
        assertTrue(build(recs=emptyList(),onDisk=listOf("broken")).isEmpty())
    }
    @Test fun `the state table`() {
        fun state(status:String)=build(recs=listOf(rec("r",status))).singleOrNull()?.state
        assertEquals(RowState.NOT_TRANSCRIBED,state("saved"))
        assertEquals(RowState.NOT_TRANSCRIBED,state("complete"))
        assertEquals(RowState.WORKING,state("recording"))
        assertEquals(RowState.WORKING,state("transcribing"))
        assertEquals(RowState.WORKING,state("restoring"))
        assertEquals(RowState.INTERRUPTED,state("interrupted"))
        assertNull("synthetic is never listed",build(recs=listOf(rec("r","synthetic"))).singleOrNull())
    }
    @Test fun `a note shows its words whatever the recording status is`() {
        for(status in listOf("saved","complete","recording","transcribing","restoring","interrupted"))
            assertNull(status,build(listOf(note("n",recordingId="r")),listOf(rec("r",status))).single().state)
    }
    @Test fun `rows are newest first with ties broken by key`() {
        val rows=build(listOf(note("a",at=10),note("b",at=30)),listOf(rec("c",at=20),rec("d",at=20)))
        assertEquals(listOf("note:b","take:c","take:d","note:a"),rows.map {it.key})
    }

    // The folder level rules need real stores.
    private val context get()=RuntimeEnvironment.getApplication()
    private fun store():VoiceRecordingStore {
        val key=KeyGenerator.getInstance("AES").apply {init(256)}.generateKey()
        return VoiceRecordingStore(File(context.cacheDir,"ni-${UUID.randomUUID()}"),AesHistoryCipher {key})
    }
    @Test fun `ids lists folder names without decrypting and never reads another folder`() {
        val voices=store()
        try {
            voices.create("r1",16000);voices.create("r2",16000)
            File(voices.root,"r1/manifest").writeBytes(byteArrayOf(1,2,3)) // would fail to decrypt: ids must not care
            File(voices.root,"no-manifest").mkdirs()
            File(voices.root,"bad name!").apply {mkdirs();File(this,"manifest").writeBytes(byteArrayOf(0))}
            assertEquals(setOf("r1","r2"),voices.ids().toSet())
            // The private take cache, generated speech and voice jobs are sibling folders of voice-library, never inside the store root.
            val siblings=File(voices.root.parentFile,"generated-speech-${UUID.randomUUID()}").apply {mkdirs()}
            File(siblings,"manifest").writeBytes(byteArrayOf(0))
            assertFalse(voices.ids().contains(siblings.name))
            siblings.deleteRecursively()
        } finally {voices.root.deleteRecursively()}
    }
    @Test fun `the store the app reads is the voice-library folder`() {
        val voices=VoiceRecordingStore.get(context)
        assertEquals("voice-library",voices.root.name)
    }
    @Test fun `manifestStamp moves when the manifest is rewritten and is zero when it is missing`() {
        val voices=store()
        try {
            val first=voices.create("r1",16000);val before=voices.manifestStamp("r1")
            assertNotEquals(0L,before)
            Thread.sleep(20)
            voices.update(first.copy(status="interrupted",message="x"))
            assertNotEquals(before,voices.manifestStamp("r1"))
            assertEquals(0L,voices.manifestStamp("absent"))
        } finally {voices.root.deleteRecursively()}
    }
}

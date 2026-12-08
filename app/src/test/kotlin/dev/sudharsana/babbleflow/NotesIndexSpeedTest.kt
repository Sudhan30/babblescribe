package dev.sudharsana.babbleflow

import org.junit.Assert.*
import org.junit.Test

/** The join must stay cheap at the size the owner's phone is gated on (notes-list.md, Testing): 2,000 notes and 2,000 recordings. */
class NotesIndexSpeedTest {
    private val notes=List(2_000) {TranscriptEntry(id="note-$it",createdAt=1_000L+it,text="word $it",recordingId=if(it<1_000)"rec-$it" else null,pinned=it%50==0)}
    private val recordings=List(2_000) {VoiceRecording("rec-$it",500L+it,16000,status=if(it%3==0)"interrupted" else "saved")}
    private val byId=recordings.associateBy {it.id}
    private val meetings=(0 until 40).associate {"note-$it" to MeetingRecord("note-$it",MeetingStatus.READY)}

    private fun once():Pair<Long,Int> {
        val start=threadCpuNanos()   // CPU time of this thread: a wall clock also counts GC pauses and waits for a core on a shared runner
        val rows=NotesIndex.build(notes,recordings.map {it.id},{byId[it]},meetings)
        return (threadCpuNanos()-start)/1_000_000 to rows.size
    }

    @Test fun `2000 notes and 2000 recordings build in under 300 ms`() {
        // 1000 notes name a recording, 1000 notes have none, 1000 recordings are unnamed: 2000 note rows plus 1000 recording rows.
        repeat(3) {once()} // warm up the JIT, as the phone's runtime would after first use
        val times=List(7) {once()}
        val sorted=times.map {it.first}.sorted()
        println("NotesIndexSpeedTest: rows=${times.first().second} build ms per run=$sorted median=${sorted[3]} max=${sorted.last()}")
        assertEquals(3_000,times.first().second)
        assertTrue("median build ${sorted[3]} ms, gate 300 ms",sorted[3]<300)
    }
}

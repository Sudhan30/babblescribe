package dev.sudharsana.babbleflow

import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.UUID
import javax.crypto.KeyGenerator

/** The rebuild rules of notes-list.md, Part 2: debounce, pause while a take records, one decrypt per changed item. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class NotesIndexHolderTest {
    private val context get()=RuntimeEnvironment.getApplication()

    /** A fake over a real recording store, so audio writes behave as in a take. */
    private inner class Source(val voices:VoiceRecordingStore,var notes:List<TranscriptEntry> = emptyList()):NotesIndexSource {
        val reads=mutableListOf<String>()
        var live=""
        val bump=MutableSharedFlow<Long>(extraBufferCapacity=1024)
        var notesDelayMs=0L
        var notesThrow=false
        var beforeRepair:()->Unit={}
        var shared:Set<String> = emptySet()
        override suspend fun notes():List<TranscriptEntry> {
            if(notesThrow){notesThrow=false;error("history db unreadable")}
            if(notesDelayMs>0)delay(notesDelayMs)
            return notes
        }
        override fun recordingIds()=voices.ids()
        override fun stamp(id:String)=voices.manifestStamp(id)
        override fun read(id:String):VoiceRecording? {reads+=id;return runCatching {voices.get(id)}.getOrNull()}
        override fun repair(id:String):VoiceRecording? {beforeRepair();return NotesIndexSources.repairThroughModify(voices,id,::isLive)}
        override fun meetings()=emptyMap<String,MeetingRecord>()
        override fun liveIds()=if(live.isEmpty())emptySet() else setOf(live)
        override fun shareJobIds()=shared
        override val changes:Flow<Long> get()=bump
        override val recording=MutableStateFlow(false)
    }
    private fun voices():VoiceRecordingStore {
        val key=KeyGenerator.getInstance("AES").apply {init(256)}.generateKey()
        return VoiceRecordingStore(File(context.cacheDir,"nih-${UUID.randomUUID()}"),AesHistoryCipher {key})
    }
    private fun TestScope.holder(source:Source)=NotesIndexHolder(backgroundScope,source,500,StandardTestDispatcher(testScheduler)).also {it.start();runCurrent()}
    private fun finish(v:VoiceRecordingStore,id:String)=v.update(v.get(id).copy(status="saved"))

    @Test fun `it builds once on start`()=runTest {
        val v=voices()
        try {
            v.create("r1",16000).also {v.update(it.copy(status="saved"))}
            val h=holder(Source(v))
            assertEquals(1,h.builds);assertEquals(listOf("take:r1"),h.rows.value!!.map {it.key})
        } finally {v.root.deleteRecursively()}
    }
    @Test fun `a burst of changes makes one rebuild 500 ms after the last`()=runTest {
        val v=voices()
        try {
            val s=Source(v);val h=holder(s)
            repeat(10) {s.bump.tryEmit(it.toLong());advanceTimeBy(100);runCurrent()}
            assertEquals("still inside the debounce",1,h.builds)
            advanceTimeBy(401);runCurrent()
            assertEquals(2,h.builds)
        } finally {v.root.deleteRecursively()}
    }
    @Test fun `audio writes during a take cause no rebuild and no decrypt, and one rebuild runs at stop`()=runTest {
        val v=voices()
        try {
            val s=Source(v);v.create("old",16000).also {v.update(it.copy(status="saved"))}
            val h=holder(s);val buildsBefore=h.builds;val readsBefore=s.reads.size
            v.create("live",48000);s.live="live";s.recording.value=true;runCurrent()
            // The capture thread's 5 second writes: every one reports a change.
            repeat(100) {v.append("live",ByteArray(16)) ;s.bump.tryEmit(v.changes.value);advanceTimeBy(5_000);runCurrent()}
            assertEquals("no rebuild while recording",buildsBefore,h.builds)
            assertEquals("no manifest decrypted while recording",readsBefore,s.reads.size)
            s.recording.value=false;s.live="";v.update(v.get("live").copy(status="saved"));runCurrent()
            assertEquals("exactly one rebuild when the take stops",buildsBefore+1,h.builds)
            assertEquals(setOf("take:old","take:live"),h.rows.value!!.map {it.key}.toSet())
        } finally {v.root.deleteRecursively()}
    }
    @Test fun `freshRows returns null when no build ran because a take records, and rows after a real build`()=runTest {
        val v=voices()
        try {
            val s=Source(v);v.create("r1",16000).also {v.update(it.copy(status="saved"))}
            val h=holder(s)
            s.recording.value=true
            assertNull("a recording from any source makes refresh a no-op",h.freshRows())
            s.recording.value=false
            assertEquals(listOf("take:r1"),h.freshRows()!!.map {it.key})
        } finally {v.root.deleteRecursively()}
    }
    @Test fun `one changed manifest costs one decrypt and the others none`()=runTest {
        val v=voices()
        try {
            repeat(5) {v.create("r$it",16000).also {r->v.update(r.copy(status="saved"))}}
            val s=Source(v);val h=holder(s)
            assertEquals("first build reads each manifest once",5,s.reads.size)
            s.reads.clear()
            s.bump.tryEmit(1);advanceTimeBy(501);runCurrent()
            assertEquals("nothing changed, nothing decrypted",0,s.reads.size)
            Thread.sleep(20)
            v.update(v.get("r3").copy(status="interrupted"))
            s.bump.tryEmit(2);advanceTimeBy(501);runCurrent()
            assertEquals(listOf("r3"),s.reads)
            assertEquals(RowState.INTERRUPTED,h.rows.value!!.first {it.key=="take:r3"}.state)
        } finally {v.root.deleteRecursively()}
    }
    @Test fun `a take with a note is never decrypted`()=runTest {
        val v=voices()
        try {
            v.create("r1",16000).also {v.update(it.copy(status="saved"))};v.create("r2",16000).also {v.update(it.copy(status="saved"))}
            val s=Source(v,listOf(TranscriptEntry(id="n1",text="hello",recordingId="r1")));holder(s)
            assertEquals(listOf("r2"),s.reads)
        } finally {v.root.deleteRecursively()}
    }
    @Test fun `a take cut short with no live session is saved as interrupted and listed so`()=runTest {
        val v=voices()
        try {
            v.create("cut",16000) // status recording, nobody owns it
            val s=Source(v);val h=holder(s)
            assertEquals("interrupted",v.get("cut").status)
            assertEquals(RowState.INTERRUPTED,h.rows.value!!.single().state)
        } finally {v.root.deleteRecursively()}
    }
    @Test fun `the take in progress is not listed and is not repaired`()=runTest {
        val v=voices()
        try {
            v.create("live",16000)
            val s=Source(v).apply {live="live"};val h=holder(s)
            assertTrue(h.rows.value!!.isEmpty());assertEquals("recording",v.get("live").status);assertTrue(s.reads.isEmpty())
        } finally {v.root.deleteRecursively()}
    }
    @Test fun `the private take store root is never under the saved library root`() {
        val library=VoiceRecordingStore.get(context).root.canonicalFile
        repeat(3) {
            val privateRoot=privateTakeRoot(context).canonicalFile
            assertFalse("$privateRoot is under $library",privateRoot.path==library.path || privateRoot.path.startsWith(library.path+File.separator))
            assertFalse(library.path.startsWith(privateRoot.path+File.separator))
        }
    }
    @Test fun `repair after a delete writes nothing`()=runTest {
        val v=voices()
        try {
            v.create("cut",16000)
            val s=Source(v).apply {beforeRepair={v.delete("cut")}};val h=holder(s)
            assertFalse("a deleted take is not back on disk",v.exists("cut"))
            assertFalse(File(v.root,"cut").exists())
            assertTrue(h.rows.value!!.isEmpty())
        } finally {v.root.deleteRecursively()}
    }
    @Test fun `repair after an append keeps the new chunk`()=runTest {
        val v=voices()
        try {
            v.create("t",16000);v.append("t",ByteArray(16) {1})
            val s=Source(v).apply {beforeRepair={v.append("t",ByteArray(16) {2})}};holder(s)
            val after=v.get("t")
            assertEquals(2,after.chunks);assertEquals("interrupted",after.status)
            v.append("t",ByteArray(16) {3})
            assertEquals("audio-1 still holds the second chunk",2.toByte(),v.read("t","audio-1")[0])
        } finally {v.root.deleteRecursively()}
    }
    @Test fun `steady changes during a slow rebuild still publish`()=runTest {
        val v=voices()
        try {
            v.create("a",16000).also {v.update(it.copy(status="saved"))}
            val s=Source(v);val h=holder(s);assertEquals(1,h.builds)
            s.notesDelayMs=2_000
            Thread.sleep(20);v.update(v.get("a").copy(status="interrupted"))
            repeat(60) {s.bump.tryEmit(it.toLong());advanceTimeBy(1_000);runCurrent()}
            assertTrue("rebuilds were published during the changes, builds=${h.builds}",h.builds>1)
            assertEquals(RowState.INTERRUPTED,h.rows.value!!.single().state)
        } finally {v.root.deleteRecursively()}
    }
    @Test fun `a store error is contained, the rows are kept and the next stop rebuilds`()=runTest {
        val v=voices()
        try {
            val errors=mutableListOf<Throwable>()
            val scope=CoroutineScope(backgroundScope.coroutineContext+SupervisorJob()+CoroutineExceptionHandler {_,e->errors+=e})
            v.create("a",16000).also {v.update(it.copy(status="saved"))}
            val s=Source(v).apply {notesThrow=true}
            val h=NotesIndexHolder(scope,s,500,StandardTestDispatcher(testScheduler)).also {it.start();runCurrent()}
            assertTrue("no error escaped",errors.isEmpty())
            assertNotNull(h.error.value);assertNull(h.rows.value);assertEquals(0,h.builds)
            s.recording.value=true;runCurrent();s.recording.value=false;runCurrent()
            assertEquals("the stop still rebuilt",1,h.builds);assertNull(h.error.value)
            assertEquals(listOf("take:a"),h.rows.value!!.map {it.key})
        } finally {v.root.deleteRecursively()}
    }
    @Test fun `a failed rebuild keeps the last rows`()=runTest {
        val v=voices()
        try {
            v.create("a",16000).also {v.update(it.copy(status="saved"))}
            val s=Source(v);val h=holder(s)
            s.notesThrow=true;s.bump.tryEmit(1);advanceTimeBy(501);runCurrent()
            assertNotNull(h.error.value);assertEquals(listOf("take:a"),h.rows.value!!.map {it.key})
        } finally {v.root.deleteRecursively()}
    }
    @Test fun `a rebuild queued behind another skips itself when a take began meanwhile`()=runTest {
        val v=voices()
        try {
            val s=Source(v);val h=holder(s);val before=h.builds
            s.notesDelayMs=1_000
            val first=backgroundScope.launch {h.refresh()};runCurrent()
            val second=backgroundScope.launch {h.refresh()};runCurrent()
            s.recording.value=true;advanceTimeBy(1_500);runCurrent()
            assertTrue(first.isCompleted&&second.isCompleted)
            assertEquals("only the rebuild that was already running finished",before+1,h.builds)
        } finally {v.root.deleteRecursively()}
    }
    @Test fun `a rebuild that starts after a take began does nothing`()=runTest {
        val v=voices()
        try {
            val s=Source(v);val h=holder(s);val before=h.builds
            s.recording.value=true;runCurrent();h.refresh()
            assertEquals(before,h.builds)
        } finally {v.root.deleteRecursively()}
    }
    @Test fun `the store change counters are events and replay nothing`()=runTest {
        val a=MutableStateFlow(5L);val b=MutableStateFlow(9L);val seen=mutableListOf<Long>()
        val job=backgroundScope.launch {NotesIndexSources.changesOnly(a,b).collect {seen+=it}}
        runCurrent();assertTrue("replayed $seen",seen.isEmpty())
        a.value=6;runCurrent();assertEquals(listOf(6L),seen);job.cancel()
    }
    // The two proofs below run another thread's write from inside live(), which the repair calls between its read and its write.
    @Test fun `repairThroughModify holds the lock from read to write against a delete`() {
        val v=voices()
        try {
            v.create("cut",16000)
            var t:Thread?=null
            val r=NotesIndexSources.repairThroughModify(v,"cut") {_->
                if(t==null) {t=Thread {v.delete("cut")}.also {it.start()};t!!.join(300)}
                false
            }
            t!!.join(5_000)
            println("AUDIT atomic delete: returned=${r?.status} exists=${v.exists("cut")} dir=${File(v.root,"cut").exists()}")
            assertFalse("the delete ran after the write, so the take is gone",File(v.root,"cut").exists())
        } finally {v.root.deleteRecursively()}
    }
    /** An append from another thread while the repair is between its read and its write must not be rolled back. */
    @Test fun `repairThroughModify holds the lock from read to write against an append`() {
        val v=voices()
        try {
            v.create("t",16000);v.append("t",ByteArray(16){1})
            var t:Thread?=null
            NotesIndexSources.repairThroughModify(v,"t") {_->
                if(t==null) {t=Thread {v.append("t",ByteArray(16){2})}.also {it.start()};t!!.join(300)}
                false
            }
            t!!.join(5_000)
            val after=v.get("t")
            println("AUDIT atomic append: chunks=${after.chunks} status=${after.status}")
            assertEquals(2,after.chunks)
        } finally {v.root.deleteRecursively()}
    }
    @Test fun `modifyIf writes nothing and signals nothing when the change declines`() {
        val v=voices()
        try {
            v.create("t",16000).also {v.update(it.copy(status="saved"))}
            val stamp=v.manifestStamp("t");val signals=v.changes.value
            Thread.sleep(20)
            assertNull(v.modifyIf("t") {null})
            assertEquals(stamp,v.manifestStamp("t"));assertEquals(signals,v.changes.value)
            assertEquals("interrupted",v.modifyIf("t") {it.copy(status="interrupted")}!!.status)
            assertEquals(signals+1,v.changes.value)
            assertNull("a deleted take",runCatching {v.delete("t");v.modifyIf("t") {it}}.getOrNull())
        } finally {v.root.deleteRecursively()}
    }
    @Test fun `a take that went live before the repair is neither rewritten nor listed`()=runTest {
        val v=voices()
        try {
            v.create("cut",16000)
            val s=Source(v).apply {beforeRepair={live="cut"}}
            val h=holder(s)
            assertEquals("recording",v.get("cut").status)
            assertTrue(h.rows.value!!.isEmpty())
        } finally {v.root.deleteRecursively()}
    }

    @Test fun `a recording that only a shared file's job names has no audio row, and one a note names keeps its note`()=runTest {
        val v=voices()
        try {
            listOf("job-only","has-note","plain").forEach {id->v.create(id,16000).also {v.update(it.copy(status="saved"))}}
            val s=Source(v,notes=listOf(TranscriptEntry(id="has-note",text="words",recordingId="has-note")))
            s.shared=setOf("job-only","has-note")
            val h=holder(s)
            val keys=h.rows.value!!.map {it.key}
            assertFalse("no Try again row for a shared file's audio: $keys",keys.any {it.contains("job-only")})
            assertTrue(keys.any {it.contains("plain")});assertTrue("the note stays",keys.any {it.contains("has-note")})
        } finally {v.root.deleteRecursively()}
    }
}

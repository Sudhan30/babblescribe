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
import java.io.StringWriter
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import javax.crypto.KeyGenerator

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class TranscriptHistoryTest {
    private val ProgressSaveRefused=TranscriptRepository.ProgressSave.REFUSED
    private val app get()=RuntimeEnvironment.getApplication()
    private val key=KeyGenerator.getInstance("AES").apply {init(256)}.generateKey()
    @Before fun reset() {app.appPrefs().edit().clear().commit()}
    private fun db(name:String="history-test-${UUID.randomUUID()}.db")=TranscriptDatabase(app,name)
    private fun repo()=TranscriptRepository(app,TranscriptStore(db(),AesHistoryCipher {key}))
    @Test fun `English and Tamil words retain combining marks and ignore punctuation and emoji`() {
        assertEquals(4,TranscriptWords.count("Hello world. வணக்கம் உலகம்!"))
        assertEquals(0,TranscriptWords.count("… ! 🪷"))
        assertEquals(2,TranscriptWords.count("don't stop"))
        assertEquals(setOf("en","ta"),TranscriptWords.languages("Hello வணக்கம்","en"))
        assertEquals(setOf("latin"),TranscriptWords.languages("Bonjour"))
        assertFalse(TranscriptWords.languages("Bonjour").contains("en"))
    }
    @Test fun `history survives database reopen and stores no plaintext transcript or title`() {
        val helper=db();val file=app.getDatabasePath(helper.databaseName)
        val cipher=AesHistoryCipher {key};val store=TranscriptStore(helper,cipher)
        val entry=TranscriptEntry(text="private voice note வணக்கம்",title="personal-only-title",provider="My GPU")
        store.put(entry);assertEquals(listOf(entry),store.all());helper.close()
        val bytes=file.readBytes().toString(Charsets.ISO_8859_1)
        assertFalse(bytes.contains("private voice note"));assertFalse(bytes.contains("personal-only-title"))
        val reopened=db(helper.databaseName);assertEquals(listOf(entry),TranscriptStore(reopened,cipher).all());reopened.close()
    }
    @Test fun `the two Stop times round trip through the encrypted store and an older entry reads null`() {
        val helper=db();val store=TranscriptStore(helper,AesHistoryCipher {key})
        val timed=TranscriptEntry(text="measured words",stopToSpeechMs=1_200,stopToPolishedMs=4_800)
        val older=TranscriptEntry(text="older words")
        store.put(timed);store.put(older)
        val back=store.all().associateBy {it.id}
        assertEquals(1_200L,back.getValue(timed.id).stopToSpeechMs);assertEquals(4_800L,back.getValue(timed.id).stopToPolishedMs)
        assertNull(back.getValue(older.id).stopToSpeechMs);assertNull(back.getValue(older.id).stopToPolishedMs)
        // An entry written before these fields existed (no keys in the payload) reads as null, and an absurd value is dropped.
        val bare=timed.json();assertNull(TranscriptEntry.fromJson(bare).stopToSpeechMs)
        assertNull(TranscriptEntry.fromJson(timed.json(withTimings=true).put("stop_to_speech_ms",-5).put("stop_to_polished_ms",99_999_999_999L)).let {it.stopToSpeechMs ?: it.stopToPolishedMs})
    }
    @Test fun `export and the default json never hold the Stop times, and without insights clears them`() {
        val timed=TranscriptEntry(text="measured words",stopToSpeechMs=1_200,stopToPolishedMs=4_800)
        assertFalse(timed.json().has("stop_to_speech_ms"));assertFalse(timed.json().has("stop_to_polished_ms"))
        assertTrue(timed.json(withTimings=true).has("stop_to_speech_ms"))
        val out=StringWriter();HistoryExport.write(listOf(timed),out);assertFalse(out.toString().contains("stop_to"))
        assertNull(timed.withoutInsights().stopToSpeechMs);assertNull(timed.withoutInsights().stopToPolishedMs)
        // A copy that lost them is filled from the other copy, never the reverse.
        assertEquals(1_200L,TranscriptEntry(text="x").withMissingInsights(timed).stopToSpeechMs)
        assertEquals(7L,timed.copy(stopToSpeechMs=7).withMissingInsights(timed.copy(stopToSpeechMs=1)).stopToSpeechMs)
    }
    @Test fun `the Stop times are kept across note versions the way recognitionMs is`() {
        val timed=TranscriptEntry(id="note-1",text="measured words",stopToSpeechMs=1_200,stopToPolishedMs=4_800)
        val v=timed.asVersion("11111111-1111-4111-8111-111111111111",VersionKind.TRANSCRIPTION,1L,baseline=true)
        assertEquals(1_200L,v.speech!!.stopToSpeechMs);assertEquals(4_800L,v.polish!!.stopToPolishedMs)
        val stored=VersionValidator.payload("note-1",v.id,v.json(withTimings=true))!!
        assertEquals(1_200L,stored.speech!!.stopToSpeechMs);assertEquals(4_800L,stored.polish!!.stopToPolishedMs)
        val back=TranscriptEntry(id="note-1",text="other").withVersion(stored)
        assertEquals(1_200L,back.stopToSpeechMs);assertEquals(4_800L,back.stopToPolishedMs)
        // The plain json (what a backup writes) leaves them out, and reading it gives null.
        val plain=VersionValidator.payload("note-1",v.id,v.json())!!
        assertNull(plain.speech!!.stopToSpeechMs);assertNull(plain.polish!!.stopToPolishedMs)
    }
    @Test fun `encryption rejects changed ciphertext and metadata binding`() {
        val cipher=AesHistoryCipher {key};val data="private words".toByteArray();val aad="id:date".toByteArray()
        val encrypted=cipher.encrypt(data,aad)
        assertArrayEquals(data,cipher.decrypt(encrypted,aad))
        assertThrows(Exception::class.java) {cipher.decrypt(encrypted,"different-id:date".toByteArray())}
        encrypted[encrypted.lastIndex]=(encrypted.last().toInt() xor 1).toByte()
        assertThrows(Exception::class.java) {cipher.decrypt(encrypted,aad)}
    }
    @Test fun `edited title text and pin persist without inflating original word statistics`()=runBlocking {
        val repo=repo();val entry=TranscriptEntry(text="Hello உலகம்",durationMs=2000,languages=setOf("en","ta"))
        assertTrue(repo.save(entry,repo.policy()))
        repo.update(entry.id,"A much longer corrected text with several more words","A thought",true)
        val edited=repo.entries().single()
        assertEquals("Hello உலகம்",edited.original);assertEquals(2,edited.words);assertEquals("A thought",edited.displayTitle);assertTrue(edited.pinned)
        assertEquals(2,WeeklyScorecard.calculate(repo.entries()).words)
        assertTrue(repo.delete(entry.id));assertTrue(repo.entries().isEmpty())
    }
    @Test fun `private sessions disabled history and clear operations prevent late automatic saves`()=runBlocking {
        val repo=repo();val entry=TranscriptEntry(text="Some words")
        assertFalse(repo.save(entry,repo.policy(privateSession=true)))
        val original=repo.policy();app.appPrefs().edit().putBoolean("save_history",false).commit()
        assertFalse(repo.save(entry,original))
        val disabled=repo.policy();app.appPrefs().edit().putBoolean("save_history",true).commit()
        assertFalse(repo.save(entry,disabled))
        val beforeClear=repo.policy();repo.clear()
        assertFalse(repo.save(entry,beforeClear));assertTrue(repo.entries().isEmpty())
        assertTrue(repo.save(entry,repo.policy()));assertEquals(1,repo.entries().size)
    }
    /** A cipher that, once armed, parks every decrypt on a latch. A repository read of one note then holds the repository lock for as long as the test wants. */
    private class ParkingCipher(private val inner:HistoryCipher):HistoryCipher {
        @Volatile var armed=false
        val inside=java.util.concurrent.CountDownLatch(1)
        val release=java.util.concurrent.CountDownLatch(1)
        override fun encrypt(bytes:ByteArray,aad:ByteArray)=inner.encrypt(bytes,aad)
        override fun decrypt(bytes:ByteArray,aad:ByteArray):ByteArray {
            if(armed) {inside.countDown();check(release.await(30,java.util.concurrent.TimeUnit.SECONDS)) {"the test never released the lock holder"}}
            return inner.decrypt(bytes,aad)
        }
    }
    private fun parkingRepo():Pair<TranscriptRepository,ParkingCipher> {
        val cipher=ParkingCipher(AesHistoryCipher {key})
        return TranscriptRepository(app,TranscriptStore(db(),cipher)) to cipher
    }
    /** Starts a read of [id] that holds the repository lock until [ParkingCipher.release]. Returns once the lock is held. */
    private fun holdLock(repo:TranscriptRepository,cipher:ParkingCipher,id:String):Thread {
        cipher.armed=true
        val holder=Thread {runBlocking {repo.entry(id)}}.apply {isDaemon=true;start()}
        assertTrue("the slow read never started",cipher.inside.await(30,java.util.concurrent.TimeUnit.SECONDS))
        return holder
    }
    @Test fun `reading the history policy returns while another thread holds the repository lock in a slow operation`() {
        val (repo,cipher)=parkingRepo();val note=TranscriptEntry(text="slow to read")
        assertTrue(runBlocking {repo.save(note,repo.policy())})
        val holder=holdLock(repo,cipher,note.id)
        try {
            val read=java.util.concurrent.CompletableFuture.supplyAsync {repo.policy()}
            val policy=try {read.get(5,java.util.concurrent.TimeUnit.SECONDS)} catch(e:java.util.concurrent.TimeoutException) {null}
            assertNotNull("policy() waited behind the repository lock",policy)
            assertTrue(policy!!.enabled);assertEquals(0L,policy.epoch)
            assertFalse(repo.policy(privateSession=true).enabled)
            assertTrue("the slow operation must still be running",holder.isAlive)
        } finally {cipher.release.countDown();holder.join(30_000)}
    }
    /** True once a thread running [TranscriptRepository.clear] is BLOCKED on a monitor owned by a thread that is parked inside [ParkingCipher.decrypt]. */
    private fun clearIsQueuedBehindTheParkedRead():Boolean {
        val infos=java.lang.management.ManagementFactory.getThreadMXBean().dumpAllThreads(false,false)
        val parked=infos.filter {i->i.stackTrace.any {it.className.endsWith("ParkingCipher") && it.methodName=="decrypt"}}.map {it.threadId}.toSet()
        return infos.any {i->i.threadState==Thread.State.BLOCKED && i.lockOwnerId in parked && i.stackTrace.any {it.className.contains("TranscriptRepository\$clear")}}
    }
    /**
     * The main claim and the lock order: while a clear is queued behind a slow read (it waits for the repository lock), policy() still returns at once with the old epoch,
     * because clear() takes the repository lock first and the clearing monitor second. Taken the other way round, or with policy() back on the repository lock, a record tap
     * would wait behind the slow read, and a policy() call made under the repository lock could deadlock against a clear.
     */
    @Test fun `policy returns the old epoch while a clear is queued behind a slow read, and the new epoch after it ran`() {
        val (repo,cipher)=parkingRepo();val note=TranscriptEntry(text="slow to read")
        assertTrue(runBlocking {repo.save(note,repo.policy())})
        val before=repo.policy().epoch
        val holder=holdLock(repo,cipher,note.id)
        val clearing=Thread {runBlocking {repo.clear()}}.apply {isDaemon=true;start()}
        try {
            val deadline=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(30)
            while(!clearIsQueuedBehindTheParkedRead()) {
                assertTrue("clear never queued behind the repository lock held by the slow read",System.nanoTime()<deadline)
                java.util.concurrent.locks.LockSupport.parkNanos(1_000_000)
            }
            val started=java.util.concurrent.CountDownLatch(1)
            val read=java.util.concurrent.CompletableFuture.supplyAsync {started.countDown();repo.policy()}
            assertTrue("the policy read never started",started.await(30,java.util.concurrent.TimeUnit.SECONDS))
            val policy=try {read.get(5,java.util.concurrent.TimeUnit.SECONDS)} catch(e:java.util.concurrent.TimeoutException) {null}
            assertNotNull("policy() waited behind a queued clear or the repository lock",policy)
            assertEquals(before,policy!!.epoch)
            assertTrue("the clear must still be queued",clearIsQueuedBehindTheParkedRead())
            cipher.release.countDown();holder.join(30_000);clearing.join(30_000)
            assertFalse("clear never finished",clearing.isAlive)
            assertEquals(before+1,repo.policy().epoch)
        } finally {cipher.release.countDown();holder.join(30_000);clearing.join(30_000)}
    }
    // Pins the second check in save and saveProgress (the epoch under the lock). It passes with or without the second monitor: it does not guard policy().
    @Test fun `a policy read before Clear history is still refused after it`()=runBlocking {
        val repo=repo();val first=TranscriptEntry(text="already saved");val late=TranscriptEntry(text="a late save")
        assertTrue(repo.save(first,repo.policy()))
        val before=repo.policy()
        repo.clear()
        assertTrue(repo.policy().epoch>before.epoch)
        assertFalse(repo.save(late,before));assertTrue(repo.entries().isEmpty())
        assertEquals(ProgressSaveRefused,repo.saveProgress(late,before,null))
        assertTrue(repo.entries().isEmpty())
        assertTrue(repo.save(late,repo.policy()))
    }
    /**
     * policy() skips the repository lock but still waits for Clear history itself, so a meeting that starts during a clear gets the new epoch only after
     * every clear listener (the meeting wipe among them) has run, and its row then survives.
     */
    @Test fun `a policy read during Clear history waits for the clear and then a meeting row survives`() {
        val repo=repo();val meetings=MeetingStore(MeetingDatabase(app,"hist-m-${UUID.randomUUID()}.db"),AesHistoryCipher {key})
        val inside=java.util.concurrent.CountDownLatch(1);val release=java.util.concurrent.CountDownLatch(1)
        repo.addClearListener {inside.countDown();check(release.await(30,java.util.concurrent.TimeUnit.SECONDS)) {"the test never released the clear"}}
        repo.addClearListener {meetings.wipe()}
        val before=repo.policy().epoch
        val clearing=Thread {runBlocking {repo.clear()}}.apply {isDaemon=true;start()}
        try {
            assertTrue("clear never reached its listeners",inside.await(30,java.util.concurrent.TimeUnit.SECONDS))
            val started=java.util.concurrent.CountDownLatch(1)
            val read=java.util.concurrent.CompletableFuture.supplyAsync {started.countDown();repo.policy()}
            assertTrue("the policy read never started",started.await(30,java.util.concurrent.TimeUnit.SECONDS))
            // the window below starts only after the read has begun, so it measures whether policy() blocks and not whether the thread was slow to start
            try {read.get(1,java.util.concurrent.TimeUnit.SECONDS);fail("policy() returned while Clear history was still running")} catch(e:java.util.concurrent.TimeoutException) {}
            assertFalse(read.isDone)
            release.countDown();clearing.join(30_000)
            val policy=read.get(30,java.util.concurrent.TimeUnit.SECONDS)
            assertEquals(before+1,policy.epoch)
            assertEquals(MeetingWrite.Saved,meetings.putMeeting(MeetingRecord("m1",MeetingStatus.RECORDING,1L,emptyList()),policy.epoch))
        } finally {release.countDown();clearing.join(30_000)}
        assertNotNull(meetings.getMeeting("m1",repo.policy().epoch))
    }
    /** A listener that reads the policy on the clearing thread must not deadlock on the clear's own monitor. */
    @Test fun `a clear listener can read the history policy`() {
        val repo=repo();val seen=java.util.concurrent.atomic.AtomicLong(-1)
        repo.addClearListener {seen.set(repo.policy().epoch)}
        val before=repo.policy().epoch
        val clearing=Thread {runBlocking {repo.clear()}}.apply {isDaemon=true;start()}
        clearing.join(30_000);assertFalse("clear deadlocked on its own listener",clearing.isAlive)
        assertEquals(before+1,seen.get())
    }
    // Pins the second check in save and saveProgress (the setting under the lock). It passes with or without the second monitor: it does not guard policy().
    @Test fun `a policy read while history was on is refused after history is turned off`()=runBlocking {
        val repo=repo();val entry=TranscriptEntry(text="Some words")
        val on=repo.policy();assertTrue(on.enabled)
        app.appPrefs().edit().putBoolean("save_history",false).commit()
        assertFalse(repo.save(entry,on));assertEquals(ProgressSaveRefused,repo.saveProgress(entry,on,null))
        assertTrue(repo.entries().isEmpty())
        app.appPrefs().edit().putBoolean("save_history",true).commit()
        assertTrue(repo.save(entry,repo.policy()))
        app.appPrefs().edit().putBoolean("save_history",false).commit()
        assertFalse(repo.save(entry.copy(text="Other words"),on));assertEquals("Some words",repo.entries().single().text)
    }
    @Test fun `cancelled saves cannot leave retained rows and repeated session IDs do not duplicate notes`()=runBlocking {
        val repo=repo();val entry=TranscriptEntry(text="Captured words")
        var checks=0
        assertFalse(repo.save(entry,repo.policy()) {checks++==0});assertTrue(repo.entries().isEmpty())
        assertTrue(repo.save(entry,repo.policy()));assertTrue(repo.save(entry,repo.policy()))
        assertEquals(1,repo.entries().size)
    }
    @Test fun `weekly scorecard handles local Monday boundaries future timestamps and mixed language sessions`() {
        val zone=ZoneId.of("America/Los_Angeles");val monday=LocalDate.parse("2026-03-09")
        val now=monday.atTime(12,0).atZone(zone).toInstant()
        fun note(day:LocalDate,hour:Int=8)=TranscriptEntry(text="Two words",createdAt=day.atTime(hour,0).atZone(zone).toInstant().toEpochMilli(),durationMs=5000,languages=setOf("en","ta"))
        val entries=listOf(note(monday.minusDays(2)),note(monday.minusDays(1)),note(monday),note(monday,23),note(monday.plusDays(1)))
        val score=WeeklyScorecard.calculate(entries,now,zone)
        assertEquals(2,score.words);assertEquals(1,score.sessions);assertEquals(5000,score.durationMs)
        assertEquals(listOf(2,0,0,0,0,0,0),score.dailyWords)
        assertEquals(mapOf("en" to 1,"ta" to 1),score.languages);assertEquals(3,score.streak)
    }
    @Test fun `exports preserve original and edited text without provider credentials`() {
        val note=TranscriptEntry(text="A corrected sentence",original="a corrected sentence",languages=setOf("en"),provider="My server")
        val writer=StringWriter();HistoryExport.write(listOf(note),writer)
        val json=JSONObject(writer.toString());val saved=json.getJSONArray("transcripts").getJSONObject(0)
        assertEquals(note.text,saved.getString("text"));assertEquals(note.original,saved.getString("original"))
        assertFalse(saved.has("api_key"));assertFalse(saved.has("base_url"))
    }
    @Test fun `notesNaming lists the notes that name one recording`() {
        val repo=repo()
        runBlocking {
            repo.save(TranscriptEntry(id="n1",text="one",recordingId="rec"),repo.policy())
            repo.save(TranscriptEntry(id="n2",text="two",recordingId="rec"),repo.policy())
            repo.save(TranscriptEntry(id="n3",text="three",recordingId="other"),repo.policy())
            repo.save(TranscriptEntry(id="n4",text="four"),repo.policy())
            assertEquals(setOf("n1","n2"),repo.notesNaming("rec").toSet())
            assertEquals(listOf("n3"),repo.notesNaming("other"))
            assertTrue(repo.notesNaming("none").isEmpty())
            repo.delete("n1")
            assertEquals(listOf("n2"),repo.notesNaming("rec"))
        }
    }
}

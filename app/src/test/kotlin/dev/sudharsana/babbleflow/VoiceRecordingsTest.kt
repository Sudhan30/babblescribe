package dev.sudharsana.babbleflow

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.KeyGenerator

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class VoiceRecordingsTest {
    private val context get()=RuntimeEnvironment.getApplication()
    private fun store():VoiceRecordingStore {
        val key=KeyGenerator.getInstance("AES").apply {init(256)}.generateKey()
        return VoiceRecordingStore(File(context.cacheDir,"test-voices-${UUID.randomUUID()}"),AesHistoryCipher {key})
    }
    private fun pcm(seconds:Int=5,rate:Int=48000)=ByteArray(seconds*rate*2) {if(it%2==0)0x34 else 0x12}

    @Test fun `one hour of synthetic capture persists without one-hour in-memory audio`() {
        val store=store();val segment=pcm();store.create("one-hour",48000)
        try {
            repeat(720) {store.append("one-hour",segment)}
            val record=store.get("one-hour")
            assertEquals(3_600_000,record.durationMs);assertEquals(720,record.chunks)
            assertEquals(345_600_000,record.frames*2)
            assertTrue(File(store.root,"one-hour").listFiles()!!.all {it.length()<=segment.size+28})
            assertArrayEquals(segment,store.read("one-hour","audio-719"))
            assertFalse(File(store.root,"one-hour/manifest").readText(Charsets.ISO_8859_1).contains("sample_rate"))
        } finally {store.root.deleteRecursively()}
    }
    @Test fun `original high quality audio survives while ASR chunks remain bounded past two minutes`() {
        val store=store();store.create("long-take",48000);val bytes=pcm()
        try {
            repeat(30) {store.append("long-take",bytes)}
            val record=store.get("long-take")
            var chunks=0;var largest=0
            for(chunk in store.speechChunks(record)) {chunks++;largest=maxOf(largest,chunk.size)}
            assertEquals(5,chunks);assertEquals(31*16000*2,largest)
            assertArrayEquals(bytes,store.read(record.id,"audio-0"))
            assertEquals(150_000,record.durationMs)
        } finally {store.root.deleteRecursively()}
    }
    @Test fun `tampered or substituted audio segments fail authentication`() {
        val store=store();store.create("first",48000);store.create("second",48000)
        store.append("first",pcm());store.append("second",pcm())
        try {
            val first=File(store.root,"first/audio-0");val second=File(store.root,"second/audio-0")
            second.writeBytes(first.readBytes())
            assertThrows(Exception::class.java) {store.read("second","audio-0")}
            val changed=first.readBytes();changed[20]=(changed[20].toInt() xor 1).toByte();first.writeBytes(changed)
            assertThrows(Exception::class.java) {store.read("first","audio-0")}
        } finally {store.root.deleteRecursively()}
    }
    @Test fun `transcript parts retain original word counts after rewriting`() {
        val store=store();store.create("text",48000);store.append("text",pcm())
        try {
            store.text("text",0,StudioText("Hello வணக்கம்"))
            store.text("text",0,StudioText("Hello வணக்கம்","A substantially longer rewritten note"))
            assertEquals(2,store.get("text").originalWords)
            val out=ByteArrayOutputStream();store.exportText("text",out)
            assertEquals("A substantially longer rewritten note",out.toString())
            assertEquals("Hello வணக்கம்",store.text("text",0).original)
        } finally {store.root.deleteRecursively()}
    }
    @Test fun `encrypted streaming archive restores audio with a different device key and rejects truncation`() {
        val source=store();val destination=store();source.create("portable",48000);source.append("portable",pcm())
        source.update(source.get("portable").copy(status="saved",serverUrl="https://old-server.example/v1"));source.text("portable",0,StudioText("Private Tamil தமிழ்"))
        val recovery=BackupRecoveryKey.generate();val bytes=ByteArrayOutputStream()
        try {
            VoiceArchive.export(source,bytes,recovery)
            val archive=bytes.toByteArray()
            assertFalse(archive.toString(Charsets.ISO_8859_1).contains("Private Tamil"))
            assertEquals(1,VoiceArchive.restore(destination,ByteArrayInputStream(archive),recovery))
            assertArrayEquals(pcm(),destination.read("portable","audio-0"))
            // Another server's recording stays marked as that server's after a restore, so a sync to a different one leaves it on the phone.
            assertEquals("https://old-server.example/v1",destination.get("portable").serverUrl)
            assertEquals("Private Tamil தமிழ்",destination.text("portable",0).original)
            assertEquals(0,VoiceArchive.restore(destination,ByteArrayInputStream(archive),recovery))
            val empty=store()
            try {
                assertThrows(Exception::class.java) {VoiceArchive.restore(empty,ByteArrayInputStream(archive.copyOf(archive.size/2)),recovery)}
                assertTrue(empty.entries().isEmpty())
                assertThrows(Exception::class.java) {VoiceArchive.restore(empty,ByteArrayInputStream(archive),BackupRecoveryKey.generate())}
                assertTrue(empty.entries().isEmpty())
            } finally {empty.root.deleteRecursively()}
        } finally {source.root.deleteRecursively();destination.root.deleteRecursively()}
    }
    @Test fun `WAV export preserves exact frame count and bounded reference selection`() {
        val store=store();store.create("wav",48000);store.append("wav",pcm())
        try {
            val out=ByteArrayOutputStream();store.exportWav("wav",out,1000,4000)
            val result=out.toByteArray()
            assertEquals(48000*2*3+44,result.size)
            assertEquals("RIFF",String(result.copyOfRange(0,4)))
            assertEquals(48000,java.nio.ByteBuffer.wrap(result,24,4).order(java.nio.ByteOrder.LITTLE_ENDIAN).int)
            assertTrue(voiceCandidates(store,store.get("wav")).isNotEmpty())
        } finally {store.root.deleteRecursively()}
    }
    @Test fun `overlap removal preserves Tamil script and does not remove isolated repeated words`() {
        assertEquals("நண்பரே",removeSpeechOverlap("வணக்கம் தமிழ் உலகம்","தமிழ் உலகம் நண்பரே"))
        assertEquals("yes yes",removeSpeechOverlap("yes","yes yes"))
        assertEquals("new words",removeSpeechOverlap("previous speech","new words"))
    }
    @Test fun `rewriting rejects changed numbers and lost Tamil script but permits tone changes`() {
        TranscriptRewrite.validate("Meeting at 10","Could we meet at 10, please?")
        assertThrows(IllegalArgumentException::class.java) {TranscriptRewrite.validate("Meeting at 10","Meeting at 11")}
        assertThrows(IllegalArgumentException::class.java) {TranscriptRewrite.validate("வணக்கம்","Hello")}
        assertTrue(TranscriptRewrite.prompt("casual").contains("casual"))
        assertTrue(TranscriptRewrite.prompt("formal").contains("formal"))
    }
    @Test fun `the manifest round trips with and without a language, and a recording with none is the file it always was`() {
        val plain=VoiceRecording("a",1L,16000)
        assertFalse(plain.json().has("language"));assertEquals("",VoiceRecording.parse(plain.json()).language)
        val tagged=plain.copy(language="ta")
        assertEquals("ta",tagged.json().getString("language"));assertEquals(tagged,VoiceRecording.parse(tagged.json()))
        // An old manifest has no such key and still parses.
        assertEquals("",VoiceRecording.parse(org.json.JSONObject(plain.json().toString())).language)
        // The paired server never gets it in this version.
        assertFalse(tagged.syncJson().has("language"));assertEquals(plain.json().toString(),plain.syncJson().toString())
    }
    @Test fun `setLanguage concurrent with append loses neither the audio nor the language`() {
        val store=store();store.create("race",16000)
        try {
            val audio=ByteArray(3200) {1}
            val writer=Thread {repeat(200) {store.append("race",audio)}}
            val setter=Thread {repeat(200) {i->store.setLanguage("race",if(i%2==0)"ta" else "en")};store.setLanguage("race","ta")}
            writer.start();setter.start();writer.join();setter.join()
            val record=store.get("race")
            assertEquals(200,record.chunks);assertEquals(200L*1600,record.frames);assertEquals("ta",record.language)
            assertEquals(200,File(store.root,"race").listFiles()!!.count {it.name.startsWith("audio-") && !it.name.endsWith(".tmp")})
        } finally {store.root.deleteRecursively()}
    }
    @Test fun `a write from a stale copy keeps the language when it goes through modify`() {
        val store=store();store.create("stale",16000)
        try {
            val stale=store.get("stale")
            store.setLanguage("stale","ta")
            // The old pattern, read then write in two lock holds, loses the language; modify does not.
            store.modify("stale") {it.copy(status="saved",message="done")}
            assertEquals("ta",store.get("stale").language);assertEquals("saved",store.get("stale").status)
            store.update(stale);assertEquals("",store.get("stale").language)
            store.setLanguage("stale","ta")
            val writer=Thread {repeat(100) {store.modify("stale") {it.copy(syncedChunks=0,message="m")}}}
            writer.start();repeat(100) {store.setLanguage("stale",if(it%2==0)"en" else "ta")};store.setLanguage("stale","ta");writer.join()
            assertEquals("ta",store.get("stale").language)
        } finally {store.root.deleteRecursively()}
    }
    @Test fun `setLanguage on a recording that is not there fails without creating one`() {
        val store=store()
        try {
            assertThrows(Exception::class.java) {store.setLanguage("missing","ta")}
            assertFalse(store.exists("missing"))
        } finally {store.root.deleteRecursively()}
    }
    @Test fun `clearAll removes every recording folder and nothing outside its root`() {
        val store=store();val outside=File(store.root.parentFile,"outside-${UUID.randomUUID()}").apply {mkdirs();File(this,"keep").writeText("keep")}
        try {
            store.create("one",48000);store.append("one",pcm(1));store.create("two",48000)
            val before=store.changes.value
            store.clearAll()
            assertTrue(store.entries().isEmpty());assertTrue(store.root.listFiles().orEmpty().isEmpty())
            assertEquals(before+1,store.changes.value)
            assertEquals("keep",File(outside,"keep").readText())
            store.clearAll()   // an empty or missing root is fine
        } finally {store.root.deleteRecursively();outside.deleteRecursively()}
    }
    @Test fun `a deleted recording cannot be brought back by a late write`() {
        val store=store()
        try {
            store.create("gone",48000);store.append("gone",pcm(1));store.delete("gone")
            assertThrows(Exception::class.java) {store.importMember("gone","audio-0",ByteArray(10))}
            assertThrows(Exception::class.java) {store.clean("gone","a".repeat(64),0,"text")}
            assertThrows(Exception::class.java) {store.append("gone",pcm(1))}
            assertFalse(File(store.root,"gone").exists())
            assertThrows(Exception::class.java) {store.importMember("never","text-0",ByteArray(10))}
            assertFalse(File(store.root,"never").exists())
            // The manifest still creates a recording, and a staging store may import members in any order.
            store.create("again",48000);assertTrue(store.exists("again"))
            val staging=store.staging(File(store.root.parentFile,"staging-${UUID.randomUUID()}"))
            try {staging.importMember("x","audio-0",ByteArray(10));assertTrue(File(staging.root,"x/audio-0").exists())} finally {staging.root.deleteRecursively()}
        } finally {store.root.deleteRecursively()}
    }
    @Test fun `readableEntries skips a folder whose manifest cannot be read`() {
        val store=store()
        try {
            store.create("ok",48000);store.create("bad",48000)
            File(store.root,"bad/manifest").writeBytes(ByteArray(40) {1})
            assertThrows(Exception::class.java) {store.entries()}
            assertEquals(listOf("ok"),store.readableEntries().map {it.id})
        } finally {store.root.deleteRecursively()}
    }

    /** Decrypts like [inner], but once armed, the first manifest decrypt on any thread stops until released. [blockedId] is whose manifest it is. */
    private class GatedCipher(private val inner:HistoryCipher):HistoryCipher {
        val entered=CountDownLatch(1);val release=CountDownLatch(1)
        @Volatile var armed=false;@Volatile var blockedId=""
        private val taken=AtomicBoolean(false)
        override fun encrypt(bytes:ByteArray,aad:ByteArray)=inner.encrypt(bytes,aad)
        override fun decrypt(bytes:ByteArray,aad:ByteArray):ByteArray {
            val parts=String(aad).split(":")
            if(armed && parts.last()=="manifest" && taken.compareAndSet(false,true)) {
                blockedId=parts[parts.size-2];entered.countDown()
                check(release.await(20,TimeUnit.SECONDS)) {"test never released the cipher"}
            }
            return inner.decrypt(bytes,aad)
        }
    }
    private fun gatedStore():Pair<VoiceRecordingStore,GatedCipher> {
        val key=KeyGenerator.getInstance("AES").apply {init(256)}.generateKey()
        val gate=GatedCipher(AesHistoryCipher {key})
        return VoiceRecordingStore(File(context.cacheDir,"test-voices-${UUID.randomUUID()}"),gate) to gate
    }
    /** Runs [work] on its own thread; true when it finished within five seconds. A failure inside it is rethrown. */
    private fun finishesPromptly(work:()->Unit):Boolean {
        var failure:Throwable?=null
        val thread=Thread {try {work()} catch(t:Throwable) {failure=t}}.apply {isDaemon=true;start()}
        thread.join(5_000)
        failure?.let {throw it}
        return !thread.isAlive
    }
    /** The ids a background scan returned; fails the test when the scan threw instead. */
    private fun idsOf(result:AtomicReference<Any?>):List<String> {
        val value=result.get()
        if(value is Throwable)throw AssertionError("scan failed",value)
        @Suppress("UNCHECKED_CAST") return (value as List<VoiceRecording>).map {it.id}
    }
    private fun scanInBackground(scan:()->List<VoiceRecording>):Pair<Thread,AtomicReference<Any?>> {
        val result=AtomicReference<Any?>()
        val thread=Thread {result.set(try {scan()} catch(t:Throwable) {t})}.apply {isDaemon=true;start()}
        return thread to result
    }

    @Test fun `an append completes while the library scan is still decrypting a manifest`() {
        val (store,gate)=gatedStore()
        try {
            store.create("slow",48000);store.create("busy",48000)
            gate.armed=true
            val (scan,result)=scanInBackground {store.entries()}
            assertTrue("the scan never reached a manifest",gate.entered.await(10,TimeUnit.SECONDS))
            // The scan is stopped inside a decrypt. The capture thread's append must not wait for it.
            val appended=finishesPromptly {store.append("busy",ByteArray(960))}
            gate.release.countDown();scan.join(10_000)
            assertTrue("append waited for the scan",appended)
            assertFalse(scan.isAlive)
            assertEquals(setOf("slow","busy"),idsOf(result).toSet())
        } finally {gate.release.countDown();store.root.deleteRecursively()}
    }
    @Test fun `a recording deleted in the middle of a scan is skipped by both methods`() {
        for(readable in listOf(false,true)) {
            val (store,gate)=gatedStore()
            try {
                store.create("one",48000);store.create("two",48000)
                gate.armed=true
                val (scan,result)=scanInBackground {if(readable)store.readableEntries() else store.entries()}
                assertTrue(gate.entered.await(10,TimeUnit.SECONDS))
                // The scan is sequential and stopped on its first manifest, so the other folder is not read yet.
                val other=if(gate.blockedId=="one")"two" else "one"
                assertTrue("delete waited for the scan",finishesPromptly {store.delete(other)})
                gate.release.countDown();scan.join(10_000)
                assertFalse(scan.isAlive)
                assertEquals("readable=$readable",listOf(gate.blockedId),idsOf(result))
            } finally {gate.release.countDown();store.root.deleteRecursively()}
        }
    }
    @Test fun `a recording created in the middle of a scan does not break it`() {
        val (store,gate)=gatedStore()
        try {
            store.create("one",48000);store.create("two",48000)
            gate.armed=true
            val (scan,result)=scanInBackground {store.entries()}
            assertTrue(gate.entered.await(10,TimeUnit.SECONDS))
            assertTrue("create waited for the scan",finishesPromptly {store.create("fresh",48000)})
            gate.release.countDown();scan.join(10_000)
            assertFalse(scan.isAlive)
            val listed=idsOf(result)
            assertTrue(listed.containsAll(listOf("one","two")));assertTrue(listed.all {it in setOf("one","two","fresh")})
            assertEquals(setOf("one","two","fresh"),store.entries().map {it.id}.toSet())
        } finally {gate.release.countDown();store.root.deleteRecursively()}
    }
    @Test fun `entries are newest first and a folder with a name that is not an id is unreadable`() {
        val store=store()
        try {
            store.create("old",48000);store.create("new",48000);store.create("middle",48000)
            store.update(store.get("old").copy(createdAt=100));store.update(store.get("new").copy(createdAt=300));store.update(store.get("middle").copy(createdAt=200))
            assertEquals(listOf("new","middle","old"),store.entries().map {it.id})
            assertEquals(listOf("new","middle","old"),store.readableEntries().map {it.id})
            val odd=File(store.root,"not an id").apply {mkdirs()};File(odd,"manifest").writeBytes(File(store.root,"old/manifest").readBytes())
            assertThrows(Exception::class.java) {store.entries()}
            assertEquals(listOf("new","middle","old"),store.readableEntries().map {it.id})
        } finally {store.root.deleteRecursively()}
    }
}

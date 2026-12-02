package dev.sudharsana.babbleflow

import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipInputStream
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Frozen bytes. ADR-008 G1 moved the document and the recording staging into shared code with no behaviour change; these
 * values were taken from the code before that move. A change here means a file backup or voice archive made by this
 * version is no longer the one an older version wrote.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class BackupDocumentGoldenTest {
    private val recovery=BackupRecoveryKey.generate()
    private val note=TranscriptEntry(id="golden-1",createdAt=1_700_000_000_000,text="Edited வணக்கம்",original="Hello வணக்கம்",title="A note",pinned=true,durationMs=1000,languages=setOf("en","ta"))
    private val second=TranscriptEntry(id="golden-2",createdAt=1_700_000_100_000,text="Second note",original="Second note",title="",durationMs=2000,languages=setOf("en"))
    private val version=NoteVersion("ver-1","golden-1",VersionKind.EDIT,raw="Hello வணக்கம்",text="Hello",createdAt=1_700_000_050_000)
    private val snapshot get()=BackupSnapshot(1_700_000_200_000,listOf(note,second),
        JSONObject().put("weekly_word_goal",700).put("appearance","Dark").put("future_key_is_dropped",1).let(BackupArchive::knownSettings),
        mapOf("golden-1" to listOf(version)),PolishStyle(PolishStyles.CUSTOM,"Keep it short."))

    private fun sha256(bytes:ByteArray)=MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") {"%02x".format(it)}
    private fun open(archive:ByteArray):ByteArray {
        val key=BackupRecoveryKey.decode(recovery);val magic=archive.copyOfRange(0,8)
        val cipher=Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE,SecretKeySpec(key,"AES"),GCMParameterSpec(128,archive.copyOfRange(8,20)));cipher.updateAAD(magic)
        return cipher.doFinal(archive.copyOfRange(20,archive.size))
    }

    @Test fun `file backup plaintext is unchanged for a fixed snapshot`() {
        val plain=open(BackupArchive.encrypt(snapshot,recovery))
        assertEquals(PLAINTEXT_SHA256,sha256(plain))
        val root=JSONObject(String(plain))
        assertEquals(listOf("format","version","created_at","transcripts","preferences","polishing"),root.keys().asSequence().toList())
        assertEquals(1,root.getJSONArray("transcripts").getJSONObject(0).getJSONArray("versions").length())
    }
    @Test fun `encodeDocument is the file backup plaintext and parseDocument reads it back`() {
        val plain=BackupArchive.encodeDocument(snapshot)
        assertEquals(PLAINTEXT_SHA256,sha256(plain))
        val restored=BackupArchive.parseDocument(plain)
        assertEquals(snapshot.entries,restored.entries);assertEquals(snapshot.versions,restored.versions);assertEquals(snapshot.polishing,restored.polishing)
    }
    @Test fun `parseDocument keeps every restore rule without any key`() {
        fun doc(edit:(JSONObject)->Unit)=JSONObject(String(BackupArchive.encodeDocument(snapshot))).also(edit).toString().toByteArray()
        assertThrows(IllegalArgumentException::class.java) {BackupArchive.parseDocument(doc {it.put("version",2)})}
        // A key this version does not know is ignored, never applied.
        assertEquals(0,BackupArchive.parseDocument(doc {it.put("preferences",JSONObject().put("server_api_key","x"))}).preferences.length())
        assertThrows(IllegalArgumentException::class.java) {BackupArchive.parseDocument(doc {it.put("preferences",JSONObject().put("appearance","Neon"))})}
        assertThrows(IllegalArgumentException::class.java) {BackupArchive.parseDocument(doc {it.getJSONArray("transcripts").getJSONObject(0).put("active_version_id","not a valid id!")})}
        assertThrows(IllegalArgumentException::class.java) {BackupArchive.parseDocument("[".repeat(20).toByteArray())}
        // An invalid polishing object is dropped on its own; the notes still restore.
        val dropped=BackupArchive.parseDocument(doc {it.put("polishing",JSONObject().put("style","nonsense"))})
        assertNull(dropped.polishing);assertTrue(dropped.polishingDropped);assertEquals(2,dropped.entries.size)
    }
    @Test fun `a backup made now restores to the same snapshot`() {
        val restored=BackupArchive.decrypt(BackupArchive.encrypt(snapshot,recovery),recovery)
        assertEquals(snapshot.entries,restored.entries);assertEquals(snapshot.versions,restored.versions)
        assertEquals(snapshot.polishing,restored.polishing);assertEquals(snapshot.createdAt,restored.createdAt)
        assertEquals(snapshot.preferences.toString(),restored.preferences.toString())
    }

    private fun store(key:javax.crypto.SecretKey)=VoiceRecordingStore(File(org.robolectric.RuntimeEnvironment.getApplication().cacheDir,"golden-voices-${UUID.randomUUID()}"),AesHistoryCipher {key})
    @Test fun `voice archive members and plaintext are unchanged for a fixed recording`() {
        val key=KeyGenerator.getInstance("AES").apply {init(256)}.generateKey()
        val source=store(key)
        try {
            source.create("golden",48000)
            val pcm=ByteArray(5*48000*2) {if(it%2==0)0x34 else 0x12}
            source.append("golden",pcm);source.append("golden",pcm.copyOf(960))
            source.text("golden",0,StudioText("Private Tamil தமிழ்"))
            source.update(source.get("golden").copy(createdAt=1_700_000_000_000,status="saved",peak=1234))
            val out=ByteArrayOutputStream();VoiceArchive.export(source,out,recovery)
            val crypto=AesHistoryCipher {SecretKeySpec(BackupRecoveryKey.decode(recovery),"AES")}
            val lines=mutableListOf<String>();var index=0
            ZipInputStream(ByteArrayInputStream(out.toByteArray())).use {zip->
                while(true) {
                    val member=zip.nextEntry ?: break
                    val aad="${LegacyFormat.VOICE_ARCHIVE_AAD_PREFIX}:$index:${member.name}".toByteArray()
                    val plain=crypto.decrypt(zip.readBytes(),aad)
                    lines+="${member.name} ${if(member.name=="commit")String(plain).let {JSONObject(it).apply {remove("sha256")}.toString()} else sha256(plain)}"
                    index++
                }
            }
            assertEquals(VOICE_MEMBERS,lines.joinToString("\n"))
        } finally {source.root.deleteRecursively()}
    }

    private val key=KeyGenerator.getInstance("AES").apply {init(256)}.generateKey()
    private val stores=mutableListOf<VoiceRecordingStore>()
    @After fun cleanUp() {stores.forEach {it.root.deleteRecursively()};stores.clear()}
    private fun fresh():VoiceRecordingStore=store(key).also {stores+=it}
    /** A saved one segment recording with fixed identity, in a store of its own. */
    private fun recorded(id:String="one",fill:Byte=0x34):Pair<VoiceRecordingStore,VoiceRecording> {
        val origin=fresh();origin.create(id,48000);origin.append(id,ByteArray(960) {fill})
        origin.update(origin.get(id).copy(createdAt=1_700_000_000_000,status="saved"))
        return origin to origin.get(id)
    }
    private fun stage(staging:RecordingStaging,origin:VoiceRecordingStore,record:VoiceRecording,
                      folder:String=record.id,manifest:VoiceRecording=record,skip:Set<String> = emptySet()) {
        origin.members(record).forEach {(name,bytes)->
            if(name in skip)return@forEach
            staging.importMember("$folder/$name",if(name=="manifest")manifest.json().toString().toByteArray() else bytes)
        }
    }
    private fun leftovers(library:VoiceRecordingStore)=library.root.parentFile.listFiles().orEmpty().count {it.name.startsWith("voice-restore-")}
    private fun add(library:VoiceRecordingStore,origin:VoiceRecordingStore,record:VoiceRecording) {
        RecordingStaging(library).use {stage(it,origin,record);assertEquals(1,it.commit("restored"))}
    }
    private fun rejected(library:VoiceRecordingStore,origin:VoiceRecordingStore,record:VoiceRecording,fragment:String,
                         folder:String=record.id,manifest:VoiceRecording=record,skip:Set<String> = emptySet(),audio:ByteArray?=null):Throwable {
        val before=library.entries().map {it.id to it.createdAt}
        val error=try {
            RecordingStaging(library).use {staging->
                stage(staging,origin,record,folder,manifest,skip)
                audio?.let {staging.importMember("$folder/audio-0",it)}
                staging.commit("restored")
            }
            fail("commit should have been refused");throw AssertionError()
        } catch(e:Exception) {e}
        if(fragment.isNotEmpty())assertTrue(error.message.orEmpty(),error.message.orEmpty().contains(fragment))
        assertEquals("the library is unchanged",before,library.entries().map {it.id to it.createdAt})
        assertEquals(0,leftovers(library))
        return error
    }

    @Test fun `staging adds nothing to the library until commit and then labels what it added`() {
        val library=fresh();val (origin,record)=recorded()
        RecordingStaging(library).use {staging->
            stage(staging,origin,record)
            assertTrue(library.entries().isEmpty())
            assertEquals(1,staging.commit("Restored from a test"))
        }
        assertEquals(listOf("one"),library.entries().map {it.id})
        assertEquals("Restored from a test",library.get("one").message);assertEquals("saved",library.get("one").status)
        assertEquals(0,leftovers(library))
        RecordingStaging(library).use {staging->assertThrows(IllegalArgumentException::class.java) {staging.importMember("no-slash",ByteArray(1))}}
        // The same recording again adds nothing.
        RecordingStaging(library).use {stage(it,origin,record);assertEquals(0,it.commit("again"))}
    }
    @Test fun `staging is single use`() {
        val library=fresh();val (origin,record)=recorded()
        RecordingStaging(library).use {staging->
            stage(staging,origin,record);assertEquals(1,staging.commit("x"))
            assertThrows(IllegalStateException::class.java) {staging.commit("x")}
            assertThrows(IllegalStateException::class.java) {staging.importMember("one/manifest",ByteArray(1))}
        }
        val refused=fresh()
        RecordingStaging(refused).use {staging->
            assertThrows(Exception::class.java) {stage(staging,origin,record,manifest=record.copy(chunks=VoiceManifest.MAX_CHUNKS+1));staging.commit("x")}
            assertThrows(IllegalStateException::class.java) {staging.commit("x")}
        }
    }
    @Test fun `commit refuses manifest bounds outside the contract`() {
        val library=fresh();val (origin,record)=recorded()
        rejected(library,origin,record,"segment count",manifest=record.copy(chunks=VoiceManifest.MAX_CHUNKS+1),skip=setOf("audio-0"))
        rejected(library,origin,record,"sample rate",manifest=record.copy(sampleRate=12345))
        rejected(library,origin,record,"frame count",manifest=record.copy(frames=Long.MAX_VALUE / 2))
        rejected(library,origin,record,"cleanup part count",manifest=record.copy(cleanupParts=VoiceManifest.MAX_ARCHIVE_CLEANUP_PARTS+1))
    }
    @Test fun `commit refuses a recording with a missing or wrong sized segment`() {
        val library=fresh();val (origin,record)=recorded()
        rejected(library,origin,record,"",skip=setOf("audio-0"))
        rejected(library,origin,record,"missing audio segments",manifest=record.copy(frames=record.frames+1))
        rejected(library,origin,record,"audio segment",audio=ByteArray(3))
    }
    @Test fun `commit refuses a manifest that names another recording than its folder`() {
        val library=fresh();val (origin,record)=recorded()
        rejected(library,origin,record,"does not match its folder",folder="two")
    }
    @Test fun `commit keeps an existing recording and refuses an identity or audio conflict`() {
        val library=fresh();val (origin,record)=recorded()
        add(library,origin,record)
        rejected(library,origin,record,"identity conflict",manifest=record.copy(createdAt=record.createdAt+1))
        rejected(library,origin,record,"identity conflict",manifest=record.copy(sampleRate=16000,frames=record.frames))
        val (other,sameIdentity)=recorded(fill=0x56)
        rejected(library,other,sameIdentity,"Recording conflict")
        assertArrayEquals(ByteArray(960) {0x34},library.read("one","audio-0"))
    }
    @Test fun `parseDocument refuses nesting past the depth cap and an oversized document`() {
        val sixteen="["+"[".repeat(15)+"]".repeat(15)+"]"
        val seventeen="[".repeat(17)+"]".repeat(17)
        assertTrue(assertThrows(IllegalArgumentException::class.java) {BackupArchive.parseDocument(seventeen.toByteArray())}.message.orEmpty().contains("deeply nested"))
        assertFalse(assertThrows(Exception::class.java) {BackupArchive.parseDocument(sixteen.toByteArray())}.message.orEmpty().contains("deeply nested"))
        assertThrows(IllegalArgumentException::class.java) {BackupArchive.parseDocument(ByteArray(BackupArchive.MAX_BYTES+1))}
    }

    private companion object {
        const val PLAINTEXT_SHA256="cf5ec77c11787e1566b348ac5ca7b4e06e3eb52101bf16757cd36eed48770b4a"
        val VOICE_MEMBERS="""golden/manifest 994b1df02d7413f811ddd7266ec496ad155f250db06374d2486945c0d224ffe5
golden/audio-0 8e74e2e0d4563679a4c56576da48b6127684aa84f16f309603bcdc33e54973fa
golden/audio-1 05f3253f9132c9b8eb05e6e127d3d294ba61c66bf65d5c0c2f2a8ad632ba341a
golden/text-0 3acbecf2e6f83bbd48a55a8d253e822ac145ca7aa33e8462f1af12299bd1b153
commit """+"""{"format":"kural-voice-archive","version":1,"members":4}""" // brand-legacy: the frozen voice archive format id
    }
}

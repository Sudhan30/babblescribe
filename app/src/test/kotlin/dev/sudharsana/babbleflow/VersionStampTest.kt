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

/** A new version is always stamped later than every stored version of its note, so their order never rests on the random ids. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class VersionStampTest {
    private val app get()=RuntimeEnvironment.getApplication()
    private val key=KeyGenerator.getInstance("AES").apply {init(256)}.generateKey()
    private val cipher=AesHistoryCipher {key}
    private lateinit var repo:TranscriptRepository
    /** Ahead of the real clock, so a stamp taken from the clock alone would tie with or precede what is stored. */
    private val ahead=System.currentTimeMillis()+3_600_000
    @Before fun setup() {
        app.appPrefs().edit().clear().commit()
        repo=TranscriptRepository(app,TranscriptStore(TranscriptDatabase(app,"h-${UUID.randomUUID()}.db"),cipher),null,
            NoteVersions(NoteVersionDatabase(app,"v-${UUID.randomUUID()}.db"),cipher))
    }
    /** The hash an editor that is behind sends, so the edit is not merged into the one before. */
    private val STALE=NoteLabels.hash("not the note's words")
    private suspend fun saved(createdAt:Long=System.currentTimeMillis()):TranscriptEntry {
        val e=TranscriptEntry(text="First words",original="First words",createdAt=createdAt)
        assertTrue(repo.save(e,repo.policy()));return repo.entry(e.id)!!
    }
    /** Changes the note's text with no version holding it, as a growing shared transcript does. */
    private suspend fun unkept(id:String,text:String) {
        val old=repo.entry(id)!!
        assertEquals(TranscriptRepository.ProgressSave.SAVED,repo.saveProgress(old.copy(text=text),repo.policy(),old.text))
    }
    /** The rows of [id], after checking that no two share a stamp. */
    private suspend fun rows(id:String)=repo.versionsOf(id).also {list->assertEquals(list.toString(),list.size,list.map {it.createdAt}.toSet().size)}

    @Test fun `the first edit is later than the first version of a note dated ahead`()=runBlocking<Unit> {
        val note=saved(ahead)
        repo.update(note.id,"Edited",note.title,false,"v")
        assertEquals(listOf("First words","Edited"),rows(note.id).map {it.text})
    }
    @Test fun `an edit is later than the late first version written with it`()=runBlocking<Unit> {
        val note=saved()
        repo.update(note.id,"Edited",note.title,false,"v")
        unkept(note.id,"Grown words")
        repo.nowMs={ahead}
        repo.update(note.id,"Edited again",note.title,false,"w",STALE)
        assertEquals(listOf("First words","Edited","Grown words","Edited again"),rows(note.id).map {it.text})
        assertEquals("Edited again",repo.versionsOf(note.id).last().text)
    }
    /** Leaves versions stamped an hour ahead, the newest of them "Newest stored"; the clock is then the real one again. */
    private suspend fun newestAhead():String {
        val note=saved()
        repo.update(note.id,"Edited",note.title,false,"v")
        unkept(note.id,"Grown words")
        repo.nowMs={ahead}
        repo.update(note.id,"Newest stored",note.title,false,"w",STALE)
        repo.nowMs={System.currentTimeMillis()}
        return note.id
    }
    @Test fun `a rewrite is later than every stored version`()=runBlocking<Unit> {
        val id=newestAhead()
        val note=repo.entry(id)!!
        assertNotNull(repo.keepRewrite(id,"Rewritten","light","m",NoteLabels.hash(note.text),NoteLabels.hash(note.original),repo.policy().epoch))
        assertEquals("Rewritten",rows(id).last().text)
    }
    @Test fun `what Transcribe again keeps is later than every stored version`()=runBlocking<Unit> {
        val id=newestAhead()
        unkept(id,"Grown again")
        assertTrue(repo.keepBeforeRerun(id,"raw pages" to "Edited pages",repo.policy()))
        assertEquals(listOf("First words","Edited","Grown words","Newest stored","Grown again","Edited pages"),rows(id).map {it.text})
    }
}

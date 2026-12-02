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

/** A note's snippet count says what the snippets made of its current text. Going to another version of the text, or to the recognised words, ends the claim. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class SnippetCountTest {
    private val app get()=RuntimeEnvironment.getApplication()
    private val key=KeyGenerator.getInstance("AES").apply {init(256)}.generateKey()
    private val cipher=AesHistoryCipher {key}
    private lateinit var repo:TranscriptRepository
    private lateinit var plain:TranscriptRepository
    private val raw="here is snippet my meeting link"
    private val expanded="Here is https://meet.example/abc"
    @Before fun setup() {
        app.appPrefs().edit().clear().commit()
        repo=TranscriptRepository(app,TranscriptStore(TranscriptDatabase(app,"sc-${UUID.randomUUID()}.db"),cipher),null,NoteVersions(NoteVersionDatabase(app,"sv-${UUID.randomUUID()}.db"),cipher))
        // No versions store at all: the path a phone takes when versions are unavailable.
        plain=TranscriptRepository(app,TranscriptStore(TranscriptDatabase(app,"sp-${UUID.randomUUID()}.db"),cipher),null,null)
    }
    private fun entry(text:String=expanded,count:Int=1)=TranscriptEntry(id="n1",createdAt=1_700_000_000_000,text=text,original=raw,snippetsUsed=count)

    @Test fun `switching to another version of the text on a note with snippets used clears the count`()=runBlocking<Unit> {
        assertTrue(repo.save(entry(),repo.policy()))
        assertTrue(repo.save(entry("Other words, still counted by the saver."),repo.policy(),kind=VersionKind.EDIT))
        val before=repo.entry("n1")!!;assertEquals(1,before.snippetsUsed)
        val version=repo.versionsOf("n1").first {it.text==expanded}
        assertEquals(0,repo.useVersion("n1",version.id)!!.snippetsUsed)
        assertEquals(0,repo.entry("n1")!!.snippetsUsed)
    }
    @Test fun `going to the recognised words through an existing version clears the count`()=runBlocking<Unit> {
        assertTrue(repo.save(entry(),repo.policy()))
        repo.useRaw("n1")                                        // makes the verbatim version
        assertTrue(repo.save(entry(),repo.policy(),kind=VersionKind.EDIT))   // back to the expanded text, still claiming a snippet
        assertEquals(1,repo.entry("n1")!!.snippetsUsed)
        val next=repo.useRaw("n1")!!                             // switches to the version that already holds the raw words
        assertEquals(raw,next.text);assertEquals(0,next.snippetsUsed)
    }
    @Test fun `a first As recognised on a note with versions clears the count`()=runBlocking<Unit> {
        assertTrue(repo.save(entry(),repo.policy()))
        assertEquals(0,repo.useRaw("n1")!!.snippetsUsed)
    }
    @Test fun `As recognised with no versions store clears the count`()=runBlocking<Unit> {
        assertTrue(plain.save(entry(),plain.policy()))
        assertEquals(1,plain.entry("n1")!!.snippetsUsed)
        val next=plain.useRaw("n1")!!
        assertEquals(raw,next.text);assertEquals(0,next.snippetsUsed);assertEquals(0,plain.entry("n1")!!.snippetsUsed)
    }
}

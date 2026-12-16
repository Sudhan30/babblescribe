package dev.sudharsana.babbleflow

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** The bundled model preferences (ADR-0017 section 1 and section 2) and their reader. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class ModelDefaultsTest {
    private val defaults get()=ModelDefaults.load(RuntimeEnvironment.getApplication())
    private fun bad(json:String)=assertThrows(Exception::class.java){ModelDefaults.parse(json)}
    private fun file(vararg lists:String)="""{"version":"v","lists":[${lists.joinToString(",")}]}"""
    private fun list(preset:String="P",task:String="speech",vararg ids:String)="""{"preset":"$preset","task":"$task","models":[${ids.joinToString(",") {"\"$it\""}}]}"""

    @Test fun `the bundled asset holds exactly the four lists with their exact ids`() {
        val d=defaults
        assertEquals("2026-12-10",d.version);assertEquals(4,d.size)
        assertEquals(listOf("openai/whisper-large-v3","openai/whisper-large-v3-turbo"),d.models("OpenRouter",Task.SPEECH))
        assertEquals(listOf("meta-llama/llama-3.3-70b-instruct","openai/gpt-oss-120b"),d.models("OpenRouter",Task.POLISH))
        assertEquals(listOf("whisper-large-v3","whisper-large-v3-turbo"),d.models("Groq",Task.SPEECH))
        assertEquals(listOf("openai/gpt-oss-120b","openai/gpt-oss-20b"),d.models("Groq",Task.POLISH))
    }

    @Test fun `polishing and writing read the same text list`() {
        val d=defaults
        for(preset in listOf("OpenRouter","Groq")) assertEquals(d.models(preset,Task.POLISH),d.models(preset,Task.WRITING))
    }

    @Test fun `no id ends in free and none repeats inside its list`() {
        val d=defaults
        for(preset in listOf("OpenRouter","Groq")) for(task in listOf(Task.SPEECH,Task.POLISH)) {
            val ids=d.models(preset,task)
            assertTrue("$preset $task",ids.isNotEmpty());assertEquals("$preset $task repeats an id",ids.size,ids.toSet().size)
            ids.forEach {assertFalse("$preset $task $it",it.endsWith(":free"))}
        }
        val raw=RuntimeEnvironment.getApplication().assets.open(ModelDefaults.ASSET).bufferedReader().use {it.readText()}
        assertFalse("the raw file never carries a free tier suffix",raw.contains(":free"))
    }

    @Test fun `each preset field equals the first entry of its list`() {
        val d=defaults
        for(preset in listOf("OpenRouter","Groq")) {
            val p=CONNECTION_PRESETS.single {it.title==preset}
            assertEquals("$preset speech",d.models(preset,Task.SPEECH).first(),p.speechModel)
            assertEquals("$preset text",d.models(preset,Task.POLISH).first(),p.textModel)
            assertEquals("$preset modelFor speech",d.models(preset,Task.SPEECH).first(),p.modelFor(Task.SPEECH))
            assertEquals("$preset modelFor polish",d.models(preset,Task.POLISH).first(),p.modelFor(Task.POLISH))
        }
    }

    @Test fun `no other preset has a list and an unknown preset or none gives an empty list`() {
        val d=defaults
        val others=CONNECTION_PRESETS.map {it.title}.filter {it !in setOf("OpenRouter","Groq")}
        assertTrue(others.isNotEmpty())
        others.forEach {assertEquals(it,emptyList<String>(),d.models(it,Task.SPEECH)+d.models(it,Task.POLISH))}
        assertEquals(emptyList<String>(),d.models(null,Task.SPEECH))
        assertEquals(emptyList<String>(),d.models("No such preset",Task.POLISH))
    }

    @Test fun `a well formed file is read in order`() {
        val d=ModelDefaults.parse(file(list("A","speech","a1","a2"),list("A","text","t1")))
        assertEquals("v",d.version);assertEquals(2,d.size)
        assertEquals(listOf("a1","a2"),d.models("A",Task.SPEECH));assertEquals(listOf("t1"),d.models("A",Task.POLISH))
    }

    @Test fun `a malformed file is refused`() {
        bad(file(list("A","speech","a1","a1")))                       // repeated id
        bad(file(list("A","speech","a1:free")))                       // a free tier id
        bad(file(list("A","speech")))                                 // empty list
        bad(file(list("A","speech"," a1")))                           // padded id
        bad(file(list("A","speech","")))                              // blank id
        bad(file(list("A","music","a1")))                             // unknown task
        bad(file(list("A","speech","a1"),list("A","speech","a2")))    // the same list twice
        bad("""{"version":"v"}""")                                    // no lists
        bad("""{"version":"v","lists":[{"preset":"A","task":"speech","models":["a1"]} // note
        ]}""")                                                        // a comment is not JSON
        bad("not json")
    }
}

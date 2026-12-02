package dev.sudharsana.babbleflow

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelDiscoveryTest {
    private fun profile(url:String,role:String="speech",protocol:String=if(role=="speech") "transcription" else "chat") =
        ProviderProfile(name="p",role=role,protocol=protocol,baseUrl=url,model="m",allowNoKey=true)

    @Test fun openRouterSpeechAsksForTranscription() =
        assertEquals("https://openrouter.ai/api/v1/models?output_modalities=transcription",profile("https://openrouter.ai/api/v1").modelsUrl())

    @Test fun openRouterTextAsksForText() =
        assertEquals("https://openrouter.ai/api/v1/models?output_modalities=text",profile("https://openrouter.ai/api/v1","text").modelsUrl())

    @Test fun otherHostsAreUnchanged() {
        assertEquals("https://api.groq.com/openai/v1/models",profile("https://api.groq.com/openai/v1").modelsUrl())
        assertEquals("https://openrouter.ai.evil.com/api/v1/models",profile("https://openrouter.ai.evil.com/api/v1").modelsUrl())
        assertEquals("https://notopenrouter.ai/api/v1/models",profile("https://notopenrouter.ai/api/v1").modelsUrl())
    }

    private val openRouterJson = """{"data":[
        {"id":"openai/whisper-large-v3","name":"OpenAI: Whisper Large V3","architecture":{"output_modalities":["transcription"]}},
        {"id":"b/noname","name":"","architecture":{"output_modalities":["transcription"]}},
        {"id":"openai/whisper-large-v3","name":"OpenAI: Whisper Large V3","architecture":{"output_modalities":["transcription"]}},
        {"id":"x/chat","name":"Chat","architecture":{"output_modalities":["text"]}}]}"""

    @Test fun keepsNamesFallsBackToIdSortsAndDedupes() {
        val r = parseModels(openRouterJson,"text",true)
        assertEquals(listOf("OpenAI: Whisper Large V3","Chat","b/noname").sortedBy { it.lowercase() }, r.map { it.name })
        assertEquals(3,r.size)
        assertEquals("b/noname",r.first { it.id=="b/noname" }.name)
    }

    @Test fun openRouterSpeechDropsNonTranscription() {
        val ids = parseModels(openRouterJson,"speech",true).map { it.id }
        assertEquals(listOf("b/noname","openai/whisper-large-v3"),ids)
    }

    @Test fun nonOpenRouterSpeechKeepsEverything() =
        assertEquals(3,parseModels(openRouterJson,"speech",false).size)

    @Test fun geminiStripsPrefixAndUsesDisplayName() {
        val r = parseModels("""{"models":[{"name":"models/gemini-2.5-flash","displayName":"Gemini 2.5 Flash"},{"name":"models/zed"}]}""","text",false)
        assertEquals(listOf(DiscoveredModel("gemini-2.5-flash","Gemini 2.5 Flash"),DiscoveredModel("zed","zed")),r)
    }

    @Test fun emptyDataIsEmpty() = assertTrue(parseModels("""{"data":[]}""","speech",true).isEmpty())

    // Discovery runs on a connection with a placeholder model: the connection has none of its own.
    @Test fun discoveryAsksTheConnectionForTheTasksModels() {
        val router = Connection("o", "OpenRouter", ConnectionKind.OPENAI_COMPATIBLE, "https://openrouter.ai/api/v1")
        assertEquals("https://openrouter.ai/api/v1/models?output_modalities=transcription", router.asProfile(Task.SPEECH, "discovery").modelsUrl())
        assertEquals("https://openrouter.ai/api/v1/models?output_modalities=text", router.asProfile(Task.POLISH, "discovery").modelsUrl())
        assertTrue(router.asProfile(Task.POLISH, "discovery").isOpenRouter())
        val gemini = Connection("g", "Gemini", ConnectionKind.GEMINI, "https://generativelanguage.googleapis.com/v1beta")
        assertEquals("https://generativelanguage.googleapis.com/v1beta/models", gemini.asProfile(Task.POLISH, "discovery").modelsUrl())
        val claude = Connection("c", "Claude", ConnectionKind.ANTHROPIC, "https://api.anthropic.com/v1")
        assertEquals("https://api.anthropic.com/v1/models", claude.asProfile(Task.POLISH, "discovery").modelsUrl())
    }

    @Test fun elevenLabsListsTheFixedScribeModelsWithoutAnyRequest() = runBlocking {
        val eleven = Connection("e", "ElevenLabs", ConnectionKind.ELEVENLABS, "https://api.elevenlabs.io/v1")
        assertEquals(ElevenLabsSpeechEngine.MODELS, discoverModelsFor(eleven, Task.SPEECH, "").map { it.id })
    }

    @Test fun aKeylessBrowseIsAllowedOnOpenRouterOnly() = runBlocking {
        val other = Connection("x", "Other", ConnectionKind.OPENAI_COMPATIBLE, "https://llm.example.com/v1")
        val e = runCatching { discoverModelsFor(other, Task.POLISH, "", browse = true) }.exceptionOrNull()
        assertEquals("Enter an API key, or explicitly allow a keyless local server", e?.message)
    }

    @Test fun presetsGiveEachTaskItsDefaultModel() {
        val router = CONNECTION_PRESETS.first { it.title == "OpenRouter" }
        assertEquals("openai/whisper-large-v3", router.modelFor(Task.SPEECH))
        assertEquals("meta-llama/llama-3.3-70b-instruct", router.modelFor(Task.POLISH))
        val saved = Connection("o", "Mine", ConnectionKind.OPENAI_COMPATIBLE, "https://openrouter.ai/api/v1/", preset = "OpenRouter")
        assertEquals("openai/whisper-large-v3", defaultModel(saved, Task.SPEECH))
        // A connection without a recorded preset still finds it by address.
        assertEquals("llama-3.3-70b-versatile", defaultModel(Connection("g", "Fast", ConnectionKind.OPENAI_COMPATIBLE, "https://api.groq.com/openai/v1"), Task.POLISH))
        assertEquals("", defaultModel(Connection("c", "Custom", ConnectionKind.OPENAI_COMPATIBLE, "https://llm.example.com/v1"), Task.SPEECH))
        assertEquals(1, CONNECTION_PRESETS.count { it.title == "OpenRouter" })
    }
}

package dev.sudharsana.babbleflow

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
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

    // The list request: which header carries the key, and which public lists carry none.
    private val secret = "sk-or-v1-x"
    private fun listRequest(url: String, role: String = "speech", protocol: String = if (role == "speech") "transcription" else "chat") =
        modelListRequest(profile(url, role, protocol), secret)

    @Test fun openRouterListsCarryNoKeyAtAll() {
        for (role in listOf("speech", "text")) {
            val r = listRequest("https://openrouter.ai/api/v1", role)
            assertNull("OpenRouter $role", r.header("Authorization"))
            assertEquals(USER_AGENT, r.header("User-Agent"))
            assertTrue("no header carries the key", r.headers.none { (_, v) -> v.contains(secret) })
        }
    }

    @Test fun anAnthropicOrGeminiProfileOnOpenRouterStillCarriesNoKey() {
        assertTrue(listRequest("https://openrouter.ai/api/v1", "text", "anthropic").headers.none { (_, v) -> v.contains(secret) })
        assertTrue(listRequest("https://openrouter.ai/api/v1", "text", "gemini").headers.none { (_, v) -> v.contains(secret) })
    }

    @Test fun theDeepgramListCarriesNoKey() {
        val r = listRequest(DeepgramSpeechEngine.DEFAULT_URL, "speech", "deepgram")
        assertEquals("https://api.deepgram.com/v1/models", r.url.toString())
        assertNull(r.header("Authorization"))
        assertTrue(r.headers.none { (_, v) -> v.contains(secret) })
        assertEquals(USER_AGENT, r.header("User-Agent"))
    }

    @Test fun theDeepgramRegionalHostsCarryNoKeyEither() {
        for (host in DeepgramSpeechEngine.HOSTS) {
            val r = listRequest("https://$host/v1", "speech", "deepgram")
            assertNull(host, r.header("Authorization"))
            assertTrue(host, r.headers.none { (_, v) -> v.contains(secret) })
        }
    }

    // A Deepgram profile on a private plain http address is the person's own server. It keeps the Token header, or Test connection there would say Connected for any key.
    // Plain http exists only in the oss build, so the Google Play run skips this case.
    @Test fun aDeepgramProfileOnAPrivateHostKeepsItsTokenHeader() {
        assumeTrue(Distribution.allowPlainHttp)
        for (url in listOf("http://192.168.1.20:8080/v1", "http://dg.home.arpa/v1", "http://127.0.0.1:9/v1")) {
            fun deepgram(key: String) = modelListRequest(ProviderProfile("d", "Deepgram", "speech", "deepgram", url, "nova-3", allowHttp = true), key)
            assertEquals(url, "Token $secret", deepgram(secret).header("Authorization"))
            assertEquals(url, USER_AGENT, deepgram(secret).header("User-Agent"))
            assertNull("$url with no stored key sends no header", deepgram("").header("Authorization"))
        }
    }

    // The address check comes first: a look alike host is no list request at all, so no key can reach it.
    @Test fun aLookAlikeDeepgramHostGetsNoRequestAtAll() {
        for (host in listOf("api.deepgram.com.evil.example", "deepgram.com", "api.us.deepgram.com")) {
            assertTrue(host, runCatching { listRequest("https://$host/v1", "speech", "deepgram") }.exceptionOrNull() is IllegalArgumentException)
        }
    }

    @Test fun otherProvidersKeepTheirOwnHeaders() {
        assertEquals("Bearer $secret", listRequest("https://api.groq.com/openai/v1").header("Authorization"))
        val claude = listRequest("https://api.anthropic.com/v1", "text", "anthropic")
        assertEquals(secret, claude.header("x-api-key")); assertEquals("2023-06-01", claude.header("anthropic-version")); assertNull(claude.header("Authorization"))
        val gemini = listRequest("https://generativelanguage.googleapis.com/v1beta", "text", "gemini")
        assertEquals(secret, gemini.header("x-goog-api-key")); assertNull(gemini.header("Authorization"))
        val geminiSpeech = listRequest("https://generativelanguage.googleapis.com/v1beta", "speech", GeminiSpeechEngine.PROTOCOL)
        assertEquals(secret, geminiSpeech.header("x-goog-api-key"))
        for (r in listOf(listRequest("https://api.groq.com/openai/v1"), claude, gemini)) assertEquals(USER_AGENT, r.header("User-Agent"))
    }

    @Test fun aKeylessProfileSendsNoKeyHeaderAnywhere() {
        val r = modelListRequest(profile("https://llm.example.com/v1"), "")
        assertNull(r.header("Authorization")); assertEquals(USER_AGENT, r.header("User-Agent"))
    }

    @Test fun theOpenRouterHostCheckIsExact() {
        for (host in listOf("openrouter.ai.evil.com", "notopenrouter.ai", "evil.com")) {
            assertEquals(host, "Bearer $secret", listRequest("https://$host/api/v1").header("Authorization"))
        }
        // The real host is not fooled by a different case.
        assertNull(listRequest("https://OpenRouter.AI/api/v1").header("Authorization"))
    }
    // OkHttp keeps a trailing dot on the host ("openrouter.ai." is not "openrouter.ai" to an exact test), so that spelling is refused where every
    // address is validated: no key check fallback, public list test or allowlist ever sees it, and a key can never reach the list request that way.
    @Test fun anAddressWhoseHostEndsInADotIsRefusedByEveryValidation() {
        val kinds = listOf(ConnectionKind.OPENAI_COMPATIBLE, ConnectionKind.OPENAI_RESPONSES, ConnectionKind.ANTHROPIC, ConnectionKind.GEMINI)
        for (url in listOf("https://openrouter.ai./api/v1", "https://OpenRouter.ai./api/v1", "https://api.deepgram.com./v1", "https://llm.example.com./v1")) for (kind in kinds) {
            val connection = Connection("c", "Mine", kind, url, false, false, null)
            val e = runCatching { connection.validate("secret") }.exceptionOrNull()
            assertTrue("$kind $url: ${e?.message}", e is IllegalArgumentException && e.message == "Remove the dot at the end of the address")
        }
        for (protocol in listOf("chat", "anthropic", "responses", "gemini")) {
            val e = runCatching { profile("https://openrouter.ai./api/v1", "text", protocol).validate("secret") }.exceptionOrNull()
            assertTrue("$protocol: ${e?.message}", e is IllegalArgumentException && e.message == "Remove the dot at the end of the address")
        }
        val speech = runCatching { profile("https://openrouter.ai./api/v1").validate("secret") }.exceptionOrNull()
        assertTrue(speech?.message, speech is IllegalArgumentException && speech.message == "Remove the dot at the end of the address")
        val deepgram = runCatching { ProviderProfile("d", "Deepgram", "speech", "deepgram", "https://api.deepgram.com./v1", "nova-3").validate("secret") }.exceptionOrNull()
        assertTrue(deepgram?.message, deepgram is IllegalArgumentException && deepgram.message == "Remove the dot at the end of the address")
    }

    @Test fun theSameAddressesWithoutTheDotStillValidate() {
        for (url in listOf("https://openrouter.ai/api/v1", "https://llm.example.com/v1"))
            Connection("c", "Mine", ConnectionKind.OPENAI_COMPATIBLE, url, false, false, null).validate("secret")
        profile("https://openrouter.ai/api/v1", "text").validate("secret")
        profile("https://openrouter.ai/api/v1").validate("secret")
    }
}

package dev.sudharsana.babbleflow

import kotlinx.coroutines.runBlocking
import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import dev.sudharsana.babbleflow.ui.components.modelIdLine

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

    @Test fun customHostsKeepEverythingInASpeechList() =
        assertEquals(3,parseModels(openRouterJson,"speech",false).size)

    // Gemini text list: a full page, and only models that write text.
    private val geminiTextJson = """{"models":[
        {"name":"models/text-embedding-004","supportedGenerationMethods":["embedContent"]},
        {"name":"models/imagen-4","supportedGenerationMethods":["predict"]},
        {"name":"models/gemini-2.5-flash-preview-tts","supportedGenerationMethods":["generateContent"]},
        {"name":"models/gemini-3.5-flash-lite","supportedGenerationMethods":["generateContent"]},
        {"name":"models/gemma-3-27b-it","supportedGenerationMethods":["generateContent"]}]}"""

    @Test fun theGeminiTextListKeepsOnlyModelsThatWriteText() {
        assertEquals(listOf("gemini-3.5-flash-lite","gemma-3-27b-it"),parseModels(geminiTextJson,"text",false,geminiText=true).map { it.id })
    }

    @Test fun aCustomServerAnsweringTheGeminiShapeLosesNothing() =
        assertEquals(5,parseModels(geminiTextJson,"text",false).size)

    @Test fun aGeminiConnectionAsksForAFullPage() {
        val gemini = Connection("g","Gemini",ConnectionKind.GEMINI,"https://generativelanguage.googleapis.com/v1beta")
        assertEquals("gemini",gemini.asProfile(Task.POLISH,"discovery").protocol)
        assertEquals("https://generativelanguage.googleapis.com/v1beta/models?pageSize=1000",gemini.asProfile(Task.POLISH,"discovery").modelsUrl())
    }

    @Test fun aGeminiTextListOfOnlyExcludedNamesKeepsEveryRow() {
        val json = """{"models":[{"name":"models/my-live-model"},{"name":"models/tts-local"}]}"""
        assertEquals(listOf("my-live-model","tts-local"),parseModels(json,"text",false,geminiText=true).map { it.id })
    }

    @Test fun aModelsRowNameIsCleanedLikeEveryOtherName() {
        val r = parseModels("""{"models":[{"name":"models/a","displayName":"Evil\u202e Name\u0007"},{"name":"models/b\u202e","displayName":""},{"name":"models/c","displayName":"\u202e"}]}""","text",false)
        assertEquals(listOf("b","c","Evil Name"),r.map { it.name })
        assertEquals(setOf("a","b\u202e","c"),r.map { it.id }.toSet())
    }

    @Test fun aDataRowWithNoNameShowsACleanedIdAndKeepsTheRawId() {
        val r = parseModels("""{"data":[{"id":"m\u202ex"}]}""","text",false).single()
        assertEquals("mx",r.name); assertEquals("m\u202ex",r.id)
    }

    // Anthropic: the limit only on its own host, and its own model names.
    @Test fun theAnthropicLimitIsAskedOnItsOwnHostOnly() {
        fun url(base:String)=profile(base,"text","anthropic").modelsUrl()
        assertEquals("https://api.anthropic.com/v1/models?limit=1000",url("https://api.anthropic.com/v1"))
        assertEquals("https://api.anthropic.com./v1/models?limit=1000",url("https://API.Anthropic.com./v1"))
        assertEquals("https://llm.example.com/v1/models",url("https://llm.example.com/v1"))
        assertEquals("https://api.anthropic.com.evil.com/v1/models",url("https://api.anthropic.com.evil.com/v1"))
    }

    @Test fun anAnthropicRowShowsDisplayName() {
        val r = parseModels("""{"data":[{"id":"claude-x","display_name":"Claude X","type":"model"}],"has_more":false}""","text",false)
        assertEquals(listOf(DiscoveredModel("claude-x","Claude X")),r)
    }

    @Test fun aNameWinsOverDisplayNameAndTextDirectionCharactersAreRemoved() {
        val r = parseModels("""{"data":[{"id":"a","name":"Name A","display_name":"Other"},{"id":"b","display_name":"Evil\u202e Model\u0007"}]}""","text",false)
        assertEquals(listOf("Evil Model","Name A"),r.map { it.name })
    }

    @Test fun aNameOfOnlyControlCharactersFallsBackToTheId() =
        assertEquals("b",parseModels("""{"data":[{"id":"b","display_name":"\u202e"}]}""","text",false).single().name)

    // OpenRouter: rows past their retirement date are hidden, nothing else changes.
    private val expiryJson = """{"data":[
        {"id":"past","name":"Past","expiration_date":"2026-12-01"},
        {"id":"same","name":"Same","expiration_date":"2026-12-08"},
        {"id":"future","name":"Future","expiration_date":"2027-01-01"},
        {"id":"null","name":"Null","expiration_date":null},
        {"id":"soon","name":"Soon","expiration_date":"soon"},
        {"id":"none","name":"None"}]}"""
    private val today = LocalDate.of(2026,12,8)

    @Test fun openRouterHidesRowsRetiredBeforeToday() {
        val ids = parseModels(expiryJson,"text",true,today=today).map { it.id }.toSet()
        assertEquals(setOf("same","future","null","soon","none"),ids)
    }

    private fun hiddenOn(day:LocalDate,expiration:String) =
        parseModels("""{"data":[{"id":"m","name":"M","expiration_date":"$expiration"}]}""","text",true,today=day).isEmpty()

    @Test fun aDateWithATimeAndAZoneIsComparedOnItsUtcDay() {
        // 23:00 at -05:00 is 04:00 UTC on the 9th: not before the 9th.
        assertFalse(hiddenOn(LocalDate.of(2026,12,9),"2026-12-08T23:00:00-05:00"))
        // 10:00 UTC on the 7th is before the 8th.
        assertTrue(hiddenOn(LocalDate.of(2026,12,8),"2026-12-07T10:00:00Z"))
        // 01:00 at +05:00 on the 9th is 20:00 UTC on the 8th: before the 9th, though its written day is not.
        assertTrue(hiddenOn(LocalDate.of(2026,12,9),"2026-12-09T01:00:00+05:00"))
    }

    @Test fun aDateWithATimeButNoZoneIsUnreadableAndKeepsTheRow() {
        assertFalse(hiddenOn(LocalDate.of(2026,12,9),"2026-12-08 10:00"))
        assertFalse(hiddenOn(LocalDate.of(2026,12,9),"2026-12-01T10:00:00"))
    }

    @Test fun aPlainDateStaysADayComparison() {
        assertTrue(hiddenOn(LocalDate.of(2026,12,9),"2026-12-08"))
        assertFalse(hiddenOn(LocalDate.of(2026,12,8),"2026-12-08"))
    }

    @Test fun otherHostsKeepRowsWhateverTheirExpirationDate() =
        assertEquals(6,parseModels(expiryJson,"text",false,today=today).size)

    // Speech lists on the four named hosts: only ids that say whisper or transcribe.
    private val groqJson = """{"data":[{"id":"whisper-large-v3"},{"id":"whisper-large-v3-turbo"},{"id":"distil-whisper-large-v3-en"},{"id":"llama-3.3-70b-versatile"},{"id":"openai/gpt-oss-120b"}]}"""
    private val openAiJson = """{"data":[{"id":"whisper-1"},{"id":"gpt-4o-transcribe"},{"id":"gpt-4o-mini"},{"id":"tts-1"}]}"""

    @Test fun aGroqSpeechListKeepsTheWhisperModels() =
        assertEquals(listOf("distil-whisper-large-v3-en","whisper-large-v3","whisper-large-v3-turbo"),parseModels(groqJson,"speech",false,speechByName=true).map { it.id })

    @Test fun anOpenAiSpeechListKeepsWhisperAndTranscribe() =
        assertEquals(listOf("gpt-4o-transcribe","whisper-1"),parseModels(openAiJson,"speech",false,speechByName=true).map { it.id })

    // The profile decides the switch: this is the call discovery makes with the answer it got.
    @Test fun theModelListOfANamedSpeechHostKeepsOnlyWhisper() {
        val groq = profile("https://api.groq.com/openai/v1")
        assertEquals(listOf("distil-whisper-large-v3-en","whisper-large-v3","whisper-large-v3-turbo"),parseModelList(groq,groqJson).models.map { it.id })
        assertEquals(listOf("gpt-4o-transcribe","whisper-1"),parseModelList(profile("https://api.openai.com/v1"),openAiJson).models.map { it.id })
        assertEquals(5,parseModelList(profile("https://llm.example.com/v1"),groqJson).models.size)
        assertEquals(5,parseModelList(profile("https://api.groq.com/openai/v1",role="text"),groqJson).models.size)
    }

    @Test fun aTextListAndACustomHostKeepEverything() {
        assertEquals(5,parseModels(groqJson,"text",false,speechByName=true).size)
        assertEquals(5,parseModels(groqJson,"speech",false,speechByName=false).size)
    }

    @Test fun aSpeechListWithNoMatchingIdFallsBackToTheFullList() =
        assertEquals(2,parseModels("""{"data":[{"id":"voice-a"},{"id":"voice-b"}]}""","speech",false,speechByName=true).size)

    @Test fun theSpeechByNameRuleIsAnExactHostRule() {
        for (host in listOf("api.openai.com","api.groq.com","api.together.ai","api.together.xyz","API.Groq.com.")) assertTrue(host,profile("https://$host/v1").listsSpeechByName())
        for (host in listOf("llm.example.com","api.groq.com.evil.com","groq.com","notapi.openai.com")) assertFalse(host,profile("https://$host/v1").listsSpeechByName())
    }

    // The picker's second line is the id with the same cleaning as every name; it is left out when the name already says it.
    @Test fun thePickerSecondLineHasTextDirectionCharactersRemoved() {
        assertEquals("mx",modelIdLine(DiscoveredModel("m\u202ex","Name")))
        assertEquals("mx",modelIdLine(DiscoveredModel("m\u0007x","Name")))
        assertNull(modelIdLine(DiscoveredModel("mx","mx")))
    }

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
        assertEquals("https://generativelanguage.googleapis.com/v1beta/models?pageSize=1000", gemini.asProfile(Task.POLISH, "discovery").modelsUrl())
        val claude = Connection("c", "Claude", ConnectionKind.ANTHROPIC, "https://api.anthropic.com/v1")
        assertEquals("https://api.anthropic.com/v1/models?limit=1000", claude.asProfile(Task.POLISH, "discovery").modelsUrl())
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

    // OkHttp keeps a trailing dot on the host. One spelling rule, applied wherever the app decides "is this OpenRouter" or "is this Deepgram's own host".
    @Test fun normalizedHostLowercasesAndDropsOneTrailingDot() {
        assertEquals("openrouter.ai", normalizedHost("OpenRouter.AI."))
        assertEquals("openrouter.ai", normalizedHost("openrouter.ai"))
        assertEquals("openrouter.ai.", normalizedHost("openrouter.ai.."))
        assertNull(normalizedHost(null))
    }

    @Test fun theDottedSpellingOfOpenRouterGetsTheSameTreatmentAsThePlainOne() {
        for (url in listOf("https://openrouter.ai./api/v1", "https://OpenRouter.AI./api/v1")) for (role in listOf("speech", "text")) {
            val p = profile(url, role)
            assertTrue(url, p.isOpenRouter())
            assertTrue(url, p.hasPublicModelList())
            assertEquals(profile("https://openrouter.ai/api/v1", role).modelsUrl().substringAfter("/models"), p.modelsUrl().substringAfter("/models"))
            val r = modelListRequest(p, secret)
            assertNull("$url $role", r.header("Authorization"))
            assertTrue(r.headers.none { (_, v) -> v.contains(secret) })
        }
    }

    @Test fun theDottedSpellingOfADeepgramHostIsDeepgramsOwnHost() {
        for (host in DeepgramSpeechEngine.HOSTS) {
            assertTrue(host, ProviderProfile("d", "Deepgram", "speech", "deepgram", "https://$host/v1", "nova-3").isDeepgramHost())
            assertTrue("$host.", ProviderProfile("d", "Deepgram", "speech", "deepgram", "https://$host./v1", "nova-3").isDeepgramHost())
        }
        assertFalse(ProviderProfile("d", "Deepgram", "speech", "deepgram", "https://api.deepgram.com.evil.example/v1", "nova-3").isDeepgramHost())
        assertFalse(ProviderProfile("d", "Deepgram", "speech", "transcription", "https://api.deepgram.com./v1", "nova-3").isDeepgramHost())
    }

    @Test fun aLookAlikeHostOrOneWithUserInfoIsNotTheProvider() {
        for (url in listOf("https://openrouter.ai.evil.example/api/v1", "https://openrouter.ai..evil.example/api/v1", "https://api.openrouter.ai./v1", "https://notopenrouter.ai./v1",
            "https://openrouter.ai@evil.example/api/v1", "https://openrouter.ai.@evil.example/api/v1", "https://evil.example/openrouter.ai./api/v1")) {
            assertFalse(url, profile(url).isOpenRouter())
            assertFalse(url, profile(url).hasPublicModelList())
        }
        for (url in listOf("https://api.deepgram.com.evil.example/v1", "https://api.deepgram.com@evil.example/v1", "https://deepgram.com./v1", "https://evil.example/api.deepgram.com./v1"))
            assertFalse(url, ProviderProfile("d", "Deepgram", "speech", "deepgram", url, "nova-3").isDeepgramHost())
        assertEquals("Bearer $secret", listRequest("https://openrouter.ai.evil.example/api/v1").header("Authorization"))
    }

    @Test fun theKeyCheckFallbackTreatsTheDottedSpellingLikeThePlainOne() {
        fun c(url: String, kind: ConnectionKind = ConnectionKind.OPENAI_COMPATIBLE) = Connection("c", "Mine", kind, url, false, false, null)
        for (url in listOf("https://openrouter.ai./api/v1", "https://OpenRouter.ai./api/v1")) {
            assertEquals(url, "OpenRouter", keyCheckPresetFor(c(url))?.title)
            val spec = KeyCheck.specFor(c(url))!!
            assertEquals(url, KeyCheck.url(c("https://openrouter.ai/api/v1"), spec, keyCheckPresetFor(c("https://openrouter.ai/api/v1")), true), KeyCheck.url(c(url), spec, keyCheckPresetFor(c(url)), true))
        }
        assertEquals("Deepgram", keyCheckPresetFor(c("https://api.eu.deepgram.com./v1", ConnectionKind.DEEPGRAM))?.title)
        val target = KeyCheck.url(c("https://openrouter.ai./api/v1"), KeyCheckSpec.OPENROUTER, keyCheckPresetFor(c("https://openrouter.ai./api/v1")), true)
        assertEquals("openrouter.ai", target?.host)
        // Look alikes and user info still get no fallback and no key check address.
        for (url in listOf("https://openrouter.ai.evil.example/api/v1", "https://openrouter.ai..evil.example/api/v1", "https://openrouter.ai@evil.example/api/v1"))
            assertNull(url, keyCheckPresetFor(c(url))?.keyCheck)
        val withUserInfo = c("https://user:pw@openrouter.ai./api/v1")
        assertNull(KeyCheck.url(withUserInfo, KeyCheckSpec.OPENROUTER, keyCheckPresetFor(withUserInfo), true))
    }

    // A trailing dot is no reason to refuse an address: a stored connection or a paired server at such an address must keep working.
    @Test fun anAddressWithATrailingDotStillValidatesAndStillCountsAsPrivate() {
        for (url in listOf("https://nas.local./v1", "https://Gpu.Lan./v1")) {
            Connection("c", "Mine", ConnectionKind.OPENAI_COMPATIBLE, url, false, true, null).validate("")
            val p = profile(url)
            p.validate("")
            assertTrue(url, p.isPrivateStep())
            assertTrue(url, Connection("c", "Mine", ConnectionKind.OPENAI_COMPATIBLE, url, false, true, null).isPrivate())
        }
        assertTrue(PrivateNetwork.isPrivateHost("nas.local."))
        assertTrue(PrivateNetwork.isPrivateHost("Gpu.Lan."))
    }

    // The paired server screen's Test is the list request, and a token check there. Its token goes with the request even when the address is on a provider's host.
    @Test fun thePairedServerKeepsItsTokenWhateverTheAddress() {
        for (url in listOf("https://openrouter.ai/api/v1", "https://openrouter.ai./api/v1", "https://OpenRouter.ai/api/v1")) {
            val paired = ProviderProfile(PAIRED_SERVER_ID, "My GPU server", "speech", "transcription", url, "m")
            assertFalse(url, paired.hasPublicModelList())
            assertEquals(url, "Bearer $secret", modelListRequest(paired, secret).header("Authorization"))
            assertNull("an ordinary profile there carries none", modelListRequest(paired.copy(id = "other"), secret).header("Authorization"))
        }
        val pairedLan = ProviderProfile(PAIRED_SERVER_ID, "My GPU server", "speech", "transcription", "https://nas.local/v1", "m")
        assertEquals("Bearer $secret", modelListRequest(pairedLan, secret).header("Authorization"))
    }
}

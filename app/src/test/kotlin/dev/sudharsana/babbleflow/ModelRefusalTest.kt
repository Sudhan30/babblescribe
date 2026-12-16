package dev.sudharsana.babbleflow

import dev.sudharsana.babbleflow.ModelRefusal.Service
import dev.sudharsana.babbleflow.ModelRefusal.Service.DEEPGRAM
import dev.sudharsana.babbleflow.ModelRefusal.Service.GEMINI
import dev.sudharsana.babbleflow.ModelRefusal.Service.OPENAI_STYLE
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The strict rule for a refused model (ADR-0017 section 4) as a table: each row is a status, a service, the step's own model id, an error body
 * and the answer. The rows are the spec an iOS app copies. Bodies follow the shapes the services send (an OpenAI style error object, Gemini's
 * `error.message` with a numeric code, Deepgram's `err_code` and `err_msg`, a FastAPI style `detail`, an HTML page).
 */
class ModelRefusalTest {
    private data class Case(val name: String, val status: Int, val model: String, val body: String, val refused: Boolean, val service: Service = OPENAI_STYLE)

    private val groq = "whisper-large-v3"
    private val turbo = "whisper-large-v3-turbo"
    private val contextLength = """{"error":{"message":"This model's maximum context length is 4097 tokens. However, you requested 5000 tokens.","type":"invalid_request_error","param":"messages","code":"context_length_exceeded"}}"""
    private val dataPolicy = """{"error":{"message":"No endpoints found matching your data policy (Free model publication). Configure: https://openrouter.ai/settings/privacy","code":404}}"""

    private val cases = listOf(
        // Never a refusal.
        Case("maximum context length 400", 400, "llama-3.3-70b-versatile", contextLength, false),
        Case("maximum context length even with param model", 400, "m", """{"error":{"message":"This model's maximum context length is 8192 tokens","param":"model","code":"context_length_exceeded"}}""", false),
        Case("maximum context length even with model_not_found", 404, "m", """{"error":{"message":"The model m maximum context length","code":"model_not_found"}}""", false),
        Case("data policy 404 says model but does not name the step's model", 404, "openai/whisper-large-v3", dataPolicy.replace("data policy (Free", "data policy for this model (Free"), false),
        Case("data policy 404 that names the step's model", 404, "openai/whisper-large-v3", """{"error":{"message":"No endpoints found for openai/whisper-large-v3 matching your data policy (Free model publication).","code":404}}""", false),
        Case("guardrail 404 that names the step's model", 404, groq, """{"error":{"message":"Blocked by your guardrail settings for $groq","code":404}}""", false),
        Case("no allowed providers 404 that names the step's model", 404, groq, """{"error":{"message":"No allowed providers are available for $groq","code":404}}""", false),
        Case("data policy answer with model_not_found", 404, groq, """{"error":{"message":"Your data policy blocks this","code":"model_not_found"}}""", false),
        Case("data policy 404", 404, "meta-llama/llama-3.3-70b-instruct", dataPolicy, false),
        Case("language 400 names the model", 400, "whisper-1", """{"error":{"message":"Unsupported language xx for model whisper-1","param":"language"}}""", false),
        Case("language 400 with model_not_found code", 400, "whisper-1", """{"error":{"message":"The model whisper-1 does not support this language","code":"model_not_found","param":"language"}}""", false),
        Case("html 404", 404, groq, "<html><body>404 model $groq not found</body></html>", false),
        Case("plain text 404", 404, groq, "model $groq not found", false),
        Case("empty body", 404, groq, "", false),
        Case("json null", 404, groq, "null", false),
        Case("json array", 404, groq, """[{"error":{"code":"model_not_found"}}]""", false),
        Case("truncated json", 404, groq, """{"error":{"code":"model_not""", false),
        Case("404 without a signal", 404, groq, """{"error":{"message":"Not found"}}""", false),
        Case("404 says model, names none", 404, groq, """{"error":{"message":"Invalid model"}}""", false),
        Case("400 says model, no code or param", 400, groq, """{"error":{"message":"Invalid model"}}""", false),
        Case("422 with no signal", 422, groq, """{"error":{"message":"Check the model, language and WAV format"}}""", false),
        Case("422 FastAPI detail list that mentions model", 422, groq, """{"detail":[{"loc":["body","model"],"msg":"field required","type":"value_error.missing"}]}""", false),
        Case("422 names the model but is not a 404", 422, groq, """{"error":{"message":"The model $groq failed"}}""", false),
        Case("400 names the model but is not a 404", 400, groq, """{"error":{"message":"The model $groq failed"}}""", false),
        Case("code in another case is not model_not_found", 404, groq, """{"error":{"code":"Model_Not_Found"}}""", false),
        Case("code that only starts with model_not_found", 404, groq, """{"error":{"code":"model_not_found_yet"}}""", false),
        Case("param models is not model", 400, groq, """{"error":{"param":"models"}}""", false),
        Case("param as a number", 400, groq, """{"error":{"param":5}}""", false),
        // A refusal is a client error: a busy or failing service is not a service that refused the model, whatever its body says.
        Case("429 with param model", 429, groq, """{"error":{"param":"model"}}""", false),
        Case("429 with model_not_found", 429, groq, """{"error":{"code":"model_not_found"}}""", false),
        Case("429 naming the model", 429, groq, """{"error":{"message":"Rate limit for $groq"}}""", false),
        Case("500 with model_not_found", 500, groq, """{"error":{"code":"model_not_found"}}""", false),
        Case("500 with param model", 500, groq, """{"error":{"param":"model"}}""", false),
        Case("502 with model_not_found", 502, groq, """{"error":{"code":"model_not_found"}}""", false),
        Case("503 with param model", 503, groq, """{"error":{"param":"model"}}""", false),
        Case("599 with model_not_found", 599, groq, """{"error":{"code":"model_not_found"}}""", false),
        Case("200 with model_not_found is not a failed call", 200, groq, """{"error":{"code":"model_not_found"}}""", false),
        Case("302 with param model", 302, groq, """{"error":{"param":"model"}}""", false),
        Case("Gemini 429 with model_not_found", 429, "gemini-3.5-flash-lite", """{"error":{"code":"model_not_found"}}""", false, GEMINI),
        Case("Deepgram 503 that names the model", 503, "nova-3", """{"err_code":"X","err_msg":"Model nova-3 not found"}""", false, DEEPGRAM),
        Case("500 mentioning the model", 500, groq, """{"error":{"message":"model $groq crashed"}}""", false),
        Case("a blank model id names nothing", 404, "", """{"error":{"message":"anything"}}""", false),
        Case("a spaces only model id names nothing", 404, "   ", """{"error":{"message":"anything at all"}}""", false),
        Case("Gemini 400 that mentions the model", 400, "gemini-3.5-flash-lite", """{"error":{"code":400,"message":"The model gemini-3.5-flash-lite is bad","status":"INVALID_ARGUMENT"}}""", false, GEMINI),
        Case("Gemini 404 for another model", 404, "gemini-3.5-flash-lite", """{"error":{"code":404,"message":"models/gemini-9 is not found for API version v1beta","status":"NOT_FOUND"}}""", false, GEMINI),
        Case("Deepgram 422 that names the model", 422, "nova-3", """{"err_code":"X","err_msg":"Model nova-3 failed"}""", false, DEEPGRAM),
        Case("Deepgram legacy no such combination", 400, "nova-3", """{"err_code":"Bad Request","err_msg":"Bad Request: No such model/language/tier combination found.","request_id":"u"}""", false, DEEPGRAM),
        Case("Deepgram language 400 names the model", 400, "nova-3", """{"err_code":"INVALID_QUERY_PARAMETER","err_msg":"Language xx is not supported by model nova-3"}""", false, DEEPGRAM),
        Case("Deepgram 500 that names the model", 500, "nova-3", """{"err_code":"X","err_msg":"Model nova-3 crashed"}""", false, DEEPGRAM),
        Case("err_msg is read for Deepgram only", 400, "nova-3", """{"err_code":"X","err_msg":"Model nova-3 not found"}""", false, OPENAI_STYLE),
        // Signal 1: a 404 that names the step's model.
        Case("404 message names the model", 404, "openai/whisper-large-v3", """{"error":{"message":"No endpoints found for openai/whisper-large-v3.","code":404}}""", true),
        Case("404 detail names the model", 404, groq, """{"detail":"Model $groq not found"}""", true),
        Case("404 message names the model in quotes", 404, groq, """{"error":{"message":"The model `$groq` does not exist"}}""", true),
        Case("404 message names the model at the very start and end", 404, groq, """{"error":{"message":"$groq"}}""", true),
        Case("404 param names the model", 404, groq, """{"error":{"message":"not found","param":"$groq"}}""", true),
        // Signal 2 and 3.
        Case("model_not_found 404", 404, groq, """{"error":{"message":"The model `x` does not exist","type":"invalid_request_error","code":"model_not_found"}}""", true),
        Case("model_not_found 400", 400, groq, """{"error":{"code":"model_not_found"}}""", true),
        Case("model_not_found 422", 422, groq, """{"error":{"code":"model_not_found"}}""", true),
        Case("400 with param model", 400, groq, """{"error":{"message":"Invalid model","param":"model"}}""", true),
        Case("422 with param model", 422, groq, """{"error":{"param":"model"}}""", true),
        Case("401 with model_not_found: a project without access to the model", 401, groq, """{"error":{"code":"model_not_found"}}""", true),
        Case("403 with model_not_found: a project without access to the model", 403, groq, """{"error":{"code":"model_not_found"}}""", true),
        Case("409 with model_not_found: any other 4xx counts", 409, groq, """{"error":{"code":"model_not_found"}}""", true),
        Case("404 with param model", 404, groq, """{"error":{"param":"model"}}""", true),
        Case("401 with param model", 401, groq, """{"error":{"param":"model"}}""", true),
        Case("403 with param model", 403, groq, """{"error":{"param":"model"}}""", true),
        Case("model_not_found with a blank model id", 404, "", """{"error":{"code":"model_not_found"}}""", true),
        // Signal 4: Gemini.
        Case("Gemini 404 names the model", 404, "gemini-3.5-flash-lite", """{"error":{"code":404,"message":"models/gemini-3.5-flash-lite is not found for API version v1beta, or is not supported for generateContent. Call ListModels to see the list of available models and their supported methods.","status":"NOT_FOUND"}}""", true, GEMINI),
        Case("Gemini 404 names a model stored with its models/ prefix", 404, "models/gemini-3.5-flash-lite", """{"error":{"code":404,"message":"models/gemini-3.5-flash-lite is not found","status":"NOT_FOUND"}}""", true, GEMINI),
        Case("Gemini 404 names the bare id", 404, "models/gemini-3.5-flash-lite", """{"error":{"code":404,"message":"gemini-3.5-flash-lite is not found"}}""", true, GEMINI),
        // Signal 5: Deepgram.
        Case("Deepgram 400 err_msg names the model", 400, "nova-9", """{"err_code":"INVALID_QUERY_PARAMETER","err_msg":"Invalid model: nova-9","request_id":"u"}""", true, DEEPGRAM),
        Case("Deepgram 404 err_msg names the model", 404, "nova-9", """{"err_code":"NOT_FOUND","err_msg":"The model nova-9 was not found"}""", true, DEEPGRAM),
        // One id that begins another: the whole id must be named.
        Case("body names the longer id, step has the shorter", 404, groq, """{"error":{"message":"Model $turbo not found"}}""", false),
        Case("body names the shorter id, step has the longer", 404, turbo, """{"error":{"message":"Model $groq not found"}}""", false),
        Case("body names the shorter id and ends the sentence", 404, groq, """{"error":{"message":"Model $groq."}}""", true),
        Case("body names both ids", 404, groq, """{"error":{"message":"$turbo and $groq are gone"}}""", true),
        Case("body names the longer id with a free suffix", 404, groq, """{"error":{"message":"Model $groq:free not found"}}""", false),
        Case("body names a vendor prefixed id, step has the bare one", 404, groq, """{"error":{"message":"No endpoints for openai/$groq."}}""", false),
        Case("a dotted version is another id", 404, "gpt-4", """{"error":{"message":"The model gpt-4.1 does not exist"}}""", false),
        Case("the same id closing a sentence", 404, "gpt-4", """{"error":{"message":"The model does not exist: gpt-4."}}""", true),
        Case("the id followed by a colon and a space", 404, "gpt-4", """{"error":{"message":"gpt-4: not found"}}""", true),
        Case("an id inside a longer word", 404, "nova", """{"error":{"message":"Innovation unavailable"}}""", false),
    )

    @Test fun `the table of real error shapes`() {
        for (c in cases) assertEquals(c.name, c.refused, ModelRefusal.strict(c.status, c.body, c.model, c.service))
    }

    @Test fun `the table covers refused and not refused rows of every signal`() {
        assertTrue(cases.count { it.refused } >= 15 && cases.count { !it.refused } >= 40)
        assertEquals("every case name is unique", cases.size, cases.map { it.name }.toSet().size)
    }

    @Test fun `the maximum context length body is not a refusal on any service or status`() {
        for (service in Service.entries) for (status in listOf(400, 404, 422)) {
            assertFalse("$service $status", ModelRefusal.strict(status, contextLength, "llama-3.3-70b-versatile", service))
        }
    }

    @Test fun `it never throws on hostile input`() {
        val deep = "[".repeat(5000) + "]".repeat(5000)
        val hostile = listOf(
            deep, """{"error":""" + deep + "}", "{".repeat(4000), "\u0000\u0001", "x".repeat(200_000), """{"error":"model_not_found"}""",
            """{"error":{"code":null,"param":null,"message":null},"detail":null}""", """{"error":{"message":{"a":["model"]}}}""",
        )
        for (body in hostile) for (service in Service.entries) {
            for (status in listOf(0, 400, 404, 422, 500, -1, Int.MAX_VALUE)) {
                ModelRefusal.strict(status, body, "model", service) // must not throw; the answer is not asserted
            }
        }
        assertFalse(ModelRefusal.strict(404, """{"error":"model_not_found"}""", "m"))
    }

    @Test fun `signals 2 and 3 count at any 4xx status except 429 and never at another status`() {
        val code = """{"error":{"code":"model_not_found"}}"""
        val param = """{"error":{"param":"model"}}"""
        for (status in 400..499) for (body in listOf(code, param)) {
            assertEquals("$status $body", status != 429, ModelRefusal.strict(status, body, groq))
        }
        for (status in listOf(100, 200, 204, 301, 302, 399, 500, 501, 502, 503, 504, 599, 600, 0, -1)) for (body in listOf(code, param)) {
            assertFalse("$status $body", ModelRefusal.strict(status, body, groq))
        }
    }

    @Test fun `jsonError is a yes or no about the shape of the answer`() {
        assertTrue(ModelRefusal.jsonError("""{"error":{"message":"x"}}"""))
        assertTrue(ModelRefusal.jsonError("""{"error":"x"}"""))
        assertTrue(ModelRefusal.jsonError("""{"detail":"x"}"""))
        assertTrue(ModelRefusal.jsonError("""{"detail":[{"msg":"x"}]}"""))
        assertTrue(ModelRefusal.jsonError("""{"err_code":"X","err_msg":"y"}"""))
        assertTrue(ModelRefusal.jsonError("""{"category":"c","message":"m"}"""))
        for (body in listOf("", "<html>{\"error\":1}</html>", "Not Found", "null", "[]", """[{"error":{}}]""", """{"status":"not found"}""", """{"error":null}""", "{".repeat(4000), "[".repeat(5000))) {
            assertFalse(body.take(40), ModelRefusal.jsonError(body))
        }
    }
}

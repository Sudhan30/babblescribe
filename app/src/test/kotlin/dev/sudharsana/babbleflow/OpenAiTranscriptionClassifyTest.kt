package dev.sudharsana.babbleflow

import okhttp3.Headers
import org.junit.Assert.*
import org.junit.Test

class OpenAiTranscriptionClassifyTest {
    private val now=1_700_000_000_000L
    private fun classify(status:Int,body:String="",headers:Headers=Headers.headersOf(),model:String="")=
        OpenAiTranscriptionEngine.classify(status,headers,body,now,model=model)

    private data class Row(val status:Int,val body:String,val kind:FailureKind,val delivery:Delivery)

    @Test fun `every status maps to its kind and delivery`() {
        val quotaBody="""{"error":{"code":"insufficient_quota","message":"x"}}"""
        listOf(
            Row(401,"",FailureKind.KEY_REJECTED,Delivery.NOT_SENT),
            Row(403,"",FailureKind.KEY_REJECTED,Delivery.NOT_SENT),
            Row(401,"""{"error":{"code":"invalid_api_key"}}""",FailureKind.KEY_REJECTED,Delivery.NOT_SENT),
            Row(401,quotaBody,FailureKind.QUOTA_EXHAUSTED,Delivery.NOT_SENT),
            Row(402,"",FailureKind.QUOTA_EXHAUSTED,Delivery.NOT_SENT),
            Row(429,"",FailureKind.RATE_LIMITED,Delivery.NOT_SENT),
            Row(429,quotaBody,FailureKind.QUOTA_EXHAUSTED,Delivery.NOT_SENT),
            Row(413,"",FailureKind.TOO_LONG,Delivery.NOT_SENT),
            Row(400,"",FailureKind.BAD_REQUEST,Delivery.NOT_SENT),
            Row(422,"",FailureKind.BAD_REQUEST,Delivery.NOT_SENT),
            Row(408,"",FailureKind.SERVER_ERROR,Delivery.MAYBE_PROCESSED),
            Row(500,"",FailureKind.SERVER_ERROR,Delivery.MAYBE_PROCESSED),
            Row(503,"",FailureKind.SERVER_ERROR,Delivery.MAYBE_PROCESSED),
        ).forEach {row->
            val out=classify(row.status,row.body)
            assertEquals("${row.status} ${row.body}",row.kind,out.kind)
            assertEquals("${row.status} ${row.body}",row.delivery,out.delivery)
            assertEquals(row.status,out.status)
        }
    }

    @Test fun `a key note for a named connection replaces the pairing words only when given`() {
        assertEquals("Key rejected by Groq",OpenAiTranscriptionEngine.classify(401,Headers.headersOf(),"",now,OpenAiTranscriptionEngine.keyRejectedBy(" Groq ")).note)
        assertEquals("Server rejected the pairing token",classify(403).note)
        assertEquals(40+"Key rejected by ".length,OpenAiTranscriptionEngine.keyRejectedBy("x".repeat(90)).length)
    }

    @Test fun `modelHint is the strict refusal rule, not any error that says model`() {
        // The loose rule counted each of these. None is a refused model.
        assertFalse("maximum context length",classify(400,"""{"error":{"message":"This model's maximum context length is 4097 tokens","param":"messages","code":"context_length_exceeded"}}""",model="llama-3.3-70b-versatile").modelHint)
        assertFalse("data policy",classify(404,"""{"error":{"message":"No endpoints found matching your data policy for this model","code":404}}""",model="openai/whisper-large-v3").modelHint)
        assertFalse("language",classify(400,"""{"error":{"message":"Unsupported language xx for model whisper-1","param":"language"}}""",model="whisper-1").modelHint)
        assertFalse("says model, no code or param",classify(400,"""{"error":{"message":"Invalid model"}}""",model="m").modelHint)
        assertFalse("a 404 that names none",classify(404,"""{"detail":"Model x not found"}""",model="y").modelHint)
        assertFalse("a 422 with no signal",classify(422,"""{"error":{"message":"Check the model"}}""",model="m").modelHint)
        assertFalse("html",classify(404,"<html>model</html>",model="m").modelHint)
        assertFalse("401 is never a model problem",classify(401,"""{"error":{"message":"model"}}""",model="model").modelHint)
        assertFalse(classify(500,"""{"error":{"message":"model crashed"}}""",model="model").modelHint)
        assertFalse("no step model given: only the code and param signals can count",classify(404,"""{"detail":"Model x not found"}""").modelHint)
        // The five signals that do count, on the OpenAI style engine.
        assertTrue(classify(404,"""{"detail":"Model x not found"}""",model="x").modelHint)
        assertTrue(classify(404,"""{"error":{"code":"model_not_found"}}""",model="x").modelHint)
        assertTrue(classify(400,"""{"error":{"message":"Invalid model","param":"model"}}""",model="x").modelHint)
        assertTrue(classify(422,"""{"error":{"param":"model"}}""").modelHint)
    }

    @Test fun `a refused model keeps the kind, the delivery and the words of any other 4xx`() {
        val refused=classify(404,"""{"error":{"code":"model_not_found"}}""",model="x")
        val plain=classify(404,"""{"error":{"message":"Not found"}}""",model="x")
        assertEquals(plain.copy(modelHint=true),refused)
        assertEquals(FailureKind.BAD_REQUEST,refused.kind);assertEquals("Transcription server returned HTTP 404",refused.note)
        assertNull("only the flow executor names a step",refused.stepId)
    }

    @Test fun `legacy user messages are unchanged`() {
        assertEquals("Server rejected the pairing token",classify(401).note)
        assertEquals("Server rejected the pairing token",classify(403).note)
        assertEquals("GPU busy. Try again in a moment",classify(429).note)
        assertEquals("Recording is too long",classify(413).note)
        assertEquals("Check the selected model, language and WAV format",classify(422).note)
        assertEquals("Transcription server returned HTTP 400",classify(400).note)
        assertEquals("Transcription server returned HTTP 502",classify(502).note)
    }

    @Test fun `quota codes are found in error code, error type and detail status`() {
        assertEquals(FailureKind.QUOTA_EXHAUSTED,classify(429,"""{"error":{"code":"insufficient_quota"}}""").kind)
        assertEquals(FailureKind.QUOTA_EXHAUSTED,classify(429,"""{"error":{"type":"Credits_Exhausted"}}""").kind)
        assertEquals(FailureKind.QUOTA_EXHAUSTED,classify(401,"""{"detail":{"status":"quota_exceeded"}}""").kind)
        assertEquals(FailureKind.QUOTA_EXHAUSTED,classify(429,"""{"error":{"code":"free_limit_exceeded"}}""").kind)
    }

    @Test fun `plain rate limit codes and unreadable bodies are not quota`() {
        assertEquals(FailureKind.RATE_LIMITED,classify(429,"""{"error":{"code":"rate_limit_exceeded"}}""").kind)
        assertEquals(FailureKind.RATE_LIMITED,classify(429,"not json").kind)
        assertEquals(FailureKind.RATE_LIMITED,classify(429,"""{"error":"quota"}""").kind)
        assertEquals(FailureKind.KEY_REJECTED,classify(401,"""{"error":{"code":null}}""").kind)
    }

    @Test fun `Retry-After as seconds`() {
        assertEquals(1500L,classify(429,headers=Headers.headersOf("Retry-After","1.5")).retryAfterMs)
        assertEquals(30_000L,classify(429,headers=Headers.headersOf("Retry-After"," 30 ")).retryAfterMs)
        assertEquals(0L,classify(429,headers=Headers.headersOf("Retry-After","-4")).retryAfterMs)
    }

    @Test fun `Retry-After as an HTTP date`() {
        val date="Tue, 14 Nov 2023 22:13:40 GMT"  // 1_700_000_020_000 ms
        assertEquals(20_000L,classify(429,headers=Headers.headersOf("Retry-After",date)).retryAfterMs)
        assertEquals(0L,classify(429,headers=Headers.headersOf("Retry-After","Tue, 14 Nov 2023 22:13:00 GMT")).retryAfterMs)
    }

    @Test fun `missing or garbage Retry-After is null and other statuses ignore it`() {
        assertNull(classify(429).retryAfterMs)
        assertNull(classify(429,headers=Headers.headersOf("Retry-After","soon")).retryAfterMs)
        assertNull(classify(503,headers=Headers.headersOf("Retry-After","5")).retryAfterMs)
    }
}

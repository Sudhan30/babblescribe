package dev.sudharsana.babbleflow

import org.junit.Assert.*
import org.junit.Test
import dev.sudharsana.babbleflow.CleanupProviderConfig.Provider as P

class ProviderUsageTest {
    private fun parse(p: P?, json: String) = ProviderUsage.parse(p, json, null)

    @Test fun `openai style chat reads prompt and completion tokens and no cost`() {
        val u = parse(P.OPENAI_COMPATIBLE, """{"choices":[],"usage":{"prompt_tokens":120,"completion_tokens":45,"total_tokens":165}}""")
        assertEquals(ProviderUsage(120, 45, null), u)
    }

    @Test fun `openrouter cost in USD becomes micro USD`() {
        assertEquals(ProviderUsage(10, 5, 1_234), parse(P.OPENAI_COMPATIBLE, """{"usage":{"prompt_tokens":10,"completion_tokens":5,"cost":0.001234}}"""))
        assertEquals(0L, parse(P.OPENAI_COMPATIBLE, """{"usage":{"cost":0}}""").costMicros)
        assertEquals(1_500_000L, parse(P.OPENAI_COMPATIBLE, """{"usage":{"cost":1.5}}""").costMicros)
        assertEquals(1L, parse(P.OPENAI_COMPATIBLE, """{"usage":{"cost":0.0000005}}""").costMicros)     // rounds half up
    }

    @Test fun `groq chat reads tokens and ignores a cost field it does not report`() {
        val u = parse(P.GROQ, """{"usage":{"prompt_tokens":80,"completion_tokens":20,"queue_time":0.01,"cost":9}}""")
        assertEquals(ProviderUsage(80, 20, null), u)
    }

    @Test fun `anthropic reads input and output tokens`() {
        val u = parse(P.ANTHROPIC, """{"content":[],"usage":{"input_tokens":300,"output_tokens":60,"cache_read_input_tokens":5}}""")
        assertEquals(ProviderUsage(300, 60, null), u)
    }

    @Test fun `responses api reads input and output tokens`() {
        assertEquals(ProviderUsage(7, 3, null), parse(P.OPENAI_RESPONSES, """{"output":[],"usage":{"input_tokens":7,"output_tokens":3,"total_tokens":10}}"""))
    }

    @Test fun `gemini reads usageMetadata and counts thinking tokens as output`() {
        assertEquals(ProviderUsage(11, 22, null), parse(P.GEMINI, """{"candidates":[],"usageMetadata":{"promptTokenCount":11,"candidatesTokenCount":22,"totalTokenCount":33}}"""))
        assertEquals(ProviderUsage(11, 40, null), parse(P.GEMINI, """{"usageMetadata":{"promptTokenCount":11,"candidatesTokenCount":22,"thoughtsTokenCount":18}}"""))
        assertEquals(ProviderUsage(11, 18, null), parse(P.GEMINI, """{"usageMetadata":{"promptTokenCount":11,"thoughtsTokenCount":18}}"""))
    }

    @Test fun `only the fields of the named protocol are read`() {
        val anthropicBody = """{"usage":{"input_tokens":1,"output_tokens":2}}"""
        assertEquals(ProviderUsage.NONE, parse(P.OPENAI_COMPATIBLE, anthropicBody))
        assertEquals(ProviderUsage.NONE, parse(P.GEMINI, anthropicBody))
        assertEquals(ProviderUsage.NONE, parse(P.GROQ, """{"usageMetadata":{"promptTokenCount":1}}"""))
    }

    @Test fun `the paired server reports no usage`() {
        assertEquals(ProviderUsage.NONE, parse(null, """{"usage":{"prompt_tokens":5,"completion_tokens":5,"cost":1}}"""))
    }

    @Test fun `missing or malformed usage never throws and gives nothing`() {
        for (body in listOf("", "not json", "[]", "null", "{", """{"usage":null}""", """{"usage":[]}""", """{"usage":"12"}""", """{"usage":{}}""", """{"choices":[]}""",
            """{"usage":{"prompt_tokens":"12","completion_tokens":true}}""", """{"usage":{"prompt_tokens":null,"completion_tokens":[1]}}""",
            """{"usage":{"prompt_tokens":{"n":1}}}"""))
            for (p in P.entries) assertEquals("$p $body", ProviderUsage.NONE, parse(p, body))
    }

    @Test fun `negative values are dropped but valid siblings are kept`() {
        assertEquals(ProviderUsage(null, 9, null), parse(P.OPENAI_COMPATIBLE, """{"usage":{"prompt_tokens":-1,"completion_tokens":9,"cost":-0.5}}"""))
    }

    @Test fun `huge or non finite values are dropped`() {
        val u = parse(P.OPENAI_COMPATIBLE, """{"usage":{"prompt_tokens":99999999999999999999,"completion_tokens":1e400,"cost":1e30}}""")
        assertEquals(ProviderUsage.NONE, u)
        // Exactly at the cap is kept, one past it is not.
        assertEquals(ProviderUsage.MAX_TOKENS, parse(P.ANTHROPIC, """{"usage":{"input_tokens":${ProviderUsage.MAX_TOKENS}}}""").inputTokens)
        assertNull(parse(P.ANTHROPIC, """{"usage":{"input_tokens":${ProviderUsage.MAX_TOKENS + 1}}}""").inputTokens)
        assertEquals(ProviderUsage.MAX_COST_MICROS, parse(P.OPENAI_COMPATIBLE, """{"usage":{"cost":100}}""").costMicros)
        assertNull(parse(P.OPENAI_COMPATIBLE, """{"usage":{"cost":100.01}}""").costMicros)
        // A sum of two sane Gemini figures can still pass the cap.
        assertNull(parse(P.GEMINI, """{"usageMetadata":{"candidatesTokenCount":${ProviderUsage.MAX_TOKENS},"thoughtsTokenCount":1}}""").outputTokens)
    }

    @Test fun `a body past the parse limit is not parsed`() {
        val padding = "x".repeat(1_000_001)
        assertEquals(ProviderUsage.NONE, parse(P.ANTHROPIC, """{"p":"$padding","usage":{"input_tokens":1}}"""))
    }

    @Test fun `fractional token counts are truncated and zero is a real zero`() {
        assertEquals(ProviderUsage(12, 0, null), parse(P.ANTHROPIC, """{"usage":{"input_tokens":12.9,"output_tokens":0}}"""))
    }
}

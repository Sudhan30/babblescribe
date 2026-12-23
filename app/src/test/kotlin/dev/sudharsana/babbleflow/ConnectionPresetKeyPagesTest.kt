package dev.sudharsana.babbleflow

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.junit.Assert.*
import org.junit.Test

/** Key pages, shapes and checks on the presets (guided connect, PR 1): https on the provider's own domain, none on local or custom presets, titles frozen. */
class ConnectionPresetKeyPagesTest {
    /** The preset titles are identifiers: restores look presets up by title. Changing one is a breaking change. */
    private val frozenTitles = listOf(
        "OpenRouter", "Groq", "OpenAI", "ElevenLabs", "Sarvam", "Together", "Deepgram", "Google Gemini", "Anthropic / Claude", "OpenAI Responses",
        "Ollama / Local Llama", "Local Whisper server", "My GPU / compatible speech server", "Custom OpenAI compatible", "Custom Responses API", "Custom Anthropic Messages API",
    )

    /** The one registrable domain each cloud preset's key page may live on. It is not derived from baseUrl: a key page often sits on another site than the API. */
    private val providerDomains = mapOf(
        "OpenRouter" to "openrouter.ai", "Groq" to "groq.com", "OpenAI" to "openai.com", "OpenAI Responses" to "openai.com", "ElevenLabs" to "elevenlabs.io",
        "Sarvam" to "sarvam.ai", "Together" to "together.ai", "Deepgram" to "deepgram.com", "Google Gemini" to "google.com", "Anthropic / Claude" to "claude.com",
    )
    private val cloud = providerDomains.keys
    private val localOrCustom = listOf("Ollama / Local Llama", "Local Whisper server", "My GPU / compatible speech server", "Custom OpenAI compatible", "Custom Responses API", "Custom Anthropic Messages API")

    @Test fun `preset titles equal the frozen list`() {
        assertEquals(frozenTitles, CONNECTION_PRESETS.map { it.title })
    }

    @Test fun `every key page that is set is https on its own provider's domain`() {
        for (preset in CONNECTION_PRESETS.filter { it.keyPage.isNotBlank() }) {
            val url = preset.keyPage.toHttpUrlOrNull()
            assertNotNull("${preset.title}: a valid address", url)
            assertTrue("${preset.title}: https", url!!.isHttps)
            val domains = providerDomains[preset.title]
            assertNotNull("${preset.title} has a key page but is not a cloud preset", domains)
            val allowed = domains!!
            assertTrue("${preset.title}: ${url.host} is not on $allowed", url.host == allowed || url.host.endsWith(".$allowed"))
            assertTrue("${preset.title}: no credentials, query or fragment", url.username.isEmpty() && url.password.isEmpty() && url.query == null && url.fragment == null)
        }
    }

    @Test fun `every cloud preset has a key page`() {
        for (title in cloud) assertTrue(title, CONNECTION_PRESETS.first { it.title == title }.keyPage.isNotBlank())
    }

    /** console.anthropic.com answers with a redirect to the Claude Platform (checked 2026-12-22). */
    @Test fun `the Anthropic key page is the page the old address leads to`() {
        assertEquals("https://platform.claude.com/keys/api-keys", CONNECTION_PRESETS.first { it.title == "Anthropic / Claude" }.keyPage)
    }

    @Test fun `no key page points at babblescribe`() {
        for (preset in CONNECTION_PRESETS) assertFalse(preset.title, preset.keyPage.contains("babblescribe", ignoreCase = true))
    }

    @Test fun `local and custom presets have no key page, shape or check`() {
        for (title in localOrCustom) {
            val preset = CONNECTION_PRESETS.first { it.title == title }
            assertEquals(title, "", preset.keyPage)
            assertNull(title, preset.keyShape)
            assertNull(title, preset.keyCheck)
        }
    }

    @Test fun `every preset with a check is a cloud preset on an https address`() {
        for (preset in CONNECTION_PRESETS.filter { it.keyCheck != null }) {
            assertTrue(preset.title, preset.title in cloud)
            assertTrue(preset.title, preset.baseUrl.startsWith("https://"))
        }
    }

    @Test fun `key shapes match their own provider's key and warn about no other preset's key`() {
        val samples = mapOf("OpenRouter" to "sk-or-v1-abc", "Groq" to "gsk_abc", "Anthropic / Claude" to "sk-ant-api03-abc", "Google Gemini" to "AIzaSyABC")
        for ((title, sample) in samples) {
            val preset = CONNECTION_PRESETS.first { it.title == title }
            assertTrue(title, preset.keyShape!!.containsMatchIn(sample))
            for ((otherTitle, otherSample) in samples.filterKeys { it != title }) assertFalse("$title shape matches $otherTitle", preset.keyShape!!.containsMatchIn(otherSample))
        }
    }

    @Test fun `key patterns avoid the regex flags ICU rejects`() {
        for (preset in CONNECTION_PRESETS) assertFalse(preset.title, preset.keyShape?.pattern?.contains("(?U") == true)
    }
}

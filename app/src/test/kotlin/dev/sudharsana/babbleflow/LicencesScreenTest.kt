package dev.sudharsana.babbleflow

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class LicencesScreenTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test fun `every bundled legal document ships in the APK assets`() {
        for (doc in LEGAL_DOCUMENTS) {
            val text = readLegalAsset(context, doc.asset)
            assertTrue("${doc.asset} is missing or empty", text.length > 200 && text != context.getString(R.string.l10n_set_licences_unavailable))
        }
    }

    @Test fun `NOTICE names both upstream copyright holders`() {
        val notice = readLegalAsset(context, "legal/NOTICE")
        assertTrue(notice.contains("OpenWhispr contributors (EdiBianco)")) // brand-legacy
        assertTrue(notice.contains("Pol Avec (kafkasl)"))
    }

    @Test fun `NOTICE lists every downloadable polishing model by its exact URL and the LiteRT LM library`() {
        val notice = readLegalAsset(context, "legal/NOTICE")
        assertTrue(notice.contains("POLISHING MODELS"))
        for (model in LocalPolishModels.ALL) for (url in model.urls) assertTrue("NOTICE does not list ${model.id} at $url", notice.contains(url))
        assertTrue(notice.contains("com.google.ai.edge.litertlm"))
    }

    @Test fun `generated third party library list is bundled and not empty`() {
        val json = readLegalAsset(context, LIBRARIES_ASSET)
        val count = org.json.JSONObject(json).getJSONArray("libraries").length()
        assertTrue("expected generated libraries, got $count", count > 20)
    }

    @Test fun `the not affiliated line names every third party service`() {
        val line = context.getString(R.string.l10n_set_licences_not_affiliated)
        for (name in listOf("ElevenLabs", "OpenAI", "OpenRouter", "Groq", "Anthropic", "Google")) assertTrue(name, line.contains(name))
        assertEquals("BabbleScribe is not affiliated with ElevenLabs, OpenAI, OpenRouter, Groq, Anthropic or Google.", line)
    }

    @Test fun `in English the rows read exactly as they did before they moved to resources`() {
        val rows = LEGAL_DOCUMENTS.map { it.title(context) to it.supporting(context) }
        assertEquals(listOf(
            "BabbleScribe licence" to "Apache License 2.0",
            "Notices and attributions" to "Upstream projects, fonts and speech models",
            "Inter font licence" to "SIL Open Font License 1.1",
            "sherpa-onnx licence" to "Apache License 2.0",
            "ONNX Runtime licence" to "MIT License",
            "ONNX Runtime third party notices" to "Open source code inside the library",
            "LiteRT LM third party notices" to "Open source code inside the library",
            "pyannote segmentation licence" to "MIT License, speaker labels",
            "Nemotron licence" to "OpenMDW License 1.1, speech model",
            "3D-Speaker CAM++ licence" to "Apache License 2.0, speaker labels",
        ), rows)
        assertEquals("Licence text unavailable.", context.getString(R.string.l10n_set_licences_unavailable))
    }

    @Test fun `licences is a registered route under settings`() {
        assertEquals(Routes.LICENCES, Routes.resolve("licences"))
        assertEquals(listOf(Routes.SETTINGS), Routes.parents(Routes.LICENCES))
    }

    @Test fun `unresolved library names show the module without changing its licence`() {
        val raw = """{"libraries":[{"uniqueId":"javax.annotation:javax.annotation-api","name":"${'$'}{extension.name} API","artifactVersion":"1.3.2","licenses":["CDDL"]}]}"""
        val library = org.json.JSONObject(libraryDisplayJson(raw)).getJSONArray("libraries").getJSONObject(0)
        assertEquals("javax.annotation:javax.annotation-api", library.getString("name"))
        assertEquals("1.3.2", library.getString("artifactVersion"))
        assertEquals("CDDL", library.getJSONArray("licenses").getString(0))
    }
}

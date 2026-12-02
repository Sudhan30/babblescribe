package dev.sudharsana.babbleflow

import androidx.compose.ui.res.stringResource
import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import com.mikepenz.aboutlibraries.ui.compose.m3.LibrariesContainer
import com.mikepenz.aboutlibraries.Libs
import dev.sudharsana.babbleflow.ui.components.GroupStyle
import dev.sudharsana.babbleflow.ui.components.ListRow
import dev.sudharsana.babbleflow.ui.components.Section
import dev.sudharsana.babbleflow.ui.theme.Spacing

/** One bundled legal document: asset path and the row title. */
internal data class LegalDocument(val title: String, val supporting: String, val asset: String)

internal val LEGAL_DOCUMENTS = listOf(
    LegalDocument("BabbleScribe licence", "Apache License 2.0", "legal/LICENSE"),
    LegalDocument("Notices and attributions", "Upstream projects, fonts and speech models", "legal/NOTICE"),
    LegalDocument("Inter font licence", "SIL Open Font License 1.1", "legal/licenses/Inter-OFL.txt"),
    LegalDocument("sherpa-onnx licence", "Apache License 2.0", "legal/licenses/sherpa-onnx-Apache-2.0.txt"),
    LegalDocument("ONNX Runtime licence", "MIT License", "legal/licenses/onnxruntime-MIT.txt"),
    LegalDocument("pyannote segmentation licence", "MIT License, speaker labels", "legal/licenses/pyannote-segmentation-MIT.txt"),
    LegalDocument("Nemotron licence", "OpenMDW License 1.1, speech model", "legal/licenses/OpenMDW-1.1.txt"),
    LegalDocument("3D-Speaker CAM++ licence", "Apache License 2.0, speaker labels", "legal/licenses/sherpa-onnx-Apache-2.0.txt"),
)

/** Shown at the top of the licences screen. Keep in step with the README. */
internal const val NOT_AFFILIATED = "BabbleScribe is not affiliated with ElevenLabs, OpenAI, OpenRouter, Groq, Anthropic or Google."

internal const val LIBRARIES_ASSET = "legal/aboutlibraries.json"

internal fun readLegalAsset(c: Context, path: String): String =
    runCatching { c.assets.open(path).bufferedReader().use { it.readText() } }.getOrDefault("Licence text unavailable.")

/** Replace unresolved POM display names with their actual module ID; keep all legal fields intact. */
internal fun libraryDisplayJson(raw: String): String {
    val json = JsonGuard.objectValue(raw)
    val libraries = json.optJSONArray("libraries") ?: return raw
    for (index in 0 until libraries.length()) {
        val library = libraries.getJSONObject(index)
        if (library.optString("name").contains("\${")) {
            library.optString("uniqueId").takeIf { it.isNotBlank() }?.let { library.put("name", it) }
        }
    }
    return json.toString()
}

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
/** The app's own licence and notices, then every bundled library with its licence (generated at build time). */
@Composable internal fun LicencesScreen(c: Context) {
    val libraries = remember {
        runCatching { Libs.Builder().withJson(libraryDisplayJson(readLegalAsset(c, LIBRARIES_ASSET))).build() }.getOrNull()
    }
    LibrariesContainer(
        libraries = libraries,
        modifier = Modifier.fillMaxSize(),
        header = { legalHeader(c) },
    )
}

private fun LazyListScope.legalHeader(c: Context) {
    item {
        Column(Modifier.padding(horizontal = Spacing.gutter, vertical = Spacing.s16)) {
            Section(stringResource(R.string.app_name), style = GroupStyle.Primary) {
                LEGAL_DOCUMENTS.forEachIndexed { index, doc ->
                    var open by remember { mutableStateOf(false) }
                    ListRow(
                        doc.title, supporting = doc.supporting, onClick = { open = !open },
                        divider = !open && index < LEGAL_DOCUMENTS.lastIndex,
                    )
                    if (open) {
                        val text = remember(doc.asset) { readLegalAsset(c, doc.asset) }
                        Text(
                            text, Modifier.padding(vertical = Spacing.s12),
                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            Text(
                NOT_AFFILIATED, Modifier.padding(top = Spacing.section),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Section(stringResource(R.string.l10n_set_licences_libraries), Modifier.padding(top = Spacing.section), style = GroupStyle.Primary) {}
        }
    }
}

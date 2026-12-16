package dev.sudharsana.babbleflow

import androidx.compose.ui.res.stringResource
import android.content.Context
import androidx.annotation.StringRes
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import com.mikepenz.aboutlibraries.ui.compose.m3.LibrariesContainer
import com.mikepenz.aboutlibraries.Libs
import dev.sudharsana.babbleflow.ui.components.GroupStyle
import dev.sudharsana.babbleflow.ui.components.ListRow
import dev.sudharsana.babbleflow.ui.components.Section
import dev.sudharsana.babbleflow.ui.theme.Spacing

/**
 * One bundled legal document: asset path, and the row title and description read from resources in the phone's language.
 * A [paged] document is too large for one Text: its row opens [LegalTextDialog], which reads it off the main thread and lists it in chunks.
 */
internal class LegalDocument(val title: (Context) -> String, val supporting: (Context) -> String, val asset: String, val paged: Boolean = false)

/** Project and licence names are names: they go into the resource sentence as written. */
private fun licenceOf(name: String): (Context) -> String = { it.getString(R.string.l10n_set_licences_doc_of, name) }
private fun fontLicenceOf(name: String): (Context) -> String = { it.getString(R.string.l10n_set_licences_font_of, name) }
private fun resource(@StringRes id: Int): (Context) -> String = { it.getString(id) }
private fun literal(name: String): (Context) -> String = { name }
private fun thirdPartyOf(name: String): (Context) -> String = { it.getString(R.string.l10n_set_licences_third_party_of, name) }
private fun withSpeakers(licence: String): (Context) -> String = { it.getString(R.string.l10n_set_licences_with_speakers, licence) }
private fun withSpeechModel(licence: String): (Context) -> String = { it.getString(R.string.l10n_set_licences_with_speech_model, licence) }

internal val LEGAL_DOCUMENTS = listOf(
    LegalDocument(licenceOf("BabbleScribe"), literal("Apache License 2.0"), "legal/LICENSE"),
    LegalDocument(resource(R.string.l10n_set_licences_notices), resource(R.string.l10n_set_licences_notices_sub), "legal/NOTICE"),
    LegalDocument(fontLicenceOf("Inter"), literal("SIL Open Font License 1.1"), "legal/licenses/Inter-OFL.txt"),
    LegalDocument(licenceOf("sherpa-onnx"), literal("Apache License 2.0"), "legal/licenses/sherpa-onnx-Apache-2.0.txt"),
    LegalDocument(licenceOf("ONNX Runtime"), literal("MIT License"), "legal/licenses/onnxruntime-MIT.txt"),
    // ThirdPartyNotices.txt of the ONNX Runtime version inside the sherpa-onnx AAR, byte for byte. OnnxRuntimeNoticeTest keeps it equal to the pinned release.
    LegalDocument(thirdPartyOf("ONNX Runtime"), resource(R.string.l10n_set_licences_third_party_sub), ONNXRUNTIME_NOTICE_ASSET, paged = true),
    // THIRD_PARTY_NOTICE.txt from the litertlm-android AAR, byte for byte (about 2.25 MB). ThirdPartyNoticeTest keeps it equal to the pinned AAR.
    LegalDocument(thirdPartyOf("LiteRT LM"), resource(R.string.l10n_set_licences_third_party_sub), LITERTLM_NOTICE_ASSET, paged = true),
    LegalDocument(licenceOf("pyannote segmentation"), withSpeakers("MIT License"), "legal/licenses/pyannote-segmentation-MIT.txt"),
    LegalDocument(licenceOf("Nemotron"), withSpeechModel("OpenMDW License 1.1"), "legal/licenses/OpenMDW-1.1.txt"),
    LegalDocument(licenceOf("3D-Speaker CAM++"), withSpeakers("Apache License 2.0"), "legal/licenses/sherpa-onnx-Apache-2.0.txt"),
)

internal const val LIBRARIES_ASSET = "legal/aboutlibraries.json"
internal const val ONNXRUNTIME_NOTICE_ASSET = "legal/licenses/onnxruntime-THIRD_PARTY_NOTICE.txt"
internal const val LITERTLM_NOTICE_ASSET = "legal/licenses/litertlm-THIRD_PARTY_NOTICE.txt"

internal fun readLegalAsset(c: Context, path: String): String =
    runCatching { c.assets.open(path).bufferedReader().use { it.readText() } }.getOrDefault(c.getString(R.string.l10n_set_licences_unavailable))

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
                // The paged document that is open, by asset path, so a rotation keeps it open.
                var pagedAsset by rememberSaveable { mutableStateOf<String?>(null) }
                LEGAL_DOCUMENTS.forEachIndexed { index, doc ->
                    var open by remember { mutableStateOf(false) }
                    ListRow(
                        doc.title(c), Modifier.testTag("legal-row-${doc.asset.substringAfterLast('/')}"), supporting = doc.supporting(c),
                        // Every description wraps: one line cut it at a large font on a narrow screen.
                        supportingMaxLines = Int.MAX_VALUE, onClick = { if (doc.paged) pagedAsset = doc.asset else open = !open },
                        divider = !open && index < LEGAL_DOCUMENTS.lastIndex,
                    )
                    if (doc.paged && pagedAsset == doc.asset) LegalTextDialog(c, doc) { pagedAsset = null }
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
                stringResource(R.string.l10n_set_licences_not_affiliated), Modifier.padding(top = Spacing.section),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Section(stringResource(R.string.l10n_set_licences_libraries), Modifier.padding(top = Spacing.section), style = GroupStyle.Primary) {}
        }
    }
}

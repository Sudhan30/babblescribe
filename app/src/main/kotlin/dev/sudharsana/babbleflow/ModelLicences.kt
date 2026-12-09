package dev.sudharsana.babbleflow

import androidx.compose.ui.res.stringResource
import android.content.Context
import androidx.annotation.RawRes
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import dev.sudharsana.babbleflow.ui.components.GroupStyle
import dev.sudharsana.babbleflow.ui.components.ListRow
import dev.sudharsana.babbleflow.ui.components.Section
import dev.sudharsana.babbleflow.ui.components.SettingsColumn
import dev.sudharsana.babbleflow.ui.theme.Spacing
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The licence of each polishing model, as text that ships inside the app (design polish-model-choice section 4.5). Nothing is fetched: the texts live
 * in `res/raw`, so they read the same offline.
 */
internal object ModelLicences {
    /** The short name shown in the model sheet and the Model licences list. */
    fun name(licence: LocalPolishLicence): String = when (licence) {
        LocalPolishLicence.APACHE_2 -> "Apache License 2.0"
        LocalPolishLicence.LFM_OPEN -> "LFM Open License"
    }

    /** The raw resource that holds the full text. The LFM entry is a placeholder: no model under it ships, so nothing reaches it. */
    @RawRes fun rawRes(licence: LocalPolishLicence): Int = when (licence) {
        LocalPolishLicence.APACHE_2 -> R.raw.license_apache_2_0
        LocalPolishLicence.LFM_OPEN -> R.raw.license_lfm_open_unused
    }

    fun text(c: Context, licence: LocalPolishLicence): String =
        runCatching { c.resources.openRawResource(rawRes(licence)).bufferedReader().use { it.readText() } }.getOrDefault(c.getString(R.string.l10n_set_licences_unavailable))

    /** The catalog models whose files are on this phone, in speed order. Reads files: call it off the main thread. */
    fun downloaded(c: Context, downloader: LocalModelDownloader = LocalModelDownloader(c.filesDir, java.io.File(c.cacheDir, "litertlm"))): List<LocalPolishModel> =
        LocalPolishModels.ALL.sortedBy { it.speedRank }.filter { downloader.isReady(it) }
}

/** Settings, About, Model licences: each polishing model on this phone with its licence text, opened by a tap. */
@Composable internal fun ModelLicencesScreen(c: Context) {
    var models by remember { mutableStateOf<List<LocalPolishModel>?>(null) }
    LaunchedEffect(Unit) { models = withContext(Dispatchers.IO) { ModelLicences.downloaded(c) } }
    val list = models ?: return
    SettingsColumn {
        if (list.isEmpty()) {
            Text(
                stringResource(R.string.l10n_set_model_licences_empty), Modifier.testTag("model-licences-empty"),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            Section(stringResource(R.string.l10n_set_polish_models), style = GroupStyle.Primary) {
                list.forEachIndexed { i, model ->
                    var open by remember { mutableStateOf(false) }
                    ListRow(
                        model.displayName, Modifier.testTag("model-licence-${model.id}"), supporting = ModelLicences.name(model.licence),
                        onClick = { open = !open }, divider = !open && i < list.lastIndex,
                    )
                    if (open) {
                        val text = remember(model.licence) { ModelLicences.text(c, model.licence) }
                        Text(
                            text, Modifier.padding(vertical = Spacing.s12).testTag("model-licence-text-${model.id}"),
                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace), color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

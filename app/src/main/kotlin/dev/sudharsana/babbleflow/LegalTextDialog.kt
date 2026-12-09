package dev.sudharsana.babbleflow

import android.content.Context
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.res.stringResource
import dev.sudharsana.babbleflow.ui.components.AppTopBar
import dev.sudharsana.babbleflow.ui.components.FullScreenDialog
import dev.sudharsana.babbleflow.ui.theme.Spacing
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Lines per list item: small enough that one item is cheap to lay out, large enough that the 2.25 MB notice is about 2,100 items, not 42,000. */
internal const val LEGAL_CHUNK_LINES = 20

/**
 * The text of a bundled legal asset as chunks of [LEGAL_CHUNK_LINES] lines, exactly as shipped (the line breaks stay). Reads the file: call it off the
 * main thread. An unreadable asset gives one chunk that says so.
 */
internal fun readLegalChunks(c: Context, path: String): List<String> =
    runCatching { c.assets.open(path).bufferedReader().use { it.readLines() }.chunked(LEGAL_CHUNK_LINES).map { it.joinToString("\n") } }
        .getOrDefault(listOf(c.getString(R.string.l10n_set_licences_unavailable)))

/**
 * A large legal document on its own screen. The file is read on the IO dispatcher and shown in a lazy list, never as one Text, so opening it does not
 * freeze the screen and scrolling only lays out what is on screen. The text itself is the library's own and is never localised.
 */
@Composable internal fun LegalTextDialog(c: Context, doc: LegalDocument, onClose: () -> Unit) {
    val chunks by produceState<List<String>?>(null, doc.asset) { value = withContext(Dispatchers.IO) { readLegalChunks(c, doc.asset) } }
    FullScreenDialog(onClose) {
        Scaffold(
            modifier = Modifier.testTag("legal-text-dialog"),
            containerColor = MaterialTheme.colorScheme.background,
            contentWindowInsets = WindowInsets.safeDrawing,
            topBar = { AppTopBar(doc.title(c), onBack = onClose, backDescription = c.getString(R.string.sheet_back), titleMaxLines = 4) },
        ) { padding ->
            val list = chunks
            if (list == null) {
                Box(Modifier.padding(padding).fillMaxSize().testTag("legal-text-loading"), contentAlignment = Alignment.Center) {
                    Text(stringResource(R.string.step_loading), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            } else {
                LazyColumn(
                    Modifier.padding(padding).fillMaxSize().testTag("legal-text-list"),
                    contentPadding = PaddingValues(horizontal = Spacing.gutter, vertical = Spacing.s16),
                ) {
                    itemsIndexed(list, key = { index, _ -> index }) { _, chunk ->
                        Text(
                            chunk,
                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

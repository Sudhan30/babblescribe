package dev.sudharsana.babbleflow.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import dev.sudharsana.babbleflow.R
import dev.sudharsana.babbleflow.ui.theme.BabbleScribe
import dev.sudharsana.babbleflow.ui.theme.Spacing

/** Breaks a dash separated key into lines of three groups so it never wraps in the middle of a group. */
internal fun keyLines(text: String): String = text.split("-").chunked(3).joinToString("-\n") { it.joinToString("-") }

/** A monospace block for a code or key. When [masked] the characters are replaced by dots of the same count. */
@Composable internal fun KeyBlock(text: String, modifier: Modifier = Modifier, masked: Boolean = false) {
    Surface(
        modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.small,
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(1.dp, BabbleScribe.colors.hairline),
    ) {
        val hidden = stringResource(R.string.key_block_hidden)
        // Masked: say "Hidden", never the bullet characters. Never selectable: a system copy would put the key on the clipboard
        // without the sensitive flag. The Copy button next to it is the only copy path (it flags the clip and clears it later).
        Text(
            if (masked) keyLines(text).map { if (it == '-' || it == '\n') it else '•' }.joinToString("") else keyLines(text),
            Modifier.padding(Spacing.s16).then(if (masked) Modifier.clearAndSetSemantics { contentDescription = hidden } else Modifier),
            style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}

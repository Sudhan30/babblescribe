package dev.sudharsana.babbleflow

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import dev.sudharsana.babbleflow.ui.components.GroupStyle
import dev.sudharsana.babbleflow.ui.components.InlineStatus
import dev.sudharsana.babbleflow.ui.components.NavRow
import dev.sudharsana.babbleflow.ui.components.Section
import dev.sudharsana.babbleflow.ui.components.SettingsColumn
import dev.sudharsana.babbleflow.ui.components.StatusKind
import dev.sudharsana.babbleflow.ui.theme.Spacing

/** Settings, Writing: runs only when you ask for a draft or a rewrite. The connection saves the moment it is chosen. */
@Composable internal fun WritingSettingsScreen(c: Context, prefs: SharedPreferences, revision: Int) {
    var version by remember { mutableStateOf(0) }
    var dialog by remember { mutableStateOf("") }
    var message by remember { mutableStateOf("") }
    var messageKind by remember { mutableStateOf(StatusKind.Success) }
    val connections = remember(revision, version) { Connections.all(c) }
    val writing = remember(revision, version) { WritingChoices.load(c) }
    // Read straight from the store: a connection id (blank for none) and its model.
    val textId = writing?.target.orEmpty()
    val textModel = writing?.model.orEmpty()
    val instructions = remember(revision) { settingsSummary(c, prefs).instructions }

    fun saveWriting(choice: WritingChoice?) {
        runCatching {
            WritingChoices.save(c, choice)
            messageKind = StatusKind.Success
            message = c.getString(R.string.settings_writing_saved, choice?.let { x -> connections.firstOrNull { it.id == x.target }?.name } ?: c.getString(R.string.settings_writing_paired_server))
        }.onFailure {
            messageKind = StatusKind.Problem
            message = it.message ?: c.getString(R.string.settings_writing_check)
        }
        version++
    }

    SettingsColumn {
        // The page title already says Writing, so the group carries no heading of its own.
        Section(label = "", style = GroupStyle.Quiet) {
            NavRow(
                c.getString(R.string.settings_writing_connection_title),
                remember(revision, version) { writingSummary(c) },
                { dialog = "connection" },
            )
            NavRow(c.getString(R.string.settings_writing_instructions_title), instructions, { dialog = "instructions" }, divider = false)
            Text(
                stringResource(R.string.settings_writing_note),
                Modifier.padding(vertical = Spacing.s12), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        InlineStatus(message, kind = messageKind)
    }
    if (dialog == "connection") WritingConnectionChooser(c, textId, textModel, { saveWriting(it) }, { dialog = "" })
    else if (dialog.isNotEmpty()) PreferencesDialog(c, prefs, dialog) { dialog = "" }
}

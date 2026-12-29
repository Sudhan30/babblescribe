package dev.sudharsana.babbleflow

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import dev.sudharsana.babbleflow.ui.components.AppSheet
import dev.sudharsana.babbleflow.ui.theme.Spacing

/**
 * The note's Tools sheet: the Keep my words chips and the rewrite tools ([content] hosts `NoteActions` and `TextTools`).
 *
 * Opening and closing only show or hide the sheet. A swipe, a tap on the scrim and Back call [onDismiss] and nothing else, and no tool starts
 * until the user taps its own button. The jobs live in the note page's `NoteToolsState`, so a running rewrite continues after the sheet closes.
 *
 * The sheet opens over the dock's Tools button, so a tool button can sit exactly where that button was. Touches are therefore swallowed until
 * the double tap timeout has passed ([rememberArmedAfterTap]): the second tap of a double tap on Tools can never start a paid request.
 */
@Composable internal fun NoteToolsSheet(onDismiss: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    val armed = rememberArmedAfterTap()
    AppSheet(onDismiss, Modifier.testTag("note-tools-sheet"), title = stringResource(R.string.note_tools), protectTaps = true) {
        Box(Modifier.fillMaxWidth()) {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Spacing.s12), content = content)
            if (!armed) {
                Box(
                    Modifier.matchParentSize().testTag("note-tools-guard").pointerInput(Unit) {
                        awaitPointerEventScope {
                            while (true) awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
                        }
                    },
                )
            }
        }
    }
}

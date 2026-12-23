package dev.sudharsana.babbleflow.ui.components

import androidx.compose.ui.res.stringResource
import dev.sudharsana.babbleflow.R
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation

/**
 * One labelled text input in the editorial style: hairline outline, accent focus ring, no tinted container.
 * [secret] masks the value and adds a show/hide control; [monospace] is for codes and keys. A revealed value is masked again when the screen stops.
 * With [revealable] false a secret stays masked and has no show control: for a value read back from storage.
 * A secret field has no undo or redo, which would bring back a value the field no longer holds.
 */
@Composable internal fun FormField(
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    hint: String = "",
    supporting: String? = null,
    secret: Boolean = false,
    revealable: Boolean = true,
    monospace: Boolean = false,
    singleLine: Boolean = true,
    minLines: Int = 1,
    enabled: Boolean = true,
    isError: Boolean = false,
    error: String? = null,
    numeric: Boolean = false,
    leadingIcon: (@Composable () -> Unit)? = null,
    trailingIcon: (@Composable () -> Unit)? = null,
    keyboardType: KeyboardType = when {
        secret -> KeyboardType.Password
        numeric -> KeyboardType.Number
        else -> KeyboardType.Text
    },
) {
    val revealState = remember(revealable) { mutableStateOf(false) }
    var reveal by revealState
    if (secret) {
        val lifecycle = LocalLifecycleOwner.current.lifecycle
        DisposableEffect(lifecycle, revealState) {
            val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_STOP) revealState.value = false }
            lifecycle.addObserver(observer)
            onDispose { lifecycle.removeObserver(observer) }
        }
    }
    val scheme = MaterialTheme.colorScheme
    val textStyle = MaterialTheme.typography.bodyLarge.let { if (monospace) it.copy(fontFamily = FontFamily.Monospace) else it }
    OutlinedTextField(
        value, onValueChange,
        modifier = modifier.fillMaxWidth().then(if (secret) Modifier.onPreviewKeyEvent(::isUndoOrRedo) else Modifier),
        enabled = enabled,
        isError = isError || error != null,
        leadingIcon = leadingIcon,
        label = { Text(label) },
        placeholder = if (hint.isNotEmpty()) ({ Text(hint) }) else null,
        supportingText = (error ?: supporting)?.let { message -> { Text(message) } },
        singleLine = singleLine,
        minLines = if (singleLine) 1 else minLines,
        textStyle = textStyle,
        shape = MaterialTheme.shapes.small,
        visualTransformation = if (secret && !reveal) PasswordVisualTransformation() else VisualTransformation.None,
        keyboardOptions = KeyboardOptions(autoCorrect = false, keyboardType = keyboardType),
        trailingIcon = if (secret && revealable) ({
            IconButton({ reveal = !reveal }, enabled = enabled) {
                Icon(if (reveal) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility, stringResource(if (reveal) R.string.secret_hide else R.string.secret_show))
            }
        }) else trailingIcon,
        colors = OutlinedTextFieldDefaults.colors(
            focusedBorderColor = scheme.primary,
            unfocusedBorderColor = scheme.outline,
            errorBorderColor = scheme.error,
            focusedLabelColor = scheme.primary,
            unfocusedLabelColor = scheme.onSurfaceVariant,
            focusedTextColor = scheme.onSurface,
            unfocusedTextColor = scheme.onSurface,
            cursorColor = scheme.primary,
            focusedPlaceholderColor = scheme.onSurfaceVariant,
            unfocusedPlaceholderColor = scheme.onSurfaceVariant,
            focusedSupportingTextColor = scheme.onSurfaceVariant,
            unfocusedSupportingTextColor = scheme.onSurfaceVariant,
        ),
    )
}

/** The undo and redo shortcuts: Ctrl or Meta with Z or Y, with or without Shift. */
private fun isUndoOrRedo(event: KeyEvent): Boolean = (event.isCtrlPressed || event.isMetaPressed) && (event.key == Key.Z || event.key == Key.Y)

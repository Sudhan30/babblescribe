package dev.sudharsana.babbleflow

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.LockOpen
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import dev.sudharsana.babbleflow.ui.theme.Spacing

/**
 * The On this phone only switch, one slim pill, 48 dp tall at least, on the keyboard above the mic and on Home. Filled teal only while on.
 * Home passes [line], the one tap explanation shown under the label; it is part of the switch's merged text, so the name is not said twice.
 */
@Composable internal fun PhoneOnlyPill(
    on: Boolean, onChange: (Boolean) -> Unit, modifier: Modifier = Modifier, locked: Boolean = false,
    line: String? = null, tag: String = "vk-phone-only",
) {
    val scheme = MaterialTheme.colorScheme
    val container = if (on) scheme.primary else scheme.surfaceVariant
    val content = if (on) scheme.onPrimary else scheme.onSurface
    val label = stringResource(R.string.vk_phone_only)
    val state = stringResource(if (on) R.string.vk_phone_only_on else R.string.vk_phone_only_off)
    Surface(
        modifier = modifier.fillMaxWidth().testTag(tag)
            // A locked phone may turn it on, never off: whoever holds it cannot lift the privacy.
            .toggleable(value = on, enabled = !(on && locked), role = Role.Switch, onValueChange = { if (PhoneOnly.mayChange(it, locked)) onChange(it) })
            .semantics { stateDescription = state },
        shape = MaterialTheme.shapes.large,
        color = container,
        contentColor = content,
    ) {
        Row(
            Modifier.defaultMinSize(minHeight = 48.dp).padding(horizontal = 12.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(if (on) Icons.Rounded.Lock else Icons.Rounded.LockOpen, null, Modifier.size(20.dp), tint = content)
            Column(Modifier.weight(1f).padding(vertical = if (line != null) Spacing.s8 else 0.dp)) {
                Text(label, style = MaterialTheme.typography.labelLarge, color = content, maxLines = 2)
                if (line != null) Text(line, style = MaterialTheme.typography.bodySmall, color = content, modifier = Modifier.testTag("phone-only-line"))
            }
            Switch(
                on, null, Modifier.testTag("phone-only-switch"),
                colors = SwitchDefaults.colors(
                    checkedTrackColor = scheme.onPrimary, checkedThumbColor = scheme.primary, checkedBorderColor = scheme.onPrimary,
                    uncheckedTrackColor = scheme.surfaceContainerHighest, uncheckedThumbColor = scheme.onSurfaceVariant, uncheckedBorderColor = scheme.outline,
                ),
            )
        }
    }
}

/** True when a Google account backup is connected: the one thing that still leaves the phone while the switch is on. Play build only. */
internal fun googleBackupConnected(c: android.content.Context): Boolean =
    runCatching { flavorCloudBackup(c)?.ui?.value?.mode == CloudBackupMode.ON }.getOrDefault(false)

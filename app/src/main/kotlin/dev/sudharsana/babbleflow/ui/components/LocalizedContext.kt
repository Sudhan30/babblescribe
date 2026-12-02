package dev.sudharsana.babbleflow.ui.components

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext

/**
 * The context for a composable that builds sentences with [Context.getString]. It reads the configuration first, so the caller recomposes when
 * the phone's language changes and never shows a stale string.
 */
@Composable internal fun localizedContext(): Context {
    LocalConfiguration.current
    return LocalContext.current
}

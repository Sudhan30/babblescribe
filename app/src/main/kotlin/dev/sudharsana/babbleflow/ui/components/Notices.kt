package dev.sudharsana.babbleflow.ui.components

import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarDuration
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import java.util.concurrent.CopyOnWriteArrayList

/**
 * One path for short user notices. While a [NoticeHost] is on screen they appear as a snackbar in the app's
 * own style; with no host (for example the floating mic service running without the app UI) they fall back
 * to a Toast so the message is never lost.
 */
internal object Notices {
    private val flow = MutableSharedFlow<String>(extraBufferCapacity = 8, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    /** The hosts on screen, oldest first. Only the last one shows a notice: the app root and an open FullScreenDialog both collect the flow. */
    private val hosts = CopyOnWriteArrayList<Any>()
    val messages: SharedFlow<String> = flow.asSharedFlow()

    fun post(context: Context, message: String) {
        if (hosts.isNotEmpty() && flow.tryEmit(message)) return
        Toast.makeText(context.applicationContext, message, Toast.LENGTH_SHORT).show()
    }

    internal fun attach(host: Any) { hosts.add(host) }
    internal fun detach(host: Any) { hosts.remove(host) }
    internal fun isTop(host: Any): Boolean = hosts.lastOrNull() === host
}

/** Place once at the app root, as the Scaffold's snackbarHost. */
@Composable internal fun NoticeHost(state: SnackbarHostState, modifier: Modifier = Modifier) {
    val token = remember { Any() }
    DisposableEffect(token) { Notices.attach(token); onDispose { Notices.detach(token) } }
    LaunchedEffect(state) {
        Notices.messages.collect { message ->
            if (!Notices.isTop(token)) return@collect
            // A newer notice replaces the one on screen instead of queueing behind it.
            state.currentSnackbarData?.dismiss()
            state.showSnackbar(message, duration = SnackbarDuration.Short)
        }
    }
    SnackbarHost(state, modifier.navigationBarsPadding()) { data ->
        Snackbar(
            data,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            shape = MaterialTheme.shapes.medium,
            containerColor = MaterialTheme.colorScheme.inverseSurface,
            contentColor = MaterialTheme.colorScheme.inverseOnSurface,
        )
    }
}

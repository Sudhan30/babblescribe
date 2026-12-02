package dev.sudharsana.babbleflow

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import dev.sudharsana.babbleflow.ui.components.TextAction
import dev.sudharsana.babbleflow.ui.theme.Spacing

/**
 * Design share-audio-in, Q5: a note shared with "On this phone or my server" stays kept off the cloud. Later tools that would send its words to a
 * cloud connection (Polish, Fix punctuation, Make concise, Summarize, Suggest title, the language tabs, Create draft, Transcribe again) add one
 * line first, with Send and Cancel. A phone or a paired server or a connection on the user's own network sends without it, and so does every note
 * that is not `shared_local`. This object is the one place that decides, so no tool decides alone.
 */
internal object SharedNoteSend {
    private const val MAX_NAME = 40

    /** Whether the note's source asks before a cloud send. Only `shared_local`. */
    fun applies(source: String?): Boolean = source != null && TranscriptSource.isKeptOffCloud(source)

    /** The destination as every other line names it, "Name (host)", or null when nothing outside the user's own network is addressed. */
    private fun place(name: String, baseUrl: String): String = "${name.trim().take(MAX_NAME).ifBlank { connectionHost(baseUrl) }} (${connectionHost(baseUrl)})"

    fun cloudName(profile: ProviderProfile?): String? = profile?.takeIf { !it.isPrivateStep() }?.let { place(it.name, it.baseUrl) }

    fun cloudName(connection: Connection?): String? = connection?.takeIf { SpeechSample.isCloud(it) }?.let { place(it.name, it.baseUrl) }

    /** The cloud connection a cleanup route sends to. A route on this phone, to the paired server or to an own network address names none. */
    fun cloudName(route: DictationCleanupRoute?): String? = when {
        route == null || route.onPhone || route.phoneModel -> null
        else -> cloudName(route.profile)
    }

    /** One destination or several, in one phrase. Null when there is none. */
    fun names(list: List<String>): String? = list.distinct().takeIf { it.isNotEmpty() }?.joinToString(", ")

    /** Whether the line must be answered before sending to [cloud] (null or blank for no cloud destination). */
    fun needsConfirm(source: String?, cloud: String?): Boolean = applies(source) && !cloud.isNullOrBlank()

    /** True when a send may go ahead for a destination checked again at send time: it is no cloud, or the one the user said yes to. */
    fun sameAsConfirmed(confirmed: String?, now: String?): Boolean = now.isNullOrBlank() || now == confirmed
}

/** The open question of one screen: what was asked and what to run when the user says Send. Null [pending] means nothing is asked. */
internal class SendConfirm {
    class Pending(val name: String, val run: () -> Unit)
    var pending by mutableStateOf<Pending?>(null)

    /** Runs [run] now, or asks first when [source] is `shared_local` and [cloud] names a cloud connection. */
    fun gate(source: String?, cloud: String?, run: () -> Unit) {
        if (SharedNoteSend.needsConfirm(source, cloud)) pending = Pending(cloud!!, run) else run()
    }
}

@Composable internal fun rememberSendConfirm(key: Any? = null): SendConfirm = remember(key) { SendConfirm() }

/** The line itself: the sentence, Send and Cancel. Nothing is drawn while nothing is asked. */
@Composable internal fun SendConfirmLine(confirm: SendConfirm, modifier: Modifier = Modifier) {
    val ask = confirm.pending ?: return
    key(ask) {
        // Send is not under the finger that tapped the tool for a moment: a double tap on the tool must not answer the question.
        val armed = rememberArmedAfterTap()
        Column(modifier.testTag("shared-send-line"), verticalArrangement = Arrangement.spacedBy(Spacing.s4)) {
            Text(stringResource(R.string.shared_local_confirm, ask.name), Modifier.testTag("shared-send-text"), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
            Row(horizontalArrangement = Arrangement.spacedBy(Spacing.s12)) {
                TextAction({ if (armed) { confirm.pending = null; ask.run() } }, Modifier.testTag("shared-send-yes"), enabled = armed) { Text(stringResource(R.string.shared_local_send)) }
                TextAction({ confirm.pending = null }, Modifier.testTag("shared-send-cancel")) { Text(stringResource(R.string.share_import_cancel)) }
            }
        }
    }
}

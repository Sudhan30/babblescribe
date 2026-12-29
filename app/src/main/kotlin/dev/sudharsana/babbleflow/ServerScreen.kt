@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
package dev.sudharsana.babbleflow

import androidx.compose.foundation.layout.FlowRow
import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.res.stringResource
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import dev.sudharsana.babbleflow.ui.components.AppProgress
import dev.sudharsana.babbleflow.ui.components.CardBody
import dev.sudharsana.babbleflow.ui.components.DialogText
import dev.sudharsana.babbleflow.ui.components.DisclosureRow
import dev.sudharsana.babbleflow.ui.components.EditorialDialog
import dev.sudharsana.babbleflow.ui.components.FormField
import dev.sudharsana.babbleflow.ui.components.GroupStyle
import dev.sudharsana.babbleflow.ui.components.InlineStatus
import dev.sudharsana.babbleflow.ui.components.LearnMoreSettings
import dev.sudharsana.babbleflow.ui.components.NavRow
import dev.sudharsana.babbleflow.ui.components.PrimaryButton
import dev.sudharsana.babbleflow.ui.components.SecondaryButton
import dev.sudharsana.babbleflow.ui.components.Section
import dev.sudharsana.babbleflow.ui.components.SettingsColumn
import dev.sudharsana.babbleflow.ui.components.StatusKind
import dev.sudharsana.babbleflow.ui.components.StatusLine
import dev.sudharsana.babbleflow.ui.components.StatusSegment
import dev.sudharsana.babbleflow.ui.components.SwitchRow
import dev.sudharsana.babbleflow.ui.theme.Spacing
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The facts under the "Your server is paired." headline, so "Paired" is not repeated; "Connected" appears after a successful test. */
internal fun serverStatusSegments(c: Context, paired: Boolean, connected: Boolean, model: String, polishing: Boolean): List<String> {
    if (!paired) return emptyList()
    return listOfNotNull(
        if (connected) c.getString(R.string.l10n_srv_seg_connected) else null,
        friendlyModelName(model),
        c.getString(if (polishing) R.string.l10n_srv_seg_pol_on else R.string.l10n_srv_seg_pol_off),
    )
}

/** The paired server offered to the consent sheet: its connection plus the model and language the pairing screen holds. */
private data class PairedJoin(val connection: Connection, val model: String, val language: String)

@Composable internal fun ServerScreen(c: Context, revision: Int, navigate: (String) -> Unit) {
    val pairing = remember { runCatching { PairedServer.capture(c) }.getOrNull() }
    val initial = pairing?.first ?: ServerConfig()
    val initialName = remember { Connections.get(c, PAIRED_SERVER_ID)?.name ?: "My GPU server" }
    var name by remember { mutableStateOf(initialName) }
    var address by remember { mutableStateOf(initial.baseUrl) }
    var token by remember { mutableStateOf(pairing?.second.orEmpty()) }
    // The token in storage.
    var storedToken by remember { mutableStateOf(pairing?.second.orEmpty()) }
    // False while the field holds the stored token, so it is never shown. It turns on once the field is emptied or a pairing code replaces it. The
    // system's own paste over the token does not turn it on.
    var tokenRevealable by remember { mutableStateOf(pairing?.second.isNullOrEmpty()) }
    var model by remember { mutableStateOf(initial.model) }
    var language by remember { mutableStateOf(initial.language) }
    var http by remember { mutableStateOf(Distribution.allowPlainHttp && initial.allowHttp) }
    var advanced by remember { mutableStateOf(http) }
    var paste by remember { mutableStateOf(false) }
    var code by remember { mutableStateOf("") }
    // The address the token in the field belongs to. A new origin must not inherit the token: Test connection would send it to the new host.
    var tokenAddress by remember { mutableStateOf(initial.baseUrl) }
    var tokenCleared by remember { mutableStateOf(false) }
    fun setToken(value: String) {
        token = value
        if (value.isEmpty()) tokenRevealable = true
        // The stored token back in the field, however it got there, stays hidden. Typed or pasted, it belongs to the address in the form like any other.
        if (storedToken.isNotEmpty() && value.contains(storedToken)) tokenRevealable = false
    }
    // Shown inside the paste dialog. A fixed line only: the code holds the key, so neither it nor the parser's message is ever echoed.
    var importError by remember { mutableStateOf("") }
    val refusedHttp = remember { Distribution.needsHttps(initial.baseUrl) }
    var message by remember { mutableStateOf(if (refusedHttp) c.getString(R.string.l10n_srv_refused_http) else "") }
    var messageKind by remember { mutableStateOf(if (refusedHttp) StatusKind.Problem else StatusKind.Neutral) }
    var loading by remember { mutableStateOf(false) }
    var connected by remember { mutableStateOf(false) }
    var saved by remember { mutableStateOf(pairing != null) }
    var forgetting by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    var removing by remember { mutableStateOf(false) }
    var saveVersion by remember { mutableStateOf(0) }
    val polishing = remember(revision, saveVersion) { PolishFlows.load(c).let { it.enabled && it.steps.firstOrNull { step -> step.enabled }?.target == PAIRED_SERVER_ID } }

    fun profile() = ProviderProfile(PAIRED_SERVER_ID, name.trim(), "speech", "transcription", address.trim(), model.trim(), language.trim(), http)

    fun runTest() {
        scope.launch {
            runCatching {
                val p = profile()
                p.validate(token.trim())
                loading = true
                messageKind = StatusKind.Neutral
                message = c.getString(R.string.l10n_srv_connecting)
                // The person's own test of this address and token, which may be a server forgotten a moment ago.
                PairedForgets.allow(p.baseUrl, token)
                val ids = discoverModels(p, token.trim()).map { it.id }
                connected = true
                if (p.model in ids) {
                    messageKind = StatusKind.Success
                    message = c.getString(R.string.l10n_srv_connected_enabled)
                } else {
                    messageKind = StatusKind.Problem
                    message = c.getString(R.string.l10n_srv_connected_not_enabled)
                }
            }.onFailure {
                connected = false
                messageKind = StatusKind.Problem
                message = pairedProblem(c, it, R.string.l10n_srv_cannot_reach)
            }
            loading = false
        }
    }

    var joining by remember { mutableStateOf<PairedJoin?>(null) }
    joining?.let { join -> AddToFlowDialog(c, join.connection, join.model, join.language) { joining = null } }

    fun runSave() {
        runCatching {
            val p = profile()
            p.validate(token.trim())
            Connections.requireName(c, Connection(PAIRED_SERVER_ID, p.name, ConnectionKind.PAIRED, p.baseUrl))
            val offer = Connections.pairServer(c, p.name, p.baseUrl, token, p.allowHttp, p.model, p.language)
            if (offer) joining = Connections.get(c, PAIRED_SERVER_ID)?.let { PairedJoin(it, p.model, p.language) }
            // First Run's "My own server" finishes only now, with the server really saved.
            FirstRun.completeSaved(c.appPrefs(), FirstRunChoice.SERVER)
            saved = true
            tokenAddress = address
            tokenCleared = false
            // What was typed is now a stored token.
            storedToken = token.trim()
            tokenRevealable = token.isEmpty()
            saveVersion++
            messageKind = StatusKind.Success
            message = if (offer) c.getString(R.string.l10n_srv_saved_offer) else c.getString(R.string.l10n_srv_saved)
        }.onFailure {
            messageKind = StatusKind.Problem
            message = pairedProblem(c, it, R.string.l10n_srv_check_details)
        }
    }

    val localNetworkGate = rememberLocalNetworkGate(c) {
        connected = false
        messageKind = StatusKind.Problem
        message = c.getString(R.string.l10n_fin_c_net_denied)
    }
    fun testConnection() = localNetworkGate(address) { runTest() }
    fun saveServer() = localNetworkGate(address) { runSave() }

    fun importCode() {
        runCatching {
            val (cfg, key) = ServerConfig.fromJson(code)
            address = cfg.baseUrl
            token = key
            // A code that carries the token already stored does not uncover it.
            tokenRevealable = storedToken.isEmpty() || !key.contains(storedToken)
            tokenAddress = cfg.baseUrl
            tokenCleared = false
            model = cfg.model
            language = cfg.language
            http = Distribution.allowPlainHttp && cfg.allowHttp
            // Opens the switch and its warning: a code can turn plain HTTP on.
            if (http) advanced = true
            messageKind = StatusKind.Success
            message = c.getString(R.string.l10n_srv_imported)
            paste = false
            code = ""
            importError = ""
        }.onFailure {
            // The pasted text stays so it can be fixed; the reason is one of two fixed lines.
            importError = if (it.message == Distribution.HTTPS_ONLY) c.getString(R.string.cm_https_only) else c.getString(R.string.l10n_srv_invalid_code)
        }
    }

    SettingsColumn {
        Column(verticalArrangement = Arrangement.spacedBy(Spacing.s8)) {
            Text(
                if (saved) stringResource(R.string.l10n_srv_paired_title) else stringResource(R.string.l10n_srv_pair_title),
                style = MaterialTheme.typography.headlineMedium, color = MaterialTheme.colorScheme.onSurface,
            )
            if (saved) {
                StatusLine(serverStatusSegments(c, true, connected, model, polishing).map { StatusSegment(it) })
            } else {
                Text(
                    stringResource(R.string.l10n_srv_pair_sub),
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        Section(stringResource(R.string.l10n_srv_code_section), style = GroupStyle.Primary) {
            CardBody(spacing = Spacing.s12) {
                Text(
                    stringResource(R.string.l10n_srv_code_intro),
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (saved) SecondaryButton(stringResource(R.string.l10n_srv_paste_button), { paste = true }, Modifier.fillMaxWidth())
                else PrimaryButton(stringResource(R.string.l10n_srv_paste_button), { paste = true }, Modifier.fillMaxWidth())
            }
        }

        Section(stringResource(R.string.l10n_srv_details_section), style = GroupStyle.Primary) {
            CardBody(spacing = Spacing.s16) {
                FormField(stringResource(R.string.l10n_srv_name), name, { name = it }, hint = stringResource(R.string.l10n_srv_name_hint))
                FormField(stringResource(R.string.l10n_srv_address), address, {
                    address = it
                    if (tokenAddress.isNotBlank() && connectionOrigin(it.trim()) != connectionOrigin(tokenAddress)) {
                        if (token.isNotEmpty()) tokenCleared = true
                        setToken("")
                    }
                }, hint = "https://dictation.example.com")
                FormField(stringResource(R.string.l10n_srv_token), token, { setToken(it); tokenAddress = address }, secret = true, revealable = tokenRevealable)
                if (tokenCleared) InlineStatus(stringResource(R.string.server_token_cleared_note), kind = StatusKind.Neutral)
                FormField(stringResource(R.string.l10n_srv_model), model, { model = it }, hint = "whisper-large-v3")
                FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.s8), verticalArrangement = Arrangement.spacedBy(Spacing.s8)) {
                    listOf(R.string.l10n_srv_chip_large to "whisper-large-v3", R.string.l10n_srv_chip_turbo to "whisper-large-v3-turbo", R.string.l10n_srv_chip_small to "whisper-small").forEach { (nameRes, id) ->
                        FilterChip(
                            selected = model == id,
                            onClick = {
                                // A language the user pinned stays; only an empty field falls back to auto.
                                model = id
                                language = language.ifBlank { "auto" }
                            },
                            label = { Text(stringResource(nameRes), style = MaterialTheme.typography.labelLarge) },
                            shape = MaterialTheme.shapes.small,
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                                selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer,
                            ),
                            border = FilterChipDefaults.filterChipBorder(
                                enabled = true, selected = model == id,
                                borderColor = MaterialTheme.colorScheme.outline, selectedBorderColor = MaterialTheme.colorScheme.primary,
                            ),
                        )
                    }
                }
                FormField(stringResource(R.string.l10n_srv_language_code), language, { language = it }, hint = stringResource(R.string.l10n_srv_language_hint))
            }
            LearnMoreSettings(stringResource(R.string.l10n_srv_learn_model))
        }

        if (Distribution.allowPlainHttp) Column {
            DisclosureRow(stringResource(R.string.l10n_srv_advanced), advanced, { advanced = !advanced }, divider = !advanced)
            if (advanced) {
                SwitchRow(
                    stringResource(R.string.l10n_srv_allow_http), stringResource(R.string.l10n_srv_allow_http_sub),
                    http, { http = it }, divider = false,
                )
            }
        }

        Column(verticalArrangement = Arrangement.spacedBy(Spacing.s12)) {
            InlineStatus(message, kind = messageKind)
            SecondaryButton(if (loading) stringResource(R.string.l10n_srv_connecting) else stringResource(R.string.l10n_srv_test), ::testConnection, Modifier.fillMaxWidth(), enabled = !loading)
            // "Use" only when saving also offers the server for dictation: it is not in the flow yet, it is held, or its address moves.
            val offersStep = remember(revision, saveVersion, address) {
                val step = SpeechFlows.load(c).steps.firstOrNull { it.target == PAIRED_SERVER_ID }
                val stored = Connections.get(c, PAIRED_SERVER_ID)?.baseUrl
                step == null || step.held || stored == null || connectionOrigin(address.trim()) != connectionOrigin(stored)
            }
            PrimaryButton(stringResource(if (offersStep) R.string.server_save_and_use else R.string.save), ::saveServer, Modifier.fillMaxWidth(), enabled = !loading)
            if (saved) SecondaryButton(stringResource(R.string.l10n_srv_forget_button), { forgetting = true }, Modifier.fillMaxWidth())
        }

        ServerSyncSection(c)

        Column {
            NavRow(stringResource(R.string.l10n_srv_manage), stringResource(R.string.l10n_srv_manage_sub), { navigate("providers") }, divider = false)
            LearnMoreSettings(stringResource(R.string.l10n_srv_manage_learn))
        }
    }

    if (forgetting) {
        EditorialDialog(
            stringResource(R.string.l10n_srv_forget_title), onDismiss = { if (!removing) forgetting = false },
            confirmText = stringResource(R.string.l10n_srv_forget_confirm), dismissText = stringResource(R.string.l10n_srv_keep),
            confirmEnabled = !removing, dismissEnabled = !removing,
            onConfirm = onConfirm@{
                if (removing) return@onConfirm
                removing = true
                scope.launch {
                    // Off the screen thread, and it finishes even if the screen is recreated.
                    val forgotten = withContext(NonCancellable + Dispatchers.IO) { runCatching { Connections.forgetPairedServer(c) }.isSuccess }
                    removing = false
                    if (!forgotten) {
                        messageKind = StatusKind.Problem
                        message = c.getString(R.string.l10n_srv_forget_failed)
                        forgetting = false
                        return@launch
                    }
                    name = "My GPU server"
                    address = ""
                    setToken("")
                    storedToken = ""
                    tokenAddress = ""
                    tokenCleared = false
                    model = "whisper-large-v3"
                    language = "auto"
                    http = false
                    advanced = false
                    connected = false
                    saved = false
                    messageKind = StatusKind.Neutral
                    message = NO_MESSAGE
                    forgetting = false
                }
            }, protectTaps = true
        ) {
            DialogText(stringResource(R.string.l10n_srv_forget_body))
            if (remember { VoiceDeletionQueue.queuedIds(c).isNotEmpty() }) DialogText(stringResource(R.string.l10n_srv_forget_pending))
            if (removing) AppProgress(Modifier.fillMaxWidth().testTag("forget-progress"))
        }
    }

    if (paste) {
        EditorialDialog(
            stringResource(R.string.l10n_srv_paste_title), onDismiss = { paste = false; code = ""; importError = "" },
            confirmText = stringResource(R.string.l10n_srv_import_code), onConfirm = ::importCode, protectTaps = true
        ) {
            DialogText(stringResource(R.string.l10n_srv_paste_hidden))
            FormField(stringResource(R.string.l10n_srv_paste_field), code, { code = it; importError = "" }, secret = true, singleLine = false, minLines = 5)
            InlineStatus(importError, kind = StatusKind.Problem)
        }
    }
}

/**
 * What the GPU server screen says for a failed Test or Save. The server has a pairing token, never an API key, and a keyless switch does not exist
 * here, so the shared wording of the connection editor is swapped for words that name the token.
 */
internal fun pairedProblem(c: Context, e: Throwable, @androidx.annotation.StringRes fallback: Int): String = when {
    e.message == NO_KEY_MESSAGE -> c.getString(R.string.l10n_srv_need_token)
    e.message == COULD_NOT_CONNECT_MESSAGE -> c.getString(R.string.l10n_srv_cannot_connect)
    e is ModelListHttpException -> c.getString(R.string.l10n_srv_http_error, e.code)
    // A typed problem has words in the phone's language, so it is never matched here.
    e !is ConnectionProblem && e.message in SERVER_CHECKS -> e.message!!
    // Any other message can name an address or quote the server, so only the app's own words are shown.
    else -> e.shownProblem(c, fallback)
}

/** The sentences the address and model checks of the server screen throw. */
private val SERVER_CHECKS = setOf(
    "Enter a profile name", "Keep credentials in the token field", "Remove query and fragment from the server address", "Enter a model name",
    PrivateNetwork.HTTP_REFUSED,
)

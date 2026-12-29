package dev.sudharsana.babbleflow

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.sudharsana.babbleflow.ui.components.ChoiceListDialog
import dev.sudharsana.babbleflow.ui.components.DialogText
import dev.sudharsana.babbleflow.ui.components.EditorialDialog
import dev.sudharsana.babbleflow.ui.components.FormField
import dev.sudharsana.babbleflow.ui.components.InlineStatus
import dev.sudharsana.babbleflow.ui.components.StatusKind
import dev.sudharsana.babbleflow.ui.theme.Spacing
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal enum class GuidedSpeechStage { LIST, KEY_FORM, SERVER_CODE, CONFIRM }

/** Words that stay behind Advanced: guided screens and the plain key form never show them except in "Advanced, Speech flow". */
internal object GuidedWords {
    val bannedWords = listOf("flow", "step", "provider", "model id", "endpoint", "fall" + "back")
    private val allowedPhrases = listOf("Advanced, Speech flow")

    fun firstBannedWord(text: String): String? {
        var cleaned = text
        for (phrase in allowedPhrases) {
            cleaned = cleaned.replace(phrase, "", ignoreCase = true)
        }
        return bannedWords.firstOrNull { word ->
            Regex("""\b${Regex.escape(word)}\b""", RegexOption.IGNORE_CASE).containsMatchIn(cleaned)
        }
    }

    fun isAllowed(text: String): Boolean = firstBannedWord(text) == null
}

/** Presets offered on the simple cloud service list: speech capable, non-local, fixed address, default speech model. */
internal fun guidedSpeechPresets(): List<ConnectionPreset> =
    offeredPresets.filter { it.kind.speech && !it.local && it.baseUrl.isNotBlank() && it.speechModel.isNotBlank() }

/** True when [connection] still points at [preset]'s own origin (or one of Deepgram's own HTTPS hosts). */
internal fun isGuidedServiceAddress(connection: Connection, preset: ConnectionPreset): Boolean {
    if (preset.kind == ConnectionKind.DEEPGRAM) {
        val u = connection.baseUrl.trim().toHttpUrlOrNull()
        return u != null && u.isHttps && u.host in DeepgramSpeechEngine.HOSTS
    }
    return connectionOrigin(connection.baseUrl) == connectionOrigin(preset.baseUrl)
}

/** Saved speech connections made from a guided preset whose address is still that service's own, in saved order. */
internal fun guidedSavedServices(c: Context): List<Pair<Connection, ConnectionPreset>> {
    val presets = guidedSpeechPresets()
    val byTitle = presets.associateBy { it.title }
    return Connections.all(c).mapNotNull { conn ->
        if (!conn.supports(Task.SPEECH)) return@mapNotNull null
        val preset = connectionPresetFor(conn)?.let { byTitle[it.title] } ?: return@mapNotNull null
        if (!isGuidedServiceAddress(conn, preset)) return@mapNotNull null
        conn to preset
    }
}

/** Returns the paired server when its record and stored token are valid ("can run"), or null otherwise. */
internal fun usablePairedServer(c: Context): Connection? {
    val conn = Connections.get(c, PAIRED_SERVER_ID) ?: return null
    val token = SecureKeyStorage.profileApiKey(c, PAIRED_SERVER_ID)
    return conn.takeIf { runCatching { it.validate(token) }.isSuccess }
}

/**
 * Guided cloud path: service list -> key form (when needed) -> confirm.
 * Nothing is stored until "Use for dictation" on the confirm; every way out drops in-memory secrets and ends the browser panel session.
 */
@Composable internal fun GuidedCloudPath(
    c: Context,
    prefs: SharedPreferences,
    selectedCloudId: String?,
    inFirstRun: Boolean,
    onOther: (() -> Unit)? = null,
    onConfirmed: () -> Unit,
    onClose: () -> Unit,
) {
    var stageName by rememberSaveable { mutableStateOf(GuidedSpeechStage.LIST.name) }
    var targetConnId by rememberSaveable { mutableStateOf<String?>(null) }
    var presetTitle by rememberSaveable { mutableStateOf<String?>(null) }
    var needsSecret by rememberSaveable { mutableStateOf(false) }
    var keyDropped by rememberSaveable { mutableStateOf(false) }

    // Held in memory only: never in saved state.
    var draftConn by remember { mutableStateOf<Connection?>(null) }
    var secret by remember { mutableStateOf("") }
    var clipStamp by remember { mutableStateOf<Long?>(null) }

    val stage = GuidedSpeechStage.valueOf(stageName)
    val saved = remember(stageName) { guidedSavedServices(c) }
    val presets = remember { guidedSpeechPresets() }

    fun endAndClose() {
        secret = ""
        clipStamp = null
        draftConn = null
        BrowserPanel.endSession(c)
        onClose()
    }

    // Leaving the path for another screen (anything other than a rotation) ends the browser panel session and drops secrets.
    val activity = remember(c) { c.hostActivity() }
    DisposableEffect(Unit) {
        onDispose {
            if (activity?.isChangingConfigurations != true) {
                secret = ""
                clipStamp = null
                draftConn = null
                BrowserPanel.endSession(c)
            }
        }
    }

    // A confirm that comes back after Android closed the app without its in-memory key returns to the key form.
    LaunchedEffect(stage, needsSecret) {
        if (stage == GuidedSpeechStage.CONFIRM && needsSecret && secret.isBlank()) {
            keyDropped = true
            stageName = GuidedSpeechStage.KEY_FORM.name
        }
    }

    when (stage) {
        GuidedSpeechStage.LIST -> {
            val toAdd = presets.filter { p -> saved.none { (_, sp) -> sp.title == p.title } }
            val items = buildList {
                saved.forEach { (conn, _) -> add("conn:${conn.id}" to conn.name) }
                toAdd.forEach { preset -> add("preset:${preset.title}" to preset.title) }
                if (inFirstRun && onOther != null) add("other" to stringResource(R.string.speech_other_service))
            }
            val selectedKey = if (selectedCloudId != null && saved.any { it.first.id == selectedCloudId }) {
                "conn:$selectedCloudId"
            } else ""
            fun handleSelection(picked: String) {
                when {
                    picked == "other" -> {
                        BrowserPanel.endSession(c)
                        onOther?.invoke()
                    }
                    picked.startsWith("preset:") -> {
                        val title = picked.removePrefix("preset:")
                        targetConnId = null
                        presetTitle = title
                        needsSecret = true
                        keyDropped = false
                        stageName = GuidedSpeechStage.KEY_FORM.name
                    }
                    picked.startsWith("conn:") -> {
                        val id = picked.removePrefix("conn:")
                        val pair = saved.firstOrNull { it.first.id == id } ?: return
                        val conn = pair.first
                        val preset = pair.second
                        val storedKey = SecureKeyStorage.profileApiKey(c, conn.id)
                        val askNewKey = conn.id == selectedCloudId || storedKey.isBlank()
                        targetConnId = conn.id
                        presetTitle = preset.title
                        keyDropped = false
                        if (askNewKey) {
                            needsSecret = true
                            stageName = GuidedSpeechStage.KEY_FORM.name
                        } else {
                            draftConn = conn
                            secret = storedKey
                            clipStamp = null
                            needsSecret = false
                            stageName = GuidedSpeechStage.CONFIRM.name
                        }
                    }
                }
            }
            ChoiceListDialog(
                title = stringResource(R.string.settings_speech_choice_cloud),
                items = items,
                selected = selectedKey,
                onSelect = ::handleSelection,
                onClose = { if (stageName == GuidedSpeechStage.LIST.name) endAndClose() }, protectTaps = true
            )
        }

        GuidedSpeechStage.KEY_FORM -> {
            val existing = targetConnId?.let { id -> saved.firstOrNull { it.first.id == id }?.first }
            val preset = presetTitle?.let { t -> presets.firstOrNull { it.title == t } }
            if (existing == null && preset == null) {
                endAndClose()
                return
            }
            PlainKeyForm(
                c = c,
                existing = existing,
                preset = preset,
                keyDropped = keyDropped,
                onContinue = { conn, enteredKey, stamp ->
                    draftConn = conn
                    secret = enteredKey
                    clipStamp = stamp
                    keyDropped = false
                    stageName = GuidedSpeechStage.CONFIRM.name
                },
                close = { endAndClose() },
            )
        }

        GuidedSpeechStage.CONFIRM -> {
            val conn = draftConn ?: targetConnId?.let { Connections.get(c, it) }
            val resolvedSecret = if (needsSecret) secret else conn?.let { SecureKeyStorage.profileApiKey(c, it.id) }.orEmpty()
            if (conn == null || (needsSecret && resolvedSecret.isBlank())) {
                return
            }
            GuidedSpeechConfirm(
                c = c,
                prefs = prefs,
                connection = conn,
                secret = resolvedSecret,
                writeConnection = needsSecret,
                isServer = false,
                confirmModel = defaultModel(conn, Task.SPEECH),
                confirmLanguage = "auto",
                clipStamp = clipStamp,
                onConfirmed = {
                    secret = ""
                    clipStamp = null
                    draftConn = null
                    onConfirmed()
                },
                onDismiss = { endAndClose() },
            )
        }

        GuidedSpeechStage.SERVER_CODE -> Unit
    }
}

/**
 * Guided server path: setup code dialog (when no usable server is paired) -> confirm.
 * Nothing is stored until "Use for dictation"; every way out drops in-memory secrets.
 */
@Composable internal fun GuidedServerPath(
    c: Context,
    prefs: SharedPreferences,
    onByHand: () -> Unit,
    onConfirmed: () -> Unit,
    onClose: () -> Unit,
) {
    val initialPaired = remember { usablePairedServer(c) }
    var stageName by rememberSaveable {
        mutableStateOf(if (initialPaired != null) GuidedSpeechStage.CONFIRM.name else GuidedSpeechStage.SERVER_CODE.name)
    }
    var needsSecret by rememberSaveable { mutableStateOf(initialPaired == null) }

    // Held in memory only: never in saved state.
    var serverCfg by remember { mutableStateOf<ServerConfig?>(null) }
    var serverToken by remember { mutableStateOf("") }

    val stage = GuidedSpeechStage.valueOf(stageName)

    fun endAndClose() {
        serverCfg = null
        serverToken = ""
        BrowserPanel.endSession(c)
        onClose()
    }

    val activity = remember(c) { c.hostActivity() }
    DisposableEffect(Unit) {
        onDispose {
            if (activity?.isChangingConfigurations != true) {
                serverCfg = null
                serverToken = ""
                BrowserPanel.endSession(c)
            }
        }
    }

    LaunchedEffect(stage, needsSecret) {
        if (stage == GuidedSpeechStage.CONFIRM && needsSecret && serverCfg == null) {
            stageName = GuidedSpeechStage.SERVER_CODE.name
        }
    }

    when (stage) {
        GuidedSpeechStage.SERVER_CODE -> {
            var code by remember { mutableStateOf("") }
            var importError by remember { mutableStateOf("") }
            var hideGen by remember { mutableIntStateOf(0) }
            val httpsOnlyText = stringResource(R.string.server_code_https_only)
            val invalidCodeText = stringResource(R.string.l10n_srv_invalid_code)
            val lifecycle = LocalLifecycleOwner.current.lifecycle
            DisposableEffect(lifecycle) {
                val obs = LifecycleEventObserver { _, event ->
                    if (event == Lifecycle.Event.ON_STOP) hideGen++
                }
                lifecycle.addObserver(obs)
                onDispose { lifecycle.removeObserver(obs) }
            }
            EditorialDialog(
                title = stringResource(R.string.l10n_srv_paste_title),
                onDismiss = { endAndClose() },
                confirmText = stringResource(R.string.l10n_srv_import_code),
                dismissText = stringResource(R.string.flowscr_join_dismiss_not_now),
                onConfirm = {
                    runCatching { ServerConfig.fromJson(code) }
                        .onSuccess { (cfg, token) ->
                            serverCfg = cfg
                            serverToken = token
                            code = ""
                            importError = ""
                            needsSecret = true
                            stageName = GuidedSpeechStage.CONFIRM.name
                        }
                        .onFailure {
                            importError = if (it.message == Distribution.HTTPS_ONLY) httpsOnlyText else invalidCodeText
                        }
                }, protectTaps = true
            ) {
                DialogText(stringResource(R.string.l10n_srv_paste_hidden))
                key(hideGen) {
                    FormField(
                        stringResource(R.string.l10n_srv_paste_field),
                        code,
                        { code = it; importError = "" },
                        secret = true,
                        modifier = Modifier.semantics { testTag = "guided-server-code-field" },
                    )
                }
                if (importError.isNotEmpty()) InlineStatus(importError, kind = StatusKind.Problem)
                TextButton({
                    serverCfg = null
                    serverToken = ""
                    BrowserPanel.endSession(c)
                    onByHand()
                }) {
                    Text(stringResource(R.string.server_code_by_hand))
                }
            }
        }

        GuidedSpeechStage.CONFIRM -> {
            val paired = remember { usablePairedServer(c) }
            val cfg = serverCfg
            val conn = if (needsSecret) {
                val c0 = cfg ?: return
                Connection(
                    PAIRED_SERVER_ID,
                    c.getString(R.string.settings_speech_choice_server),
                    ConnectionKind.PAIRED,
                    c0.baseUrl.trim(),
                    Distribution.allowPlainHttp && c0.allowHttp,
                    allowNoKey = false,
                )
            } else {
                paired ?: return
            }
            val token = if (needsSecret) serverToken else SecureKeyStorage.profileApiKey(c, PAIRED_SERVER_ID)
            GuidedSpeechConfirm(
                c = c,
                prefs = prefs,
                connection = conn,
                secret = token,
                writeConnection = needsSecret,
                isServer = true,
                confirmModel = cfg?.model?.trim().orEmpty(),
                confirmLanguage = cfg?.language?.trim()?.ifBlank { "auto" } ?: "auto",
                clipStamp = null,
                onConfirmed = {
                    serverCfg = null
                    serverToken = ""
                    onConfirmed()
                },
                onDismiss = { endAndClose() },
            )
        }

        GuidedSpeechStage.LIST, GuidedSpeechStage.KEY_FORM -> Unit
    }
}

/** Whether the stored record or key slot of [id] differs from what it was before the tap. Reads only, needs no Keystore. */
private fun stillChanged(c: Context, id: String, before: Connection?, beforeSlot: SecureKeyStorage.KeySlot?): Boolean {
    val now = Connections.get(c, id)
    if (before == null) return now != null
    return now != before || (beforeSlot != null && SecureKeyStorage.profileSlot(c, id).raw != beforeSlot.raw)
}

@Composable internal fun GuidedSpeechConfirm(
    c: Context,
    prefs: SharedPreferences,
    connection: Connection,
    secret: String,
    writeConnection: Boolean,
    isServer: Boolean,
    confirmModel: String,
    confirmLanguage: String,
    clipStamp: Long?,
    onConfirmed: () -> Unit,
    onDismiss: () -> Unit,
) {
    var confirmError by remember { mutableStateOf("") }
    val blockPhoneOnlyText = stringResource(R.string.share_sheet_block_phone_only)
    val cloudOffText = stringResource(R.string.speech_cloud_off_line)
    val errAddText = stringResource(R.string.flowscr_err_add)
    val netDeniedText = stringResource(R.string.l10n_fin_c_net_denied)
    val needsSetupText = stringResource(R.string.flow_reason_setup, connection.name)
    val checkDetailsText = stringResource(R.string.l10n_srv_check_details)

    val switchedOffNames = remember(connection.id) { SpeechFlows.switchedOffBy(c, connection.id) }
    val skipsPrivate = remember(connection.id, confirmModel, confirmLanguage) {
        if (connection.kind == ConnectionKind.GEMINI) {
            SpeechFlows.confirmedStepFor(c, connection, confirmModel, confirmLanguage).skipInPrivate
        } else false
    }
    val host = remember(connection.baseUrl) { connectionHost(connection.baseUrl) }
    val chip = remember(connection, isServer) { DataUse.chip(c, connection, words = false, simple = true) }

    fun executeConfirm() {
        if (PhoneOnly.isOn()) {
            confirmError = blockPhoneOnlyText
            return
        }
        if (!isServer && !SpeechFlows.load(c).cloudAllowed) {
            confirmError = cloudOffText
            return
        }
        val beforeConn = Connections.get(c, connection.id)
        // The slot as stored, not the decrypted key: the undo can put it back with no Keystore, and a slot the Keystore cannot read is not mistaken for an empty one.
        val beforeSlot = if (beforeConn != null) SecureKeyStorage.profileSlot(c, beforeConn.id) else null
        var written: Connection? = null
        var writtenKey = ""
        runCatching {
            if (writeConnection) {
                if (isServer) {
                    written = connection
                    writtenKey = secret.trim()
                    Connections.pairServer(
                        c, connection.name, connection.baseUrl, secret,
                        connection.allowHttp, confirmModel, confirmLanguage, allowNoKey = false,
                    )
                    written = Connections.get(c, PAIRED_SERVER_ID) ?: connection
                } else {
                    written = connection
                    writtenKey = secret
                    Connections.save(c, connection, secret)
                }
            }
            SpeechFlows.useFirst(c, connection.id, model = confirmModel, language = confirmLanguage)
        }.onSuccess {
            FirstRun.finish(prefs, if (isServer) FirstRunChoice.SERVER else FirstRunChoice.CLOUD)
            SensitiveClip.clearIfUnchanged(c, clipStamp)
            BrowserPanel.endSession(c)
            onConfirmed()
        }.onFailure { err ->
            // The undo must never throw out of the tap. It restores the remembered record, then the old key as stored; when a step of it is refused, the message asks the person to check, and never says the old state is back.
            val undone = written?.let { w ->
                runCatching {
                    val refused = !(if (beforeConn == null) {
                        Connections.discard(c, w, writtenKey)
                    } else {
                        Connections.discard(c, w, writtenKey, before = beforeConn, beforeSlot = beforeSlot)
                    })
                    // False also means nothing was written (the save was refused first). Only a record or key still changed is a failed undo.
                    check(!(refused && stillChanged(c, w.id, beforeConn, beforeSlot)))
                }
            }
            confirmError = when {
                undone?.isFailure == true -> "$errAddText\n$checkDetailsText"
                err is StepNotReady -> "$errAddText\n$needsSetupText"
                else -> errAddText
            }
        }
    }

    val localNetworkGate = rememberLocalNetworkGate(c) {
        confirmError = netDeniedText
    }

    EditorialDialog(
        title = stringResource(R.string.speech_use_title, connection.name),
        onDismiss = onDismiss,
        confirmText = stringResource(R.string.speech_use_confirm),
        dismissText = stringResource(R.string.flowscr_join_dismiss_not_now),
        onConfirm = { localNetworkGate(connection.baseUrl) { executeConfirm() } }, protectTaps = true
    ) {
        val bodyRes = when {
            isServer -> R.string.flowscr_join_body_first_private
            connection.kind == ConnectionKind.GEMINI -> R.string.flowscr_join_body_first_gemini
            else -> R.string.flowscr_join_body_first
        }
        DialogText(stringResource(bodyRes, connection.name, host))
        // A setup code can turn plain HTTP on, and the host alone does not show it.
        if (!isEncryptedAddress(connection.baseUrl)) {
            InlineStatus(stringResource(R.string.l10n_srv_allow_http_sub), kind = StatusKind.Problem)
        }
        chip?.let { text ->
            Surface(
                shape = MaterialTheme.shapes.small,
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                modifier = Modifier.border(1.dp, MaterialTheme.colorScheme.outline, MaterialTheme.shapes.small),
            ) {
                Text(text, Modifier.padding(horizontal = Spacing.s12, vertical = Spacing.s8), style = MaterialTheme.typography.labelLarge)
            }
        }
        if (connection.kind == ConnectionKind.GEMINI) {
            DialogText(stringResource(if (skipsPrivate) R.string.speech_use_private_skip else R.string.speech_use_private_use))
        }
        if (switchedOffNames.isNotEmpty()) {
            DialogText(stringResource(R.string.speech_use_switches_off, switchedOffNames.joinToString(", ")))
        }
        if (confirmError.isNotEmpty()) InlineStatus(confirmError, kind = StatusKind.Problem)
    }
}

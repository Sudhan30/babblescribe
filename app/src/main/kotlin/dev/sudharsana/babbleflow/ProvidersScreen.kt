package dev.sudharsana.babbleflow

import android.app.Activity
import android.content.ClipboardManager
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.TextButton
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.res.stringResource
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import dev.sudharsana.babbleflow.ui.components.FullScreenDialog
import dev.sudharsana.babbleflow.ui.components.CardBody
import dev.sudharsana.babbleflow.ui.components.AppTopBar
import dev.sudharsana.babbleflow.ui.components.AdaptiveAlertDialog
import androidx.navigation.NavBackStackEntry
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import dev.sudharsana.babbleflow.ui.components.ChoiceListDialog
import dev.sudharsana.babbleflow.ui.components.DialogText
import dev.sudharsana.babbleflow.ui.components.EditorialDialog
import dev.sudharsana.babbleflow.ui.components.FormField
import dev.sudharsana.babbleflow.ui.components.GroupStyle
import dev.sudharsana.babbleflow.ui.components.InlineStatus
import dev.sudharsana.babbleflow.ui.components.LearnMoreSettings
import dev.sudharsana.babbleflow.ui.components.DisclosureRow
import dev.sudharsana.babbleflow.ui.components.ListRow
import dev.sudharsana.babbleflow.ui.components.NavRow
import dev.sudharsana.babbleflow.ui.components.PrimaryButton
import dev.sudharsana.babbleflow.ui.components.SecondaryButton
import dev.sudharsana.babbleflow.ui.components.Section
import dev.sudharsana.babbleflow.ui.components.SectionTone
import dev.sudharsana.babbleflow.ui.components.SettingsColumn
import dev.sudharsana.babbleflow.ui.components.StatusKind
import dev.sudharsana.babbleflow.ui.components.SwitchRow
import dev.sudharsana.babbleflow.ui.theme.Spacing
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Dispatchers

@Composable internal fun ProvidersScreen(c: Context, prefs: SharedPreferences, revision: Int, navigate: (String) -> Unit) {
    var listVersion by remember { mutableStateOf(0) }
    val connections = remember(revision, listVersion) { Connections.all(c) }
    val routing = remember(revision, listVersion, connections) { ConnectionRouting.load(c) }
    val usage = connections.associate { it.id to connectionUsage(it, routing) }
    val unused = connections.filter { usage[it.id].isNullOrEmpty() }
    val flow = remember(revision, listVersion) { SpeechFlows.load(c) }
    // Which editor is open is saved (an id or a preset title, never a key), so it reopens if Android closes the app while a browser panel is in front.
    var addingConnection by rememberSaveable { mutableStateOf(false) }
    var picking by remember { mutableStateOf<Connection?>(null) }
    var joining by remember { mutableStateOf<StepDraft?>(null) }
    var editingId by rememberSaveable { mutableStateOf<String?>(null) }
    var presetTitle by rememberSaveable { mutableStateOf<String?>(null) }
    val editing = editingId?.let { id -> connections.firstOrNull { it.id == id } }
    val preset = presetTitle?.let { title -> offeredPresets.firstOrNull { it.title == title } }
    var deleting by remember { mutableStateOf<Connection?>(null) }
    var deletingUnused by remember { mutableStateOf(false) }
    var removing by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    var message by remember { mutableStateOf("") }
    var messageKind by remember { mutableStateOf(StatusKind.Success) }
    SettingsColumn {
        Section(c.getString(R.string.prv_your_connections), style = GroupStyle.Primary) {
            for ((index, connection) in connections.withIndex()) {
                val hasSpeechStep = flow.steps.any { it.target == connection.id }
                ListRow(
                    connection.name, supporting = connectionSummary(c, connection, usage[connection.id].orEmpty()).let { summary ->
                        if (connection.supports(Task.SPEECH) && !hasSpeechStep) c.getString(R.string.prv_row_not_in_flow, summary) else summary
                    }, supportingMaxLines = Int.MAX_VALUE,
                    divider = index < connections.lastIndex || unused.isNotEmpty() || true,
                    onClick = { editingId = connection.id },
                    trailingBelow = true,
                    trailing = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (connection.supports(Task.SPEECH) && !hasSpeechStep) TextButton({ picking = connection }) { Text(c.getString(R.string.prv_add)) }
                            IconButton({ editingId = connection.id }) { Icon(Icons.Rounded.Edit, c.getString(R.string.prv_edit_desc, connection.name)) }
                            IconButton({ deleting = connection }) { Icon(Icons.Rounded.DeleteOutline, c.getString(R.string.prv_delete_desc, connection.name)) }
                        }
                    },
                )
            }
            if (unused.isNotEmpty()) {
                ListRow(
                    c.getString(R.string.prv_delete_unused), leadingIcon = Icons.Rounded.DeleteOutline,
                    onClick = { deletingUnused = true }, divider = true,
                )
            }
            ListRow(c.getString(R.string.flowscr_add_connection), leadingIcon = Icons.Rounded.Add, onClick = { addingConnection = true }, divider = false)
        }

        InlineStatus(message, kind = messageKind)

        Column {
            Text(
                c.getString(R.string.prv_intro),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            LearnMoreSettings(c.getString(R.string.prv_learn_more))
        }
    }

    if (addingConnection) {
        // While First Run waits for a cloud key, the providers that can transcribe come first and the others say "Text only".
        val pickable = presetPickerOrder(offeredPresets, speechFirst = prefs.getString(FirstRun.PENDING_KEY, null) == FirstRunChoice.CLOUD.key)
        ChoiceListDialog(
            c.getString(R.string.flowscr_add_connection), pickable.mapIndexed { i, p -> i.toString() to presetPickerLabel(c, p) }, "",
            { id -> presetTitle = pickable[id.toInt()].title; addingConnection = false },
            { addingConnection = false },
            // Every row opens the new connection form at once, so none of them is a selection.
            plain = true,
        )
    }
    if (editing != null || preset != null) {
        ConnectionEditor(
            c, editing, preset,
            save = { connection, held ->
                messageKind = StatusKind.Success
                message = c.getString(if (held) R.string.prv_saved_held else R.string.prv_saved, connection.name)
                listVersion++
                editingId = null
                presetTitle = null
                // First Run's "My cloud key" finishes only now, with a connection that can do speech. Then the Speech flow is offered
                // (a tap on its consent sheet adds it), so Home can dictate at once. A step that exists already is not offered twice.
                val finished = connection.supports(Task.SPEECH) && FirstRun.completeSaved(prefs, FirstRunChoice.CLOUD)
                // A text only provider cannot finish that choice. Say so, instead of leaving the user wondering why setup is still open.
                if (savedTextOnlyWhileWaiting(prefs, connection)) { messageKind = StatusKind.Neutral; message = c.getString(R.string.prv_saved_text_only, connection.name) }
                if (finished && SpeechFlows.load(c).steps.none { it.target == connection.id }) picking = connection
            },
            close = { editingId = null; presetTitle = null },
        )
    }
    picking?.let { connection ->
        ModelStepDialog(
            c, connection, Task.SPEECH, c.getString(R.string.flowscr_model_choose, connection.name), defaultModel(connection, Task.SPEECH), "auto", c.getString(R.string.flowscr_next),
            onDismiss = { picking = null },
            onConfirm = { model, language -> joining = StepDraft(connection, model, language); picking = null },
        )
    }
    joining?.let { draft -> AddToFlowDialog(c, draft.connection, draft.model, draft.language) { joining = null; listVersion++ } }
    if (deletingUnused) {
        EditorialDialog(
            c.getString(R.string.prv_delete_unused_title), onDismiss = { deletingUnused = false },
            confirmText = c.getString(R.string.prv_delete_n, unused.size), dismissText = c.getString(R.string.prv_keep_them),
            onConfirm = {
                val removed = Connections.removeUnused(c)
                val removedIds = removed.map { it.id }
                listVersion++
                deletingUnused = false
                messageKind = StatusKind.Success
                message = c.resources.getQuantityString(R.plurals.prv_deleted_unused, removed.size, removed.size)
            }, protectTaps = true
        ) {
            DialogText(c.getString(R.string.prv_unused_intro))
            DialogText(unused.joinToString("\n") { it.name })
            DialogText(c.getString(R.string.prv_unused_keys))
        }
    }
    deleting?.let { connection ->
        EditorialDialog(
            c.getString(R.string.prv_delete_title, connection.name), onDismiss = { if (!removing) deleting = null },
            confirmText = c.getString(R.string.prv_delete_connection), dismissText = c.getString(R.string.prv_keep_connection),
            confirmEnabled = !removing, dismissEnabled = !removing,
            onConfirm = onConfirm@{
                fun done(removed: Boolean) {
                    if (!removed) {
                        messageKind = StatusKind.Problem
                        message = c.getString(if (connection.kind == ConnectionKind.PAIRED) R.string.l10n_srv_forget_failed else R.string.recordings_action_failed)
                    }
                    listVersion++
                    deleting = null
                }
                if (connection.kind != ConnectionKind.PAIRED) done(runCatching { Connections.remove(c, connection) }.isSuccess)
                else {
                    if (removing) return@onConfirm
                    removing = true
                    // As Forget does: off the screen thread, and it finishes even if the screen is recreated.
                    scope.launch {
                        val removed = withContext(NonCancellable + Dispatchers.IO) { runCatching { Connections.remove(c, connection) }.isSuccess }
                        removing = false
                        done(removed)
                    }
                }
            }, protectTaps = true
        ) {
            DialogText(c.getString(R.string.prv_delete_body))
            if (connection.kind == ConnectionKind.PAIRED && remember { VoiceDeletionQueue.queuedIds(c).isNotEmpty() }) DialogText(c.getString(R.string.l10n_srv_forget_pending))
            connectionPresetFor(connection)?.takeIf { it.baseUrl.startsWith("https://") }?.let { DialogText(c.getString(R.string.delete_key_still_works, it.title)) }
        }
    }
}

/**
 * Shared key-field, paste, key-check, browser-panel, and OpenRouter sign-in state used by both [ConnectionEditor] and [PlainKeyForm].
 * [key] lives only in plain `remember` (never saved state). When [headlineOnly] is true, key checks show their headline alone
 * with no exception text or bracketed provider detail.
 */
internal class KeyInputState(
    private val c: Context,
    private val id: String,
    private val existing: Connection?,
    private val storedKey: String,
    initialKey: String,
    restoredToOtherOrigin: Boolean,
    private val name: () -> String,
    private val url: () -> String,
    private val draft: () -> Connection,
    private val headlineOnly: Boolean,
    private val scope: kotlinx.coroutines.CoroutineScope,
) {
    /**
     * False while the field still holds the key read from storage, so it is never shown. A latch: editing that key does not turn it on. Emptying the field
     * does, and so does a key that arrives through Paste key, a sign in or the text menu. The system's own paste over the key does not.
     */
    var revealable by mutableStateOf(initialKey.isEmpty())
        private set
    /** The key the last sign in put in the field. Memory only, like [key]: never saved state, never logged. */
    private var signInKey = ""
    private val keyText = mutableStateOf(initialKey)
    var key: String
        get() = keyText.value
        set(value) {
            keyText.value = value
            if (value.isEmpty()) revealable = true
            if (holdsStoredKey(value)) revealable = false
        }
    /**
     * True while the field holds the sign in key or an edited piece of it. The form does not send that to another address than OpenRouter's own.
     * A person can still paste the key back by hand at another address.
     */
    val signInKeyHeld: Boolean get() = holdsPieceOf(key, signInKey)
    private fun holdsStoredKey(value: String) = storedKey.isNotBlank() && value.contains(storedKey.trim())
    var keyCleared by mutableStateOf(restoredToOtherOrigin)
    var keyTouched by mutableStateOf(false)
    var pastedClipStamp by mutableStateOf<Long?>(null)
    var pastePreview by mutableStateOf("")
    var offerCheckAnyway by mutableStateOf(false)
    var message by mutableStateOf("")
    var messageKind by mutableStateOf(StatusKind.Neutral)
    var loading by mutableStateOf(false)
    var signInLauncher: androidx.activity.result.ActivityResultLauncher<android.content.Intent>? = null

    val keyPreset: ConnectionPreset? get() = connectionPresetFor(draft())
    val panelAvailable: Boolean = BrowserPanel.available(c)
    val signInShown: Boolean = OpenRouterSignIn.available(c)
    val isOpenRouter: Boolean get() = keyPreset?.title == OpenRouterSignIn.PRESET_TITLE
    /** Sign in makes a key on the user's OpenRouter account, so it is offered only while the form's address is OpenRouter's own. */
    val signInAllowed: Boolean get() = isOpenRouter && isOpenRouterAddress(url())

    fun requestKey(): String? = keyForRequest(existing, storedKey, key, url())

    fun showResult(result: KeyCheckResult) {
        when (result) {
            KeyCheckResult.Works -> { messageKind = StatusKind.Success; message = c.getString(R.string.key_check_works) }
            is KeyCheckResult.Rejected -> {
                SetupTrouble.record(c, SetupTrouble.KEY_CHECK_REJECTED)
                messageKind = StatusKind.Problem
                message = if (headlineOnly) c.getString(R.string.key_check_rejected) else c.connectionNote(result.note, name())
            }
            is KeyCheckResult.CouldNotCheck -> {
                messageKind = StatusKind.Neutral
                message = if (headlineOnly) c.getString(R.string.key_check_could_not) else c.connectionNote(result.note, name())
            }
            KeyCheckResult.NotCheckedPhoneOnly -> { messageKind = StatusKind.Neutral; message = c.getString(R.string.key_check_phone_only) }
        }
    }

    /** Asks the provider about the key in the field. The one place a pasted key is sent, and it is never reached under On this phone only. */
    fun checkPastedKey() {
        offerCheckAnyway = false
        if (PhoneOnly.isOn()) {
            messageKind = StatusKind.Neutral
            message = c.getString(R.string.key_check_phone_only)
            return
        }
        val asked = requestKey()
        if (asked == null) {
            messageKind = StatusKind.Problem
            message = c.getString(R.string.connection_key_cleared_note)
            return
        }
        val connection = draft()
        scope.launch {
            runCatching {
                connection.validate(asked)
                loading = true
                messageKind = StatusKind.Neutral
                message = c.getString(R.string.prv_connecting)
                GuidedKeyChecks.run(connection, asked)
            }.onSuccess { result -> if (key.trim() == asked) showResult(result) }
                .onFailure {
                    if (key.trim() == asked) {
                        messageKind = StatusKind.Problem
                        message = if (headlineOnly) c.getString(R.string.key_check_could_not) else it.connectionProblem(c, name())
                    }
                }
            loading = false
        }
    }

    /**
     * The one path for a key that arrives as text: Paste key (with the clip's timestamp, for the clean up after Save) and the text menu (no clip, so
     * [clipStamp] is null). Cleans the text, fills the masked field, shows the preview and shape verdict, and checks the key only when that is safe.
     */
    fun applyKeyText(raw: String, clipStamp: Long?): Boolean {
        val cleaned = if (raw.length > MAX_PASTED_KEY) "" else KeyCleaner.clean(raw)
        if (cleaned.isEmpty() || cleaned.length > MAX_PASTED_KEY) {
            messageKind = StatusKind.Neutral
            message = c.getString(R.string.paste_key_empty)
            return false
        }
        key = cleaned
        revealable = !holdsStoredKey(cleaned)
        OpenRouterSignIn.dismissNotice()
        keyCleared = false
        keyTouched = true
        pastedClipStamp = clipStamp
        pastePreview = KeyCleaner.maskedPreview(cleaned)
        val provider = keyPreset ?: return true
        val verdict = KeyCleaner.shapeVerdict(provider, cleaned)
        val ownAddress = connectionOrigin(url()) == connectionOrigin(provider.baseUrl)
        offerCheckAnyway = false
        when {
            verdict is ShapeVerdict.LooksLike -> {
                messageKind = StatusKind.Problem
                message = c.getString(R.string.key_shape_looks_like, verdict.other.title)
                offerCheckAnyway = provider.keyCheck != null
            }
            verdict is ShapeVerdict.DoesNotMatch -> {
                messageKind = StatusKind.Problem
                message = c.getString(R.string.key_shape_mismatch, provider.title)
                offerCheckAnyway = provider.keyCheck != null
            }
            !ownAddress -> {
                messageKind = StatusKind.Neutral
                message = c.getString(R.string.paste_key_other_address, provider.title)
                offerCheckAnyway = provider.keyCheck != null
            }
            provider.keyCheck == null -> { messageKind = StatusKind.Neutral; message = String() }
            verdict is ShapeVerdict.Matches -> checkPastedKey()
            else -> {
                messageKind = StatusKind.Neutral
                message = c.getString(R.string.paste_key_nothing_sent)
                offerCheckAnyway = true
            }
        }
        return true
    }

    /** The key a sign in made. The address can have changed, or been restored, since the sign in started, so it is compared again here. */
    fun applySignInKey(made: String) {
        if (!signInAllowed) {
            messageKind = StatusKind.Neutral
            message = c.getString(R.string.sign_in_key_not_kept)
            return
        }
        if (applyKeyText(made, null)) signInKey = key
    }

    /** Reads the clipboard (only because the user tapped Paste key), cleans the text, fills the field and checks it when that is safe. */
    fun pasteKey() {
        val clipboard = c.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val raw = clipboard.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString().orEmpty()
        applyKeyText(raw, SensitiveClip.currentTimestamp(c))
    }

    fun openKeyPage() {
        val provider = keyPreset ?: return
        val activity = c.hostActivity() ?: return
        BrowserPanel.open(activity, provider.keyPage, provider, id)
    }

    fun signIn() {
        val provider = keyPreset ?: return
        if (!signInAllowed) return
        val activity = c.hostActivity() ?: return
        if (PhoneOnly.isOn()) { messageKind = StatusKind.Neutral; message = c.getString(R.string.key_check_phone_only); return }
        if (!OpenRouterSignIn.start(activity, id, provider, signInLauncher)) { messageKind = StatusKind.Neutral; message = c.getString(R.string.sign_in_failed) }
    }
}

@Composable private fun rememberKeyInputState(
    c: Context,
    id: String,
    existing: Connection?,
    storedKey: String,
    initialKey: String,
    restoredToOtherOrigin: Boolean,
    name: () -> String,
    url: () -> String,
    draft: () -> Connection,
    headlineOnly: Boolean,
): KeyInputState {
    val scope = rememberCoroutineScope()
    val state = remember(id) {
        KeyInputState(c, id, existing, storedKey, initialKey, restoredToOtherOrigin, name, url, draft, headlineOnly, scope)
    }
    val inboxText by GuidedKeyInbox.pending.collectAsState()
    LaunchedEffect(inboxText) {
        if (inboxText != null && BrowserPanel.activeSession()?.editorId == id) GuidedKeyInbox.takeWaiting()?.let {
            if (it.fromSignIn) state.applySignInKey(it.text) else state.applyKeyText(it.text, null)
        }
    }
    val registry = androidx.activity.compose.LocalActivityResultRegistryOwner.current?.activityResultRegistry
    val signInLauncher = remember(registry) {
        registry?.let { reg ->
            val caller = object : androidx.activity.result.ActivityResultCaller {
                override fun <I, O> registerForActivityResult(contract: androidx.activity.result.contract.ActivityResultContract<I, O>, callback: androidx.activity.result.ActivityResultCallback<O>) =
                    reg.register("openrouter_sign_in", contract, callback)
                override fun <I, O> registerForActivityResult(contract: androidx.activity.result.contract.ActivityResultContract<I, O>, registry: androidx.activity.result.ActivityResultRegistry, callback: androidx.activity.result.ActivityResultCallback<O>) =
                    registry.register("openrouter_sign_in", contract, callback)
            }
            androidx.browser.auth.AuthTabIntent.registerActivityResultLauncher(caller) { result ->
                scope.launch {
                    val signInPreset = state.keyPreset
                    when (val outcome = OpenRouterSignIn.completeFromAuthTab(c, result.resultCode, result.resultUri)) {
                        SignInOutcome.Key, SignInOutcome.Again, SignInOutcome.Ignored -> Unit
                        SignInOutcome.PhoneOnly -> { state.messageKind = StatusKind.Neutral; state.message = c.getString(R.string.key_check_phone_only) }
                        is SignInOutcome.Failed -> {
                            val activity = c.hostActivity()
                            if (outcome.code == "SIGN_IN_NOT_VERIFIED" && activity != null && signInPreset != null && OpenRouterSignIn.resumeInPanel(activity, signInPreset)) Unit
                            else { state.messageKind = StatusKind.Neutral; state.message = c.getString(R.string.sign_in_failed) }
                        }
                        else -> { state.messageKind = StatusKind.Neutral; state.message = c.getString(R.string.sign_in_failed) }
                    }
                }
            }
        }
    }
    state.signInLauncher = signInLauncher
    DisposableEffect(signInLauncher) { onDispose { signInLauncher?.unregister() } }
    return state
}

/**
 * Guided plain key form (S7): asks only for the API key of a preset or saved service, keeping name and address fixed and uneditable.
 * Shows only fixed strings and a preset note that passes [GuidedWords], hides a revealed key when the activity stops, and hands the
 * in-memory key to the confirm without saving anything.
 */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable internal fun PlainKeyForm(
    c: Context,
    existing: Connection?,
    preset: ConnectionPreset?,
    keyDropped: Boolean = false,
    onContinue: (Connection, String, Long?) -> Unit,
    close: () -> Unit,
) {
    val kind = existing?.kind ?: preset!!.kind
    val presetTitle = existing?.preset ?: preset?.title
    val id = rememberSaveable { existing?.id ?: java.util.UUID.randomUUID().toString() }
    val serviceName = rememberSaveable { existing?.name ?: uniqueName(preset?.title.orEmpty(), Connections.all(c).map { it.name }) }
    val serviceUrl = rememberSaveable { existing?.baseUrl ?: preset?.baseUrl.orEmpty() }
    val allowHttp = existing?.allowHttp ?: false
    val allowNoKey = existing?.allowNoKey ?: false
    fun draft() = Connection(id, serviceName.trim(), kind, serviceUrl.trim(), allowHttp, allowNoKey, presetTitle)

    var seenBefore by rememberSaveable { mutableStateOf(false) }
    val recreated = remember { seenBefore }
    SideEffect { seenBefore = true }

    val keyState = rememberKeyInputState(
        c = c, id = id, existing = existing, storedKey = "", initialKey = "", restoredToOtherOrigin = false,
        name = { serviceName }, url = { serviceUrl }, draft = ::draft, headlineOnly = true,
    )
    val keyPreset = keyState.keyPreset
    val guided = keyPreset != null && keyPreset.keyPage.isNotBlank()
    LaunchedEffect(guided, keyState.panelAvailable) { if (guided && !keyState.panelAvailable) SetupTrouble.record(c, SetupTrouble.PANEL_UNAVAILABLE) }

    var hideGen by remember { mutableIntStateOf(0) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        val obs = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_STOP) hideGen++ }
        lifecycle.addObserver(obs)
        onDispose { lifecycle.removeObserver(obs) }
    }

    val phoneOnly by PhoneOnly.state.collectAsState()
    val signInAgain by OpenRouterSignIn.signInAgain.collectAsState()
    val closeForm = { keyState.key = ""; BrowserPanel.endSession(c); close() }

    fun continueToConfirm() {
        runCatching {
            val connection = draft()
            val saveKey = keyState.requestKey() ?: throw IllegalStateException("empty")
            connection.validate(saveKey)
            Connections.requireName(c, connection)
            keyState.key = ""
            OpenRouterSignIn.dismissNotice()
            onContinue(connection, saveKey, keyState.pastedClipStamp)
        }.onFailure {
            keyState.messageKind = StatusKind.Problem
            keyState.message = c.getString(R.string.flowscr_err_add)
        }
    }

    FullScreenDialog(closeForm, protectTaps = true) {
        Scaffold(
            containerColor = MaterialTheme.colorScheme.background,
            contentWindowInsets = WindowInsets.safeDrawing,
            topBar = { AppTopBar(existing?.name ?: preset?.title.orEmpty(), onBack = closeForm, backDescription = c.getString(R.string.prv_back)) },
        ) { padding ->
            Box(Modifier.padding(padding)) {
                SettingsColumn {
                    val note = preset?.let { PresetNotes.text(c, it) }
                    if (!note.isNullOrBlank() && GuidedWords.isAllowed(note)) {
                        Text(note, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    key(hideGen) {
                        FormField(
                            c.getString(R.string.prv_api_key),
                            keyState.key,
                            { keyState.key = it; keyState.keyTouched = true; keyState.pastePreview = ""; keyState.offerCheckAnyway = false },
                            secret = true,
                        )
                    }
                    if (guided && keyPreset != null) {
                        androidx.compose.foundation.layout.FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(Spacing.s8), verticalArrangement = Arrangement.spacedBy(Spacing.s8),
                            modifier = Modifier.fillMaxWidth().testTag("key-buttons"),
                        ) {
                            if (keyState.panelAvailable) SecondaryButton(stringResource(R.string.get_key_from, keyPreset.title), keyState::openKeyPage, Modifier.fillMaxWidth())
                            SecondaryButton(stringResource(R.string.paste_key), keyState::pasteKey, Modifier.fillMaxWidth(), enabled = !keyState.loading)
                        }
                        if (keyState.signInAllowed && keyState.panelAvailable && keyState.signInShown) {
                            SecondaryButton(stringResource(R.string.sign_in_with_openrouter), keyState::signIn, Modifier.fillMaxWidth(), enabled = !keyState.loading && !phoneOnly)
                            if (phoneOnly) Text(
                                stringResource(R.string.key_check_phone_only),
                                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        if (keyState.signInAllowed && signInAgain) InlineStatus(stringResource(R.string.sign_in_again), kind = StatusKind.Neutral)
                    }
                    if (keyState.pastePreview.isNotEmpty()) Text(
                        stringResource(R.string.paste_key_pasted, keyState.pastePreview),
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (keyState.offerCheckAnyway) SecondaryButton(stringResource(R.string.paste_key_check_anyway), keyState::checkPastedKey, Modifier.fillMaxWidth(), enabled = !keyState.loading)
                    if ((recreated || keyDropped) && !keyState.keyTouched && keyState.key.isEmpty()) {
                        InlineStatus(stringResource(R.string.paste_key_again), kind = StatusKind.Neutral)
                    }
                    if (keyState.message.isNotEmpty()) InlineStatus(keyState.message, kind = keyState.messageKind)
                    PrimaryButton(c.getString(R.string.l10n_su_g_continue), ::continueToConfirm, Modifier.fillMaxWidth(), enabled = keyState.key.isNotBlank() && !keyState.loading)
                }
            }
        }
    }
}

/** Full-screen connection form: name, address, key and advanced settings. A connection holds no model. Its API key field is masked. */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable internal fun ConnectionEditor(
    c: Context,
    existing: Connection?,
    preset: ConnectionPreset?,
    save: (Connection, Boolean) -> Unit,
    close: () -> Unit,
) {
    val kind = existing?.kind ?: preset!!.kind
    val presetTitle = existing?.preset ?: preset?.title
    // The fields that hold nothing secret are saved, so a browser panel in front cannot cost the user what they typed if Android closes the app.
    var name by rememberSaveable { mutableStateOf(existing?.name ?: uniqueName(preset?.title.orEmpty(), Connections.all(c).map { it.name })) }
    var url by rememberSaveable { mutableStateOf(existing?.baseUrl ?: preset?.baseUrl.orEmpty()) }
    // THE KEY IS NEVER SAVED STATE: Android may write saved state outside the app's encrypted storage. It stays in plain `remember`.
    val storedKey = remember { existing?.let { SecureKeyStorage.profileApiKey(c, it.id) }.orEmpty() }
    // The address is saved state and the stored key is not, so a restored editor can hold an address of another origin than the one the stored key
    // belongs to. Then the stored key is never loaded: it must not be paired with an address the user edited before Android closed the app.
    val restoredToOtherOrigin = remember { existing != null && storedKey.isNotEmpty() && connectionOrigin(url) != connectionOrigin(existing.baseUrl) }
    var http by rememberSaveable { mutableStateOf(startsWithPrivateHttp(existing, preset)) }
    var noKey by rememberSaveable { mutableStateOf(startsKeyless(existing, preset)) }
    var advanced by rememberSaveable { mutableStateOf(http || noKey) }
    // Only the sample test reads this; the connection itself never stores a model.
    var testModel by rememberSaveable { mutableStateOf(existing?.let { defaultModel(it, Task.SPEECH) } ?: preset?.speechModel.orEmpty()) }
    // True when this editor was rebuilt after Android closed the app. The key is gone then, by design, and the editor says so.
    var seenBefore by rememberSaveable { mutableStateOf(false) }
    val recreated = remember { seenBefore }
    SideEffect { seenBefore = true }
    val scope = rememberCoroutineScope()
    val id = rememberSaveable { existing?.id ?: java.util.UUID.randomUUID().toString() }

    fun draft() = Connection(id, name.trim(), kind, url.trim(), http, noKey, presetTitle)
    val keyState = rememberKeyInputState(
        c = c, id = id, existing = existing, storedKey = storedKey,
        initialKey = if (restoredToOtherOrigin) "" else storedKey,
        restoredToOtherOrigin = restoredToOtherOrigin,
        name = { name }, url = { url }, draft = ::draft, headlineOnly = false,
    )
    val keyPreset = keyState.keyPreset

    fun requestKeyOrThrow(): String = keyState.requestKey() ?: throw ConnectionProblem(ConnectionNote.KEY_CLEARED, "The saved key was cleared because the address changed")
    // The guided buttons are for a provider with a key page, while there is no stored key or the field is being edited.
    val guided = keyPreset != null && keyPreset.keyPage.isNotBlank() && (storedKey.isEmpty() || keyState.key != storedKey)
    LaunchedEffect(guided, keyState.panelAvailable) { if (guided && !keyState.panelAvailable) SetupTrouble.record(c, SetupTrouble.PANEL_UNAVAILABLE) }

    val phoneOnly by PhoneOnly.state.collectAsState()
    val signInAgain by OpenRouterSignIn.signInAgain.collectAsState()

    // Typed text that leaving would drop: what differs from what the editor opened with. The key is only compared, never stored for this.
    val openedName = remember { existing?.name ?: uniqueName(preset?.title.orEmpty(), Connections.all(c).map { it.name }) }
    val openedUrl = existing?.baseUrl ?: preset?.baseUrl.orEmpty()
    val openedKey = if (restoredToOtherOrigin) "" else storedKey
    // Read at call time: a Back right after a keystroke must see that keystroke, before the form recomposes.
    // The sample test's model is left out: Save never stores it.
    val isDirty = { name != openedName || url != openedUrl || keyState.key != openedKey }
    // The app keeps the page under a dirty editor open when another app or a shortcut asks for a screen that would close it.
    val page = LocalViewModelStoreOwner.current as? NavBackStackEntry
    fun report(unsaved: Boolean) { page?.savedStateHandle?.set(EDITOR_UNSAVED, unsaved) }
    val dirty = isDirty()
    SideEffect { report(dirty) }
    // The form can go without being closed, when its connection is removed. A page that is being left, or an app that is closing or turning, is no longer
    // resumed, and keeps the flag: the form comes back with it.
    DisposableEffect(page) { onDispose { if (page?.lifecycle?.currentState?.isAtLeast(Lifecycle.State.RESUMED) == true) report(false) } }
    var leaving by remember { mutableStateOf(false) }
    val closeEditor = { report(false); BrowserPanel.endSession(c); close() }
    val requestClose = { if (isDirty()) leaving = true else closeEditor() }

    fun runTest() {
        scope.launch {
            runCatching {
                val connection = draft()
                val sendKey = requestKeyOrThrow()
                connection.validate(sendKey)
                // The person asked for this request, so it goes out even with a forgotten server's address and token.
                PairedForgets.allow(connection.baseUrl, sendKey)
                keyState.loading = true
                keyState.messageKind = StatusKind.Neutral
                keyState.message = c.getString(R.string.prv_connecting)
                // A preset with a key check asks the provider about the key itself: a model list can be public (OpenRouter) or missing (ElevenLabs).
                if (keyCheckPresetFor(connection)?.keyCheck != null) {
                    keyState.showResult(GuidedKeyChecks.run(connection, sendKey))
                    keyState.loading = false
                    return@launch
                }
                val task = if (connection.supports(Task.SPEECH)) Task.SPEECH else Task.POLISH
                val found = discoverModelListFor(connection, task, sendKey)
                when {
                    !found.recognized -> { keyState.messageKind = StatusKind.Neutral; keyState.message = c.connectionNote(ConnectionNote.MODEL_LIST_UNUSUAL) }
                    found.models.isEmpty() -> { keyState.messageKind = StatusKind.Neutral; keyState.message = c.connectionNote(ConnectionNote.MODEL_LIST_EMPTY) }
                    else -> { keyState.messageKind = StatusKind.Success; keyState.message = c.resources.getQuantityString(R.plurals.prv_connected_models, found.models.size, found.models.size) }
                }
            }.onFailure {
                keyState.messageKind = StatusKind.Problem
                keyState.message = it.connectionProblem(c, name)
            }
            keyState.loading = false
        }
    }

    val localNetworkGate = rememberLocalNetworkGate(c) {
        keyState.messageKind = StatusKind.Problem
        keyState.message = c.getString(R.string.l10n_fin_c_net_denied)
    }
    fun testConnection() = localNetworkGate(url) { runTest() }

    fun runSave() {
        runCatching {
            val connection = draft()
            val saveKey = requestKeyOrThrow()
            connection.validate(saveKey)
            Connections.requireName(c, connection)
            // A new address is a new recipient, so Connections.save holds every step of this connection in both flows.
            val held = Connections.save(c, connection, saveKey)
            keyState.key = ""
            // A key pasted from the clipboard is taken off it, but only if the clipboard still holds that same item. The app never puts a key there.
            SensitiveClip.clearIfUnchanged(c, keyState.pastedClipStamp)
            keyState.pastedClipStamp = null
            BrowserPanel.endSession(c)
            OpenRouterSignIn.dismissNotice()
            report(false)
            save(connection, held)
        }.onFailure {
            keyState.messageKind = StatusKind.Problem
            keyState.message = it.connectionProblem(c, name, R.string.prv_check_connection)
        }
    }
    fun saveConnection() = localNetworkGate(url) { runSave() }

    FullScreenDialog(requestClose, protectTaps = true) {
            Scaffold(
                containerColor = MaterialTheme.colorScheme.background,
                // safeDrawing includes the keyboard, so the form is padded by it exactly once.
                contentWindowInsets = WindowInsets.safeDrawing,
                topBar = { AppTopBar(c.getString(if (existing == null) R.string.flowscr_new_connection else R.string.prv_edit_title), onBack = requestClose, backDescription = c.getString(R.string.prv_back)) },
            ) { padding ->
                Box(Modifier.padding(padding)) {
                    SettingsColumn {
                        Text(
                            c.getString(R.string.prv_editor_intro, kind.servesLabel(c)),
                            style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Section(c.getString(R.string.prv_section_connection), style = GroupStyle.Primary) {
                            CardBody(spacing = Spacing.s16) {
                                FormField(c.getString(R.string.prv_name), name, { name = it })
                                // A new origin must not inherit the old key: Test connection and model discovery would send it to the new host.
                FormField(c.getString(R.string.prv_base_url), url, { url = it; if ((existing != null && connectionOrigin(it) != connectionOrigin(existing.baseUrl)) || (keyState.signInKeyHeld && !isOpenRouterAddress(it))) { if (keyState.key.isNotEmpty()) keyState.keyCleared = true; keyState.key = ""; keyState.pastePreview = ""; keyState.offerCheckAnyway = false } }, hint = "https://api.example.com/v1", enabled = !kind.addressLocked)
                                FormField(c.getString(R.string.prv_api_key), keyState.key, { keyState.key = it; keyState.keyTouched = true; keyState.pastePreview = ""; keyState.offerCheckAnyway = false }, secret = true, revealable = keyState.revealable)
                                if (guided && keyPreset != null) {
                                    // Each button takes the full width, so at a large font or a narrow width the label wraps at word breaks inside its own button instead of being clipped.
                                    androidx.compose.foundation.layout.FlowRow(
                                        horizontalArrangement = Arrangement.spacedBy(Spacing.s8), verticalArrangement = Arrangement.spacedBy(Spacing.s8),
                                        modifier = Modifier.fillMaxWidth().testTag("key-buttons"),
                                    ) {
                                        if (keyState.panelAvailable) SecondaryButton(stringResource(R.string.get_key_from, keyPreset.title), keyState::openKeyPage, Modifier.fillMaxWidth())
                                        SecondaryButton(stringResource(R.string.paste_key), keyState::pasteKey, Modifier.fillMaxWidth(), enabled = !keyState.loading)
                                    }
                                    if (keyState.signInAllowed && keyState.panelAvailable && keyState.signInShown) {
                                        SecondaryButton(stringResource(R.string.sign_in_with_openrouter), keyState::signIn, Modifier.fillMaxWidth(), enabled = !keyState.loading && !phoneOnly)
                                        if (phoneOnly) Text(
                                            stringResource(R.string.key_check_phone_only),
                                            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                    if (keyState.signInAllowed && signInAgain) InlineStatus(stringResource(R.string.sign_in_again), kind = StatusKind.Neutral)
                                }
                                if (keyState.pastePreview.isNotEmpty()) Text(
                                    stringResource(R.string.paste_key_pasted, keyState.pastePreview),
                                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                if (keyState.offerCheckAnyway) SecondaryButton(stringResource(R.string.paste_key_check_anyway), keyState::checkPastedKey, Modifier.fillMaxWidth(), enabled = !keyState.loading)
                                // The key is not kept when Android closes the app, so a rebuilt editor with an empty key says to paste it again.
                                if (recreated && !keyState.keyTouched && keyState.key.isEmpty() && name.isNotBlank() && keyPreset?.keyPage?.isNotBlank() == true) {
                                    InlineStatus(stringResource(R.string.paste_key_again), kind = StatusKind.Neutral)
                                }
                                // The wipe above is deliberate (a new address must not inherit the key), so say so instead of clearing it silently.
                                if (keyState.keyCleared) {
                                    InlineStatus(stringResource(R.string.connection_key_cleared_note), kind = StatusKind.Neutral)
                                }
                                if (kind == ConnectionKind.OPENAI_COMPATIBLE && (connectionPresetFor(draft())?.let { it.speechModel.isNotBlank() || it.baseUrl.isBlank() } ?: true)) {
                                    // Collapsed: a long paragraph inside the form card pushed the Test section below the fold.
                                    LearnMoreSettings(willItWorkHelp(c, url), Modifier.testTag("connection-will-it-work"))
                                }
                            }
                        }
                        Section(c.getString(R.string.prv_section_test), style = GroupStyle.Primary) {
                            CardBody(spacing = Spacing.s12) {
                                if (kind.hasModelList || connectionPresetFor(draft())?.keyCheck != null) SecondaryButton(c.getString(if (keyState.loading) R.string.prv_connecting else R.string.prv_test_connection), ::testConnection, Modifier.fillMaxWidth(), enabled = !keyState.loading)
                                InlineStatus(keyState.message, kind = keyState.messageKind)
                                if (kind.speech && draft().supports(Task.SPEECH)) {
                                    FormField(c.getString(R.string.prv_sample_model), testModel, { testModel = it }, hint = c.getString(R.string.prv_sample_model_hint))
                                    SpeechSampleTest(c, { draft().also { it.validate(requestKeyOrThrow()) } }, { requestKeyOrThrow() }, { testModel }, { "auto" })
                                }
                                if (!preset?.note.isNullOrBlank()) {
                                    Text(PresetNotes.text(c, preset!!), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                        }
                        if (!kind.fixedProvider) Column {
                            DisclosureRow(c.getString(R.string.prv_advanced), advanced, { advanced = !advanced }, divider = !advanced)
                            if (advanced) {
                                if (Distribution.allowPlainHttp) SwitchRow(c.getString(R.string.prv_allow_http), c.getString(R.string.prv_allow_http_body), http, { http = it; keyState.message = String() })
                                SwitchRow(c.getString(R.string.prv_keyless), c.getString(R.string.prv_keyless_body), noKey, { noKey = it; keyState.message = String() }, divider = false)
                            }
                        }
                        PrimaryButton(c.getString(R.string.prv_save_connection), ::saveConnection, Modifier.fillMaxWidth(), enabled = !keyState.loading)
                        LearnMoreSettings(c.getString(R.string.prv_editor_learn))
                    }
                }
            }
        if (leaving) {
            // The tap that asked can be the first of a double tap, and two of the answers close the form.
            val armed = rememberArmedAfterTap()
            AdaptiveAlertDialog(
                onDismissRequest = { leaving = false },
                title = { Text(c.getString(R.string.note_unsaved_title)) },
                confirmButton = {
                    TextButton({ leaving = false; saveConnection() }, enabled = armed && !keyState.loading) { Text(c.getString(R.string.note_unsaved_save)) }
                },
                dismissButton = {
                    Row {
                        TextButton({ leaving = false }) { Text(c.getString(R.string.note_unsaved_keep)) }
                        TextButton({ leaving = false; closeEditor() }, enabled = armed) { Text(c.getString(R.string.note_unsaved_discard)) }
                    }
                }, protectTaps = true
            )
        }
    }
}

/** A run of the sign in key this long, or half of a short key, means a text still holds it. Longer than the start every OpenRouter key shares. */
private const val SIGN_IN_PIECE = 16

/** True when [text] holds [made] or an edited piece of it: one changed, added or removed character always leaves such a run. */
private fun holdsPieceOf(text: String, made: String): Boolean {
    if (made.isEmpty()) return false
    val run = minOf(SIGN_IN_PIECE, made.length / 2).coerceAtLeast(1)
    return (0..made.length - run).any { text.contains(made.substring(it, it + run)) }
}

/** True when [url] has the origin of the OpenRouter preset. */
private fun isOpenRouterAddress(url: String): Boolean =
    connectionOrigin(url) == connectionOrigin(CONNECTION_PRESETS.first { it.title == OpenRouterSignIn.PRESET_TITLE }.baseUrl)

/**
 * The key a request from the connection editor may carry, or null when it may not. A key that came from storage ([storedKey], as opposed to one typed
 * or pasted in this editor) belongs to [existing]'s origin and is never used for another one, so an edited address cannot receive it.
 */
internal fun keyForRequest(existing: Connection?, storedKey: String, key: String, url: String): String? {
    val k = key.trim()
    if (existing != null && storedKey.isNotEmpty() && k == storedKey.trim() && connectionOrigin(url) != connectionOrigin(existing.baseUrl)) return null
    return k
}

/** The longest text Paste key accepts as a key. A clipboard holding a transcript or a page of text is not a key and is never put in the field. */
internal const val MAX_PASTED_KEY = 512

/** How the editor asks a provider about a key. A test replaces [run] to count requests; production uses [KeyCheck.checkKey]. */
internal object GuidedKeyChecks {
    @androidx.annotation.VisibleForTesting internal var run: suspend (Connection, String) -> KeyCheckResult = { connection, key -> KeyCheck.checkKey(connection, key) }
}

/** The activity under this context, or null. The browser panel launches from an activity. */
internal tailrec fun Context.hostActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.hostActivity()
    else -> null
}

/** The "Will it work?" line of the custom connection editor. [address] is what the user typed so far. */
internal fun willItWorkHelp(c: Context, address: String): String {
    val shown = address.trim().trimEnd('/').ifBlank { c.getString(R.string.prv_your_address) }
    return c.getString(R.string.prv_will_it_work, shown)
}

/**
 * The cleanup choice exactly as the user made it: blank (none), the paired server, or a text connection with a model; otherwise an error.
 * The writing model is never substituted. Cleanup that is off needs no choice.
 */
internal fun resolveCleanupRoute(cleanup: Boolean, cleanupId: String, cleanupModel: String, connections: List<Connection>, fillersOnly: Boolean = false): String {
    // Remove fillers only runs on the phone, so it needs no polishing step. The This phone step has no connection and no model name to check.
    require(!cleanup || fillersOnly || cleanupId == PAIRED_SERVER_ID || cleanupId == PHONE_TARGET || (cleanupModel.isNotBlank() && connections.any { it.id == cleanupId && it.supports(Task.POLISH) })) {
        UserText.POLISH_CHOICE_NEEDED
    }
    return cleanupId
}

/** The preset list for a new connection. With [speechFirst], the presets that can transcribe lead, each group keeping its own order. */
internal fun presetPickerOrder(presets: List<ConnectionPreset>, speechFirst: Boolean): List<ConnectionPreset> =
    if (speechFirst) presets.filterNot { it.textOnly } + presets.filter { it.textOnly } else presets

/** A preset's row text. A provider that only writes text carries a "Text only" tag, so nobody spends a key on it expecting dictation. */
internal fun presetPickerLabel(c: Context, preset: ConnectionPreset): String =
    if (preset.textOnly) c.getString(R.string.prv_preset_text_only, preset.title) else preset.title

/** True when First Run still waits for a cloud key and [connection], just saved, cannot transcribe. */
internal fun savedTextOnlyWhileWaiting(prefs: SharedPreferences, connection: Connection): Boolean =
    !connection.supports(Task.SPEECH) && prefs.getString(FirstRun.PENDING_KEY, null) == FirstRunChoice.CLOUD.key

/** The Allow private HTTP switch when the editor opens: the saved choice, else on for a local preset where this build allows plain HTTP. */
internal fun startsWithPrivateHttp(existing: Connection?, preset: ConnectionPreset?, allowPlainHttp: Boolean = Distribution.allowPlainHttp): Boolean =
    allowPlainHttp && (existing?.allowHttp ?: (preset?.local == true))

/** The Keyless server switch when the editor opens: the saved choice, else on for a local preset. */
internal fun startsKeyless(existing: Connection?, preset: ConnectionPreset?): Boolean = existing?.allowNoKey ?: (preset?.local == true)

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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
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
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal data class DiscoveredModel(val id:String,val name:String)

/** Parses an OpenAI style `data[]` or Gemini `models[]` list; sorted by name, one entry per id. */
internal fun parseModels(json:String,role:String,openRouter:Boolean,deepgram:Boolean=false,gemini:Boolean=false):List<DiscoveredModel> {
    val root=JsonGuard.objectValue(json)
    val found=when {
        deepgram && root.has("stt") -> return DeepgramSpeechEngine.parseModels(json)
        root.has("models") -> {
            val array=root.getJSONArray("models")
            (0 until array.length()).map {array.getJSONObject(it)}.filter {item->!gemini || GeminiSpeechEngine.speechModel(item)}.map {item->
                val id=item.getString("name").removePrefix("models/")
                DiscoveredModel(id,item.optString("displayName").ifBlank {id})
            }
        }
        root.has("data") -> {
            val data=root.getJSONArray("data")
            (0 until data.length()).map {data.getJSONObject(it)}.filter {item->
                val modalities=item.optJSONObject("architecture")?.optJSONArray("output_modalities")
                !(openRouter && role=="speech" && modalities!=null && (0 until modalities.length()).none {modalities.optString(it)=="transcription"})
            }.map {item->
                val id=item.getString("id")
                DiscoveredModel(id,item.optString("name").ifBlank {id})
            }
        }
        else -> emptyList()
    }
    return found.distinctBy {it.id}.sortedBy {it.name.lowercase()}
}

/** True when [json] is an object with a `data[]` or `models[]` list: the two shapes [parseModels] understands. */
internal fun isModelListFormat(json:String,deepgram:Boolean=false):Boolean = try {
    val root=JsonGuard.objectValue(json)
    root.optJSONArray("models")!=null || root.optJSONArray("data")!=null || (deepgram && root.optJSONArray("stt")!=null)
} catch(_:Exception) {false}

/** A model list answer. [recognized] is false when the service answered 2xx but not in the usual format, so an empty [models] means nothing. */
internal data class ModelList(val models:List<DiscoveredModel>,val recognized:Boolean=true)

internal fun ProviderProfile.isOpenRouter()=baseUrl.trim().toHttpUrlOrNull()?.host=="openrouter.ai"

internal suspend fun discoverModels(profile:ProviderProfile,key:String):List<DiscoveredModel> = discoverModelList(profile,key).models

/** The model list request got an HTTP answer that is not a success. [code] tells "this address has no model list" (404, 405, 501) from a rejected key or a server error. */
internal class ModelListHttpException(val code:Int,message:String):IllegalArgumentException(message)

internal suspend fun discoverModelList(profile:ProviderProfile,key:String):ModelList = suspendCancellableCoroutine { continuation ->
    val client=OkHttpClient.Builder().privateHttpOnly().followRedirects(false).followSslRedirects(false).callTimeout(20,TimeUnit.SECONDS).build()
    val request=Request.Builder().url(profile.modelsUrl()).header("User-Agent","BabbleScribe/0.3.0 Android")
    if(profile.protocol=="anthropic") {
        request.header("anthropic-version","2023-06-01")
        if(key.isNotBlank())request.header("x-api-key",key)
    } else if(profile.protocol=="gemini" || profile.protocol==GeminiSpeechEngine.PROTOCOL) {
        if(key.isNotBlank())request.header("x-goog-api-key",key)
    } else if(profile.protocol=="deepgram") {
        request.header("Authorization","Token $key")
    } else if(key.isNotBlank())request.header("Authorization","Bearer $key")
    val call=client.newCall(request.build())
    continuation.invokeOnCancellation {call.cancel()}
    call.enqueue(object:Callback {
        override fun onFailure(call:Call,e:IOException) {
            if(continuation.isActive)continuation.resumeWithException(IOException(COULD_NOT_CONNECT_MESSAGE))
        }
        override fun onResponse(call:Call,response:Response) {
            val result=runCatching {response.use {
                if(!it.isSuccessful) throw ModelListHttpException(it.code,if(profile.protocol=="deepgram" && it.code in setOf(401,403)) "Key rejected by ${DeepgramSpeechEngine.NAME}" else "Connection returned HTTP ${it.code}; check the key and address")
                val source=it.body?.source() ?: error("Empty response")
                source.request(2_000_001)
                require(source.buffer.size<=2_000_000) {"Model list is too large"}
                val text=source.buffer.readUtf8()
                val deepgram=profile.protocol=="deepgram"
                if(isModelListFormat(text,deepgram)) ModelList(parseModels(text,profile.role,profile.isOpenRouter(),deepgram,gemini=profile.protocol==GeminiSpeechEngine.PROTOCOL)) else ModelList(emptyList(),recognized=false)
            }}
            if(continuation.isActive)result.fold({continuation.resume(it)},{continuation.resumeWithException(it)})
        }
    })
}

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
            },
        ) {
            DialogText(c.getString(R.string.prv_unused_intro))
            DialogText(unused.joinToString("\n") { it.name })
            DialogText(c.getString(R.string.prv_unused_keys))
        }
    }
    deleting?.let { connection ->
        EditorialDialog(
            c.getString(R.string.prv_delete_title, connection.name), onDismiss = { deleting = null },
            confirmText = c.getString(R.string.prv_delete_connection), dismissText = c.getString(R.string.prv_keep_connection),
            onConfirm = {
                Connections.remove(c, connection)
                listVersion++
                deleting = null
            },
        ) {
            DialogText(c.getString(R.string.prv_delete_body))
            connectionPresetFor(connection)?.takeIf { it.baseUrl.startsWith("https://") }?.let { DialogText(c.getString(R.string.delete_key_still_works, it.title)) }
        }
    }
}

/** Full-screen connection form: name, address, key and advanced settings. A connection holds no model. Its API key field is masked. */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable internal fun ConnectionEditor(c: Context, existing: Connection?, preset: ConnectionPreset?, save: (Connection, Boolean) -> Unit, close: () -> Unit) {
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
    var key by remember { mutableStateOf(if (restoredToOtherOrigin) "" else storedKey) }
    // True once an address change has cleared a key that was in the field, so the note only appears when it is true.
    var keyCleared by remember { mutableStateOf(restoredToOtherOrigin) }
    var http by rememberSaveable { mutableStateOf(startsWithPrivateHttp(existing, preset)) }
    var noKey by rememberSaveable { mutableStateOf(startsKeyless(existing, preset)) }
    var advanced by rememberSaveable { mutableStateOf(http || noKey) }
    // Only the sample test reads this; the connection itself never stores a model.
    var testModel by rememberSaveable { mutableStateOf(existing?.let { defaultModel(it, Task.SPEECH) } ?: preset?.speechModel.orEmpty()) }
    // True when this editor was rebuilt after Android closed the app. The key is gone then, by design, and the editor says so.
    var seenBefore by rememberSaveable { mutableStateOf(false) }
    val recreated = remember { seenBefore }
    SideEffect { seenBefore = true }
    // Set once the user typed, pasted or cleared the key in this run of the editor.
    var keyTouched by remember { mutableStateOf(false) }
    // The clip timestamp of a key pasted into the field, so Save can clear exactly that clip. Null when nothing was pasted. Kept when the user fixes a
    // character: clearIfUnchanged clears only a clip that still has this timestamp. Holds no key.
    var pastedClipStamp by remember { mutableStateOf<Long?>(null) }
    var pastePreview by remember { mutableStateOf("") }
    // After a paste that was not checked on its own: the user may ask for the check.
    var offerCheckAnyway by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    var messageKind by remember { mutableStateOf(StatusKind.Neutral) }
    var loading by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val id = rememberSaveable { existing?.id ?: java.util.UUID.randomUUID().toString() }

    fun draft() = Connection(id, name.trim(), kind, url.trim(), http, noKey, presetTitle)
    val keyPreset = connectionPresetFor(draft())

    /**
     * The key a request may carry, or null when it may not. THE ONE GATE for Test, Save, the paste check and the sample test: a key that came from
     * storage (not one typed or pasted in this editor) is never used for any origin but its connection's own.
     */
    fun requestKey(): String? = keyForRequest(existing, storedKey, key, url)
    fun requestKeyOrThrow(): String = requestKey() ?: throw IllegalArgumentException(c.getString(R.string.connection_key_cleared_note))
    val panelAvailable = remember { BrowserPanel.available(c) }
    // The guided buttons are for a provider with a key page, while there is no stored key or the field is being edited.
    val guided = keyPreset != null && keyPreset.keyPage.isNotBlank() && (storedKey.isEmpty() || key != storedKey)
    // Get a key is hidden for lack of a browser panel: keep the code once per editor opening, never the provider.
    LaunchedEffect(guided, panelAvailable) { if (guided && !panelAvailable) SetupTrouble.record(c, SetupTrouble.PANEL_UNAVAILABLE) }

    fun showResult(result: KeyCheckResult) {
        when (result) {
            KeyCheckResult.Works -> { messageKind = StatusKind.Success; message = c.getString(R.string.key_check_works) }
            is KeyCheckResult.Rejected -> { SetupTrouble.record(c, SetupTrouble.KEY_CHECK_REJECTED); messageKind = StatusKind.Problem; message = keyCheckLine(c, R.string.key_check_rejected, result.message) }
            is KeyCheckResult.CouldNotCheck -> { messageKind = StatusKind.Neutral; message = keyCheckLine(c, R.string.key_check_could_not, result.message) }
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
        // The connection and the key are taken together, now, so an address edit while the request runs cannot pair this key with a new address.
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
                .onFailure { if (key.trim() == asked) { messageKind = StatusKind.Problem; message = it.message ?: c.getString(R.string.prv_could_not_connect) } }
            loading = false
        }
    }

    /**
     * The one path for a key that arrives as text: Paste key (with the clip's timestamp, for the clean up after Save) and the text menu (no clip, so
     * [clipStamp] is null). Cleans the text, fills the masked field, shows the preview and shape verdict, and checks the key only when that is safe.
     */
    fun applyKeyText(raw: String, clipStamp: Long?) {
        // The cap applies to the raw text: cleaning removes spaces, so a long sentence would otherwise shrink into something key sized.
        val cleaned = if (raw.length > MAX_PASTED_KEY) "" else KeyCleaner.clean(raw)
        if (cleaned.isEmpty() || cleaned.length > MAX_PASTED_KEY) {
            messageKind = StatusKind.Neutral
            message = c.getString(R.string.paste_key_empty)
            return
        }
        key = cleaned
        // A key arrived by hand, so the old "Sign in again" notice no longer describes this connection.
        OpenRouterSignIn.dismissNotice()
        keyCleared = false
        keyTouched = true
        pastedClipStamp = clipStamp
        pastePreview = KeyCleaner.maskedPreview(cleaned)
        val provider = keyPreset ?: return
        val verdict = KeyCleaner.shapeVerdict(provider, cleaned)
        val ownAddress = connectionOrigin(url) == connectionOrigin(provider.baseUrl)
        offerCheckAnyway = false
        when {
            verdict is ShapeVerdict.LooksLike -> {
                messageKind = StatusKind.Problem
                message = c.getString(R.string.key_shape_looks_like, verdict.other.title) + ". " + c.getString(R.string.paste_key_nothing_sent)
                offerCheckAnyway = provider.keyCheck != null
            }
            verdict is ShapeVerdict.DoesNotMatch -> {
                messageKind = StatusKind.Problem
                message = c.getString(R.string.key_shape_mismatch, provider.title) + ". " + c.getString(R.string.paste_key_nothing_sent)
                offerCheckAnyway = provider.keyCheck != null
            }
            !ownAddress -> {
                messageKind = StatusKind.Neutral
                message = c.getString(R.string.paste_key_other_address, provider.title)
                offerCheckAnyway = provider.keyCheck != null
            }
            provider.keyCheck == null -> { messageKind = StatusKind.Neutral; message = String() }
            // Only a key that fits the provider's own shape is sent on its own. A preset with no shape (OpenAI, ElevenLabs, ...) cannot tell a key from
            // a stray transcript or password, so it waits for the second tap.
            verdict is ShapeVerdict.Matches -> checkPastedKey()
            else -> {
                messageKind = StatusKind.Neutral
                message = c.getString(R.string.paste_key_nothing_sent)
                offerCheckAnyway = true
            }
        }
    }

    /** Reads the clipboard (only because the user tapped Paste key), cleans the text, fills the field and checks it when that is safe. */
    fun pasteKey() {
        val clipboard = c.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        // Plain text only: never coerce a link or a file into text.
        val raw = clipboard.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString().orEmpty()
        applyKeyText(raw, SensitiveClip.currentTimestamp(c))
    }

    // A key sent from the text menu waits in the inbox. Only the editor that opened the page may take it; the rest of the path is the Paste path.
    val inboxText by GuidedKeyInbox.pending.collectAsState()
    LaunchedEffect(inboxText) {
        if (inboxText != null && BrowserPanel.activeSession()?.editorId == id) GuidedKeyInbox.take()?.let { applyKeyText(it, null) }
    }

    fun openKeyPage() {
        val provider = keyPreset ?: return
        val activity = c.hostActivity() ?: return
        BrowserPanel.open(activity, provider.keyPage, provider, id)
    }

    // Sign in with OpenRouter (guided connect PR 5). Shown only for the OpenRouter preset, when a browser panel exists and babblescribe.com is verified
    // for this app (or the phone is Android 11, which cannot be asked). Greyed out under On this phone only: the app's own exchange would break that promise.
    val phoneOnly by PhoneOnly.state.collectAsState()
    val signInAgain by OpenRouterSignIn.signInAgain.collectAsState()
    val signInShown = remember { OpenRouterSignIn.available(c) }
    val isOpenRouter = keyPreset?.title == OpenRouterSignIn.PRESET_TITLE
    val signInPreset = keyPreset
    // Auth Tab's launcher is registered straight on the registry (as rememberLauncherForActivityResult does), because registering through the activity throws
    // once it is started. A result after Android closed the app is delivered here too, and finds no sign in waiting.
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
                    when (val outcome = OpenRouterSignIn.completeFromAuthTab(c, result.resultCode, result.resultUri)) {
                        SignInOutcome.Key, SignInOutcome.Again, SignInOutcome.Ignored -> Unit
                        SignInOutcome.PhoneOnly -> { messageKind = StatusKind.Neutral; message = c.getString(R.string.key_check_phone_only) }
                        is SignInOutcome.Failed -> {
                            // The browser could not tie the domain to this app: the panel and the App Link are the other way back.
                            val activity = c.hostActivity()
                            if (outcome.code == "SIGN_IN_NOT_VERIFIED" && activity != null && signInPreset != null && OpenRouterSignIn.resumeInPanel(activity, signInPreset)) Unit
                            else { messageKind = StatusKind.Neutral; message = c.getString(R.string.sign_in_failed) }
                        }
                        else -> { messageKind = StatusKind.Neutral; message = c.getString(R.string.sign_in_failed) }
                    }
                }
            }
        }
    }
    DisposableEffect(signInLauncher) { onDispose { signInLauncher?.unregister() } }

    fun signIn() {
        val provider = keyPreset ?: return
        val activity = c.hostActivity() ?: return
        if (PhoneOnly.isOn()) { messageKind = StatusKind.Neutral; message = c.getString(R.string.key_check_phone_only); return }
        if (!OpenRouterSignIn.start(activity, id, provider, signInLauncher)) { messageKind = StatusKind.Neutral; message = c.getString(R.string.sign_in_failed) }
    }

    val closeEditor = { BrowserPanel.endSession(c); close() }

    fun runTest() {
        scope.launch {
            runCatching {
                val connection = draft()
                val sendKey = requestKeyOrThrow()
                connection.validate(sendKey)
                loading = true
                messageKind = StatusKind.Neutral
                message = c.getString(R.string.prv_connecting)
                // A preset with a key check asks the provider about the key itself: a model list can be public (OpenRouter) or missing (ElevenLabs).
                if (connectionPresetFor(connection)?.keyCheck != null) {
                    showResult(GuidedKeyChecks.run(connection, sendKey))
                    loading = false
                    return@launch
                }
                val task = if (connection.supports(Task.SPEECH)) Task.SPEECH else Task.POLISH
                val found = discoverModelListFor(connection, task, sendKey)
                when {
                    !found.recognized -> { messageKind = StatusKind.Neutral; message = MODEL_LIST_UNUSUAL }
                    found.models.isEmpty() -> { messageKind = StatusKind.Neutral; message = MODEL_LIST_EMPTY }
                    else -> { messageKind = StatusKind.Success; message = c.resources.getQuantityString(R.plurals.prv_connected_models, found.models.size, found.models.size) }
                }
            }.onFailure {
                messageKind = StatusKind.Problem
                message = it.message ?: c.getString(R.string.prv_could_not_connect)
            }
            loading = false
        }
    }

    val localNetworkGate = rememberLocalNetworkGate(c) {
        messageKind = StatusKind.Problem
        message = c.getString(R.string.l10n_fin_c_net_denied)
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
            key = ""
            // A key pasted from the clipboard is taken off it, but only if the clipboard still holds that same item. The app never puts a key there.
            SensitiveClip.clearIfUnchanged(c, pastedClipStamp)
            pastedClipStamp = null
            BrowserPanel.endSession(c)
            OpenRouterSignIn.dismissNotice()
            save(connection, held)
        }.onFailure {
            messageKind = StatusKind.Problem
            message = it.message ?: c.getString(R.string.prv_check_connection)
        }
    }
    fun saveConnection() = localNetworkGate(url) { runSave() }

    FullScreenDialog(closeEditor) {
            Scaffold(
                containerColor = MaterialTheme.colorScheme.background,
                // safeDrawing includes the keyboard, so the form is padded by it exactly once.
                contentWindowInsets = WindowInsets.safeDrawing,
                topBar = { AppTopBar(c.getString(if (existing == null) R.string.flowscr_new_connection else R.string.prv_edit_title), onBack = closeEditor, backDescription = c.getString(R.string.prv_back)) },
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
                FormField(c.getString(R.string.prv_base_url), url, { url = it; if (existing != null && connectionOrigin(it) != connectionOrigin(existing.baseUrl)) { if (key.isNotEmpty()) keyCleared = true; key = ""; pastePreview = ""; offerCheckAnyway = false } }, hint = "https://api.example.com/v1", enabled = !kind.addressLocked)
                                FormField(c.getString(R.string.prv_api_key), key, { key = it; keyTouched = true; pastePreview = ""; offerCheckAnyway = false }, secret = true)
                                if (guided && keyPreset != null) {
                                    // Each button takes the full width, so at a large font or a narrow width the label wraps at word breaks inside its own button instead of being clipped.
                                    androidx.compose.foundation.layout.FlowRow(
                                        horizontalArrangement = Arrangement.spacedBy(Spacing.s8), verticalArrangement = Arrangement.spacedBy(Spacing.s8),
                                        modifier = Modifier.fillMaxWidth().testTag("key-buttons"),
                                    ) {
                                        if (panelAvailable) SecondaryButton(stringResource(R.string.get_key_from, keyPreset.title), ::openKeyPage, Modifier.fillMaxWidth())
                                        SecondaryButton(stringResource(R.string.paste_key), ::pasteKey, Modifier.fillMaxWidth(), enabled = !loading)
                                    }
                                    if (isOpenRouter && panelAvailable && signInShown) {
                                        SecondaryButton(stringResource(R.string.sign_in_with_openrouter), ::signIn, Modifier.fillMaxWidth(), enabled = !loading && !phoneOnly)
                                        if (phoneOnly) Text(
                                            stringResource(R.string.key_check_phone_only),
                                            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                    if (isOpenRouter && signInAgain) InlineStatus(stringResource(R.string.sign_in_again), kind = StatusKind.Neutral)
                                }
                                if (pastePreview.isNotEmpty()) Text(
                                    stringResource(R.string.paste_key_pasted, pastePreview),
                                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                if (offerCheckAnyway) SecondaryButton(stringResource(R.string.paste_key_check_anyway), ::checkPastedKey, Modifier.fillMaxWidth(), enabled = !loading)
                                // The key is not kept when Android closes the app, so a rebuilt editor with an empty key says to paste it again.
                                if (recreated && !keyTouched && key.isEmpty() && name.isNotBlank() && keyPreset?.keyPage?.isNotBlank() == true) {
                                    InlineStatus(stringResource(R.string.paste_key_again), kind = StatusKind.Neutral)
                                }
                                // The wipe above is deliberate (a new address must not inherit the key), so say so instead of clearing it silently.
                                if (keyCleared) {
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
                                if (kind.hasModelList || connectionPresetFor(draft())?.keyCheck != null) SecondaryButton(c.getString(if (loading) R.string.prv_connecting else R.string.prv_test_connection), ::testConnection, Modifier.fillMaxWidth(), enabled = !loading)
                                InlineStatus(message, kind = messageKind)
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
                                if (Distribution.allowPlainHttp) SwitchRow(c.getString(R.string.prv_allow_http), c.getString(R.string.prv_allow_http_body), http, { http = it; message = String() })
                                SwitchRow(c.getString(R.string.prv_keyless), c.getString(R.string.prv_keyless_body), noKey, { noKey = it; message = String() }, divider = false)
                            }
                        }
                        PrimaryButton(c.getString(R.string.prv_save_connection), ::saveConnection, Modifier.fillMaxWidth(), enabled = !loading)
                        LearnMoreSettings(c.getString(R.string.prv_editor_learn))
                    }
                }
            }
    }
}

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

/** A key check result line: our words, then the provider's own words when it gave any. */
internal fun keyCheckLine(c: Context, headline: Int, providerMessage: String): String =
    c.getString(headline).let { if (providerMessage.isBlank()) it else "$it ($providerMessage)" }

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

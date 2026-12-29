package dev.sudharsana.babbleflow

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat
import android.inputmethodservice.InputMethodService
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import dev.sudharsana.babbleflow.ui.theme.appearanceIsDark
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.runtime.LaunchedEffect

/**
 * The BabbleScribe voice keyboard. A thin shell: it hosts the Compose panel, turns input method callbacks into
 * [VoiceKeyboardSession] calls and performs edits through the InputConnection. It runs in the app process and
 * drives the same [StudioController] as the floating mic and the Recorder. It never logs field or dictated text.
 */
class VoiceKeyboardService : InputMethodService(), LifecycleOwner, SavedStateRegistryOwner, ViewModelStoreOwner {
    private val lifecycleRegistry = LifecycleRegistry(this)
    private val savedStateController = SavedStateRegistryController.create(this)
    private val store = ViewModelStore()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var appearance by mutableStateOf("System")
    private var preview by mutableStateOf<SpeechPreview?>(null)
    private var missingLanguages by mutableStateOf<Set<String>>(emptySet())
    private var dock by mutableStateOf(KeyboardDock.CENTER)
    private var selectionStart = 0
    private var selectionEnd = 0
    private var lastView: ComposeView? = null
    internal lateinit var session: VoiceKeyboardSession
        private set

    override val lifecycle: Lifecycle get() = lifecycleRegistry
    override val savedStateRegistry: SavedStateRegistry get() = savedStateController.savedStateRegistry
    override val viewModelStore: ViewModelStore get() = store

    private val host = object : KeyboardHost {
        override fun commit(text: String): Boolean {
            val ic = currentInputConnection ?: return false
            var ok = true
            ic.beginBatchEdit()
            try {
                for (piece in chunkForCommit(text)) ok = ic.commitText(piece, 1) && ok
            } finally { ic.endBatchEdit() }
            return ok
        }
        override fun textBeforeCursor(): CharSequence? = currentInputConnection?.getTextBeforeCursor(1, 0)
        override fun panelVisible(): Boolean = isInputViewShown
        override fun switchBack(): Boolean = switchToPreviousInputMethod() || switchToNextInputMethod(false)
        override fun openMicPermission() {
            startActivity(Intent(this@VoiceKeyboardService, MicPermissionActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
        override fun refusedNotice(stepId: String): String? = refusedModelAction(this@VoiceKeyboardService, stepId, Task.SPEECH)?.notice(this@VoiceKeyboardService)
        override fun openApp(screen: String) {
            startActivity(Intent(this@VoiceKeyboardService, MainActivity::class.java).putExtra("screen", screen)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        }
        override fun openModels(language: String) {
            startActivity(Intent(this@VoiceKeyboardService, MainActivity::class.java).putExtra("screen", Routes.MODELS).putExtra("language", language)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        }
        override fun postResultNotification(state: StudioState, kept: Boolean) {
            if (kept) postResultNotification(this@VoiceKeyboardService, state, getString(R.string.vk_notify_kept_title), getString(R.string.vk_notify_kept_text))
            else postResultNotification(this@VoiceKeyboardService, state)
        }
        override fun micGranted(): Boolean = micGranted(this@VoiceKeyboardService)
        override fun keyguardLocked(): Boolean = getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == true
        override fun autoReturn(): Boolean = appPrefs().getBoolean("voice_keyboard_auto_return", true)
        override fun audioKept(sessionId: String): Boolean = VoiceRecordingStore.get(this@VoiceKeyboardService).listed(sessionId)
        override fun pillWords(): PillWords = ContextPillWords(this@VoiceKeyboardService)
        override fun undoInsert(inserted: String): UndoOutcome {
            val ic = currentInputConnection ?: return UndoOutcome.NO_CONNECTION
            return undoOnConnection(ic, inserted)
        }
    }

    override fun onCreate() {
        super.onCreate()
        savedStateController.performAttach()
        savedStateController.performRestore(null)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
        session = VoiceKeyboardSession(RecordingRuntime.get(this), host, scope)
        // Delivery must keep working while the panel is hidden, so the collector is not tied to the input view.
        session.begin()
        // Screen off or lock must end a take even if the system never hides the panel first.
        ContextCompat.registerReceiver(this, screenOff, IntentFilter(Intent.ACTION_SCREEN_OFF), ContextCompat.RECEIVER_NOT_EXPORTED)
        receiverRegistered = true
    }

    private var receiverRegistered = false
    private val screenOff = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) { session.onPanelHidden() }
    }

    override fun onCreateInputView(): View {
        lastView?.disposeComposition()
        attachOwners(window.window?.decorView, this)
        val view = ComposeView(this)
        attachOwners(view, this)
        view.setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
        appearance = appPrefs().getString("appearance", "System") ?: "System"
        preview = SpeechPreview.read(this)
        dock = KeyboardDock.read(appPrefs())
        // The panel draws its own rounded top corners and the colour under the navigation bar, so the window must not paint behind them.
        runCatching { window.window?.setBackgroundDrawableResource(android.R.color.transparent) }
        view.setContent {
            val dark = appearanceIsDark(appearance)
            runCatching {
                val w = window.window
                if (w != null) WindowInsetsControllerCompat(w, w.decorView).isAppearanceLightNavigationBars = !dark
            }
            val panelUi = session.ui.collectAsState().value
            // The toggle's "not downloaded" markers are read off the main thread when the pair appears or changes.
            LaunchedEffect(panelUi.toggle?.pair) { refreshMissing() }
            // The speech route depends on On this phone only, so the language chip is read again, off the main thread, when it changes.
            val onPhoneOnly = PhoneOnly.state.collectAsState().value
            LaunchedEffect(onPhoneOnly) { preview = withContext(Dispatchers.IO) { SpeechPreview.read(this@VoiceKeyboardService) } }
            // A model that finishes downloading while the keyboard is open clears its marker.
            LaunchedEffect(Unit) {
                ModelDownloader.states.map { all -> all.filterValues { it is DownloadState.Done }.keys }.distinctUntilChanged().drop(1).collect { refreshMissing() }
            }
            BabbleFlowTheme(dark) {
                VoiceKeyboardPanel(
                    panelUi, actions, preview, dock, missingLanguages,
                    phoneOnly = onPhoneOnly, onPhoneOnly = { if (PhoneOnly.mayChange(it, host.keyguardLocked())) PhoneOnly.set(this@VoiceKeyboardService, it) },
                )
            }
        }
        lastView = view
        return view
    }

    private var missingJob: Job? = null
    /**
     * Reads which pair languages have no model, off the main thread. A newer read cancels the older one, and a result is dropped when the pair it was
     * read for is no longer the current one, so a slow read can never overwrite a newer answer.
     */
    private fun refreshMissing() {
        missingJob?.cancel()
        val pair = LanguagePair.state.value
        if (pair == null) { missingLanguages = emptySet(); return }
        missingJob = scope.launch {
            val found = withContext(Dispatchers.IO) { LanguageToggleRules.missing(this@VoiceKeyboardService, pair) }
            if (LanguagePair.state.value == pair) missingLanguages = found
        }
    }

    private val actions by lazy {
        PanelActions(
            micDown = { session.micDown() }, micUp = { session.micUp() }, micCancel = { session.micCancel() }, micClick = { session.micClick() },
            discard = { session.discard() }, statusTap = { session.statusTap() },
            openApp = { session.ui.value.openApp?.let { session.openApp(it) } },
            backspace = { session.keyPressed(); backspace() },
            space = { session.keyPressed(); currentInputConnection?.commitText(" ", 1) },
            enter = { session.keyPressed(); enter() },
            undo = { session.undo() },
            setLanguage = { session.setLanguage(it) },
            openModels = { session.openModels(it) },
            dock = { next -> KeyboardDock.write(appPrefs(), next); dock = next },
            switchKeyboard = {
                session.keyPressed()
                if (!host.switchBack()) getSystemService(InputMethodManager::class.java)?.showInputMethodPicker()
            },
            pickKeyboard = { session.keyPressed(); getSystemService(InputMethodManager::class.java)?.showInputMethodPicker() },
        )
    }

    private fun backspace() {
        val ic = currentInputConnection ?: return
        // A selection is replaced with nothing. Otherwise a key event removes one character, surrogate pairs included.
        if (selectionStart != selectionEnd) ic.commitText("", 1) else sendDownUpKeyEvents(KeyEvent.KEYCODE_DEL)
    }

    private fun enter() {
        val ic = currentInputConnection ?: return
        val action = session.ui.value.enter
        when (action.kind) {
            EnterAction.Kind.NEWLINE -> ic.commitText("\n", 1)
            EnterAction.Kind.KEY_EVENT -> sendDownUpKeyEvents(KeyEvent.KEYCODE_ENTER)
            EnterAction.Kind.EDITOR_ACTION -> ic.performEditorAction(action.action)
        }
    }

    override fun onEvaluateFullscreenMode(): Boolean = false

    override fun onStartInput(attribute: EditorInfo?, restarting: Boolean) {
        super.onStartInput(attribute, restarting)
        // A new field need not report its selection, so the last field's one must not stay behind.
        selectionStart = attribute?.initialSelStart?.takeIf { it >= 0 && attribute.initialSelEnd >= 0 } ?: 0
        selectionEnd = attribute?.initialSelEnd?.takeIf { it >= 0 && attribute.initialSelStart >= 0 } ?: 0
        session.onStartInput(attribute, restarting)
    }

    override fun onFinishInput() {
        session.onFinishInput()
        super.onFinishInput()
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        appearance = appPrefs().getString("appearance", "System") ?: "System"
        preview = SpeechPreview.read(this)
        refreshMissing()
        dock = KeyboardDock.read(appPrefs())
        currentInputConnection?.finishComposingText()
        lifecycleRegistry.currentState = Lifecycle.State.RESUMED
        VoiceKeyboardPresence.show(true)
        session.onPanelShown()
    }

    override fun onWindowShown() {
        super.onWindowShown()
        VoiceKeyboardPresence.show(true)
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        hidePanel()
        super.onFinishInputView(finishingInput)
    }

    override fun onWindowHidden() {
        hidePanel()
        super.onWindowHidden()
    }

    private fun hidePanel() {
        if (lifecycleRegistry.currentState != Lifecycle.State.DESTROYED) lifecycleRegistry.currentState = Lifecycle.State.CREATED
        VoiceKeyboardPresence.show(false)
        session.onPanelHidden()
    }

    override fun onUpdateSelection(oldSelStart: Int, oldSelEnd: Int, newSelStart: Int, newSelEnd: Int, candidatesStart: Int, candidatesEnd: Int) {
        super.onUpdateSelection(oldSelStart, oldSelEnd, newSelStart, newSelEnd, candidatesStart, candidatesEnd)
        selectionStart = newSelStart
        selectionEnd = newSelEnd
        session.onSelection(newSelStart, newSelEnd, candidatesStart, candidatesEnd)
    }

    override fun onDestroy() {
        if (receiverRegistered) { runCatching { unregisterReceiver(screenOff) }; receiverRegistered = false }
        VoiceKeyboardPresence.show(false)
        session.onDestroy()
        lastView?.disposeComposition()
        lastView = null
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
        store.clear()
        scope.cancel()
        super.onDestroy()
    }
}

/** Compose finds its owners from the root of the input method window, so they go on the view and on the decor view. */
internal fun attachOwners(view: View?, owner: VoiceKeyboardService) {
    if (view == null) return
    view.setViewTreeLifecycleOwner(owner)
    view.setViewTreeSavedStateRegistryOwner(owner)
    view.setViewTreeViewModelStoreOwner(owner)
}

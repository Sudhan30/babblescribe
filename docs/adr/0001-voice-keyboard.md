# ADR-001: BabbleFlow voice keyboard (InputMethodService), additive to the floating mic

> **Amendment 2026-11-19 (Proposed, takes effect when ADR-0012 is accepted).** The panel gains a language toggle that can be tapped while recording. It replaces the display-only language chip when the language pair is active. See [ADR-0012](../adr/0012-language-at-the-end-of-the-recording.md) and the [design](../designs/language-toggle.md).

**Status:** Accepted
**Scope:** design and implementation record for the voice keyboard. PR 1 adds the input method. PR 2 adds Settings, Setup and first run.


## 1. Context: what the code forces on this design

Everything below was checked in the repo. It drives the decisions further down.

* **One shared session.** `RecordingRuntime.get(context)` (`RecordingService.kt` line 27) is the one `StudioController` for the app. The overlay and the in-app Studio both drive it. `RecordingLease` (`StudioAudio.kt`) allows one mic owner.
* **Sessions are tagged by source.** `StudioState.source` is `"studio"` or `"overlay"`, set by `start(copyOnReady, fromOverlay)`. `TranscriptEntry.source` comes from it, and `Insights.kt` line 78 maps it to a label.
* **The overlay delivers only its own sessions.** Its collector (`DictationOverlayService.kt` lines 242 to 268) acts only when `session.source=="overlay"`. `OverlayPill.forSession` maps READY and ERROR only for `"overlay"`.
* **Bug 1: the app would steal the keyboard's result.** `BabbleFlowApp.kt` lines 129 to 134 call `consumeClipboardText()` for any session while the activity is in the foreground. If the user dictates into a BabbleFlow text field with the new keyboard, the app copies the text to the clipboard first and the keyboard never inserts it.
* **Bug 2: the floating bubble would sit on top of the voice keyboard.** `wantsOverlay()` is true whenever any IME window is visible (`keyboardVisible()`), and that includes ours.
* **Bug 3: a needless notification after every insert.** `RecordingService` posts "Transcript ready, tap to open BabbleFlow and copy" (notification id 43) on every READY while no activity is visible. That would fire after every successful keyboard insert.
* **The private flag is shared and sticky.** `privateSession` is a user toggle in `StudioState` that survives `cancel()`. The capture policy reads it in two places: `StudioController.start` and the `RecordingRuntime` audio factory (`policy(state.privateSession)`). An incognito field therefore needs a separate per-session flag. Flipping the shared toggle would change the Recorder's switch.
* **The pill text is hard-coded English.** `OverlayPill.progressText` returns English. The keyboard panel appears inside other apps, so its text should be localised.
* **No new dependencies.** `gradle/verification-metadata.xml` enforces checksums. Lifecycle 2.8.7 and savedstate (pulled in by activity-compose 1.10.1) already provide every Compose hosting API needed.
* **Locales: 9 string sets, not 10.** `values` (en) plus fr, it, es, ru, ja, pt-rBR, zh-rCN, tr. `scripts/check_locales.py` fails CI on a missing key or an unescaped apostrophe (watch fr and it). `LocalizationResourceTest` compares en with fr.
* **UI copy convention.** Settings, Setup and Home copy is inline English in Kotlin. Only manifest and system-surface strings live in `strings.xml`.

**UI latency budget.** This is not a trading system, so it replaces the trading budget.

| Step | Budget |
|---|---|
| Mic tap to RECORDING state | 150 ms (`AndroidStudioAudio` tries 4 sample rates) |
| First panel frame after `onStartInputView` | 100 ms (ComposeView built once in `onCreateInputView`) |
| READY to text in the field | 16 ms on the main thread (one batch edit, plus one `getTextBeforeCursor(1,0)` IPC with a 2 s system timeout) |
| Hide to bubble back | 300 ms (the overlay's existing debounce) |


## 2. Decision and architecture

### 2.1 Components (flat package `dev.sudharsana.babbleflow`)

| File | Role | Android dependency |
|---|---|---|
| `VoiceKeyboardService.kt` (new) | Thin shell. `InputMethodService` that implements `LifecycleOwner`, `SavedStateRegistryOwner` and `ViewModelStoreOwner`. Hosts the ComposeView, turns IMS callbacks into `VoiceKeyboardSession` calls, and implements `KeyboardHost` with `InputConnection`. | yes |
| `VoiceKeyboardSession.kt` (new) | The coordinator. Holds the `StudioController`, the current field target, the owned session id, the gesture and the confirm/stall timers. Exposes `ui: StateFlow<PanelUi>`. Talks to Android only through `KeyboardHost`. | no (JVM testable) |
| `VoiceKeyboardPolicy.kt` (new) | Pure functions: `FieldPolicy.from(...)`, `EnterKey.resolve(...)`, `joinSpace(...)`, `MicGesture`, `RepeatSchedule`, `KeyboardPanel.map(...)`, `ImeStatus.of(...)` | no |
| `VoiceKeyboardPanel.kt` (new) | Stateless Compose UI: `VoiceKeyboardPanel(ui: PanelUi, actions: PanelActions)` | Compose |
| `MicPermissionActivity.kt` (new) | Transparent activity that asks for the microphone permission and finishes | yes |
| `VoiceKeyboardPresence` object (new, in `RecordingService.kt` next to `AppVisibility`) | Process-wide `showing` flag and `ownedSession` id | no |
| `res/xml/method.xml` (new) | IME metadata with the voice subtype | |
| PR 2: `ImeSetup.kt`, `VoiceKeyboardSettingsActivity` | Reads enabled/current status; Settings, Setup and Home integration | yes |

`KeyboardHost` interface (what the session needs from the service):
```kotlin
internal interface KeyboardHost {
    fun commit(text: String): Boolean          // batch edit + commitText, chunked
    fun textBeforeCursor(): CharSequence?       // getTextBeforeCursor(1, 0)
    fun panelVisible(): Boolean
    fun switchBack(): Boolean                    // switchToPreviousInputMethod() || switchToNextInputMethod(false)
    fun openMicPermission()                      // starts MicPermissionActivity
    fun openApp(screen: String)                  // MainActivity with "screen" extra, FLAG_ACTIVITY_NEW_TASK
    fun postResultNotification(state: StudioState, kept: Boolean)
    fun micGranted(): Boolean
    fun keyguardLocked(): Boolean
    fun autoReturn(): Boolean                    // pref "voice_keyboard_auto_return", default true
}
```

### 2.2 How the IME hosts Compose

**Required owners.** `ComposeView` throws without a ViewTree `LifecycleOwner` and `SavedStateRegistryOwner`. `ViewModelStoreOwner` is optional because the panel never calls `viewModel()`. Add it anyway: it is about five lines and stops a future `viewModel()` call from crashing.

* **`onCreate()`:** `savedStateController.performAttach(); savedStateController.performRestore(null); lifecycleRegistry.handleLifecycleEvent(ON_CREATE)`. Start the session collector here. Delivery must keep working while the panel is hidden, so the collector is not tied to the input view.
* **`onCreateInputView()`:**
  * Call `previousView?.disposeComposition()`, then build `ComposeView(this)`.
  * Call `setViewTreeLifecycleOwner(this)`, `setViewTreeSavedStateRegistryOwner(this)` and `setViewTreeViewModelStoreOwner(this)` on the ComposeView **and** on `window.window!!.decorView`. Compose looks up owners from the root view of the IME's `SoftInputWindow`.
  * Use `setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)`.
  * Content: `BabbleFlowTheme(appearanceIsDark(appPrefs().getString("appearance","System") ?: "System")) { VoiceKeyboardPanel(session.ui.collectAsStateWithLifecycle().value, actions) }`.
* **`onStartInputView`:** move to ON_START then ON_RESUME. **`onFinishInputView` / `onWindowHidden`:** move to ON_PAUSE then ON_STOP. **`onDestroy`:** ON_DESTROY, `viewModelStore.clear()`, `scope.cancel()`.
* **`onEvaluateFullscreenMode() = false`.** Landscape must never switch to the extract editor.
* **Insets:** apply `Modifier.navigationBarsPadding()` and paint the surface colour full bleed. Set nav bar icon contrast with `WindowInsetsControllerCompat(window.window!!, decor).isAppearanceLightNavigationBars = !dark`. Medium confidence: check gesture and 3-button navigation on Android 15.
* **Theme:** no XML theme is needed because `BabbleFlowTheme` supplies MaterialTheme. Fonts load from `res/font` through a service context. Re-read `appearance` in `onStartInputView`.

### 2.3 Driving the shared session

**Decision:** use the same singleton, `RecordingRuntime.get(this)`, exactly like the overlay. Never construct a `StudioController` in the IME, and never call `controller.close()`. The IME runs in the default app process (no `android:process`). The singleton and `VoiceKeyboardPresence` depend on that.

Changes to `StudioController` and `StudioState` (`StudioViewModel.kt`):
* `StudioState`: add `val ephemeral: Boolean = false`. It is per session and is reset by `cancel()`, because `cancel()` builds a fresh `StudioState(privateSession=it.privateSession)`.
* Change `start` to `fun start(copyOnReady:Boolean=false, fromOverlay:Boolean=false, source:String=if(fromOverlay)"overlay" else "studio", ephemeral:Boolean=false)`. Existing call sites and tests compile unchanged.
  * `policy = history.policy(mutable.value.privateSession || ephemeral)`
  * The RECORDING state uses `source=source, ephemeral=ephemeral`.
* READY message: when `it.privateSession || it.ephemeral`, show `"Private session · this transcript is not saved"` (ephemeral can say "Private field").
* `saveResult`: also return early when `mutable.value.ephemeral`.
* New method:
  ```kotlin
  fun keyboardDelivered(inserted: Boolean)
  ```
  It updates the message only when `phase==READY && source=="keyboard"`:
  * `"Inserted · saved in History"`, or `"Inserted · not saved"` when private or ephemeral, or
  * `"The field changed · kept in BabbleFlow"`.
* `RecordingRuntime` audio factory: `policy(state.privateSession || state.ephemeral)`.

Keyboard sessions call `start(copyOnReady=true, source="keyboard", ephemeral=field.incognito)`. In tap mode they then call `lock()`, like the overlay. The keyboard collects its text with the existing one-shot `consumeClipboardText()`. That is the "consume once" primitive and it already guards against double delivery.

Fixes for the three bugs in section 1:
* `BabbleFlowApp.kt` LaunchedEffect: consume only when `foreground && !VoiceKeyboardPresence.owns(studio.state.value.sessionId)`.
* `RecordingService` READY/ERROR notification: skip it when `VoiceKeyboardPresence.owns(state.sessionId)`. Move the notification builder into `internal fun postResultNotification(c, state)` (it creates the channel if missing) so the keyboard can call it. The text for studio and overlay stays identical.
* `DictationOverlayService.wantsOverlay()`: add `&& !VoiceKeyboardPresence.showing`. This is the only change to overlay visibility logic.

`VoiceKeyboardPresence`:
```kotlin
object VoiceKeyboardPresence {
    @Volatile var showing = false; private set
    @Volatile var ownedSession: String? = null
    fun show(v: Boolean) { if (showing != v) { showing = v; DictationOverlayService.instance?.refreshMasterEnabled() } }
    fun owns(id: String) = id.isNotBlank() && ownedSession == id
}
```
`ownedSession` is set when a keyboard take starts and cleared only in the IME's `onDestroy`. It is never cleared on READY. Clearing it there would race the `RecordingService` collector and post a duplicate notification.

### 2.4 Threading

Everything runs on the main thread:
* IMS callbacks.
* The controller's `Dispatchers.Main.immediate` scope.
* The session collector, on `CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)` owned by the service.
* `InputConnection` calls.
* Backspace repeat, using `delay` in the Compose `pointerInput` coroutine.

No new threads. Capture runs on the existing `babbleflow-microphone` thread and recognition on `Dispatchers.IO` inside the controller.


## 3. Panel state machine and mapping to `OverlayPill`

### 3.1 `OverlayPill` refactor (outputs for the overlay stay the same)

```kotlin
data class PillProgress(val cleaning: Boolean, val index: Int, val total: Int) // index 0 = unknown
fun progress(s: StudioState): PillProgress
fun progressText(s: StudioState): String     // rebuilt from progress(); identical strings
fun forSession(s: StudioState, doneLabel: String? = null, source: String = "overlay"): PillState  // s.source == source
```
The keyboard uses `forSession(s, getString(R.string.vk_inserted), "keyboard")` to get kind, hold time and spinner, plus READY/ERROR text (which is controller text). It formats progress from `progress(s)` with localised resources. It reuses `DONE_MS`, `NOTICE_MS`, `ERROR_MS`, `CONFIRM_MS`, `STALL_MS` and `progressKey`.

### 3.2 States: `KeyboardPanel.map(...)`, first match wins

Inputs: `session: StudioState`, `own: Boolean` (`session.sessionId == ownSession && session.source=="keyboard"`), `field: FieldPolicy`, `micGranted`, `keyguardLocked`, `notice: LocalNotice?`, `cancelArmed`, `stalled`.

| # | Condition | Mode | Status text | Mic | Extras |
|---|---|---|---|---|---|
| 1 | `notice != null` and not own RECORDING | RESULT | DONE "Inserted", NOTICE (cleanup warning, filler-only, kept, private discarded) or ERROR (message `take(90)`) | START if allowed | icon by `PillKind`; held for `holdMs`, then cleared |
| 2 | own RECORDING | LISTENING | `vk_hint_recording_tap` / `_hold`, or `vk_paused` when `session.paused` | STOP | timer `recordingTime(durationMs)`, level bars, Discard X |
| 3 | own PROCESSING | WORKING | `vk_confirm_cancel` if armed, `vk_stalled` if stalled, else progress | disabled | spinner; tapping the status arms cancel, a second tap cancels |
| 4 | foreign RECORDING | BUSY | `vk_busy_overlay` or `vk_busy_studio` | STOP_OTHER | Stop calls `controller.stop()`; the originator delivers |
| 5 | foreign PROCESSING | BUSY | `vk_busy_processing` | disabled | no cancel |
| 6 | `keyguardLocked` | BLOCKED | `vk_locked` | disabled | |
| 7 | `field.password` | BLOCKED | `vk_password_blocked` | disabled | |
| 8 | `field.noMic` | BLOCKED | `vk_no_mic_field` | disabled | |
| 9 | `!micGranted` | BLOCKED | `vk_mic_needed` | ALLOW (opens `MicPermissionActivity`) | |
| 10 | otherwise | IDLE | `vk_hint_idle` | START | private badge if `field.incognito || session.privateSession` |

Keys (backspace, space, enter, switch) stay active in every mode, BLOCKED included. They only edit the field.

### 3.3 Session transitions (inside `VoiceKeyboardSession`)

```
IDLE --mic down--> start(copyOnReady=true, source="keyboard", ephemeral) --> LISTENING
   (if start left phase==ERROR: show LocalNotice ERROR(state.message); ownSession=null)
LISTENING --tap release (<350 ms)--> lock(); stays LISTENING
LISTENING --hold release (>=350 ms) or mic tap while locked--> stop() --> WORKING
LISTENING --Discard X or ACTION_CANCEL during hold--> cancel() --> IDLE
LISTENING --input view hidden / field changed / onDestroy--> ephemeral ? cancel() : stop()
WORKING --READY--> deliver() --> RESULT --hold--> IDLE (+ auto return)
WORKING --ERROR--> RESULT(ERROR); if the panel is hidden, postResultNotification
WORKING --double tap status--> cancel(); notice "Cancelled · audio kept in Recordings" (or "Cancelled" when ephemeral)
WORKING --onDestroy--> ephemeral ? cancel() : clear ownership (RecordingService notifies at READY)
```

**`deliver()`:**
1. `text = controller.consumeClipboardText()`. If it is null, take the forSession NOTICE (filler only) and stop.
2. `ok = sessionTarget != null && sessionTarget == currentTarget && !field.password && host.commit(joinSpace(host.textBeforeCursor(), sanitizeInsertedText(text)))`.
3. `controller.keyboardDelivered(ok)`.
4. If ephemeral, call `controller.cancel()` whether or not it was inserted. This discards the text from memory.
5. If not ok and not ephemeral, and the panel is hidden, call `postResultNotification(kept=true)`.
6. If ok and auto-return is on and the panel is visible, wait 600 ms, then `host.switchBack()` if the mode is still RESULT or IDLE.

**Field target identity.**
* `EditorTarget(generation: Long, packageName: String?, fieldId: Int, inputType: Int)`.
* `onStartInput(info, restarting)` keeps the generation only if `restarting && packageName == old.packageName && fieldId == old.fieldId`. Otherwise `generation++`.
* `onFinishInput` also does `generation++`.
* A late result is therefore never committed into a different field. This is the same rule the overlay applies with `originalTargetValid()`.

**`MicGesture`** (pure): `down(now)` returns START, STOP or NONE. `up(now)` returns LOCK if held under 350 ms after a START, else STOP. `cancel()` returns CANCEL if not locked. With TalkBack, the mic acts as a click toggle (start plus lock, or stop), like `HoldToRecordButton`.

**`RepeatSchedule`:** first repeat after 400 ms, then every 50 ms.


## 4. Floating mic and keyboard together (owner requirements)

**4.1 One session at a time.** This is already enforced: `start()` returns early during RECORDING or PROCESSING, and `RecordingLease` blocks a second mic owner.

| Running | Other surface | Behaviour |
|---|---|---|
| Keyboard RECORDING | Bubble | Hidden: our IME is showing, and hiding the IME stops recording first |
| Keyboard PROCESSING | Bubble (user switched to another keyboard) | Bubble visible with no pill (the source does not match). A tap in the existing TRANSCRIBING no-op branch shows `showFeedback("Finishing a voice keyboard dictation")` only when `session.source=="keyboard"`. Starting is refused (existing guard). |
| Keyboard any | Studio hold button | Existing guard refuses; the existing BottomBar strip shows progress |
| Overlay RECORDING | Our IME | Bubble hides; panel is BUSY "The floating mic is recording" with Stop. The overlay still inserts through Accessibility. |
| Overlay or Studio PROCESSING | Our IME | BUSY, mic disabled |
| Any foreign READY or ERROR | Our IME | IDLE. A new keyboard take replaces the Recorder's last result, the same as the overlay does today. |

The Studio `privateSession` toggle also applies to keyboard takes, as it does to overlay takes. The panel shows the private badge.

**4.2 Bubble hides while our IME shows.**
* `VoiceKeyboardPresence.show(true)` in `onStartInputView` and `onWindowShown`.
* `show(false)` in `onFinishInputView`, `onWindowHidden` and `onDestroy`.
* Each change calls `refreshMasterEnabled()`, so hiding is immediate. When the user switches to another keyboard, the bubble comes back through the existing 300 ms debounce. `keyboardVisible()` logic is untouched.

**4.3 Settings show both, each optional.** Separate "Floating mic" (unchanged) and "Voice keyboard" sections. Neither is required for "setup complete". See section 6.4.

**4.4 No overlay regressions.** Overlay changes are limited to one `wantsOverlay()` term (default false) and one feedback line in a branch that does nothing today. These must pass unchanged: `FloatingMicTest`, `OverlayPillTest`, `OverlayScreenshotTest`, `RecordingServiceTest`, `BubbleSizeTest`.


## 5. Security and privacy rules

1. **Password fields: never record, never insert.**
   * Pure check: `cls = inputType and TYPE_MASK_CLASS`, `v = inputType and TYPE_MASK_VARIATION`.
   * Password if `cls==TEXT && v in {TEXT_VARIATION_PASSWORD, TEXT_VARIATION_VISIBLE_PASSWORD, TEXT_VARIATION_WEB_PASSWORD}` or `cls==NUMBER && v==NUMBER_VARIATION_PASSWORD`.
   * Checked at start and again at delivery.
   * VISIBLE_PASSWORD is blocked on purpose, even though the overlay's `node.isPassword` allows it. Some apps misuse it to turn off suggestions. Accept that false positive.
2. **Incognito fields.** `imeOptions and IME_FLAG_NO_PERSONALIZED_LEARNING` makes the take ephemeral:
   * no history and no Insights;
   * temporary encrypted audio, deleted after the take (existing `temporary` path);
   * text discarded with `cancel()` after insertion;
   * discarded if the field changes or the keyboard is destroyed;
   * never copied to the clipboard and never put in a notification.
3. **No-mic fields.** A `privateImeOptions` token equal to `nm` or ending in `noMicrophoneKey` disables the mic.
4. **Lock screen.** No dictation while `KeyguardManager.isKeyguardLocked`, the same as the overlay. `directBootAware` stays false.
5. **Clipboard: never used.** This differs from the overlay; there is no fallback copy.
6. **What the keyboard reads from the field.**
   * Only the `EditorInfo` type, options, action and package name. The package name is used in memory only, to bind the result to the field.
   * One character before the cursor, for spacing.
   * No field text otherwise. Voice commands are not supported in v1, so the trigger phrase is inserted literally.
7. **Logging.**
   * Never log transcript text, field text, `hintText`, `fieldName` or package names.
   * Package names only under `BuildConfig.DEBUG`, matching `logNode`.
   * State transitions only, with no message strings: controller messages can quote provider errors.
8. **No transcript text in the panel.** It shows status only, so screenshots of other apps never show dictated text.
9. **`FLAG_SECURE` does not apply.** The IME window is system managed and shows no user text.
10. **Text is sanitised.** Every insert goes through `sanitizeInsertedText` (the trailing newline never presses Send).
11. **Exported components.** The IME service is `exported="true"` but guarded by `BIND_INPUT_METHOD`, which only the system holds. `MicPermissionActivity` is `exported="false"`.

**PRIVACY.md: add a "Voice keyboard" section** (and mirror it in `docs/privacy.html` next to "Accessibility service"). Final English:
> **Voice keyboard.** The optional voice keyboard is an Android input method you turn on yourself in Android Settings. Android warns that any keyboard "may be able to collect all the text you type". BabbleFlow's voice keyboard has no typing keys and does not record, store or learn what you type. It reads only the field's type and options (to refuse password fields and detect private fields), the name of the app that owns the field (kept in memory to make sure your words go only to the field you started in), and the one character before the cursor (to add a space). It never reads password fields and never records while one is focused. Fields that ask for no personalised learning, such as incognito browser tabs, are treated as a private session: nothing is saved to history or stats, the temporary audio is deleted, and if the field changes the text is discarded. The voice keyboard never uses the clipboard. Audio goes only to the speech route you chose, as described above.

Also edit "Microphone": "Recording runs only while you dictate from the app, the floating mic or the voice keyboard."

**SECURITY.md:**
* In scope: add "its input method (voice keyboard)".
* Security model, new bullet: "The voice keyboard refuses password fields, treats no-personalised-learning fields as private, never uses the clipboard, and never logs or displays dictated text."

**ARCHITECTURE.md:** add a paragraph saying the IME is a third controller of the same `StudioController`, plus a summary of the ownership rule (`VoiceKeyboardPresence`).


## 6. Manifest, XML, strings, settings

### 6.1 `AndroidManifest.xml` (PR 1)
```xml
<service android:name=".VoiceKeyboardService"
    android:label="@string/voice_keyboard_label"
    android:permission="android.permission.BIND_INPUT_METHOD"
    android:exported="true">
    <intent-filter><action android:name="android.view.InputMethod" /></intent-filter>
    <meta-data android:name="android.view.im" android:resource="@xml/method" />
</service>
<activity android:name=".MicPermissionActivity" android:exported="false"
    android:theme="@android:style/Theme.Translucent.NoTitleBar"
    android:excludeFromRecents="true" android:taskAffinity="" />
```
* Do **not** set `noHistory` on `MicPermissionActivity`. The permission dialog would finish it before the result arrives.
* `MicPermissionActivity` is a `ComponentActivity`, not AppCompat, so the platform translucent theme is valid.
* PR 2 adds `<activity android:name=".VoiceKeyboardSettingsActivity" android:exported="true" android:label="@string/voice_keyboard_settings_label" />`. The Settings app launches it by component, so it must be exported. It ignores extras because `screenFor` already validates them.

### 6.2 `res/xml/method.xml`
```xml
<input-method xmlns:android="http://schemas.android.com/apk/res/android"
    android:supportsSwitchingToNextInputMethod="true">
    <!-- PR 2 adds: android:settingsActivity="dev.sudharsana.babbleflow.VoiceKeyboardSettingsActivity" -->
    <subtype
        android:subtypeId="0x42466c77"
        android:label="@string/voice_keyboard_subtype_label"
        android:imeSubtypeMode="voice"
        android:imeSubtypeLocale=""
        android:isAuxiliary="false"
        android:overridesImplicitlyEnabledSubtype="true" />
</input-method>
```
* `subtypeId` must never change. It keeps the enabled-subtype record across updates.
* `isAuxiliary="false"` keeps the keyboard selectable in the picker.
* `overridesImplicitlyEnabledSubtype` turns the language-agnostic voice subtype on implicitly, so `InputMethodManager.getShortcutInputMethodsAndSubtypes()` returns it to HeliBoard, FUTO and AnySoftKeyboard. Medium confidence; device gate G2 checks it.
* Gboard and Samsung Keyboard use their own voice input and will not launch this keyboard from their mic key. Users of those switch keyboards instead.

### 6.3 String resources (`values/strings.xml` plus 8 locale files)

All keys go into all 9 files. Real translations are preferred. English placeholder text plus `<!-- TODO(l10n) -->` is allowed where needed. Escape apostrophes in fr and it.

| Key | English (final) |
|---|---|
| voice_keyboard_label | BabbleFlow voice keyboard |
| voice_keyboard_subtype_label | BabbleFlow voice |
| voice_keyboard_settings_label | Voice keyboard settings (PR 2) |
| vk_hint_idle | Tap to talk, or hold and release |
| vk_hint_recording_tap | Listening · tap to finish |
| vk_hint_recording_hold | Listening · release to finish |
| vk_paused | Paused from the notification |
| vk_transcribing | Transcribing… |
| vk_transcribing_progress | Transcribing %1$d of %2$d |
| vk_polishing | Polishing… |
| vk_polishing_progress | Polishing %1$d of %2$d |
| vk_confirm_cancel | Tap again to cancel |
| vk_stalled | Still working… tap to cancel |
| vk_inserted | Inserted |
| vk_cancelled_kept | Cancelled · audio kept in Recordings |
| vk_cancelled | Cancelled |
| vk_kept | The field changed · kept in BabbleFlow |
| vk_private_discarded | The field changed · private text discarded |
| vk_private_badge | Private field · not saved |
| vk_password_blocked | Voice input is off in password fields |
| vk_no_mic_field | This field does not accept voice input |
| vk_locked | Unlock your phone to dictate |
| vk_mic_needed | BabbleFlow needs the microphone |
| vk_allow_mic | Allow microphone |
| vk_open_app | Open BabbleFlow |
| vk_busy_overlay | The floating mic is recording |
| vk_busy_studio | Recording in BabbleFlow |
| vk_busy_processing | Finishing another dictation… |
| vk_stop | Stop |
| vk_cd_start | Start dictation |
| vk_cd_stop | Stop dictation |
| vk_cd_discard | Discard recording |
| vk_cd_backspace | Delete |
| vk_cd_space | Space |
| vk_cd_enter | Enter |
| vk_cd_switch | Switch keyboard |
| vk_cd_go / _search / _send / _next / _previous / _done | Go / Search / Send / Next / Previous / Done |
| vk_state_listening / _working / _ready | Listening / Working / Ready |
| vk_notify_kept_title | Transcript ready |
| vk_notify_kept_text | The field changed. Open BabbleFlow to copy your words. |
| vk_permission_denied | Microphone is off for BabbleFlow. Turn it on in App info. |

Controller messages (errors, cleanup warnings) stay English, as they are for the overlay. Settings, Setup and Home copy stays inline English per the repo convention.

### 6.4 Settings, Setup, first run (PR 2)

**`ImeSetup.kt`:**
* Status: `enum class ImeStatus { OFF, ENABLED, CURRENT }`.
* Pure mapping: `ImeStatus.of(enabled: Boolean, currentId: String?, ours: ComponentName)`.
* Enabled check: `imm.enabledInputMethodList.any { it.packageName==packageName && it.serviceName==VoiceKeyboardService::class.java.name }`.
* Current check: `ComponentName.unflattenFromString(Settings.Secure.getString(cr, DEFAULT_INPUT_METHOD)) == ours`. Medium confidence the secure setting stays readable. On API 34+, fall back to `imm.currentInputMethodInfo`.
* Intents: `Settings.ACTION_INPUT_METHOD_SETTINGS` to enable, `imm.showInputMethodPicker()` to choose.
* `BabbleFlowApp`: register a `ContentObserver` on `DEFAULT_INPUT_METHOD` and `ENABLED_INPUT_METHODS` that runs `revision++`. The picker dialog does not pause the activity, so ON_RESUME alone misses it.

**`SettingsScreen.kt`:** new `Section("Voice keyboard")` after "Floating mic". The Floating mic section is unchanged.
* `NavRow("Voice keyboard", summary.voiceKeyboard)`:
  * Summary text by status: "Off · turn it on in Android settings", "On · switch with the keyboard button", or "Your current keyboard".
  * Click: open the settings intent when OFF, otherwise show the picker.
* `SwitchRow("Return to my keyboard after inserting", ..., pref voice_keyboard_auto_return default true)`.
* `LearnMoreSettings("The voice keyboard has no typing keys. Keyboards such as HeliBoard, FUTO Keyboard and AnySoftKeyboard open it from their mic key. Gboard and Samsung Keyboard use their own voice input, so switch keyboards with the keyboard button instead. Password fields are refused and private fields are never saved.")`.
* Add `voiceKeyboard: String` as the last `SettingsSummary` field.

**`SetupScreen.kt`:**
* Rename the Accessibility step to **"Dictate in other apps (optional)"**. It is done when `accessibility || voiceKeyboard != OFF`.
* Inside it, two independent lines, each with its own status and button:
  * "Floating mic (Accessibility)" with the existing button;
  * "Voice keyboard" with "Turn on voice keyboard" or "Choose keyboard".
* Add `voiceKeyboard: Boolean = false` (default) to `SetupProgress`. The step count stays 3 or 4, so `"0 of 4 steps done"` assertions hold.

**First run:** after the speech choice, once `HomeUiState.step == null` and both are off and the pref `other_apps_offer_dismissed` is unset, Home shows a quiet card "Dictate in other apps" with:
* NavRow "Voice keyboard", "Tap the mic and speak. No letter keys.", leading to Setup;
* NavRow "Floating mic", "Uses Accessibility", leading to Setup;
* "Not now", which sets the pref.

Add the field `HomeUiState.otherApps: Boolean = false` so existing Home screenshots do not change. The chooser itself stays single purpose.

**Insights.kt:** `"keyboard"->"Voice keyboard"`.


## 7. Alternatives considered

| Option | Pros | Cons | Latency impact |
|---|---|---|---|
| **A. IME drives the shared `RecordingRuntime` singleton (chosen)** | One pipeline (chunking, cleanup, history, recovery); one-session rule for free; same behaviour as the overlay | Ownership and notification races must be handled (`VoiceKeyboardPresence`); controller gains `source`/`ephemeral` | None |
| B. Separate `StudioController` for the IME | Isolation | Two mic owners fight over `RecordingLease`; Recorder and Library would not see keyboard takes; duplicate FGS logic | None |
| C. `RecognitionService` (system SpeechRecognizer) instead of an IME | Usable by apps that call SpeechRecognizer | Not what keyboards' mic keys launch; no field insertion; separate API surface | n/a |
| D. IME signals the overlay to do the work | Reuses the overlay UI | Needs Accessibility, which defeats the goal | +IPC |
| Panel in Compose (chosen) vs Views like `OverlayStyle` | Reuses `BabbleFlowTheme` tokens and typography; screenshot-testable like other screens | ViewTree owner plumbing (section 2.2) | ~50 to 150 ms cold first composition, once per process |
| Field change while recording: stop (chosen) vs keep recording vs cancel | Never delivers to a new field; keeps the audio | User must re-tap in the new field | None |
| Undelivered result: keep in app + notify (chosen) vs clipboard vs insert anywhere | No clipboard exposure; matches the overlay's "never a new field" rule | One extra step for the user | None |
| Auto-start listening when shown: rejected for v1 | Saves one tap | Cannot reliably tell a mic-key launch from "IME is the default keyboard"; recording on every focus breaks "no background listening" | None |


## 8. Edge cases

1. Password field focused: mic disabled and status shown. The field changing to a password field mid-WORKING means delivery is refused (target mismatch).
2. Incognito field (Chrome incognito tab, Signal incognito keyboard): ephemeral take, badge, discard after insert, discard on field change or keyboard destroy.
3. Keyboard hidden during LISTENING: `stop()`, or `cancel()` when ephemeral. Hold gesture ACTION_CANCEL: `cancel()`.
4. Keyboard hidden during WORKING: processing continues. Delivery still happens if the input is still bound to the same target, because `commitText` works with the view hidden. Otherwise the text is kept and a notification is posted.
5. User switches IME mid-WORKING (`onDestroy`): ephemeral means `cancel()`. Otherwise clear ownership, so `RecordingService` posts the existing "Transcript ready" and the app copies it on open as a quick-capture session.
6. App process killed during a take: non-ephemeral audio segments survive in `VoiceRecordingStore` and the Library can recover them. Private cache dirs are deleted by `BabbleFlowApplication.onCreate`. The IME restarts IDLE and never delivers stale text.
7. `onStartInput(restarting=true)` from apps that `setText` after Send keeps the same target. Same package but a different `fieldId` is a new target.
8. `fieldId == View.NO_ID` (web views, Compose): identity falls back to generation. Any non-restart `onStartInput` is a new target.
9. `TYPE_NULL` editors (Termux): dictation allowed. Enter sends `KEYCODE_ENTER` with `sendDownUpKeyEvents`.
10. Enter key, from `EnterKey.resolve(imeOptions, inputType, actionLabel)`:
    * `IME_FLAG_NO_ENTER_ACTION`, `IME_ACTION_NONE` or `UNSPECIFIED`, or `TYPE_TEXT_FLAG_MULTI_LINE`: newline, via `commitText("\n")` in multi-line fields, otherwise the Enter key event.
    * Otherwise `performEditorAction(action)`. Use `actionLabel` when present.
11. Backspace: with a selection, `commitText("",1)`. Otherwise `sendDownUpKeyEvents(KEYCODE_DEL)`, which handles surrogate pairs. Repeat follows `RepeatSchedule`; stop on lift or when the view is hidden.
12. Switch key: `switchToPreviousInputMethod()`, then `switchToNextInputMethod(false)`, then `showInputMethodPicker()`. Long press opens the picker. Always shown.
13. Auto-return when our IME is the only or default keyboard: `switchToPreviousInputMethod()` returns false, so the keyboard stays. No loop.
14. Leftover composing text from the previous keyboard: `finishComposingText()` in `onStartInputView`.
15. Large transcripts (up to 100,000 chars): commit in pieces of 8,000 chars or fewer inside one batch edit (binder limit). A false return means "kept".
16. Spacing: `joinSpace` (`InsertSpacing.kt`, shared with the floating mic) adds one space only when the previous character is a letter, digit, closing punctuation or a sign that ends a phrase (emoji, percent, a currency sign before a word) and the text starts with a letter, digit, price or opening quote or bracket. It never adds one for Chinese, Japanese, Thai, Lao, Khmer or Burmese on either side. The keyboard reads only the one character before the cursor, so it cannot tell that the cursor is inside a word, and it takes a straight quote there as closing. The floating mic reads the whole focused field, so it handles both, and it leaves email, web address, number, phone and date fields alone.
17. Mic permission missing: ALLOW opens `MicPermissionActivity`. If the user denies it and `!shouldShowRequestPermissionRationale` after an earlier ask (pref `asked_microphone`), open App details plus `vk_permission_denied`. Re-check in `onStartInputView`.
18. Permission revoked mid-take: capture error leads to ERROR. Mic busy (phone call): silent audio leads to "No speech was heard".
19. Foreign session running: BUSY rules from section 4.1. A foreign READY never triggers keyboard delivery (the source check).
20. Studio Private session on: keyboard takes are private too (shared flag, the same as the overlay).
21. Speech route not set up: `start()` sets ERROR with the route message. The panel shows it with "Open BabbleFlow" (screen `models` or `providers`).
22. Dark/light switch while shown: IMS recreates the input view on configuration change, and `onCreateInputView` disposes the old composition.
23. Landscape: fullscreen mode off; mic shrinks to 56 dp at `Configuration.ORIENTATION_LANDSCAPE`.
24. Lock-screen notification reply fields: blocked by the keyguard rule.
25. Voice commands spoken into the keyboard: inserted literally in v1. Documented.
26. Two quick taps: the `MicGesture` lock and the controller's phase guard prevent double start. DONE hold followed by a new tap clears the notice and starts.


## 9. Test plan

**Pure JUnit (no Robolectric)**
* `VoiceKeyboardPolicyTest`:
  * `FieldPolicy` for every password variation (including number password), normal text, multi-line, `TYPE_NULL`, the no-learning flag, and `nm` / `com.x.noMicrophoneKey` tokens;
  * `EnterKey` table;
  * `joinSpace` table, including an empty field, after a space, before punctuation, after `(` and `“`;
  * `MicGesture` (tap, then lock, then tap stops; hold release stops; cancel while held discards; cancel after lock does nothing);
  * `RepeatSchedule`;
  * `ImeStatus.of`.
* `KeyboardPanelMapTest`: every row of the section 3.2 table, the precedence (notice over BUSY, keyguard over password), progress formatting through `OverlayPill.progress`, and the 90-char error cap.
* `OverlayPillTest` additions: `forSession(..., source="keyboard")` maps READY/ERROR/PROGRESS; keyboard sessions stay HIDDEN under the default source; `progressText` output unchanged.

**Robolectric**
* `VoiceKeyboardSessionTest`: real `StudioController` with the fakes from `StudioViewModelTest`, a fake `KeyboardHost`, and `kotlinx-coroutines-test`. Cases:
  * insert on READY;
  * the sanitizer strips a trailing newline;
  * no delivery after a target change, which gives "kept" plus a notification when hidden;
  * ephemeral: no history save, `state.ephemeral` true, `cancel()` after insert, the next `start()` is not private, and the Recorder's `privateSession` is unchanged;
  * hide during LISTENING calls `stop()` (or `cancel()` when ephemeral);
  * `onDestroy` mid-WORKING clears ownership;
  * the two-tap cancel;
  * stall after `STALL_MS`;
  * auto-return calls `switchBack` only after an insert;
  * BUSY for overlay and studio sources, and Stop calls `controller.stop()`.
* `StudioViewModelTest` additions: `start(source="keyboard", ephemeral=true)` policy, `saveResult` refused, `keyboardDelivered` messages, and `entry.source=="keyboard"`.
* `RecordingServiceTest` addition: READY of a session owned by `VoiceKeyboardPresence` posts no id 43; unowned keyboard, studio and overlay sessions still do.
* `AppUiTest` (or a new test): a foreground app does not consume `copyPending` for an owned keyboard session, and does consume it when unowned.
* `FloatingMicTest` addition: keyboard window visible and `VoiceKeyboardPresence.show(true)` hides the bubble; `show(false)` brings it back after the debounce. Existing cases unchanged.
* `VoiceKeyboardServiceTest`:
  * `Robolectric.buildService(VoiceKeyboardService::class.java).create()`;
  * `onCreateInputView()` returns a ComposeView whose `findViewTreeLifecycleOwner()` and `findViewTreeSavedStateRegistryOwner()` are non-null;
  * `onStartInput` with a password `EditorInfo` gives BLOCKED.
  * Medium confidence that Robolectric builds the IMS window. If not, cover the owner wiring through an `internal fun attachOwners(view: View, owner: …)` helper tested on a plain View.
* `SettingsSummaryTest`, `FirstRunUiTest`, Home tests (PR 2): status strings, the setup step done by either feature, the card visible only when both are off and not dismissed.

**Screenshot** (`VoiceKeyboardScreenshotTest`, the same technique as `DictionaryDialogScreenshotTest`):
* Render `VoiceKeyboardPanel` bottom-aligned on `colorScheme.background`, `w412dp-h892dp-xhdpi`, sdk 35, NATIVE graphics.
* States: idle, recording 0:42, transcribing 3 of 12, inserted, password blocked; light and dark.
* Output: `../artifacts/screenshots/keyboard-<state>-<light|dark>.png`, asserting each file is over 5 KB.

**Device gates (manual, before release; record the results in the PR)**
* **G1 (blocking):** Android 14 and 15, Pixel and Samsung. Start a keyboard take in another app and confirm the mic FGS notification appears with no crash. Hide the keyboard mid-processing and confirm it completes. The current input method should be allowed to start a foreground service (`REASON_CURRENT_INPUT_METHOD`) and inherit mic capability through `BIND_INCLUDE_CAPABILITIES`. **Confidence: medium.** Fallback B if it fails: keyboard takes skip `startForegroundService` in the `RecordingRuntime` audio factory and `processingStarted` (gate on `state.source=="keyboard"`), relying on the IME window and binding. Recording already stops on hide.
* **G2:** HeliBoard, FUTO Keyboard and AnySoftKeyboard mic keys open BabbleFlow voice; switch back works.
* **G3:**
  * Chrome login password field is refused;
  * Chrome incognito tab: no History entry;
  * WhatsApp: action Send / Enter;
  * Gmail compose: multi-line newline;
  * Termux: `TYPE_NULL`;
  * lock-screen reply is blocked.
* **G4:** bubble hides on our IME and returns on Gboard within ~300 ms; an overlay take started then switched to our IME shows BUSY with a working Stop.
* **G5:** TalkBack can start and stop, keys are announced, the status line is announced.
* **G6:** on Android 13+ sideloads, if Settings greys out the IME switch (low confidence that "restricted settings" covers IMEs), the existing App info, then Allow restricted settings path works.
* **CI:** `./gradlew :app:testOssDebugUnitTest :app:testPlayDebugUnitTest :app:lintOssDebug :app:lintPlayDebug :app:assembleOssDebug :app:assemblePlayDebug`, `python3 scripts/check_locales.py`, `scripts/check-brand.sh`.


## 10. Implementation checklist: two PRs

### PR 1: `feat: voice keyboard input method` (branch `feature/voice-keyboard-ime`)
1. `app/src/main/kotlin/dev/sudharsana/babbleflow/StudioViewModel.kt`: `ephemeral` field, `start(..., source, ephemeral)`, policy OR, READY message, `saveResult` guard, `keyboardDelivered(inserted)`.
2. `.../RecordingService.kt`:
   * add `VoiceKeyboardPresence`;
   * audio factory policy uses `privateSession || ephemeral`;
   * extract `postResultNotification(c, state)`;
   * skip READY/ERROR notification when `VoiceKeyboardPresence.owns(id)`.
3. `.../BabbleFlowApp.kt`: ownership guard on `consumeClipboardText`.
4. `.../OverlayPill.kt`: `PillProgress`, `progress()`, `forSession(..., source)`.
5. `.../DictationOverlayService.kt`:
   * `wantsOverlay()` adds `&& !VoiceKeyboardPresence.showing`;
   * `onTap()` TRANSCRIBING branch shows feedback when `source=="keyboard"`. Nothing else changes.
6. `.../Insights.kt`: the `"keyboard"` label.
7. New `.../VoiceKeyboardPolicy.kt`, `.../VoiceKeyboardSession.kt`, `.../VoiceKeyboardPanel.kt`, `.../VoiceKeyboardService.kt`, `.../MicPermissionActivity.kt`.
8. Optional: extract the level-bar Canvas from `QuickRecord.kt` into `ui/components/LevelBars.kt`, drawing pixel-identical (existing screenshots must not change), and use it in the panel.
9. `app/src/main/res/xml/method.xml` (without `settingsActivity`), `AndroidManifest.xml` (service and permission activity).
10. `res/values*/strings.xml` ×9: the section 6.3 keys except `voice_keyboard_settings_label`.
11. Tests: `VoiceKeyboardPolicyTest`, `KeyboardPanelMapTest`, `VoiceKeyboardSessionTest`, `VoiceKeyboardServiceTest`, `VoiceKeyboardScreenshotTest`; additions to `OverlayPillTest`, `StudioViewModelTest`, `RecordingServiceTest`, `FloatingMicTest`, `AppUiTest`.
12. Docs: `PRIVACY.md`, `docs/privacy.html`, `SECURITY.md`, `docs/ARCHITECTURE.md`, `CHANGELOG.md` (Unreleased).
13. Device gates G1 to G5 noted in the PR body.

### PR 2: `feat: voice keyboard setup in Settings, Setup and first run` (branch `feature/voice-keyboard-setup`)
1. New `.../ImeSetup.kt`: status, intents, `ContentObserver` hook; `ImeStatus.of` tests.
2. `.../MainActivity.kt`: `class VoiceKeyboardSettingsActivity : BabbleFlowActivity("settings")`. Manifest entry plus `settingsActivity` in `method.xml`, plus the `voice_keyboard_settings_label` string ×9.
3. `.../SettingsScreen.kt`: "Voice keyboard" section, `SettingsSummary.voiceKeyboard`, auto-return switch.
4. `.../SetupScreen.kt`: the "Dictate in other apps (optional)" step and `SetupProgress.voiceKeyboard`.
5. `.../HomeScreen.kt`: `HomeUiState.otherApps` card and the `other_apps_offer_dismissed` pref.
6. `.../BabbleFlowApp.kt`: register the observer and pass the status down.
7. Tests and screenshots: `SettingsSummaryTest`, `SettingsScreenshotTest` (regenerate settings and setup images), `FirstRunUiTest` / Home tests.
8. Docs: `README.md` features, `docs/index.html`, `CHANGELOG.md`.

Ship both PRs before the next release tag. PR 1 alone works only if the user enables the keyboard in Android Settings by hand.


## 11. Consequences, risks, review

* **Accepted:**
  * `StudioController` gains two parameters and one method;
  * ownership is a process-wide object (same pattern as `AppVisibility`);
  * the IME blocks VISIBLE_PASSWORD fields that the overlay allows;
  * no clipboard fallback, so undelivered text waits in BabbleFlow;
  * no voice commands or auto-start in v1.
* **Risks:**
  * foreground service eligibility from an IME (G1, medium confidence, fallback B defined);
  * third-party keyboard discovery of voice subtypes (G2);
  * the IME process can be reclaimed after the user switches keyboards mid-processing (audio is kept; recovery through the Library);
  * reading `DEFAULT_INPUT_METHOD` could tighten in future Android versions (API 34+ fallback).
* **Who fixes it at 3am:** nobody needs to. There is no server component. Failures show in the panel or notification with no text in logs, and the overlay and Studio are unaffected because the overlay's only new input defaults to false.
* **Review date:** 30 days after the release that ships PR 2, or at the next `targetSdk` bump (foreground service and IME rules change per SDK), whichever comes first.

## 12. Implementation notes (added when PR 1 landed)

**G1 resolution (target SDK 37).** The Android documentation lists the current input method as an exemption from the background start restriction for foreground services. The same documentation says a microphone foreground service started from the background throws a `SecurityException` unless the app has while-in-use access, and it does not list an input method among the exemptions for that. The Android 16 and Android 17 behaviour change pages add nothing for microphone foreground services, and the Android 17 background audio hardening concerns playback, focus and volume, not capture. This is inconclusive, so fallback B is implemented: a take whose `state.source` is `keyboard` does not start the microphone foreground service. The visible input method keeps the microphone, and recording already stops when the panel hides. Processing requests the data sync service for every take, keyboard or not, and every entry into PROCESSING asks, guarded by `runCatching`: Stop, a language pair take and a Retry that captures the frozen language ask as soon as the phase changes and again when processing reaches speech to text, while a plain Retry, a recovered recording and polishing again ask once. Only a stop the service makes itself (refused, timed out, destroyed, the `fromService` flag) does not ask, because that service is ending; a stop whose timing is not recorded, such as a failed Pause, still asks. A start that reaches a running service promotes it again, and a repeat promotion that fails on an instance that has already promoted never ends the service or its lock, and the processing notice is posted in place so an old Recording notice does not stay. The service holds a partial wake lock while a take is processing, so the work keeps running with the screen off; it is capped at 2 hours, and a longer take on the phone may stall until the phone wakes. If Android times that service out, a take that is only processing carries on without it and is never cancelled. Should its keyboard be gone by then, nothing posts a Transcript ready notice for it, so the words wait in the Recorder until the user opens it. Device gate G1 still confirms the behaviour on real devices.

**Deviations from section 3 and 2.**
* `onFinishInput` marks the input inactive instead of bumping the generation. In AOSP, `doFinishInput` runs only when input is not restarting, and focus moving between views in one window arrives as `onStartInput(restarting = true)`. A restart therefore proves nothing about the field. A restart keeps the target only when no own take is recording or processing, the field is not a password field, the field id is not `View.NO_ID` and the autofill id (when the platform provides one) matches. Otherwise the generation is bumped and a pending result is kept in BabbleFlow instead of inserted.
* Delivery flattens line breaks (`\n`, tab, U+2028, U+2029) to spaces unless the field is multi line, because single line fields and terminals turn a line break into Enter.
* Delivery re-checks the keyguard. Screen off ends a take like hiding the panel.
* The floating mic follows the same rule for its own take (2026-12-09). Screen off ends it through its own Stop, so the words are kept and processed, never cancelled, and a result that finishes on a locked or dark phone is never pasted: a saved take stays in Notes, an unsaved one goes to the sensitive clipboard at once. So that a take longer than the screen timeout is not cut short, the floating mic's window also keeps the screen on, but only while its own take records or is paused, and for at most 30 minutes (`SilenceStop.IDLE_CAP_MS`) since the take began or the person last touched the floating mic, the rule the app already uses for a take nobody touches. A touch on the floating mic (a HUD button, a drag, a tap) counts again from that moment. When the time is up, one delayed call clears the keep screen on bit and nothing else: the take is not stopped by the timer. The screen then times out as usual and the screen off stop ends the take with its words kept, so a phone put down with a take running is on and unlocked for up to 30 minutes, not for ever. The take itself has no limit of its own while the screen is on. A keyboard, Recorder, tile or meeting take never sets the bit, and it is gone, with the pending call, as soon as the take is processing or finished or the window is removed. The window keeps the screen on only while it is visible, so if the floating mic is hidden during its own take (for example the floating mic is switched off; closing the keyboard no longer hides it, see the next note), the take ends at the screen timeout with its words kept.
* The floating mic stays on screen until its own take is done (2026-12-09). The bubble therefore shows in three cases, and every text that says when it shows (the service description, the Settings learn more sentence, the Why line in `PRIVACY.md`) names all three: a keyboard is open in another app; a dictation started with the floating mic is still recording or processing; and, for up to a minute after such a dictation failed, or for as long as its error options are open. With the keyboard closed, the bubble still shows while its own take is recording or processing, or while its error chip waits to be acted on, so the window that holds the screen on is never hidden mid take. The lock screen, a dark screen, BabbleScribe in front, the voice keyboard and the master switch still hide it (a dark screen is checked as well as the lock screen because the lock screen may engage only after a delay). A take from the keyboard, the Recorder or a meeting never keeps it, and a finished result hides it at once. An error chip has no time out of its own, so it keeps the bubble for at most 60 seconds (`ERROR_KEEP_MS`) since the error appeared, and for as long as its options panel is open; the error stays pending with its audio kept and the chip returns with the next open keyboard. The 60 seconds start in the state collector when the error appears (a new session in the error state), whatever the bubble shows then, and a changed message on the same error does not restart them (the app rewrites the message when the note is deleted), so an error that happened over the lock screen or inside BabbleScribe has used its time by the time the phone is unlocked or the app is left; a Retry clears the clock, and so does a new floating mic start (a take that never began, such as a missing permission or low storage, has no session id, so two such failures would otherwise share one key), so a second failure counts afresh; an error already pending when the service connects counts as used, judged by a flag of its own for the first emission of a connection (not by the visibility key, which stays unset when that first emission throws). The bubble goes away again by two triggers: the state collector (the phase, source, pause or session changed: the take ended, the error was cleared) and the focus poll (the lock screen, the time out); the screen off broadcast also asks at once. Showing the bubble for longer reads and does nothing new, so `AccessibilityDisclosure.VERSION` is not bumped. A drag of the bubble is saved as the same side and height settings the Settings controls use.
* An incognito take that is processing is cancelled when its field changes, and it never posts a result notification. While it processes it shows only the generic Transcribing or Polishing notice that Android requires for the foreground service, with a fixed body and its lock screen visibility set to secret, so it carries none of its words and shows nothing on the lock screen.
* When the keyboard is destroyed during a normal take, the session stays owned so the app never copies the result to the clipboard on its next open, and it is marked orphaned so the "Transcript ready" notification is still posted. The words stay in History or the Recorder.
* The optional `LevelBars` extraction was skipped. The panel draws its own level bars.
* `ImeStatus` lives in `ImeSetup.kt` (PR 2) with the rest of the setup code.

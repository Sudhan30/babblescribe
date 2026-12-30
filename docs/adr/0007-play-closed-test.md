# ADR-007: Ready for a Google Play closed test

## Status
Proposed (2026-10-31). Written before any code, against main at 14acda4 (0.16.0, versionCode 26, applicationId `dev.sudharsana.babblescribe`, Kotlin package `dev.sudharsana.babbleflow`, minSdk 30, targetSdk 37). Nothing here removes a feature.

Naming: the floating mic service is `DictationOverlayService`; the recording service is `RecordingService`. New code names: `AccessibilityDisclosure` (the consent screen), `PolicyLinks` (the one privacy URL constant), `scripts/check_play_manifest.py`, `scripts/render_privacy.py`, `scripts/check-listing.sh`. Play Console terms are kept in English as Google writes them.

---

## Context

### Goal
* Publish to a Play **closed test** with the fewest Console declarations and the least chance of a policy rejection, keeping every feature.
* The account is a **new personal developer account**: production access needs at least **12 testers opted in for 14 consecutive days** of closed testing. Internal testing does not count toward it.
* Listing wording is fixed by the trademark clearance (section 8).

### What the code forces (verified)
* **The floating mic is an AccessibilityService** (`DictationOverlayService.kt:51`, config `res/xml/accessibility_service_config.xml`). It is not an accessibility tool, so Play needs a prominent in app disclosure with consent, the Accessibility API declaration and a video. **No disclosure exists today:** both routes into Android's Accessibility settings open it directly (`SetupScreen.kt:95` "Open Accessibility settings", and `SetupScreen.kt:70` when "Refresh keyboard mic" finds the service off). The app has **no in app privacy policy link** either.
* **The service ignores every event's content.** `onAccessibilityEvent` only calls `refreshKeyboardSignal()` (`DictationOverlayService.kt:297` to `:307`). A 500 ms poller calls the same function regardless of events (`:216`, `FOCUS_POLL_MS` `:66`). Events are only wake ups.
* **What the service actually touches:**
  * `windows` (needs `flagRetrieveInteractiveWindows`): the active application window's package (`:388`) and whether a `TYPE_INPUT_METHOD` window is showing (`:406` to `:408`, "Visible IME windows are authoritative").
  * `rootInActiveWindow` plus `findFocus(FOCUS_INPUT)` (needs `canRetrieveWindowContent`): the field focused when recording starts (`:1452`), revalidated at insertion and for commands (`:1611`, `:1627`); `isPassword` refuses password fields.
  * Node actions on that one field only: `ACTION_FOCUS`, a **custom action whose label contains "paste"** (tried first, `:1672`, `:1703`), `ACTION_PASTE` (`:1678`), `ACTION_SET_TEXT` (`:1695`, and full replace for commands `:1577`).
  * The field's text: only for voice commands (`currentFieldText`, `:1529`), sent to the user's text provider.
  * Overlay windows use `TYPE_ACCESSIBILITY_OVERLAY` (`:616`, `:825`, `:897`, `:1100`), which needs the service bound but no config flag. The error panel uses `FLAG_WATCH_OUTSIDE_TOUCH` (`:82`), a window flag, not an accessibility flag.
  * Nothing calls `getInputMethod()`, `dispatchGesture`, `takeScreenshot` or `performGlobalAction`.
* **History of the config** (pre split history, kept in the private `babbleflow-server` repo): `typeWindowContentChanged` and friends came from the original fork; `flagInputMethodEditor|flagRetrieveInteractiveWindows` came in 3b8e553 (2026-10-12, "Show the button when a field has input or the keyboard window is up"); `typeWindowsChanged` in c6b409b (2026-10-20, keyboard triggered overlay).
* **Three foreground service types.** `RecordingService` is `microphone|dataSync` (`AndroidManifest.xml`), switching to `dataSync` once recording ends (`RecordingService.kt:122`) and implementing the Android 15 `onTimeout` (`:129`). `DictationOverlayService` calls `startForeground(..., FOREGROUND_SERVICE_TYPE_SPECIAL_USE)` (`:369`). That was added in 5d633ee (2026-09-04, "Recents survival ... the standard way to keep a background service alive when the app is swiped away"). The code's own comment says it is "a resilience nice-to-have, not a functional requirement" (`:374`).
* **Who starts `RecordingService`:** the floating mic and Studio start it as a microphone service before capture (`RecordingService.kt:67`, not wrapped); the voice keyboard deliberately never starts a microphone service and asks for it only when processing starts, wrapped in `runCatching` (`:76`).
* **Battery:** `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` is declared and `SetupScreen.kt:100` fires `ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` with the package URI from a "Battery settings" link under "Having trouble?". Added in c40e7a6 (2026-09-04) for the same keep alive goal. Nothing reads `isIgnoringBatteryOptimizations`.
* **WorkManager is already a dependency** (`VoiceSyncWorker.kt:28`), with no foreground work.
* **Merged release manifest permissions:** `RECORD_AUDIO`, `INTERNET`, `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_SPECIAL_USE`, `FOREGROUND_SERVICE_MICROPHONE`, `FOREGROUND_SERVICE_DATA_SYNC`, `POST_NOTIFICATIONS`, `ACCESS_LOCAL_NETWORK`, `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`, plus from libraries `WAKE_LOCK`, `ACCESS_NETWORK_STATE`, `RECEIVE_BOOT_COMPLETED` (WorkManager) and the AndroidX dynamic receiver signature permission. No `SYSTEM_ALERT_WINDOW`, `QUERY_ALL_PACKAGES`, `REQUEST_INSTALL_PACKAGES`, `AD_ID` or `<queries>`.
* **Native libraries are 16 KB aligned** (all five `.so` files in the 0.16.0 APK have `LOAD` alignment `0x4000`), arm64 only.
* **Release build:** `scripts/build-release.sh` runs `assembleOssRelease` (or `assemblePlayRelease` with `--play`; the flavors landed in PR #68); `verifyReleaseSigning` hangs off `preReleaseBuild` (`app/build.gradle.kts`), so a `bundlePlayRelease` gets the same keystore checks for free.
* **Privacy policy:** `PRIVACY.md` (effective 2026-10-28) and a hand written `docs/privacy.html` (effective 2026-10-27) have **already drifted**. The policy's contact is GitHub issues on a repo that is now private, so the public cannot reach it.
* **Personal voice exists:** a server gated voice copy with a spoken consent challenge (`VoiceConsent.kt`, `VoiceServerClient.kt:151`). Only users whose paired server offers it see it. Play's AI generated content and impersonation rules apply to it (owner question 5).
* `scripts/check-brand.sh` and `scripts/check_locales.py` run on every PR; resource strings exist in 9 locale files.

---

## Decision

### 1. Accessibility service: smallest config, a disclosure, a declaration

**1a. Config.** Keep only what the code uses:

```xml
<accessibility-service xmlns:android="http://schemas.android.com/apk/res/android"
    android:accessibilityEventTypes="typeWindowStateChanged|typeWindowsChanged"
    android:accessibilityFeedbackType="feedbackGeneric"
    android:accessibilityFlags="flagRetrieveInteractiveWindows"
    android:canRetrieveWindowContent="true"
    android:isAccessibilityTool="false"
    android:notificationTimeout="100"
    android:description="@string/accessibility_description" />
```

| Item | Used for | If removed | Decision |
|---|---|---|---|
| `typeWindowsChanged` | Wakes the visibility check when the keyboard window appears or goes, or the active window changes. Needs `flagRetrieveInteractiveWindows` to be delivered. | Mic appears up to 0.5 s later (poller only). | Keep |
| `typeWindowStateChanged` | Wakes on app switch and on dialogs, so the mic hides promptly when leaving an app. Low volume. | Usually covered by `typeWindowsChanged`; small lag on some OEM launchers. | Keep (optional removal later) |
| `typeViewFocused` | Wake up only; content ignored. | Nothing measurable: a focused field opens the keyboard, which fires `typeWindowsChanged`. | **Remove** |
| `typeViewClicked` | Wake up only; content ignored. The event carries the clicked view's text to the service. | Nothing. | **Remove** |
| `typeWindowContentChanged` | Wake up only. Fires on every keystroke, scroll and animation in every app, and each one walks the window list. | Nothing functional; less CPU and battery. | **Remove** |
| `flagRetrieveInteractiveWindows` | `windows` for the active app package and the keyboard window. | Visibility falls back to the overlay's IME insets (`:410`), which the code calls a fallback; in apps where insets do not report the keyboard the mic never shows. Own app detection falls back to `rootInActiveWindow`. | Keep |
| `flagInputMethodEditor` | Nothing (no `getInputMethod()`). | Nothing. | **Remove** |
| `canRetrieveWindowContent` | Focused field lookup, password check, paste and set text, command field text, window roots. | Every insertion becomes clipboard only, the password guard goes, commands cannot read the field, visibility loses the window list. In effect the floating mic stops inserting. | Keep |
| `isAccessibilityTool="false"` | Default is already false. Writing it makes the declaration visible in code review. | n/a | **Add** |
| Must stay absent | `canPerformGestures`, `canTakeScreenshot`, `canRequestFilterKeyEvents`, `flagReportViewIds`, `flagRequestTouchExplorationMode`, `flagRequestAccessibilityButton`, `packageNames` | n/a | Pinned by the P0 check |

The Settings description (`accessibility_description`) becomes: "Floating mic for BabbleScribe. Shows a mic over other apps while your keyboard is open and types your dictated words into the field you were in. Not an accessibility tool. Never reads password fields." (9 locale files.)

**1b. Insertion order (small fix, same review).** Today a custom action is tried **before** the standard paste if its label merely contains "paste" (`:1672`, `:1703`). An app may label a custom action "Paste and go" or "Paste and send"; the service would then trigger navigation or sending the user did not ask for. Play's Accessibility policy forbids actions the user did not initiate. New order: `ACTION_PASTE`, then `ACTION_SET_TEXT` at the selection, then a custom action only when its label equals "Paste" (case and surrounding space insensitive). Confidence that a real app exposes such a label on an editable node: low; the change costs nothing.

**1c. Prominent disclosure.** A new `AccessibilityDisclosure` dialog card (as built in P5; not a toast or a sheet that can be swiped by accident) is the **only** code path that may start `ACTION_ACCESSIBILITY_SETTINGS`. Both call sites go through it.

* **When:** every time the user is about to be sent to Accessibility settings while the service is off. Consent is recorded locally as `a11y_disclosure_accepted_version` (integer, starts at 1) so a changed text can be told apart; the screen still shows on each attempt until the service is on, which removes any doubt about stale consent. Bump the version whenever the text changes.
* **Language (as built in P5):** English for the closed test, like the Setup screen. OWED before the production track: localize the disclosure, the Setup row and the voice commands line together.
* **Existing installs (as built in P5):** a one time prompt when the service is already connected and no version is recorded; Agree records it, "Turn it off" calls `disableSelf()`.
* **Content (plain words, in the app language):**
  * Title: "Turn on the floating mic?"
  * "BabbleScribe uses Android's Accessibility service for the floating mic. BabbleScribe is not an accessibility tool."
  * "With it on, BabbleScribe can see which app is open and whether your keyboard is showing, so the mic appears only while you type."
  * "When you dictate, it finds the text field you are typing in and types your words there."
  * "If you turn on voice commands, it reads the text in that field and sends it, with your spoken instruction, to the text service you chose."
    * Updated 2026-11-28 (disclosure version 4): the sentence above now reads "If you turn on voice commands, it also reads the field's text and sends it, with your spoken instruction, to your writing connection: your server or a cloud connection. If you have not chosen one, it goes to your paired server." The current text of every paragraph is in `docs/PLAY-ACCESSIBILITY-DECLARATION.md`.
    * Updated for disclosure version 5, decided on 2026-12-22 (the owner delegated the decision): the floating mic now uses the read it makes before a paste to add a joining space too, so the paragraph about that read names this purpose. People who agreed to version 4 are asked again. Until they agree, dictation pastes as before, without the space, and Undo and voice commands on existing text stay off.
  * "It never reads password fields. What it sees on screen stays on your phone and is not saved. Your recorded audio goes only to the speech service you chose, or nowhere if you use an on phone model."
  * Link "Privacy policy" (`PolicyLinks.PRIVACY`).
  * Buttons: **"Agree and open settings"** (primary) and **"No thanks"**. Back, outside tap and "No thanks" record nothing and start nothing; the screen then points to the voice keyboard ("Use the voice keyboard instead, no Accessibility needed").
* **Also:** the voice commands switch (off by default) gets one line under it: "Reads the text in the field you are dictating into and sends it to your text service."

**1d. Console declaration** (draft answers):
* Is the app an accessibility tool: **No**.
* Core functionality using the API: "BabbleScribe is a voice typing app. Its optional floating mic uses the AccessibilityService API to (1) show a mic button over other apps while the on screen keyboard is visible, using window information (which app window is active and whether a keyboard window is showing); (2) find the text field the user is typing in and insert the user's dictated text into that field only; (3) only if the user turns on voice commands, read the text of that same field and send it with the spoken instruction to the text service the user configured. It never reads password fields, does not perform gestures or take screenshots, and never acts on any field other than the one focused when the user started dictating. Window information is processed on the device and is not stored or transmitted."
* Data collected through the API: the focused field's text, only for voice commands, sent to the user's chosen provider.

### 2. Foreground services: two types, one service

**Decision:** `RecordingService` keeps `microphone|dataSync`. **Drop `specialUse` and `FOREGROUND_SERVICE_SPECIAL_USE`.** The accessibility service stops calling `startForeground` and `stopForeground`, and deletes the stale `dictation_overlay` channel once.

**Why the accessibility service need not be a foreground service:**
* The system binds accessibility services itself and keeps the process at a high importance while the screen is on. It rebinds after a crash or a process kill without any app action. A foreground service adds nothing to that binding on stock Android.
* It was added for "Recents survival" on aggressive OEM task killers. That is exactly the "keep the app alive" use Play rejects for `specialUse`, and the code already says dictation works without it.
* Since Android 13 a foreground service also puts the app in the notification shade's Active apps list with a **Stop** button, which kills the process and with it the accessibility binding. Dropping it removes a way for users to break the floating mic by accident.
* Microphone access during a floating mic take does not come from the `specialUse` service (a `specialUse` service grants no while in use microphone capability). It comes from the user's tap and the accessibility binding, then from `RecordingService` as a microphone service. **Confidence medium**: device gate D1 proves it by checking that the captured audio is not silent, not only that the service started.
* Design for failure: `RecordingService.kt:67` is not wrapped today. P2 wraps that start: a refused start (`ForegroundServiceStartNotAllowedException` or `SecurityException`) ends the take in ERROR with "Android did not let BabbleScribe record from the background. Open BabbleScribe and try again." and shows the overlay error panel, instead of throwing.

**Post recording transcription options:**

| Option | Fits our work | Limits | Console cost | Verdict |
|---|---|---|---|---|
| Keep `microphone` type while transcribing | No: the mic is closed; Play counts a type used for something else as misuse | none technical | already declared | Reject |
| `dataSync` (today) | Yes: Android's list for this type includes upload or download, transfer between device and cloud, and local file processing, which covers both cloud recognition and the on phone model | Android 15+: 6 hours per 24 hours, then `onTimeout` (implemented); Google says the type may be deprecated later | one declaration and video | **Keep** |
| `shortService` | Partly | About 3 minutes, then the app must stop or it is killed; long Studio recordings take longer (190 s per step plus fallbacks) | none | Reject |
| User initiated data transfer job (API 34+) | Only the network half; requires a network constraint, so the on phone model does not fit; scheduling needs a visible app (unclear for the overlay and keyboard) | API 34+ only, so `dataSync` stays for 30 to 33 anyway; new `RUN_USER_INITIATED_JOBS` permission; moving the in memory `StudioController` pipeline into a `JobService` | none for jobs, but `dataSync` remains | Reject now |
| WorkManager (expedited or long running) | Needs the audio and flow state serialised out of the controller | Expedited work has a quota and can be deferred; long running work uses a foreground service, so `dataSync` again | same `dataSync` declaration | Reject |
| `mediaProcessing` (API 35+) | Yes for on phone recognition | API 35+ only, so a third type for 30 to 34 | another declaration | Revisit if `dataSync` is deprecated |
| No foreground service for processing | Works while the overlay or keyboard keeps the process bound | Studio takes processed after the user leaves the app get frozen or killed; the take is lost | none | Reject |

So the smallest set is **two types on one service: `microphone` and `dataSync`**.

**Console FGS declarations** (draft):
* **Microphone:** "The user starts dictation by tapping the floating mic in another app or Record in BabbleScribe. Recording continues while the user is in another app or has left BabbleScribe; the notification shows a timer with Pause and Stop & Transcribe. It stops when the user taps Stop. If interrupted, the user's speech is lost."
* **Data sync:** "After the user taps Stop, BabbleScribe uploads the recording to the speech service the user configured (with their own key or their own paired server) and downloads the transcript, or processes the saved audio file with an on device model. It usually takes seconds and can take minutes for long recordings. A 'Transcribing your recording' notification is shown and the service stops when the transcript is ready. If interrupted, no transcript is produced and the user must retry."

### 3. Battery optimisation

**Decision:** remove `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`. The "Battery settings" link opens `Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS` **without** a package URI (that screen is a list and may not resolve with data), falling back to App info (`ACTION_APPLICATION_DETAILS_SETTINGS` with the package) when nothing resolves. Keep the link; drop nothing else.

* Play allows the direct exemption request only for listed core uses (for example messaging or VoIP that needs high priority pushes, device companions, task automation). Voice typing is not one; the request is a common rejection reason.
* Nothing depends on the exemption: the accessibility binding, the voice keyboard input method and the user's tap already allow the service starts the app makes. Users who granted the exemption keep it; removing a permission does not clear Android's allow list.

### 4. Other permissions

| Permission | Play treatment | Needed by | Decision |
|---|---|---|---|
| `RECORD_AUDIO` | Runtime, sensitive; Data safety must declare audio | All recording | Keep |
| `INTERNET` | Normal | Providers, paired server, model downloads | Keep |
| `FOREGROUND_SERVICE` | Normal | `RecordingService` | Keep |
| `FOREGROUND_SERVICE_MICROPHONE` | Needs the FGS declaration | Recording in background | Keep, declare |
| `FOREGROUND_SERVICE_DATA_SYNC` | Needs the FGS declaration | Processing after Stop | Keep, declare |
| `FOREGROUND_SERVICE_SPECIAL_USE` | Needs a declaration and a strong reason | Nothing after P2 | **Remove** |
| `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` | Restricted to listed uses | Nothing after P1 | **Remove** |
| `POST_NOTIFICATIONS` | Runtime, not restricted | The recording notification with Stop, the result notification | Keep |
| `ACCESS_LOCAL_NETWORK` | Android 17 runtime permission; asked only at pairing (`LocalNetworkAccess`). Not known to need a Console declaration (confidence low) | Paired server on the home network | Keep |
| `WAKE_LOCK`, `ACCESS_NETWORK_STATE`, `RECEIVE_BOOT_COMPLETED` | Normal, from WorkManager | `VoiceSyncWorker` | Keep |
| `SYSTEM_ALERT_WINDOW`, `QUERY_ALL_PACKAGES`, `REQUEST_INSTALL_PACKAGES`, `AD_ID` | Restricted or declared | Not present | Pin absent (P0) |

Advertising ID question in the Console: **No**.

### 5. Data safety

**Approach: declare honestly and conservatively.** Play defines collection as data leaving the device from the app, whoever runs the receiving server. Sending to a service the user picked, by the user's own action, is an exemption from **sharing**, not from collection. Over declaring costs a less flattering label; under declaring is an enforcement reason. (This differs from the 2026-10-30 research note, which said "shared"; confidence medium.)

| Data type (Play category) | Collected | Shared | Processed ephemerally | Required or optional | Purposes | Basis |
|---|---|---|---|---|---|---|
| Audio: Voice or sound recordings | Yes | No (user initiated transfer to a service the user chose) | No (providers may keep it under their terms) | Optional (on phone models send nothing) | App functionality | Cloud or paired server recognition; server recording library; personal voice consent audio |
| App activity: Other user generated content | Yes | No | No | Optional | App functionality | Transcripts sent for polishing, rewrites, titles, Themes; the focused field's text for voice commands; library sync |
| Personal info, Financial info, Health and fitness, Messages, Photos and videos, Files and docs, Calendar, Contacts, Location, Web browsing | No | No | | | | Not accessed or sent |
| App info and performance (crash logs, diagnostics) | No | No | | | | No crash reporting; diagnostics are a file the user saves and shares themselves |
| Device or other IDs | No | No | | | | The usage log and its random run id never leave the phone |

Security practices:
* **Encrypted in transit:** HTTPS everywhere except an explicit plain HTTP opt in limited to private network hosts (`PrivateNetwork.kt`). Answering "Yes" is only accurate if the Play build refuses plain HTTP. Owner question 3; recommendation: answer **No** rather than remove the home network option.
* **Deletion:** no accounts, so no deletion URL is required. Add a "Deleting your data" section to `PRIVACY.md` (clear history, delete a recording everywhere, uninstall, and the provider's own deletion process) and answer **Yes**, pointing to it. Confidence low on the exact form wording.
* Not committed to the Families policy; no independent security review.

Backups to a storage provider are end to end encrypted with a recovery key only the user holds, so they are exempt.

### 6. Public privacy policy URL

**Decision:** canonical URL **`https://sudharsana.dev/babblescribe/privacy/`** on the existing public blog, generated from `PRIVACY.md`, with a daily drift check.

* `PRIVACY.md` stays the single source. A stdlib only `scripts/render_privacy.py` generates `docs/privacy.html` (headings, lists, bold, links, inline code; HTML comments dropped) and embeds `<meta name="policy-sha256" content="...">` of `PRIVACY.md`. CI runs `render_privacy.py --check` so the two can never drift again (they already have).
* The blog serves that file at the path above. A policy change means a blog deploy (manual today); the drift check catches a forgotten deploy.
* `.github/workflows/privacy-live.yml` in the app repo runs daily and on pushes to main that touch `PRIVACY.md`: fetch the URL with no cookies, require HTTP 200 with no redirect, compare the meta hash with `sha256(PRIVACY.md)`. A failure emails the owner through GitHub. It also catches the page being down.
* Cloudflare cache rule for that path (owner, manual): cache everything, edge TTL one day, serve stale on origin errors, so a home cluster outage does not show Play's crawler an error. Confidence medium that the zone plan allows serve stale; if not, the edge TTL alone covers short outages.
* `PolicyLinks.PRIVACY` is the one constant used by Settings, About and the disclosure.
* `PRIVACY.md` changes in the same PR: a public contact email instead of private repo issues, the "Deleting your data" section, a personal voice paragraph (consent recording to the paired server), "not an accessibility tool" in the Accessibility section, effective date.

### 7. Release format and signing

**Decision:** add a bundle path, and give Play the **existing release key as the app signing key** before the first upload, with a **new separate upload key**.

* `scripts/build-release.sh --bundle` runs `:app:bundlePlayRelease` (same `verifyReleaseSigning`), copies `app-play-release.aab` to `artifacts/BabbleScribe-<version>-play.aab` with a SHA256SUMS line, then verifies: `jarsigner -verify` on the `.aab` itself and its certificate equals the APK's (bundletool re-signs what it builds, so a universal APK proves nothing about the `.aab`'s signature), `bundletool build-apks --mode=universal` with the same key whose `apksigner verify --print-certs` digest equals the APK's, and `bundletool dump manifest` plus the universal APK's resources pass `check_play_manifest.py --flavor play`.
* **Is "GitHub APKs stay update compatible" true?** Only with the right choice. Android allows an update when the signing certificate matches. If the owner uploads the existing release key as Play's **app signing key** (Console: "Use a different key", export with Google's PEPK tool), Play signs every APK it serves with that same key, so a GitHub APK and a Play install update each other as long as `versionCode` rises. If the owner merely uses the existing key as the **upload key** and lets Google generate the app signing key (the default), they are **not** compatible and switching later means uninstalling, which loses all data (the history keys live in the Keystore). The choice is final once the first bundle is uploaded to any track. Confidence high.
* Separate upload key: Google can reset a lost or leaked upload key; it cannot reset the app signing key. The residual risk stays because the same app signing key still signs GitHub APKs on the owner's machine.
* One `versionCode` sequence for both channels; every release goes to Play too. On Android 14+ a GitHub APK over a Play install asks the user to confirm (update ownership). Confidence medium.
* Before uploading, check the existing key with `keytool -list -v` (RSA 2048 or larger, expected) and that it is in the maintainer's private secret storage.
* Play installs avoid Android 13+ "restricted settings" for accessibility (session installs are exempt), so Play users skip the "Allow restricted settings" step; the help text stays for sideloads.

### 8. Listing wording

* App name: **"BabbleScribe"** (one word; optional suffix within 30 characters, for example "BabbleScribe: Voice Typing").
* Short description leads with the tagline: "Private voice typing for any app, with on-phone models or your own providers." (77 characters.)
* Full description: first paragraph about private voice typing in any app; then how privacy works, stated accurately (no developer server, no analytics, on phone models, or audio goes to the provider you choose with your own key); "multilingual" only after the first paragraph; provider names only as compatibility ("ElevenLabs speech to text", "your own OpenAI key"); last line verbatim: "Not affiliated with ElevenLabs, OpenAI, OpenRouter, Groq, Anthropic or Google."
* Never: language learning, translation, tutor, fluency, lessons, practise speaking; no single language named in the short description or first paragraph (the app is language neutral); no Babbel like orange or rounded wordmark in graphics; no provider logos.
* `play/listing/en-US/*.txt` lives in the repo; `scripts/check-listing.sh` enforces the rules above and Play's length limits (30, 80, 4000).
* Amendment, decided on 2026-12-21 (the owner delegated the decision): the short description is "Private voice typing and voice keyboard. Offline speech to text. No ads.", replacing the tagline above. The listing also exists in es-ES, fr-FR, it-IT, ja-JP, pt-BR, ru-RU, tr-TR and zh-CN under `play/listing/`, and the script checks each folder.

### 9. Demo videos

Unlisted YouTube links, each under 2 minutes, recorded on a phone from the Play internal test build, with captions.

| Video | Must show |
|---|---|
| Accessibility | Setup, Floating mic, the full disclosure held on screen; "No thanks" returns without opening settings; tap again, "Agree and open settings"; Android's Accessibility screen and its warning; switch on; open another app, tap a text field, keyboard opens, mic appears; dictate, stop, words land in that field; a password field refuses dictation; with voice commands on, a command transforms the field text; the mic hides when the keyboard closes. |
| Microphone FGS | Start from the floating mic in another app (and from Studio, then press Home): the "BabbleScribe is recording" notification with timer, Pause and Stop & Transcribe; recording continues while the app is not visible; stop from the notification. |
| Data sync FGS | After Stop on a long recording, switch apps: "Transcribing your recording" notification, then "Transcript ready"; once with a cloud provider and once with the on phone model. One video may cover both FGS types if both are clearly shown. |

### 10. PR sequence

Each PR ships on its own and none merges without the owner's OK. Every PR runs `./gradlew :app:testOssDebugUnitTest :app:testPlayDebugUnitTest :app:lintOssDebug :app:lintPlayDebug :app:assembleOssDebug :app:assemblePlayDebug`, `python3 scripts/check_locales.py`, `./scripts/check-brand.sh` and CI.

| # | PR | Main files | Tests | Security review |
|---|---|---|---|---|
| P0 | ci: pin the release manifest | new `scripts/check_play_manifest.py`, `play/manifest-allowlist.json`; `.github/workflows/build-apk.yml` (`:app:processPlayReleaseMainManifest :app:processOssReleaseMainManifest -PallowUnsignedRelease`, then the script per flavor) | fixture manifests: an extra permission, a new FGS type, a new accessibility event or flag, `isAccessibilityTool="true"` each fail; mutation check: CI fails on a deliberately added permission | no |
| P1 | fix: open battery settings without the exemption permission | `SetupScreen.kt:100`, `BabbleFlowApp.kt:57` (`openSystem` fallback), `AndroidManifest.xml`, allowlist | Robolectric: the link starts `ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS` with no data; when nothing resolves it starts App info for the package; P0 shows the permission gone | no |
| P2 | refactor: the floating mic is not a foreground service | `DictationOverlayService.kt:257`, `:332`, `:340` to `:378` (removed; delete channel `dictation_overlay`); `AndroidManifest.xml` (type, property, permission); the four `notification_*` strings in 9 locale files; `RecordingService.kt:67` (refused start ends the take with a message) | `OverlayErrorServiceTest` and overlay tests pass; Robolectric: connecting posts no notification and leaves no `dictation_overlay` channel; a thrown `ForegroundServiceStartNotAllowedException` leaves the session in ERROR, no crash; device gate D1 | yes (microphone start path) |
| P3 | refactor: the smallest accessibility config | `res/xml/accessibility_service_config.xml`, `accessibility_description` in 9 locale files, allowlist | Robolectric parses the XML: exact event mask, flags, `canRetrieveWindowContent`, `isAccessibilityTool` false, none of the absent attributes; device gate D2 | yes (accessibility scope) |
| P4 | fix: standard paste first, never a look alike custom action | `DictationOverlayService.kt:1667` to `:1706` (pure `pasteStepsFor(customActions)`) | table: "Paste" and " paste " accepted; "Paste and go", "Paste and send", "Paste as plain text" refused; `ACTION_PASTE` attempted before any custom action | yes (actions in other apps) |
| P5 | feat: ask before opening Accessibility settings | new `AccessibilityDisclosure.kt`; `SetupScreen.kt:62` to `:72`, `:95`; `SettingsScreen.kt` (voice commands line); strings in 9 locale files; `Prefs.kt`; `PRIVACY.md` | Compose UI: "Open Accessibility settings" shows the disclosure and starts nothing; "No thanks", Back and outside tap start and record nothing; Agree starts `ACTION_ACCESSIBILITY_SETTINGS` and records version 1; Refresh with the service off goes through it; a bumped version shows it again; source scan test: `ACTION_ACCESSIBILITY_SETTINGS` appears only in `AccessibilityDisclosure.kt` (mutation check: a direct call fails) | yes (consent gate) |
| P6 | feat: privacy policy in the app and a generated page | new `PolicyLinks.kt`, `scripts/render_privacy.py`; `SettingsScreen.kt:182` (About: Privacy policy); `AccessibilityDisclosure.kt` link; `docs/privacy.html` (generated); `PRIVACY.md` (contact, deletion, personal voice, date); CI step `render_privacy.py --check` | renderer golden file; `--check` fails when `PRIVACY.md` changes without regenerating; Robolectric: the row starts `ACTION_VIEW` with the constant URL | no |
| B1 | feat: serve /babblescribe/privacy/ (blog repo) | blog source: the generated `privacy.html` and its stylesheet | from outside the owner's network, with no cookies: 200, `text/html`, no redirect to sign in | yes only if a proxy or sign in rule on the server changes |
| P7 | ci: daily live policy check | new `.github/workflows/privacy-live.yml` | passes against B1; a run against a modified copy fails; a 302 fails | no |
| P8 | build: Play bundle | `scripts/build-release.sh` (`--bundle`), `Makefile`, new `docs/RELEASING.md` (Play signing, versionCode rule) | universal APK from the AAB has the same certificate digest as the APK; the AAB manifest passes P0; refuses a versionCode not above the last upload recorded in `docs/RELEASING.md` | yes (signing material) |
| P9 | docs: Play listing text with a wording check | new `play/listing/en-US/title.txt`, `short_description.txt`, `full_description.txt`; `scripts/check-listing.sh`; CI | each forbidden term fails; a missing disclaimer fails; "multilingual" in the first paragraph fails; length limits | no |

Then 0.17.0 (versionCode 27 or higher) to the internal track after P1 to P6 and P8, the videos (section 9), and the closed track.

### 11. Device gates (on the owner's phone, plus one Samsung or Xiaomi tester if available)

* **D1 (P2):** with the service on and no "BabbleScribe is running" notification: reboot; open another app; dictate 10 s from the floating mic; the transcript is **not empty** (silent audio means the mic capability is missing); `adb shell dumpsys activity services dev.sudharsana.babblescribe` shows `RecordingService` as microphone, then data sync; swipe BabbleScribe from Recents, the mic still appears over the keyboard; screen off 30 minutes, unlock, the mic still appears.
* **D2 (P3):** in Messages, Gmail, Chrome, WhatsApp and Telegram: the mic appears within about 1 s of the keyboard and hides on Back; insertion lands in the starting field; a password field refuses; a voice command replaces the field text.
* **D3 (P5):** the disclosure shows on both routes, and decline never opens settings.

---

## Alternatives Considered

| Option | Pros | Cons | Latency impact |
|---|---|---|---|
| Keep the full accessibility config | no code change | `typeWindowContentChanged` wake ups in every app; unused `flagInputMethodEditor` invites reviewer questions | none |
| Also drop `flagRetrieveInteractiveWindows` | smaller declared scope | mic visibility depends on overlay insets only; mic missing in some apps | mic may never show |
| Drop the floating mic, keep only the voice keyboard | no accessibility declaration at all | loses a feature (owner rule: no feature loss) | none |
| Keep `specialUse` on the accessibility service | protects against some OEM killers | a "keep alive" reason Play rejects; Active apps Stop kills the binding; a third declaration and video | none |
| `microphone` type through processing | one type | misuse of the type under Play policy | none |
| User initiated data transfer job for processing | Google's preferred direction | API 34+ only, network only, large refactor; `dataSync` still needed below 34 | job scheduling delay |
| `mediaProcessing` on API 35+ | precise fit for on phone recognition | third type and declaration | none |
| Keep the direct battery exemption request | one tap for users | restricted permission, likely rejection | none |
| Declare "no data collected" | nicer label | likely inaccurate under Play's definition; mismatch is an enforcement reason | none |
| Privacy page on GitHub Pages | boring, reliable hosting | repo is private; Pages for private repos needs a paid plan or a second public repo | none |
| Privacy page on a separate public repo with Pages | independent of the home cluster | another repo to keep in sync; github.io URL | none |
| Let Google generate the app signing key | simplest Console flow | GitHub APKs and Play installs can never update each other; switching loses data | none |
| Existing key as both app signing and upload key | one key | a leaked upload key cannot be reset separately | none |

## Consequences

* Two FGS declarations and one accessibility declaration instead of three and one; one restricted permission removed.
* The persistent "BabbleScribe is running" notification disappears. On aggressive OEM killers the floating mic may drop more often; "Refresh keyboard mic" and Battery settings remain the remedy. Re adding a keep alive service is not an option under Play policy.
* The floating mic needs one more tap (the disclosure) before setup.
* Fewer accessibility wake ups: less CPU in every app while the service is on.
* The Data safety label lists audio and user content as collected (optional, not shared) and, unless the owner changes it, "not all data encrypted in transit".
* Play holds the app signing key that also signs GitHub APKs. A compromise of Google's copy or the local copy affects both channels.
* A policy change needs a blog deploy; the daily check catches a missed one. A home cluster outage longer than the edge cache could show Play an error.
* `dataSync` may be deprecated in a later Android; review then.
* Personal voice stays reachable only through a paired server; how Play treats it is open (owner question 5).

## Uncertainties (confidence)

* Floating mic recording starts and captures real audio without the `specialUse` service on Android 14 to 17: **medium**; D1 decides.
* Play accepts `dataSync` for upload, download and on phone processing of a recording: **medium high** (matches Android's listed uses).
* Data safety "collected, not shared": **medium**. Deletion answer wording: **low**.
* `ACCESS_LOCAL_NETWORK` needs no Console declaration: **low**.
* Cloudflare serve stale on the owner's plan: **medium**.
* Update ownership prompt behaviour between Play and GitHub installs: **medium**.
* Play's AI generated content rules applying to polishing and rewrites: **low** (productivity transforms of the user's own text look out of scope); to personal voice: **medium** that reviewers would ask about it if they see it.

## Owner decisions (2026-10-31)

* **Encrypted in transit: Yes.** The Play build refuses plain HTTP addresses, including home network servers. The paired server must be reached over HTTPS from the Play build. Own APK builds keep the plain HTTP opt in. This adds a Play build check to P0 and a device gate: pair over HTTPS on the Play build.
* **Target audience: 18+.**
* **Personal voice: hidden in the Play build** for the closed test, kept in own APK builds. Revisit after production access.
* **Privacy policy URL: on the blog,** `https://blog.sudharsana.dev/babblescribe/privacy` (replaces the sudharsana.dev path above).
  * *Update 2026-11-07: the privacy policy now lives at `https://babblescribe.com/privacy/`, served by a Cloudflare Worker built from `PRIVACY.md` (`scripts/build_site.py`).*
  * *Update 2026-12-30: the website is now maintained separately, so that script is no longer in this repository.*
* Release key: 3072 bit RSA, SHA384withRSA, valid to 2054. PEPK accepts it as the app signing key.

## Owner questions

1. Will GitHub APKs continue (there is no public download link right now)? The recommendation (upload the existing key as app signing key) holds either way, because it keeps the option open.
2. Is the existing release key (3072 bit RSA, SHA384withRSA, valid to 2054, SHA-256 69:F9:A8:5E…) backed up in private secret storage? PEPK accepts this key type.
3. Encrypted in transit: answer "No" and keep plain HTTP to home network servers, or make the Play build HTTPS only and answer "Yes"?
4. Target audience: 18+ (matches provider terms such as ElevenLabs; keeps the app out of the Families policy) or 13+?
5. Personal voice in the Play build: keep it server gated as now, hide it in Play builds for the closed test, or add an in app "report generated audio" path first?
6. Which public contact email goes on the listing and in the policy?
7. Which phones and Android versions can run D1 to D3? Any Samsung or Xiaomi tester?
8. Is `https://sudharsana.dev/babblescribe/privacy/` acceptable, and is the blog host free of any sign in gate for that path?
9. App name: "BabbleScribe" alone or with a suffix?
10. Who are the 12 or more closed testers (recruit 15 to 20 for margin; each must stay opted in for all 14 days)?
11. Which countries for the closed test?

## Manual Play Console checklist (owner)

**Before the first upload**
* [ ] Create the app: name, default language, App (not game), Free.
* [ ] App signing: choose **"Use a different key"**, export the existing release key with PEPK, upload it. Do this before any bundle reaches any track.
* [ ] Create a new upload key, store it in private secret storage, register its certificate.
* [ ] Confirm developer account identity verification is complete (also needed for Android developer verification of sideloaded apps; timeline by country, confidence medium).

**App content**
* [ ] Privacy policy: `https://sudharsana.dev/babblescribe/privacy/` (open it in a private window first).
* [ ] Ads: No.
* [ ] App access: "All or some functionality is restricted" with instructions: core dictation works offline after downloading an on phone model in Settings, Speech model; cloud providers and the paired server need the user's own key or server, none are required to review. No test credentials.
* [ ] Content rating questionnaire: utility or productivity; no user to user sharing; no violence, gambling or similar.
* [ ] Target audience (owner question 4).
* [ ] Data safety: section 5 table and answers.
* [ ] Advertising ID: No.
* [ ] Government app: No. Financial features: None. Health: None. News: No.
* [ ] Accessibility API declaration: section 1d text plus the accessibility video link.
* [ ] Foreground service permissions: Microphone and Data sync, section 2 texts plus video links. Confirm Special use is no longer listed (the bundle must be built after P2).

**Store listing**
* [ ] Text from `play/listing/en-US/` after `scripts/check-listing.sh` passes.
* [ ] Icon 512 x 512, feature graphic 1024 x 500, at least 2 phone screenshots (no provider logos, no Babbel like styling).
* [ ] Category Productivity; contact email (owner question 6).

**Testing**
* [ ] Internal testing first with the 0.17.0 bundle: install from Play, run D1 to D3, record the three videos from this build.
* [ ] Closed testing track: add the tester list (Google Group or emails), countries, roll out. Send testers the opt in link and ask them to install and keep it for 14 days.
* [ ] Track the 14 day window; keep at least 12 testers opted in throughout.

**Production access**
* [ ] After 14 days with 12 or more testers, apply for production; answer the questions about testing and feedback with specifics from the closed test.

## Note 2026-11-08: model downloads in the background

On phone model downloads now keep running with the screen off. This adds one more `dataSync` use, a second foreground service declaration for Play:

* **Android 14 and newer:** a user initiated data transfer job (`ModelDownloadJobService`, permission `RUN_USER_INITIATED_JOBS`). No foreground service type is involved.
* **Android 11 to 13:** `ModelDownloadService`, foreground service type `dataSync` (`FOREGROUND_SERVICE_DATA_SYNC` was already declared). Declaration wording: "downloads a speech model file the user chose to download, with a progress notification and a Cancel action". It never starts on its own; only a tap on Download starts it, and it stops when the download ends.
* No new data leaves the phone and PRIVACY.md is unchanged. No `WAKE_LOCK` use was added (the permission was already present through WorkManager).

## Note 2026-11-08: meetings (ADR-011 M2)

A meeting (Meeting screen, Start, then End) is a third way to reach `RecordingService` as a **microphone** service, and the only one that can run for hours. The declared types do not change (`microphone` and `dataSync`), and the permission list is unchanged, so no new Play permission is needed. What changes is what the microphone declaration must say, because the current text promises that recording "stops when the user taps Stop" and that the notification shows "Stop & Transcribe".

* **What the code does:** a meeting starts only from the visible Meeting screen (the controller refuses when no screen is on show). The service is started with plain `startService` (never `startForegroundService`, whose promise to call `startForeground` would crash a service that ends itself) and only after the microphone is open, so a failed start never creates a service. It promotes as `microphone` in `onCreate`, and if Android refuses that the meeting is stopped with its audio kept and the service ends. It stays `microphone`: it never switches to `dataSync` after End, because nothing is uploaded or transcribed when a meeting ends. It holds an optional partial wake lock only when an internal flag is on (off until the owner's device check DM1). It ends at End, after 4 hours of recorded audio (a pause does not count), after a 2 hour pause measured on the wall clock (a paused meeting keeps the service and notification but records nothing), when Android calls `onTimeout` (the audio is kept), or when the service is destroyed (the audio is kept).
* **Microphone declaration, new wording** (replaces the draft above in section 2): "The user starts dictation by tapping the floating mic in another app or Record in BabbleScribe, or starts a meeting recording by opening the Meeting screen in BabbleScribe and tapping Start. Recording continues while the user is in another app or has left BabbleScribe; the notification shows a timer with Pause and either Stop & Transcribe (dictation) or End (a meeting). A dictation stops when the user taps Stop. A meeting stops when the user taps End, after 4 hours of recording, or after a 2 hour pause. If interrupted, the audio captured so far is kept, and for a meeting the user is offered Continue recording or Finish. Meeting audio stays on the phone. Dictation audio goes only to the speech service the user chose. A server the user paired with the optional recording library also receives kept recordings."
* **Data sync declaration:** unchanged. A meeting does not use it.
* **Review video:** add a third clip: Meeting screen, Start, switch to another app, pull down the notification (timer, Pause, End), End, see "Meeting saved".

**Update owed with ADR-011 M6 (2026-11-13):** "Meeting audio stays on the phone" and "Data sync declaration: unchanged" above stop being true in the release that ships M6, because audio can then leave the phone after End and a meeting then uses `dataSync` (`MeetingPassService`). The exact replacement Microphone and Data sync texts, and the video additions, are in ADR-011 section 6 ("Console texts"). Use them in that release.

## Amendment 2026-11-25: share audio in (ADR-015)

Transcribing a file that the user shares to the app (design `docs/designs/share-audio-in.md`, [ADR-0015](0015-share-audio-in.md)) runs as `ShareImportService`, a foreground service of type `dataSync`. This is one more use of the same declared type, so the permission list does not change.

* **`dataSync` now also covers shared file transcription.** Add this to the Data sync declaration text when the feature is switched on in a release: "transcribes an audio file the user shared to the app, in the background with a progress notification and a Cancel action. It starts only after the user taps Start on the share sheet and stops when the file is done."
* **`mediaProcessing` is still not used.** It exists only from Android 15, and the earlier decision to reject it for now stands.
* On Android 15 and later `dataSync` has a 6 hour daily budget shared with the other services. When Android calls `onTimeout`, the runner stops after the current piece and the job shows "Tap to continue".
* The Data safety answers need the owner's review for audio files the user shares. The owner steps go into `docs/RELEASING.md` and `docs/play-meeting-declarations.md` in the release PR.

## Review Date
After the closed test's first review result, or 2027-01-31, whichever comes first. Re check `dataSync` status with each new Android release.

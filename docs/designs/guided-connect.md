# Guided connection setup

*   **Author:** Sudhan30
*   **Status:** Approved (owner, 2026-11-24)
*   **Date:** 2026-11-24
*   **Brief:** a brief kept outside the repo (owner answers Q1 to Q10 recorded there)

--------------------------------------------------------------------------------

## Overview

When someone adds a cloud connection today, BabbleScribe shows an editor with a name, an address and an empty key field, and expects the user to leave the app, find the provider's key page in a browser, create a key, copy it and come back. This design adds the missing steps inside the app: a "Get a key from {Provider}" button that opens the provider's key page in a browser panel over the app, a "Paste key" button that fills the key and checks it with the provider, a text menu action that sends a selected key straight to the app without the clipboard, and, for OpenRouter only, a "Sign in with OpenRouter" button that creates the key and returns it to the app with no copying.

It ships in two phases. Phase 1 covers every cloud provider and needs no website change. Phase 2 adds OpenRouter sign in, which returns through `https://babblescribe.com` and therefore changes what the privacy policy says about the website.

## The Problem

People who already pay for a provider (OpenRouter, Groq, OpenAI, ElevenLabs, Sarvam, Together, Deepgram, Gemini, Anthropic) still find the setup step hard: they must know where each provider keeps its API keys, switch to a separate browser app, copy a long secret, return, paste it, and then guess whether it worked. Today that last step is worse than it looks:

*   **A wrong OpenRouter key still says "Connected".** The editor's Test reads the model list, and OpenRouter's model list is public, so it succeeds with any key.
*   **ElevenLabs and Sarvam cannot be checked at all.** Their model lists are built into the app, so the editor hides Test and makes no request; a wrong key shows up only when the first dictation fails.
*   **The editor forgets everything if Android closes the app** while the user is away in the browser: its fields live only in memory.
*   **Restored connections arrive without keys** (backups never carry keys), and nothing guides the user to re-enter them.

The owner's bar for "easy" is that the user never goes to a separate browser app: everything happens in BabbleScribe or in a browser panel over it.

## Goals

*   **G1. Get a key without leaving the app.** Every cloud preset has a known key page; "Get a key from {Provider}" opens it in a browser panel (a Custom Tab) in the app's colours, and closing the panel returns to the editor with what the user had typed still there.
*   **G2. One tap paste with an honest result.** "Paste key" reads the clipboard only when tapped, cleans up spaces and line breaks, checks that the text looks like that provider's key, and then checks the key with the provider and says one of: Works, Key rejected, Could not check. Every cloud provider has a real check, including new ones for OpenRouter (an authenticated call, not the public model list), ElevenLabs and Sarvam.
*   **G3. No clipboard when the user prefers.** Selecting the key on the provider's page and choosing "Use as connection key" from the text menu fills the editor directly. It only fills; the user still taps Save.
*   **G4. Clean clipboard.** After a successful save, the clipboard is cleared if it still holds that exact key.
*   **G5. Restores are guided too.** The same buttons appear for any connection that has no stored key, whether new or restored.
*   **G6. Sign in with OpenRouter (Phase 2).** One button creates an OpenRouter key through OpenRouter's own sign in page and returns it to the editor, filled but not saved. If Android closes the app during sign in, the editor says "Sign in again"; nothing secret is written to disk.
*   **G7. Every failure falls back to Paste.** There is no remote switch, so any problem (no browser panel available, sign in cancelled, a link that does not return to the app, a provider that does not answer) leaves the user able to paste a key by hand.

## Non-Goals

*   **No in-app web page (WebView).** Google sign in is blocked inside them, password managers and passkeys mostly fail, and the app could read what is typed. The browser panel is the only way pages open.
*   **No cost or spending information** added to these screens, and no suggested spending limits. Existing preset notes and plain billing errors ("no credit left") stay as they are.
*   **No sign in for other providers.** Only OpenRouter offers a way for an app to create a key for the user; every other provider uses Get a key and Paste.
*   **No key revocation.** Deleting a connection removes the key from this phone only; the design says so plainly rather than revoking it at the provider.
*   **No change to how keys are stored.** Keys keep their existing encrypted slot per connection; the stored connection format does not change; no key ever goes into a backup.
*   **No localhost return path.** A small server on the phone was rejected (Android may freeze the app while the browser panel is in front, the port can be taken, and the play build's no plain HTTP rule).
*   **No automatic speech sample.** The paid speech sample test still needs the user's explicit tap and consent.
*   **No changes to flows or consent screens.** All four ways of adding a connection already open the same editor; that editor is the only integration point.

## Open Questions

*   **Q-A. What "Get a key" does on a phone with no browser panel support. Decided 2026-11-24:** hide the button on those phones, so they see only Paste key. This adds one manifest `<queries>` entry for the browser panel service (`android.support.customtabs.action.CustomTabsService`) so the app can check, and replaces the owner's earlier Copy link choice. The entry lists only browsers that offer the panel; it is not a permission and reveals no other apps.
*   **Q-B. What happens under On this phone only. Decided 2026-11-24:** pause the app's own requests, with a note. Paste key fills the key but skips the check and says "Not checked: On this phone only is on". Sign in with OpenRouter is greyed out with the same note. Get a key still opens the browser panel, because the browser makes that request, not BabbleScribe. The privacy promise stays as written.
*   **Q-C. OpenRouter's callback rules** (which https domains are accepted, whether a query string on the callback survives, the error shape of the key exchange) and **whether a redirect inside a Custom Tab hands off to a verified App Link** on Chrome, Samsung Internet and Firefox: checked in a device and documentation spike before Phase 2 code.
*   **Q-D. Each provider's key page address and key check endpoint** (Deepgram's model list key requirement, a Sarvam signed in check, OpenAI restricted keys on the model list): verified with a date in the first Phase 1 PR.

## Technical Plan

### Where it plugs in

All four ways of adding a connection (Providers screen, speech flow, polishing flow, speaker flow) open the same `ConnectionEditor` in `ProvidersScreen.kt`. The design changes that editor and adds small helpers around it. Nothing changes in the stored connection format, the key slot (`SecureKeyStorage` `profile_<id>`), the flows or the consent sheets.

```
 ConnectionEditor (one per provider preset that has a key page)
 ┌───────────────────────────────────────────────────────────────┐
 │ [Get a key from Groq]      -> BrowserPanel (Custom Tab)        │
 │                                 │ user copies key  ─────┐      │
 │                                 │ or selects key ──┐    │      │
 │                                 ▼                  │    │      │
 │                     KeyFromTextMenuActivity        │    │      │
 │                     (PROCESS_TEXT, on only while   │    │      │
 │                      a session is open)            │    │      │
 │                                 │                  │    │      │
 │                                 ▼                  │    ▼      │
 │                          GuidedKeyInbox  <──── [Paste key]      │
 │                         (memory only)                          │
 │                                 │                              │
 │                                 ▼                              │
 │      KeyCleaner -> KeyShape -> KeyCheck -> Works / Key rejected │
 │                                           / Could not check     │
 │                                           / Not checked (phone) │
 │ [Save connection] -> Connections.save -> clear our clipboard    │
 └───────────────────────────────────────────────────────────────┘
 Phase 2 (OpenRouter only):
 [Sign in with OpenRouter] -> panel: openrouter.ai/auth (PKCE)
     -> redirect https://babblescribe.com/connect/openrouter?code=..&s=..
     -> App Link opens ConnectReturnActivity -> exchange code -> GuidedKeyInbox
```

### 1. Key page, key shape and key check per preset

`ConnectionPreset` (in `Connections.kt`) gains three optional fields. Presets without them (Ollama, local Whisper, custom, paired server) keep today's editor exactly.

*   `keyPage`: the provider's API key page, opened by Get a key.
*   `keyShape`: a loose pattern for that provider's keys (for example OpenRouter `sk-or-v1-`, Groq `gsk_`, Anthropic `sk-ant-`, Gemini `AIza`). It only warns ("This does not look like a Groq key") and never blocks, so a provider changing its format cannot lock anyone out. A key that matches a *different* preset's shape gets a sharper warning ("This looks like an OpenRouter key").
*   Rules for key pages: every cloud preset's `keyPage` is https on that provider's own domain; local and custom presets have none; the address is never built from what the user typed; links never pass through babblescribe.com (that would tell the owner's server which provider each person sets up). Preset titles stay frozen, because restores look presets up by title. Each page gets a "Verified on" date, and a link check script in the style of `scripts/check_model_pins.py` catches pages that move.
*   `keyCheck`: how to ask the provider whether the key works, as data: method, path relative to the base URL, how the key is sent, and which answers mean Works or Key rejected.

The starting table, to be verified with a date in the first PR (Q-D):

| Preset | Key check request | Works | Key rejected |
|---|---|---|---|
| OpenRouter | `GET /key` (authenticated; the public model list is not used) | 200 | 401 |
| Groq, Together | `GET /models` | 200 | 401 |
| OpenAI, OpenAI Responses | `GET /models` | 200 | 401 (a 403 from a restricted key is Could not check, not rejected) |
| Anthropic | `GET /models` with `x-api-key` | 200 | 401 |
| Google Gemini | `GET /models` with `x-goog-api-key` | 200 | 400 or 403 naming the key |
| ElevenLabs | `GET /user` with `xi-api-key` | 200, or 401 that says a permission is missing (the key is real but limited) | 401 for an unknown key |
| Deepgram | `GET /projects` with `Token` auth | 200 | 401 or 403 |
| Sarvam | to be found in Q-D: a request that is free and needs a valid key | 2xx | 401 or 403 |

Anything else (timeout, offline, 5xx, a 429, an answer the table does not cover) is **Could not check**, with the provider's own message when it gives one. Could not check never blocks Save.

New file `KeyCheck.kt` runs the check through the existing HTTP client and `ProviderFailures` so errors read the same as in dictation. It returns `Works`, `Rejected(message)`, `CouldNotCheck(message)` or `NotCheckedPhoneOnly`. It reads `PhoneOnly.isOn()` first and returns `NotCheckedPhoneOnly` without making a request.

The editor's existing **Test connection** button uses `KeyCheck` for any preset that has one, which fixes the false "Connected" for a wrong OpenRouter key and adds a test for ElevenLabs and Sarvam. Custom connections keep today's model list test.

### 2. Get a key: the browser panel

New file `BrowserPanel.kt` wraps `androidx.browser` (new dependency, Apache 2.0, not a Google Play services module, so both flavours may use it; the flavour classpath check is updated to expect it).

*   `BrowserPanel.available(context)` asks Android for a browser that offers the panel, using `CustomTabsClient.getPackageName`. This needs one manifest `<queries>` entry for the action `android.support.customtabs.action.CustomTabsService` (decided in Q-A). If it returns nothing, the editor hides Get a key.
*   `BrowserPanel.open(activity, url)` opens the page in the panel with the app's toolbar colour and remembers which browser package it used, in a `GuidedSession` held in memory: editor id, preset, browser package, time opened.
*   The panel runs in the app's own task, so closing it returns to the editor.

### 3. The editor keeps what was typed

Today the editor's fields and the "which editor is open" state live in `remember`, so they vanish if Android closes the app while the panel is open.

*   The editor's name, address, Allow private HTTP, Keyless server and Advanced fields move to `rememberSaveable`.
*   Each of the four hosts saves which editor is open (connection id or preset title) with `rememberSaveable`.
*   **The key is never put in saved state**, because Android may write saved state outside the app's encrypted storage. If the app was closed while the panel was open, the editor comes back with every field but the key, and says "Paste your key again".

### 4. Paste key

A **Paste key** button sits next to the key field.

1.  Reads the clipboard only on tap (Android shows its own "pasted" notice).
2.  `KeyCleaner` removes spaces, line breaks, surrounding quotes and a leading `Bearer `.
3.  Fills the masked field and shows a short masked preview (for example `sk-or-…a1f3`) so the user can see what landed.
4.  Runs `KeyCheck` automatically only when the text matches the preset's `keyShape` (or the preset has none) and the address still points at the preset's own provider. Otherwise it fills, warns, and offers **Check anyway**, so a stray transcript or password on the clipboard is never sent to a provider without a second tap.
5.  Remembers the clipboard item's timestamp (`ClipDescription.getTimestamp`), for the clean up in step 6.

### 5. Use as connection key (text menu)

New activity `KeyFromTextMenuActivity` with a `PROCESS_TEXT` filter and the label "Use as connection key".

*   **It is turned off in the manifest** (`android:enabled="false"`), so it does not sit in every app's text menu. `BrowserPanel.open` turns it on with `setComponentEnabledSetting`; it is turned off again on Save, on closing the editor, after 15 minutes, and at every app start.
*   It accepts text only when a `GuidedSession` is open in memory and, when Android names the caller, only from the browser package the panel used. Otherwise it closes and shows "Open a connection in BabbleScribe first".
*   It never returns replacement text, so the page is not changed.
*   On success it puts the key in `GuidedKeyInbox` (an in-memory flow; never written to disk) and brings the app forward with `FLAG_ACTIVITY_CLEAR_TOP | FLAG_ACTIVITY_SINGLE_TOP`, which also closes the panel. The editor takes the key from the inbox and runs the same clean, shape and check steps as Paste.
*   It only fills; the user still taps Save.

Why the guards matter: this activity has to be exported, so any app could send it text. A key planted by another app would send the user's dictation to someone else's account. The 15 minute window, the browser package check and the need to tap Save together close that path. This activity is reviewed by `@security-auditor`.

### 6. Clean clipboard and guided restores

*   After a successful Save, if the key came from Paste and the clipboard still holds the same item (same timestamp, read from `getPrimaryClipDescription`, which shows no notice), the app calls `clearPrimaryClip()`. The app never puts a key on the clipboard.
*   The Get a key and Paste key buttons show for any connection whose stored key is empty and whose preset has a key page. That covers new connections and connections restored from a backup (`RoutingBackup` adds them with `Connections.addWithoutKeys`).
*   Deleting a connection keeps its existing text and adds one line: "The key still works at {Provider} until you delete it there."

### 7. On this phone only

Decided in Q-B:

*   Get a key still opens the panel.
*   Paste key and Use as connection key fill the field, and `KeyCheck` returns `NotCheckedPhoneOnly`, shown as "Not checked: On this phone only is on".
*   Sign in with OpenRouter is greyed out with the same note.

No new network path exists while the switch is on.

### 8. Phase 2: Sign in with OpenRouter

OpenRouter lets an app create a key for the user with PKCE.

**Return path, in order of preference:** where the browser supports Chrome's Auth Tab (`AuthTabIntent`, androidx.browser 1.9 or later), the result comes back to the launching activity directly, with no exported handler. Elsewhere the App Link below is used. Q-C checks whether an https callback in Auth Tab also needs the domain to be verified.

**When the button shows:** on Android 12 and later the app asks `DomainVerificationManager` whether babblescribe.com is verified for it. Self built, debug and spike builds never verify, so they show Paste only. On Android 11 there is no way to ask, so the button shows and the fallback page below covers a failed return.

1.  `OpenRouterSignIn.kt` makes a random code verifier, held in memory only. It sends no session value, because OpenRouter drops the query string of `callback_url`; PKCE binds the code to this app. It opens `https://openrouter.ai/auth?callback_url=https://babblescribe.com/connect/openrouter&code_challenge=<S256 of verifier>&code_challenge_method=S256` in the panel.
2.  The user signs in on OpenRouter's page; OpenRouter redirects to the callback with `code`.
3.  An App Link (`autoVerify`) for `https://babblescribe.com/connect/openrouter` opens new activity `ConnectReturnActivity`. It checks that `s` matches the session in memory, then POSTs `code` and the verifier to `https://openrouter.ai/api/v1/auth/keys` and receives the key.
4.  The key goes to `GuidedKeyInbox` and the editor fills it, runs `KeyCheck`, and waits for Save.

Failure cases:

*   **App closed during sign in:** the verifier is gone. `ConnectReturnActivity` opens the app and the editor says "Sign in again". Nothing secret was written to disk.
*   **The link does not open the app:** for example the browser does not hand the redirect to an App Link, which Q-C checks on Chrome, Samsung Internet and Firefox. Then babblescribe.com serves a static page at `/connect/openrouter` that says "Go back to BabbleScribe and tap Sign in again, or paste a key". The page runs no script, sets `Cache-Control: no-store`, and sends the code nowhere. The Worker does not log query strings. The code is useless without the verifier on the phone.

Website changes (`scripts/build_site.py`):

*Note 2026-12-30: the website is now maintained separately, so the site files named here are no longer in this repository.*

*   `/.well-known/assetlinks.json` with the release signing certificate fingerprint (SHA-256 starting 69:F9:A8:5E). Play App Signing uses the same release key (owner answer Q3), so one fingerprint covers GitHub and Play installs;
*   the `/connect/openrouter` fallback page.

`PRIVACY.md` and the site privacy page add that babblescribe.com may receive this one-time code if the app does not open, and that the code cannot be used without the phone.

### 9. Manifest and checks

*   **`AndroidManifest.xml`:**
    *   the `<queries>` entry;
    *   `KeyFromTextMenuActivity` (exported, disabled by default);
    *   in Phase 2, `ConnectReturnActivity` (exported, App Link).
*   **Checks:** `play/manifest-allowlist.json` gains the new exported activities, and `scripts/check_play_manifest.py` is updated if it checks `<queries>`.
*   **Strings:** every new string lands in `values/` and the eight locales.
*   **Accessibility notice:** no change, because the floating mic does not change.
*   **Diagnostics:** setup failures are kept on the phone as short codes with no key or address (`PANEL_UNAVAILABLE`, `SIGN_IN_CANCELLED`, `EXCHANGE_HTTP_nnn`, `KEY_CHECK_REJECTED`; `SIGN_IN_SESSION_MISMATCH` is no longer recorded) and included in the existing diagnostics export, with matching `PRIVACY.md` text.

## Alternatives Considered

### A. An in-app web page (WebView) instead of the browser panel
Google sign in is blocked inside WebViews, password managers and passkeys mostly fail there, and the app could read everything the user types, including their provider password. **Rejected by author:** the browser panel keeps the user's existing sign ins and keeps the app out of the page.

### B. A small server on the phone (localhost) to receive the OpenRouter return
Android may freeze the app while the panel is in front, so the server may not answer. Another app can hold the port. The play build forbids plain HTTP. OpenRouter's consent screen would show "localhost", which looks like phishing. **Rejected by author:** five of seven brainstorm reviewers recommended dropping it, and RFC 8252 favours claimed https links on Android.

### C. Copy link fallback on phones with no browser panel
Show the key page address with a Copy button, so the user can open it in any browser. This was the owner's first answer and needs no manifest change. **Rejected by author (2026-11-24):** hiding Get a key on those phones is simpler, and Paste still works. The cost is one manifest `<queries>` entry for the browser panel service.

### D. Open the page anyway and let Android pick the full browser app
`CustomTabsIntent` does this by default when no panel exists. **Rejected by author:** it breaks the owner's rule that the user never goes to a separate browser app.

### E. Keep the OpenRouter sign in secret on disk so sign in survives the app being closed
Write a short-lived pending record with the PKCE verifier in a new encrypted key slot, deleted on use or after about 10 minutes. **Rejected by author (Q5):** nothing secret is written to disk during setup; if Android closes the app mid sign in, the editor says "Sign in again". This also avoids adding a key slot next to the frozen key storage rules.

### F. Read the clipboard automatically when the user returns from the panel
**Rejected by author:** Android 10 and later block background clipboard reads, and Android 12 and later show a notice on every read. Reading only on a Paste tap is honest and works everywhere.

### G. Allow the key check and sign in under On this phone only
**Rejected by author (Q-B):** the switch promises that the app makes no requests of its own. An exception for one tapped button would weaken that promise.

### H. Route key page links through babblescribe.com so moved pages can be fixed without an app update
**Rejected by author:** the owner's server would learn which provider each person sets up. A link check script and a fallback to the provider's home page handle moved pages instead.

### I. Keep using the model list as the key check
It needs no new code. **Rejected by author:** OpenRouter's model list is public, so any key "works", and ElevenLabs and Sarvam have no list at all.

### J. Use the paid speech sample as the key check
**Rejected by author:** it needs the user's explicit consent, can cost money, and writes a usage row.

### K. Leave "Use as connection key" in the text menu all the time
**Rejected by author:** it would clutter the text menu in every app on the phone, and it would let any app plant a key at any time. Turning it on only for 15 minutes after Get a key, from the panel's browser only, closes both problems.

### L. A private (ephemeral) browser panel
It would leave nothing behind in the browser. **Rejected by author:** it drops the user's existing provider sign ins, which defeats the point of using the panel.

### M. Revoke the key at the provider when the connection is deleted
**Rejected by author:** most providers offer no revoke call for a key the app holds, and doing it for one provider only would be inconsistent. The editor says plainly that the key keeps working until it is deleted at the provider.

### N. Sign in for every provider, not only OpenRouter
**Not possible today:** only OpenRouter offers a way for an app to create a key for the user. The other providers use Get a key and Paste.

### O. A remote on and off switch for the new setup
**Rejected by author:** BabbleScribe has no server of its own for app settings, and every failure already falls back to Paste.

## Detailed Implementation Plan

Rules for every PR:

*   **Process:** Sonnet coders write the code from this plan and Opus reviews. One PR at a time against `main`, with the full gate from `AGENTS.md` and CI green before merge.
*   **Strings:** every new string goes in `values/` and the eight locales (es, fr, it, ja, pt-rBR, ru, tr, zh-rCN), with real wording in each language.
*   **Notes:** user facing changelog lines go to `changelog-pending.md`, not `CHANGELOG.md`.
*   **Security:** `@security-auditor` reviews PR 3, PR 5 and PR 6 before merge.

Phase 1 is PRs 1 to 4 and needs no website change. Phase 2 is PRs 5 and 6 and waits for the Q-C spike.

### PR 0: docs (this design and its ADRs)

| File | Change and reason |
|---|---|
| `docs/designs/guided-connect.md` | New. This document, Status Proposed, approved by the owner in its PR before any code. |
| [`docs/adr/0013-opening-web-pages.md`](../adr/0013-opening-web-pages.md) | New ADR. Pages open only in the browser panel, never a WebView. Allows exactly one `<queries>` entry, for the browser panel service (Q-A). States that `PolicyLinks.kt` moves to the same entry point. |
| [`docs/adr/0014-openrouter-sign-in.md`](../adr/0014-openrouter-sign-in.md) | New ADR. Covers the PKCE flow, Auth Tab first then App Link, the verifier kept in memory only (Q5), the babblescribe.com fallback page, and the localhost path rejected. |
| `docs/adr/0004-connections-and-polishing-flow.md` | Dated amendment to section 4. Presets gain `keyPage`, `keyShape` and `keyCheck`; preset titles are frozen identifiers. |
| `docs/designs/SITEMAP.md` | Registers the design if the file exists. |

### PR 1: key checks and key pages (no visible editor change except Test)

| File | Change and reason |
|---|---|
| `app/src/main/kotlin/dev/sudharsana/babbleflow/Connections.kt` | Add `keyPage: String = ""`, `keyShape: Regex? = null` and `keyCheck: KeyCheckSpec? = null` to `ConnectionPreset`, and fill them for the ten cloud presets. Titles do not change. Each URL carries a `// Verified 2026-mm-dd` comment (Q-D). |
| `app/src/main/kotlin/dev/sudharsana/babbleflow/KeyCheck.kt` | New. `KeyCheckSpec` (method, path, auth style, Works codes, Rejected codes, the ElevenLabs "missing permission" rule) and `suspend fun checkKey(connection, key): KeyCheckResult`, with results `Works`, `Rejected(msg)`, `CouldNotCheck(msg)` and `NotCheckedPhoneOnly`. Uses the shared HTTP client and `ProviderFailures` for messages, and returns `NotCheckedPhoneOnly` before any request when `PhoneOnly.isOn()` is true. |
| `app/src/main/kotlin/dev/sudharsana/babbleflow/KeyCleaner.kt` | New. A pure function that trims, removes internal whitespace and line breaks, strips surrounding quotes and a leading `Bearer `. Also `maskedPreview(key)` (first 6 characters + `…` + last 4, never more than 10 shown) and `shapeVerdict(preset, key)`, which returns Matches, Unknown or LooksLike(otherPreset). |
| `app/src/main/kotlin/dev/sudharsana/babbleflow/ProvidersScreen.kt` | `runTest()` calls `checkKey` when the preset has a `keyCheck`, and keeps the model list test for custom connections. `hasModelList` no longer hides Test for ElevenLabs and Sarvam once they have a check. Delete dialog adds the line "The key still works at {Provider} until you delete it there." |
| `app/src/main/kotlin/dev/sudharsana/babbleflow/BalanceClient.kt` | No behaviour change. Its OpenRouter `/key` call is the model for the new check; the shared request builder is reused if one exists, so the two do not drift. |
| `app/src/main/res/values*/strings.xml` | The result lines (Works, Key rejected, Could not check, Not checked: On this phone only is on), the shape warnings and the delete line. |
| `app/src/test/kotlin/dev/sudharsana/babbleflow/KeyCheckTest.kt` | New. A fake HTTP server per preset covers 200, 401, 403, 429, 5xx, timeout and the ElevenLabs permission case. A wrong OpenRouter key is Rejected, not Works. No request is made when On this phone only is on. |
| `app/src/test/kotlin/dev/sudharsana/babbleflow/KeyCleanerTest.kt` | New. Covers cleaning, the masked preview never exposing the middle, and shape verdicts, including "looks like an OpenRouter key" in the Groq editor. |
| `app/src/test/kotlin/dev/sudharsana/babbleflow/ConnectionPresetKeyPagesTest.kt` | New. Every cloud preset has an https `keyPage` on its own provider's domain; local and custom presets have none; no `keyPage` points at babblescribe.com; preset titles equal a frozen list. |
| `scripts/check_key_pages.py` and `scripts/tests/test_check_key_pages.py` | New. A manual link check in the style of `scripts/check_model_pins.py`, run before releases, that reports pages that moved. Not part of CI, because it needs the network. |

### PR 2: browser panel, Get a key, Paste key, saved editor state, clipboard clean up

| File | Change and reason |
|---|---|
| `app/build.gradle.kts` | Add `androidx.browser:browser` at a pinned release of 1.9 or later (Auth Tab, used in PR 5). |
| `scripts/check_flavor_classpath.py` and its test | Expect `androidx.browser` in both flavours. |
| `app/src/main/AndroidManifest.xml` | Add `<queries><intent><action android:name="android.support.customtabs.action.CustomTabsService"/></intent></queries>`. |
| `scripts/check_play_manifest.py`, `play/manifest-allowlist.json` and its test | Allow exactly that one `<queries>` intent and fail on any other. |
| `app/src/main/kotlin/dev/sudharsana/babbleflow/BrowserPanel.kt` | New. `available(context)`, and `open(activity, url, preset, editorId)`, which uses the app's toolbar colour and is not private, so existing sign ins stay. `GuidedSession` is held in a process-wide object (memory only): editor id, preset title, browser package, time opened. |
| `app/src/main/kotlin/dev/sudharsana/babbleflow/PolicyLinks.kt` and `PolicyLinksTest.kt` | Open policy pages through `BrowserPanel` when available, matching ADR 0013. Behaviour on phones without the panel stays as today. |
| `app/src/main/kotlin/dev/sudharsana/babbleflow/ProvidersScreen.kt` (`ConnectionEditor`) | Name, address, the two switches and Advanced move to `rememberSaveable`; the key stays in `remember`. Add **Get a key from {Provider}**, shown when `preset.keyPage` is set, `BrowserPanel.available` is true and the stored key is empty or the field is being edited. Add **Paste key** next to the key field, which reads the clipboard on tap, then runs `KeyCleaner`, the masked preview and the shape verdict, auto check only on a match with the address on the preset's own origin, and otherwise offers **Check anyway**. Remember the clip timestamp. After Save, clear the clipboard if the clip timestamp is unchanged. Show "Paste your key again" when the editor comes back after the app was closed with an empty key and a non-empty name. |
| `app/src/main/kotlin/dev/sudharsana/babbleflow/ProvidersScreen.kt`, `FlowScreen.kt`, `PolishFlowScreen.kt`, `SpeakerFlowScreen.kt` | Save which editor is open (connection id or preset title) with `rememberSaveable`, so the editor reopens after the app is closed. |
| `app/src/main/kotlin/dev/sudharsana/babbleflow/SensitiveClip.kt` and `SensitiveClipTest.kt` | Add `clearIfUnchanged(context, timestamp)`, which reads only `getPrimaryClipDescription` (no Android notice) and calls `clearPrimaryClip()`. |
| `app/src/main/res/values*/strings.xml` | Get a key from {Provider}, Paste key, Check anyway, Paste your key again, and the preview and warning lines. |
| `app/src/test/kotlin/dev/sudharsana/babbleflow/GuidedConnectEditorTest.kt` | New, Robolectric Compose. Get a key is hidden with no panel and for custom presets. Paste fills, masks and checks. A non-matching paste makes no request until Check anyway. Fields survive recreation and the key does not. Restored connections with no key show the buttons. Under On this phone only, Paste shows Not checked and makes no request. |
| `app/src/test/kotlin/dev/sudharsana/babbleflow/BrowserPanelTest.kt` | New. `available` is false with no resolver, and `open` records the session. |

### PR 3: Use as connection key (text menu)

| File | Change and reason |
|---|---|
| `app/src/main/kotlin/dev/sudharsana/babbleflow/KeyFromTextMenuActivity.kt` | New, with no UI. It reads `EXTRA_PROCESS_TEXT` and accepts only when a `GuidedSession` exists that is under 15 minutes old and, when `callingPackage` is non-null, the caller equals the session's browser package. It caps length at 512 characters, puts the text in `GuidedKeyInbox`, sets no result text, starts `MainActivity` with `CLEAR_TOP or SINGLE_TOP`, and finishes. On refusal it shows a short notice and finishes. It never logs the text. |
| `app/src/main/kotlin/dev/sudharsana/babbleflow/GuidedKeyInbox.kt` | New. A process-wide `MutableStateFlow<String?>` that the editor takes from once and then clears. Never persisted. |
| `app/src/main/kotlin/dev/sudharsana/babbleflow/BrowserPanel.kt` | `open` enables the activity with `setComponentEnabledSetting(..., DONT_KILL_APP)`. New `endSession()` disables it, and is called on Save, on closing the editor, by a 15 minute timer, and from app start. |
| `app/src/main/kotlin/dev/sudharsana/babbleflow/BabbleFlowApp.kt` | Call `BrowserPanel.endSession()` at start, so a crash cannot leave the menu item on. |
| `app/src/main/AndroidManifest.xml` | Declare the activity as `exported="true"`, `enabled="false"`, with a dialog-less translucent theme, a `PROCESS_TEXT` filter for `text/plain`, and the label "Use as connection key". |
| `play/manifest-allowlist.json` | Add the activity to `exported_components`. |
| `app/src/main/res/values*/strings.xml` | The label and the refusal notice. |
| `app/src/test/kotlin/dev/sudharsana/babbleflow/KeyFromTextMenuSecurityTest.kt` | New, modelled on `AddToDictionarySecurityTest.kt`. Refuses with no session, an expired session, the wrong caller, or overlong text. Accepts from the right caller. Never sets result text. The component starts disabled and `endSession` disables it. Each guard gets a mutation check. |

### PR 4: Phase 1 docs and privacy

| File | Change and reason |
|---|---|
| `PRIVACY.md` and `docs/privacy.html` (via `scripts/render_privacy.py`) | State the following: Paste reads the clipboard only when tapped; the key check sends the key only to that provider; the app clears the clipboard after Save if it still holds the pasted key; nothing is checked while On this phone only is on; the text menu item exists only for 15 minutes after Get a key. Add the diagnostics codes. |
| `app/src/main/kotlin/dev/sudharsana/babbleflow/Diagnostics.kt` and `DiagnosticsTest.kt` | Add `PANEL_UNAVAILABLE` and `KEY_CHECK_REJECTED`, with no key or address. |
| `docs/PROVIDERS.md` | Per provider: key page, key check and verified date. |
| `AGENTS.md` | One invariant line: the only manifest `<queries>` entry is the browser panel service, and keys never go into saved state, the clipboard or logs. |

### PR 5: Sign in with OpenRouter (Phase 2, after the Q-C spike)

| File | Change and reason |
|---|---|
| `app/src/main/kotlin/dev/sudharsana/babbleflow/OpenRouterSignIn.kt` | New. Makes the verifier (32 random bytes, base64url), and the S256 challenge, all in memory. Builds the auth URL, launches with `AuthTabIntent` when supported and otherwise with the browser panel, and exchanges `code` with `POST /api/v1/auth/keys`. Refuses under On this phone only. |
| `app/src/main/kotlin/dev/sudharsana/babbleflow/ConnectReturnActivity.kt` | New. Handles the App Link: matches `s` to the in-memory session, runs the exchange, puts the key in `GuidedKeyInbox`, and opens `MainActivity`. With no session it opens the editor with "Sign in again". Never logs the code. |
| `app/src/main/AndroidManifest.xml` | Declare `ConnectReturnActivity`, exported, with an `autoVerify` https filter for `babblescribe.com`, path `/connect/openrouter`. |
| `play/manifest-allowlist.json` | Add the activity. |
| `app/src/main/kotlin/dev/sudharsana/babbleflow/ProvidersScreen.kt` | Add a **Sign in with OpenRouter** button for the OpenRouter preset. It shows only when `DomainVerificationManager` reports the domain verified (Android 12 and later), and always on Android 11. It is greyed out with a note under On this phone only. |
| `app/src/main/kotlin/dev/sudharsana/babbleflow/Diagnostics.kt` | Add `SIGN_IN_CANCELLED`, `SIGN_IN_SESSION_MISMATCH` and `EXCHANGE_HTTP_nnn`. |
| `app/src/main/res/values*/strings.xml` | Sign in with OpenRouter, Sign in again, and the paused note. |
| `app/src/test/kotlin/dev/sudharsana/babbleflow/OpenRouterSignInTest.kt` | New. The challenge matches the verifier. The exchange body is right. A wrong or missing session is refused. A return after process death shows Sign in again. No request is made under On this phone only. The key is filled but not saved. |

### PR 6: website return page and asset links (Phase 2; ships before or with PR 5)

| File | Change and reason |
|---|---|
| `scripts/build_site.py` and `scripts/tests/test_build_site.py` | Serve `/.well-known/assetlinks.json` (package `dev.sudharsana.babblescribe`, fingerprint 69:F9:A8:5E…) with `application/json`. Serve `/connect/openrouter` as a script-free page with `Cache-Control: no-store` saying "Go back to BabbleScribe and tap Sign in again, or paste a key". The Worker never logs query strings. |
| `site/privacy.template.html`, `PRIVACY.md` and `docs/privacy.html` | Add that babblescribe.com may receive the one-time sign in code if the app does not open, and that the code cannot be used without the phone. |

### Verification

*   **Unit and Robolectric tests:** the tests listed above, plus the full gate on each PR.
*   **On the phone after PR 2 and PR 3:** run Get a key, Paste and the text menu for Groq and ElevenLabs on the owner's phone, with Chrome and with Samsung Internet. Check that the menu item disappears after Save. Then turn on On this phone only and repeat Paste.
*   **On the phone after PR 5:** run OpenRouter sign in end to end. Then force stop during sign in and confirm "Sign in again".
*   **Before each release:** run `/egm:egm-drift-report docs/designs`.

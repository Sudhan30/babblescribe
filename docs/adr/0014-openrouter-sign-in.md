# ADR-014: Sign in with OpenRouter

## Status
Accepted (2026-11-25, owner approved the design on 2026-11-24). The full design is [guided-connect.md](../designs/guided-connect.md). This ADR records the decisions of its section 8 and Alternatives B and E. **Phase 2 code waits on the Q-C spike** described in the design: OpenRouter's callback rules, and whether a redirect inside a Custom Tab hands off to a verified App Link on Chrome, Samsung Internet and Firefox. If the spike contradicts a decision below, this ADR is amended before code. Code is described by symbol, never by line number.

---

## Context

* OpenRouter is the only provider that lets an app create a key for the user (PKCE). The other providers use Get a key and Paste key.
* The return must reach the app without the user copying anything.
* Nothing secret may be written to disk during setup.
* The panel and its manifest entry are decided in [ADR-013](0013-opening-web-pages.md).

---

## Decision

### 1. The PKCE flow

1. `OpenRouterSignIn.kt` makes a random code verifier, held in memory only. It sends no session value: OpenRouter drops the query string of `callback_url`, so a value in it never came back. PKCE binds the code to this app, because a code minted for another challenge fails the exchange at OpenRouter.
2. It opens `https://openrouter.ai/auth` in the browser panel with `callback_url=https://babblescribe.com/connect/openrouter`, `code_challenge` (S256 of the verifier) and `code_challenge_method=S256`.
3. The user signs in on OpenRouter's page, which redirects to the callback with `code`.
4. The return path checks the address, that a sign in is waiting, and where the return came from, then POSTs `code` and the verifier to `https://openrouter.ai/api/v1/auth/keys` and receives the key.
5. The key goes to `GuidedKeyInbox`. The editor fills it, runs `KeyCheck` and waits for Save. Sign in never saves for the user.

### 2. Return path: Auth Tab first, then App Link

* Where the browser supports Chrome's Auth Tab (`AuthTabIntent`, androidx.browser 1.9 or later), the result returns to the launching activity directly, with no exported handler.
* A sign in started through Auth Tab records that. While it waits, a return from the App Link path is ignored and touches nothing, because other apps can fire the exported activity but cannot forge an Auth Tab result. `resumeInPanel` switches the sign in to the App Link path.
* A return with a blank or oversized code leaves the waiting sign in alone. If OpenRouter refuses a code with HTTP 400, 401 or 403, the same sign in is put back while it is under 15 minutes old and its editor session is still open, so the real return can finish.
* Elsewhere an App Link (`autoVerify`) for `https://babblescribe.com/connect/openrouter` opens `ConnectReturnActivity` (exported).
* Q-C checks whether an https callback in Auth Tab also needs the domain verified.
* On Android 12 and later the button shows only when `DomainVerificationManager` says babblescribe.com is verified for the app. Self built, debug and spike builds never verify, so they show Paste only. On Android 11 the button shows and the fallback page covers a failed return.

### 3. The verifier is kept in memory only (design Q5)

* No pending record, no new key slot, nothing on disk.
* If Android closes the app during sign in the verifier is gone. `ConnectReturnActivity` opens the app and the editor says "Sign in again".

### 4. The babblescribe.com fallback page

* If the browser does not hand the redirect to the app, babblescribe.com serves a static page at `/connect/openrouter` that says "Go back to BabbleScribe and tap Sign in again, or paste a key".
* The page runs no script, sets `Cache-Control: no-store` and sends the code nowhere. The Worker does not log query strings.
* The code is useless without the verifier on the phone.
* `/.well-known/assetlinks.json` carries the release signing certificate fingerprint (SHA-256 starting 69:F9:A8:5E). Play App Signing uses the same release key, so one fingerprint covers GitHub and Play installs.
* `PRIVACY.md` and the site privacy page say that babblescribe.com may receive this one time code if the app does not open, and that the code cannot be used without the phone.

### 5. Other rules

* Under On this phone only the button is greyed out with the note "Not checked: On this phone only is on" (design Q-B), because the app's own exchange request would break that promise.
* Every failure falls back to Paste key. Failures are kept on the phone as short codes with no key or address: `SIGN_IN_CANCELLED`, `EXCHANGE_HTTP_nnn` (`SIGN_IN_SESSION_MISMATCH` is no longer recorded; old counts still render).
* `ConnectReturnActivity` is added to `play/manifest-allowlist.json` and is reviewed by `@security-auditor`.

---

## Alternatives rejected

* **A localhost server for the return (Alternative B).** Android may freeze the app while the panel is in front, another app can hold the port, the play build forbids plain HTTP, and OpenRouter's consent screen would show "localhost", which looks like phishing. RFC 8252 favours claimed https links on Android.
* **Keep the verifier on disk (Alternative E).** An encrypted pending record would survive the app being closed, but it breaks the rule that nothing secret is written during setup and adds a key slot next to the frozen key storage rules.
* **Sign in for other providers (Alternative N).** Not possible today.

---

## Consequences

* Phase 2 changes what the privacy policy says about the website: babblescribe.com may receive a one time code.
* A closed app during sign in costs the user one more tap.
* Phase 1 ships without any of this and needs no website change.

## Evidence (2026-12-01)

Proven on the owner's OpenRouter account:

* OpenRouter strips the query string from `callback_url` and returns `<callback path>?code=<code>`.
* A code minted with a different S256 challenge, exchanged with an unrelated verifier, answers HTTP 403 "Invalid code or code_verifier".
* An auth request with no `code_challenge` is refused at Authorize: "This app must use PKCE: send code_challenge with code_challenge_method S256".

So a code an attacker mints cannot be exchanged with this app's verifier. The remaining risk is only an injected link using up the waiting sign in, which the rules above close.

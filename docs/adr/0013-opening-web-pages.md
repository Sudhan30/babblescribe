# ADR-013: Web pages open only in the browser panel

## Status
Accepted (2026-11-25, owner approved the design on 2026-11-24). The full design is [guided-connect.md](../designs/guided-connect.md). This ADR records the decisions of its section 2 and Open Question Q-A. Code is described by symbol, never by line number.

---

## Context

* Guided connection setup sends the user to a provider's key page. The owner's rule is that the user never goes to a separate browser app: everything happens in BabbleScribe or in a browser panel over it.
* Today the app opens policy pages through `PolicyLinks.kt`, with whatever Android picks.
* The panel (a Custom Tab) is offered only by browsers that implement it. Asking Android which browsers do so needs a manifest `<queries>` entry on Android 11 and later.
* The app has no `<queries>` entry today and should keep its package visibility small.

---

## Decision

### 1. Pages open in the browser panel, never a WebView

* Every web page the app shows opens through `BrowserPanel.open(activity, url)`, a wrapper around `androidx.browser` Custom Tabs.
* The app never embeds a WebView. Google sign in is blocked inside WebViews, password managers and passkeys mostly fail there, and the app could read what the user types, including their provider password.
* The panel keeps the user's existing sign ins and runs in the app's own task, so closing it returns to the screen the user came from.
* The panel is not a private (ephemeral) tab, because that would drop the user's provider sign ins.

### 2. Exactly one manifest `<queries>` entry (design Q-A)

* The one entry is for the action `android.support.customtabs.action.CustomTabsService`.
* `BrowserPanel.available(context)` uses it, through `CustomTabsClient.getPackageName`, to ask whether any browser offers the panel.
* The entry lists only browsers that offer the panel. It is not a permission and it reveals no other apps.
* On a phone with no browser panel, **Get a key is hidden** and the user sees only Paste key. The app does not fall back to opening the full browser app, and it does not show a Copy link button.
* Any further `<queries>` entry needs a new ADR. `scripts/check_play_manifest.py` is updated to expect this entry.

### 3. `PolicyLinks.kt` uses the same entry point

* `PolicyLinks.kt` opens policy pages through `BrowserPanel` when it is available.
* On phones without the panel its behaviour stays as today.

### 4. Link rules

* A key page address is https on the provider's own domain and is never built from what the user typed.
* Links never pass through babblescribe.com, so the owner's server never learns which provider a person sets up.

---

## Alternatives rejected

* **A WebView.** Reasons in section 1.
* **Copy link on phones with no panel.** It was the owner's first answer and needs no manifest change. Hiding Get a key is simpler and Paste still works. Decided 2026-11-24.
* **Open the page anyway and let Android pick the full browser app.** It breaks the owner's rule above.
* **A private browser panel.** Section 1.

Each is argued in the design under Alternatives Considered.

---

## Consequences

* One new dependency, `androidx.browser` (Apache 2.0, not a Google Play services module, so both flavours may use it). The flavour classpath check is updated to expect it.
* Phones with no browser panel lose the Get a key button but keep Paste key.
* The app declares one extra `<queries>` entry, which the Play data safety review sees as package visibility for browsers only.

# ADR-010: Handoff Phase 2: note actions, safe undo, snippets and correction suggestions

## Status
Proposed (2026-11-01). Written before any code, against main at 5f49f81 (0.20.0). The owner approved Phase 2 on 2026-10-30. Decisions already made are restated in Context and are not reopened here. This ADR fills in the BW-009 slot that ADR-006 section 1 ("How BW-009 slots in") reserved, takes ADR-009 section 11 as given, and adds one paragraph to the accessibility disclosure of ADR-007 section 1c.

Naming: code uses `NoteActions` (the action row), `TidyRun` (a store less polishing run on a saved note), `KeyboardUndo` and `OverlayUndo` (one per insertion path), `InsertToken`, `Snippet`, `SnippetStore` (file `user-snippets.bin`), `SnippetMatcher`, `CorrectionFinder` and `DictionaryRules`. Prefs: `snippets_enabled`, `snippet_cue`. Rewrite style ids on versions: `verbatim`, `light`, `polished`, `concise`, `summary`, plus the existing draft format ids `note`, `email`, `message`, `actions`. They are frozen from the first release that writes them. The UI says "As recognised", "Fix punctuation", "Polish", "Make concise", "Summarize", "Undo", "Snippets" and "Add to dictionary".

---

## Context

### Owner and team decisions (fixed)
* **Build order:** BW-009, BW-008, BW-006, BW-007. Each PR ships on its own.
* **BW-009 "Translate" is dropped.** Trademark rule (ADR-007 listing rules): no translation or language learning wording anywhere.
* **Verbatim, Light cleanup and Polished as automatic modes are done** (ADR-009 polishing styles). BW-009 must not duplicate them. What stays in BW-009 (ADR-009 section 11): the action row on saved notes with a before and after preview and a separate label, and the per note Verbatim action.
* **ADR-006 section 1:** a rewrite the user keeps becomes a `rewrite` version with `style` and `parent`, and the note switches to it. Verbatim switches to, or makes, a version whose text is the active version's `raw`. Rewrite calls go through `TextCall` with feature `rewrite`.
* **BW-008:** delete only the exact inserted text, only while the target window, node, field content and range still match; disabled after edits, focus moves and app switches; never in password or restricted fields; say so honestly when Undo is not possible. Stay within the accessibility disclosure, or bump its `VERSION`.
* **BW-006:** user created trigger and expansion pairs; an explicit boundary so normal speech is not replaced; never in password or private fields; no new clipboard access; Unicode and Tamil safe; collision detection; local persistence; MVP without template variables or sync.
* **BW-007:** suggestions only from an explicit user correction, the exact mapping shown for approval, no background learning, no upload, validation for names, capitalisation, Tamil script and duplicates. Do not rebuild the manual dictionary.
* **Privacy rules:** private takes keep nothing; "Phone and my server only" blocks cloud; no silent cloud requests; backups use optional root keys so older apps still restore. Play build: accessibility scope and disclosure as in ADR-007; HTTPS only in the play flavor.

### What the code forces (main at 5f49f81)

**Note detail and rewrites**
* Note detail (`HistoryScreen.kt:292`) has the title, the text editor, "Save changes", then `TextTools` ("Shape your thoughts", `VoiceLibraryScreen.kt:686`), then Recognition with the Versions row. Save goes through `TranscriptRepository.update` (`TranscriptHistory.kt:307`), which writes an `edit` version.
* **"Use draft" does not make a rewrite version today.** It puts the draft into the editor (`VoiceLibraryScreen.kt:862`), and the user's Save turns it into an `edit`. The `rewrite` kind exists (`NoteVersions.kt:16`) and has a label ("Rewritten · Style", `HistoryScreen.kt:599`), but nothing writes it.
* `TranscriptRewrite` (writing choice or paired `/v1/text/rewrites`) has five formats: note, email, message, summary, actions (`TranscriptRewrite.kt:12`). The paired server validates `format` against that list (`docs/API.md`, Text rewrites), so a new format is a server change. `TranscriptRewrite.validate` (`:54`) checks length, invented numbers and lost Tamil script, not negation.
* `PolishSample` (`AutomaticCleanup.kt:542`) is a store less polishing run with the take's cloud rules applied twice (plan, then run). It is the template for running a polishing preset on a saved note.
* **Voice commands still offer translation.** The command prompt lists "Translate to <language>" as one of five operations (`CommandProcessor.kt:33`), and the Settings help strings say "translate to Italian" (`res/values/strings.xml:121`, `:125`, `:142`). This conflicts with the trademark rule.

**Floating mic insertion (accessibility)**
* The target is the focused input node when recording starts (`DictationOverlayService.kt:1411`); password nodes refuse dictation (`:1413`).
* `injectText` (`:1585`) copies the text to the clipboard marked sensitive (`:1629`), checks that the target is still focused and not a password (`:1600`), then tries `ACTION_PASTE`, `ACTION_SET_TEXT` at the selection, then an app action labelled exactly "Paste" (`PasteAction.kt:29`). It records nothing about what landed.
* Voice commands replace the whole field with `ACTION_SET_TEXT` (`:1508`).
* **The service gets no text change events.** The config asks only for `typeWindowStateChanged|typeWindowsChanged` with `canRetrieveWindowContent` (`res/xml/accessibility_service_config.xml`); events are wake ups and a 500 ms poller (`:212`) refreshes focus. ADR-007 P0 pins this config in CI. So edits in the field can only be detected by reading the node again.
* The disclosure (`AccessibilityDisclosure.kt:64`) says the service "reads the text of the focused field to paste or replace your dictated text". `needsConsent` (`:89`) shows a one time prompt to every connected user whose accepted version is below `VERSION`.

**Voice keyboard insertion (IME)**
* `commit` (`VoiceKeyboardService.kt:61`) runs `commitText` in a batch edit, in pieces of at most 8,000 characters. `onUpdateSelection` (`:201`) tracks the selection.
* The session reads only `getTextBeforeCursor(1, 0)` (`VoiceKeyboardSession.kt:15`), and PRIVACY.md says so ("the one character before the cursor", `PRIVACY.md:72`).
* After an insert, the keyboard switches back to the previous keyboard after 600 ms when "Return to my keyboard after inserting" is on, which is the default (`VoiceKeyboardSession.kt:285`, `SettingsScreen.kt:152`).
* `FieldPolicy` (`VoiceKeyboardPolicy.kt:12`) knows password, incognito (no personalised learning), no mic and `TYPE_NULL` fields from `EditorInfo` flags alone.

**One dictation path**
* Studio, the floating mic and the voice keyboard share `StudioController`. Polishing ends in `finishCleanup` (`StudioViewModel.kt:240`); the take is then saved (`:168`), the automatic title is queued (`:169`) and READY publishes the text that the overlay and keyboard consume once (`consumeClipboardText`, `:314`). Retry polishing reruns from raw (`:262`).

**Dictionary**
* One plain pref, `dictionary_words`: lines of `canonical | alias, alias` (`Dictionary.kt:8`). Entries merge by lowercase canonical. The editor calls aliases pronunciations ("Names, terms and pronunciations", `DictionaryDialogs.kt:219`).
> **Superseded (PR 152).** Sounds-like spellings are now replaced on the phone by `DictionaryCorrector` and are no longer sent or loaded as hints. See `docs/DICTIONARY.md`. The three points below describe the app when this ADR was written.

* **Nothing replaces an alias with its canonical in text.** The dictionary reaches speech and polishing only as hints:
  * the phone model writes canonical and aliases as sherpa-onnx hotwords, and only for the NeMo transducer model with `cjkchar` units (`LocalTranscriber.kt:141`);
  * OpenAI style speech gets "Dictionary hints: X (pronounced as Y)", capped at 128 bytes, in entry order (`TranscriberClient.kt:53`);
  * ElevenLabs never gets it (`ElevenLabsSpeechEngine.kt:16`);
  * polishing sends the list as a spelling reference (`AutomaticCleanup.kt:436`).
* So an alias holding a misheard spelling **boosts that wrong spelling** on the phone model and spends the 128 byte budget on cloud speech.
* `AddToDictionaryActivity` already adds selected text from any app through `PROCESS_TEXT`, after a confirm.
* Backups carry the dictionary in `preferences` and refuse a value over 100,000 characters (`BackupArchive.kt:224`).

**Backups**
* Root keys are read by name, so a new optional root object is ignored by older apps; `preferences` ignores unknown keys only from 0.20 (`BackupArchive.kt:63`). ADR-008's Google backup reuses the same document, so a root object rides along in both.

---

## Decision

### 1. BW-009: the note action row

**Where.** A row of chips in note detail, directly under the text editor and above "Save changes". Two labelled groups, so a deliberate rewrite is never confused with tidying:

| Group | Chip | What runs | Check | Version written when kept |
|---|---|---|---|---|
| Keep my words | As recognised | nothing; the active version's `raw` | none needed | switch to the version holding `raw`, else a `rewrite` with style `verbatim` |
| Keep my words | Fix punctuation | Light cleanup prompt (`FaithfulCleanup.PROMPT`) through polishing step 1 | strict (`FaithfulCleanup.validate`) | `rewrite`, style `light` |
| Keep my words | Polish | Polished prompt (`polished-cleanup-v1`) through polishing step 1 | strict | `rewrite`, style `polished` |
| Rewrite | Make concise | new draft format `concise` through the writing choice or paired server | rewrite checks plus the two below | `rewrite`, style `concise` |
| Rewrite | Summarize | existing draft format `summary`, tone Natural | rewrite checks plus negation | `rewrite`, style `summary` |

* "Shape your thoughts" stays below for Email, Message, Polished note and Action items with tone and writing instructions. Its "Use draft" in note detail now keeps the draft as a `rewrite` version with the format id as style, through the same keep call, instead of filling the editor. In Studio (a fresh take) it is unchanged.
* **No Translate chip, and no translation wording anywhere** (Context).
* **Why these sources:** Fix punctuation and Polish are exactly the Light and Polished presets the user already knows, with their strict checks, so "Keep my words" is a promise the code enforces. Make concise and Summarize are drafting tasks and use the drafting pipeline the user picked for drafts. No new AI pipeline is built.

**Input is the saved text.** Every chip runs on the note's saved active text, never on unsaved editor text. While the editor holds unsaved changes the chips are disabled with "Save your changes first". This avoids a second, unsaved source of truth and keeps the version rule of ADR-006 simple.

**Preview, then keep.** Every chip except As recognised opens a review dialog with "After" and "Before" tabs, the word counts ("48 to 31 words"), the destination line, and "Keep" or "Discard".
* **Keep** calls `TranscriptRepository.keepRewrite(noteId, text, style, model, baseHash)`. Under the lock it writes the new version only if the note still exists, the epoch is unchanged and `NoteLabels.hash(note.text) == baseHash` (the text that was sent). Otherwise: "The note changed while this ran. Try again." The write order is ADR-006's: baseline if needed, then the `rewrite` version (parent: the active version), then the note, then the label row is deleted.
* **Discard** writes nothing. The usage row of the call stays, as for any call.
* As recognised needs no preview: it is a switch, and the earlier text stays one tap away in Versions. Disabled when the text already equals `raw`.

**Rewrite version contents.** `speech` is copied from the active version. `polish` holds the model that made the rewrite with outcome `cleaned`, so the Versions sheet can show it. `withVersion` already refuses to copy a rewrite's style into `cleanupStyle` (`NoteVersionOps.kt:44`). No schema change. Kind labels: "As recognised", "Punctuation fixed", "Polished by you", "Made concise", "Summary", and "Rewritten · Email" (and the other formats) as today.

**Routes, consent and the cloud gate.**
* **Keep my words chips** use `TidyRun`, built on `PolishSample.plan` and `run`: polishing step 1 captured at tap time, the style forced to `light` or `polished`, the cloud rules applied at plan and again at send, paired capability gating and the "your server ran Light cleanup instead" verdict as in S6. They log feature `polish`, because the request is a polishing request and the Usage screen already explains polish rows. Long notes run per section; a `partial` result is shown as "3 of 5 parts tidied · the rest kept as it was" and can still be kept. `raw_fallback` shows "Nothing changed" and offers no Keep.
* **Rewrite chips** use `TranscriptRewrite.rewrite` with the existing `rewrite_use_server` choice and feature `rewrite`. They send no writing instructions, so a quick action always means the same thing; Shape your thoughts keeps the instructions.
* **The destination is shown before the tap**, one line under each group, in the `PolishSample.destination` style: "Fix punctuation and Polish go to Groq (api.groq.com). Their terms apply." or "Make concise and Summarize go to your server." A chip whose route is missing or cloud blocked is disabled with its reason ("Needs a polishing connection", "Cloud is off: Phone and my server only", "Choose a writing model"). The Private session switch is read at call time, as `TranscriptRewrite` already does.

**Make concise.** New `DraftFormat.CONCISE("concise", "Concise", "The same points in fewer words.")`. Prompt structure line: "Rewrite the text shorter and more direct. Keep every material point, name, number, date, request, negation and uncertainty, and the speaker's voice. No greeting, subject line or signature." Extra checks: the result must have fewer code points than the input ("It did not get shorter · your original is kept"), and the negation check below. On the paired server it needs `concise` in the format allowlist and a `formats` list in the `rewrite` capability block (server PR H5s). Until the server lists it, the chip is disabled on the paired route with "Your server cannot do this yet".

**Negation check for Make concise and Summarize.** When the input contains a negation token from the list the strict check already uses (`PostProcessor`) and the output contains none, reject: "The result dropped a 'not' · your original is kept". Confidence medium that the English list is enough; other languages pass unchecked, which is today's behaviour for drafts.

**Empty, short and mixed language notes.** A blank note disables every chip. Tamil and mixed notes rely on the existing Tamil script checks (strict check and `TranscriptRewrite.validate`). Numbers rely on the existing invented number checks.

**Voice command translation (owner question 1).** Recommended default: remove "Translate" from `CommandProcessor.COMMAND_PROMPT` (four operations remain) and from the help strings in all 9 locales, in its own PR (H2). An instruction that asks to translate then gets `UNSUPPORTED_COMMAND`, like any other operation outside the list. CHANGELOG history is not edited.

### 2. BW-008: safe undo after an insertion

**Principle.** Undo exists only for an insertion the app **verified** right after it happened. At the Undo tap it is checked again. Any doubt means no change, a plain message, and Copy.

**Common token (memory only, never saved or logged):**

```kotlin
data class InsertToken(val sessionId: String, val start: Int, val inserted: String, val expectedHash: ByteArray, val expiresAt: Long)
```

* `expectedHash` is the SHA-256 of the field text the insertion should have produced. The field text itself is not kept; at Undo time the current text is read, compared by hash, and the inserted range is cut out of it.
* `inserted` is the app's own text (after sanitising and the joining space).
* One token at a time. A new take, the next insertion or expiry (`UNDO_MS = 6000`) drops it.
* Not offered when the inserted text is over 8,000 UTF-16 units (binder limits and app read caps make the check unreliable), or when the insertion replaced a selection. Restoring selected text would put text back, not delete inserted text, which is outside the rule.

**Voice keyboard path (`KeyboardUndo`).**
* **Arm:** before `commit`, take `start = selectionStart` from `onUpdateSelection`; arm only when the selection is known and collapsed, and the field is not password or `TYPE_NULL`. After the commit, arm only when `onUpdateSelection` reports `(start + L, start + L)` within 500 ms.
* **Drop the token on:** any other `onUpdateSelection`, `onStartInput`, `onFinishInput`, the panel hidden, keyguard locked, any key on the panel, or a new take.
* **Undo:** in one batch edit, read `getTextBeforeCursor(L, 0)`, compare it to `inserted` exactly, then `deleteSurroundingText(L, 0)`. Success is confirmed when the next `onUpdateSelection` reports `(start, start)`. A mismatch changes nothing: "Undo not possible · the text changed". The comparison result is the only thing kept; the read text is dropped at once.
* **This widens what the keyboard reads,** from one character to the length of the app's own just inserted text, only on an Undo tap. PRIVACY.md section "Voice keyboard" changes in the same PR: "...and, only when you tap Undo, the text just before the cursor up to the length of the words it just inserted, to check they are still there before removing them."
* **Incognito fields:** Undo is allowed. It only removes what the keyboard itself inserted and keeps nothing; the take stays ephemeral as today.
* **UI:** the result notice becomes "Inserted · Undo" with an Undo button (48 dp, TalkBack label "Undo insertion") for 6 s, then the normal panel.
* **Auto return (owner question 3).** With "Return to my keyboard after inserting" on (default), the panel leaves after 600 ms, so Undo is not seen. Recommended default: keep auto return as is; the setting's subtitle gains "Turn off to get Undo after each dictation". Delaying every return by 6 s was rejected: it slows every dictation for a rare action.

**Floating mic path (`OverlayUndo`).**
* **Snapshot before insertion,** inside `injectText` while the target is verified: `before = node.text` (empty when `isShowingHintText`), selection `s, e`. Arm only when `s >= 0 && s == e`, the node is not a password, and its `inputType` is not a password variation.
* **Verify after insertion:** refresh the node at 0, 150 and 400 ms and arm when `node.text == before[0, s) + inserted + before[s, end)` and the selection is `(s + L, s + L)`. Apps that reformat pasted text (smart quotes, auto links, a length limit) fail this, and then no Undo is offered: "Inserted · Undo is not available in this field". `before` and the expected text are cleared once hashed.
* **Token extras:** the window id, a copy of the target node (`AccessibilityNodeInfo.obtain`) and the package name, all in memory.
* **Drop the token on:** a window event or poller tick that shows another active window or another focused input node; screen off; the floating mic switched off; a new take; expiry.
* **Undo tap checks, all required, in order:**
  1. the token is live;
  2. the active window id matches;
  3. `findFocus(FOCUS_INPUT)` equals the token node;
  4. `refresh()` succeeds;
  5. not a password, by flag or by `inputType`;
  6. not showing hint text;
  7. the SHA-256 of the current text equals `expectedHash`;
  8. `current.substring(s, s + L) == inserted`;
  9. the selection is `(s + L, s + L)`.
* **The edit:** `ACTION_SET_TEXT` with `current.removeRange(s, s + L)`, then `ACTION_SET_SELECTION` to `(s, s)`. Then refresh: the text must equal the expected result, else "Could not confirm the undo · check the field". No retry and no second edit.
* **Why `ACTION_SET_TEXT`:** there is no accessibility delete action. `ACTION_CUT` on a selected range would make the other app write an unflagged clip, which shows the dictated text in Android 13's clipboard preview: a privacy regression. `ACTION_SET_TEXT` is already the app's own insertion fallback and its command replace path.
* **Accepted risk (owner question 10):** in rich text editors (formatting, mention chips) setting the whole text can drop formatting elsewhere in the field. Confidence medium that most messaging and email fields are plain. The Help text says: "Undo works in most plain text fields. In rich text editors it can remove formatting; use your keyboard to delete instead."
* **Never after a voice command.** A command that replaced the whole field (`replaceFieldText`) gets no Undo: restoring it would write back the user's earlier field text. A trailing command whose result was inserted is an ordinary insertion and is eligible.
* **Restricted fields:** on Android 14 and later, nodes an app marks `accessibilityDataSensitive` are not exposed to a service that is not an accessibility tool (confidence medium), so they never reach this code.
* **UI:** the DONE pill reads "Inserted · tap for Undo" and holds for `UNDO_MS`. A tap opens the small panel from BW-004 with Undo, Copy and Dismiss. Two taps, so a stray touch never deletes text. Copy re-copies through the existing sensitive clipboard write, as BW-004's Copy does. After Undo: "Removed from the field · still in History" for a saved take, "Removed from the field" for a private one. The note in History is not changed, and the clipboard is not touched.
* **No config change.** No new event type, flag or capability, so the ADR-007 P0 manifest check and P3 config test stay green unchanged.

**Disclosure and Play (owner question 2).**
* Undo reads the field for a new purpose and removes text. Recommended default: change paragraph 3 to "It reads the text of the focused field to paste your dictated text, to replace it for a voice command, and to check it before removing text it just inserted when you tap Undo." and bump `AccessibilityDisclosure.VERSION` to 2. Existing users with the service on then see the one time "Keep the floating mic on?" prompt.
* The owner updates the Play Console Accessibility declaration item (2) to "...insert the user's dictated text into that field only, and remove exactly that text if the user taps Undo right after". Confidence medium that Play needs a new video; the D2 recording already shows insertion, and the owner may add an Undo tap to it.
* PRIVACY.md "Accessibility service" gains the same sentence.

### 3. BW-006: snippets

**Data model.**

```kotlin
data class Snippet(val id: String, val trigger: String, val expansion: String, val createdAt: Long, val updatedAt: Long)
```

* `trigger`: NFC, 2 to 60 code points, 1 to 8 words, not only digits or punctuation.
* `expansion`: NFC, 1 to 4,000 code points; `\n` and `\t` allowed.
* Both use the character rules of `CustomPrompt` (no controls, bidi controls, invisible or private use characters; ZWJ and ZWNJ only between letters of scripts that need them, which keeps Tamil intact). Stored as typed, never NFKC, so an address keeps its exact characters.
* At most 200 snippets.

**Storage: encrypted (owner question 5).** One file, `user-snippets.bin`, written atomically: AES-GCM through the existing `AesHistoryCipher` key, AAD `"snippets-v1\u0000"`, plaintext JSON `{v: 1, cue, items}`, at most 1 MB. The file name is brand neutral (the ADR-008 rule), so a future rename never touches it and the brand check needs no new frozen entry. Not tied to the history epoch, so Clear history keeps snippets; they are settings, not history. A file that fails to decrypt or parse loads as an empty list with "Your snippets could not be read" on the Snippets screen, and is never overwritten until the user saves.
* **Why encrypted when the dictionary and custom prompt are plain** (ADR-009 section 8): snippets exist to hold addresses, phone numbers, meeting links and account details, closer to note content than to settings, and notes are encrypted. The cost is one small file and one decrypt per take (latency table).
* Prefs (plain): `snippets_enabled` (default true; with no snippets nothing happens) and `snippet_cue` (default "snippet").

**The boundary: two forms only.**
* **Whole take:** the entire take, after trimming spaces and punctuation at both ends, equals a trigger, optionally preceded by the cue. The result is the expansion exactly, with no punctuation added.
* **Cue then trigger inside a take:** the cue phrase, then the trigger, as whole words, anywhere in the text. "Here is the link, snippet my meeting link." becomes "Here is the link, https://meet.example/abc." The surrounding punctuation stays as polishing wrote it.
* Anything else is never replaced. "I sent my meeting link yesterday" stays as spoken.
* **Why a cue:** no word list can tell an intended trigger from normal speech. A spoken cue is explicit and can be heard. The cue is the user's choice in any language or script, so the feature is not tied to English (the app is language neutral); "snippet" is only the English default.

**Matching (`SnippetMatcher`, pure).**
* Text and patterns compare after NFKC and `Locale.ROOT` case folding; runs of whitespace and punctuation (Unicode P) count as one separator.
* **Word characters are letters, digits and combining marks (Mn, Mc), plus ZWJ and ZWNJ inside a word.** Tamil vowel signs are combining marks, so a boundary is never found inside a Tamil word. A plain `isLetterOrDigit` check would split Tamil words; a test pins this.
* An index map takes each match back to the original text span, so the replaced span covers exactly the cue, the trigger and the separators between them.
* At each position the longest trigger wins. Matches never overlap. An expansion is never scanned again, so there is no recursion. At most 20 expansions per take, and the result is capped at the note limit (100,000 characters); past either cap the rest stays as spoken.

**Where it runs.** In `StudioController`, after `finishCleanup` and before the take is saved, published and inserted. Studio, the floating mic and the voice keyboard behave the same, and the saved note matches what was inserted.
* **The note stores the expanded text** (owner question 7). `original` (raw) keeps the recognition, with the spoken trigger. The unexpanded text is held in the session state for Studio's "Show as spoken".
* **Matching runs on the polished text,** because that is what is inserted. Light, Polished and Remove fillers only keep the words, so the match survives their punctuation. A Custom style that rewrites the cue fails safe: nothing is replaced.
* **A whole take trigger skips polishing.** If the raw recognition alone already matches the whole take form, `finishCleanup` makes no polishing call (outcome `none`). A three word trigger gains nothing from polishing, and its words then never reach a polishing connection.
* **Snippet text never goes to a speech or polishing connection.** The automatic title (ADR-006 section 3) uses the unexpanded text, so expansion content never leaves the phone automatically. Later explicit actions on the saved note (a rewrite chip, Suggest title, a Themes run on the user's server) see the note as it is, and PRIVACY.md says so.
* **Retry polishing and Transcribe again** apply snippets again after their polishing, by the same rule.

**When it never runs.**
* An incognito field take (`ephemeral`): "Snippets are off in private fields". Password fields already refuse dictation.
* A take whose text contains the voice command trigger phrase while voice commands are on. The command wins, and an expansion can never smuggle in a command, because an expansion containing the trigger phrase is refused when saved and skipped when matched.
* A Private session take **does** expand. It is local and deterministic and keeps nothing, and the user's own words asked for it.

**No new clipboard access.** Expansion is a string operation. Insertion uses the existing paths unchanged (the floating mic's sensitive clipboard write, the keyboard's `commitText`).

**Collision detection at save** (and again for restored items):
* a duplicate trigger after normalising is refused, naming the existing snippet;
* a trigger that equals or contains the cue phrase or the voice command trigger phrase is refused;
* an expansion containing the voice command trigger phrase is refused;
* a trigger that is a word prefix of another is allowed with "When both fit, the longer one wins";
* a one word trigger is allowed with "A take that is only this word will be replaced";
* changing the cue revalidates every snippet and refuses a cue that would collide.

**Reversible.**
* Studio shows "1 snippet used · Show as spoken". The toggle saves the unexpanded text through `update` (an `edit` version), so the expanded text stays in Versions.
* For the floating mic and keyboard, BW-008 Undo is the reversal, which is why BW-008 ships first.
* Note detail shows "Snippet used" on the processing line.

**UI: Settings › Dictation › Snippets.**
* A list (trigger, first line of the expansion), Add, and a switch "Use snippets".
* A cue row: "Cue word: snippet".
* The editor: Trigger, Expansion (multiline, a code point counter), collision messages inline, and a "Say it like this" line that shows both forms with the user's own cue and trigger.
* A local "Try it" box that runs the matcher on typed text and sends nothing.
* Delete asks first. Every control 48 dp with TalkBack labels.

**Backups (owner question 6).**
* A new optional root object `snippets: {cue, items: [{trigger, expansion}]}`, written only when the user has snippets or a custom cue, so other users' files do not change. Older apps ignore it (root keys are read by name), and ADR-008's Google backup carries it in the same document.
* **Restore** applies it only with "Restore preferences" ticked (label: "Also merge dictionary and snippets, and restore goal, language and appearance preferences").
* **Validated as untrusted input:** at most 200 items, the same rules as a save, encoded object at most 1 MB, unknown keys ignored.
* **Merge** by normalised trigger: the phone's snippet wins a conflict. The result says "4 snippets added · 1 kept as on this phone". An invalid object is dropped with "Notes restored, but your snippets could not be restored".
* Diagnostics never include snippets; the "Not included" line adds "snippets".

### 4. BW-007: correction assisted dictionary

**When a suggestion can appear.** Only after an explicit "Save changes" in note detail, or Save in Studio for a saved note, that changed the text. Never after polishing, Transcribe again, a rewrite, a version switch or a snippet; never in a Private session or incognito take; never from other apps. The computation runs in memory on the save and is dropped when the card closes. Nothing about declined suggestions is stored.

**Finding pairs (`CorrectionFinder.find(before, after)`, pure).**
* Words are runs of letters, digits and combining marks, the snippet matcher's own tokenizer (`SnippetRules.tokens`), not `BreakIterator`: Tamil vowel signs stay inside words the same way on the JVM and on the phone. A symbol-only edit (a hyphen, an apostrophe, a full stop) is invisible to it, so "Wi Fi" to "Wi-Fi" is not a pair, while "wifi" to "Wi-Fi" is.
* Trim the common prefix and suffix. If the middle of either side is over 400 words, give up (no suggestions), so a rewrite never costs a large diff.
* Align the middles by longest common subsequence.
* **A pair** is a replaced block of 1 to 4 words on each side, with at most 3 blocks in the whole save. More blocks than that is an edit, not a correction.
* **Offer a pair only when the new words look like a term:**
  * they contain a capital letter, a digit, a letter outside basic Latin (Tamil included) or an inner symbol (`-`, `.`, `_`, `'`);
  * not a capital that only starts a sentence;
  * not a URL or email address;
  * not already in the dictionary with the same spelling.
* A case only change counts when the result has an inner capital or is an all capitals word of two or more letters ("iphone" to "iPhone", "nasa" to "NASA").
* At most 3 suggestions per save.
  * A pair that adds or removes a negation ("is" to "isn't", வருவேன் to வரமாட்டேன்) is never offered; English uses `NegationRules`, Tamil a closed list of negative endings.
  * Outside Latin script a pair is offered only when it is a near spelling of the same word: the same first letter and an edit distance of at most a third of the length (a misheard name is one or two letters off). Negative endings and words are listed per script (Tamil, Hindi and other Indic scripts, Thai, Sinhala, Arabic and Urdu), and a term that is the heard word with un, in, im, il, ir or non in front is skipped.
  * The negation lists are common forms in each script, not a grammar: an unlisted negative ending can still be offered. The card shows exactly what will be saved, and nothing is saved without a tap.
  * **Known limit:** the near spelling rule is not applied to Latin script, because it would block real fixes ("model three" to "model3", "jay son" to "Jason"). A romanised negation ("varuven" to "Varamatten") is caught only by a short list of common endings and words, so an unlisted one can still be offered. The card shows what was heard and what it becomes, and nothing is saved without a tap.
  * An apostrophe alone never makes a term, so "its" to "it's" and "dont" to "don't" are not offered.
  * A note that holds snippet expansions is not mined, and nothing is offered after a version switch, a rewrite, a polish or an applied draft until the next typed save.

**The exact mapping, approved by the user.**
* A card under Save: "Add to your dictionary?" Each row shows the new spelling, "You changed 'Sudarsana' to this", and Add and Edit.
* Edit opens a dialog with the term (editable), a checkbox "Also save 'Sudarsana' as how it sounds" (**off by default**, owner question 9) and a preview of the exact line that will be saved (`Sudharsana` or `Sudharsana | Sudarsana`).
* Add saves through `Dictionary.save`. "Not now" closes the card. A link opens the dictionary editor.
* **Why the misheard spelling is off by default** (superseded by PR 152: the box stays off because a saved spelling is now always replaced, and no spelling is a hint any more):
  * aliases are written as phone model hotwords, so saving the wrong spelling makes it more likely there;
  * on cloud speech the alias spends the 128 byte hint budget;
  * the canonical alone already steers cloud speech and gives polishing a spelling reference.
  * Users who want the pronunciation hint tick it.

**Validation (`DictionaryRules.check(entry, existing)`).**
* **Term:** NFC; 1 to 100 code points; at most 6 words (split on any Unicode space); at most 10 aliases per term; no `|` or line break (the line format); the `CustomPrompt` character rules (Tamil safe); not only digits or punctuation.
* **Alias:** the same rules, no `,` (the alias separator), and not equal to the term ignoring case.
* **Duplicates:**
  * the same term with the same spelling: "Already in your dictionary";
  * the same term in different case: "Replace 'sudharsana' with 'Sudharsana'?", which keeps its aliases;
  * an alias that is another entry's term, or already an alias of another term, is refused and names that entry.
* **Size:** refused when the saved dictionary would pass 100,000 characters, because backups refuse a larger one.

**Effect on later dictations,** through the existing paths only:
* the phone model reads the dictionary when it builds a recognizer for the next take;
* cloud speech gets the hints within its 128 bytes;
* polishing gets the full list.
* Known limit: the hint budget takes entries in order, so on a long dictionary a new entry may not reach cloud speech. Changing that order is out of scope here.

**Backups:** unchanged. The dictionary is already in `preferences` and already merged on restore.

### 5. Latency budget

| Path | Budget |
|---|---|
| Chip enablement (routes read off the main thread) | under 50 ms after note detail opens |
| As recognised | one switch, under 20 ms (ADR-006) |
| Fix punctuation, Polish | network bound; existing polishing limits per section |
| Make concise, Summarize | network bound; existing 180 s rewrite limit |
| Keep a rewrite | one version write and one note write, under 20 ms |
| Keyboard Undo arm | under 500 ms after commit, from `onUpdateSelection` |
| Keyboard Undo tap | one read and one delete in a batch edit, under 50 ms |
| Overlay Undo arm | three refreshes within 400 ms of insertion, on the service thread, after the text has landed (no added delay to insertion) |
| Overlay Undo tap | checks plus `ACTION_SET_TEXT` and `ACTION_SET_SELECTION`, under 150 ms |
| Snippet load | one decrypt of at most 1 MB per take, under 5 ms typical (200 snippets) |
| Snippet match | under 5 ms for 10,000 characters and 200 snippets; runs after polishing, before READY |
| Whole take trigger | saves one polishing call |
| Correction finder | under 20 ms (prefix and suffix trim, at most 400 by 400 alignment) |

### 6. Privacy summary

| Item | Leaves the phone? | Saved where | In backups |
|---|---|---|---|
| Action row text | only to the route shown on screen, after a tap | the kept version, encrypted | with versions (ADR-006) |
| Undo token | never | memory, at most 6 s | no |
| Field text read for Undo | never | not kept (hash only) | no |
| Snippets | never by themselves; inside a note only after the user acts on that note | `user-snippets.bin`, encrypted | optional root object |
| Correction pairs | never | not kept unless the user adds one to the dictionary | dictionary, as today |

### 7. PR sequence

Each PR ships on its own, and none merges without the owner's OK. Every app PR runs `./gradlew :app:testOssDebugUnitTest :app:testPlayDebugUnitTest :app:lintOssDebug :app:lintPlayDebug :app:assembleOssDebug :app:assemblePlayDebug`, `python3 scripts/check_locales.py`, `./scripts/check-brand.sh`, the Play manifest check and CI. Server PRs run the server suite and its brand check.

| # | PR | Main files | Tests | Security review |
|---|---|---|---|---|
| H1 | docs: ADR-010 handoff Phase 2 | `docs/adr/0010-handoff-phase2.md`; pointer in ADR-006 section 1 | brand check | no |
| H2 | fix: voice commands drop translation (owner question 1) | `CommandProcessor.kt` (four operations), `res/values*/strings.xml` (9 locales), `docs/` mentions | prompt no longer names translation; brand style scan of strings for "translat" (outside "do not translate" prompt lines); existing `TextCallTest` command fixtures move to another operation; an instruction to translate returns `UNSUPPORTED_COMMAND` with a fake server | no (narrows an allowlist) |
| H3 | feat: rewrite versions and As recognised | `TranscriptHistory.kt` (`keepRewrite`, `useRaw`), `NoteVersionOps.kt`, `HistoryScreen.kt` (kind labels, As recognised chip), `VoiceLibraryScreen.kt` (`TextTools` keep callback: note detail keeps drafts as `rewrite` versions), `docs/HISTORY.md` | keep writes baseline then rewrite then note; a changed note (hash) refuses keep and writes nothing; As recognised switches to an existing raw version or makes one with style `verbatim`; title, pin and `createdAt` never change; label row deleted; a rewrite version's style never reaches `cleanupStyle`; restore of a backup with `rewrite` versions round trips; a 0.20 build restores it | yes (version writes, delete and clear interplay) |
| H4 | feat: Fix punctuation and Polish on saved notes | new `TidyRun.kt` (on `PolishSample` plan and run), `NoteActions.kt` (row, review dialog, destination lines), `HistoryScreen.kt` | refused under the gate and in a Private session for cloud steps (mutation check: removing the run time check must fail); unsaved editor disables chips; blank note disables; partial result keeps with its line; `raw_fallback` offers no Keep; old paired server records Light; strict check rejects dropped negation, invented number and lost Tamil script (fixtures); one `polish` usage row, totals only when private | yes (user triggered send, cloud gate) |
| H5s | feat: concise rewrite format (private server repo) | rewrites route allowlist, prompt, `capabilities.rewrite.formats` | unknown format 422 as today; `concise` accepted; capability lists formats; deploy needs the owner's OK | yes |
| H5 | feat: Make concise and Summarize chips | `TranscriptRewrite.kt` (`CONCISE`, shorter rule, negation rule), `NoteActions.kt`, `VoiceServerClient.kt` (format capability read) | concise longer than input is refused; summary that drops the only negation is refused, one that keeps it is accepted; numbers and Tamil checks unchanged; paired route disabled until the capability lists `concise`; no writing instructions sent; feature `rewrite` row; private rewrite totals only | yes (new prompt, capability gating) |
| H6 | feat: Undo on the voice keyboard | new `KeyboardUndo.kt` (pure arm and check rules), `VoiceKeyboardSession.kt`, `VoiceKeyboardService.kt` (`deleteSurroundingText`, selection feed), `VoiceKeyboardPanel.kt`, `SettingsScreen.kt` (auto return subtitle), `PRIVACY.md` | arm only on a collapsed known selection; no arm when selection lands elsewhere, on a selection replace, over 8,000 units, in password or `TYPE_NULL`; token dropped on selection change, `onStartInput`, panel hidden, keyguard, key press, new take, expiry; mismatch on read deletes nothing; a second insertion replaces the token and Undo removes only the second; incognito allowed and still ephemeral; read text never logged (log capture) | yes (new field read) |
| H7 | feat: Undo on the floating mic | new `OverlayUndo.kt` (pure snapshot, expected text, checks), `DictationOverlayService.kt` (snapshot in `injectText`, verify, drop on window or focus change, Undo panel), `OverlayPill.kt`, `AccessibilityDisclosure.kt` (paragraph, `VERSION = 2`), `PRIVACY.md`, help text | Robolectric with fake nodes: changed target, focus moved, app switch (window id), cursor moved, text edited, text edited and restored still removes exactly the insertion, reformatted paste never arms, hint text treated as empty, password by flag and by `inputType`, selection replace never arms, voice command replace never arms, second insertion replaces the token, expiry; Undo is two taps; a stray single tap deletes nothing; `AccessibilityDisclosureTest` updated for version 2 and the existing service prompt; config XML and Play manifest checks unchanged (mutation check: an added event type fails P0) | yes (accessibility scope, disclosure) |
| H8 | feat: snippet store and matcher (not wired) | new `Snippet.kt`, `SnippetStore.kt`, `SnippetMatcher.kt`, `SnippetRules.kt` | whole take and cue forms; "I sent my meeting link yesterday" untouched; trigger inside a longer word untouched in Latin and Tamil (vowel sign case); case and punctuation from polishing tolerated; longest wins; no recursion; 20 expansion cap; command phrase blocks; collision rules table; NFC kept, NFKC only for matching; AAD separation (a snippet blob cannot open as a note or label); corrupt file loads empty and is not overwritten | yes (encrypted store, untrusted text rules) |
| H9 | feat: snippets expand in dictation | `StudioViewModel.kt` (after `finishCleanup`, whole take skip, unexpanded text for title and Studio), `StudioScreen.kt` (Show as spoken), `HistoryScreen.kt` (processing line) | ephemeral take never expands; private session expands and saves nothing; whole take trigger makes zero polishing calls (mutation check); title call receives unexpanded text; retry polishing and Transcribe again expand again; overlay and keyboard insert the expanded text through unchanged paths with no extra clipboard write | yes (what leaves the phone) |
| H10 | feat: Snippets screen | new `SnippetsScreen.kt`; `Routes.kt`, `SettingsScreen.kt`, `PRIVACY.md`, `docs/SNIPPETS.md` | screenshot tests; collision messages; cue change revalidates; Try it sends nothing; delete asks; TalkBack labels and 48 dp | no |
| H11 | feat: snippets in backups | `BackupArchive.kt` (root `snippets`, validation, merge), `BackupViewModel.kt`, `BackupScreen.kt` (label), `Diagnostics.kt` (not included line), `docs/BACKUP.md` | round trip; a user without snippets gets no key; a 0.20 build restores a new file (fixture); invalid object dropped with its message while notes restore; 201 items or over 1 MB refused; merge keeps the phone's snippet; repeat restore adds nothing | yes (untrusted input) |
| H12 | feat: correction finder and dictionary rules (not wired) | new `CorrectionFinder.kt`, `DictionaryRules.kt` | sentence start capital not offered; "iphone" to "iPhone" offered; Tamil word replaced by Tamil word offered and never split; URL and email skipped; more than 3 blocks gives none; over 400 words gives none; rules table (pipe, comma in alias, case duplicate, alias collides with a term, 100,000 cap, Tamil NFC) | no |
| H13 | feat: Add correction to dictionary | `HistoryScreen.kt` (card after Save), `StudioScreen.kt`, `DictionaryDialogs.kt` (mapping dialog), `docs/` | card only after an explicit save that changed text; never in a private take; nothing persisted when dismissed (prefs unchanged); alias off by default; exact line preview equals what `Dictionary.save` writes; replace case keeps aliases | no |

Order: H1, H2, H3, H4, then H5s alongside H5 (H5 is safe before the server deploy because of capability gating), H6, H7, H8, H9, H10, H11, H12, H13. A version bump and release build follow H5, H7, H10 and H13, so the owner can test on the phone.

---

## Alternatives Considered

| Option | Pros | Cons | Latency impact |
|---|---|---|---|
| Action chips run on unsaved editor text | no Save step | two sources of truth; a kept rewrite would race the editor | none |
| Tidy chips through the drafting pipeline | one pipeline | the draft prompt rewrites substantially; "keep my words" would be untrue | none |
| Tidy results as `polish` versions | matches retry polishing | ADR-006 reserves `polish` for polishing of a transcription; tidy runs on edited text | none |
| Make concise as a Custom style call | no server change | ignores the writing choice the user picked for drafts; loose check | none |
| Keyboard Undo by tracking selection only, no read | no new read | an app side change at the same length goes unseen | none |
| Keyboard auto return waits while Undo shows | Undo always visible | every dictation returns 6 s later | +6 s per dictation |
| Overlay Undo by `ACTION_CUT` | keeps formatting | unflagged clip shows dictated text in the clipboard preview | none |
| Overlay Undo keeps the field text in memory | simpler restore | holds another app's text; the hash is enough | none |
| New `typeViewTextChanged` events to watch edits | earlier invalidation | widens the accessibility scope ADR-007 pinned; read at tap time is enough | wake ups in every app |
| Snippets without a cue (any phrase anywhere) | fewer words to say | normal speech gets replaced | none |
| Fixed English cue word | simpler | ties a language neutral app to English | none |
| Expand before polishing | polishing sees final text | snippet content goes to the polishing connection and may be altered by it | polishing of expansion text |
| Expand at insertion only, note keeps the trigger | note stays as spoken | the note differs from what was inserted; Studio copy differs from the field | none |
| Snippets in plain prefs | matches dictionary and custom prompt | addresses and account details in plain storage | none |
| Snippets inside backup `preferences` | the usual place | 0.19 and older refuse the whole backup | none |
| Learn corrections in the background | no taps | handoff forbids it; captures private text | diff on every save |
| Alias on by default | pronunciation hint for every correction | boosts the wrong spelling on the phone model; spends the cloud hint budget | none |
| Deterministic "always replace X with Y" list | fixes known errors even without polishing | false global replacements; a second replacement engine beside snippets | none |

## Consequences
* Saved notes gain a quick, labelled way to tidy or rewrite with a preview. Every kept result is a version, so nothing is lost.
* Voice commands lose translation if the owner agrees (owner question 1). Users who used it get "Command not recognized".
* The keyboard reads more than one character, only on an Undo tap. PRIVACY.md says so.
* Floating mic users see the consent prompt once more after H7. The Play declaration text needs a manual update by the owner.
* Undo is unavailable in fields that reformat pasted text, and can drop formatting in rich editors. The app says both plainly.
* With auto return on (default), keyboard users do not see Undo.
* Snippets add an encrypted file and a backup object. A Custom polishing style that rewrites the cue makes snippets silently not fire, which fails safe.
* An expanded note holds the snippet text. Later explicit actions on that note send it to the route the user picks.
* Correction suggestions are conservative and offer nothing for plain lowercase words. Users can still add any word in Settings or from another app's selection menu.
* A new dictionary entry may not reach cloud speech when the dictionary is long (the 128 byte hint budget).

## Owner questions (recommended default in bold)

**Resolved 2026-11-01:** the owner delegated these decisions ("do everything, dont stop"). The team lead took every recommended default in bold below. Server deploys for H-series server changes follow the owner's standing approval with a heads-up note.

1. Remove translation from voice commands, prompt and help strings? **Yes, in H2.**
2. Bump the accessibility disclosure to version 2 (one time re-consent) and update the Play declaration for Undo? **Yes.**
3. Keyboard Undo when auto return is on? **Keep auto return; Undo only when the panel stays; say so in the setting.**
4. Snippet boundary: whole take plus a cue word, cue default "snippet"? **Yes.**
5. Store snippets encrypted, unlike the dictionary? **Yes.**
6. Snippets in both backups as a root object, restored with "Restore preferences"? **Yes.**
7. Note stores the expanded text, with raw keeping the spoken trigger? **Yes; the automatic title uses the unexpanded text.**
8. Make concise on the paired server needs a server change and deploy? **Ship the app side gated; deploy later with the owner's OK.**
9. "Also save how it sounds" on correction suggestions? **Off by default.**
10. Ship floating mic Undo knowing rich editors can lose formatting? **Yes, with the help text; revisit after device tests.**

## Testing
Per PR in section 7. In addition, on the phone after each release build:
1. Note detail: As recognised switches to the recognition; Versions shows "As recognised"; switch back.
2. Fix punctuation with a cloud polishing step and "Phone and my server only" on: the chip is disabled with the reason. Turn it off: preview, Keep, Versions shows "Punctuation fixed".
3. Summarize a note that says "I don't think Monday works": the summary keeps the negation, or is refused.
4. Voice keyboard with auto return off: dictate, tap Undo, the words disappear; dictate, move the cursor, Undo says the text changed.
5. Floating mic in a messaging app, an email app, a browser field and a long note editor: dictate, tap the pill, Undo. Then dictate, type one letter, try Undo: refused. Dictate, switch apps and back: no Undo.
6. Create a snippet "my meeting link". Dictate only "my meeting link": the link is inserted and no polishing row appears in Usage. Dictate "I sent my meeting link yesterday": unchanged. Dictate "here it is, snippet my meeting link": expanded.
7. A Tamil trigger in Tamil script expands; a Tamil word containing it does not.
8. Incognito browser tab with the voice keyboard: snippets do not expand.
9. Correct "Sudarsana" to "Sudharsana" in note detail and save: the card offers it; Edit shows the exact line; Add; the next dictation uses the hint.
10. Back up with snippets, restore on a clean install with Restore preferences: snippets return. Restore the same file on 0.20: notes restore.

## Review Date
After H13 ships, or 2027-03-31, whichever comes first.

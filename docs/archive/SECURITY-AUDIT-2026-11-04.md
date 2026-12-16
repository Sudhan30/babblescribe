# App and APK security review, 4 November 2026

> Archived history. This report records the state of the app on its date and is not guidance for new work. See [docs/maintainers/README.md](../maintainers/README.md) for current notes.

Owner preference update, 5 November 2026: version 0.25.6 allows screenshots and screen recordings throughout the app at the owner's explicit request. The screenshot protections described below record the 4 November policy and are superseded by that choice. Encryption, masked secret fields and network consent remain in place.


## Scope and result

The baseline is app commit `dbf239e6708eefa803aeb709b95d9c0138a54318` and the published OSS 0.25.4 APK, SHA256 `5215add9a93d76a5327f385553c45e0a66dc1357fbfbfe55118f46e2d5c750d7`. An independent reviewer inspected external entry points, accessibility and keyboard operations, provider transport and credentials, encrypted storage, backup and restore, recording archives, model downloads and release settings. A second pass inspects the fixes before merge.

The initial pass confirmed four findings. The UI pass confirmed two more privacy issues. The baseline APK remains affected by these source findings even though its package integrity checks pass.

| Severity | Finding | Correction |
| --- | --- | --- |
| Medium | A voice command could overwrite edits made while its provider request ran. | Bind replacement to the original field text hash, recheck focus, password and hint state immediately before replacement, and keep the existing sensitive clipboard fallback when replacement is unsafe. Invalidate responses already queued on the UI thread when their command is released. |
| Medium | Some writing and custom polishing paths could drop or add a negation. | Apply a shared phone acceptance rule to commands, all draft formats and all polishing styles. Reject the changed result and preserve the source text. The shared multilingual patterns remain unchanged. |
| Medium | Recursive JSON parsing could exhaust the Android stack before existing byte caps were reached. | Route string decoding through a lexical preflight and an actual JSONTokener recursion bound of 32. Existing narrower backup limits remain. Guard network responses, imported archives and local decoders consistently. |
| Low | The selected text dictionary confirmation was missing screenshot protection. | Set FLAG_SECURE before the activity accepts and displays the selection. |
| Medium | Keyboard recomposition could lose a held mic release, and a second finger could defer release of the initiating finger. | Remember the initiating pointer ID, preserve its gesture through status changes and scrolling, and deliver its release or cancellation exactly once. |
| Low | Private settings dialogs inherited an unprotected Settings activity window. | App dialog frames default to SecureOn while preserving explicit security properties. |

Debug node logging now emits action IDs rather than arbitrary action labels that might contain private text. No new permission, event type, accessibility capability, network destination or dependency was added. Google account backup stays debug only.

## Regression evidence

Tests exercise the real overlay replacement path with changed, unchanged, password and hint fields; old disclosure consent; queued response invalidation; actual command HTTP responses; all three provider polishing styles with requests confirmed; added and dropped negation; shallow valid JSON and deeply nested unused members; and selected text window flags.

Each new guard was deliberately disabled in turn. The field snapshot, negation acceptance, JSON depth, secure window and queued command tests failed. Every mutation was restored before the normal gate. The parser backstop was separately mutation checked and exercised with the actual Android 15 JSON implementation. The final local gate passed with 2,220 OSS tests and 2,244 Play tests, one existing skip each, plus both debug builds and lint. A source invariant also rejects JSON object string constructors outside the shared guarded decoder, while allowing the trusted map builder.

An independent probe against Android 15's actual org.json implementation reproduced StackOverflowError from a 20,012 byte nested document before these fixes. A JVM JSON library having its own limit is not evidence that Android's parser is safe.

When an existing field is nonblank it is the command source. Inline instruction content is used only when that field is empty. This deterministic precedence is stated in the provider prompt and help, so the negation check uses the same source. The model can still misinterpret instructions; no deterministic presence check proves factual equivalence.

The field hash prevents the long provider request from becoming an overwrite window. Android's whole field replacement API is not atomic with another app's edits, so a tiny interval between the final check and ACTION_SET_TEXT remains. The negation rule checks recognised negation presence, not full semantic equivalence or every possible language construction. Unrecognised self correction forms can be refused conservatively; the source remains available. The established correction fixtures still pass.

## Whole APK inspection

`scripts/audit_apk.py` inspects the signed artifact, independently of the source manifest. It verifies the signature and expected public certificate, package identity, release flags, allowBackup=false, permissions, exported components and their pinned protecting permissions, private providers, ZIP integrity, 16 KB ZIP and native LOAD alignment, native non executable stack, RELRO and immediate binding, OSS class isolation, and the compiled network policy. It scans packaged text and DEX payloads for selected credential formats without printing matches or uploading the APK. A real inspection with an incorrect expected certificate fails.

The baseline passes the structural checks. The inspector now also checks for embedded key containers and test framework code, and records whether the bounded parser class is present. The four Sherpa and ONNX libraries match the verified 1.13.8 AAR byte for byte. The graphics library also matches its verified dependency. ONNX Runtime identifies as 1.28.2, matching the [official Sherpa release](https://github.com/k2-fsa/sherpa-onnx/releases/tag/v1.13.8). All 191 unique Maven runtime module and version pairs across both flavors returned no reported vulnerability from an [OSV batch query](https://google.github.io/osv.dev/post-v1-querybatch/). This query does not cover every statically linked native component.

The OSS platform policy intentionally permits HTTP because Android XML cannot describe private IP ranges. Source transport gates require explicit consent and private address checks. The Play flavor blocks cleartext. The existing signed APK and any final APK are checked separately; source tests alone are not artifact verification.

References: [Android signature verification](https://developer.android.com/tools/apksigner), [Android exported components](https://developer.android.com/privacy-and-security/risks/android-exported), [Android 16 KB alignment](https://developer.android.com/guide/practices/page-sizes), and the [OWASP mobile verification controls](https://mas.owasp.org/MASVS/).

## Limits and owner steps

This is a source review and static artifact assessment, not malware certification or a claim that no vulnerability exists. Native fuzzing, a hostile live provider rehearsal, physical device acceptance, and a full independent penetration test are not established by these checks. Credential pattern scanning and vulnerability databases are incomplete. The [ONNX advisory page](https://github.com/microsoft/onnxruntime/security/advisories) currently lists no published advisories; absence of an advisory does not prove native safety.

The floating mic disclosure becomes version 3 and adds a localised explanation of the command recheck. Existing users must agree to this version before commands can read and replace existing field text. The owner must update the Google Play accessibility declaration before distributing this behavior through Play. The privacy policy describes the temporary field hash and the extra recheck.

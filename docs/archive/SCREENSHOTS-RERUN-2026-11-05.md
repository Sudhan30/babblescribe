# Screenshots and rerun model choice, 5 November 2026

> Archived history. This report records the state of the app on its date and is not guidance for new work. See [docs/maintainers/README.md](../maintainers/README.md) for current notes.

The owner requested screenshots throughout BabbleScribe and a model picker for Transcribe again. This supersedes the screenshot policy recorded in the 4 November audits. The app activity and selected text dictionary activity clear FLAG_SECURE. App dialogs explicitly allow capture, including the API connection and recovery dialogs. The obsolete secure route set is removed. Existing secret field masking, storage encryption and private take behavior are unchanged. PRIVACY.md describes captures and recent app previews, and the published HTML was regenerated.

Transcribe again starts with Choose a model. Use current setup is an explicit alternative that preserves the full saved flow. The model path offers all installed phone speech models and all configured speech compatible connections, including the paired server. Users may type an arbitrary model ID supported by that endpoint or browse its models. Add speech API saves a compatible connection without adding it to a flow. Speech and polishing choices affect one run only. A local archive now survives route capture and reaches the phone engine. A missing explicit model fails rather than falling back to a different model. Existing backend checks still enforce destination consent and Phone and my server only.

## Verification

Focused regressions cover the initial disabled action, explicit current setup, local model selection, paired server model IDs, adding a custom API without changing the flow, cloud refusal, destination consent and polishing behavior. A 320 by 360 dp window with doubled text size reaches both mode tabs, the model picker and the final destination button. Screenshot regressions inspect activity and dialog window flags, including a stale activity flag and a caller that asks for SecureOn. The native transcript scroll runner now expects capture to be allowed.

Each mutation was run separately and restored. The corresponding test failed for all five:

| Removed behavior | Detecting regression |
|---|---|
| Require a model or explicit current setup | Initial rerun action must be disabled |
| Carry the local archive through one run capture | Selected archive resolves despite an unavailable global default |
| Refuse an absent local model | Missing explicit model must throw ModelUnavailable |
| Clear the activity capture flag | Seeded stale flag must be cleared through navigation |
| Allow dialog capture | Dialog window must have no FLAG_SECURE |

An independent reviewer session inspected the restored diff and reported no introduced security findings. The review covered consent, cloud restrictions, model selection isolation, connection saving and screenshot disclosure. No dependency changed. The full local gate passed with 2,250 OSS and 2,274 Play tests, one existing skip each, both debug builds and lint. All 88 Python script tests passed with two existing skips. Brand, locale, test seam, privacy and flavor checks passed. CI results are recorded in the PR. Physical phone acceptance remains pending.

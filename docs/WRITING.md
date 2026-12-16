The wording rules for English copy are in [GLOSSARY.md](GLOSSARY.md#rules-for-english-copy). This page describes the Shape your thoughts feature.

# Turn rough thoughts into a finished draft

BabbleScribe 0.8.0 separates transcription from deliberate writing. Dictate your thoughts first; then open **Shape your thoughts** on a transcript. Choose a format (Email, Message, Polished note, Summary, Action items), choose a tone (Natural, Casual, Formal), optionally add writing preferences, and create a draft. Email/Formal is the initial default; your choices are remembered.

The model is asked to organize scattered thoughts, combine repeated ideas, resolve explicit self-corrections, improve transitions and produce a complete document. It can interpret composition intent such as “email Ravi asking to move the review” rather than copying that phrase into an email. It must preserve facts, names, requests, negation and uncertainty, retain Tamil/script and code-switching, and avoid inventing recipients, attachments, commitments or signatures. Summary and Action items explicitly request condensation/extraction. Natural tone still performs comprehensive organization; it is not a verbatim mode.

Illustrative expected behavior, not a measured model result:

> Rough thoughts: “um email Ravi the build is blocked, so can we move the review to Friday, ask him to confirm if that works”

```text
Subject: Moving the review to Friday

Hello Ravi,

The build is currently blocked. Could we move the review to Friday?
Please confirm whether that works for you.
```

Review the full draft or switch to the original thoughts. Copy/share it, open an email composer, or apply it to the editable transcript. Opening the email app pre-fills subject/body; it never sends a message automatically. Applying does not change original recognition or original-word statistics. Save your changes explicitly, or revert the last applied draft. Existing corrected text is the input by default; when it differs from original recognition, you can explicitly choose the original instead.

## One document, independent providers

The entire selected thought is sent in one request, up to 100,000 characters. Earlier releases independently rewrote 1,200-character pieces, which could produce multiple emails or disjointed prose. There is no silent truncation or concatenation of independently written drafts. Providers/local models can have lower context limits; a failed/truncated response leaves the original intact. Writing allows up to 8,192 output tokens, independent of the existing literal dictation-polishing budget. New numeric values and loss of Tamil script are rejected; reordering facts, explicit self-corrections and numbered checklist markers are allowed. These checks do not prove semantic fidelity; the preview remains essential.

Use the selected text connection (Anthropic, Responses, OpenRouter, another compatible service, or a local server) or explicitly choose the paired private-server model. The full drafting format/tone contract is applied on both paths, with no provider fallback. API use follows the chosen provider's billing and retention policies. Literal automatic dictation fixes remain separate and do not automatically draft an email while you are speaking.

## Writing endpoint

A paired server that offers it exposes `POST /v1/text/rewrites`. The request fields, response, limits and errors are specified in [Text rewrites](API.md#text-rewrites). The route does not persist draft inputs or outputs, and a failure never replaces your original text.

Writing does not require voice enrollment, voice training or any speech-synthesis model on the server. Existing users can continue using their own text connection without a paired server.

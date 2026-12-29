# Server API

BabbleScribe talks to a speech server over HTTP and JSON. A server is optional: on-phone models and cloud providers need none. This document describes the contract the app expects, so you can connect or build a compatible server.

Two levels exist:

* **Core (OpenAI compatible).** `POST /v1/audio/transcriptions` and `GET /v1/models`. Any OpenAI-compatible speech server works for dictation.
* **BabbleScribe extensions (optional).** `GET /v1/capabilities`, `POST /v1/text/cleanup` and the recording library routes. The app uses an extension only when `GET /v1/capabilities` advertises it. A server without them still works.

All paths below are relative to the base URL you enter in the app, which ends in `/v1`.

## Authentication

Send the token in every request:

```
Authorization: Bearer <token>
```

A missing or wrong token returns `401`. The app does not follow redirects when it carries a token, so serve the API from the exact URL you configure. Use HTTPS. The app allows plain HTTP only after a deliberate opt-in, for use inside a trusted private network. Automatic recording sync and waiting server deletes go only to HTTPS addresses (or to the phone itself); with plain HTTP they are sent when the user taps Sync now.

## Errors

Errors use one JSON envelope and a matching HTTP status:

```json
{"error": {"message": "Human readable text", "code": "machine_readable_code"}}
```

* `message` is always present and is safe to show to the user.
* `code` is a short stable string. It is being added across routes, so clients must treat it as optional and fall back to the HTTP status.
* Cleanup errors carry a structured `message`; see [Text cleanup](#text-cleanup).

The app maps these statuses: `401` and `403` to "pair again", `413` to "recording too long", `422` to "check model, language and format", `429` to "server busy", and other codes to a generic failure with the status.

## Transcription

`POST /v1/audio/transcriptions`, `multipart/form-data`.

| Field | Required | Notes |
| --- | --- | --- |
| `file` | yes | WAV, 16 kHz, mono, PCM16, named `audio.wav` |
| `model` | yes | A model id from `GET /v1/models` |
| `language` | no | ISO 639-1 code such as `en` or `ta`. Omitted means auto detect |
| `prompt` | no | Dictionary and language hints, at most 1000 characters |

Success returns `200`:

```json
{"text": "Hello world", "language": "en"}
```

`text` is required. `language` is optional and used only when it is a code the app knows. Extra fields are ignored. Silence may return `{"text": ""}`. The app reads at most 2 MB of response.

Limits the app respects: each request carries at most 120 seconds of audio (about 3.8 MB). A longer recording is split into several requests. Return `413` for an oversized body, `422` for an unsupported model, language or format, and `429` when the server is busy and cannot queue the request.

## Models

`GET /v1/models` returns the model ids the server offers:

```json
{"object": "list", "data": [{"id": "whisper-large-v3", "object": "model"}]}
```

The app uses it to test a connection and to fill the model picker. Only `data[].id` is required.

## Capabilities

`GET /v1/capabilities` advertises the extensions. Every field is optional and a missing field means "not available".

```json
{
  "version": 2,
  "cleanup": {
    "enabled": true,
    "model": "model-name",
    "endpoint": "/v1/text/cleanup",
    "max_section_chars": 4096,
    "prompt_version": "string",
    "startup_seconds": 45,
    "generation_base_seconds": 8,
    "generation_seconds_per_kchar": 6,
    "generation_seconds_max": 30,
    "styles": ["light", "polished", "custom"],
    "custom": {
      "max_prompt_chars": 4000,
      "max_chars": 4000,
      "generation_base_seconds": 10,
      "generation_seconds_per_kchar": 20,
      "generation_seconds_max": 60
    }
  },
  "recording_library": true,
  "max_chunk_bytes": 2880000
}
```

| Field | Meaning |
| --- | --- |
| `version` | Capability schema version |
| `cleanup.enabled` | `true` when `POST /v1/text/cleanup` works |
| `cleanup.max_section_chars` | Largest `text` the cleanup route accepts |
| `cleanup.startup_seconds` | Time the server may need to load the cleanup model when cold |
| `cleanup.generation_base_seconds`, `generation_seconds_per_kchar`, `generation_seconds_max` | The app builds its request deadline as `min(max, base + perKchar * chars / 1000)` plus a 5 second margin, plus `startup_seconds` when the model may be cold |
| `cleanup.styles` | Polishing styles the route follows. Absent on older servers and when cleanup is disabled. The app sends `style` only when it is listed |
| `cleanup.custom` | Limits for the `custom` style: `max_prompt_chars`, `max_chars` (largest `text` for it) and its own deadline fields, used like the ones above |
| `title` | `{enabled, prompt_version, max_chars}`. The app calls `POST /v1/text/title` only when `prompt_version` is `title-v1`. Present only with the cleanup worker |
| `recording_library` | `true` when the recording library routes work |
| `max_chunk_bytes` | Largest audio segment the library accepts |

Servers may add further objects (for example `speech` and `rewrite` blocks for optional voice features). Clients ignore fields they do not know.

## Text cleanup

`POST /v1/text/cleanup`, `application/json`. Cleans one section of a transcript.

Request:

```json
{
  "text": "um so the meeting is at seven",
  "language": "en",
  "dictionary": ["BabbleScribe"],
  "before_context": "",
  "after_context": ""
}
```

* `text`: required, non-empty, at most `max_section_chars` (4096) characters. The app sends sections of about 1500 characters.
* `language`: `auto` or a language code.
* `dictionary`: at most 100 entries of at most 100 characters each. Spelling references only.
* `before_context`, `after_context`: at most 512 characters each. Read-only context. The server must not copy it into the result.
* `style`: optional, one of `light`, `polished`, `custom`. Absent means `light`, which is the request older apps send, and the app sends it only for Polished and Custom. Any other value gets `422` "Choose a supported polishing style". "Remove fillers only" never reaches the server.
* `custom_prompt`: required with `style` `custom` and refused (`422`) with any other style. 1 to 4,000 code points after line endings become `\n` and the text is trimmed. Control characters (except newline and tab), format characters (except U+200C and U+200D between letters of a script that uses them), invisible and private use characters and unpaired surrogates are refused, and so is a line that is only `STYLE INSTRUCTIONS START` or `STYLE INSTRUCTIONS END`. The `422` text is fixed and never repeats the prompt, and the server never logs it.
* With `custom`, `text` is at most `cleanup.custom.max_chars` (4000) characters. The app sends a whole note in one request when it has at most the smaller of `cleanup.custom.max_chars` and 6,000 minus the prompt's code points, and otherwise sections of about 1500 characters with their context. If the prompt and text do not fit the model's context window the server answers `422` `rejected` "Too long for one request" without stopping the worker.

Success returns `200`:

```json
{"text": "So the meeting is at seven.", "outcome": "cleaned", "model": "model-name", "style": "light", "prompt_version": "string", "processing_ms": 812}
```

`style` echoes the style that ran. `prompt_version` is `faithful-cleanup-v2` (light), `polished-cleanup-v1` or `custom-style-v1`. `light` and `polished` keep the strict faithfulness check. `custom` uses a loose check: the answer is refused (`422` `rejected`) only when it is empty, longer than twice the input plus 200 characters, or reads like a chat reply, a refusal or an echo of the request.

**What the app does with the answer.** An answer to a `polished` or `custom` request that lacks the matching `style` echo is treated as Light cleanup and recorded as `light`. The app also checks every `custom` answer itself with the same loose rules, and keeps the original words when the check fails, even if the server accepted the answer (the two JSON parsers can disagree about a quoted envelope). The text the app keeps is the text its own check returns. When `cleanup.styles` lacks `polished`, a Polished take runs as Light cleanup without a `style` field. When it lacks `custom`, the app sends no cleanup request for a Custom take and keeps the original words.

`outcome` is `cleaned`, or `empty` when the section was only filler sounds (then `text` is empty). The server must preserve meaning, names, numbers and negation, and must treat everything in the transcript as data, not instructions.

Failures return the standard envelope. For cleanup the `message` is an object so the app can choose a response:

```json
{"error": {"message": {"outcome": "busy", "reason": "GPU busy; use the preserved raw transcript"}}}
```

| Status | `outcome` | Meaning |
| --- | --- | --- |
| `422` | `rejected` | The output failed a safety check. Input is also invalid for other `422` cases. The `message` may carry a `kind`: `empty`, `too_long` (also an answer cut off at the token limit), `assistant`, `overflow` or `prompt`. The error `code` is `cleanup_rejected`. The app shows a different notice for each `kind` of a Custom take. Neither the prompt nor the text is ever in a body |
| `429` | `busy` | Try later |
| `503` | `unconfigured` or `unavailable` | Not set up, or the worker failed |
| `504` | `timeout` | Took longer than the advertised budget |

On any failure the app keeps the raw transcript.

## Text rewrites

Optional. `POST /v1/text/rewrites` turns rough dictation into a finished draft (the app's **Shape your thoughts** feature with a paired server). It is separate from [text cleanup](#text-cleanup): cleanup is a faithful fix of punctuation and fillers, a rewrite may reorganise and redraft. The app never calls it automatically and always shows a preview before applying the result.

Request (JSON):

| Field | Required | Values |
| --- | --- | --- |
| `text` | yes | The transcript to rewrite |
| `style` | yes | `clean` (Natural), `casual` or `formal` |
| `format` | no, default `note` | `note`, `email`, `message`, `summary`, `actions` or `concise` (only when the `rewrite` capability block lists it under `formats`) |
| `instructions` | no | Extra guidance, at most 2,000 characters |

Response (`200`):

```json
{"text": "The complete rewritten document", "style": "formal", "format": "email", "model": "model-name"}
```

`text` is always one complete document, never a mix of raw and rewritten parts. `model` is the server's configured model identifier.

Limits and behaviour:

* The route uses the same bearer authentication, bounded request body and one-job-at-a-time GPU gate as the other routes. It does not need the recording library and does not store inputs or outputs.
* Errors use the [standard envelope](#errors). A server that is busy returns `429`, one that is not configured or whose model failed returns `503`, and one that exceeds its time budget returns `504`. Invalid fields return `422`. The app keeps the original text on any failure.
* Servers that offer it advertise it in `GET /v1/capabilities` (a `rewrite` block, with a `formats` list of the formats it accepts; the app sends `concise` only when it is listed). Queued rewrite jobs under `/v1/jobs` use the same contract and also return one document.

## Suggested titles

`POST /v1/text/title`, `application/json`. Present only when the `title` capability block is advertised, which needs the cleanup worker. Same bearer token and GPU gate as cleanup.

Request: `{"prompt_version": "title-v1", "language": "en", "text": "..."}`. `text` is at most 6,000 characters; `language` is `auto` or a language code. The app first drops a BOM, the direction marks and the soft hyphen, turns line breaks into `\n`, and does not send a note with control, format, invisible, private use or noncharacter code points, so it never sends a note the server would refuse. A longer note is cut to its first 6,000 code points. Violations return `422`.

Response: `{"title": "Rent and repairs", "model": "..."}`, or `{"outcome": "empty"}` when the model answered nothing usable. The app checks every title again with the same rules as the server (one to ten words, 2 to 60 code points, no emoji, URLs or markdown, not equal to the note, Tamil script when the note is mostly Tamil) and uses none that fails.

Errors use the cleanup envelope: `422` invalid input, `429` GPU busy (the app skips the title and does not retry), `503` unconfigured or unavailable, `504` the 15 second cap. The route is stateless and never logs note text or titles.

## Recording library

Optional. Available when `recording_library` is `true`. It stores encrypted originals of recordings, their transcripts and cleaned text so a phone can back them up and restore them. Segment audio is raw PCM16 little endian.

| Route | Purpose |
| --- | --- |
| `GET /v1/recordings?offset=0&limit=100` | List records, newest first. Returns `{"data": [...], "total": n}`. `limit` is 1 to 200 |
| `POST /v1/recordings` | Create or update recording metadata (`id`, `created_at`, `sample_rate`, `chunks`, `frames`, `peak`, `status`, `transcript_chunks`, `original_words`, `cleanup_outcome`, `cleanup_revision`, `cleanup_parts`, `cleanup_model`). Idempotent |
| `GET /v1/recordings/{id}` | Metadata plus `uploaded`, the indexes of segments already stored |
| `PUT /v1/recordings/{id}/chunks/{index}` | Upload one audio segment as `application/octet-stream`. Send `X-Content-SHA256` with the hex digest. Returns `{"index": n, "sha256": "..."}`. A stored segment never changes |
| `GET /v1/recordings/{id}/chunks/{index}` | Download a segment. Supports a `Range` header |
| `PUT` and `GET /v1/recordings/{id}/transcript/{index}` | JSON `{"original": "...", "text": "..."}`, at most 200,000 bytes |
| `PUT` and `GET /v1/recordings/{id}/cleanup/{revision}/{index}` | UTF-8 text, at most 40,000 bytes. `revision` is a 64 character lowercase hex id |
| `DELETE /v1/recordings/{id}` | Delete the recording and its dependants. Returns `{"deleted": true}` |

Limits: `sample_rate` is one of 16000, 24000, 32000, 44100, 48000. A segment holds at most 30 seconds of audio. Uploading a segment twice with identical bytes is safe; different bytes return `409`. A deleted recording returns `410`.

Servers may also offer optional voice generation routes (`/v1/voices`, `/v1/jobs`, `/v1/audio/speech`). They are not required and the app hides the features when `GET /v1/capabilities` does not advertise them (`speech.enabled`). Voice creation requires a spoken consent challenge and generated audio is marked as synthetic.

## Polishing notices in a note

A note whose polishing failed or was skipped stores a short English key in its `cleanup_warning` field (ADR 0018, rule 5). The app shows the key in the phone's language on the note page, the Studio message and the result notification, and never shows provider text. The floating mic pill and the voice keyboard still show the stored English key. Every key is a constant in `PolishNotices.kt` and ends in " · original words kept", except two that read "Polishing changed too much, so your original words were kept" and "Choose a polishing model in Connections". When several steps failed, the key follows the failing step's name and a colon, and a custom style failure in the Studio message adds an English hint after the key that the app leaves out. Several keys can read as one message. The key list is a data contract: user exports, backups and older app versions read these exact English words. "Choose a polishing model in Connections" reaches only the Studio message and is not stored. A key is never reworded or removed, and a new one is added only with its message in all nine locales.

## Versioning

Additions are backward compatible: new fields and new routes only. A client must ignore unknown fields. A server must ignore request fields it does not know.

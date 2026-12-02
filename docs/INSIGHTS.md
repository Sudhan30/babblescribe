# Personal Insights

BabbleScribe 0.6.0 adds a dedicated **Insights** screen. Open it from the
**This week** card on Home. The large record button remains in the bottom bar.

Choose **This week**, **30 days** or **All time**. The screen shows original words,
saved takes, known recording time and active days. Weekly comparisons use the
same point in the previous Monday–Sunday week. The 30-day comparison uses an
equivalent earlier calendar window. Dates follow the phone's timezone. Future
timestamps are excluded. Lifetime totals include older notes even though the
lifetime chart displays only the last twelve months.

Tap activity bars or use the Previous/Next buttons to inspect a day or month.
Future days in the current week are labeled Upcoming. Insights opens from the
This week card on Home, and it is the one place to set the weekly goal. Current and longest streaks use all available history; a current
streak may end yesterday while today is still in progress. Best day uses the
selected range.

## Language, setup and source views

- **Language hints** combine recognizer reports and writing scripts. A mixed take
  may appear under multiple headings. Latin script does not establish English;
  the bars represent takes containing a hint, not exclusive language percentages.
- New saved takes retain the requested language and actual recognizer-reported
  language separately. A request/report disagreement is not an accuracy score;
  forcing a language can itself cause the recognizer to report that language.
  Comparisons require both an explicit supported selection and a recognizer report.
- **Speech setups** group the configured provider display name and model ID.
  Typical speech wait is a median over measured samples. Clip length, model
  startup, network conditions and sample size affect comparisons. Setup names
  are local display metadata, not proof of where a model is hosted.
- **Where you dictate** separates in-app recordings and the floating mic. New
  takes also record phone versus remote execution explicitly. Older records show
  Not recorded rather than guessing from their provider names.

## Pace and timing

Words per recorded minute is `60000 × original words / recording milliseconds`,
using only notes with a known positive duration. It includes pauses; it is not
active speaking speed or fluency. Missing durations do not add words to the pace
numerator.

New successful saved dictations record speech-stage elapsed time with a monotonic
clock. In-app timing includes model creation/loading when needed, audio encoding,
network and response handling. Floating-mic timing starts once captured audio is
ready for transcription. These are app processing waits, not GPU-only compute
benchmarks or exact release-to-clipboard latency.

The in-app recorder also measures optional text-stage wait, including a failed
polishing attempt when the original transcript is retained. Floating-mic text-stage
timing is not recorded in this version. Old entries have missing timing, not zero
latency. Failed or discarded speech requests are not saved, so these measurements
do not establish an overall success/failure rate. A retry's timing describes its
successful attempt, not the time spent on earlier failures or deciding to retry.

You can enter your own typing pace to see a **typing equivalent** for the selected
word total. No typing baseline is assumed. This is an estimated typing duration,
not measured time saved; it omits review, editing and processing. The optional
baseline stays on this phone and is excluded from the backup preference allowlist.

## Privacy and count consistency

Insights are calculated on-device from encrypted saved history. No analytics
server or additional model request is used. Private and unsaved takes are absent.
Deleting a note removes its contribution. Final-text edits and automatic polishing
do not increase original word totals. The text-changed count includes both and
must not be presented as human corrections or recognition error.

Copy/share summary includes period, aggregate counts, recorded time, current
streak and language-hint counts. It excludes transcripts, provider/model display
names, account details, keys and endpoints. Sharing opens Android's chooser.

Timing, language-provenance and execution metadata stay in each note's encrypted
payload and travel with an explicitly created encrypted backup. Older backups
remain readable. Restoring the same content with richer optional analytics
metadata enriches missing fields without creating duplicate notes. Existing
metadata wins when both copies contain a value. Conflict-copy fingerprints omit
optional analytics fields so adding timings does not create another conflict copy.
Actual conflicting text edits still follow the backup's existing preserve-both
policy; those extra notes contribute to history-derived statistics as documented.

## Validation

Tests cover timezone boundaries, future entries, same-point comparisons, ID
deduplication, mixed-language overlap, original versus edited word totals,
duration-weighted pace, missing and zero timings, streak grace, lifetime chart
scope, private summary contents and backup metadata enrichment. Native-rendered
UI tests exercise navigation, range switching, clipboard/share and typing-pace
editing. Screenshots use synthetic notes and generic setup names.

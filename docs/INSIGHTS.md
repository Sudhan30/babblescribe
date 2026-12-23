# Personal Insights

BabbleScribe 0.6.0 adds a dedicated **Insights** screen. Open it from the
**This week** card on Home. The large record button remains in the bottom bar.

Choose **Week**, **Month**, **Year** or **All**, and step back through earlier
periods. The screen leads with one sentence, the time saved estimate or the words
dictated when there is no honest time to give, followed by original words, saved
notes and recording time. A running period is compared with the same point of
the previous one. Weeks start on Monday. Dates follow the phone's timezone.
Future timestamps are excluded. The layout and every definition are in
[designs/insights.md](designs/insights.md).

Tap activity bars or use the Previous/Next buttons to inspect a day or month.
Future days in the current week are labeled Upcoming. Insights opens from the
This week card on Home, and it is the one place to set the weekly goal.

The current streak sits under that sentence. **Highlights** shows the longest streak,
the busiest time (from 3 notes), the longest
note and the next word milestone, plus the best day in the Year and All views.
Streaks use all available history; a current streak may end yesterday while today
is still in progress. The other rows use the selected period, except the
longest streak (all history) and the
milestone (all saved dictations).

**Your words** shows the top five, with a button for more words and phrases.

## Month and year recap

One card under the headline figures opens a recap of a month or a year. It is
there for the last full month and the last full year, and in December for the
current year "so far". December and January lead with the year. A period needs at
least 3 saved dictations and one word; with less, the card is hidden. The page
steps through the months and years that have that much.

It shows words, the time saved estimate, days with dictation, the longest streak
inside the period, the busiest time, the longest note's word count and the change
against the period before (for a year so far, against the same point last year).
A figure with no data is left out. The recap counts all your own saved
dictations, so the card is hidden while Insights is filtered. It is worked out
when you open it: nothing is stored or sent. With Save notes in history off, new
dictations are not saved, so it covers only the notes still saved.

**Share picture** draws a portrait picture in the app's current light or dark
colours and the phone's language: the period, one large figure (the time
saved, or the words when there is none), the other figures in two columns, a
bar for each day of the month or month of the year, and the app name. The
chart is captioned "Words per day" or "Words per month", has no numbers and is
left out with fewer than 3 bars to show. The preview on the page is the
picture that is sent, and its description says the chart in words. The
comparison with the period before is on the picture only when the words went
up; the page always shows it. It holds figures and the period, never note
words, titles or names. It is written to the app cache under a random name and
shared through the system share sheet with read permission for that file; no
storage permission is used. A new share removes pictures older than ten
minutes, Delete all notes removes them all, and the app removes those older
than an hour when it starts.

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

The **time saved estimate** is the time typing the timed words would take (the
polished text where polishing shortened a note), less the time
spent recording and waiting for them, and never below zero. The typing speed is
your own value, or 36 words a minute until you set one. It is not measured time
saved: checking and correcting words is not counted. You can turn it off. The
value stays on this phone and is excluded from the backup preference allowlist.

## Privacy and count consistency

Insights are calculated on-device from encrypted saved history. No analytics
server or additional model request is used. Private and unsaved takes are absent.
Deleting a note removes its contribution. Final-text edits and automatic polishing
do not increase original word totals. The text-changed count includes both and
must not be presented as human corrections or recognition error.

Copy/share summary includes period, aggregate counts, recorded time, the time
saved estimate with its typing speed, current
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

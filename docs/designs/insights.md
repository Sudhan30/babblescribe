# Insights: tell the person something

Status: built. Scope: figures from data the app already stores. No new stored data, permission, network call or privacy change.

## Aim

Opening Insights should answer "how am I doing?" without a tap. The screen leads with a few findings, and detail stays behind **More details**.

## Layout

1. Range, period and filters (unchanged).
2. Four figures: Words, Notes, Spoken, **Saved (estimate)**. One line under them states the assumed typing speed; the full definition sits in More details.
3. Activity chart.
4. Weekly goal (week view, no filter).
5. **Highlights**: current streak, best day (Year and All only, because Week and Month name it over the chart), busiest time, longest note, next word milestone.
6. **Your words**: the top five. One button shows up to fifteen words and the phrases.
7. More details: the weekday and time grid (moved here), vocabulary, pace and length, polishing, languages, setups, where you dictate, processing.
8. Share.

The Rhythm section is gone: Highlights replaces it.

## Definitions

| Figure | Definition |
|---|---|
| Saved (estimate) | `max(0, timed words * 60000 / typing speed - recording time - waiting time)`, all in milliseconds, over the whole view |
| Timed words | Original words of notes that have a recording time. Other notes are left out of both sides |
| Waiting time | Speech wait plus text stage wait, where measured. An unmeasured wait counts as zero |
| Typing speed | The person's own value, or 36 words a minute, a rounded published average for typing on a phone. Never presented as measured. The person can turn the comparison off |
| Current streak | Days in a row with a saved note, ending today or yesterday, across all history that matches the filters |
| Busiest time | The weekday and four hour block with the most words in the period, in the phone's time zone |
| Longest note | The note with the most original words in the period. A tap opens it |
| Next milestone | The first of 1,000, 5,000, 10,000, 25,000, 50,000, 100,000, 250,000, 500,000, 1,000,000, then each further million, above the words in all saved notes |

Waiting time is subtracted so the estimate errs low. Checking and correcting words is not measured, and the note in More details says it is not counted.

The milestone is hidden when a filter is on or a past period is shown, because it counts everything saved. Deleting notes lowers it.

The copied or shared summary adds the time saved and the typing speed it assumes. It still holds counts only.

## Limits

* Words are split by the phone's word breaker. For scripts written without spaces, the count and so the estimate are rougher.
* An accurate comparison would need the person's own typing speed, which the app does not measure.

## Rejected

| Idea | Why |
|---|---|
| Rank against other people | The app has no one else's data, and any rank would be invented |
| Badges and awards | Noise. One quiet milestone line is enough |
| Breakdown by the app typed into | The app name is never stored |
| Speaking style or personality labels | A guess about a person, presented as fact |
| Accuracy score | No correct text exists to score against |
| Recap notifications | The app sends none for Insights |
| Saving daily totals to survive deletions | New stored data, and deleting a note should remove its share |
| Image cards, month and year recaps | Possible later. They need their own design |

# Insights: tell the person something

Status: built. Scope: figures from data the app already stores. No new stored data, permission, network call or privacy change.

## Aim

Opening Insights should answer "how am I doing?" without a tap. The screen leads with a few findings, and detail stays behind **More details**.

## Layout

1. Range, period and filters (unchanged).
2. **Headline**, in the page's largest text: the time saved in one sentence, the current streak, and one small line with the assumed typing speed. A tap changes the speed when a time is shown.
3. Three figures: Words, Notes, Spoken.
4. **Highlights**: longest streak, best day (Year and All only, because Week and Month name it over the chart), busiest time, longest note, next word milestone.
5. Activity chart.
6. Weekly goal (week view, no filter).
7. **Your words**: the top five. One button shows up to fifteen words and the phrases.
8. More details: the weekday and time grid, vocabulary, pace and length, polishing, languages, setups, where you dictate, processing.
9. Share.

The Rhythm section is gone: the headline and Highlights replace it.

### Page order and emphasis

Decided 2026-12-21: the owner delegated the decision. The page opens with one plain answer instead of a row of equal figures.

* **Sentences:** whole strings for this week, this month, this year, all time and a past period (which drops "this"). No language builds them from parts.
* **No honest time:** when the comparison is off, nothing has a recording time or the saving is under a second, the headline gives the words dictated. It never shows zero seconds, and the speed line is left out.
* **Empty period:** a title, a sentence and one action (record, clear the filters, or return to the current period). No figures and no headline. A current streak that is still alive stays in view.
* **Filtered view:** the note saying so comes above the headline.
* **No words:** a view whose notes hold no words has no headline.
* **Durations:** seconds are dropped from ten minutes up.

## Month and year recap

Added after the first build. Where the card sits, which periods it offers and what it shows are in [INSIGHTS.md](../INSIGHTS.md), under Month and year recap. Every figure comes from the same calculation as the rest of the page, over one month or year.

## Definitions

| Figure | Definition |
|---|---|
| Saved (estimate) | `max(0, timed words * 60000 / typing speed - recording time - waiting time)`, all in milliseconds, over the whole view |
| Timed words | Words of notes that have a recording time. A note that polishing changed counts the shorter of the original and the polished text. Other notes are left out of both sides |
| Waiting time | Speech wait plus text stage wait, where measured. An unmeasured wait counts as zero |
| Typing speed | The person's own value, or 36 words a minute, a rounded published average for typing on a phone. Never presented as measured. The person can turn the comparison off |
| Current streak | Days in a row with a saved note, ending today or yesterday, across all history that matches the filters |
| Longest streak | The longest run of days with a saved note in all history that matches the filters, whatever period is shown |
| Busiest time | The weekday and four hour block with the most words in the period, in the phone's time zone. Shown from 3 notes |
| Longest note | The note with the most original words in the period. A tap opens it |
| Next milestone | The first of 1,000, 5,000, 10,000, 25,000, 50,000, 100,000, 250,000, 500,000, 1,000,000, then each further million, above the words in all saved dictations. Meetings and shared audio are not counted |

Waiting time is subtracted, and words that polishing removed are not counted. Checking and correcting are not measured, so the real saving can be lower. The note in More details says checking is not counted.

The milestone is hidden when a filter is on or a past period is shown, because it counts every saved dictation. Deleting notes lowers it.

The copied or shared summary adds the time saved and the typing speed it assumes. It still holds counts only.

## Limits

* Words are split by the phone's word breaker. For scripts written without spaces, the count and so the estimate are rougher.
* Your words and Vocabulary use the same breaker for those scripts and list no phrases for them.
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

# Personal dictionary

One entry per line: the spelling you want, then optionally `|` and the ways it gets misheard ("sounds like"), separated by commas. For example `Kavya | Kavia, Kaavya`.

## What happens to your words

| Speech step | Sounds-like spellings replaced on this phone | Your words sent or loaded as hints |
|---|---|---|
| This phone, Parakeet 0.6B | Yes | Yes, loaded on this phone |
| This phone, any other model | Yes | No |
| Your GPU server, OpenAI, Groq, OpenRouter, a custom service | Yes | Yes, as many as fit in 128 bytes |
| ElevenLabs, Deepgram, Sarvam, Google Gemini | Yes | No |

Polishing connections and the on phone polishing model also get your words, as a spelling reference. The sounds-like spellings are never sent or loaded as hints anywhere: they are mistakes, and a hint would make them more likely.

## How replacing works

It runs once, after speech is turned into text and before polishing, for the Recorder, voice keyboard, floating mic, meetings and shared audio. Then snippets are expanded and voice commands are read from the corrected words. A saved note keeps the recognised words as its original version.

* Only spellings you saved are replaced. There is no guessing by likeness or sound.
* Case is ignored. The result is your word exactly as you wrote it. A word already in the right spelling is left as it is, even in another case.
* Whole words and whole phrases only. A phrase is not matched across punctuation or lines. Web and email addresses are left alone. Possessives and endings after an apostrophe stay (`Kavia's` becomes `Kavya's`); `don't` is not split.
* The longest spelling wins, and a replacement is never replaced again.
* A spelling that differs from your word by a negation is never replaced. The dictionary refuses to save it; one that arrives in a backup stays saved and does nothing. The editor checks only the lines you add or change.
* What counts as a negation: English forms (`no`, `not`, `can't`); the main negative words of Spanish, French, Italian, Portuguese, Russian and Turkish; common Japanese, Chinese and Thai negative pieces wherever they stand; and whole words or endings in some Indian scripts, Arabic and Sinhala.
* This check has limits. Turkish verb endings (geliyorum, gelmiyorum) are not caught. Some words that are also common names or prepositions are left out, among them sin, sans, sem, senza, nada, mai, ni, nulla, niente, nadie, rien, ничего, никто, ninguém, nessuno, aucun, ninguno and nenhum. A spelling that holds a separate "no" or "not" (`Nokia | no kia`) is refused. A name that holds one of the Japanese, Chinese or Thai pieces (`富士 | 不二`) is refused too.
* A spelling over 100 characters or with no letter (a word of yours may be a number, such as `911`), an eleventh spelling of one word, and a word that would call a snippet are not used.
* Straight and curly apostrophes match each other.
* Text added from another app is saved as one word or phrase, never as spellings to replace.
* A snippet cue or trigger you said is left alone, and a take is left unchanged when replacing would create or break a voice command.
* Chinese, Japanese, Thai, Lao, Khmer and Burmese are written without spaces, so a word is also taken to end where the script changes (a katakana name before a hiragana particle), for spellings of two characters or more. Inside a run of one script nothing is replaced, which means a Chinese name is replaced only next to punctuation, spaces or other scripts.
* In languages that add endings straight onto a word (Tamil, Korean, Russian), only the exact saved form matches. Save each form you need.

## Corrections you can save

When you fix a misheard word in a transcript and tap Save (Save changes in a note, or Save as note in the Recorder), BabbleScribe can offer to add the corrected spelling to your dictionary.

### What is offered

* Only words you changed, found by comparing the text before and after the save. A rewrite is not a correction: more than three changed places, or a changed stretch over 400 words, offers nothing.
* Only spellings that look like a term: a capital letter that is not just the start of a sentence, a digit, a letter outside basic Latin (Tamil included), or an inner symbol such as the hyphen in Wi-Fi. A case only fix counts for "iPhone" or "NASA", not for "Paris". Web and email addresses are skipped, and so is a spelling already in your dictionary.
* A change that adds or removes a negation (is to isn't, வருவேன் to வரமாட்டேன்) and a contraction fix (its to it's) are never offered. A note with snippet expansions is not mined, and nothing is offered right after a version switch, a rewrite or an applied draft.
* At most three offers per save, and none from a Private session or an incognito field.

### What you control

* Nothing is saved until you tap Add (or Save in Edit). Not now closes the card and changes nothing.
* Edit lets you change the term and shows the exact line that will be saved. "Also save the misheard spelling as how it sounds" is off by default, because from then on that spelling is always replaced, which is wrong when it is also a real word.
* If the same term exists in a different case, you are asked to replace it; its sounds-like spellings are kept.
* A spelling that already belongs to another entry, a dictionary over 100,000 characters, a term with more than 10 sounds-like spellings, a `|`, a comma in a sound-alike, or a line break is refused with a message.

The dictionary lives on this phone; your words go only to the connections you chose. Backups carry it in `preferences`.

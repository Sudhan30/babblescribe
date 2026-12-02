# Dictionary corrections

When you fix a misheard word in a transcript and tap Save (Save changes in a note, or Save as note in the Recorder), BabbleScribe can offer to add the corrected spelling to your dictionary.

## What is offered

* Only words you changed, found by comparing the text before and after the save. A rewrite is not a correction: more than three changed places, or a changed stretch over 400 words, offers nothing.
* Only spellings that look like a term: a capital letter that is not just the start of a sentence, a digit, a letter outside basic Latin (Tamil included), or an inner symbol such as the hyphen in Wi-Fi. A case only fix counts for "iPhone" or "NASA", not for "Paris". Web and email addresses are skipped, and so is a spelling already in your dictionary.
* A change that adds or removes a negation (is to isn't, வருவேன் to வரமாட்டேன்) and a contraction fix (its to it's) are never offered. A note with snippet expansions is not mined, and nothing is offered right after a version switch, a rewrite or an applied draft.
* At most three offers per save, and none from a Private session or an incognito field.

## What you control

* Nothing is saved until you tap Add (or Save in Edit). Not now closes the card and changes nothing.
* Edit lets you change the term and shows the exact line that will be saved. "Also save the misheard spelling as how it sounds" is off by default, because a wrong spelling saved as a sound-alike makes it more likely, and on cloud speech it uses the 128 byte hint budget.
* If the same term exists in a different case, you are asked to replace it; its sounds-like spellings are kept.
* A spelling that already belongs to another entry, a dictionary over 100,000 characters, a term with more than 10 sounds-like spellings, a `|`, a comma in a sound-alike, or a line break is refused with a message.

The dictionary lives on this phone; hints go only to the connections you chose, as before. Backups carry it in `preferences`.

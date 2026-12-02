# Snippets

A snippet is a short phrase you say (the trigger) that stands for longer text (what is inserted), such as an address or a meeting link. Manage them in Settings, Dictation, Snippets.

## Saying one

* **Inside a sentence:** say your cue word, then the trigger. With the default cue "snippet", "Here is the link, snippet my meeting link, thanks" inserts the saved link where you said it.
* **As the whole take:** say only the trigger (the cue is optional). The result is the saved text exactly.
* Anything else is never replaced. "I sent my meeting link yesterday" stays as you said it.

## Rules the screen enforces

* A trigger is 2 to 60 characters and up to 8 words, and may not be only digits or punctuation.
* A trigger may not contain your cue word or your voice command phrase, and two snippets may not share a trigger.
* The saved text is up to 4,000 characters and may not contain your voice command phrase, because it could run as a command. The same applies to text that would be read as a command once it is inserted.
* You can keep 200 snippets. Changing the cue checks every snippet and refuses a cue that would collide.
* When one trigger starts another, the longer one wins. A one word trigger replaces a take that is only that word.

## Privacy

Snippets live in one encrypted file on the phone and are not part of History. They leave the phone only inside a backup you turn on, in its encrypted file, never in the clear. Expansion happens on the phone after polishing, so your speech and polishing connections only ever receive the words as you spoke them. The voice keyboard never expands in an incognito field; the floating mic cannot tell an incognito field apart and may expand there. The Try it box runs on the phone and sends and saves nothing.

## Undo

Studio shows how many snippets a take used, with Show as spoken to put back the words you said. In a note, the earlier text stays in Versions.

## Backups

A backup file carries your snippets and cue in a separate `snippets` part of the encrypted file, only when you have snippets or a cue of your own. Restore merges them when you tick the preferences box: a trigger already on the phone is kept as it is, the others are added if they pass the same rules as a save, and repeating a restore adds nothing. The result says how many were added and how many were kept. A damaged `snippets` part is dropped on its own and the notes still restore. Older versions ignore the part.

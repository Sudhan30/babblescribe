# Play accessibility declaration: floating mic disclosure

Paste the text below into the Play Console accessibility declaration so it matches the in app disclosure (`AccessibilityDisclosure.VERSION` 5).

Changed in version 5: the paragraph about reading around each paste now says the read is also used to add a space before your dictated words when needed. Decided on 2026-12-22 (the owner delegated the decision).

Changed in version 4: the voice command paragraph now names the writing connection and the paired server fallback. It no longer says "on your phone", because no text model on the phone handles commands.

Source of truth: the `a11y_disc_*` and `a11y_command_recheck` strings in `app/src/main/res/values/strings.xml`. `AccessibilityDisclosureTest` checks that the title, every paragraph and both buttons below equal what the dialog renders in English, so this file cannot drift. If that test fails, fix this file.

## Title

Turn on the floating mic?

## Disclosure text

BabbleScribe uses Android's Accessibility service only for the floating mic. It is not an accessibility tool for people with disabilities.

It can see which app is in front, which text field is focused and whether your keyboard is showing, so the mic can appear over text fields.

It reads the text of the focused field just before and just after each paste, to add a space before your dictated words when needed and to check they landed so Undo can be offered, and again if you tap Undo, before it removes exactly those words. It also reads it to replace it for a voice command.

If you turn on voice commands, it also reads the field's text and sends it, with your spoken instruction, to your writing connection: your server or a cloud connection. If you have not chosen one, it goes to your paired server.

It skips fields that apps mark as passwords.

Apart from voice commands, what it sees on screen stays on your phone and is not saved. No data is used for ads or analytics.

If you decline, the voice keyboard works without Accessibility.

For a voice command, BabbleScribe checks the same field again before replacing it. It keeps only a temporary hash for this check. If you edited the text while the command ran, your edits stay and the result is copied to the sensitive clipboard.

## Buttons

Agree and open settings

No thanks

## Prompt for people who already had the floating mic on

Title: Keep the floating mic on?

It shows the same paragraphs above. Its buttons are Agree and Turn it off.

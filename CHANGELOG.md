# Changelog

Short, human "what's new" notes per release. Add a new `## X.Y.Z` section at the top before bumping
`versionName` in `app/build.gradle.kts`.

Entries are user-facing only: fixes, bugs, improvements and features. No internal or process notes
(CI changes, release cleanup, repo housekeeping). If it would mean nothing to someone who just installed
the app, it does not belong here.

## Unreleased

* Fixed: on Android 14 and older the app now draws behind the status and navigation bars like it does on newer phones, and in landscape nothing sits under the camera cutout or the side navigation buttons.

## 0.36.0: Steadier dictation and safer sync

* Changed: recordings now sync to your paired server even when speech runs on your phone, including most already on your phone. The first sync can be large and may use mobile data. Turn it off in Settings, Advanced, My GPU server.
* Changed: automatic sync now needs an https server address. With a plain http address, recordings and server deletes wait until you tap Sync now.
* Changed: with a server on an http address, the app now contacts it only when you tap something that uses it, so it may offer actions the server does not have.
* Changed: audio left from notes you deleted in an older version stays on your phone. If you choose Keep for it, it can sync to your server too.
* Improved: restoring from your server and Sync now carry on when you leave the screen, without freezing it, and a restore stops before the phone runs out of space.
* Improved: turning off Sync saved recordings now also stops a long upload that is already running.
* Improved: My GPU server now says when automatic sync is waiting for your OK, and why Sync now had nothing to send yet.
* Improved: failure messages use plain words and no longer show technical details such as a server address.
* Improved: a setup code that turns on plain http now says so.
* Improved: more hidden characters are removed from text before it goes to another app.
* Improved: on Android 12 and newer, BabbleScribe's dialogs, sheets and menus now hide most floating windows from other apps.
* Improved: on Android 11, some buttons, such as delete or send, now say why a tap did nothing when another app covers them.
* Improved: buttons, sliders, progress bars, menus and the audio player have a cleaner, matching look.
* Fixed: voice commands run only when your command phrase was recognised, not when polishing wrote it, and a longer word that only starts with your phrase no longer counts.
* Fixed: a very long answer to a voice command, or a failed copy, no longer closes the app.
* Fixed: a very long or malformed answer from a speech or writing service no longer leaves the app stuck.
* Fixed: a polishing or rewrite request is no longer silently sent a second time after a connection drops.
* Fixed: when a text is too long for the phone to copy or share, the app now says so.
* Fixed: long dictations no longer get a line break every 30 seconds, and repeat fewer words where those parts meet, including in Chinese and Japanese.
* Fixed: words said again after a long silence are no longer dropped.
* Fixed: after you continue an interrupted recording, the times of its transcript parts stay in step.
* Fixed: Retry now works after you replace a connection's API key, if the service, address and model are unchanged, and asks the earlier services in your speech flow again.
* Fixed: starting a meeting is no longer refused after a finished voice keyboard dictation.
* Fixed: resuming a meeting sends audio only when your setup matches what the screen showed, and a resumed transcript is no longer marked as made on this phone when something else wrote part of it.
* Fixed: on the voice keyboard, Backspace works after moving from a field with selected text, and the first mic tap records after a recording ended by itself.
* Fixed: a very long Enter key label from another app no longer crowds the voice keyboard.
* Fixed: a voice archive exported while a recording is still being transcribed or polished can be restored, and partly polished recordings keep their polished parts.
* Fixed: a voice archive or server copy with a very long transcript or a meeting with many quick turns can now be restored, and an export that could not be restored stops and names the recording.
* Fixed: one recording that fails to upload or download no longer stops the others.
* Fixed: a recording made for another server keeps that mark after you restore a voice archive, so it is not sent to a different server.
* Fixed: the voice archive card shows your current recovery key without reopening the screen.
* Fixed: every generated speech item can now be deleted, even without your server, together with the copy made for sharing. The app says when the server may still keep a copy.
* Fixed: Delete all notes now also removes speech made with your personal voice on this phone, and its text.
* Fixed: a recording that was running when you switched off Save notes in history is now removed even if the app was stopped before it finished.
* Fixed: a leftover copy of a deleted connection's API key no longer stays on the phone.

## 0.35.1: Your recordings and notes are safer

* Changed: new recordings made with a cloud speech service now also sync to your paired server when Sync saved recordings is on (it is on by default). Turn it off in Settings, Advanced, My GPU server.
* Changed: a saved API key or server token can no longer be shown on screen. You can still replace or remove it.
* Improved: recordings are less likely to have tiny gaps when the phone is busy.
* Improved: a shown key or password is hidden again when you leave the app.
* Improved: screen readers now announce when recording starts, pauses or fails on the Recorder.
* Fixed: Sign in with OpenRouter now appears only when the connection uses OpenRouter's own address, and tells you if a new key was not kept.
* Fixed: selected text from another app that cannot be read no longer crashes BabbleScribe.
* Fixed: forgetting your server now also stops meetings, dictations and shared files that were using it. They say why and keep their audio.
* Fixed: Delete all no longer says nothing was deleted after your audio is already gone.
* Fixed: after you forget your server, Retry on a held recording names the service it will go to, and sends it on your next tap.
* Fixed: Delete all, and deleting a note, now also remove shared files that are waiting, paused or failed, so Continue cannot bring them back.
* Fixed: Delete all now finishes even if you rotate the phone while it runs.
* Fixed: forgetting your server now stops syncing with it and removes its token from deletions that are still waiting. They are sent only if you pair that address again.
* Fixed: a shared file that has not started yet now waits while Save notes in history is off, and Delete all says when a shared file is in the way.
* Fixed: a server copy you asked to delete is no longer given up on when the server answers that it cannot find the page.
* Fixed: the Delete all count now includes notes that cannot be read.
* Fixed: audio of a saved note that could stay hidden after Android closed the app now returns to the note.
* Fixed: Stop transcription now keeps the result already on screen, and asks before it throws away a recording that is not saved anywhere.
* Fixed: after you change a speech connection or key, a recording that is not saved anywhere keeps Retry, so you can put the old setting back.
* Fixed: a recording that failed but was saved now shows in Notes straight away.
* Fixed: words you put back while a save is running are no longer replaced by the saved text.
* Fixed: closing a result while it is being saved no longer brings it back or deletes audio that its note uses.
* Fixed: one note that cannot be read no longer stops Save changes on the Recorder.
* Fixed: turning Save notes in history off while you are recording no longer throws the take away. You still get the words and can retry, and it is not saved to Notes or synced.
* Fixed: turning history off while a take is being transcribed now asks before the take is dropped, and keeps Retry.
* Fixed: recording sync no longer stops at a recording marked for another server or a cloud service. Such recordings stay on this phone, the rest sync, and Sync now says how many stayed.
* Fixed: after processing stops unexpectedly, the app says your audio is in Notes only when it is there.
* Fixed: the floating mic and the voice keyboard no longer say your audio is kept in Notes, or offer to open it, when Notes does not list it.
* Fixed: Save as note works after the recording's audio was deleted from Notes.
* Fixed: speech keeps working with a server name that has two addresses when one of them does not answer, without restarting the app.
* Fixed: a very quick tap on Polish my dictation, before your phone has been checked, no longer turns polishing on without asking or tells you to set it up later when your phone is ready.
* Fixed: a note page now shows the note's current words when you come back to it, and version history keeps versions in the order they were made.
* Fixed: words you type on the Recorder stay when you leave the screen or rotate the phone.
* Fixed: words you type in a note opened from Home are no longer lost or hidden after you move between tabs.
* Fixed: leaving a connection form with typed text now asks first, and a shortcut to Settings no longer closes it.
* Fixed: after polishing fails on a take that is already saved, a new recording no longer warns about unsaved text. With your Custom style it still asks, and says why.
* Fixed: the word count on the Recorder now follows the phone's language.
* Fixed: a voice command that finishes after the screen turns off no longer changes the text field. The answer is copied instead.
* Fixed: when a voice command answer cannot replace your text because you moved on, the floating mic now says it was copied.
* Fixed: the floating mic now also refuses a password field while the app is showing the password.
* Fixed: after you rotate or unfold the phone, the floating mic stays on its edge at the height you chose.
* Fixed: a floating mic kept on the right no longer jumps to the left edge after a take.
* Fixed: when a floating mic voice command fails or is refused, the words you dictated before it are still inserted or copied.
* Fixed: a floating mic voice command in an empty field no longer treats the grey placeholder as your text, and the answer can now go into that field.
* Fixed: opening Settings from a floating mic error no longer discards the failed take. It stays until you dismiss it or start another take. Retry works unless you changed the speech connection or its key.
* Fixed: when a meeting is too long for one note, the Meeting page now says the note holds only the first part. While the full transcript without speakers is still on the phone, you can export it there.
* Fixed: finding speakers again now warns you first when it would replace that full transcript, and a meeting that already has a note stays usable if the new pass fails or is cancelled.
* Fixed: a transcript without speakers that was interrupted now carries on from where it stopped instead of sending the whole meeting again.
* Fixed: an interrupted meeting opened from Notes now says it stopped early and lets you finish it, instead of saying it is no longer on this phone.
* Fixed: after you edit a meeting note, the Meeting page now says so, Copy and Share use your edited text, and renaming a speaker no longer overwrites it.
* Fixed: going back to the Meeting page while a continued meeting is recording no longer says the meeting is not on this phone.
* Fixed: a meeting whose new pass did not finish still shows its note, with Copy, Share and Open as note, and a cut note whose full text can no longer be exported offers the transcript without speakers again.
* Fixed: restoring the same backup again no longer fails after you edit, rename or pin a restored copy. Your copy stays as it is and a failed restore says so in its window.
* Fixed: one note that cannot be read no longer hides your other notes or stops a restore. Home and Notes say how many could not be read.
* Fixed: a recovery key you already saved is no longer replaced by Create recovery key on the voice archive card or by closing an older key window.
* Fixed: closing the new recovery key window before you confirm no longer makes a different key next time, unless Android closed the app in between.
* Fixed: a copied recovery key is now cleared from the clipboard after a minute, from both buttons.
* Fixed: a voice archive export or restore keeps its progress and result when you rotate the phone or leave the Backup screen.
* Fixed: Fix punctuation, Polish and Try it now give This phone polishing enough time to finish, also when its model has to load first.
* Fixed: polishing keeps words you said such as "Here is the result:" and your own quote marks.
* Fixed: when This phone polishing returns only part of what you said, your original words are now kept and you are told.
* Fixed: Transcribe again and Retry polishing with a polishing step you choose now polish instead of saying the settings changed.
* Fixed: the status of a failed, cancelled or rejected call in Usage is now in your phone's language.
* Fixed: after you change time zone, the usage figures for today follow the new time without restarting the app.
* Fixed: the shared weekly recap now uses the right plural for each word count and writes large numbers like the rest of Insights.
* Fixed: in French, June and July now have different names in the Insights year calendar.
* Fixed: in Japanese, Chinese, Thai and other text written without spaces, Your words and Vocabulary now count words instead of whole clauses, and Your words leaves out common small words in Japanese and Chinese.
* Fixed: Insights now calls words in the Latin alphabet Latin script, instead of saying they are English when they may be Spanish, French or another language.
* Fixed: searching your notes now ignores a space before or after the words, such as the one a keyboard suggestion adds.
* Fixed: the Recorder no longer says a Private session is never uploaded. A speech service or your server still gets the audio, unless that step skips private sessions.
* Fixed: after Cancel or Undo, the voice keyboard and the floating mic no longer say the audio or words are in Notes when history is off or the session is private.
* Fixed: Insights now writes dates the way your phone's language does, so Japanese and Chinese no longer put the day or month in front of the year, and Russian names a month correctly.
* Fixed: the Insights line for a period with no words now reads as a sentence for a week too.
* Fixed: in French, the Insights comparison with a past week now reads as a sentence.
* Fixed: polishing no longer refuses correct results just because it added punctuation to text written without spaces, such as Chinese or Japanese.
* Fixed: a long note polished through a cloud connection no longer gets a line break in the middle of a sentence where two large parts meet.
* Fixed: the "Transcript ready" notification now opens the note it announces, also when a newer take exists.
* Fixed: the question about keeping the floating mic on is no longer missed when the floating mic starts after the app, or lost when you close it and Android then stops the app.
* Fixed: an edit you save on a language tab of a note stays on that tab, and Original keeps your words.
* Fixed: the word count on Home, on a note and in its versions now follows your phone's language, and a note no longer says "Polished" twice.
* Fixed: "Get a key" for Anthropic now opens its current page.
* Fixed: in Chinese, the day and time of your busiest hours now use the Chinese comma.
* New: Insights has a Month and year recap of your last full month and year, with your words, time saved, days, longest streak, busiest time and longest note.
* New: you can share the recap as a picture. It holds numbers, a chart of each day or month and the period, never your words.
* Fixed: in Japanese, polishing now has one name everywhere, 整形, including the two style names.
* Fixed: in Chinese, the app now uses Chinese punctuation and 你 throughout, and calls a count of words 词数.
* Fixed: in Italian, the Insights comparison with a past week now reads as a sentence.
* Fixed: Insights sentences that name a week, month or year now read correctly in English, Spanish, French, Italian, Portuguese and Turkish.
* Fixed: in Turkish, the Back button to Insights no longer shows a stray dot on its first letter.

## 0.35.0: Smoother dictation and notes

* Changed: if you use the floating mic, you are asked once more to agree to the accessibility explanation, because it now also says that the text around a paste is used to add a space before your words. Until you agree, dictation still works, but without that space, Undo or voice commands on existing text.
* Improved: setup goes on while the speech model downloads, practice waits until the model is ready, and the last step offers the floating mic and the voice keyboard.
* Improved: Insights now opens with an estimate of the time you saved, with your streak, busiest time, longest note and next word milestone below it.
* Improved: your dictionary's "sounds like" spellings are now corrected on your phone with every speech model, before polishing, and speech and polishing services get only the dictionary words, not the spellings.
* Improved: polishing with a cloud connection now sends a note in one request, or a few for a very long one, instead of many small parts.
* Improved: polishing on this phone or your own server now catches the common cases where a spoken correction such as "Thursday, no, Friday" came back as "Thursday or Friday", and keeps your words. This covers days, months and numbers in English.
* Improved: the Google Play version has a Rate on Google Play row in Settings, More, About, and a rating prompt that could not load is no longer lost.
* Fixed: text you typed in a note is no longer lost when you keep a tool's result, transcribe again, open another note or have a note waiting for Send, and a note no longer shows another note's words.
* Fixed: Light and Polished now refuse more replies that lost much of what you said, and keep your own words for that part.
* Fixed: tapping a bottom tab while you are on one of its pages now goes to that tab's first page.
* Fixed: a new dictation from the floating mic no longer runs into the text before the cursor, once you have agreed to the new explanation.
* Fixed: the app no longer says your keyboard's mic key opens the voice keyboard. On many keyboards you switch with the keyboard button.
* Fixed: tapping a language tab right after Save or Polish again no longer asks about unsaved changes.
* Fixed: a history page could show an empty list after a quick change.

## 0.34.0: Simple by default

* Changed: Settings is now organised around the everyday pages (Speech, Polishing, Typing and More), with expert routing, models, writing, personal voice, usage and Phone and my server only moved behind Settings, Advanced.
* Changed: the quick settings tile now says "Open to continue" when a tap can only open the app, instead of "Tap to open".
* Improved: wording is plainer and consistent across the app (My GPU server, Shared audio, Private session, Needs your OK), and in each of the eight other languages polishing now has one word, consent texts say what the English says, and Turkish no longer uses the same word for Polish and Edit.
* Improved: a connection without a recorded agreement now waits for your OK in speech, polishing, speaker labels and Suggest title, and nothing is sent to it before then.
* Improved: first run now uses the guided cloud and server paths, simplifies polishing to one switch, asks for any short sentence in practice, and moves the two languages row off the initial chooser.
* Improved: more of the app appears in your language: the Licences screen, the Google backup notification, generated speech and the dictation breakdown.
* Improved: shortened explanation text on Models, Backup, Snippets and Insights, and app content is centred within a comfortable reading width on tablets and unfolded phones while phone layouts stay full width.
* Improved: Settings, Speech now shows three route cards (On my phone, My cloud key, My GPU server) with one tap backup, guided cloud and server setup paths that ask only for your key or setup code and confirm once, and Settings, Polishing brings the switch, styles and one guided action onto one page.
* Improved: when a speech or polishing service refuses its model, the Recorder, floating mic and voice keyboard show one clear notice with a single tap to switch to another model or pick one, Retry then resends your saved recording with the new model instead of asking you to record again, and a polishing service that cannot be reached no longer reads as trouble with My GPU server.
* Improved: model lists are more complete and relevant: Gemini and Anthropic lists show every model, speech lists for OpenAI, Groq and Together show only models that transcribe, and OpenRouter models past their retirement date are hidden.
* Improved: when the on phone speech model cannot load, the app now says why: not enough free memory, or a download that needs repeating.
* Improved: Retry and Transcribe again on the phone load the speech model once instead of once per part, and finding who spoke on This phone does the same and keeps the processor awake, so a pass can finish with the screen off.
* Improved: polishing a long note no longer opens a new connection for every section.
* Improved: recording no longer waits while the app scans a large recording library.
* Improved: error and status messages across dictation, polishing, the floating mic, connection tests, Suggest title, On this phone only, model download problems, meeting speaker labels and Themes now appear in your phone's language in plain words with a clear next step, without raw error codes or service notes.
* Improved: the Recorder shows "Stop" under the record button while it records, both Discard dialogs say how to keep your recording instead, and a recording locked by a tap shows a shorter hint that still says it stops after 15 seconds of silence.
* Improved: Notes shows a filter chip only when it has notes, and the Try again and Continue words on a row no longer look like buttons.
* Improved: the empty Notes and Insights screens start recording right where you are, like Home, and both say "Record a thought".
* Improved: the note page no longer shows a greyed out Save button until you change something, and the technical details of how a note was transcribed sit in one closed Details row at the bottom.
* Improved: the language tabs under a note show only after you choose a language from the "Polish and write in a language you choose" row in Tools, and Suggest title no longer shows as a greyed out button when nothing is set up to write a title.
* Improved: Transcribe again opens on Use current setup, so running a recording again with your saved setup takes one tap less.
* Improved: Insights is shorter: the figures, Activity, Weekly goal and Your words stay in view, and the rest sits behind one More details row. It also fits large text on a narrow phone, and tapping a word in Your words no longer does nothing (press and hold still hides it).
* Improved: the meeting page has the same Copy, Share and Open as note bar and More menu as the note page, real section headings and a visible edit icon on each speaker so renaming can be found. After a meeting is saved it shows Open meeting as its one main button, and a meeting that was interrupted or refused no longer offers an Open meeting button that led nowhere.
* Improved: you can get the transcript of a recorded meeting without speaker labels from the Meeting screen, which now shows a loading bar instead of a blank page.
* Improved: the voice keyboard keeps a failed dictation message on screen until you do something next, says when your audio is kept in Notes, shows its language as plain text and has a full size discard button.
* Improved: the floating mic vibrates like the voice keyboard when it starts listening, types your words or hits an error, shows a microphone icon and is less see through by default. It also keeps the place you dragged it to and stays on screen until its own dictation is done, even if the keyboard closes.
* Improved: words that were not saved, copied or inserted stay until you use or close them, so starting a new dictation from the floating mic or the voice keyboard no longer replaces them. A result that cannot be saved can be closed from the Recorder, and closing a failed recording that you can still retry asks first.
* Improved: screen readers announce page titles as headings, tappable list rows as buttons, and whether an expandable row is open or closed.
* Fixed: the Polish my dictation switch can always be turned off, even when a connection in your polishing flow was removed or needs your OK.
* Fixed: at very large text the labels in the bottom bar are no longer cut off on a narrow screen, and the default polishing style name no longer breaks inside a word beside its Default label.
* Fixed: the Polishing style page (Try it) could close with an error when a model was removed or finished downloading while the page was checking it.
* Fixed: a backup no longer saves a weekly word goal, languages or appearance you never set, so restoring it no longer overwrites your choices on another phone.
* Improved: the Licences screen carries the third party notices of the bundled on phone libraries (LiteRT LM and ONNX Runtime).
* Fixed: a dictation that finished could be shown as a failure when a write after the text was ready failed.
* Fixed: Cancel now always stops a speaker pass, and starting a speaker pass right after cancelling one no longer leaves the Meeting screen stuck on running.
* Fixed: speaker labels no longer offer Deepgram, which cannot find speakers yet.
* Fixed: the record button on the Recorder no longer shifts down when the route badge appears.
* Fixed: tapping a note in Notes could do nothing when its audio was matched at the same moment.
* Fixed: tapping a model download notification now opens Models instead of the Speech settings step.
* Fixed: note screens and the recorder banner no longer show raw error text.
* Fixed: the note page no longer jumps down a moment after it opens, when the line under Suggest title loads, and its bottom buttons keep their names on one line where they fit.
* Fixed: the OpenRouter connection note no longer claims one model is the cheapest for speech.
* Fixed: a saved Gemini speech step that uses gemini-2.5-flash now shows its cost as not known, because Google retired that model and its old price no longer applies.
* Fixed: a new Groq connection now starts with a text model Groq still offers.
* Fixed: Home, the Recorder and Settings now always report where speech really runs, including when Phone and my server only or the two language toggle is on.
* Fixed: the consent sheet in Speech flow now shows the position a new step really gets, and Phone and my server only can be switched even when an unrelated step has no key.
* Fixed: wording errors in Spanish, Italian, Japanese, Russian, Turkish and Chinese on the backup notification and the dictation breakdown.

## 0.33.3: Open source, with a GitHub download

* Fixed: polishing now accepts a cloud model's corrected wording (for example "no, no, no, at 10 a.m."), and when a polish fails the note names the step that failed.
* Improved: updated the libraries the app uses.
* Improved: the BabbleScribe website now points to the GitHub download, since the app is free and open source under the Apache 2.0 licence.

## 0.33.2: Sign in with OpenRouter works again

* Fixed: Sign in with OpenRouter now fills the key. OpenRouter removed the app's return tag, so every sign in was refused.

## 0.33.1: Meeting transcripts open again

* Fixed: opening a meeting from the Meeting screen, a notification or Notes now shows its transcript instead of returning to Home.

## 0.33.0: App icon shortcuts and named meeting speakers

* New: Voice note and Meeting shortcuts on the app icon. Long press BabbleScribe on the home screen and tap Voice note to start recording, or Meeting to open the meeting screen.
* New: rename the people in a meeting. Tap a speaker name on the Meeting screen, type a name such as Priya, and it replaces the label on every line that person speaks in that meeting. Copy, Share, Open as note, the Notes list and backups use the new name. An empty name goes back to the standard label.

## 0.32.0: A finished look, guided connection setup and Share audio in

* New: guided connection setup. Get a key opens the provider's own key page in a panel over the app, Paste key fills the key and checks it with the provider, and a key page text menu action can send a selected key straight to the editor. You can also sign in with OpenRouter instead of pasting a key.
* New: Share audio in. Share a voice note or audio file from another app to BabbleScribe and get the text back as a saved note, without listening to it. Pick where the audio goes for that file, and it works in the background with a progress notification. It is prepared in this version and turns on after the phone check.
* New: shared notes get a compact audio player, and they are kept apart from your own voice.
* Changed: a finished look for Settings, Home and the bottom bar, the note page, flows, First Run, Insights and empty states. Pickers now open as sheets, and a note opens as a page.
* Changed: a meeting shows as one row in Notes, with one block per speaker turn, and Copy, Share and Open as note work from it. Restoring a backup adds a meeting's text as a version.
* Changed: Private session now covers one take and turns off after it. If a recovery is still pending, it asks you to wait.
* Changed: under Phone and my server only, your paired server is trusted for the network rules, and voice commands use it when you have not chosen a writing connection. Titles and themes follow Private session and this setting too.
* Changed: the language pickers in First Run open as a searchable sheet, and the two language row shows whether it is open.
* Changed: the floating mic explanation now says where a voice command sends the field text: to your writing connection, or to your paired server when you have not chosen one. It also appears in your app language. You are asked to agree to the updated explanation once more before voice commands read existing text.
* Improved: much more of the app now appears in your language, including Home, Notes day headers, the Meeting screen, backup, server, setup, models and the usage report. Wording matches across screens.
* Improved: the connection editor fits large text on narrow screens, and First Run continues after you add a cloud key or a server.
* Fixed: on a device that cannot run phone models (an x86_64 Chromebook or emulator), First Run, the model list, the speech flow and polishing now say phone models are not supported instead of saying they work. Cloud and server choices stay open.
* Fixed: the note page word count follows your saved edits, and the first tab says "Your edit" or "Polished" instead of "Original" once the text has changed.
* Fixed: shared recordings stay shared when cleanup fails, and share notices, failure reasons and cancels are reported correctly. You are asked for notification permission when a share starts.
* Fixed: the Meeting screen follows edits made through Open as note, and old notifications are cleared and open the right place.
* Fixed: recordings are kept when the service times out, home screen shortcuts are honoured, and This phone polishing works under On this phone only.
* Fixed: deleting a connection or switching back to the phone no longer leaves flows in a broken state.
* Fixed: the speech engine loads only when a phone model will run, and slow disk, decrypt and library work no longer freezes the screen.
* Updated: Android build tools, networking and Compose libraries.

## 0.31.1: Fixes across recording, notes, settings and setup

* New: tap the language name on the floating mic to switch between your two dictation languages. It works while you record too, and says so once when it changes the whole take.
* New: the Google Play version may ask once for a rating, after about ten dictations and more than a day of use. It never asks while you record, right after an error or more than once.
* Changed: closing the "How many people spoke?" sheet (Back, a tap outside, a swipe) no longer starts finding who spoke. A new Later button closes it, and you can start from the meeting whenever you like.
* Changed: tapping a connection opens its editor, where you can also rename it. If you change its address, a note says the saved key was cleared.
* Changed: the Polish my dictation switch now sits on the Polishing page, and the Polishing chip on Home opens that page.
* Changed: the dictionary dialog now explains how to add alternative spellings with `Word | alias 1, alias 2`.
* Improved: recording and meeting notifications, model download notifications and messages, the personal dictionary dialogs, and the Show, Learn more and step state labels now appear in your language instead of English.
* Improved: tappable status lines are easier to hit, screen readers no longer say "middle dot", hidden keys are read as "Hidden", switches in notes work from the whole row, and disabled switches, tabs and show or hide buttons look and act disabled. Learn more respects Remove animations.
* Improved: the Meeting screen has a level meter and shows hours past 60 minutes, "under 1 min" replaces "0 min" in talk time, and a long plain transcript says it was cut.
* Fixed: the floating mic's level ring and waveform now move with your voice while you record.
* Fixed: cancelling from the floating mic is a bigger button that asks you to tap twice, so a stray touch no longer throws a take away.
* Fixed: the floating mic and the voice keyboard no longer end a meeting that is recording. The keyboard shows "Meeting is recording" and opens the Meeting screen.
* Fixed: the Meeting screen no longer shows a second recording panel, and the panel's button now says "End meeting", "Stop & Copy" or "Stop" to match what it does.
* Fixed: Pause and Discard in the recording bar are easier to tap.
* Fixed: the Quick Settings tile and the widget's Record button start a new voice note after your last one is saved, instead of reopening the old note.
* Fixed: downloading speaker labels from the "How many people spoke?" sheet now shows progress, and the sheet updates by itself when the download is done or fails.
* Fixed: going Back or closing a note with edits you have not saved now asks to save, discard or keep editing, instead of losing them.
* Fixed: tapping or holding Record in the bottom bar while the Recorder holds text you have not saved now asks first, like New recording does.
* Fixed: the delete note dialog waits until it is ready, and Keep and Back are off while a delete is running so it cannot stop halfway. Delete is now red.
* Fixed: the recording notification no longer shows a frozen "0:00 captured" while the timer runs.
* Fixed: tapping a model download notification now opens the Models screen.
* Fixed: when Android pauses finding speakers or a model download, a notification now says so and how to continue.
* Fixed: the first tap on the keyboard or floating microphone after turning the microphone off in the app now explains how to turn it back on.
* Fixed: a recording locked by a tap now says it stops after 15 seconds of silence, and the hold hint mentions sliding left to cancel. Cancel needs a clearly sideways slide and gives a tick.
* Fixed: the bar's progress banner shows what is happening, appears for every recording from the app and has a Dismiss button.
* Fixed: private sessions show a Private session chip while recording, Retry transcription works without the microphone, and a finished meeting's message no longer appears on the Recorder.
* Fixed: the floating mic timer no longer restarts at 0:00 and a paused take keeps its panel with "Paused".
* Fixed: tapping a language with no model opens Models, and the language notice disappears when you flip back.
* Fixed: the floating mic, the Add to dictionary window and the app's window and system bars now follow the Light, Dark or System choice you make in the app, and update as soon as the floating mic is idle if the phone switches between light and dark.
* Fixed: messages such as "Copied to clipboard" now show over an open note instead of behind it, and no longer show twice.
* Fixed: Back and an outside tap no longer close a dialog while it is busy, so the backup password form is not wiped during setup. Setting up Google backup stops waiting if Google does not answer.
* Fixed: unsaved edits to a note now survive a rotation or an Appearance change.
* Fixed: Settings no longer says the floating mic is on when it is off in Android. It says it is off and tapping it explains what the floating mic reads before it opens Android settings.
* Fixed: Settings and the Recorder header now name the speech model or connection that will really be used, and with On this phone only on, Settings says polishing is paused unless a This phone step will polish. The Polishing flow screen says which steps are skipped.
* Fixed: polishing that runs on this phone now says so in the sample and tidy lines instead of naming your server, and Home no longer says "Polishing paused" under On this phone only while a polishing step on this phone still runs.
* Fixed: the privacy note no longer says history saves no audio. Notes keep their audio on this phone, encrypted, and deleting a note removes it.
* Fixed: This phone can be added to your Speech flow and your Speaker labels from the Add list and moved above a cloud step, and tapping the This phone step opens Models on this phone. The Polishing flow no longer shows two Download buttons for the same model.
* Fixed: speech models and the speaker labels download ask first on mobile data, like the polishing model does.
* Fixed: deleting the speech model you use now switches to another installed speech model when there is one, and Check model says when it passed.
* Fixed: model downloads that you resume start from where they stopped instead of 0%, count the part already downloaded when checking free space, and show Verifying while a large file is checked. A paused polishing model download says it is paused, and a failed integrity check says it will start again.
* Fixed: declining a connection with Not now is no longer called Save without adding when nothing new was saved, and a failed model lookup no longer claims the service lists no models.
* Fixed: a setup code that cannot be read now says so inside the paste box and keeps what you pasted, without showing the code. Choosing a model on the paired server screen no longer resets your language, and the main button says Save unless saving also adds the server to your flow.
* Fixed: the writing connection list no longer offers Paired server when none is paired, and closing the model step returns to the list. The Polishing style notices have a button that opens the Polishing flow, and warn when the model on this phone can only polish as Light.
* Fixed: setup now turns polishing on when a model is already on your phone, and says plainly when polishing stays off until you add a model or connection. The add This phone dialog no longer says it always uses light polishing for models that can polish fully.
* Fixed: the practice step says Continue when the floating mic step follows, the model step has one clear button, and the floating mic step mentions the voice keyboard. The setup checklist counts only the required steps, lists the optional Dictate in other apps step last, and sends Cloud and Server users to their own speech setup.
* Fixed: on Insights, switching Week, Month or Year no longer flashes the page, the Filters button only appears when there is something to filter, the weekly goal shows on past weeks, and the notes behind a theme open when tapped. The peak label on the line chart no longer overlaps its dot at the largest font size.
* Fixed: sharing a note sends its title as the subject, and Transcribe again from a note closes the note before the recorder opens.
* Fixed: Notes search keeps its text when the screen is recreated, has a clear button and a Clear search button when nothing matches. Pinned notes show their date and time, audio only takes under a day heading show the time once, and the encryption note also shows for audio only lists.
* Fixed: an audio take says when it is waiting for the current transcription, Copy part waits for text, versions are separated by lines, and Create draft waits until the note's edits are saved.
* Fixed: the add correction card shows a problem only under its own correction and confirms the last correction you add.
* Fixed: Snippets show a progress bar while loading, show a failed save inside the editor and the cue panel, and explain the Try box when snippets are off or the list is empty. Adding a word to the dictionary from another app says Already in dictionary when it is there.
* Fixed: the voice command trigger phrase is greyed out while voice commands are off and shows the default phrase. Backup errors now look like problems, and the restore box says when it also replaces your polishing style and prompt.
* Fixed: Personal voice no longer opens two lists in a row, says it is looking for a sample before saying none was found, and lists what is still needed before you can approve your sample.
* Fixed: in the voice archive recovery key window the key is hidden, a wrong key is explained inside the window and never replaces your stored key before a restore worked, and Copy key clears itself like the backup password.
* Fixed: Sync now reports how many recordings it checked, Usage keeps the last balance when a check fails and says when it cannot read its record, Delete all notes shows progress inside its window, and Export diagnostics shows progress and lets you select the report text.

## 0.31.0: Notes, a new record button and a language toggle

* Fixed: on a short screen the recording bar still shows its one line of text, and the week count on Home uses the right plural in every language.
* Fixed: opening a note that no longer exists now says so instead of showing the list without a word.
* New: swipe a note to pin it. Lists and the record button move gently, and stay still if you turn off animations.
* Fixed: screen titles now follow your phone's language.
* Changed: your weekly progress is one This week card on Home. Set your goal in Insights.
* New: Settings, Your data shows audio left behind by notes you deleted before, so you can delete it.
* Changed: History and Library are now one Notes list. Each recording appears once, with its audio, and takes without words say what to do next.
* Fixed: the voice keyboard language chip no longer shows a globe icon. It shows the language code only.
* Fixed: the unlabelled number next to Pinned in History is gone. Searching now says how many notes match.
* Changed: a quick tap on the record button now keeps recording until you tap Stop, like the keyboard mic. Hold it to dictate and copy. A take you started with a quick tap stops by itself after 15 seconds of silence, or after 30 minutes with no touch, and is always kept.
* Changed: a shorter bottom bar with one large record button.
* New: ElevenLabs can find who spoke in a meeting. Add an ElevenLabs step to Speaker labels, and after you tap to find who spoke, the whole recording goes to ElevenLabs once with your key. It sends back the words and the speaker labels together. A request that fails after the recording was sent is never sent again by itself, and the app tells you it may have been charged.
* Fixed: deleting a note now also deletes its audio and meeting details from this phone. Delete all history removes all saved audio too.
* New: a language toggle. Pick two dictation languages, such as English and Tamil, and flip between them from the recorder or the voice keyboard. Each language uses its own speech model, and the recorder shows which one is active.
* New: Setup asks for your two languages, and the Dictation languages dialog has a switch to turn the toggle on or off.
* New: the floating mic shows the active language, and flipping during a recording tells you and finishes in the new language.
* Improved: deleting a speech model on the Models screen tells you if it is one of your two languages, and recordings kept for that language say so by name.
* New: a Quick Settings tile. Tap it to start a voice note, tap it again to stop and transcribe. On a locked phone it asks you to unlock first.
* New: a home screen widget with a Record button and the title of your latest note. It never shows what a note says. Android never shows it on the lock screen, and if it is redrawn while the phone is locked it shows nothing.
* Fixed: a link that opens Licences from outside the app now lands there instead of on Home.
* New: after you record a meeting and tap End, BabbleScribe can find who spoke. Pick how many people spoke (or Not sure) and the phone works out the speakers, then your speech setup writes the words. A line under the question names every place the recording can go before anything is sent.
* New: the Meeting view shows each speaker with their talk time, and the transcript with times. If finding speakers is cut short, Finish finding speakers carries on from where it stopped.
* New: When charging waits until the phone is charging, then sends a notification. Tap it to start.
* Improved: meetings are no longer counted in Insights, because they hold other people's words.
* New: Omnilingual 300M is a speech model on the Models screen. It covers about 100 languages from one download of about 366 MB, and needs a phone with about 4 GB of memory. For Tamil, IndicConformer stays the more accurate choice. Long recordings are decoded in pieces of up to 30 seconds.
* New: Nemotron 3.5 (0.6B) is a speech model for 28 languages, among them English, Hindi, Arabic, Japanese and Chinese (not Tamil). It is a download of about 683 MB and needs a phone with about 4 GB of memory. It transcribes a finished recording; text does not appear while you are still speaking.
* Changed: each setting now has one place in Settings. The Polishing chip on Home opens your polishing style.
* Changed: Settings opens on one screen in the order a recording travels: Speech, Polishing, Writing, Typing, then More. Each row shows your current choice. Your old links and shortcuts still open the right place.

## 0.30.7: Choose your polishing model

* New: the Models screen lists Gemma 4 E2B (fastest) and Gemma 4 E4B (slower, better at spoken corrections), with speed, size and styles. Tap a downloaded model to use it.
* New: Setup now has a Polishing and writing step.
* Improved: Polished style runs on the phone with Gemma 4 E4B. Gemma 4 E2B polishes as Light.
* New: Settings, About has Model licences.
* Fixed: dictating with Tamil as the only language no longer tells the server you also speak English.

## 0.30.6: Gemini for speech

* New: a Gemini connection can now be a speech step, so one Google AI Studio key can cover both speech and polishing. Gemini's free tier lets Google use and review audio, so a Gemini step skips private takes unless you change it.
* Improved: the on-phone polishing engine is updated to a newer version.

## 0.30.5: Steadier model downloads

* Improved: the Whisper, Moonshine and speaker label downloads now come from fixed copies on Hugging Face, so a change upstream can no longer break them. Only the files the app uses are fetched: Whisper Small and the two Whisper Base models are smaller, Moonshine Tiny and Whisper Turbo are larger (Turbo is about 1 GB). Copies you already downloaded keep working.
* Fixed: the phone polishing model no longer refuses a request that arrives just as it is closing; it starts again and answers.
* Improved: the phone polishing model only starts loading early when there is enough free memory for that model.

## 0.30.4: Models on this phone and speech fixes

* New: Models on this phone is one screen for your speech, speaker label and polishing models, with how many are downloaded and how much space they use. You can download the polishing model there and remove polishing models you no longer need. Find it in Settings, Models on this phone.
* Fixed: on-phone Whisper no longer cuts off the end of what you said in languages such as Tamil, Hindi and Thai.
* Fixed: on-phone Whisper no longer drops a second or so of long recordings.
* Fixed: downloading the Parakeet 0.6B speech model failed its safety check, because the files it comes from changed upstream. It now downloads a fixed copy from Hugging Face. A copy you already downloaded keeps working.

## 0.30.3: Faster on-phone dictation

* Improved: on-phone speech starts loading while you talk, so your words appear sooner after Stop.
* Improved: on-phone speech uses more processor cores on phones that have them.
* Improved: on phones with 8 GB of memory or more, the on-phone polishing model starts loading while you talk.
* New: Settings, Advanced, Speed up on-phone processing. It is on by default; turn it off to go back to loading models after Stop.

## 0.30.2: Speed measurements

* New: the usage screen now shows how long on-phone polishing takes, split by whether the model was already loaded.
* New: a note's breakdown shows the time from your tap on Stop to the text and to the polished text.
* Fixed: a take with no speech in it is no longer sent for transcription, and the app says so at once instead of waiting.

## 0.30.1: Meeting Start fix

* Fixed: Meeting: Start works right after a dictation; if something is still finishing, the screen says why.

## 0.30.0: Polishing on this phone

* New: polish your dictation on this phone, with nothing sent anywhere. In Settings, Connections, Polishing flow, tap Add a step, then This phone. A short note explains it, and the step downloads a model kept on your phone: Gemma 4 E2B (2.6 GB) or Gemma 4 E4B (3.7 GB), whichever your phone's memory allows. It needs about 5.5 GB of memory or more, and a 64 bit ARM phone. The larger model is better at following a spoken correction such as "Thursday, no, Friday". You can cancel or remove the download at any time, and removing the step keeps the file. The download asks first on mobile data and checks free storage. It always uses light polishing: filler sounds and spoken corrections go, and your own wording stays. It works with On this phone only and in private takes. A phone that is hot, low on battery, in battery saver or short of memory skips the step for a few minutes and says so. It was tried on English, Tamil, Hindi, Arabic, Chinese and mixed language notes. If every piece does not pass the checks, your original words are kept.
* New: when your steps are off, the Polishing flow screen says "Polishing is off, so your steps are not used yet", with a Turn on polishing button.
* New: Models has a Speaker labels row (about 30 MB, works offline, Download, Ready, Delete). It is the first piece of telling speakers apart in a recording and does not change anything you see yet. Only the download reaches the internet, from Hugging Face.
* Fixed: cancelling a polish before anything was sent no longer makes the next one wait a few seconds.
* Changed: the app is about 22 MB larger, because it now carries the engine that runs the polishing model.

## 0.29.0: On this phone only, a new voice keyboard look and more speech connections

* Fixed: a polished version in another language now keeps your days exact. If "tomorrow", "Friday" or another day word comes back as a different day, the result is refused and your note stays as it was. This covers English, Spanish, French, German, Portuguese, Italian, Russian, Dutch, Hindi, Tamil, Chinese, Japanese, Korean and Arabic.
* Changed: tapping a language tab above a note that has no version in that language now shows what would happen first: where the note goes and which connection and model write it, with a Change link. Only the Polish in English button sends the note. Finished versions say which model made them.
* New: **On this phone only** is a switch at the top of Home and on the voice keyboard. While it is on, nothing leaves your phone: no cloud connection and not even your own server, for speech, polishing, rewrites, titles, voice commands and recording sync. Speech uses a model on the phone (Home offers to download the recommended one), polishing and the rest are paused with a clear note, and your original words are kept. Turn it off at any time. The floating mic shows a small lock while it is on.
* Fixed: the "When you speak" grid in Insights now shows the word count in every coloured cell, not only the selected one.
* New: Sarvam is now a speech connection, built for Indian languages and English. Add it under Settings, Connections with your Sarvam key, then add it to your Speech flow. Long dictations are sent in pieces and joined, and you are asked before your audio goes there, with a note that Sarvam may use audio to improve its models unless you opt out in your Sarvam account.
* Improved: setting up a custom speech connection is clearer. Test with a short sample sends one second of silence through the real transcription path and tells you in plain words if the address, the key or the model name is the problem. A service that does not list its models now says so and puts the cursor in the Model ID field. Connection errors say "Key rejected by" the connection's name instead of mentioning a pairing token, and there are new Together and local Whisper server presets (OpenAI now starts with gpt-transcribe).
* New: Deepgram is now a speech connection, covering about 55 languages including English. Add it under Settings, Connections with your Deepgram key, then add it to your Speech flow. You are asked before your audio goes there, and every request tells Deepgram not to keep your audio or words or use them to improve its models.
* New: the voice keyboard has a new look. One large mic changes shape as it listens, works and finishes, with soft halos that follow your voice, a language chip (a short code such as EN, or Auto when the language is detected), a status line, Undo in place of the switch key for a few seconds after text is inserted, and light taps when listening starts, text is inserted or something goes wrong. It respects the Remove animations setting.
* New: the Recorder has a new look. The same mic control as the keyboard changes shape while you record and transcribe, with a ring that fills as the chunks finish, and the waveform now scrolls with your voice, newest on the right. A small badge shows whether the take goes to this phone or to the cloud (English wording, for example On phone).
* New: the floating mic shows what it is doing. While you record, the stop button is red with a ring that swells with your voice. While it transcribes or polishes, the pill turns soft teal. Size and see-through level are unchanged.
* New: one handed voice keyboard. In Settings, Voice keyboard, Keyboard position, choose Left or Right to narrow the keyboard in portrait. Buttons on the empty side bring it back to full width or move it across. The Recorder now gives a light tap when recording starts, a double knock when nothing was heard, and a soft confirm when your words are ready. Springs for the new mic and keyboard follow Material 3 Expressive.

## 0.28.0: Polished in English, downloads that keep going, and floating mic in setup

* New: setup now offers the floating mic as its last step. You read what it does, then turn it on in Android settings or choose Not now. If Android greys out the switch for an app installed outside Google Play, the step shows how to allow it.
* Changed: the floating mic is easier to see at rest, 60% see-through instead of 80%. A level you already chose in Size and position is kept.
* Fixed: a speech model download no longer stops when the screen turns off or you leave the app. It keeps going with a progress notification (model name, percent and Cancel), says "Ready to use" when it finishes, and carries on from where it stopped after a lost connection or if Android closes the app. The Models screen now shows the percent and size moving while it is open.
* New: tabs above a note's text, Original and English ✦, show a polished version of the note written in English, so you can hand it to someone who does not read what you said. Tap ＋ to pick other languages (up to three tabs are kept, long press a tab to remove it). The first tap uses your writing connection and keeps the result as a version of the note; after that it shows instantly, and Polish again makes a fresh one. Private sessions and Phone and my server only still keep your words off cloud connections.
* Fixed: polishing now keeps your words in every script, not only one. If an answer drops a script you wrote in, adds letters of a script you did not use, or rewrites a word you said in another script, your original words are kept. Numbers written in your own digit style are no longer flagged as new.
* New: tap a row under Recent dictations (Speech flow) or Recent notes (Polishing flow) to see how long each part took and what it cost, which connection and model handled it, and what happened when one step failed and another took over. Costs say whether the service reported them or they are estimated, and never show your words. Open note jumps to the note. Dictations saved before this update show their steps, and say the cost is not known.
* Fixed: more cards no longer cut off their last field or button. The connection editor (name, address and key fields, and the Test connection button), the server details, the backup file card, the Google backup card, the note result card and the Your words card in Insights now have equal room above and below.
* Changed: a connection used for polishing now says "In use for polishing" (it said "cleanup"), and the writing choice is called "writing connection" everywhere, to match the rest of the app.

## 0.27.0: Polishing flow, Tamil speech model and a quieter floating mic

* Added: two more speech models you can download to your phone. "Whisper Turbo (multilingual)" (about 563 MB, 99 languages) and "IndicConformer Tamil" (about 138 MB, Tamil only). Both work offline, and the Models screen shows whether each covers the languages you chose.
* Changed: the floating mic is a little smaller by default (85% instead of 100%) and can now go down to 70%. A size you already chose is kept.
* New: the floating mic is 80% see-through while idle, and turns solid when you touch it, record, or see a message. Change it under Settings, Size and position, See-through when idle.
* Fixed: cards no longer cut off their last line or button. The "How this was transcribed" card, the "Shape your thoughts" draft card, the server setup code card and the audio backup card now have equal room above and below.
* Fixed: on the note screen and the connection editor, the clock and battery icons are now dark on the light theme and light on the dark theme.
* Fixed: on phones with three button navigation, the "Transcribe again" bar and the end of the note page stay above the navigation buttons.
* Fixed: on the note screen, the title, its hint and the note text now use even spacing, and the empty gap under a short note is gone.
* Fixed: the action chips on a note (Fix punctuation, Polish, Make concise, Summarize) now look like buttons you can tap, and clearly different from a switched off chip.
* Fixed: "Use my private server for writing" is now off, with a clear reason, when no server is paired.
* Changed: the note screen now says "Choose a writing connection" instead of naming Gemini, Groq or Ollama.
* Improved: polishing now falls back step by step. If the first step in your polishing flow is down, rejects your key or has used up its allowance, BabbleScribe tries the next step for that part and keeps using the step that worked. When every step fails your original words are kept, as before. Cloud steps are still skipped in private takes and under Phone and my server only.
* New: a Polishing flow screen (Connections, Polishing flow) that works like the Speech flow: add polishing steps, turn each on or off, reorder them, remove them and change a step's model. Every change saves at once. This replaces the single Polishing model picker.
* Fixed: the Polishing flow screen now has the Polish my dictation switch at the top, the first step's consent no longer mentions steps above it, and the empty Recent notes card no longer clips its text.
* Improved: a note now remembers which polishing step polished it and how each step went. Private takes remember nothing.
* Fixed: a note with one word now reads "1 word" instead of "1 words" on the note screen, in History, Home, Insights and Settings.
* Fixed: on the note screen, the "Rewrite" heading now has the same space above it as the other sections, even when a hint sits just above it.

## 0.26.1: Full screen notes and an honest floating mic line

* Fixed: the note screen and the connection editor now use the whole screen, so the "Transcribe again" button no longer hides behind the navigation buttons and the top of the screen no longer looks grey.
* Fixed: Setup now says plainly when the floating mic is off, even if the voice keyboard is on, and offers the button to turn it on.

## 0.26.0: Steadier screens and clearer names

* Improved: the same thing now has the same name everywhere (polish, note, original, connection). Settings now has "Connections" instead of "Providers & routing".
* Fixed: the Languages chip on Home now opens the languages dialog over Home, and closing it leaves you on Home instead of Settings.
* Improved: wording no longer singles out one language. The Models filter is now "Fits my languages", and model cards say whether a model covers the languages you chose or which ones it misses.
* Improved: when you create a personal voice, you choose the language of your sample from a list of language names.
* Improved: Insights now counts words in every non Latin script (such as Hindi, Russian or Arabic) under "Other languages", not only one script.
* Fixed: polishing and writing choices now save as soon as you pick them, so pressing Back no longer loses them.
* Fixed: the screen no longer shakes when the keyboard opens in a note, in the connection editor or in a dialog.
* Fixed: choosing a speech model on your phone no longer removes your server or cloud steps from your speech flow.
* Fixed: "On my phone" in the speech chooser now tells you which providers it will remove before it does.
* Fixed: after you add your own server or a cloud provider on a new install, Home is ready to record instead of asking you to choose a phone model.
* Fixed: the Settings line for how speech is recognised now shows what your speech flow really uses.
* Added: a separate Google backup validation build with sign in, encrypted backup and restore, plus an on-phone password speed check. Ordinary releases keep backup disabled pending phone validation.

## 0.25.6: Screenshots and model choice

* Changed: screenshots and screen recordings are allowed across the app, including notes and dialogs.
* Changed: Transcribe again starts with a model choice. Pick any downloaded speech model, select or add a compatible speech API, or explicitly use your current setup.
* Fixed: one run can use a different local or paired server model without changing your saved model or flow.

## 0.25.5: Layout and recording safety

* Fixed: dialogs, settings labels, model filters, flow controls and Insights adapt to large text and small windows. Long destination labels remain scrollable, and transcript actions stay reachable.
* Fixed: held voice keyboard dictation reliably receives release and cancellation, including after status changes and when another finger is on the screen.
* Fixed: private settings dialogs request screenshot protection, floating mic recovery menus scroll on short screens, and large chart values no longer crash label placement.

* Fixed: voice commands preserve edits made while a request is running, and late cancelled results cannot replace text.
* Fixed: writing and polishing reject results that change a recognised negation and preserve the original words.
* Fixed: excessively nested provider and backup JSON is refused safely, and selected dictionary text is protected from screenshots.

## 0.25.4: Smoother and smaller

* Changed: short, gentle transitions between screens and recording headlines.
* Changed: a smaller download by removing unused library code and resources from the release. Offline speech recognition stays included.

## 0.25.3: Default typing pace

* Changed: typing comparisons in Insights now start with an average of 36 words per minute. You can change the pace, reset it to the average, or turn the comparison off. Existing custom values are kept.

## 0.25.2: Transcript scrolling bounds

* Fixed: opened transcripts now fit the visible Android window. Scrolling can reach the final recognition controls and Transcribe again stays inside the screen, instead of below a clipped dialog.

## 0.25.1: Reachable transcription actions

* Fixed: Transcribe again stays at the bottom of an opened note, above the keyboard and navigation bar, so it remains reachable with long transcripts and larger text.

## 0.25.0: Warm studio theme

* Changed: a warmer cream and teal theme, with soft lavender writing accents and peach weekly highlights in light and dark mode.

## 0.24.0: Dictionary suggestions

- Added: when you fix a misheard word and save, BabbleScribe offers to add the corrected spelling to your dictionary. Nothing is added until you tap Add, and the misheard spelling is only saved as a sound-alike if you tick the box.
- Added: backups now carry your snippets and cue word, inside the encrypted file. Restoring with the preferences box ticked merges them; a snippet already on the phone is kept as it is.

## 0.23.0: Snippets

- Added: Snippets, in Settings. Save a short phrase for text you type often, such as an address or a meeting link, then say your cue word and the phrase while dictating to insert the text. Snippets are kept encrypted on your phone, you can try them in a box that sends nothing, and Show as spoken puts back what you said.

## 0.22.0: Undo for the floating mic

- Added: Undo for the floating mic. Right after it inserts your words, tap the pill, then Undo, to remove exactly those words if nothing in the field has changed. It is not offered in web pages, rich text editors or fields that change the pasted text. BabbleScribe will ask you once more to agree to the floating mic's updated explanation.

## 0.21.0: Keyboard Undo and note tools

- Added: Undo on the voice keyboard. Right after it inserts your words, tap Undo to remove exactly those words, if nothing in the field has changed. It shows while the keyboard stays on screen, so turn off Return to my keyboard after inserting to use it.
- Fixed: polishing could drop a "not" when you said sorry or wait after it; it now keeps your words.
- Added: Make concise and Summarize in a saved note. Each shows where your words go before you tap, then a before and after review; nothing changes until you tap Keep, a result that gets longer or drops a "not" is refused, and the earlier text stays in Versions.
- Added: Fix punctuation and Polish in a saved note. Each shows where your words go before you tap, then a before and after review; nothing changes until you tap Keep, and the earlier text stays in Versions.
- Added: As recognised in a note puts the original recognition back as a version, and Use draft in a note now keeps the draft as a version, so your earlier text is always one tap away in Versions.
- Changed: voice commands no longer offer translation.

## 0.20.0: Polishing styles and suggested titles

- Added: Polishing style, Try it on a sample: see a style work on a short sample before you use it. It says where the sample goes first, and nothing is saved.
- Added: notes of 50 words or more get a suggested title after polishing, and Suggest title in a note asks for one; a title you typed is never replaced.
- Added: Settings, Polishing style: choose Remove fillers only, Light cleanup, Polished, or your own prompt.
- Added: backups now include your polishing style and your own prompt, and restoring brings them back.

## 0.19.0: Transcribe again, versions in backups, Play groundwork

- Added: before opening Android's Accessibility settings, BabbleScribe now explains what the floating mic does and asks you to agree.
- Added: Settings, About, Privacy policy.
- Added: backups now include each note's earlier versions, and restoring brings them back. Turn off Include earlier versions on the Backup screen for a smaller file.
- Added: Transcribe again in a note, and in Recordings, lets you pick a speech model and polishing for one run. The new text becomes a version, your title and pin stay, and your edited pages are kept as a version first.
- Fixed: Retry polishing no longer sends your words to a cloud model after you turn on Phone and my server only.
- Changed: the floating mic no longer shows a notification.

## 0.18.0: Versions for saved notes

- Added: a saved note keeps its earlier versions. When its text changes, the old text stays one tap away under Versions in the note, and you can switch back to any of them.
- Fixed: Battery settings in setup now opens Android's battery optimization list, where you pick BabbleScribe, instead of a permission prompt.
- Fixed: the floating mic uses the standard paste and never an app's own paste-and-do-something button.
- Fixed: cancelling while a saved recording is transcribed again, or a polish retry that comes back empty, no longer deletes the saved note; saving over a note keeps its title and pin.

## 0.17.0: BabbleScribe, and a Usage page

- Added: Settings, Usage shows calls, time and cost per connection, with an optional balance check for OpenRouter and ElevenLabs.
- Changed: BabbleFlow is now BabbleScribe. It installs as a new app, so move your notes with Settings, Backup & restore, Create encrypted backup in BabbleFlow, then Restore from backup file in BabbleScribe with your recovery key.
- Fixed: rewrites and voice commands now respect Phone and my server only and Private session.
- Fixed: Private session no longer turns itself off when you open a saved recording, and saved recordings can only be transcribed with Private session off.

## 0.16.0: a calmer look and a smoother first run

- Added: a guided first setup that downloads a speech model when you tap Download, asks for the microphone, and walks you through a first practice dictation.
- Changed: a calmer Slate look: cool near-white backgrounds, charcoal text and one slate-blue accent, in light and dark. Lists now sit in soft cards, and headings use the same clean sans-serif as the rest of the app.
- Fixed: tapping a recent note on Home opens that note.
- Added: a Record button on Home when you're ready to dictate.
- Changed: floating mic errors now stay until you act on them, with Retry, Copy, Settings and Dismiss. After a few seconds an error shrinks to a small chip you can tap, and it never blocks the text field you are typing in.
- Changed: Retry reuses the audio you already recorded and is offered only when it cannot be charged twice. If the text field changed, you get Copy or Open instead of text typed in the wrong place.
- Added: BabbleFlow now checks free storage before it starts a saved recording, and says so plainly if your phone is almost full. Nothing is ever deleted to make room, and audio already captured is kept.
- Improved: clearer messages when the speech model on your phone is missing or was deleted, when you are offline, and when a key or allowance stops working. Each says what happened and what to do, and none shows a server address.
- Fixed: Transcribe on a recording that was cut short now continues after the parts already done instead of sending them again, and a recording left mid transcription shows Interrupted with a prompt to continue instead of Transcribing for ever.
- Added: Export diagnostics in Settings, About. It shows you a short plain text file first, with no transcripts, audio, keys or addresses, and saves it only where you choose.

## 0.15.0: connections and models per step

- Fixed: cleanup now applies spoken corrections such as "20 minutes, no, 10 minutes".
- Added: ElevenLabs as a speech provider.
- Changed: a connection now holds only its address and key; each speech step picks its own model, and one connection can serve speech, polishing and writing with different models.
- Fixed: Settings no longer says custom instructions are sent with cleanup; they now pre-fill when shaping drafts.
- Changed: private takes and "Phone and my server only" never send text to cloud polishing; your words are kept as spoken.

## 0.14.1: fixes

- Fixed: choosing a speech provider to add now opens its details page. Before, the page never appeared after you picked one.

## 0.14.0: speech flow and richer Insights

- Insights now shows a week, month, year or all time, with arrows to step back through earlier periods. Filter by language, where you dictated, speech setup, mode, whether cleanup ran, or pinned notes only.
- See your most used words, with separate English and Tamil lists, a weekday and time of day map of when you dictate, and a calendar of active days.
- New charts for speaking pace over time, note length and how many different words you use, plus a short weekly recap card you can dismiss.
- Insights is hidden from screenshots and the recent apps view.
- Insights can find the themes and tone of your notes on your paired server. Tap "Find themes on your server" and each note is read once; results are saved encrypted on your phone and removed with the note. They are left out of backups, exports and shares. Runs only while BabbleFlow is open, pause for your dictations, and can be cancelled.
- New Speech flow screen (Settings, Speech flow). Put several speech providers in the order you want, switch each one on or off, move or remove it, and drag the handle to reorder. When a step can't take a dictation, BabbleFlow tries the next one. A step's status shows under its name.
- "Phone and my server only" is now a switch at the top of the flow. While it is on, audio never goes to a cloud provider. A server that only claims to be on your network (a .local, .lan or .ts.net name) is checked too: if its name points to a public address, nothing is sent. Your paired server still counts as your server, and the screen says it is reached over the internet.
- A provider joins your flow only when you tap "Add to flow". After you save a speech provider, a sheet names where your audio will go and whether the provider may use it to improve its models. "Save without adding" keeps the provider unused. Changing a provider's address asks again.
- With two or more steps on, your on-phone model is added as a last resort that never leaves your phone.
- "Recent dictations" on the Speech flow screen shows which provider handled your last five dictations. History shows the full steps for each one.
- Fixed a privacy bug: text cleanup no longer quietly uses your writing model when the cleanup model you chose is unavailable. It keeps your original words instead.
- Speech uploads are never sent twice by the app after a dropped connection, so a dictation is not billed twice.
- When a dictation runs on a different provider than last time, or comes back to your first one, you see one short line about it in the Recorder, the floating mic and the voice keyboard.
- Privacy wording now says audio goes only to the providers in your flow, in the order you set.

## 0.13.2: pick OpenRouter models

- OpenRouter speech connections now list real speech models such as Whisper, instead of chat models that cannot transcribe.
- New "Choose from latest models" button under Model ID. On OpenRouter it works before you enter a key.
- The model list is searchable by name or ID and shows each model's full name.

## 0.13.1: tidy connections

- Rename any saved connection: tap it in "Your connections" and type your own name. Your GPU server has a Name field too, and it keeps the name you chose.
- Connections must have different names, so two of them can no longer look the same. New ones from a preset get a number added if the name is taken.
- "Your connections" is now the first thing on the Providers screen. Each row shows the server address and the model, and marks which one is in use for audio, cleanup or writing.
- New "Delete unused connections" removes every connection you are not using in one step. "Forget this server" on the GPU server screen removes the paired server.

## 0.13.0: voice keyboard

- New optional voice keyboard. Turn it on in Android Settings, then switch to it (or use the mic key of a keyboard such as HeliBoard, FUTO Keyboard or AnySoftKeyboard) to dictate into any app without the Accessibility service. It has a microphone, space, delete, enter and a switch keyboard key, and nothing else.
- The voice keyboard never records in password fields. Fields that ask for no personalised learning, such as incognito tabs, are treated as private: nothing is saved to History or Insights and the text is discarded if the field changes.
- The voice keyboard never uses the clipboard. If the field changes before your words are ready, they are kept in BabbleFlow and a notification offers them.
- The floating mic keeps working as before, and hides while the voice keyboard is showing.
- Settings has a Voice keyboard section that shows whether it is on and opens Android's keyboard settings or picker, with a switch to return to your previous keyboard after inserting.
- Setup now has an optional "Dictate in other apps" step with the floating mic and the voice keyboard side by side, and Home offers both once setup is complete.

## 0.12.1: Android 17

- Targets Android 17.
- On Android 17, BabbleFlow asks for "Nearby devices" access when you test or save a server on your home or office network, because Android 17 blocks apps from reaching those addresses without it. Servers on the internet and on Tailscale are not affected. If you decline, the server test says what to turn on in Settings.

## 0.12.0: first public release

- Restoring recordings from your server is safer. The app checks the server's recording details, builds the restore on the side and only keeps it once the audio adds up, so a bad or hostile server cannot leave a broken recording behind. Interrupted restores are cleaned up the next time the app opens.
- Voice commands now act only on the field you dictated into, and never on a password field.
- Inserted text is cleaned of hidden control and direction override characters, and a trailing line break no longer presses Enter for you.
- Plain HTTP is limited to private networks. The app checks the address it actually connects to, and refuses it if it is public or goes through a proxy.
- Text that comes from a server is shortened, cleaned and labelled "Server says:". Server replies, lists, waiting times and generated audio now have size and time limits.
- Your recent notes on Home are now hidden from screenshots and screen recording, like History.
- Release builds refuse to run without a signing key unless you ask for an unsigned build.
- Complete licence notices for the bundled speech libraries, shown in the app under Licences.
- The website now hosts its own fonts and loads nothing from Google.

## 0.11.3: spoken consent for voice cloning

- Creating a voice for speech on your own server now needs you to read a short sentence aloud as consent. Voice and speech controls only appear when your server has speech switched on, and generated speech files are marked as synthetic.

## 0.11.2: first run chooser

- New installs now start by asking how speech is recognised: on your phone, with your own cloud key, or with your own server. The first option works offline with no account and suggests a model to download. Change it any time in Settings under **Change how speech is recognised**. Existing setups are left as they are.
- Removed the unused Google account section from Backup & restore. Saving a backup to Google Drive still works through Android's file picker, and BabbleFlow no longer includes Google sign-in code.

## 0.11.1: brand floating button, safer storage and licences

- The floating dictation button is now a brand blue rounded square with the BabbleFlow mark, in light and dark.
- The idle button is more visible: opacity raised from 70% to 85%.
- Security hardening. Plain HTTP connections are limited to private networks. App data is no longer copied in Android device to device transfers. Screenshots and screen recording are blocked on History, Recorder and Library. Speech model downloads are checked against a known checksum before they are installed.
- A new **Licences** screen in Settings shows the app licence, the notices for fonts and libraries, and the open source credits.

## 0.11.0 — renamed to BabbleFlow

- The app is now called **BabbleFlow** everywhere: launcher name, screens, exports, notifications and documentation.
- New Android package id `dev.sudharsana.babbleflow`. Android treats this as a new app, so it installs next to the old one and cannot update it in place. Your data does not move automatically.
- Backups stay compatible. New backups are saved as `.babbleflow` files with `BFLOW1` recovery keys. Restore still opens `.kuralbackup` files and `KURAL1` keys from the old app, and voice archives export as `.babbleflowvoice` while `.kuralvoice` files still import.
- To move over: in the old app create a backup and save the recovery key, install BabbleFlow, restore the backup, turn the accessibility overlay on again, pair your server again, then uninstall the old app. Step by step in `docs/BACKUP.md`.
- Removed the unused in-app update checker and its install permission, plus several unused icon files.

## 0.9.0

- Version 0.9.0 adds **Finish with clean text** after recognition and overlap removal: faithful punctuation, fewer fillers, and light grammar without rewriting the thought.
- Long recordings use bounded text sections with read-only context. Raw and cleaned text remain separate; a failure returns the whole raw transcript with a notice.
- **Retry cleanup** reuses the raw text and never overwrites an already delivered clipboard or app field.
- Speech, cleanup and **Shape your thoughts** each have their own routing. The Home, recording and routing layouts take inspiration from a supplied design while retaining BabbleFlow's existing palette.

## 0.8.0 — thoughts to drafts and keyboard-only overlay

- Show the floating mic only while a keyboard is visible in another app. Hide immediately on keyboard dismissal and inside Kural, including upgrades with the former always-visible setting. A recording continues through notification controls.
- Separate output format (Email, Message, Polished note, Summary, Action items) from Natural/Casual/Formal tone. Organize rough thoughts into one complete document rather than independently rewriting short fragments.
- Add full draft/original preview, writing instructions, copy/share and explicit email-composer handoff. Preserve original recognition and support reverting applied drafts.
- Add a stateless authenticated writing endpoint that does not require recording storage or voice synthesis. Keep voice training/generation parked.

## 0.7.0 — recording sessions and a voice library

- Slide the center hold-to-talk button upward to lock; release normally to transcribe and copy.
- One recorder shared by Studio, the overlay and notification. Recording continues across app switches and screen lock; notification actions pause/resume or stop/transcribe.
- Hide the floating mic inside Kural without interrupting recording.
- Remove the two-minute session cap. Save encrypted lossless audio segments, recover interrupted takes, play/seek/export/retranscribe, and retain originals on failure.
- Optional encrypted private-server library with verified resumable uploads, restore, offline deletion retry and portable streaming voice archives.
- Visible Clean up/Casual/Formal rewrite previews and own-voice generation using reviewed English/Tamil reference clips; original words remain preserved.
- Model downloads/activation and physical-device/voice-quality acceptance are separate from source/build verification.

Further 0.7.0 notes:

- Saved recordings retain lossless original audio on the phone. When the paired server advertises its optional recording library, the app backs up audio and transcript parts over authenticated HTTPS. WorkManager retries interrupted uploads; recording and transcription never depend on a successful backup. Use **Private session** or turn history saving off for temporary takes. Clearing transcript history and deleting original recordings are separate actions.
- Open a note's **Shape your thoughts** section to choose Email, Message, Polished note, Summary or Action items, then Natural, Casual or Formal tone. Review the finished draft, copy/share it or open an email composer. See [writing workflows](docs/WRITING.md).
- Own-voice features remain parked. Rewrites use your selected text profile or the explicitly selected private-server model and always require a preview/apply step. Personal voice generation uses a reference you listen to and approve; it does not train silently on every recording. Original recordings and generated speech have separate libraries. New server capabilities remain optional for existing clients.

## 0.6.0
- Open Insights from Home, History or Settings for weekly, 30-day and lifetime views of your original words, saved takes, recording time and activity.
- Explore daily charts, streaks, goals, language hints and the speech setups you use.
- New saved dictations measure processing waits; older entries show missing measurements honestly. Add your own typing pace for an estimated typing comparison.
- Copy or share an aggregate-only summary without your transcripts or provider details. Insights stay on your phone.
- Insights: [how Insights counts and measures](docs/INSIGHTS.md). Share an aggregate-only summary or set your own typing pace for an estimate. Analytics remain on-device.

## 0.5.0
- The floating microphone stays visible between apps after Accessibility is enabled. Use Show floating mic now in Settings to recover a missing button.
- Backup & restore creates encrypted history files you can save to Google Drive through Android’s file picker and recover on another phone with a recovery key.
- Restore preserves original speech, edits, titles, pins and dates, skips identical copies and keeps conflicting edits separately.
- Google account connection still needs operator activation; backups in this release are manual.
- Version 0.5.0 adds **Settings → Backup & restore** for encrypted files you can save to Google Drive through Android's picker and restore with a recovery key. Automatic backups are not enabled. See [backup instructions](docs/BACKUP.md).
- The floating mic appears only while a keyboard is visible in another app; **Refresh keyboard mic** repairs a missing window without pinning it on screen.

## 0.4.1
- Hold the microphone in the center of the bottom navigation to record. Release to transcribe and copy the result to your clipboard automatically.
- See listening, transcription and clipboard status above the navigation. Open the result for editing or retry a failed transcription.
- The single language chosen in Settings now reaches speech servers configured for automatic language detection, including Tamil.

# Upstream history

Entries below come from the upstream projects BabbleFlow is derived from (see NOTICE). They are kept for reference and do not describe BabbleFlow releases.

## 3.21.0
- Choose where the floating button sits: a new height slider and a left/right switch in Settings. A circle previews the spot while you move the slider, and the button always stays fully on screen
- The status note next to the button now appears on its right when the button is on the left

## 3.20.0
- Voice commands now work at the end of a dictation: say your text, then your trigger phrase and the action (for example "…the meeting moved to five. Whisper Command, translate to Italian"). Your trigger phrase is the break between the text and the action, with or without a pause, and it works with a custom trigger phrase too. The result is inserted like normal dictation
- Turkish app interface

## 3.12.2
- Fixed the floating button sometimes staying invisible after switching apps
- The floating button no longer flickers when focus changes quickly between apps

## 3.12.1
- Experimental multiple-language support: the app interface is now available in Italian, Spanish, Russian, Japanese, Portuguese (Brasil), and Chinese (Simplified). Translations are machine-drafted and still being reviewed
- Language picker in Settings shows each language in its own name

## 3.12.0
- New "Preferred languages" setting in the Dictation tab. Default is Auto-detect. Pick one language to force it, or several to tell the transcriber which languages to expect
- Local mode: when your languages aren't covered by the active model, the app offers to switch to a downloaded model, download one, or use cloud transcription
- New local models: Whisper Base and Whisper Small (multilingual)
- Downloaded local models that aren't in use can be deleted from the model list

## 3.11.5
- Silent recordings are no longer sent for transcription, so the app no longer inserts made-up text such as "Thank you." when you didn't speak

## 3.11.4
- Fixed the floating button not appearing in some apps (such as the Claude app's Code tab) even with the keyboard open: it now also shows whenever a text field is ready for typing or the keyboard is on screen
- The floating button shows the microphone while recording and transcribing, and the app logo when idle

## 3.11.3
- The floating button shows the microphone while recording and transcribing again, and the app logo when idle
- The button no longer stays on screen in every app: the 3.11.2 keyboard detection is reverted

## 3.11.2
- Fixed the floating button not appearing in some apps (such as the Claude app's Code tab) even with the keyboard open: it now also shows whenever a text field is ready for typing or the keyboard is on screen

## 3.11.1
- Fixed a possible crash right after downloading a speech model -- the model is now downloaded but not used until you tap it

## 3.11.0
- Cleanup no longer acts on what you dictate (like drafting the email you described) -- it keeps your words, and falls back to exactly what you said if the result doesn't match
- A short animated splash screen when the app starts (Android 12 and newer)
- Recording overlay redesigned: the logo bars turn soft red and move with your voice, instead of a blinking microphone
- Setting descriptions no longer run into their switches
- Cleaner settings screen: rounded sections, clearer switch descriptions, and a status line that tells you exactly what's missing (tap it to jump to the fix)
- Checking for updates when the app opens is now optional and off by default -- turn it on in Settings, or tap "Check for updates" any time
- The update dialog always shows what's new, with a link to the full release notes on GitHub
- Updates are checked against GitHub's published checksum before installing, and aren't installed if it doesn't match
- In local mode, audio never goes to the cloud -- if no local model is ready, you're told why instead
- Fixed a crash when the on-device speech engine couldn't be loaded
- Dictated text placed on the clipboard is marked as sensitive, so Android 13+ hides its preview
- "Copied to clipboard" now only appears when the text couldn't be inserted
- Text from the field you're dictating into is no longer written to the system log

## 3.10.0
- Refreshed the app's look with Material 3 Expressive: a richer color palette and more expressive buttons, switches, and tabs
- Smoother, springier animations across the settings screen

## 3.9.0
- Help walkthrough for Android 13+'s "Restricted settings" block, shown before opening Accessibility settings if it's not enabled yet
- The update dialog now shows what's new in the new version, not just the version number

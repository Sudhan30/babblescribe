# Backup and restore

BabbleScribe has **Settings → More → Backup & restore**. Do not uninstall before making and
checking a backup: uninstalling removes local history and the phone's encryption keys.

## Save an encrypted backup (Google Drive or anywhere else)

1. Tap **Create encrypted backup**.
2. On the first backup, save the generated `BFLOW1` recovery key outside BabbleScribe.
   Confirm that you saved it. The app protects its local copy with Android Keystore.
3. Android opens its file picker. Choose **Google Drive**, the desired Google
   account, and a folder. Drive must be installed and signed in to appear in the
   picker. Other file providers and local storage also work.
4. BabbleScribe writes an encrypted `.babbleflow` file and reads it back to check its
   bytes. If using Drive, also wait for the Drive app to complete cloud upload.
   A file-provider write is not proof that the cloud has finished syncing.

**Include earlier versions** (on by default) adds each note's earlier versions, up to 10 per note,
to the backup. Turn it off for a smaller file. If a backup passes the 32 MB limit, BabbleScribe says
so and suggests turning it off.

Backups are manual. Make a fresh one before replacing or uninstalling a phone.
Keep the recovery key separate from the backup. Your Google login alone cannot
unlock it. **View recovery key** lets you retrieve this phone's protected copy.
Older backup files may use a different key if you previously created a new one.

## Recover on another phone

Install BabbleScribe, then open **Settings → More → Backup & restore → Restore from backup file**.
Use Android's picker to find the file in Google Drive or another storage app. Paste
the saved recovery key, unlock and review the creation date and note count, then
confirm **Restore notes**.

The app keeps existing notes, skips identical IDs, and preserves conflicting edits
as separate notes. Repeating the same restore does not create more duplicate
copies, and a copy you have since edited, renamed or pinned stays as you left it. A note on the phone
that cannot be read also stays, and the backup's note is added beside it as a separate copy. A copy that
can not be opened counts as skipped. A meeting is the exception: when the backup holds a meeting note with the same ID
as a meeting note on this phone but different text, the phone keeps its note and its text, and the
backup's text is added to that note as one version (Versions in the note), so a meeting never
becomes two notes. At most one version is added, stamped at restore time, and the versions the file
carries for that meeting are not added. If this phone has no version holding the note's own text, that
text is saved first as a version too, so it cannot be pushed out later. Nothing is added when a version
already has the backup's text, or when there is no room under the 10 version cap (two free places are needed when this phone's own
text must be saved first, one otherwise); rows that cannot be read still count as taken, and nothing is ever removed. The restore summary says
how many meetings did not get their text added. A speaker you renamed in a meeting travels as part of the note's text, so the backup file has no extra field and an older app restores it as any note. When a meeting already on this phone is restored from a backup, this phone's text stays current and the backup's text, with its speaker names, is added as one version. Original recognition, edited text, titles, pins, timestamps, duration and
language hints are preserved. Notes are re-encrypted with the destination phone's
own local key; the original device key is not required.

Earlier versions are merged by version id, so restoring the same file twice adds nothing. A note keeps
at most 10 versions: when a restore would go over, the oldest are dropped, except the version the note
shows and the first recognition. A conflict copy gets its own copy of the versions. Backups made before
earlier versions existed restore as before, and older app versions read a newer backup and restore the
notes without the versions. If a restore stops part way, restore the same file again to fill in the rest.

Conflicting edit copies are additional notes and contribute to history-derived
statistics. Delete an unwanted version to remove that contribution.

The optional preferences checkbox merges the dictionary and restores the weekly
goal, dictation language choices and appearance. Notes import transactionally;
preference restoration is separate and reports a failure without deleting restored
notes. Provider connections, API/pairing/OAuth tokens, audio and model binaries
are excluded. Reconnect providers and download missing models on the new phone.
Provider display names in saved notes remain part of their encrypted metadata.

**Polishing style.** A backup also carries your polishing style and, if you wrote one, your own prompt, in a
separate `polishing` part of the encrypted file. A prompt is your own text, so it is encrypted like your notes
and is never written to Diagnostics or logs. A backup from someone on the default style (Light polish, no own
prompt) has no such part, so it is unchanged. Restore applies it with the same preferences checkbox. The file is
checked first: an unknown style, a prompt that breaks the Custom style rules, or a part over 20,000 bytes is
dropped on its own, the notes still restore, and BabbleScribe says "Notes restored, but your polishing style
could not be restored". Settings this version does not know are skipped instead of refusing the whole file, so
later versions can add settings without breaking restores. Older versions (0.18 and 0.19) ignore the polishing
part and restore the notes.

**Snippets.** A backup also carries your snippets and your cue word in a separate `snippets` part of the
encrypted file, only if you have snippets or a cue of your own. Restore merges them with the same preferences
checkbox: a trigger already on this phone is kept as it is, the others are added when they pass the rules a
save uses, and a repeat restore adds nothing. A `snippets` part that fails a rule, has over 200 snippets or
is over 1 MB is dropped on its own, the notes still restore, and BabbleScribe says "Notes restored, but your
snippets could not be restored". If the snippets file on this phone cannot be read, restore leaves it alone
and says so. Diagnostics never include snippets. Older versions ignore the part and restore the notes.

Encrypted restores accept BabbleScribe's versioned binary format, not older readable JSON
exports. The format is limited to 32 MB and 20,000 notes. Invalid manifests,
duplicate IDs, wrong keys and tampering are rejected before import. Existing
shared copies or old backups can retain notes you later delete; manage those
files separately. There is no automatic deletion or real-time multi-phone sync.

## Moving from BabbleFlow to BabbleScribe

BabbleFlow was renamed BabbleScribe. BabbleScribe has a new Android package name, so it installs
as a separate app and cannot update BabbleFlow in place. Both can be installed side by side, and
nothing is removed until you uninstall BabbleFlow. Do these steps in order:

1. In BabbleFlow, open **Settings → More → Backup & restore → Create encrypted backup**. Save the
   `BFLOW1` recovery key and the `.babbleflow` file somewhere safe, such as Google Drive.
2. Install BabbleScribe.
3. In BabbleScribe, open **Settings → More → Backup & restore → Restore from backup file**, choose the
   `.babbleflow` file, paste the `BFLOW1` key and confirm **Restore notes**.
4. Turn the floating mic and voice keyboard on again under Android settings: they are new
   services for Android. API keys, pairing tokens and downloaded models are not part of a backup.
5. Check that your history looks right, then uninstall BabbleFlow. Uninstalling removes its local
   history and encryption keys, so keep the backup file and key until you are sure.

## Moving from Kural to BabbleScribe

BabbleScribe uses a new Android package name, so it installs as a separate app and
cannot update Kural in place. Kural and BabbleScribe can be installed side by side, and
nothing is removed until you uninstall the old app. Do these steps in order:

1. In the old Kural app, open **Settings → More → Backup & restore → Create encrypted backup**.
   Save the `KURAL1` recovery key and the `.kuralbackup` file somewhere safe, such as
   Google Drive or another device.
2. Install BabbleScribe.
3. Open **Settings → More → Backup & restore → Restore from backup file** in BabbleScribe, choose
   the `.kuralbackup` file, paste the `KURAL1` key and confirm **Restore notes**.
   Tick the preferences box to bring back your dictionary, weekly goal, languages and
   appearance.
4. Re-enable the floating mic: Android accessibility settings treat BabbleScribe as a new
   service, so turn it on under **Settings → Accessibility → Installed apps → BabbleScribe**
   (Android may first ask for **Allow restricted settings** in App info).
5. Re-pair your server: use **Your GPU server → Paste setup code** with the same private
   setup code, or generate a new one on your server. API keys, tokens and
   downloaded models are not part of a backup; add them and re-download models.
6. Check that your history looks right, then uninstall the old Kural app. Uninstalling it
   removes its local history and encryption keys, so keep the backup file and key until
   you are sure.

Audio recordings kept on the phone are not part of a transcript backup. To carry them
over, use **Saved recordings & my voice → Export encrypted recordings** in the old app
(`.kuralvoice`) and import the file in BabbleScribe with the same recovery key.

### Older backups and recovery keys

New backups are written as `.babbleflow` files and new recovery keys start with
`BFLOW1`. Restore still accepts backups from the previous app (`.kuralbackup`) and
their `KURAL1` recovery keys. Only the label differs: the key bytes, checksum and
encrypted file format are identical, so a `KURAL1` key can be pasted as is.
Voice-recording archives follow the same rule: BabbleScribe writes
`.babbleflowvoice` and still imports `.kuralvoice`.

## Google Drive and other cloud storage

The file backup above has no Google sign-in. It never talks to
Drive itself. Drive works because Android's file picker (the Storage Access Framework)
lists Drive, and any other storage app you have installed, next to local folders. You
pick the account and folder in Android's own screen, and Android hands BabbleScribe a
file location to write to or read from. BabbleScribe holds no token and has no account
database. A replacement phone uses the same cloud account in the picker plus the
recovery key.

There is no shared developer Drive, developer login or central transcript bucket.
File backups are manual.

## Google account backup (Google Play version, optional)

The Google Play version can also back up to your own Google account, on a schedule if you
want. It is separate from the file backup and has its own key: a **backup password** you
choose when you turn it on. Everything is sealed on the phone before it is uploaded to a
hidden app folder of your Drive; Google sees file sizes and times only.

* **Turn on:** Settings, More, Backup and restore, Google account backup, Connect Google account,
  Turn on backup. Choose what to include: notes (with or without earlier versions),
  settings, and recordings (off by default, large). Back up now, or choose Every day or
  Every week (at night, on Wi-Fi, while charging unless you change it).
* **Restore:** Restore from Google account on any phone with the backup password. Pick a
  phone's backup and what to restore. Restoring adds to what is on the phone and never
  deletes anything there; a note or recording the phone already has is kept as it is.
* **Forgot the password:** on a phone that already backs up, Change backup password accepts
  the phone's screen lock instead of the old password. Without the phone and the password,
  the backup cannot be restored by anyone.
* **Start over:** if the password may have leaked, Start over deletes every backup in the
  account and makes a new password. Other phones then ask for the new password.
* **Delete:** Delete backups from Google removes every file and turns backing up off on this
  phone. Disconnect can do it too. Notes on the phone stay. Other phones that back up to the same
  account will start again on their own after a delete: turn them off, or use Start over.
  If a Start over or a deletion stops part way (the connection drops), backing up stays paused
  on this phone until you do it again, so the old key is never put back.
* Three backups are kept for each phone. Deleted notes stay in older backups until three more
  backups have run.

Reference: [Android document picker](https://developer.android.com/training/data-storage/shared/documents-files).

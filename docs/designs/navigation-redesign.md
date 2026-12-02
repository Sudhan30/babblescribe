# Navigation redesign: clear notes, a Settings status board, one record button

*   **Author:** Sudharsana
*   **Status:** Shipped in 0.31.0
*   **Superseded in part:** The note detail container (a dialog window) and the Home privacy card are superseded in part by [finished-look.md](finished-look.md).
*   **Date:** 2026-11-21

--------------------------------------------------------------------------------

This page is the umbrella for four designs. Each one stands alone, with its own problem, goals, plan, risks, tests and PRs.

## The problem

BabbleScribe looks the way its owner wants: cream and teal, the Inter font, the speech bubble mark (`docs/UI-THEME.md`). What is hard is finding things:

*   **Every take shows up twice.** History lists the text notes and Library lists the saved audio. The app uses four words for these two places: History, Notes, Library and Recordings.
*   **A number with no label.** History shows "All notes | Pinned" followed by a bare filtered count, which reads as "Pinned 11".
*   **Settings has no shape.** 9 sections and 33 rows; the same choice can be made from 2 to 5 places; first run points at "Settings, Writing", which does not exist.
*   **Delete does not mean the same thing everywhere.** Deleting a note keeps its audio, and "Delete all history" keeps every recording. This is a privacy problem today.
*   **The two mic buttons disagree on a short press.** The keyboard mic locks; the bar mic stops.

## The owner's goals

*   Keep the look exactly as it is.
*   One list of notes, each take once, with its audio.
*   Settings that can be followed one step after another.
*   One large record button that behaves like the keyboard mic.
*   A new user never needs Settings.
*   A little motion borrowed from popular apps, that respects reduce motion.

## The four designs, in shipping order

| Order | Design | What it does | PRs | Depends on |
|---|---|---|---|---|
| 1 | [One delete rule](notes-delete-rule.md) | Deleting a note removes its audio and meeting record; Delete all removes all audio; leftovers from old deletes are shown once | 2 | nothing; ships first |
| 2 | [Settings and routing](settings-and-routing.md) | Removes the bare count, adds one routing table with every old name kept, turns Settings into a status board, adds a first run journey test | 6 | nothing; its PR 1 can merge at once, and it can run alongside design 1 |
| 3 | [One Notes list](notes-list.md) | History and Library become one Notes list; Library's sections move; one This week card | 5 | design 1, and PR 3 of design 2 |
| 4 | [Record button, bar and motion](record-bar-and-motion.md) | The bar mic uses the keyboard's gesture code; a shorter bar; motion and swipe to pin | 5 | design 3 PR 4, and PR 3 of design 2 |

## Owner choices changed in review (2026-11-21)

The Goldfish review of the first single design led to these changes to choices recorded in the [brief](navigation-redesign/brief.md). The review findings and how each was settled are in `goldfish_review_report.md` (kept outside the repo, next to the design drafts).

*   **E1, material3 1.5:** was "bump now, with an exception to the two week wait". Now: no upgrade in this work. Everything builds on 1.4.0; the upgrade is a separate audited PR no earlier than 2026-12-02.
*   **E4, one design:** was one design with 14 PRs. Now: the four designs above, with the privacy fix first.
*   **E5, delete:** was "delete both, with a few seconds to undo". Now: a dialog that acts at once, with "Also delete from my server" only for synced takes. No undo. Swipe to delete is deferred.
*   **E6, quick tap:** was "a quick tap hands the live take to the Recorder". Now: a quick tap locks the take in place, exactly like the keyboard mic. Meetings start from Home, the Recorder's button or a TalkBack action, all of which open the Meeting screen.
*   **E7, cuts:** no enforced one owner per setting (a navigation test instead); first run work cut to a journey test; three derived row states and no stored reason field (this also replaces E2); row animation, swipe and the lazy list moved to design 4; the This week card only opens Insights, and Insights is the one goal editor.
*   **E3, accidental tap:** a locked take has a Discard button, and a take locked by a quick tap stops after 15 seconds of no speech.

## Supporting material

*   [Brief with the owner's decisions](navigation-redesign/brief.md) (2026-11-21, before the review)
*   [Map of today's routes and settings](navigation-redesign/current-ia.md)

*Drafted with EGM*

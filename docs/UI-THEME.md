# BabbleScribe visual theme

## Direction

Warm cream and teal, chosen by the owner on 3 November 2026. equiSplit is the reference for warmth, soft accent panels and clear hierarchy. BabbleScribe keeps its speech bubble mark, Inter typeface and familiar navigation. The floating mic is an exception to the mark: its idle bubble shows a microphone icon, because over other apps a microphone says what a tap does.

The feeling is a comfortable writing studio. Most of each screen is warm paper with readable ink. Colour identifies a task or highlights the next action. It does not rotate by list index, note title, language or provider.

## Colour roles

| Role | Light | Dark | Placement |
| --- | --- | --- | --- |
| Paper | `#FAF8F3` | `#121C19` | Screen background |
| Surface | `#FFFEFB` | `#1B2823` | Reading areas, grouped rows, navigation |
| Ink | `#243832` | `#F3F1E9` | Titles and body text |
| Muted ink | `#586C64` | `#B2C4B9` | Secondary text and supporting lines (`onSurfaceVariant`) |
| Hairline | `#DCE2D9` | `#34463C` | Dividers and card borders |
| Outline | `#7A8D83` | `#768E80` | Control borders and slider tracks, at least 3:1 against the screen and card fills |
| Teal | `#156B60` | `#92D5C4` | Primary actions, selected navigation, capture badges |
| Soft teal | `#DCEFE8` | `#234B40` | Home recording panel, selected controls |
| Lavender | `#695780` | `#D1BAEC` | Writing badges |
| Soft lavender | `#EEE7F7` | `#393047` | Writing badge backgrounds |
| Peach ink | `#925138` | `#F1B899` | Weekly progress and insight badges |
| Soft peach | `#FAE6D9` | `#493429` | Weekly recap and insight badge backgrounds |
| Recording red | `#B3362B` | `#E5786D` | Active recording, errors and delete actions, always with a label or icon. In code it is both `Palette.Recording` and the theme's `error` role |

Primary buttons stay teal even in a writing or insights section. Lavender and peach identify content rather than competing with the main action. Ordinary settings and saved text keep neutral surfaces. Secondary text uses the theme's readable muted ink, never a pastel foreground.

## Screen plan

Tones come from `SectionTone` (neutral, capture, writing, insights). This is what the code applies today.

| Area | Treatment |
| --- | --- |
| Home | Soft teal panel around the headline, compact speech status chips and a single action. Writing tone on the Recent heading, insights tone on the weekly row, capture tone on the other apps group. |
| Settings | A status board. Each row carries one badge: capture for Speech and Typing, writing for Polishing, neutral for More and Advanced. The privacy group has a capture badge with a lock. The step pages below the board carry no badge of their own. |
| Advanced and its screens | Neutral quiet groups. Connection forms stay neutral. The writing style editor uses writing badges. |
| Notes | Neutral rows. The empty state uses a capture medallion. |
| Recorder | A capture badge on the group for the current recording. Active recording keeps its red state. |
| Insights | Insights badges on Highlights, Activity and Weekly goal, and on its empty states. Charts keep the primary teal series for clear selection. |
| First run | Each of the three speech cards has its own tone: capture, writing and insights. The tone tells the cards apart and never carries meaning. |
| Keyboard and floating mic | Shared teal, cream and dark tokens. Recording red remains recognisable. |
| Launcher and splash | Teal identity colour with the existing speech bubble artwork. |

## Component rules

Use Material colour roles from the shared theme. XML window and overlay tokens must match Compose. Do not add screen specific hex literals.

`SectionTone` has four explicit roles: neutral, capture, writing and insights. A coloured section has an icon badge as well as its existing text heading, so meaning does not depend on hue. Status chips keep their existing settings destinations and wrap within the panel at larger text sizes. Headings retain their screen reader semantics. Decorative icons have no spoken label.

Keep Inter, the established type scale, 24dp page gutters, 48dp action targets and the existing rounded shapes. The Home panel uses the larger shared shape.

**Grouping (amended).** Primary, tappable groups keep the card and its hairline border. Secondary and read only groups are unboxed and sit under a heading. A quiet group is made by removing the box, never by adding a fill colour. The earlier rule read: "grouped rows keep their existing corners and hairline borders". In code `Section` is quiet by default and a card group asks for `GroupStyle.Primary` by name.

**Empty states (amended).** An empty state may show a 48dp tonal icon medallion above its words, using existing container colours. The earlier rule was plain words with no illustration. Text must wrap, and content must scroll at large font sizes. Do not force headings or status lines into fixed heights. In code `EmptyState` shows the medallion by default; an error passes `icon = null` and stays plain words.

**Second button.** `SecondaryButton`, the action beside a `PrimaryButton`, has a soft teal fill with soft teal ink and a 1dp edge in the outline colour. The edge carries the shape, because the fill alone is too faint against paper. Disabled, it has muted ink on a neutral fill and no edge. Do not put it on a soft teal panel: the fill would vanish and the edge falls just under 3:1 there.

**Chips and badges.** Three parts in `ui/components` are the vocabulary for new screens, one for each job:

| Job | Part | Use it for |
| --- | --- | --- |
| Pick one | `ChoiceChip(label, selected, onClick, modifier)` | A short set of choices or filters: Settings choosers, the Insights and Notes filters. The tinted fill and primary border mark the selected chip, and the screen reader hears it as selected. |
| Do something | `ActionChip(onClick, label, modifier, enabled)` | A chip that runs one action. |
| Show a state | `StatusBadge(text, modifier, icon, tone)` | A read only pill with words and an optional icon. `tone` is `BadgeTone.NEUTRAL`, `ACCENT` or `PROBLEM` and only sets colours, so the words and icon always carry the meaning. It takes no tap. |

A caller tags a chip or badge through `modifier` (`Modifier.testTag(...)`). Do not build a `FilterChip` or copy `filterChipBorder` on a new screen: `SharedChipsTest` fails on it. That test lists the held screens that still keep their own copy (Models, Server, Speech jobs, Personal voice). The list may only shrink as the Settings redesign moves them onto these parts. The Recorder's private session chip also keeps its own look for now (a small rounded rectangle with the larger label type), so adopting `StatusBadge` there is a visible change and needs an owner decision.

**Destructive actions.** Red is for active recording, errors and delete. A delete action shows its label in the `error` colour and never as a filled red button: a menu item or a text action ("Delete" in the note menu, "Delete" on an audio only note, "Delete meeting" in the meeting menu), and the confirm button of the note delete dialog (`NoteDeleteDialog`). Nothing is deleted from the menu itself: the action opens a confirmation dialog first, and the dialog's cancel button keeps the neutral colour. A refusal shown inside that dialog uses the same `error` colour as text. The words still say what happens, so the colour is never the only signal.

**Type roles.** One scale, all Inter (`ui/theme/Type.kt`). The roles in real use, most common first:

| Role | Style | Used for |
| --- | --- | --- |
| Body | `bodyMedium` (14sp) | Most text: row summaries, hints, dialog bodies |
| Body small | `bodySmall` (12sp) | Supporting lines, notices, fine print |
| Label | `labelLarge` (14sp, medium) | Buttons, chips and row labels |
| Body large | `bodyLarge` (16sp) | Row titles, the main reading text |
| Title | `titleMedium` (16sp, medium), with `titleSmall` and `titleLarge` for smaller and larger titles | Screen and dialog titles, card titles |
| Small label | `labelMedium` and `labelSmall` (12sp, medium) | Chips, badges. Section headings are `labelSmall` in capitals with `CapsTracking` |
| Headline | `headlineMedium` (28sp, semibold, display cut), `headlineSmall` (24sp) | Page headlines on Home, first run, setup and meeting screens |
| Timer | `displaySmall` (Recorder) and `displayMedium` (meetings), both with `.tabular()` | The recording time |

`displayLarge` and `headlineLarge` exist in the scale and no screen uses them. Counts and timers use tabular figures (`.tabular()`) so digits do not jitter. A new screen picks a role from this table and does not set its own size, except small chart labels (11sp) and the monospace diagnostics preview.

Dark mode uses the same roles with deep green surfaces and lighter accents. It never reuses a light pastel as a large dark background. System, Light and Dark appearance preferences continue to work. Wallpaper colours do not override the palette.

## Delivery and acceptance

1. Apply shared light and dark tokens and keep XML parity.
2. Apply the Home panel and task badges without changing navigation or recording behaviour.
3. Render existing Home, settings, notes, insights, keyboard and overlay screenshot cases in both modes. Inspect actual app renders.
4. Check text and icon contrast, including secondary and tertiary pairs and status text on the Home panel. Run the repository's full local gate for both flavors before pushing.
5. Review narrow layouts, large fonts and recording states. A phone check remains necessary for real keyboard and floating mic appearance and interaction.

This change concerns presentation. Backup activation, provider routing, permissions, accessibility behaviour, privacy disclosures and the paired server are outside its implementation scope. Existing owner device checks still apply.

## App renders

These are native app renders at 412 by 892dp from the Robolectric screenshot suite with synthetic sample notes. They are review images rather than phone acceptance evidence.

| Home light | Home dark |
| --- | --- |
| ![Home in light mode](screenshots/theme/home-light.png) | ![Home in dark mode](screenshots/theme/home-dark.png) |

| Settings light | Settings dark |
| --- | --- |
| ![Settings in light mode](screenshots/theme/settings-light.png) | ![Settings in dark mode](screenshots/theme/settings-dark.png) |

Regenerate them with `scripts/render_review.sh --no-before --configs "normalLight normalDark"` (it needs the toolchain from `AGENTS.md` and no phone), then copy `home` and `settings` from `artifacts/review/after`.

## Motion

Motion explains a change. It is allowed in six places and nowhere else: the record button's state, the bottom bar's selected item, Notes rows that are added or removed, the swipe to pin gesture on Notes rows, the bottom sheet slide, and the live level waveform. Colours, type and theme tokens do not change.

*Amended.* The earlier rule read: "It is allowed in four places and nowhere else: the record button's state, the bottom bar's selected item, Notes rows that are added or removed, and the swipe to pin gesture on Notes rows."

**Bottom sheet.** Sheets use the standard Material slide. It is off when the phone's Remove animations setting is on, like every other motion.

**Level waveform.** The recording level waveform is data, not decoration: it shows the live microphone level. It shows level 0 while paused and is never a repeating decorative animation.

**Top bar hairline.** The top bar hairline appears and disappears with the scroll state, without animation.

**Existing motion stays.** Page entry uses a 180ms fade and a 12dp rise. Back navigation reverses the small movement with a 120ms exit. Home recording headlines crossfade over 180ms.

**Record button.** Its state change (idle, recording, locked, working) uses Expressive springs from `BabbleMotion`. It reuses the corner and scallop animation that `MicOrb` already has. Recording never waits for an animation to finish.

**Bottom bar.** The selected item uses the built in Material indicator motion at standard durations.

**Notes rows.** Rows that are added or removed use standard motion through `animateItem`. Swipe to pin moves a row from start to end with `SwipeToDismissBox`, and only rows that have a note can be pinned.

**Reduce motion.** Every animation reads the phone's reduce motion setting through `BabbleMotion` and `rememberReducedMotion()`. With it on, every spec snaps, `animateItem` gets no spec, and nothing moves. The Android animator duration scale still applies, including zero.

**Motion is never the only signal.** Every state also has a colour, an icon and text, and state changes are announced to TalkBack. Every swipe has a matching named action, such as Pin and Unpin.

**Still not allowed.** Repeating decorative animations and new animation dependencies. Buttons keep their existing hit targets and Material press feedback. Transcript scrolling stays outside these changes.

**Note action area (amended).** The note page's action area is in scope for the finished look design. The earlier rule read: "Transcript scrolling and its fixed action area stay outside these changes."

## Amendment approval

The grouping, motion, note action area and empty state amendments above were approved by the owner on 2026-11-24 in `docs/designs/finished-look.md`.

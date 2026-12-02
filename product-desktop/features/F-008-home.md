# F-008: Home

| Field | Value |
|---|---|
| Label | MVP |
| Journeys | - |
| Decisions | D-007, D-008 |

## Goal

Home behaves and looks like the Android app's: its sections (shortcut tiles, Quick picks, Speed dial, Made for you mixes, On Repeat, YouTube Music shelves, pins and the rest) and Customize Home.

## Scope

- In: Android's Home sections and order (`HomeSections`, `HomePrefs` in `app/.../data/prefs/Settings.kt`), the mixes Prism makes on the device, YouTube Music's shelves, Customize Home, header, shortcut tiles, Continue line, Podcasts and Customize buttons, the podcast branch's New episodes section, layout sync.
- Out: the Replay card and the Downloads section until F-012 and F-010 ship (D-007).

## Acceptance criteria

- **AC-001** Given a new install, when Home opens, then it shows Android's default sections (`HomeSections.initial`) in Android's order. Must not show the Replay card or the Downloads section (D-007). Verified by a headless render compared with the Android default Home.
- **AC-002** Given the same listening history on both apps, when Made for you (Daily Mixes, time-of-day mix, Release Radar), On Repeat, Forgotten favorites, Discover (New to you, Deep cuts, On this day) and the holiday mixes are made, then they hold the same songs Android would choose. Must not differ from Android's rules. Verified by running the Kotlin and the Rust rules on one fixture history.
- **AC-003** Given a signed-in or anonymous listener, when Home loads, then YouTube Music's own shelves (Quick picks, Moods & genres and the rest) appear as on Android, and "hide videos" / "hide podcasts" leave those kinds off. Verified by a test against recorded YouTube Music responses.
- **AC-004** Given Customize Home, when the listener shows or hides, reorders, renames, restyles a section, or pins an album, playlist, artist or mix as a section, then Home changes as it does on Android and keeps it after a restart. Verified by scripted input on the headless app.
- **AC-005** Given Home's options, when the header (greeting or picture, height), shortcut tiles, recent tiles, pinned playlist tiles, Continue line, Podcasts button or Customize buttons are changed, then Home shows them as Android does. Verified by headless renders per option.
- **AC-006** Given Customize Home, when the listener adds New episodes (from `feat/podcast-new-episodes-and-discovery`), then the section shows the last 14 days' episodes of RSS shows and YouTube Music's followed shows, without played ones. Verified by a test with fixture feeds.
- **AC-007** Given today's date, when Home is built, then holiday mixes appear only in their season (Thanksgiving through November, Holiday music through December). Verified by a test with fixed dates.
- **AC-008** Given a Home layout changed on the phone, when phone and PC sync, then the PC's Home matches it, and the newer change wins (D-006, D-008). Must not move device-only options. Verified by a sync test with two fixture states.

## Open points

- How Home fills a wide PC window while looking exactly like Android: settle in `/chef:design` (Android's large-screen layout, if it has one, is the reference).

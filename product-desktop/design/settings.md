# Screen: Settings

| Field | Value |
|---|---|
| Status | approved |
| Item | mvp |
| Journeys | J-05, J-01 |
| Mockup | design/j05-make-it-mine.html#settings |

## Purpose

Android's Settings (`SettingsScreen.kt`, `SettingsIndex.kt`; `docs/screenshots/settings-hub.jpg`, `settings-root.jpg`) in its own wide layout (`WindowLayout.listDetail`): the list on the left, the page picked on the right. Opens from the account picture on Home, or Ctrl+,.

## Content and states

- **Default:** left: "Settings", Search settings, the account card (picture, name, "Signed in through Pixel 9"), then Android's groups with their coloured icons: Make it yours (Looks, Theme & colors, Text & icons, Home & Library, Player, Lyrics), Listening (Playback & sound, Equalizer), **Devices** (new on the PC: the paired phone, last sync, Pair another phone), Backup & about. Right: the page picked, Android's rows and switches.
- **Devices page:** "Pixel 9 · Synced 2 min ago", "Sync now" is not needed (D-010) so it shows only status; Forget this phone; Pair a phone (opens the pairing screen).
- **Search:** typing filters every setting across pages, as Android's index does; Enter opens the page at that row.
- **Empty (search finds nothing):** "No setting matches “…”."
- **Device-only options** carry a small "This PC only" note (D-006): window, keyboard, audio output.
- Left out in the MVP: Performance mode (a phone option), Spotify, Last.fm, Discord, Android Auto, widgets, lock screen.

## Review notes
- 2026-12-02: owner approved.

# F-004: Search and pages

| Field | Value |
|---|---|
| Label | MVP |
| Journeys | - |
| Decisions | D-002 |

## Goal

Search YouTube Music and open album, artist and playlist pages, as on Android.

## Scope

- In: Search as on Android (suggestions while typing, recent searches, filters by songs, albums, artists, playlists, podcasts), album pages, artist pages (top songs, albums, singles, related artists and Android's artist extras), playlist pages; play, shuffle, radio, add to playlist, pin to Home from each page.
- Out: video results open nothing until music videos come (part of F-011's video work); song recognition (no MVP part).

## Acceptance criteria

- **AC-001** Given the search box, when the listener types, then suggestions and recent searches appear as on Android, and results come grouped with the same filters. Verified by a test against recorded responses and a headless render.
- **AC-002** Given an album, artist or playlist in any list, when the listener opens it, then its page shows the same parts in the same order as Android's. Verified by headless renders compared with Android for the same items.
- **AC-003** Given a page, when the listener plays, shuffles, starts radio, adds to a playlist or pins it to Home, then it does what Android does. Verified by scripted input on the headless app.
- **AC-004** Given a slow or failed request, when a page loads, then the window stays responsive and the page says what went wrong with a way to try again. Must not freeze. Verified by a test with a delayed and a failing response.

## Open points

- None.

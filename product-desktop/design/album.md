# Screen: Album

| Field | Value |
|---|---|
| Status | approved |
| Item | mvp |
| Journeys | J-03 |
| Mockup | design/j03-find-and-play.html#album |

## Purpose

Android's collection page (`CollectionScreen.kt`, `CollectionAbout.kt`; `docs/screenshots/album-about.jpg`) for an album, laid out in two columns in the wide window: cover and actions on the left (staying in place), songs on the right.

## Content and states

- **Default:** back, ⋯ and Pin to Home at the top; the cover (album corner 14), the title, artist · year · songs · length, Play (filled) and Shuffle, Save, About (from Wikipedia, with its licence) with Show more; on the right "Search in <album>", the song list (number, title, length, ⋯ on hover, the playing song in the cover colour), then More from the artist.
- **Loading:** the cover and title placeholders, eight song rows as placeholders.
- **Empty:** not applicable (an album always has songs); an album no longer available says so with a way back.
- **Error:** "This album didn't load. Try again."
- Right-click on a song opens the same ⋯ menu.

## Review notes
- 2026-12-02: owner approved.

# Screen: Library

| Field | Value |
|---|---|
| Status | approved |
| Item | mvp |
| Journeys | J-03 |
| Mockup | design/j03-find-and-play.html#library |

## Purpose

Android's Library (`LibraryScreen.kt`; `docs/screenshots/library-yours.jpg`) in the wide window: more columns, the same tabs, tiles and options (F-003).

## Content and states

- **Default:** "Library" with Edit, view (list / grid) and options buttons; tabs as chips (Playlists, Songs, Albums, Artists, History); the New playlist tile (Recognized, Downloads, Local files, Replay, Listen together, Blend, Import hidden in the MVP); the count and sort ("6 playlists · Recent activity"), Open a link, Rearrange; the grid with folders, Prism playlists (split-light edge), YouTube Music playlists. Six columns at 1280.
- **Loading:** the tabs, grid placeholders.
- **Empty (no account, nothing made yet):** "Your playlists and saved albums will be here." with New playlist and "Sign in with your phone".
- **Error:** account playlists didn't load: local ones still show, a line "Your YouTube Music playlists didn't load. Try again."

## Review notes
- 2026-12-02: owner approved.

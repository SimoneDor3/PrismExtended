# Screen: Search

| Field | Value |
|---|---|
| Status | approved |
| Item | mvp |
| Journeys | J-03 |
| Mockup | design/j03-find-and-play.html#search |

## Purpose

Android's Search (`SearchLanding.kt`, `SearchScreen.kt`; `docs/screenshots/search-landing.jpg`) in the wide window. Opens from the rail or Ctrl+K from anywhere.

## Content and states

- **Default (landing):** "Search" title, the search box ("Songs, albums, artists, lyrics…"), Recently opened (round artists, square albums), Recent searches as chips (with remove on hover), Your artists. More per row than the phone.
- **Typing:** suggestions under the box (text suggestions, then top matches with pictures); ↑/↓ and Enter pick one.
- **Results:** filter chips (All, Songs, Albums, Artists, Playlists, Podcasts), a Top result card beside the first songs, then a row per kind.
- **Loading:** the chips and placeholders of the right shape.
- **Empty:** "Nothing found for “…”. Check the spelling or try fewer words."
- **Error:** "Search didn't load. Try again." with a button (F-004 AC-004).

## Review notes
- 2026-12-02: owner approved.

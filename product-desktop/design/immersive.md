# Screen: Immersive lyrics

| Field | Value |
|---|---|
| Status | approved |
| Item | mvp |
| Journeys | J-02 |
| Mockup | design/j02-daily-listening.html#immersive |

## Purpose

Android's Immersive (`docs/screenshots/immersive.jpg`): the cover and the lyrics as a full-screen lyric video. On the PC it fills the window, or the whole screen with F11.

## Content and states

- **Default:** the album cover, square as in the player (not stretched: a PC window is far larger than a phone and the cover would blur), centred on the colour mesh; under it the sung line, its words lighting up, the split-light underline, the next line small below; a thin progress line at the very bottom. The pointer and controls hide after 3 s still; moving the mouse brings up the player's own transport at the bottom in glass (progress and times, previous, play/pause, next, Leave Immersive).
- **Empty (no lyrics):** the cover with title and artist centred.
- **Loading / error:** as the player's (the line under the lyrics says it).
- Esc or a click on close returns to the player.

## Review notes
- 2026-12-02: owner: full-bleed cover stretched and low-res → the square cover as in the player, on the mesh (a desktop change from Android's full-bleed). Top bar of buttons poorly integrated → the player's transport at the bottom, in glass.
- 2026-12-02: owner approved.

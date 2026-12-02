# Journey: Daily listening

| Field | Value |
|---|---|
| Status | approved |
| Persona | The owner at the PC |
| Features | F-008, F-005, F-006 |

## Goal

"I sit down, put on something I like, and see the lyrics."

## Steps

1. **Home:** Continue line, shortcut tiles, Made for you; picks a Daily Mix (or presses play on the Continue line).
2. **Mini player:** playback starts; the page recolours to the cover.
3. **Player (two panes):** cover and controls on the left, lyrics or Up next on the right; switches with tabs.
4. **Lyrics:** words light up; opens Immersive full window; Esc goes back.
5. **Up next:** reorders, removes, plays next; radio carries on when the queue ends.
6. **Media keys / Windows overlay** while working in another app.

## Edge cases

- Stream drops: retries from the same place (F-005 AC-009). Offline: waits, says so.
- No lyrics found: the lyrics pane says so and offers sources, as Android.
- Wrong lyrics refused (F-006 AC-003).
- First use with an empty history: Made for you not made yet, as Android's empty Home.

## Screens

- `design/home.md`, `design/player.md`, `design/immersive.md` (mini player is part of every page)
- 2026-12-02: owner approved.

# Screen: Player

| Field | Value |
|---|---|
| Status | approved |
| Item | mvp |
| Journeys | J-02, J-04 |
| Mockup | design/j02-daily-listening.html#player |

## Purpose

Android's player (`docs/screenshots/player.jpg`, `lyrics.jpg`) in its own two-pane layout for wide windows (`WindowLayout.twoPanePlayer`): cover and controls on the left, lyrics or Up next on the right. Opens from the mini player (click, or Ctrl+P); Esc or the chevron closes it back to the page.

## Content and states

- **Default (lyrics):** left: "From the album …" eyebrow, the cover (album corner 14), title and artist, like and ⋯, the split-light progress bar with times and the codec line ("Opus 124 kbps"), Previous / Play-Pause (with the split-light ring) / Next, the glass capsule with Lyrics and Up next (Video hidden until F-011), sleep timer, speed and Equalizer under ⋯ as on Android. Right: lyrics, the sung line bold with its split-light underline, lines ahead dimmed. Background: the colour mesh from the cover.
- **Up next:** the right pane shows the queue (Playing from …, Up next list, drag to reorder, remove, radio note "Then: radio from Blinding Lights").
- **Loading (stream resolving):** controls show, the play button's ring spins; no frozen window (F-005 AC-001).
- **Empty (no lyrics):** "No lyrics for this song yet." with "Search other sources" as on Android.
- **Error (connection dropped):** "Reconnecting… Prism picks up from 2:04." in place of the codec line; offline: "Waiting for a connection." The song is never skipped (F-005 AC-009).
- **Keyboard:** Space play/pause, Ctrl+→/← next/previous, ←/→ seek 5 s, L lyrics, Q up next, F Immersive, Esc close.

## Review notes
- 2026-12-02: owner: a hard line between the panes in the lyrics view (the mesh's blob ended abruptly) → mesh fades out softly; lyrics fade with a mask. Top buttons poorly integrated → the close chevron sits on the background, no filled circle.
- 2026-12-02: owner approved.

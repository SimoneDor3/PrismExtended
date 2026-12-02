# F-005: Player and queue

| Field | Value |
|---|---|
| Label | MVP |
| Journeys | - |
| Decisions | D-002, D-003, D-006 |

## Goal

Play songs with Prism's player: album-art colors, queue, shuffle and repeat, radio when the queue ends, keyboard media keys, look identical to Android.

## Scope

- In: Android's player and its options (`PlayerPrefs`: background mesh/blur/your background, layouts Standard/Cover/Lyrics, buttons, title, times, art corners), the queue (Up next, reorder, remove, play next), shuffle and repeat, radio when the queue ends, like / not for me / add to playlist, sleep timer, and Sound (`SoundPrefs`: crossfade and curve, normalisation, speed and pitch, skip silence in episodes, pause fade, Equalizer) through mpv (D-003). Windows media keys and the Windows media overlay.
- Out: buttons whose feature waits (Video, Sing, DJ mode, Download, Play on: F-011, F-002, F-014, F-010, F-013): hidden until they ship, as Home does (D-007).

## Acceptance criteria

- **AC-001** Given a song picked anywhere, when it plays, then the stream yt-dlp resolves (D-002) plays through mpv within 3 seconds on a normal connection, and the player shows the cover, title, artist and times. Must not freeze the window while the stream resolves. Verified by a test with a recorded stream and a timed headless run.
- **AC-002** Given a song's cover, when the player opens, then its colors come from the cover as Android's do (same palette rules), on the mesh, blur and your-background options. Verified by headless renders compared with Android for the same covers.
- **AC-003** Given the player's options (layout, buttons, title align and size, times, art corners, blur), when one is changed, then the player looks as Android's does with that option. Verified by headless renders per option.
- **AC-004** Given a queue, when the listener reorders, removes, plays next, shuffles or sets repeat, then playback follows Android's rules (shuffle order, repeat one/all). Verified by unit tests on the queue.
- **AC-005** Given the queue ends with radio on, when the last song finishes, then Prism keeps playing related songs as Android does. Verified by a test with recorded responses.
- **AC-006** Given the Sound options (crossfade and curve, normalisation target and per-album, speed, pitch, skip silence in episodes, pause fade, Equalizer), when one is set, then playback applies it through mpv. Verified by tests on mpv's filter settings and a listening check by the owner.
- **AC-007** Given the sleep timer, when it runs out, then playback fades over the set seconds and stops. Verified by a test with a short timer.
- **AC-008** Given Windows, when the keyboard's media keys are pressed or the Windows media overlay is used, then play/pause, next and previous work and the overlay shows the song. Verified by the owner on Windows.
- **AC-009** Given a network hiccup, when a stream drops, then Prism retries from the same place as Android 1.8.7 does, and waits when offline. Must not skip the song. Verified by a test that cuts the stream.

## Open points

- None. DJ mode is a later idea (F-014), owner 2026-12-02.

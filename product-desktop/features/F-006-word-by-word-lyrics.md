# F-006: Word-by-word lyrics

| Field | Value |
|---|---|
| Label | MVP |
| Journeys | - |
| Decisions | - |

## Goal

Lyrics that light up word by word, from the same sources and in the same styles as Prism on Android.

## Scope

- In: Android's ten online sources (`LyricsSource`: Better Lyrics, LyricsPlus, BiniLyrics, QQ, LRCLIB, NetEase, KuGou, Unison, YouTube Music/LyricFind, Genius) with Android's order and on/off choices; the six styles (`LyricsStyle`) and their options (color, weight, position, lines ahead, motion, gap mark); Immersive, the full-screen lyric video; Android 1.8.7's checks that refuse another song's lyrics; lyrics kept in the local database (`lyrics` table) and synced.
- Out: translation and pronunciation (F-015); lyrics from the listener's own files (F-016).

## Acceptance criteria

- **AC-001** Given a song with word-timed lyrics in any source, when it plays, then each word lights up in time with the song (within 100 ms) in the chosen style. Verified by headless renders at fixed play positions.
- **AC-002** Given the sources in Android's order, when lyrics are looked up, then Prism tries them in that order, skips the ones switched off, and picks what Android would for the same song. Verified by tests against recorded responses from each source.
- **AC-003** Given a source returning another song's lyrics, when they are checked, then they are refused as Android 1.8.7 does. Must not show the wrong song's lyrics. Verified by a test with mismatched fixtures.
- **AC-004** Given each of the six styles and the lyrics options, when one is set, then the lyrics look as Android's do with it. Verified by headless renders compared with Android.
- **AC-005** Given Immersive, when the listener opens it, then the cover and lyrics fill the window as Android's lyric video does. Verified by a headless render.
- **AC-006** Given lyrics found once, when the song plays again or offline, then they come from the local database without a new lookup. Verified by a test with the network off.

## Open points

- None.

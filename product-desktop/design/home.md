# Screen: Home

| Field | Value |
|---|---|
| Status | approved |
| Item | mvp |
| Journeys | J-01, J-02 |
| Mockup | design/j01-first-run.html#home |

## Purpose

Android's Home (`HomeScreen.kt`, screenshot `docs/screenshots/home.jpg`) in the wide window: same sections, order, header and tiles (F-008), laid out with Android's EXPANDED rules.

## Content and states

- **Default:** rail on the left (Home, Library, Search; Replay hidden until F-012). Header: date eyebrow, "Good evening", the name, the Continue line; on the right the Podcasts, Customize and account buttons. Shortcut tiles in a grid (Liked songs, recent albums; Downloads and Replay hidden, D-007), then sections (Made for you, Quick picks, YouTube Music shelves…) as carousels, more cards per row than the phone. Mini player at the bottom (Previous, Play/Pause, Next: Previous is a swipe on the phone, so the PC shows it as a button), the page tinted by the cover.
- **Loading:** the header at once; sections as soft placeholders of the right shape, filling in as they come (Android's own loading).
- **Empty (new listener, no history):** as Android's: Quick picks and YouTube Music's shelves; Made for you says it fills in as you listen.
- **Error (no internet):** local sections still show (shortcut tiles, made mixes, recent); YouTube Music's shelves show "You're offline" with Try again.
- **Light and dark:** follows the Windows setting, as Android follows the phone's. Dark: Android's dark scheme (page 5.5%, surfaces tinted by the cover); both shown in the mockup.

## Review notes
- 2026-12-02: owner: the mini player lacked Previous (on Android it's a swipe right) → added as a button. "Offline" state unclear → renamed "No internet", with an explanation of each state under the mockup. Dark mode added.
- 2026-12-02: owner: rainbow circles read as placeholders → the account picture is now a person's picture (Google's initial style), centred in one row with Podcasts and Customize; Prism's logo in the title bar. The split-light lines (Continue, progress) stay: Android's design.
- 2026-12-02: owner approved.
- 2026-12-02: owner: the mini player's progress line sat too close to the cover → moved down to 3 px from the bottom edge, the bar 6 px taller and its content raised, so the line clears the cover (all mockups).
- 2026-12-02: owner: then too low → settled: the bar 78 px tall, content raised 10 px, the progress line 8 px from the bottom edge, an even gap above and below it (all mockups).

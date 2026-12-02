# Design system

| Field | Value |
|---|---|
| Status | approved |
| Mockup | `design/system.html` |

Prism Desktop has no look of its own: it is Prism on Android, exactly (vision, Experience). This file
points at Android's source of truth and records only what the desktop adds. When Android changes,
the desktop follows; a Rust port of each piece is checked against the Kotlin one.

Source of truth: `app/src/main/java/com/prism/music/ui/theme/` (`Theme.kt`, `Tokens.kt`, `Spectrum.kt`,
`ColorMath.kt`, `CoverShapes.kt`, `WindowLayout.kt`, `Backdrops.kt`, `Glass.kt`, `PrismIcons.kt`).

## Colours

- **Built from one seed**, as on Android (`schemeFromSeed`, `tonalScheme`): by default the cover of the
  song playing (`LocalArtworkColor`), changing with a tween; or the listener's accent.
- **Prism Violet** `#7C5CFF` is the default accent. Accent swatches: `#7C5CFF #FF3B5C #FF6B35 #FFB627
  #2EC27E #00B4D8 #3A86FF #E056FD #FF5D8F #9BE15D #B08968 #FFFFFF`.
- **Dark by default.** Page background at lightness 5.5% with a hint of the seed's hue (`hsl(h, n*1.4,
  0.055)`); pure black as an option. Light mode as on Android.
- **White / grey seeds** get the neutral scheme (`neutralScheme`): white accents on dark, near-black ink
  on light, no tint.
- **Ink levels** (`InkLevels`, by contrast setting 0/1/2): secondary 60/72/84%, quiet 38/52/68%,
  lines 9/14/22% of the text colour.
- **Readable always:** every accent and text colour is moved until it reaches 4.5:1 on its background
  (`readableOn`, `contrastRatio`); text on an accent is white or `#111114`, whichever reads better.
- **Player background:** colour mesh (default), blurred cover, or the listener's background (`Backdrops.kt`).

## Type

- **Outfit** (variable, SIL OFL), Prism's own typeface; the other bundled choices (Manrope, Plus Jakarta
  Sans, Urbanist, Nunito, Fraunces, Geist Mono, Atkinson Hyperlegible Next, OpenDyslexic) ship too, from
  `app/src/main/res/font/`.
- **Scale** (`prismTypography`, sizes in Android sp = desktop logical px):

| Role | Size / line | Weight | Tracking |
|---|---|---|---|
| displayLarge (Replay numbers) | 56 / 60 | 200 | -0.03em |
| headlineLarge (page titles) | 36 / 42 | 200 | -0.02em |
| headlineMedium (album, artist hero) | 28 / 34 | 300 | -0.015em |
| titleLarge (section headings) | 22 / 28 | 300 | -0.01em |
| titleMedium (row titles) | 16 / 22 | 500 | -0.003em |
| bodyMedium | 14.5 / 20 | 400 | 0 |
| bodySmall (subtitles) | 13 / 18 | 400 | 0.003em |
| labelLarge (buttons, tabs) | 14 / 18 | 500 | 0.01em |
| labelSmall (eyebrows) | 11.5 / 14 | 500 | 0.05em |

- **The rule:** weight 200 only at 28 and up, 300 from 21, nothing under 400 below that.
- **Lyrics:** a weight axis from 200 to 700 in steps of 20, so the sung word thickens smoothly (`AppFonts.axis`).
- Text → Weight (±100), letter spacing and title font apply as on Android.

## Components

- **Corners** (`PrismUi`, scaled by the Corners setting): tile 16, card 22, album art 14, song art 10;
  dialogs and sheets 8 / 12 / 16 / 22 / 28.
- **Cover shapes** (`CoverShapes.kt`): songs and albums rounded, artists a circle; the listener can change
  each. **Buttons:** pill by default; rounded (12) or square (3) as options.
- **Cards:** 152 wide by default (Card size setting); density scales vertical room.
- **Icons:** Prism's own set (`PrismIcons.kt`), classic set and icon packs as on Android.
- **Glass** (`Glass.kt`) and **blur** (`Blur.kt`) as on Android: on the desktop, done in Rune's GPU effects.
- **Window layout** (`WindowLayout.kt`): the desktop uses Android's own wide-window rules. At 840 px and
  wider (EXPANDED): a navigation rail down the side, the player in two panes (cover and controls beside
  lyrics / up next), list and page side by side in Settings. Between 600 and 840 (MEDIUM): rail, one pane.
  Below 600 the phone layout. The PC window starts EXPANDED (1280 x 800).
- **Desktop additions** (no Android equivalent): hover states (the pressed colour at half strength),
  a visible keyboard focus ring (2 px accent), right-click opening the same ⋯ menu as a long press, buttons for what the phone does by swiping (the mini player's Previous; Next stays a button as on Android),
  scroll wheel and keyboard shortcuts, the Windows title bar drawn in the page colour.

## Motion

- **Tweens** as on Android: 160–220 ms for small changes (most often 180 and 220), 320–420 ms with
  fast-out-slow-in for panels and pages, 700–900 ms for colour (the seed changing with the song).
- **Springs** for things the hand moves (sheets, the player): medium-low stiffness, low or medium bounce.
- **Reduce motion** (setting) turns movement into fades, as on Android.

## Review notes
- 2026-12-02: owner approved (mockup design/system.html). Wide windows follow Android's WindowLayout.kt.
- 2026-12-02: mockups use Prism's real icon and its own SVG icons (design/icons/), never placeholders.
- 2026-12-02: Prism's official logo wherever Prism itself is shown (welcome, the window's title bar); account pictures are the person's (Google photo or initial).
- Mini player: 78 px tall, the progress line 8 px from its bottom edge, clear of the cover (owner's review of J-01..J-04).

# D-027: Which settings sync between phone and PC

| Field | Value |
|---|---|
| Status | accepted |
| Date | 2026-12-05 |
| Answers | - |
| Supersedes | - |
| Source | - |

## Decision

Refines D-006, D-008; with D-026. (1) Two code lists, settings that sync and device-only settings, with a test that fails when a setting is on neither (as LookTest does); anything not on the sync list stays on its device. (2) Every Look setting syncs except text_scale and ui_density. (3) Of the other settings, how Prism plays and picks music, sound, lyrics, Canvas sources, Home (D-008), Search, Library, Replay and play counts, page options, shuffle and queue, and listening notices sync; sign-in and account (D-009/D-020), mobile data, downloads and storage, the listener's own files, touch gestures, lock screen, car, TV and desk mode, picture-in-picture, face-down pause, haptics, volume buttons, performance, smooth scrolling, EQ and spatial sound, Handoff and web remote, Discord, nerd stats and diagnostics, and first-run markers stay on the device. The full per-setting list is build/mvp/settings-sync.md (146+2 Look, 115+94 other, from Settings.kt on 2026-12-05). (4) A setting only one side knows, or a value it does not understand, is stored untouched and not used; the device shows its default until it understands it. PC-only settings (window, keyboard, audio output) are device-only. (5) Saved Looks (LookStore) sync, each as one item under D-026.

## Why

Owner said yes to all five recommendations on 2026-12-05 (wayfinder ticket 'Which settings travel between phone and PC?', SimoneDor3/PrismExtended#28). Builds on Prism's own lookSpec/notLook split, which a test already keeps complete; text size and density differ between a phone and a monitor; storing unknown values means a feature added later starts with the listener's choice.

## Consequences



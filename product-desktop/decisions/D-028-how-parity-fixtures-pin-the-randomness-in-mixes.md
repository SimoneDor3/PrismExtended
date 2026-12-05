# D-028: How parity fixtures pin the randomness in mixes and shuffle

| Field | Value |
|---|---|
| Status | accepted |
| Date | 2026-12-05 |
| Answers | - |
| Supersedes | - |
| Source | - |

## Decision

For F-008 AC-002 and F-005 AC-004/AC-005; S4.2a, S4.2b, S2.2. (1) Mixes (Daily Mixes, time-of-day, On Repeat, Forgotten favorites, Release Radar, New to you, Deep cuts, On this day, holiday) have exact parity: Rust ports java.util.Random and Java's String.hashCode bit for bit, checked against Kotlin-generated golden vectors (including non-ASCII titles); fixtures compare each mix's exact songs in exact order for a fixed history, date and time zone. (2) The radio tuner (RadioTuner.apply, seeded by the seed song's hashCode plus the queue length) has exact parity too, on recorded YouTube responses. (3) Shuffle, Smart Shuffle and shuffle play are compared by rules, not order, each language with an injected random: every song once, the playing song stays, Previous walks back, songs added while shuffled spread after the current one, Smart Shuffle adds one recommendation every 3 to 4 songs; each rule is a fixture case both pass. (4) Kotlin's YourMusic and ForYou take today as a parameter defaulting to the real date (no behaviour change), shipped with the M6 fork release (D-023, D-024). (5) Rust uses fdlibm's log (the libm crate, as StrictMath); if a fixture ever differs by a one-bit tie, Android switches that call to StrictMath.log; the comparison stays exact. Out of the MVP: DjSequencer and smart playlists' Random sort.

## Why

Owner said yes to all five recommendations on 2026-12-05 (wayfinder ticket 'How do parity fixtures pin the randomness in mixes and shuffle?', SimoneDor3/PrismExtended#29). AC-002 promises the same mixes in real use, so Rust must make the same draws; Android's mix code already seeds java.util.Random from the day and mix name (Variety.daySeed), whose algorithms Java specifies; shuffle is meant to differ each time.

## Consequences



# D-018: yt-dlp kept current by Prism's own signed updater, stable channel

| Field | Value |
|---|---|
| Status | accepted |
| Date | 2026-12-03 |
| Answers | - |
| Supersedes | - |
| Source | https://github.com/SimoneDor3/PrismExtended/issues/14 |

## Decision

Prism updates yt-dlp with its own updater, not -U: download the release from GitHub, verify the GPG-signed checksum files against yt-dlp's signing key pinned in the app, swap atomically, keep the previous version and roll back if a quick self-test fails; works for the one-file or the unpackaged build. JS runtime: spike S0.3 measures QuickJS-NG (~2 MB) against Deno (98 MB) on real YouTube Music songs; ship QuickJS-NG if time-to-sound stays within budget, else Deno; the runtime is updated by the same signed updater. Channel: stable; check once a day at app start and immediately when a song fails with an extraction error; nightly stays out of the MVP. Settings shows the yt-dlp version, last check and a Check now button; updates are silent, with a short notice only when an update fixed a failing song.

## Why

yt-dlp research (#4): -U only works on the slow-starting one-file exe and checks SHA-256 only, while releases ship GPG-signed checksums; YouTube changes break old versions; Deno is 98 MB against QuickJS-NG's 2 MB.

## Consequences

S0.3 measures both runtimes; S2.1/S2.12 add the updater and pinned key; S4.6 Settings shows version/last check/Check now; frees #18 to choose the unpackaged build.

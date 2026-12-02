# D-002: YouTube Music access: ytmapi-rs plus bundled yt-dlp for streams

| Field | Value |
|---|---|
| Status | accepted |
| Date | 2026-12-02 |
| Answers | - |
| Supersedes | - |
| Source | owner, 2026-12-02 |

## Decision

Catalogue, search, library and account go through ytmapi-rs (Rust). Stream addresses come from yt-dlp, shipped alongside the app as a helper program and called only to resolve a playable stream.

## Why

Owner's choice. No pure-Rust extractor is kept up with YouTube changes: rustypipe's last real change was 2025-06 (codeberg.org/ThetaDev/rustypipe); ytmapi-rs is maintained (0.3.4, 2026-11-07, crates.io) but has no stream extraction; yt-dlp is the best-maintained extractor and youtui already pairs it with ytmapi-rs (github.com/nick42d/youtui). Cost: a bundled helper and about a second more before playback starts.

## Consequences



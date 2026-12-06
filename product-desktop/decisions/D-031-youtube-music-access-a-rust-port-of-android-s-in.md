# D-031: YouTube Music access: a Rust port of Android's InnerTube, not ytmapi-rs

| Field | Value |
|---|---|
| Status | accepted |
| Date | 2026-12-06 |
| Answers | - |
| Supersedes | D-002 (catalogue, search, library and account part) |
| Source | owner, 2026-12-06 |

## Decision

Catalogue, search, library and account go through a Rust port of the Android app's data/innertube/ (requests and parsing: InnerTube.kt, Parser.kt, YouTubeMusic.kt and the rest), tested on the owner's local recordings (D-030) and on Kotlin parity fixtures. ytmapi-rs is dropped. Streams stay with bundled yt-dlp, as D-002 says; that part of D-002 is unchanged.

## Why

S0.4 spike, 2026-12-06: ytmapi-rs 0.3.4 (latest, 2026-11-07) could read only 2 of 7 of today's library responses from the owner's account (album and saved albums); library playlists, history, followed artists and uploads failed on missing keys, and its liked-songs request got HTTP 400. Android's InnerTube reads the same responses today and the owner already keeps it up with YouTube, so one source of truth replaces a third-party parser that lags.

## Consequences

S0.4 is replanned around the port; M2 grows by the InnerTube slices. Fixes to Android's InnerTube get mirrored in Rust. The 8 recordings already on the owner's PC are raw InnerTube bodies and stay usable.

# D-003: Audio playback: libmpv

| Field | Value |
|---|---|
| Status | accepted |
| Date | 2026-12-02 |
| Answers | - |
| Supersedes | - |
| Source | owner, 2026-12-02 |

## Decision

Playback goes through libmpv (mpv as a library, bundled mpv-2.dll on Windows), driven from Rust. mpv plays the streams yt-dlp resolves (D-002).

## Why

Owner's choice. mpv plays Opus/WebM and AAC/M4A, streams while buffering, does gapless and normalisation, and plays video for a later Canvas. symphonia has no Opus decoder and no video (github.com/pdeljanov/Symphonia#codecs-decoders); GStreamer is heavy to ship on Windows. mpv is GPL, compatible with GPL-3.0-or-later.

## Consequences



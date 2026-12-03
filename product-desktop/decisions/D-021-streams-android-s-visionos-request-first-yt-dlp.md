# D-021: Streams: Android's visionOS request first, yt-dlp as fallback

| Field | Value |
|---|---|
| Status | accepted |
| Date | 2026-12-03 |
| Answers | - |
| Supersedes | - |
| Source | https://github.com/SimoneDor3/PrismExtended/issues/18 |

## Decision

Refines D-002. The PC resolves streams as Android does (StreamResolver.kt:464-470): first one direct player request as YouTube's visionOS app (InnerTube.visionOsPlayer, about 0.2 s, plain URLs, no JS), ported to Rust; yt-dlp (kept current by D-018) is the fallback for songs that request cannot play (age-restricted, Premium-only, signed-in). F-005 AC-001's 'the stream yt-dlp resolves (D-002)' is read as 'the stream Prism resolves (fast path first, yt-dlp as fallback)'; the 3 s promise is unchanged and scope is not reopened. The fallback uses the unpackaged yt-dlp build (faster start, updated by D-018's updater), the next songs in the queue are pre-resolved, and stream URLs are cached for their lifetime (about 6 h). AC-001's timed 3 s test covers the fast path; the fallback gets its own test that the window never freezes and the player shows its loading state, with no 3 s limit.

## Why

A cold yt-dlp call measured 3.9-4.4 s (research #4); Android already reaches sound fast with the visionOS request and only falls back for songs it cannot play.

## Consequences

S0.3 measures both paths; S2.1 ports visionOsPlayer into core/src/stream.rs with yt-dlp fallback, pre-resolve and URL cache; S2.12 packages the unpackaged yt-dlp build.

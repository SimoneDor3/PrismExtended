# D-023: How the M6 Android changes ship

| Field | Value |
|---|---|
| Status | accepted |
| Date | 2026-12-03 |
| Answers | - |
| Supersedes | - |
| Source | https://github.com/SimoneDor3/PrismExtended/issues/15 |

## Decision

Releases of Prism come from upstream Yigder/Prism, which the owner cannot publish to, so open point 9's 'normal Prism update' is replaced. (1) CP6 is proved on a build of the fork (side-by-side 'Prism Dev' unless the fork-release-channel ticket gives the fork its own Prism release); the M6 Android changes stay self-contained so the owner can offer them upstream as a PR after CP6, opened by the owner, never by an agent (D-011). The MVP does not wait for upstream to accept. (2) The PC decides two-way sync by a capability flag in the Handoff handshake (sync=3), not by version number; a phone without it keeps sign-in, playback and Bring, Settings > Devices says 'This phone's Prism can't sync both ways yet', and nothing else is refused. (3) The fork's main merges upstream/main as its own PR with unit tests green twice: before M0 (ticket 'Catch the fork up with upstream') and again at the start of M6.

## Why

The fork has no releases, no release key and no upstream access (403), while upstream ships every few days; fork and upstream version numbers will not line up; the fork's main was 208 commits behind upstream, so M1/M2 would port Android behaviour older than the phone runs.

## Consequences

plan.md open point 9 is answered by this decision; S6.5's desktop flag becomes the sync=3 capability; a new map ticket studies a fork release channel (weekly upstream merge, updater pointed at fork releases).

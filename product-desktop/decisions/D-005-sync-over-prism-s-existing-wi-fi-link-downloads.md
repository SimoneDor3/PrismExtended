# D-005: Sync over Prism's existing Wi-Fi link; downloads travel as a list

| Field | Value |
|---|---|
| Status | accepted |
| Date | 2026-12-02 |
| Answers | Q-002 |
| Supersedes | - |
| Source | owner, 2026-12-02 |

## Decision

Prism Desktop pairs with the phone over the existing Handoff link (connect/HandoffPeer.kt, HandoffProtocol.kt) and syncs when both are on the same network, using the Bring bundle (backup format) and merging, never overwriting. Sync is two-way, so the Android app gains a desktop-to-phone direction. Downloads travel only as a list: the other device shows them, and the listener chooses to download them again; audio files never move.

## Why

Owner's choice. Free, no server, all data stays on the owner's devices; reuses Prism's pairing, sealed link, backup format and merge (BringTransfer.kt, Backup.kt). Hand-moved backup files replace instead of merging; a cloud folder needs sign-in on both apps and new conflict handling.

## Consequences



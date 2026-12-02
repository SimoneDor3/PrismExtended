# D-006: Sync conflicts: newest change wins, item by item; device options stay local

| Field | Value |
|---|---|
| Status | accepted |
| Date | 2026-12-02 |
| Answers | Q-004 |
| Supersedes | - |
| Source | owner, 2026-12-02 |

## Decision

Every synced item (like, playlist, folder, starred artist, history entry, setting) keeps when it last changed; on sync, additions from both sides merge, and for the same item the newer change wins, a removal included. Looks and listening settings sync; options tied to one device (window, keyboard, audio output, phone-only options) never leave it.

## Why

Owner's choice. Predictable and silent; nothing is lost except by a newer, deliberate change. Keeping everything brings deletions back; asking on each conflict interrupts the listener.

## Consequences



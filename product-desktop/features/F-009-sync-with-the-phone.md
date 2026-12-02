# F-009: Sync with the phone

| Field | Value |
|---|---|
| Label | MVP |
| Journeys | - |
| Decisions | D-005, D-006, D-008, D-009, D-010 |

## Goal

Pair with Prism on Android over Wi-Fi and sync both ways (D-005, D-006); downloads arrive as a list. Includes the Android side: receiving from the desktop.

## Scope

- In: Prism Connect on the PC: advertising and finding `_prismconnect._tcp`, pairing by code with Android's rounds and keys (`connect/Handoff*.kt`), the sealed link; the Bring bundle in the backup format, both ways; merging with newest-change-wins per item (D-006) for history, likes, playlists, folders, saved albums, starred artists, podcast shows and progress, Home layout (D-008), looks and listening settings; the downloads list; sign-in sent by the phone (D-009); syncing on its own (D-010). **Android side:** the phone accepts a PC as a peer, receives the PC's bundle and merges it the same way, and keeps a change time per item.
- Out: moving what's playing live between devices (F-013); downloading the list's songs on the PC (F-010).

## Acceptance criteria

- **AC-001** Given Prism on the phone and on the PC on the same Wi-Fi, when the listener pairs them with the code the phone shows, then they are paired, and a wrong code is refused with Android's limits on tries. Verified by a protocol test against Android's pairing (Kotlin test vectors) and by the owner end to end.
- **AC-002** Given two paired devices on the same Wi-Fi, when Prism opens on either, and every few minutes while both run, then they sync without any button. Verified by a test with two local peers.
- **AC-003** Given changes on both sides, when they sync, then additions from both arrive on both, and for the same item the newer change wins, removals included. Must not lose a change that is the newest. Verified by merge tests on fixture states, in Rust and in Kotlin with the same fixtures.
- **AC-004** Given device-only options (window, keyboard, audio output, phone-only options), when they sync, then they stay on their device. Verified by a merge test.
- **AC-005** Given songs downloaded on the phone, when they sync, then the PC lists them as downloads to get again, and no audio file moves. Verified by a sync test.
- **AC-006** Given a dropped connection or a bundle whose size or hash doesn't match, when a sync is under way, then nothing changes on either side and it tries again at the next sync. Verified by a test that cuts the link and one that corrupts the bundle.
- **AC-007** Given the Android app, when it receives a bundle from a PC, then it merges it under the same rules and its own features keep working; Android's existing tests stay green. Verified by new Android tests and the existing suite.

## Open points

- None.
